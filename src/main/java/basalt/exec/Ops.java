package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

final class Ops {
    private Ops() {
    }

    static Object key(Object[] row, int[] idx) {
        if(idx.length == 1) {
            return Values.normalizeKey(row[idx[0]]);
        }

        Object[] k = new Object[idx.length];
        for(int i = 0; i < idx.length; i++) {
            k[i] = Values.normalizeKey(row[idx[i]]);
        }

        return Arrays.asList(k);
    }

    static Object rowKey(Object[] row, int width) {
        Object[] k = new Object[width];
        for(int i = 0; i < width; i++) {
            k[i] = Values.normalizeKey(row[i]);
        }

        return Arrays.asList(k);
    }

    static final class ValuesScan extends Plan {
        final List<List<Expr>> rows;

        ValuesScan(List<OutCol> cols, List<List<Expr>> rows) {
            super(cols);
            this.rows = rows;
        }

        @Override
        public RowIter open(Ctx ctx) {
            List<Object[]> out = new ArrayList<>(rows.size());
            for(List<Expr> r : rows) {
                Object[] row = new Object[r.size()];
                for(int i = 0; i < row.length; i++) {
                    row[i] = r.get(i).eval(null, ctx);
                }

                out.add(row);
            }

            return of(out);
        }

        @Override
        protected String label() {
            return rows.size() == 1 && rows.get(0).isEmpty() ? "Result" : "Values Scan on \"*VALUES*\"";
        }
    }

    static final class Series extends Plan {
        final List<Expr> args;

        Series(OutCol col, List<Expr> args) {
            super(List.of(col));
            this.args = args;
        }

        @Override
        public RowIter open(Ctx ctx) {
            Type t = cols().get(0).type();
            Object from = args.get(0).eval(null, ctx);
            Object to = args.get(1).eval(null, ctx);
            Object step = args.size() > 2 ? args.get(2).eval(null, ctx) : Values.cast(1L, Type.INT8, t, -1, false);
            if(from == null || to == null || step == null) {
                return of(List.of());
            }

            int dir = step instanceof java.math.BigDecimal bd ? bd.signum() : Long.signum(((Number) step).longValue());
            if(dir == 0) {
                throw new SqlException(SqlException.INVALID_PARAMETER, "step size cannot equal zero");
            }

            Object[] cur = { from };

            return () -> {
                if(cur[0] == null || Values.compare(cur[0], to) * dir > 0) {
                    return null;
                }

                Object[] row = { cur[0] };
                cur[0] = advance(cur[0], step, t);

                return row;
            };
        }

        private static Object advance(Object v, Object step, Type t) {
            try {
                return Arith.apply('+', t, v, step);
            } catch(SqlException e) {
                return null;
            }
        }

        @Override
        protected String label() {
            return "Function Scan on generate_series";
        }
    }

    static final class Filter extends Plan {
        final Plan input;
        final Expr cond;

        Filter(Plan input, Expr cond) {
            super(input.cols());
            this.input = input;
            this.cond = cond;
        }

        @Override
        public RowIter open(Ctx ctx) {
            RowIter in = input.open(ctx);

            return new RowIter() {
                @Override
                public Object[] next() {
                    for(Object[] r = in.next(); r != null; r = in.next()) {
                        if(Expr.truthy(cond.eval(r, ctx))) {
                            return r;
                        }
                    }

                    return null;
                }

                @Override
                public void close() {
                    in.close();
                }
            };
        }

        @Override
        protected String label() {
            return "Filter";
        }

        @Override
        protected List<Plan> children() {
            return List.of(input);
        }
    }

    static final class Project extends Plan {
        final Plan input;
        final List<Expr> exprs;

        Project(Plan input, List<Expr> exprs, List<OutCol> cols) {
            super(cols);
            this.input = input;
            this.exprs = exprs;
        }

        @Override
        public RowIter open(Ctx ctx) {
            RowIter in = input.open(ctx);
            Expr[] ex = exprs.toArray(new Expr[0]);

            return new RowIter() {
                @Override
                public Object[] next() {
                    Object[] r = in.next();
                    if(r == null) {
                        return null;
                    }

                    Object[] out = new Object[ex.length];
                    for(int i = 0; i < ex.length; i++) {
                        out[i] = ex[i].eval(r, ctx);
                    }

                    return out;
                }

                @Override
                public void close() {
                    in.close();
                }
            };
        }

