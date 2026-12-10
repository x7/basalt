package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Aggregate extends Plan {
    record SortSpec(Expr expr, boolean desc, boolean nullsFirst) {
    }

    record Call(String fn, Expr arg, Expr sep, boolean distinct, Type type, List<SortSpec> order, Expr filter) {
        Call(String fn, Expr arg, Expr sep, boolean distinct, Type type) {
            this(fn, arg, sep, distinct, type, List.of(), null);
        }

        Call with(List<SortSpec> o, Expr f) {
            return new Call(fn, arg, sep, distinct, type, o, f);
        }
    }

    final Plan input;
    final List<Expr> groups;
    final List<Call> calls;

    Aggregate(Plan input, List<Expr> groups, List<Call> calls, List<OutCol> cols) {
        super(cols);
        this.input = input;
        this.groups = groups;
        this.calls = calls;
    }

    static Type resultType(String fn, Type arg) {
        return switch(fn) {
            case "count" -> Type.INT8;
            case "sum" -> sumType(arg);
            case "avg" -> arg.isFloat() ? Type.FLOAT8 : checkNumeric(fn, arg, Type.NUMERIC);
            case "bool_and", "bool_or", "every" -> Type.BOOL;
            case "string_agg" -> Type.TEXT;
            default -> arg;
        };
    }

    private static Type sumType(Type arg) {
        if(arg == Type.INT2 || arg == Type.INT4) {
            return Type.INT8;
        }

        if(arg == Type.FLOAT4) {
            return Type.FLOAT4;
        }

        if(arg == Type.FLOAT8) {
            return Type.FLOAT8;
        }

        return checkNumeric("sum", arg, Type.NUMERIC);
    }

    private static Type checkNumeric(String fn, Type arg, Type out) {
        if(!arg.isNumeric()) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + fn + "(" + arg.sqlName + ") does not exist");
        }

        return out;
    }

    abstract static class Acc {
        Set<Object> seen;

        abstract void add(Object v);

        abstract Object result();

        void feed(Object v) {
            if(seen != null && !seen.add(Values.normalizeKey(v))) {
                return;
            }

            add(v);
        }

        void feedWithSep(Object v, String sep) {
            if(this instanceof StringAgg sa) {
                sa.pendingSep = sep;
            }

            feed(v);
        }
    }

    static final class Count extends Acc {
        long n;

        @Override
        void add(Object v) {
            n++;
        }

        @Override
        Object result() {
            return n;
        }
    }

    static final class Sum extends Acc {
        final Type type;
        final boolean avg;
        long lsum;
        BigDecimal dsum;
        double fsum;
        long n;

        Sum(Type type, boolean avg) {
            this.type = type;
            this.avg = avg;
        }

        @Override
        void add(Object v) {
            n++;
            if(v instanceof Double d) {
                fsum += d;
                return;
            }

            if(v instanceof Long l && dsum == null) {
                addLong(l);
                return;
            }

            BigDecimal d = Values.toDecimal(v);
            dsum = dsum == null ? d.add(BigDecimal.valueOf(lsum)) : dsum.add(d);
            lsum = 0;
        }

        private void addLong(long l) {
            long r = lsum + l;
            if(((lsum ^ r) & (l ^ r)) < 0) {
                dsum = BigDecimal.valueOf(lsum).add(BigDecimal.valueOf(l));
                lsum = 0;

                return;
            }

            lsum = r;
        }

        @Override
        Object result() {
            if(n == 0) {
                return null;
            }

            if(type.isFloat()) {
                return avg ? fsum / n : fsum;
            }

            BigDecimal total = dsum == null ? BigDecimal.valueOf(lsum) : dsum.add(BigDecimal.valueOf(lsum));
            if(avg) {
                return Arith.numericDiv(total, BigDecimal.valueOf(n));
            }

            if(type == Type.INT8) {
                return Values.checkInt(total.longValueExact(), Type.INT8);
            }

            return total;
        }
    }

    static final class MinMax extends Acc {
        final boolean max;
        Object best;

        MinMax(boolean max) {
            this.max = max;
        }

        @Override
        void add(Object v) {
            if(best == null || (Values.compare(v, best) > 0) == max) {
                best = v;
            }
        }

        @Override
        Object result() {
            return best;
        }
    }

    static final class Bool extends Acc {
        final boolean and;
        Boolean val;

        Bool(boolean and) {
            this.and = and;
        }

        @Override
        void add(Object v) {
            boolean b = (Boolean) v;
            val = val == null ? b : and ? val && b : val || b;
        }

        @Override
        Object result() {
            return val;
        }
    }

    static final class StringAgg extends Acc {
        StringBuilder sb;
        String pendingSep;

        @Override
        void add(Object v) {
            if(sb != null && pendingSep != null) {
                sb.append(pendingSep);
            }

            if(sb == null) {
                sb = new StringBuilder();
            }

            sb.append((String) v);
        }

        @Override
        Object result() {
            return sb == null ? null : sb.toString();
        }
    }

    static final class Ordered extends Acc {
        final Acc inner;
        final java.util.Comparator<Object[]> cmp;
        final List<Object[]> held = new ArrayList<>();

        Ordered(Acc inner, List<SortSpec> order) {
            this.inner = inner;
            List<Ops.Sort.Key> keys = new ArrayList<>();
            for(int i = 0; i < order.size(); i++) {
                keys.add(new Ops.Sort.Key(i + 2, order.get(i).desc(), order.get(i).nullsFirst()));
            }

            this.cmp = Ops.Sort.comparator(keys);
        }

        @Override
        void add(Object v) {
            throw new IllegalStateException();
        }

        void hold(Object[] entry) {
            held.add(entry);
        }

        @Override
        Object result() {
            held.sort(cmp);
            for(Object[] e : held) {
                inner.feedWithSep(e[0], (String) e[1]);
            }

            return inner.result();
        }
    }

    private Acc newAcc(Call c) {
        Acc a = baseAcc(c);
        if(c.order().isEmpty()) {
            return a;
        }

        return new Ordered(a, c.order());
    }

    private Acc baseAcc(Call c) {
        Acc a = switch(c.fn()) {
            case "count" -> new Count();
            case "sum" -> new Sum(c.type(), false);
            case "avg" -> new Sum(c.type(), true);
            case "min" -> new MinMax(false);
            case "max" -> new MinMax(true);
            case "bool_and", "every" -> new Bool(true);
            case "bool_or" -> new Bool(false);
            case "string_agg" -> new StringAgg();
            default -> throw new IllegalStateException(c.fn());
        };
        if(c.distinct()) {
            a.seen = new HashSet<>();
        }

        return a;
    }

    private Acc[] newGroup() {
        Acc[] accs = new Acc[calls.size()];
        for(int i = 0; i < accs.length; i++) {
            accs[i] = newAcc(calls.get(i));
        }

        return accs;
    }

    private void accumulate(Acc[] accs, Object[] row, Ctx ctx) {
        for(int i = 0; i < accs.length; i++) {
            Call c = calls.get(i);
            if(c.filter() != null && !Expr.truthy(c.filter().eval(row, ctx))) {
                continue;
            }

            if(c.arg() == null) {
                accs[i].add(Boolean.TRUE);
                continue;
            }

            Object v = c.arg().eval(row, ctx);
            if(v == null) {
                continue;
            }

            String sep = c.sep() == null ? null : (String) c.sep().eval(row, ctx);
            if(accs[i] instanceof Ordered o) {
                o.hold(entry(c, v, sep, row, ctx));
                continue;
            }

            accs[i].feedWithSep(v, sep);
        }
    }

    private static Object[] entry(Call c, Object v, String sep, Object[] row, Ctx ctx) {
        Object[] e = new Object[c.order().size() + 2];
        e[0] = v;
        e[1] = sep;
        for(int k = 0; k < c.order().size(); k++) {
            e[k + 2] = c.order().get(k).expr().eval(row, ctx);
        }

        return e;
    }

    private record Group(Object[] keys, Acc[] accs) {
    }

    @Override
    public RowIter open(Ctx ctx) {
        Map<Object, Group> table = new LinkedHashMap<>();
        Object[] noKey = new Object[0];
        if(groups.isEmpty()) {
            table.put(List.of(), new Group(noKey, newGroup()));
        }

        RowIter in = input.open(ctx);
        try {
            for(Object[] r = in.next(); r != null; r = in.next()) {
                Group g = groupOf(table, r, ctx);
                accumulate(g.accs(), r, ctx);
            }
        } finally {
            in.close();
        }

        List<Object[]> out = new ArrayList<>(table.size());
        for(Group g : table.values()) {
            out.add(finish(g));
        }

        return of(out);
    }

    private Group groupOf(Map<Object, Group> table, Object[] r, Ctx ctx) {
        if(groups.isEmpty()) {
            return table.get(List.of());
        }

        Object[] keys = new Object[groups.size()];
        Object[] norm = new Object[keys.length];
        for(int i = 0; i < keys.length; i++) {
            keys[i] = groups.get(i).eval(r, ctx);
            norm[i] = Values.normalizeKey(keys[i]);
        }

        return table.computeIfAbsent(Arrays.asList(norm), k -> new Group(keys, newGroup()));
    }

    private Object[] finish(Group g) {
        Object[] row = new Object[groups.size() + calls.size()];
        System.arraycopy(g.keys(), 0, row, 0, g.keys().length);
        for(int i = 0; i < calls.size(); i++) {
            row[groups.size() + i] = g.accs()[i].result();
        }

        return row;
    }

    @Override
    protected String label() {
        return groups.isEmpty() ? "Aggregate" : "HashAggregate";
    }

    @Override
    protected List<Plan> children() {
        return List.of(input);
    }
}
