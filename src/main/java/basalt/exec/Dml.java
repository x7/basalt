package basalt.exec;

import basalt.Database;
import basalt.SqlException;
import basalt.catalog.Catalog.Column;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.sql.Ast;
import basalt.sql.Parser;
import basalt.storage.BTree;
import basalt.storage.Heap;
import basalt.txn.TxnManager;
import basalt.storage.KeyCodec;
import basalt.types.Values;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class Dml {
    private Dml() {
    }

    record Returning(List<Expr> exprs, List<Plan.OutCol> cols) {
        Object[] project(Object[] row, Ctx ctx) {
            Object[] out = new Object[exprs.size()];
            for(int i = 0; i < out.length; i++) {
                out[i] = exprs.get(i).eval(row, ctx);
            }

            return out;
        }
    }

    record Outcome(long count, List<Object[]> rows) {
    }

    static Binder.Scope tableScope(Table t, String alias, int offset) {
        List<Binder.Entry> entries = new ArrayList<>();
        for(int i = 0; i < t.columns().size(); i++) {
            Column c = t.columns().get(i);
            if(!c.dropped()) {
                entries.add(new Binder.Entry(alias, c.name(), c.type(), c.typmod(), i + offset, null, i, false));
            }
        }

        return new Binder.Scope(entries, t.columns().size() + offset);
    }

    static Returning returning(Binder b, List<Ast.SelectItem> items) {
        if(items == null || items.isEmpty()) {
            return null;
        }

        List<Plan.OutCol> cols = new ArrayList<>();
        List<Expr> exprs = b.projection(items, cols);

        return new Returning(exprs, cols);
    }

    static long seqKey(Table t, int col) {
        return ((long) t.id() << 16) | col;
    }

    static void checkNotNull(Table t, Object[] row) {
        for(int i = 0; i < t.columns().size(); i++) {
            Column c = t.columns().get(i);
            if(c.notNull() && row[i] == null) {
                throw new SqlException(SqlException.NOT_NULL_VIOLATION, "null value in column \"" + c.name() + "\" of relation \"" + t.name() + "\" violates not-null constraint");
            }
        }
    }

    static BitSet indexedColumns(Table t) {
        BitSet out = new BitSet();
        for(Index ix : t.indexes()) {
            for(int c : ix.columns()) {
                out.set(c);
            }
        }

        return out;
    }

    static boolean keyChanged(Index ix, Object[] a, Object[] b) {
        for(int c : ix.columns()) {
            if(!same(a[c], b[c])) {
                return true;
            }
        }

        return false;
    }

    private static boolean same(Object x, Object y) {
        if(x == null || y == null) {
            return x == y;
        }

        return Values.compare(x, y) == 0 && x.getClass() == y.getClass();
    }

    static byte[] probeKey(Table t, Index ix, Object[] row) {
        for(int c : ix.columns()) {
            if(row[c] == null) {
                return null;
            }
        }

        return Database.key(new KeyCodec(), t, ix, row).toArray();
    }

    record Conflict(Index ix, Scans.Match match) {
    }

    static Conflict conflict(Ctx ctx, Table t, Index ix, Object[] row) {
        byte[] key = probeKey(t, ix, row);
        if(key == null) {
            return null;
        }

        BTree.Cursor cur = ctx.db.tree(ix.fileId()).scan(key, true, key, true);
        for(long root = cur.next(); root >= 0; root = cur.next()) {
            Scans.Match m = Scans.liveMatch(ctx, t, root, ix, key);
            if(m != null) {
                return new Conflict(ix, m);
            }
        }

        return null;
    }

    static SqlException duplicate(Table t, Index ix, Object[] row) {
        StringBuilder names = new StringBuilder();
        StringBuilder vals = new StringBuilder();
        for(int c : ix.columns()) {
            if(!names.isEmpty()) {
                names.append(", ");
                vals.append(", ");
            }

            names.append(t.columns().get(c).name());
            vals.append(Values.format(row[c], t.columns().get(c).type()));
        }

        String detail = "Key (" + names + ")=(" + vals + ") already exists.";

        return new SqlException(SqlException.UNIQUE_VIOLATION, "duplicate key value violates unique constraint \"" + ix.name() + "\"", detail);
    }

    private static List<Index> changedKeys(Table t, Object[] row, Object[] old) {
        List<Index> out = new ArrayList<>();
        for(Index ix : t.indexes()) {
            if(ix.unique() && (old == null || keyChanged(ix, old, row))) {
                out.add(ix);
            }
        }

        return out;
    }

    private static int[] lockKeys(Ctx ctx, Table t, List<Index> keys, Object[] row) {
        int[] stripes = new int[keys.size()];
        int len = 0;
        for(Index ix : keys) {
            byte[] key = probeKey(t, ix, row);
            if(key != null) {
                stripes[len++] = ctx.db.keyStripe(ix.id(), key);
            }
        }

        int[] ret = java.util.Arrays.copyOf(stripes, len);
        java.util.Arrays.sort(ret);
        for(int st : ret) {
            ctx.db.keyLock(st).lock();
        }

        return ret;
    }

    private static void unlockKeys(Ctx ctx, int[] stripes) {
        for(int st : stripes) {
            ctx.db.keyLock(st).unlock();
        }
    }

    private static Conflict firstConflict(Ctx ctx, Table t, List<Index> keys, Object[] row) {
        for(Index ix : keys) {
            Conflict c = conflict(ctx, t, ix, row);
            if(c != null) {
                return c;
            }
        }

        return null;
    }

    static Conflict guarded(Ctx ctx, Table t, Object[] row, Object[] old, Runnable write) {
        List<Index> keys = changedKeys(t, row, old);
        while(true) {
            Conflict c = attempt(ctx, t, keys, row, write);
            if(c == null || c.match().waitFor() == 0) {
                return c;
            }

            ctx.db.txns().await(ctx.own, c.match().waitFor());
        }
    }

    private static Conflict attempt(Ctx ctx, Table t, List<Index> keys, Object[] row, Runnable write) {
        int[] held = lockKeys(ctx, t, keys, row);
        try {
            Conflict c = firstConflict(ctx, t, keys, row);
            if(c == null) {
                write.run();
            }

            return c;
        } finally {
            unlockKeys(ctx, held);
        }
    }

    static void insertUnique(Ctx ctx, Table t, Object[] row) {
        Conflict c = guarded(ctx, t, row, null, () -> ctx.db.insert(t, row, ctx.own));
        if(c != null) {
            throw duplicate(t, c.ix(), row);
        }
    }

    static final long SKIP = -1;

    static long lockRow(Ctx ctx, Table t, long tid, boolean repeatable) {
        TxnManager txns = ctx.db.txns();
        while(true) {
            Scans.Version v = Scans.version(ctx, t.heapFile(), tid);
            if(v == null || v.xmax() == ctx.own) {
                return SKIP;
            }

            TxnManager.Status st = v.xmax() == 0 ? TxnManager.Status.ABORTED : txns.status(v.xmax());
            if(st == TxnManager.Status.ABORTED && ctx.db.lockRow(t, tid, v.xmax(), ctx.own)) {
                return tid;
            }

            if(st == TxnManager.Status.IN_PROGRESS) {
                txns.await(ctx.own, v.xmax());
                continue;
            }

            if(st != TxnManager.Status.COMMITTED) {
                continue;
            }

            if(repeatable) {
                throw new SqlException(SqlException.SERIALIZATION, "could not serialize access due to concurrent update");
            }

            Scans.Version again = Scans.version(ctx, t.heapFile(), tid);
            long succ = again == null ? 0 : again.successor();
            if(succ == 0) {
                return SKIP;
            }

            tid = succ;
        }
    }

    static void unlockRow(Ctx ctx, Table t, long tid) {
        ctx.db.lockRow(t, tid, ctx.own, 0);
    }

    static Object[] refetch(Ctx ctx, Table t, long tid, Expr recheck) {
        int n = t.columns().size();
        Object[] row = new Object[n + 1];
        Scans.read(ctx, t, tid, row);
        row[n] = tid;
        if(recheck != null && !Expr.truthy(recheck.eval(row, ctx))) {
            unlockRow(ctx, t, tid);
            return null;
        }

        return row;
    }

    private static Expr recheck(Binder b, Ast.Node where) {
        if(where == null) {
            return null;
        }

        return b.bool(b.bind(where));
    }

    static Object[] lockTarget(Ctx ctx, Table t, Object[] target, Expr recheck, boolean repeatable) {
        long tid = (Long) target[t.columns().size()];
        long locked = lockRow(ctx, t, tid, repeatable);
        if(locked == SKIP) {
            return null;
        }

        if(locked == tid) {
            return target;
        }

        return refetch(ctx, t, locked, recheck);
    }

    static void applyUpdate(Ctx ctx, Table t, long tid, Object[] old, Object[] row, BitSet indexed) {
        checkNotNull(t, row);
        boolean hot = true;
        for(int c = indexed.nextSetBit(0); c >= 0 && hot; c = indexed.nextSetBit(c + 1)) {
            hot = same(old[c], row[c]);
        }

        long hotTid = hot ? ctx.db.insert(t, row, ctx.own, true, Heap.pageOf(tid)) : -1;
        if(hotTid >= 0) {
            ctx.db.setXmax(t, tid, ctx.own, hotTid);
            return;
        }

        Conflict c = guarded(ctx, t, row, old, () -> {
            long newTid = ctx.db.insert(t, row, ctx.own, false, Heap.pageOf(tid));
            ctx.db.setXmax(t, tid, ctx.own, newTid | Heap.COLD);
        });
        if(c != null) {
            throw duplicate(t, c.ix(), row);
        }
    }

    static final class Insert {
        final Table table;
        final int[] target;
        final Expr[] defaults;
        final List<List<Expr>> values;
        final Plan query;
        final Returning returning;
        final Index arbiter;
        final boolean doNothing;
        final List<Integer> setCols = new ArrayList<>();
        final List<Expr> setExprs = new ArrayList<>();
        Expr setWhere;
        boolean upsert;

        Insert(Ast.Insert ins, Binder b) {
            this.table = b.catalog.table(ins.table());
            this.target = targetColumns(ins.columns());
            this.defaults = defaults(b);
            b.clause = "VALUES";
            this.values = ins.values() == null ? null : bindValues(ins.values(), b);
            this.query = ins.query() == null ? null : bindQuery(ins.query(), b);
            Binder rb = b.sibling(tableScope(table, table.name(), 0));
            this.returning = returning(rb, ins.returning());
            Ast.OnConflict oc = ins.onConflict();
            this.arbiter = oc == null ? null : arbiter(oc.columns(), oc.updates() == null || oc.updates().isEmpty());
            this.doNothing = oc != null && (oc.updates() == null || oc.updates().isEmpty());
            if(oc != null && !doNothing) {
                bindUpsert(oc, b);
            }
        }

        private int[] targetColumns(List<String> names) {
            if(names == null || names.isEmpty()) {
                return liveColumns(table);
            }

            int[] out = new int[names.size()];
            Set<String> seen = new HashSet<>();
            for(int i = 0; i < out.length; i++) {
                if(!seen.add(names.get(i))) {
                    throw new SqlException(SqlException.DUPLICATE_COLUMN, "column \"" + names.get(i) + "\" specified more than once");
                }

                out[i] = table.column(names.get(i));
            }

            return out;
        }

        private Expr[] defaults(Binder b) {
            Expr[] out = new Expr[table.columns().size()];
            Binder db = b.sibling(Binder.Scope.EMPTY);
            db.clause = "DEFAULT";
            for(int i = 0; i < out.length; i++) {
                Column c = table.columns().get(i);
                if(c.defaultSql() != null && !c.identity() && !c.dropped()) {
                    out[i] = db.assign(db.bind(Parser.parseExpr(c.defaultSql())), c);
                }
            }

            return out;
        }

        private List<List<Expr>> bindValues(List<List<Ast.Node>> rows, Binder b) {
            List<List<Expr>> out = new ArrayList<>();
            for(List<Ast.Node> row : rows) {
                if(row.size() > target.length) {
                    throw SqlException.syntax("INSERT has more expressions than target columns");
                }

                List<Expr> bound = new ArrayList<>();
                for(int i = 0; i < row.size(); i++) {
                    bound.add(bindValue(row.get(i), i, b));
                }

                out.add(bound);
            }

            return out;
        }

        private Expr bindValue(Ast.Node n, int i, Binder b) {
            if(n instanceof Ast.Literal l && l.value() == Parser.DEFAULT) {
                return null;
            }

            return b.assign(b.bind(n), table.columns().get(target[i]));
        }

        private Plan bindQuery(Ast.Query q, Binder b) {
            Binder qb = b.sibling(Binder.Scope.EMPTY);
            Plan p = qb.query(q);
            if(p.width() > target.length) {
                throw SqlException.syntax("INSERT has more expressions than target columns");
            }

            List<Expr> exprs = new ArrayList<>();
            List<Plan.OutCol> cols = new ArrayList<>();
            for(int i = 0; i < p.width(); i++) {
                Plan.OutCol c = p.cols().get(i);
                Column col = table.columns().get(target[i]);
                exprs.add(qb.assign(new Expr.Col(i, c.type(), c.typmod(), c.name()), col));
                cols.add(new Plan.OutCol(col.name(), col.type(), col.typmod()));
            }

            return new Ops.Project(p, exprs, cols);
        }

        private Index arbiter(List<String> cols, boolean anyAllowed) {
            if(cols == null || cols.isEmpty()) {
                if(!anyAllowed) {
                    throw SqlException.syntax("ON CONFLICT DO UPDATE requires inference specification or constraint name");
                }

                return null;
            }

            Set<Integer> want = new HashSet<>();
            cols.forEach(c -> want.add(table.column(c)));
            for(Index ix : table.indexes()) {
                Set<Integer> have = new HashSet<>();
                for(int c : ix.columns()) {
                    have.add(c);
                }

                if(ix.unique() && have.equals(want)) {
                    return ix;
                }
            }

            throw new SqlException("42P10", "there is no unique or exclusion constraint matching the ON CONFLICT specification");
        }

        private void bindUpsert(Ast.OnConflict oc, Binder b) {
            upsert = true;
            Binder.Scope s = tableScope(table, table.name(), 0).concat(tableScope(table, "excluded", 0));
            Binder ub = b.sibling(s);
            ub.clause = "ON CONFLICT DO UPDATE";
            for(Ast.Assign a : oc.updates()) {
                int col = table.column(a.column());
                setCols.add(col);
                setExprs.add(bindSet(ub, a, table.columns().get(col)));
            }

            setWhere = oc.where() == null ? null : ub.bool(ub.bind(oc.where()));
        }

        private Expr bindSet(Binder ub, Ast.Assign a, Column col) {
            if(a.value() instanceof Ast.Literal l && l.value() == Parser.DEFAULT) {
                int idx = table.column(a.column());
                Expr d = defaults[idx];

                return d == null ? new Expr.Const(null, col.type()) : d;
            }

            return ub.assign(ub.bind(a.value()), col);
        }

        private List<Object[]> sourceRows(Ctx ctx) {
            if(query != null) {
                return query.collect(ctx);
            }

            List<Object[]> out = new ArrayList<>(values.size());
            for(List<Expr> r : values) {
                Object[] row = new Object[r.size()];
                for(int i = 0; i < row.length; i++) {
                    row[i] = r.get(i) == null ? Parser.DEFAULT : r.get(i).eval(null, ctx);
                }

                out.add(row);
            }

            return out;
        }

        Object[] build(Object[] src, Ctx ctx) {
            Object[] row = new Object[table.columns().size()];
            boolean[] given = new boolean[row.length];
            for(int i = 0; i < src.length; i++) {
                if(src[i] != Parser.DEFAULT) {
                    row[target[i]] = src[i];
                    given[target[i]] = true;
                }
            }

            for(int i = 0; i < row.length; i++) {
                if(!given[i]) {
                    row[i] = defaultValue(i, ctx);
                }
            }

            return row;
        }

        Object defaultValue(int i, Ctx ctx) {
            Column c = table.columns().get(i);
            if(c.identity()) {
                return Values.checkInt(ctx.db.nextval(seqKey(table, i), 1), c.type());
            }

            return defaults[i] == null ? null : defaults[i].eval(null, ctx);
        }

        Outcome run(Ctx ctx) {
            List<Object[]> out = returning == null ? null : new ArrayList<>();
            BitSet indexed = upsert ? indexedColumns(table) : null;
            long count = 0;
            for(Object[] src : sourceRows(ctx)) {
                Object[] row = build(src, ctx);
                Object[] result = insertOne(ctx, row, indexed);
                if(result == null) {
                    continue;
                }

                count++;
                if(out != null) {
                    out.add(returning.project(result, ctx));
                }
            }

            return new Outcome(count, out);
        }

        private Object[] insertOne(Ctx ctx, Object[] row, BitSet indexed) {
            checkNotNull(table, row);
            if(!doNothing && !upsert) {
                insertUnique(ctx, table, row);
                return row;
            }

            while(true) {
                Conflict c = guarded(ctx, table, row, null, () -> ctx.db.insert(table, row, ctx.own));
                if(c == null) {
                    return row;
                }

                if(arbiter != null && c.ix().id() != arbiter.id()) {
                    throw duplicate(table, c.ix(), row);
                }

                if(doNothing) {
                    return null;
                }

                Object[] merged = merge(ctx, c.match().tid(), row, indexed);
                if(merged != RETRY) {
                    return merged;
                }
            }
        }

        private static final Object[] RETRY = new Object[0];

        private Object[] merge(Ctx ctx, long tid, Object[] excluded, BitSet indexed) {
            long locked = lockRow(ctx, table, tid, ctx.session.repeatable());
            if(locked != tid) {
                if(locked >= 0) {
                    unlockRow(ctx, table, locked);
                }

                return RETRY;
            }

            int n = table.columns().size();
            Object[] old = new Object[n];
            Scans.read(ctx, table, tid, old);
            Object[] both = new Object[n * 2];
            System.arraycopy(old, 0, both, 0, n);
            System.arraycopy(excluded, 0, both, n, n);
            if(setWhere != null && !Expr.truthy(setWhere.eval(both, ctx))) {
                unlockRow(ctx, table, tid);
                return null;
            }

            Object[] row = old.clone();
            for(int i = 0; i < setCols.size(); i++) {
                row[setCols.get(i)] = setExprs.get(i).eval(both, ctx);
            }

            applyUpdate(ctx, table, tid, old, row, indexed);

            return row;
        }
    }

    static int[] liveColumns(Table t) {
        List<Integer> out = new ArrayList<>();
        for(int i = 0; i < t.columns().size(); i++) {
            if(!t.columns().get(i).dropped()) {
                out.add(i);
            }
        }

        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    static final class Update {
        final Table table;
        final Plan scan;
        final int[] cols;
        final List<Expr> exprs = new ArrayList<>();
        final Returning returning;
        final Expr recheck;

        Update(Ast.Update u, Binder b) {
            this.table = b.catalog.table(u.table());
            String alias = u.alias() == null ? table.name() : u.alias();
            this.scan = b.fromForUpdate(new Ast.TableRef(null, u.table(), alias), u.where());
            this.recheck = recheck(b, u.where());
            this.cols = new int[u.sets().size()];
            b.clause = "UPDATE";
            Set<Integer> seen = new HashSet<>();
            for(int i = 0; i < cols.length; i++) {
                Ast.Assign a = u.sets().get(i);
                cols[i] = table.column(a.column());
                if(!seen.add(cols[i])) {
                    throw new SqlException("42601", "multiple assignments to same column \"" + a.column() + "\"");
                }

                exprs.add(setExpr(b, a, table.columns().get(cols[i])));
            }

            this.returning = returning(b, u.returning());
        }

        private Expr setExpr(Binder b, Ast.Assign a, Column col) {
            if(!(a.value() instanceof Ast.Literal l) || l.value() != Parser.DEFAULT) {
                return b.assign(b.bind(a.value()), col);
            }

            if(col.defaultSql() == null) {
                return new Expr.Const(null, col.type());
            }

            Binder db = b.sibling(Binder.Scope.EMPTY);

            return db.assign(db.bind(Parser.parseExpr(col.defaultSql())), col);
        }

        Outcome run(Ctx ctx, boolean repeatable) {
            BitSet indexed = indexedColumns(table);
            List<Object[]> out = returning == null ? null : new ArrayList<>();
            int n = table.columns().size();
            long count = 0;
            for(Object[] target : scan.collect(ctx)) {
                Object[] row = lockTarget(ctx, table, target, recheck, repeatable);
                if(row == null) {
                    continue;
                }

                Object[] next = java.util.Arrays.copyOf(row, n);
                for(int i = 0; i < cols.length; i++) {
                    next[cols[i]] = exprs.get(i).eval(row, ctx);
                }

                applyUpdate(ctx, table, (Long) row[n], row, next, indexed);
                count++;
                if(out != null) {
                    out.add(returning.project(next, ctx));
                }
            }

            return new Outcome(count, out);
        }
    }

    static final class Delete {
        final Table table;
        final Plan scan;
        final Returning returning;
        final Expr recheck;

        Delete(Ast.Delete d, Binder b) {
            this.table = b.catalog.table(d.table());
            String alias = d.alias() == null ? table.name() : d.alias();
            this.scan = b.fromForUpdate(new Ast.TableRef(null, d.table(), alias), d.where());
            this.recheck = recheck(b, d.where());
            this.returning = returning(b, d.returning());
        }

        Outcome run(Ctx ctx, boolean repeatable) {
            List<Object[]> out = returning == null ? null : new ArrayList<>();
            int n = table.columns().size();
            long count = 0;
            for(Object[] target : scan.collect(ctx)) {
                Object[] row = lockTarget(ctx, table, target, recheck, repeatable);
                if(row == null) {
                    continue;
                }

                ctx.db.delete(table, (Long) row[n], ctx.own);
                count++;
                if(out != null) {
                    out.add(returning.project(row, ctx));
                }
            }

            return new Outcome(count, out);
        }
    }
}
