package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

final class Arith {
    private Arith() {
    }

    static SqlException divByZero() {
        return new SqlException(SqlException.DIVISION_BY_ZERO, "division by zero");
    }

    static Type resultType(char op, Type l, Type r) {
        if(l == Type.DATE && r.isInteger() && (op == '+' || op == '-')) {
            return Type.DATE;
        }

        if(l.isInteger() && r == Type.DATE && op == '+') {
            return Type.DATE;
        }

        if(l == Type.DATE && r == Type.DATE && op == '-') {
            return Type.INT4;
        }

        if(!l.isNumeric() || !r.isNumeric()) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator does not exist: " + l.sqlName + " " + op + " " + r.sqlName);
        }

        if(op == '^') {
            return l == Type.NUMERIC || r == Type.NUMERIC ? Type.NUMERIC : Type.FLOAT8;
        }

        return widen(l, r);
    }

    static Type widen(Type l, Type r) {
        if(l.isFloat() || r.isFloat()) {
            return l == Type.FLOAT4 && r == Type.FLOAT4 ? Type.FLOAT4 : Type.FLOAT8;
        }

        if(l == Type.NUMERIC || r == Type.NUMERIC) {
            return Type.NUMERIC;
        }

        if(l == Type.INT8 || r == Type.INT8) {
            return Type.INT8;
        }

        if(l == Type.INT2 && r == Type.INT2) {
            return Type.INT2;
        }

        return Type.INT4;
    }

    static Object apply(char op, Type type, Object a, Object b) {
        if(type == Type.DATE || (type == Type.INT4 && a instanceof LocalDate)) {
            return dateOp(op, a, b);
        }

        if(type.isInteger()) {
            return intOp(op, type, (Long) a, (Long) b);
        }

        if(type.isFloat()) {
            return floatOp(op, type, ((Number) a).doubleValue(), ((Number) b).doubleValue());
        }

        return numericOp(op, Values.toDecimal(a), Values.toDecimal(b));
    }

    private static Object dateOp(char op, Object a, Object b) {
        if(a instanceof LocalDate x && b instanceof LocalDate y) {
            return ChronoUnit.DAYS.between(y, x);
        }

        if(a instanceof LocalDate x) {
            long d = (Long) b;
            return op == '+' ? x.plusDays(d) : x.minusDays(d);
        }

        return ((LocalDate) b).plusDays((Long) a);
    }

    static Long intOp(char op, Type type, long a, long b) {
        try {
            long r = switch(op) {
                case '+' -> Math.addExact(a, b);
                case '-' -> Math.subtractExact(a, b);
                case '*' -> Math.multiplyExact(a, b);
                case '/' -> intDiv(a, b);
                case '%' -> intMod(a, b);
                default -> throw new IllegalStateException("op " + op);
            };

            return Values.checkInt(r, type);
        } catch(ArithmeticException e) {
            throw new SqlException(SqlException.OUT_OF_RANGE, type == Type.INT8 ? "bigint out of range" : type == Type.INT2 ? "smallint out of range" : "integer out of range");
        }
    }

    private static long intDiv(long a, long b) {
        if(b == 0) {
            throw divByZero();
        }

        if(a == Long.MIN_VALUE && b == -1) {
            throw new ArithmeticException();
        }

        return a / b;
    }

    private static long intMod(long a, long b) {
        if(b == 0) {
            throw divByZero();
        }

        if(b == -1) {
            return 0;
        }

        return a % b;
    }

    static Double floatOp(char op, Type type, double a, double b) {
        double r = switch(op) {
            case '+' -> a + b;
            case '-' -> a - b;
            case '*' -> a * b;
            case '/' -> floatDiv(a, b);
            case '%' -> a % b;
            case '^' -> Math.pow(a, b);
            default -> throw new IllegalStateException("op " + op);
        };
        if(Double.isInfinite(r) && !Double.isInfinite(a) && !Double.isInfinite(b)) {
            throw new SqlException(SqlException.OUT_OF_RANGE, "value out of range: overflow");
        }

        if(type == Type.FLOAT4) {
            return (double) (float) r;
        }

        return r;
    }

    private static double floatDiv(double a, double b) {
        if(b == 0) {
            throw divByZero();
        }

        return a / b;
    }

    static BigDecimal numericOp(char op, BigDecimal a, BigDecimal b) {
        return switch(op) {
            case '+' -> a.add(b);
            case '-' -> a.subtract(b);
            case '*' -> a.multiply(b);
            case '/' -> numericDiv(a, b);
            case '%' -> numericMod(a, b);
            case '^' -> numericPow(a, b);
            default -> throw new IllegalStateException("op " + op);
        };
    }

    static BigDecimal numericDiv(BigDecimal a, BigDecimal b) {
        if(b.signum() == 0) {
            throw divByZero();
        }

        return a.divide(b, divScale(a, b), RoundingMode.HALF_UP);
    }

    private static BigDecimal numericMod(BigDecimal a, BigDecimal b) {
        if(b.signum() == 0) {
            throw divByZero();
        }

        return a.remainder(b);
    }

    private static BigDecimal numericPow(BigDecimal a, BigDecimal b) {
        if(b.scale() <= 0 || b.stripTrailingZeros().scale() <= 0) {
            int e = b.intValueExact();
            if(e >= 0) {
                return a.pow(e);
            }

            return BigDecimal.ONE.divide(a.pow(-e), 16, RoundingMode.HALF_UP);
        }

        return new BigDecimal(Math.pow(a.doubleValue(), b.doubleValue()), MathContext.DECIMAL64);
    }

    private static int weight(BigDecimal v) {
        if(v.signum() == 0) {
            return 0;
        }

        int exp10 = v.precision() - v.scale() - 1;

        return Math.floorDiv(exp10, 4);
    }

    private static int firstDigit(BigDecimal v, int weight) {
        if(v.signum() == 0) {
            return 0;
        }

        return v.abs().movePointLeft(weight * 4).intValue();
    }

    static int divScale(BigDecimal a, BigDecimal b) {
        int w1 = weight(a);
        int w2 = weight(b);
        int qweight = w1 - w2;
        if(firstDigit(a, w1) <= firstDigit(b, w2)) {
            qweight--;
        }

        int rscale = 16 - qweight * 4;
        rscale = Math.max(rscale, Math.max(a.scale(), 0));
        rscale = Math.max(rscale, Math.max(b.scale(), 0));

        return Math.min(rscale, 1000);
    }

    static Object negate(Type type, Object v) {
        if(type.isInteger()) {
            return intOp('-', type, 0, (Long) v);
        }

        if(type.isFloat()) {
            return -(Double) v;
        }

        if(type == Type.NUMERIC) {
            return ((BigDecimal) v).negate();
        }

        throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator does not exist: - " + type.sqlName);
    }
}
