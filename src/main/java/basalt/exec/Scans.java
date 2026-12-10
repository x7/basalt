package basalt.exec;

import basalt.Database;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.storage.BTree;
import basalt.storage.BufferPool;
import basalt.storage.Heap;
import basalt.storage.KeyCodec;
import basalt.storage.RowCodec;
import basalt.txn.TxnManager;
import basalt.types.Type;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

final class Scans {
    private Scans() {
    }

    static List<Plan.OutCol> outCols(Table t, boolean withTid) {
        List<Plan.OutCol> out = new ArrayList<>();
        t.columns().forEach(c -> out.add(new Plan.OutCol(c.name(), c.type(), c.typmod())));
        if(withTid) {
            out.add(new Plan.OutCol("ctid", Type.INT8, -1));
        }

        return out;
    }

    static long fetch(Ctx ctx, int file, long root, Type[] types, Object[] out, boolean[] need) {
        BufferPool pool = ctx.db.pool();
        TxnManager txns = ctx.db.txns();
        long tid = root;
        int skipped = 0;
        while(true) {
            int f = pool.pin(file, Heap.pageOf(tid));
            MemorySegment seg = pool.page(f);
            int off = Heap.offset(seg, Heap.slotOf(tid));
            if(off == 0 && tid == root) {
                pool.unpin(f);
                return -1;
            }

            if(off == 0) {
                pool.unpin(f);
                tid = root;
                skipped = 0;
                continue;
            }

            long xmin = Heap.xmin(seg, off);
            long xmax = Heap.xmax(seg, off);
            if(ctx.visible(xmin, xmax)) {
                RowCodec.decode(seg, off + Heap.TUPLE_HDR, types, out, need);
                pool.unpin(f);
                prune(ctx, file, root, tid, skipped);

                return tid;
            }

            long next = Heap.next(seg, off);
            boolean dead = txns.deadToAll(xmin, xmax);
            pool.unpin(f);
            if(next == 0) {
                return -1;
            }

            if(skipped >= 0 && !dead) {
                prune(ctx, file, root, tid, skipped);
                skipped = -1;
            }

            if(skipped >= 0) {
                skipped++;
            }

            tid = next;
        }
    }

    private static void prune(Ctx ctx, int file, long root, long target, int skipped) {
        if(skipped < 2) {
            return;
        }

        ctx.db.prune(file, root, target);
    }

    record Version(long xmin, long xmax, long next, long successor) {
    }

    static Version version(Ctx ctx, int file, long tid) {
        return version(ctx.db.pool(), file, tid);
    }

    private static Version version(BufferPool pool, int file, long tid) {
        int f = pool.pin(file, Heap.pageOf(tid));
        try {
            MemorySegment seg = pool.page(f);
            int off = Heap.offset(seg, Heap.slotOf(tid));
            if(off == 0) {
                return null;
            }

            return new Version(Heap.xmin(seg, off), Heap.xmax(seg, off), Heap.next(seg, off), Heap.successor(seg, off));
        } finally {
            pool.unpin(f);
        }
    }

    static void read(Ctx ctx, Table t, long tid, Object[] out) {
        BufferPool pool = ctx.db.pool();
        int f = pool.pin(t.heapFile(), Heap.pageOf(tid));
        try {
            MemorySegment seg = pool.page(f);
            int off = Heap.offset(seg, Heap.slotOf(tid));
            RowCodec.decode(seg, off + Heap.TUPLE_HDR, Database.types(t), out, null);
        } finally {
            pool.unpin(f);
        }
    }

    record Match(long tid, long waitFor) {
    }

    static Match liveMatch(Ctx ctx, Table t, long root, Index ix, byte[] key) {
        TxnManager txns = ctx.db.txns();
        long tid = root;
        while(true) {
            Version v = version(ctx.db.pool(), t.heapFile(), tid);
            if(v == null && tid == root) {
                return null;
            }

            if(v == null) {
                tid = root;
                continue;
            }

            long wait = pending(ctx, txns, v);
            if(wait != 0 || alive(ctx, txns, v)) {
                return keyMatches(ctx, t, ix, tid, key) ? new Match(tid, wait) : null;
            }

            Version again = version(ctx.db.pool(), t.heapFile(), tid);
            if(again == null) {
                tid = root;
                continue;
            }

            long next = again.successor();
            if(next == 0) {
                return null;
            }

            tid = next;
        }
    }

