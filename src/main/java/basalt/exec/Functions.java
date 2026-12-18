package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class Functions {
    public interface Impl {
        Object apply(Object[] a, Ctx ctx, Expr.Call call);
    }

    public record Fn(String name, Impl impl, boolean strict) {
    }

    private Functions() {
    }

    static Expr resolve(String name, List<Expr> args, Binder b) {
        Expr r = resolveText(name, args, b);
        if(r != null) {
            return r;
        }

        r = resolveMath(name, args, b);
        if(r != null) {
            return r;
        }

        r = resolveTime(name, args, b);
        if(r != null) {
            return r;
        }

        r = resolveMisc(name, args, b);
        if(r != null) {
            return r;
        }

        throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + name + "(" + argTypes(args) + ") does not exist");
    }

    private static String argTypes(List<Expr> args) {
        StringBuilder sb = new StringBuilder();
        for(Expr e : args) {
            if(sb.length() > 0) {
                sb.append(", ");
            }

            sb.append(e.type().sqlName);
        }

        return sb.toString();
    }

    private static void arity(String name, List<Expr> args, int min, int max) {
        if(args.size() < min || args.size() > max) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + name + "(" + argTypes(args) + ") does not exist");
        }
    }

    private static Expr call(String name, Impl impl, List<Expr> args, Type type) {
        return new Expr.Call(new Fn(name, impl, true), args, type);
    }

    private static List<Expr> asText(List<Expr> args, Binder b) {
        return args.stream().map(e -> b.coerce(e, Type.TEXT, -1)).toList();
    }

    private static String s(Object v) {
        return (String) v;
    }

    private static long i(Object v) {
        return (Long) v;
    }

    private static Expr resolveText(String name, List<Expr> args, Binder b) {
        return switch(name) {
            case "lower" -> text1(name, args, b, v -> s(v).toLowerCase(Locale.ROOT));
            case "upper" -> text1(name, args, b, v -> s(v).toUpperCase(Locale.ROOT));
            case "reverse" -> text1(name, args, b, v -> new StringBuilder(s(v)).reverse().toString());
            case "initcap" -> text1(name, args, b, v -> initcap(s(v)));
            case "md5" -> text1(name, args, b, v -> md5(s(v)));
            case "length", "char_length", "character_length" -> length(name, args, b);
            case "octet_length" -> intOf(name, args, b, v -> (long) s(v).getBytes(StandardCharsets.UTF_8).length);
            case "ascii" -> intOf(name, args, b, v -> s(v).isEmpty() ? 0L : (long) s(v).codePointAt(0));
            case "substr", "substring" -> substr(args, b);
            case "strpos", "position" -> textN(name, args, b, 2, 2, Type.INT4, a -> (long) (s(a[0]).indexOf(s(a[1])) + 1));
            case "starts_with" -> textN(name, args, b, 2, 2, Type.BOOL, a -> s(a[0]).startsWith(s(a[1])));
            case "replace" -> textN(name, args, b, 3, 3, Type.TEXT, a -> s(a[0]).replace(s(a[1]), s(a[2])));
            case "btrim", "trim" -> textN(name, args, b, 1, 2, Type.TEXT, a -> trim(s(a[0]), a.length > 1 ? s(a[1]) : " ", true, true));
            case "ltrim" -> textN(name, args, b, 1, 2, Type.TEXT, a -> trim(s(a[0]), a.length > 1 ? s(a[1]) : " ", true, false));
            case "rtrim" -> textN(name, args, b, 1, 2, Type.TEXT, a -> trim(s(a[0]), a.length > 1 ? s(a[1]) : " ", false, true));
            case "split_part" -> splitPart(args, b);
            case "left", "right", "repeat" -> textInt(name, args, b);
            case "lpad", "rpad" -> pad(name, args, b);
            case "concat" -> concat(args, b, false);
            case "concat_ws" -> concat(args, b, true);
            case "chr" -> chr(args, b);
            case "to_hex" -> toHex(args, b);
            default -> null;
        };
    }

    private interface F1 {
        Object f(Object v);
    }

    private interface FN {
        Object f(Object[] a);
    }

    private static Expr length(String name, List<Expr> args, Binder b) {
        if(args.size() == 1 && args.get(0).type() == Type.BYTEA) {
            return call(name, (a, c, e) -> (long) ((byte[]) a[0]).length, args, Type.INT4);
        }

        Expr arg = args.size() == 1 && args.get(0).type() == Type.BPCHAR ? b.cast(args.get(0), Type.TEXT, -1, false) : null;
        List<Expr> conv = arg == null ? args : List.of(arg);

        return intOf(name, conv, b, v -> (long) s(v).codePointCount(0, s(v).length()));
    }

    private static Expr text1(String name, List<Expr> args, Binder b, F1 f) {
        arity(name, args, 1, 1);

        return call(name, (a, c, e) -> f.f(a[0]), asText(args, b), Type.TEXT);
    }

    private static Expr intOf(String name, List<Expr> args, Binder b, F1 f) {
        arity(name, args, 1, 1);

        return call(name, (a, c, e) -> f.f(a[0]), asText(args, b), Type.INT4);
    }

    private static Expr textN(String name, List<Expr> args, Binder b, int min, int max, Type out, FN f) {
        arity(name, args, min, max);

        return call(name, (a, c, e) -> f.f(a), asText(args, b), out);
    }

    private static String initcap(String v) {
        StringBuilder sb = new StringBuilder(v.length());
        boolean start = true;
        for(char ch : v.toCharArray()) {
            sb.append(start ? Character.toUpperCase(ch) : Character.toLowerCase(ch));
            start = !Character.isLetterOrDigit(ch);
        }

        return sb.toString();
    }

    private static String md5(String v) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(v.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(d);
        } catch(NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Expr substr(List<Expr> args, Binder b) {
        arity("substr", args, 2, 3);
        List<Expr> conv = List.of(b.coerce(args.get(0), Type.TEXT, -1), b.coerce(args.get(1), Type.INT8, -1));
        if(args.size() == 3) {
            conv = List.of(conv.get(0), conv.get(1), b.coerce(args.get(2), Type.INT8, -1));
        }

        return call("substr", (a, c, e) -> substr(s(a[0]), i(a[1]), a.length > 2 ? i(a[2]) : Long.MAX_VALUE / 4), conv, Type.TEXT);
    }

    static String substr(String v, long start, long count) {
        if(count < 0) {
            throw new SqlException(SqlException.INVALID_PARAMETER, "negative substring length not allowed");
        }

        int len = v.codePointCount(0, v.length());
        long from = Math.max(start, 1);
        long to = Math.min(start + count, len + 1L);
        if(to <= from) {
            return "";
        }

        int a = v.offsetByCodePoints(0, (int) from - 1);
        int z = v.offsetByCodePoints(0, (int) to - 1);

        return v.substring(a, z);
    }

    private static String trim(String v, String chars, boolean left, boolean right) {
        int a = 0;
        int z = v.length();
        while(left && a < z && chars.indexOf(v.charAt(a)) >= 0) {
            a++;
        }

        while(right && z > a && chars.indexOf(v.charAt(z - 1)) >= 0) {
            z--;
        }

        return v.substring(a, z);
    }

    private static Expr splitPart(List<Expr> args, Binder b) {
        arity("split_part", args, 3, 3);
        List<Expr> conv = List.of(b.coerce(args.get(0), Type.TEXT, -1), b.coerce(args.get(1), Type.TEXT, -1), b.coerce(args.get(2), Type.INT8, -1));

        return call("split_part", (a, c, e) -> splitPart(s(a[0]), s(a[1]), i(a[2])), conv, Type.TEXT);
    }

    private static String splitPart(String v, String delim, long n) {
        if(n == 0) {
            throw new SqlException(SqlException.INVALID_PARAMETER, "field position must not be zero");
        }

        String[] parts = delim.isEmpty() ? new String[] { v } : v.split(java.util.regex.Pattern.quote(delim), -1);
        long idx = n > 0 ? n - 1 : parts.length + n;
        if(idx < 0 || idx >= parts.length) {
            return "";
        }

        return parts[(int) idx];
    }

    private static Expr textInt(String name, List<Expr> args, Binder b) {
        arity(name, args, 2, 2);
        List<Expr> conv = List.of(b.coerce(args.get(0), Type.TEXT, -1), b.coerce(args.get(1), Type.INT8, -1));
        Impl impl = switch(name) {
            case "left" -> (a, c, e) -> leftOf(s(a[0]), i(a[1]));
            case "right" -> (a, c, e) -> rightOf(s(a[0]), i(a[1]));
            default -> (a, c, e) -> s(a[0]).repeat((int) Math.max(0, i(a[1])));
        };

        return call(name, impl, conv, Type.TEXT);
    }

    private static String leftOf(String v, long n) {
        int len = v.codePointCount(0, v.length());
        long keep = n >= 0 ? Math.min(n, len) : Math.max(0, len + n);

        return v.substring(0, v.offsetByCodePoints(0, (int) keep));
    }

    private static String rightOf(String v, long n) {
        int len = v.codePointCount(0, v.length());
        long keep = n >= 0 ? Math.min(n, len) : Math.max(0, len + n);

        return v.substring(v.offsetByCodePoints(0, (int) (len - keep)));
    }

    private static Expr pad(String name, List<Expr> args, Binder b) {
        arity(name, args, 2, 3);
        Expr fill = args.size() > 2 ? b.coerce(args.get(2), Type.TEXT, -1) : new Expr.Const(" ", Type.TEXT);
        List<Expr> conv = List.of(b.coerce(args.get(0), Type.TEXT, -1), b.coerce(args.get(1), Type.INT8, -1), fill);
        boolean leftSide = name.equals("lpad");

        return call(name, (a, c, e) -> pad(s(a[0]), i(a[1]), s(a[2]), leftSide), conv, Type.TEXT);
    }

    private static String pad(String v, long n, String fill, boolean leftSide) {
        int len = v.codePointCount(0, v.length());
        if(n <= len) {
            return leftOf(v, Math.max(0, n));
        }

        if(fill.isEmpty()) {
            return v;
        }

        StringBuilder p = new StringBuilder();
        while(p.length() < n - len) {
            p.append(fill);
        }

        p.setLength((int) (n - len));

        return leftSide ? p + v : v + p;
    }

    private static Expr concat(List<Expr> args, Binder b, boolean ws) {
        List<Expr> conv = args.stream().map(e -> outputText(e, b)).toList();
        Fn fn = new Fn(ws ? "concat_ws" : "concat", (a, c, e) -> concat(a, ws), false);

        return new Expr.Call(fn, conv, Type.TEXT);
    }

    private static Expr outputText(Expr arg, Binder b) {
        if(arg.type() != Type.BOOL) {
            return b.cast(arg, Type.TEXT, -1, true);
        }

        Fn out = new Fn("boolout", (a, c, e) -> Values.format(a[0], Type.BOOL), true);

        return new Expr.Call(out, List.of(arg), Type.TEXT);
    }

    private static Object concat(Object[] a, boolean ws) {
        if(ws && a.length > 0 && a[0] == null) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for(int k = ws ? 1 : 0; k < a.length; k++) {
            if(a[k] == null) {
                continue;
            }

            if(ws && !first) {
                sb.append((String) a[0]);
            }

            sb.append((String) a[k]);
            first = false;
        }

        return sb.toString();
    }

    private static Expr chr(List<Expr> args, Binder b) {
        arity("chr", args, 1, 1);

        return call("chr", (a, c, e) -> new String(Character.toChars((int) i(a[0]))), List.of(b.coerce(args.get(0), Type.INT8, -1)), Type.TEXT);
    }

    private static Expr toHex(List<Expr> args, Binder b) {
        arity("to_hex", args, 1, 1);

        return call("to_hex", (a, c, e) -> Long.toHexString(i(a[0])), List.of(b.coerce(args.get(0), Type.INT8, -1)), Type.TEXT);
    }

    private static Expr resolveMath(String name, List<Expr> args, Binder b) {
        return switch(name) {
            case "abs" -> sameNumeric(name, args, Functions::abs);
            case "ceil", "ceiling" -> roundLike(name, args, RoundingMode.CEILING);
            case "floor" -> roundLike(name, args, RoundingMode.FLOOR);
            case "round" -> round(args, b, RoundingMode.HALF_UP);
            case "trunc" -> round(args, b, RoundingMode.DOWN);
            case "sign" -> sameNumeric(name, args, Functions::sign);
            case "mod" -> mod(args, b);
            case "sqrt", "exp", "ln", "log", "log10", "cbrt", "sin", "cos", "tan", "radians", "degrees" -> floatFn(name, args, b);
            case "power", "pow" -> power(args, b);
            case "pi" -> call(name, (a, c, e) -> Math.PI, List.of(), Type.FLOAT8);
            case "random" -> new Expr.Call(new Fn(name, (a, c, e) -> ThreadLocalRandom.current().nextDouble(), false), List.of(), Type.FLOAT8);
            case "greatest", "least" -> extreme(name, args, b);
            default -> null;
        };
    }

    private static Expr sameNumeric(String name, List<Expr> args, java.util.function.BinaryOperator<Object> f) {
        arity(name, args, 1, 1);
        Type t = args.get(0).type() == Type.UNKNOWN ? Type.FLOAT8 : args.get(0).type();
        if(!t.isNumeric()) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + name + "(" + t.sqlName + ") does not exist");
        }

        return call(name, (a, c, e) -> f.apply(a[0], null), args, t);
    }

    private static Object abs(Object v, Object unused) {
        if(v instanceof Long l) {
            if(l == Long.MIN_VALUE) {
                throw new SqlException(SqlException.OUT_OF_RANGE, "bigint out of range");
            }

            return Math.abs(l);
        }

        if(v instanceof Double d) {
            return Math.abs(d);
        }

        return ((BigDecimal) v).abs();
    }

    private static Object sign(Object v, Object unused) {
        if(v instanceof Long l) {
            return (long) Long.signum(l);
        }

        if(v instanceof Double d) {
            return Math.signum(d);
        }

        return BigDecimal.valueOf(((BigDecimal) v).signum());
    }

    private static Expr roundLike(String name, List<Expr> args, RoundingMode mode) {
        arity(name, args, 1, 1);
        Type t = args.get(0).type();
        if(t.isInteger()) {
            t = Type.NUMERIC;
        }

        Type out = t;

        return call(name, (a, c, e) -> roundValue(a[0], 0, mode, out), args, out);
    }

    private static Expr round(List<Expr> args, Binder b, RoundingMode mode) {
        arity(mode == RoundingMode.DOWN ? "trunc" : "round", args, 1, 2);
        Type t = args.get(0).type();
        if(args.size() == 2 || !t.isFloat()) {
            Expr v = b.coerce(args.get(0), Type.NUMERIC, -1);
            Expr places = args.size() == 2 ? b.coerce(args.get(1), Type.INT8, -1) : new Expr.Const(0L, Type.INT8);

            return call("round", (a, c, e) -> roundValue(a[0], (int) i(a[1]), mode, Type.NUMERIC), List.of(v, places), Type.NUMERIC);
        }

        RoundingMode m = mode == RoundingMode.HALF_UP ? RoundingMode.HALF_EVEN : mode;

        return call("round", (a, c, e) -> roundValue(a[0], 0, m, Type.FLOAT8), args, Type.FLOAT8);
    }

    private static Object roundValue(Object v, int places, RoundingMode mode, Type out) {
        if(out.isFloat()) {
            double d = (Double) v;
            if(Double.isNaN(d) || Double.isInfinite(d)) {
                return d;
            }

            return new BigDecimal(d).setScale(places, mode).doubleValue();
        }

        BigDecimal ret = Values.toDecimal(v).setScale(places, mode);

        return ret.setScale(Math.max(places, 0));
    }

    private static Expr mod(List<Expr> args, Binder b) {
        arity("mod", args, 2, 2);
        Type t = Arith.widen(b.numericType(args.get(0)), b.numericType(args.get(1)));
        List<Expr> conv = List.of(b.coerce(args.get(0), t, -1), b.coerce(args.get(1), t, -1));

        return call("mod", (a, c, e) -> Arith.apply('%', t, a[0], a[1]), conv, t);
    }

    private static Expr floatFn(String name, List<Expr> args, Binder b) {
        arity(name, args, 1, 1);
        Expr arg = b.coerce(args.get(0), Type.FLOAT8, -1);
        java.util.function.DoubleUnaryOperator f = switch(name) {
            case "sqrt" -> Functions::sqrt;
            case "exp" -> Math::exp;
            case "ln" -> Functions::ln;
            case "log", "log10" -> Math::log10;
            case "cbrt" -> Math::cbrt;
            case "sin" -> Math::sin;
            case "cos" -> Math::cos;
            case "tan" -> Math::tan;
            case "radians" -> Math::toRadians;
            default -> Math::toDegrees;
        };

        return call(name, (a, c, e) -> f.applyAsDouble((Double) a[0]), List.of(arg), Type.FLOAT8);
    }

    private static double sqrt(double d) {
        if(d < 0) {
            throw new SqlException("2201F", "cannot take square root of a negative number");
        }

        return Math.sqrt(d);
    }

    private static double ln(double d) {
        if(d <= 0) {
            throw new SqlException("2201E", d == 0 ? "cannot take logarithm of zero" : "cannot take logarithm of a negative number");
        }

        return Math.log(d);
    }

    private static Expr power(List<Expr> args, Binder b) {
        arity("power", args, 2, 2);
        boolean numeric = args.get(0).type() == Type.NUMERIC || args.get(1).type() == Type.NUMERIC;
        Type t = numeric ? Type.NUMERIC : Type.FLOAT8;
        List<Expr> conv = List.of(b.coerce(args.get(0), t, -1), b.coerce(args.get(1), t, -1));

        return call("power", (a, c, e) -> Arith.apply('^', t, a[0], a[1]), conv, t);
    }

    private static Expr extreme(String name, List<Expr> args, Binder b) {
        if(args.isEmpty()) {
            arity(name, args, 1, 1);
        }

        Type t = b.commonType(args);
        List<Expr> conv = args.stream().map(e -> b.coerce(e, t, -1)).toList();
        boolean max = name.equals("greatest");
        Fn fn = new Fn(name, (a, c, e) -> extreme(a, max), false);

        return new Expr.Call(fn, conv, t);
    }

    private static Object extreme(Object[] a, boolean max) {
        Object best = null;
        for(Object v : a) {
            if(v == null) {
                continue;
            }

            if(best == null || (Values.compare(v, best) > 0) == max) {
                best = v;
            }
        }

        return best;
    }

    private static Expr resolveTime(String name, List<Expr> args, Binder b) {
        return switch(name) {
            case "now", "transaction_timestamp", "statement_timestamp", "clock_timestamp" -> nowFn(name, args);
            case "localtimestamp" -> call(name, (a, c, e) -> LocalDateTime.ofInstant(c.now, ZoneOffset.UTC), List.of(), Type.TIMESTAMP);
            case "current_date" -> call(name, (a, c, e) -> LocalDate.ofInstant(c.now, ZoneOffset.UTC), List.of(), Type.DATE);
            case "date_part", "extract" -> datePart(name, args, b);
            case "date_trunc" -> dateTrunc(args, b);
            case "to_timestamp" -> toTimestamp(args, b);
            default -> null;
        };
    }

    private static Expr nowFn(String name, List<Expr> args) {
        arity(name, args, 0, 0);
        if(name.equals("clock_timestamp")) {
            return new Expr.Call(new Fn(name, (a, c, e) -> Instant.now(), false), List.of(), Type.TIMESTAMPTZ);
        }

        return call(name, (a, c, e) -> c.now, List.of(), Type.TIMESTAMPTZ);
    }

    private static Expr datePart(String name, List<Expr> args, Binder b) {
        arity(name, args, 2, 2);
        Expr field = b.coerce(args.get(0), Type.TEXT, -1);
        Expr src = args.get(1);
        if(!src.type().isTemporal()) {
            src = b.coerce(src, Type.TIMESTAMP, -1);
        }

        boolean numeric = name.equals("extract");

        return call(name, (a, c, e) -> extract(s(a[0]), a[1], numeric), List.of(field, src), numeric ? Type.NUMERIC : Type.FLOAT8);
    }

    private static Object extract(String field, Object v, boolean numeric) {
        LocalDateTime ts = v instanceof LocalDate d ? d.atStartOfDay()
            : v instanceof Instant i ? LocalDateTime.ofInstant(i, ZoneOffset.UTC) : (LocalDateTime) v;
        BigDecimal r = switch(field.toLowerCase(Locale.ROOT)) {
            case "year" -> BigDecimal.valueOf(ts.getYear());
            case "month" -> BigDecimal.valueOf(ts.getMonthValue());
            case "day" -> BigDecimal.valueOf(ts.getDayOfMonth());
            case "hour" -> BigDecimal.valueOf(ts.getHour());
            case "minute" -> BigDecimal.valueOf(ts.getMinute());
            case "second" -> BigDecimal.valueOf(ts.getSecond() * 1_000_000L + ts.getNano() / 1000, 6);
            case "dow" -> BigDecimal.valueOf(ts.getDayOfWeek().getValue() % 7);
            case "isodow" -> BigDecimal.valueOf(ts.getDayOfWeek().getValue());
            case "doy" -> BigDecimal.valueOf(ts.getDayOfYear());
            case "week" -> BigDecimal.valueOf(ts.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
            case "quarter" -> BigDecimal.valueOf((ts.getMonthValue() - 1) / 3 + 1);
            case "epoch" -> BigDecimal.valueOf(Values.micros(ts), 6);
            case "millisecond", "milliseconds" -> BigDecimal.valueOf(ts.getSecond() * 1_000_000L + ts.getNano() / 1000, 3);
            case "microsecond", "microseconds" -> BigDecimal.valueOf(ts.getSecond() * 1_000_000L + ts.getNano() / 1000);
            case "decade" -> BigDecimal.valueOf(Math.floorDiv(ts.getYear(), 10));
            case "century" -> BigDecimal.valueOf((ts.getYear() + 99) / 100);
            default -> throw new SqlException(SqlException.INVALID_PARAMETER, "unit \"" + field + "\" not recognized");
        };
        if(numeric) {
            return r;
        }

        return r.doubleValue();
    }

    private static Expr dateTrunc(List<Expr> args, Binder b) {
        arity("date_trunc", args, 2, 2);
        Expr field = b.coerce(args.get(0), Type.TEXT, -1);
        Expr src = args.get(1).type() == Type.TIMESTAMPTZ ? args.get(1) : b.coerce(args.get(1), Type.TIMESTAMP, -1);
        Type out = src.type();

        return call("date_trunc", (a, c, e) -> truncate(s(a[0]), a[1]), List.of(field, src), out);
    }

    private static Object truncate(String field, Object v) {
        boolean tz = v instanceof Instant;
        LocalDateTime ts = tz ? LocalDateTime.ofInstant((Instant) v, ZoneOffset.UTC) : (LocalDateTime) v;
        LocalDateTime r = switch(field.toLowerCase(Locale.ROOT)) {
            case "microseconds" -> ts.truncatedTo(ChronoUnit.MICROS);
            case "milliseconds" -> ts.truncatedTo(ChronoUnit.MILLIS);
            case "second" -> ts.truncatedTo(ChronoUnit.SECONDS);
            case "minute" -> ts.truncatedTo(ChronoUnit.MINUTES);
            case "hour" -> ts.truncatedTo(ChronoUnit.HOURS);
            case "day" -> ts.truncatedTo(ChronoUnit.DAYS);
            case "week" -> ts.toLocalDate().minusDays(ts.getDayOfWeek().getValue() - 1L).atStartOfDay();
            case "month" -> ts.toLocalDate().withDayOfMonth(1).atStartOfDay();
            case "quarter" -> LocalDate.of(ts.getYear(), ((ts.getMonthValue() - 1) / 3) * 3 + 1, 1).atStartOfDay();
            case "year" -> LocalDate.of(ts.getYear(), 1, 1).atStartOfDay();
            default -> throw new SqlException(SqlException.INVALID_PARAMETER, "unit \"" + field + "\" not recognized");
        };

        return tz ? r.toInstant(ZoneOffset.UTC) : r;
    }

    private static Expr toTimestamp(List<Expr> args, Binder b) {
        arity("to_timestamp", args, 1, 1);
        Expr arg = b.coerce(args.get(0), Type.FLOAT8, -1);

        return call("to_timestamp", (a, c, e) -> Values.fromMicros(Math.round((Double) a[0] * 1_000_000d)), List.of(arg), Type.TIMESTAMPTZ);
    }

    static Expr bitwise(String op, Expr l, Expr r) {
        Type t = l.type();
        boolean narrow = t == Type.INT4 || t == Type.INT2;
        Impl impl = switch(op) {
            case "&" -> (a, c, e) -> i(a[0]) & i(a[1]);
            case "|" -> (a, c, e) -> i(a[0]) | i(a[1]);
            case "#" -> (a, c, e) -> i(a[0]) ^ i(a[1]);
            case "<<" -> (a, c, e) -> narrow ? (long) ((int) i(a[0]) << i(a[1])) : i(a[0]) << i(a[1]);
            case ">>" -> (a, c, e) -> i(a[0]) >> i(a[1]);
            default -> (a, c, e) -> ~i(a[0]);
        };
        List<Expr> args = op.equals("~") ? List.of(l) : List.of(l, r);

        return call(op, impl, args, t);
    }

    private static Expr resolveMisc(String name, List<Expr> args, Binder b) {
        return switch(name) {
            case "coalesce" -> coalesce(args, b);
            case "nullif" -> nullif(args, b);
            case "gen_random_uuid", "uuid_generate_v4" -> new Expr.Call(new Fn(name, (a, c, e) -> UUID.randomUUID(), false), List.of(), Type.UUID);
            case "version" -> call(name, (a, c, e) -> "PostgreSQL 17.0 (Basalt " + basalt.Main.VERSION + ") on x86_64, compiled by Java", List.of(), Type.TEXT);
            case "current_user", "current_role", "session_user" -> call(name, (a, c, e) -> c.session.user(), List.of(), Type.NAME);
            case "current_database", "current_catalog" -> call(name, (a, c, e) -> c.session.database(), List.of(), Type.NAME);
            case "current_schema" -> call(name, (a, c, e) -> "public", List.of(), Type.NAME);
            case "pg_backend_pid" -> call(name, (a, c, e) -> (long) c.session.pid(), List.of(), Type.INT4);
            case "current_setting" -> textN(name, args, b, 1, 2, Type.TEXT, a -> null);
            case "set_config" -> setConfig(args, b);
            case "pg_typeof" -> typeOf(args);
            case "txid_current", "pg_current_xact_id" -> new Expr.Call(new Fn(name, (a, c, e) -> c.session.currentXid(), false), List.of(), Type.INT8);
            default -> null;
        };
    }

    private static Expr coalesce(List<Expr> args, Binder b) {
        if(args.isEmpty()) {
            arity("coalesce", args, 1, 1);
        }

        Type t = b.commonType(args);
        List<Expr> conv = args.stream().map(e -> b.coerce(e, t, -1)).toList();

        return new CoalesceExpr(conv, t);
    }

    record CoalesceExpr(List<Expr> args, Type type) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            for(Expr e : args) {
                Object v = e.eval(row, ctx);
                if(v != null) {
                    return v;
                }
            }

            return null;
        }
    }

    private static Expr nullif(List<Expr> args, Binder b) {
        arity("nullif", args, 2, 2);
        Type t = b.commonType(args);
        List<Expr> conv = args.stream().map(e -> b.coerce(e, t, -1)).toList();
        Fn fn = new Fn("nullif", (a, c, e) -> a[0] != null && a[1] != null && Values.compare(a[0], a[1]) == 0 ? null : a[0], false);

        return new Expr.Call(fn, conv, t);
    }

    private static Expr setConfig(List<Expr> args, Binder b) {
        arity("set_config", args, 3, 3);
        List<Expr> conv = List.of(b.coerce(args.get(0), Type.TEXT, -1), b.coerce(args.get(1), Type.TEXT, -1), b.coerce(args.get(2), Type.BOOL, -1));

        return new Expr.Call(new Fn("set_config", (a, c, e) -> c.session.set(s(a[0]), s(a[1])), false), conv, Type.TEXT);
    }

    private static Expr typeOf(List<Expr> args) {
        arity("pg_typeof", args, 1, 1);
        String t = args.get(0).type().sqlName;

        return new Expr.Const(t, Type.TEXT);
    }
}