        @Override
        public void explain(List<String> lines, int depth) {
            input.explain(lines, depth);
        }

        @Override
        protected String label() {
            return "Project";
        }
    }

    static Object[] concat(Object[] l, Object[] r, int lw, int rw) {
        Object[] out = new Object[lw + rw];
        if(l != null) {
            System.arraycopy(l, 0, out, 0, lw);
        }

        if(r != null) {
            System.arraycopy(r, 0, out, lw, rw);
        }

        return out;
    }

    static List<Plan.OutCol> joined(Plan l, Plan r) {
        List<Plan.OutCol> out = new ArrayList<>(l.cols());
        out.addAll(r.cols());

        return out;
    }

    abstract static class Join extends Plan {
        final Plan left;
        final Plan right;
        final boolean keepLeft;
        final boolean keepRight;
        final Expr cond;

        Join(Plan left, Plan right, boolean keepLeft, boolean keepRight, Expr cond) {
            super(joined(left, right));
            this.left = left;
            this.right = right;
            this.keepLeft = keepLeft;
            this.keepRight = keepRight;
            this.cond = cond;
        }

        interface Probe {
            List<Integer> candidates(Object[] l);
        }

        abstract Probe build(List<Object[]> inner, Ctx ctx);

        String kind() {
            if(keepLeft && keepRight) {
                return "Full";
            }

            if(keepLeft) {
                return "Left";
            }

            return keepRight ? "Right" : "";
        }

        @Override
        protected List<Plan> children() {
            return List.of(left, right);
        }

        @Override
        public RowIter open(Ctx ctx) {
            List<Object[]> inner = right.collect(ctx);
            Probe probe = build(inner, ctx);
            boolean[] matched = keepRight ? new boolean[inner.size()] : null;
            RowIter outer = left.open(ctx);
            int lw = left.width();
            int rw = right.width();

            return new RowIter() {
                final List<Object[]> pending = new ArrayList<>();
                int pos;
                boolean leftDone;
                int tail;

                @Override
                public Object[] next() {
                    while(pos >= pending.size()) {
                        if(leftDone) {
                            return unmatched();
                        }

                        pending.clear();
                        pos = 0;
                        advance();
                    }

                    return pending.get(pos++);
                }

                private void advance() {
                    Object[] l = outer.next();
                    if(l == null) {
                        leftDone = true;
                        return;
                    }

                    boolean any = false;
                    for(int idx : probe.candidates(l)) {
                        Object[] row = concat(l, inner.get(idx), lw, rw);
                        if(cond != null && !Expr.truthy(cond.eval(row, ctx))) {
                            continue;
                        }

                        any = true;
                        pending.add(row);
                        if(matched != null) {
                            matched[idx] = true;
                        }
                    }

                    if(!any && keepLeft) {
                        pending.add(concat(l, null, lw, rw));
                    }
                }

                private Object[] unmatched() {
                    while(matched != null && tail < inner.size()) {
                        int i = tail++;
                        if(!matched[i]) {
                            return concat(null, inner.get(i), lw, rw);
                        }
                    }

                    return null;
                }

                @Override
                public void close() {
                    outer.close();
                }
            };
        }
    }

    static final class NestedLoop extends Join {
        NestedLoop(Plan left, Plan right, boolean keepLeft, boolean keepRight, Expr cond) {
            super(left, right, keepLeft, keepRight, cond);
        }

        @Override
        Probe build(List<Object[]> inner, Ctx ctx) {
            List<Integer> all = new ArrayList<>(inner.size());
            for(int i = 0; i < inner.size(); i++) {
                all.add(i);
            }

            return l -> all;
        }

        @Override
        protected String label() {
            return (kind().isEmpty() ? "" : kind() + " ") + "Nested Loop";
        }
    }

    static final class HashJoin extends Join {
        final List<Expr> leftKeys;
        final List<Expr> rightKeys;

        HashJoin(Plan left, Plan right, boolean keepLeft, boolean keepRight, Expr cond, List<Expr> leftKeys, List<Expr> rightKeys) {
            super(left, right, keepLeft, keepRight, cond);
            this.leftKeys = leftKeys;
            this.rightKeys = rightKeys;
        }