    private static long pending(Ctx ctx, TxnManager txns, Version v) {
        if(v.xmin() != ctx.own && txns.status(v.xmin()) == TxnManager.Status.IN_PROGRESS) {
            return v.xmin();
        }

        boolean otherXmax = v.xmax() != 0 && v.xmax() != ctx.own;
        if(otherXmax && txns.status(v.xmax()) == TxnManager.Status.IN_PROGRESS && txns.status(v.xmin()) != TxnManager.Status.ABORTED) {
            return v.xmax();
        }

        return 0;
    }

    private static boolean alive(Ctx ctx, TxnManager txns, Version v) {
        if(v.xmin() != ctx.own && txns.status(v.xmin()) != TxnManager.Status.COMMITTED) {
            return false;
        }

        if(v.xmax() == 0) {
            return true;
        }

        return v.xmax() != ctx.own && txns.status(v.xmax()) == TxnManager.Status.ABORTED;
    }

    private static boolean keyMatches(Ctx ctx, Table t, Index ix, long tid, byte[] key) {
        Object[] row = new Object[t.columns().size()];
        read(ctx, t, tid, row);
        byte[] actual = Database.key(new KeyCodec(), t, ix, row).toArray();

        return java.util.Arrays.equals(actual, key);
    }

    static final class SeqScan extends Plan {
        final Table table;
        final Type[] types;
        final boolean[] need;
        final boolean withTid;
        Expr filter;

        SeqScan(Table table, Type[] types, boolean[] need, boolean withTid) {
            super(outCols(table, withTid));
            this.table = table;
            this.types = types;
            this.need = need;
            this.withTid = withTid;
        }

        @Override
        public RowIter open(Ctx ctx) {
            return new Iter(ctx);
        }

        @Override
        protected String label() {
            return "Seq Scan on " + table.name();
        }

        @Override
        protected List<String> details() {
            return filter == null ? List.of() : List.of("Filter: " + Deparse.cond(filter));
        }

        private final class Iter implements RowIter {
            private final Ctx ctx;
            private final BufferPool pool;
            private final Heap heap;
            private final int pages;
            private final List<Object[]> buf = new ArrayList<>();
            private final Object[] scratch;
            private int page;
            private int pos;

            Iter(Ctx ctx) {
                this.ctx = ctx;
                this.pool = ctx.db.pool();
                this.heap = ctx.db.heap(table.heapFile());
                this.pages = heap.pages();
                this.scratch = new Object[width()];
            }

            @Override
            public Object[] next() {
                while(pos >= buf.size()) {
                    if(page >= pages) {
                        return null;
                    }

                    fill(page++);
                }

                return buf.get(pos++);
            }

            private void fill(int p) {
                buf.clear();
                pos = 0;
                int f = pool.pin(heap.file(), p);
                try {
                    scanPage(pool.page(f), p);
                } finally {
                    pool.unpin(f);
                }
            }

            private void scanPage(MemorySegment seg, int p) {
                int n = Heap.count(seg);
                int ncols = types.length;
                for(int s = 0; s < n; s++) {
                    int off = Heap.offset(seg, s);
                    if(off == 0 || Heap.stub(seg, s) || !ctx.visible(Heap.xmin(seg, off), Heap.xmax(seg, off))) {
                        continue;
                    }

                    RowCodec.decode(seg, off + Heap.TUPLE_HDR, types, scratch, need);
                    if(withTid) {
                        scratch[ncols] = Heap.tid(p, s);
                    }

                    if(filter != null && !Expr.truthy(filter.eval(scratch, ctx))) {
                        continue;
                    }

                    buf.add(scratch.clone());
                }
            }
        }
    }

