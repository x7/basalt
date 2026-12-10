package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public interface Expr {
    Object eval(Object[] row, Ctx ctx);

    Type type();

    default int typmod() {
        return -1;
    }

    default boolean isConst() {
        return false;
    }

    static boolean truthy(Object v) {
        return v instanceof Boolean b && b;
    }

    record Const(Object value, Type type, int typmod) implements Expr {
        public Const(Object value, Type type) {
            this(value, type, -1);
        }

        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return value;
        }

        @Override
        public boolean isConst() {
            return true;
        }
    }

    record Param(int index, Type type) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return ctx.params[index];
        }

        @Override
        public boolean isConst() {
            return true;
        }
    }

    record Col(int index, Type type, int typmod, String name) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return row[index];
        }
    }

    record Cast(Expr arg, Type type, int typmod, boolean explicit) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return Values.cast(arg.eval(row, ctx), arg.type(), type, typmod, explicit);
        }

        @Override
        public boolean isConst() {
            return arg.isConst();
        }
    }

    record Arith(char op, Expr l, Expr r, Type type) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object a = l.eval(row, ctx);
            if(a == null) {
                return null;
            }

            Object b = r.eval(row, ctx);
            if(b == null) {
                return null;
            }

            if(type == Type.INT4 && a instanceof Long x && b instanceof Long y && op == '+') {
                long s = x + y;
                if(s > Integer.MAX_VALUE || s < Integer.MIN_VALUE) {
                    throw new SqlException(SqlException.OUT_OF_RANGE, "integer out of range");
                }

                return s;
            }

            return basalt.exec.Arith.apply(op, type, a, b);
        }

        @Override
        public boolean isConst() {
            return l.isConst() && r.isConst();
        }
    }

    record Neg(Expr arg) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object v = arg.eval(row, ctx);

            return v == null ? null : basalt.exec.Arith.negate(arg.type(), v);
        }

        @Override
        public Type type() {
            return arg.type();
        }

        @Override
        public boolean isConst() {
            return arg.isConst();
        }
    }

    record Cmp(String op, Expr l, Expr r) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object a = l.eval(row, ctx);
            if(a == null) {
                return null;
            }

            Object b = r.eval(row, ctx);
            if(b == null) {
                return null;
            }

            int c = Values.compare(a, b);

            return switch(op) {
                case "=" -> c == 0;
                case "<>" -> c != 0;
                case "<" -> c < 0;
                case "<=" -> c <= 0;
                case ">" -> c > 0;
                default -> c >= 0;
            };
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }

        @Override
        public boolean isConst() {
            return l.isConst() && r.isConst();
        }
    }

    record Distinct(Expr l, Expr r, boolean not) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object a = l.eval(row, ctx);
            Object b = r.eval(row, ctx);
            boolean same = a == null || b == null ? a == b : Values.compare(a, b) == 0;

            return not == same;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record And(List<Expr> args) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            boolean sawNull = false;
            for(Expr e : args) {
                Object v = e.eval(row, ctx);
                if(v == null) {
                    sawNull = true;
                    continue;
                }

                if(!(Boolean) v) {
                    return Boolean.FALSE;
                }
            }

            return sawNull ? null : Boolean.TRUE;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record Or(List<Expr> args) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            boolean sawNull = false;
            for(Expr e : args) {
                Object v = e.eval(row, ctx);
                if(v == null) {
                    sawNull = true;
                    continue;
                }

                if((Boolean) v) {
                    return Boolean.TRUE;
                }
            }

            return sawNull ? null : Boolean.FALSE;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record Not(Expr arg) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object v = arg.eval(row, ctx);

            return v == null ? null : !(Boolean) v;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record IsNull(Expr arg, boolean not) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return (arg.eval(row, ctx) == null) != not;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record IsBool(Expr arg, boolean value, boolean not) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object v = arg.eval(row, ctx);
            boolean match = v != null && (Boolean) v == value;

            return match != not;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    final class Like implements Expr {
        final Expr arg;
        final Expr pattern;
        final boolean ci;
        final boolean not;
        private final Pattern fixed;

        public Like(Expr arg, Expr pattern, boolean ci, boolean not) {
            this.arg = arg;
            this.pattern = pattern;
            this.ci = ci;
            this.not = not;
            this.fixed = pattern instanceof Const c && c.value() != null ? compile((String) c.value(), ci) : null;
        }

        static Pattern compile(String like, boolean ci) {
            StringBuilder sb = new StringBuilder();
            for(int i = 0; i < like.length(); i++) {
                char c = like.charAt(i);
                if(c == '\\' && i + 1 < like.length()) {
                    sb.append(Pattern.quote(String.valueOf(like.charAt(++i))));
                    continue;
                }

                sb.append(c == '%' ? ".*" : c == '_' ? "." : Pattern.quote(String.valueOf(c)));
            }

            int flags = Pattern.DOTALL | (ci ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);

            return Pattern.compile(sb.toString(), flags);
        }

        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object v = arg.eval(row, ctx);
            if(v == null) {
                return null;
            }

            Pattern p = fixed;
            if(p == null) {
                Object pv = pattern.eval(row, ctx);
                if(pv == null) {
                    return null;
                }

                p = compile((String) pv, ci);
            }

            return p.matcher((String) v).matches() != not;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    final class InList implements Expr {
        final Expr arg;
        final List<Expr> items;
        final boolean not;
        private final Set<Object> constants;
        private final boolean hasNull;

        public InList(Expr arg, List<Expr> items, boolean not) {
            this.arg = arg;
            this.items = items;
            this.not = not;
            boolean allConst = items.stream().allMatch(e -> e instanceof Const);
            this.constants = allConst ? new HashSet<>() : null;
            boolean nulls = false;
            for(Expr e : items) {
                if(allConst && ((Const) e).value() == null) {
                    nulls = true;
                    continue;
                }

                if(allConst) {
                    constants.add(Values.normalizeKey(((Const) e).value()));
                }
            }

            this.hasNull = nulls;
        }

        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object v = arg.eval(row, ctx);
            if(v == null) {
                return null;
            }

            if(constants != null) {
                boolean found = constants.contains(Values.normalizeKey(v));
                if(found) {
                    return !not;
                }

                return hasNull ? null : not;
            }

            return scan(v, row, ctx);
        }

        private Object scan(Object v, Object[] row, Ctx ctx) {
            boolean sawNull = false;
            for(Expr e : items) {
                Object x = e.eval(row, ctx);
                if(x == null) {
                    sawNull = true;
                    continue;
                }

                if(Values.compare(v, x) == 0) {
                    return !not;
                }
            }

            return sawNull ? null : not;
        }

        @Override
        public Type type() {
            return Type.BOOL;
        }
    }

    record Case(List<Expr> conds, List<Expr> results, Expr otherwise, Type type) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            for(int i = 0; i < conds.size(); i++) {
                if(truthy(conds.get(i).eval(row, ctx))) {
                    return results.get(i).eval(row, ctx);
                }
            }

            return otherwise == null ? null : otherwise.eval(row, ctx);
        }
    }

    record Concat(Expr l, Expr r) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object a = l.eval(row, ctx);
            Object b = r.eval(row, ctx);
            if(a == null || b == null) {
                return null;
            }

            return text(a, l.type()) + text(b, r.type());
        }

        private static String text(Object v, Type t) {
            return v instanceof String s ? s : Values.format(v, t);
        }

        @Override
        public Type type() {
            return Type.TEXT;
        }
    }

    record Call(Functions.Fn fn, List<Expr> args, Type type) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            Object[] vals = new Object[args.size()];
            for(int i = 0; i < vals.length; i++) {
                vals[i] = args.get(i).eval(row, ctx);
                if(vals[i] == null && fn.strict()) {
                    return null;
                }
            }

            return fn.impl().apply(vals, ctx, this);
        }
    }

    record OuterCol(int depth, int index, Type type, int typmod) implements Expr {
        @Override
        public Object eval(Object[] row, Ctx ctx) {
            return ctx.outer.get(ctx.outer.size() - depth)[index];
        }
    }

    record SubSelect(Plan plan, Type type, int kind, Expr arg, boolean not, boolean correlated) implements Expr {
        static final int SCALAR = 0;
        static final int EXISTS = 1;
        static final int IN = 2;

        private record InSet(Set<Object> values, boolean hasNull) {
        }

        @Override
        public Object eval(Object[] row, Ctx ctx) {
            if(kind == IN && !correlated) {
                return inHashed(arg.eval(row, ctx), ctx);
            }

            List<Object[]> rows = rows(row, ctx);
            if(kind == EXISTS) {
                return rows.isEmpty() == not;
            }

            if(kind == SCALAR) {
                if(rows.size() > 1) {
                    throw new SqlException(SqlException.CARDINALITY, "more than one row returned by a subquery used as an expression");
                }

                return rows.isEmpty() ? null : rows.get(0)[0];
            }

            return in(arg.eval(row, ctx), rows);
        }

        private Object inHashed(Object v, Ctx ctx) {
            InSet set = (InSet) ctx.cache.get(this);
            if(set == null) {
                set = buildSet(plan.collect(ctx));
                ctx.cache.put(this, set);
            }

            if(v == null) {
                return set.values().isEmpty() && !set.hasNull() ? not : null;
            }

            if(set.values().contains(Values.normalizeKey(v))) {
                return !not;
            }

            return set.hasNull() ? null : not;
        }

        private static InSet buildSet(List<Object[]> rows) {
            Set<Object> vals = new HashSet<>();
            boolean nulls = false;
            for(Object[] r : rows) {
                if(r[0] == null) {
                    nulls = true;
                    continue;
                }

                vals.add(Values.normalizeKey(r[0]));
            }

            return new InSet(vals, nulls);
        }

        private Object in(Object v, List<Object[]> rows) {
            if(v == null) {
                return rows.isEmpty() ? not : null;
            }

            boolean sawNull = false;
            for(Object[] r : rows) {
                if(r[0] == null) {
                    sawNull = true;
                    continue;
                }

                if(Values.compare(v, r[0]) == 0) {
                    return !not;
                }
            }

            return sawNull ? null : not;
        }

        @SuppressWarnings("unchecked")
        private List<Object[]> rows(Object[] row, Ctx ctx) {
            if(correlated) {
                ctx.outer.add(row);
                try {
                    return limited(ctx);
                } finally {
                    ctx.outer.remove(ctx.outer.size() - 1);
                }
            }

            Object hit = ctx.cache.get(this);
            if(hit != null) {
                return (List<Object[]>) hit;
            }

            List<Object[]> rows = limited(ctx);
            ctx.cache.put(this, rows);

            return rows;
        }

        private static List<Object[]> take(Plan.RowIter it, int max) {
            List<Object[]> out = new java.util.ArrayList<>(max);
            while(out.size() < max) {
                Object[] r = it.next();
                if(r == null) {
                    break;
                }

                out.add(r);
            }

            return out;
        }

        private List<Object[]> limited(Ctx ctx) {
            if(kind == IN) {
                return plan.collect(ctx);
            }

            Plan.RowIter it = plan.open(ctx);
            List<Object[]> out;
            try {
                out = take(it, kind == EXISTS ? 1 : 2);
            } finally {
                it.close();
            }

            return out;
        }
    }
}