        private static Object eval(List<Expr> keys, Object[] row, Ctx ctx) {
            if(keys.size() == 1) {
                return Values.normalizeKey(keys.get(0).eval(row, ctx));
            }

            Object[] k = new Object[keys.size()];
            for(int i = 0; i < k.length; i++) {
                k[i] = Values.normalizeKey(keys.get(i).eval(row, ctx));
            }

            return Arrays.asList(k);
        }

        private static boolean hasNull(Object key) {
            if(key instanceof List<?> l) {
                return l.contains(null);
            }

            return key == null;
        }

        @Override
        Probe build(List<Object[]> inner, Ctx ctx) {
            Map<Object, List<Integer>> table = new HashMap<>(Math.max(16, inner.size() * 2));
            for(int i = 0; i < inner.size(); i++) {
                Object k = eval(rightKeys, inner.get(i), ctx);
                if(hasNull(k)) {
                    continue;
                }

                table.computeIfAbsent(k, x -> new ArrayList<>(1)).add(i);
            }

            return l -> {
                Object k = eval(leftKeys, l, ctx);

                return hasNull(k) ? List.of() : table.getOrDefault(k, List.of());
            };
        }

        @Override
        protected String label() {
            return "Hash " + (kind().isEmpty() ? "" : kind() + " ") + "Join";
        }
    }

    static final class Sort extends Plan {
        record Key(int index, boolean desc, boolean nullsFirst) {
        }

        final Plan input;
        final List<Key> keys;
        final Expr limit;

        Sort(Plan input, List<Key> keys, Expr limit) {
            super(input.cols());
            this.input = input;
            this.keys = keys;
            this.limit = limit;
        }

        Comparator<Object[]> comparator() {
            return comparator(keys);
        }

        static Comparator<Object[]> comparator(List<Key> keys) {
            Key[] ks = keys.toArray(new Key[0]);

            return (a, b) -> {
                for(Key k : ks) {
                    int c = compare(a[k.index()], b[k.index()], k);
                    if(c != 0) {
                        return c;
                    }
                }

                return 0;
            };
        }

        private static int compare(Object x, Object y, Key k) {
            if(x == null || y == null) {
                if(x == y) {
                    return 0;
                }

                return (x == null) == k.nullsFirst() ? -1 : 1;
            }

            int c = Values.compare(x, y);

            return k.desc() ? -c : c;
        }

        @Override
        public RowIter open(Ctx ctx) {
            long n = limit == null ? -1 : Limit.count(limit.eval(null, ctx));
            Comparator<Object[]> cmp = comparator();
            if(n >= 0 && n < 10_000) {
                return of(topN(ctx, cmp, (int) n));
            }

            List<Object[]> rows = input.collect(ctx);
            rows.sort(cmp);

            return of(rows);
        }

        private List<Object[]> topN(Ctx ctx, Comparator<Object[]> cmp, int n) {
            List<Object[]> out = new ArrayList<>();
            if(n == 0) {
                return out;
            }

            PriorityQueue<Object[]> heap = new PriorityQueue<>(n + 1, cmp.reversed());
            RowIter it = input.open(ctx);
            for(Object[] r = it.next(); r != null; r = it.next()) {
                heap.add(r);
                if(heap.size() > n) {
                    heap.poll();
                }
            }

            it.close();
            out.addAll(heap);
            out.sort(cmp);

            return out;
        }

        @Override
        protected String label() {
            return "Sort";
        }

        @Override
        protected List<Plan> children() {
            return List.of(input);
        }
    }

    static final class Limit extends Plan {
        final Plan input;
        final Expr limit;
        final Expr offset;

        Limit(Plan input, Expr limit, Expr offset) {
            super(input.cols());
            this.input = input;
            this.limit = limit;
            this.offset = offset;
        }

        static long count(Object v) {
            if(v == null) {
                return -1;
            }

            long n = (Long) v;
            if(n < 0) {
                throw new SqlException("2201W", "LIMIT must not be negative");
            }

            return n;
        }