    static final class IndexScan extends Plan {
        final Table table;
        final Index index;
        final Type[] types;
        final boolean[] need;
        final boolean withTid;
        final List<Expr> eq;
        final Expr lo;
        final boolean loInc;
        final Expr hi;
        final boolean hiInc;
        Expr filter;

        IndexScan(Table table, Index index, Type[] types, boolean[] need, boolean withTid, List<Expr> eq, Expr lo, boolean loInc, Expr hi, boolean hiInc) {
            super(outCols(table, withTid));
            this.table = table;
            this.index = index;
            this.types = types;
            this.need = need;
            this.withTid = withTid;
            this.eq = eq;
            this.lo = lo;
            this.loInc = loInc;
            this.hi = hi;
            this.hiInc = hiInc;
        }

        @Override
        protected String label() {
            return "Index Scan using " + index.name() + " on " + table.name();
        }

        @Override
        protected List<String> details() {
            String cond = "Index Cond: " + Deparse.conds(indexConds());

            return filter == null ? List.of(cond) : List.of(cond, "Filter: " + Deparse.cond(filter));
        }

        private List<String> indexConds() {
            List<String> parts = new ArrayList<>();
            for(int i = 0; i < eq.size(); i++) {
                parts.add(keyName(i) + " = " + Deparse.text(eq.get(i)));
            }

            if(lo != null) {
                parts.add(keyName(eq.size()) + (loInc ? " >= " : " > ") + Deparse.text(lo));
            }

            if(hi != null) {
                parts.add(keyName(eq.size()) + (hiInc ? " <= " : " < ") + Deparse.text(hi));
            }

            return parts;
        }

        private String keyName(int i) {
            return table.columns().get(index.columns()[i]).name();
        }

        private Type colType(int i) {
            return types[index.columns()[i]];
        }

        private boolean prefix(KeyCodec kc, Ctx ctx) {
            kc.reset();
            for(int i = 0; i < eq.size(); i++) {
                Object v = eq.get(i).eval(null, ctx);
                if(v == null) {
                    return false;
                }

                kc.add(colType(i), v);
            }

            return true;
        }

        private byte[] bound(KeyCodec kc, Ctx ctx, Expr e) {
            Object v = e.eval(null, ctx);
            if(v == null || !prefix(kc, ctx)) {
                return null;
            }

            return kc.add(colType(eq.size()), v).toArray();
        }

        @Override
        public RowIter open(Ctx ctx) {
            KeyCodec kc = new KeyCodec();
            if(!prefix(kc, ctx)) {
                return EMPTY;
            }

            byte[] base = eq.isEmpty() ? null : kc.toArray();
            byte[] loKey = base;
            byte[] hiKey = base;
            boolean li = true;
            boolean hiI = true;
            if(lo != null) {
                loKey = bound(kc, ctx, lo);
                li = loInc;
            }

            if(hi != null) {
                hiKey = bound(kc, ctx, hi);
                hiI = hiInc;
            }

            if((lo != null && loKey == null) || (hi != null && hiKey == null)) {
                return EMPTY;
            }

            if(hi == null && lo != null) {
                prefix(kc, ctx);
                hiKey = kc.nonNull().toArray();
            }

            BTree.Cursor cur = ctx.db.tree(index.fileId()).scan(loKey, li, hiKey, hiI);

            return new Iter(ctx, cur);
        }

        private final class Iter implements RowIter {
            private final Ctx ctx;
            private final BTree.Cursor cur;
            private final int file = table.heapFile();

            Iter(Ctx ctx, BTree.Cursor cur) {
                this.ctx = ctx;
                this.cur = cur;
            }

            @Override
            public Object[] next() {
                Object[] row = new Object[width()];
                for(long root = cur.next(); root >= 0; root = cur.next()) {
                    long tid = fetch(ctx, file, root, types, row, need);
                    if(tid < 0) {
                        continue;
                    }

                    if(withTid) {
                        row[types.length] = tid;
                    }

                    if(filter == null || Expr.truthy(filter.eval(row, ctx))) {
                        return row;
                    }
                }

                return null;
            }
        }
    }
}