        @Override
        public RowIter open(Ctx ctx) {
            long lim = limit == null ? -1 : count(limit.eval(null, ctx));
            long skip = offset == null ? 0 : Math.max(0, count(offset.eval(null, ctx)));
            RowIter in = input.open(ctx);

            return new RowIter() {
                long skipped;
                long sent;

                @Override
                public Object[] next() {
                    while(skipped < skip) {
                        if(in.next() == null) {
                            return null;
                        }

                        skipped++;
                    }

                    if(lim >= 0 && sent >= lim) {
                        return null;
                    }

                    sent++;

                    return in.next();
                }

                @Override
                public void close() {
                    in.close();
                }
            };
        }

        @Override
        protected String label() {
            return "Limit";
        }

        @Override
        protected List<Plan> children() {
            return List.of(input);
        }
    }

    static final class Distinct extends Plan {
        final Plan input;
        final int keyWidth;

        Distinct(Plan input, int keyWidth) {
            super(input.cols());
            this.input = input;
            this.keyWidth = keyWidth;
        }

        @Override
        public RowIter open(Ctx ctx) {
            RowIter in = input.open(ctx);
            Set<Object> seen = new HashSet<>();

            return new RowIter() {
                @Override
                public Object[] next() {
                    for(Object[] r = in.next(); r != null; r = in.next()) {
                        if(seen.add(rowKey(r, keyWidth))) {
                            return r;
                        }
                    }

                    return null;
                }

                @Override
                public void close() {
                    in.close();
                }
            };
        }

        @Override
        protected String label() {
            return "HashAggregate";
        }

        @Override
        protected List<Plan> children() {
            return List.of(input);
        }
    }

    static final class SetOp extends Plan {
        final String op;
        final boolean all;
        final Plan left;
        final Plan right;

        SetOp(String op, boolean all, Plan left, Plan right, List<OutCol> cols) {
            super(cols);
            this.op = op;
            this.all = all;
            this.left = left;
            this.right = right;
        }

        @Override
        public RowIter open(Ctx ctx) {
            if(op.equals("union")) {
                return union(ctx);
            }

            List<Object[]> l = left.collect(ctx);
            Map<Object, Integer> counts = new HashMap<>();
            for(Object[] r : right.collect(ctx)) {
                counts.merge(rowKey(r, width()), 1, Integer::sum);
            }

            boolean intersect = op.equals("intersect");
            Map<Object, Integer> emitted = new LinkedHashMap<>();
            List<Object[]> out = new ArrayList<>();
            for(Object[] r : l) {
                if(keep(rowKey(r, width()), counts, emitted, intersect)) {
                    out.add(r);
                }
            }

            return of(out);
        }

        private boolean keep(Object k, Map<Object, Integer> counts, Map<Object, Integer> emitted, boolean intersect) {
            int inRight = counts.getOrDefault(k, 0);
            int done = emitted.getOrDefault(k, 0);
            if(!all && done > 0) {
                return false;
            }

            boolean ok = intersect ? inRight > 0 : inRight == 0;
            if(all && !ok && !intersect) {
                counts.put(k, inRight - 1);
                return false;
            }

            if(!ok) {
                return false;
            }

            if(all && intersect) {
                counts.put(k, inRight - 1);
            }

            emitted.put(k, done + 1);

            return true;
        }

        private RowIter union(Ctx ctx) {
            RowIter a = left.open(ctx);
            Set<Object> seen = all ? null : new HashSet<>();

            return new RowIter() {
                RowIter cur = a;
                boolean second;

                @Override
                public Object[] next() {
                    while(true) {
                        Object[] r = cur.next();
                        if(r == null && second) {
                            return null;
                        }

                        if(r == null) {
                            cur.close();
                            cur = right.open(ctx);
                            second = true;
                            continue;
                        }

                        if(seen == null || seen.add(rowKey(r, width()))) {
                            return r;
                        }
                    }
                }

                @Override
                public void close() {
                    cur.close();
                }
            };
        }

        @Override
        protected String label() {
            return switch(op) {
                case "union" -> all ? "Append" : "HashAggregate";
                case "intersect" -> "HashSetOp Intersect" + (all ? " All" : "");
                default -> "HashSetOp Except" + (all ? " All" : "");
            };
        }

        @Override
        protected List<Plan> children() {
            return List.of(left, right);
        }
    }
}
