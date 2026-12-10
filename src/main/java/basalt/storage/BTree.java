package basalt.storage;

import basalt.SqlException;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

public final class BTree {
    private static final byte LEAF = 1;
    private static final byte INNER = 2;
    private static final int HDR = 16;
    private static final int MAGIC = 0x42545245;
    public static final int MAX_KEY = 2000;
    private static final Consumer<List<byte[]>> IGNORE = removed -> {};

    private static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED;
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED;
    private static final ValueLayout.OfLong TID = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    private final BufferPool pool;
    private final int file;
    private final AtomicInteger pages;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private int root;

    public BTree(BufferPool pool, FileManager files, int file) {
        this.pool = pool;
        this.file = file;
        this.pages = files.pageCount(file);
        if(pages.get() == 0) {
            init();
            return;
        }

        int f = pool.pin(file, 0);
        try {
            MemorySegment meta = pool.page(f);
            root = meta.get(INT, 4);
            if(meta.get(INT, 0) != MAGIC || root == 0) {
                init();
            }
        } finally {
            pool.unpin(f);
        }
    }

    private void init() {
        pages.set(0);
        int metaPage = allocPage();
        int leaf = allocPage();
        int lf = pool.pin(file, leaf);
        try {
            writeNode(pool.page(lf), LEAF, List.of(), null, -1);
            pool.markDirty(lf);
        } finally {
            pool.unpin(lf);
        }

        setRoot(metaPage, leaf);
    }

    private void setRoot(int metaPage, int r) {
        int f = pool.pin(file, metaPage);
        try {
            MemorySegment meta = pool.page(f);
            meta.set(INT, 0, MAGIC);
            meta.set(INT, 4, r);
            pool.markDirty(f);
        } finally {
            pool.unpin(f);
        }

        root = r;
    }

    private int allocPage() {
        int p = pages.getAndIncrement();
        int f = pool.pin(file, p, true);
        pool.markDirty(f);
        pool.unpin(f);

        return p;
    }

    public int file() {
        return file;
    }

    public int pages() {
        return pages.get();
    }

    private static int count(MemorySegment seg) {
        return seg.get(SHORT, 2) & 0xFFFF;
    }

    private static int slot(MemorySegment seg, int i) {
        return seg.get(SHORT, HDR + i * 2L) & 0xFFFF;
    }

    private static int keyLen(MemorySegment seg, int off) {
        return seg.get(SHORT, off) & 0xFFFF;
    }

    private static int link(MemorySegment seg) {
        return seg.get(INT, 8);
    }

    private static int child(MemorySegment seg, int off) {
        return seg.get(INT, off + 2 + keyLen(seg, off));
    }

    static int compare(MemorySegment seg, int off, MemorySegment key, long keyLen) {
        int len = keyLen(seg, off);
        long m = MemorySegment.mismatch(seg, off + 2, off + 2 + len, key, 0, keyLen);
        if(m == -1) {
            return 0;
        }

        if(m == len) {
            return -1;
        }

        if(m == keyLen) {
            return 1;
        }

        int a = seg.get(ValueLayout.JAVA_BYTE, off + 2 + m) & 0xFF;
        int b = key.get(ValueLayout.JAVA_BYTE, m) & 0xFF;

        return a - b;
    }

    static int comparePrefix(MemorySegment seg, int off, MemorySegment prefix, long prefixLen) {
        int len = keyLen(seg, off);
        long m = MemorySegment.mismatch(seg, off + 2, off + 2 + len, prefix, 0, prefixLen);
        if(m == -1 || m == prefixLen) {
            return 0;
        }

        if(m == len) {
            return -1;
        }

        int a = seg.get(ValueLayout.JAVA_BYTE, off + 2 + m) & 0xFF;
        int b = prefix.get(ValueLayout.JAVA_BYTE, m) & 0xFF;

        return a - b;
    }

    private static int lowerBound(MemorySegment seg, MemorySegment key, long keyLen) {
        int lo = 0;
        int hi = count(seg);
        while(lo < hi) {
            int mid = (lo + hi) >>> 1;
            if(compare(seg, slot(seg, mid), key, keyLen) < 0) {
                lo = mid + 1;
                continue;
            }

            hi = mid;
        }

        return lo;
    }

    private static int upperBound(MemorySegment seg, MemorySegment key, long keyLen) {
        int lo = 0;
        int hi = count(seg);
        while(lo < hi) {
            int mid = (lo + hi) >>> 1;
            if(compare(seg, slot(seg, mid), key, keyLen) <= 0) {
                lo = mid + 1;
                continue;
            }

            hi = mid;
        }

        return lo;
    }

    private static int leftmost(MemorySegment seg) {
        return count(seg) == 0 ? link(seg) : child(seg, slot(seg, 0));
    }

    private static long tidAt(MemorySegment seg, long end) {
        return seg.get(TID, end - 8);
    }

    private int leaf(MemorySegment key, long keyLen) {
        int page = root;
        while(true) {
            int f = pool.pin(file, page);
            MemorySegment seg = pool.page(f);
            boolean leaf = seg.get(ValueLayout.JAVA_BYTE, 0) == LEAF;
            int next = leaf ? page : key == null ? leftmost(seg) : childFor(seg, key, keyLen);
            pool.unpin(f);
            if(leaf) {
                return page;
            }

            page = next;
        }
    }

    public int firstLeaf() {
        lock.readLock().lock();
        try {
            return leaf(null, 0);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int vacuumLeaf(int page, LongPredicate dead, Consumer<List<byte[]>> onRemove) {
        lock.writeLock().lock();
        try {
            return prune(page, e -> dead.test(tidAt(MemorySegment.ofArray(e), e.length)), onRemove);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void delete(List<byte[]> batch) {
        lock.writeLock().lock();
        try {
            Map<Integer, Set<ByteBuffer>> byLeaf = new HashMap<>();
            for(byte[] e : batch) {
                int page = leaf(MemorySegment.ofArray(e), e.length);
                byLeaf.computeIfAbsent(page, k -> new HashSet<>()).add(ByteBuffer.wrap(e));
            }

            byLeaf.forEach((page, gone) -> prune(page, e -> gone.contains(ByteBuffer.wrap(e)), IGNORE));
        } finally {
            lock.writeLock().unlock();
        }
    }

    private int prune(int page, Predicate<byte[]> drop, Consumer<List<byte[]>> onRemove) {
        int f = pool.pin(file, page);
        try {
            MemorySegment seg = pool.page(f);
            List<byte[]> keep = new ArrayList<>();
            List<byte[]> gone = new ArrayList<>();
            for(byte[] e : entries(seg)) {
                (drop.test(e) ? gone : keep).add(e);
            }

            int next = link(seg);
            if(!gone.isEmpty()) {
                writeNode(seg, LEAF, keep, null, next);
                onRemove.accept(gone);
                pool.markDirty(f);
            }

            return next;
        } finally {
            pool.unpin(f);
        }
    }

    private static int childFor(MemorySegment seg, MemorySegment key, long keyLen) {
        int i = upperBound(seg, key, keyLen);
        if(i == count(seg)) {
            return link(seg);
        }

        return child(seg, slot(seg, i));
    }

    public void insert(byte[] entry) {
        if(entry.length > MAX_KEY) {
            throw new SqlException(SqlException.PROGRAM_LIMIT, "index row size " + entry.length + " exceeds btree maximum, " + MAX_KEY);
        }

        lock.writeLock().lock();
        try {
            insertLocked(entry);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void insertLocked(byte[] entry) {
        MemorySegment key = MemorySegment.ofArray(entry);
        int[] path = new int[32];
        int depth = 0;
        int page = root;
        while(true) {
            int f = pool.pin(file, page);
            MemorySegment seg = pool.page(f);
            if(seg.get(ValueLayout.JAVA_BYTE, 0) == LEAF) {
                insertLeaf(f, page, entry, key, path, depth);
                return;
            }

            int next = childFor(seg, key, entry.length);
            pool.unpin(f);
            path[depth++] = page;
            page = next;
        }
    }

    private void insertLeaf(int f, int page, byte[] entry, MemorySegment key, int[] path, int depth) {
        Split split;
        try {
            MemorySegment seg = pool.page(f);
            int pos = lowerBound(seg, key, entry.length);
            if(pos < count(seg) && compare(seg, slot(seg, pos), key, entry.length) == 0) {
                return;
            }

            if(tryInsert(seg, pos, entry, -1)) {
                pool.markDirty(f);
                return;
            }

            split = splitLeaf(seg, f, pos, entry);
        } finally {
            pool.unpin(f);
        }

        promote(path, depth, split.sep, page, split.right);
    }

    private record Split(byte[] sep, int right) {
    }

    private static boolean tryInsert(MemorySegment seg, int pos, byte[] entry, int childPage) {
        int n = count(seg);
        int size = 2 + entry.length + (childPage >= 0 ? 4 : 0);
        int upper = seg.get(SHORT, 4) & 0xFFFF;
        if(upper == 0) {
            upper = FileManager.PAGE;
        }

        int start = upper - size;
        if(start < HDR + (n + 1) * 2) {
            return false;
        }

        seg.set(SHORT, start, (short) entry.length);
        MemorySegment.copy(entry, 0, seg, ValueLayout.JAVA_BYTE, start + 2, entry.length);
        if(childPage >= 0) {
            seg.set(INT, start + 2 + entry.length, childPage);
        }

        MemorySegment.copy(seg, HDR + pos * 2L, seg, HDR + (pos + 1) * 2L, (long) (n - pos) * 2);
        seg.set(SHORT, HDR + pos * 2L, (short) start);
        seg.set(SHORT, 4, (short) start);
        seg.set(SHORT, 2, (short) (n + 1));

        return true;
    }

    private static List<byte[]> entries(MemorySegment seg) {
        int n = count(seg);
        List<byte[]> out = new ArrayList<>(n + 1);
        for(int i = 0; i < n; i++) {
            int off = slot(seg, i);
            int len = keyLen(seg, off);
            byte[] b = new byte[len];
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off + 2, b, 0, len);
            out.add(b);
        }

        return out;
    }

    private static List<Integer> children(MemorySegment seg) {
        int n = count(seg);
        List<Integer> out = new ArrayList<>(n + 1);
        for(int i = 0; i < n; i++) {
            out.add(child(seg, slot(seg, i)));
        }

        return out;
    }

    private static void writeNode(MemorySegment seg, byte type, List<byte[]> keys, List<Integer> kids, int link) {
        seg.fill((byte) 0);
        seg.set(ValueLayout.JAVA_BYTE, 0, type);
        seg.set(INT, 8, link);
        for(int i = 0; i < keys.size(); i++) {
            int child = kids == null ? -1 : kids.get(i);
            if(!tryInsert(seg, i, keys.get(i), child)) {
                throw new IllegalStateException("btree node overflow");
            }
        }
    }

    private static int splitPoint(List<byte[]> keys) {
        int total = 0;
        for(byte[] k : keys) {
            total += k.length + 4;
        }

        int acc = 0;
        for(int i = 0; i < keys.size(); i++) {
            acc += keys.get(i).length + 4;
            if(acc >= total / 2) {
                return Math.max(1, Math.min(i + 1, keys.size() - 1));
            }
        }

        return keys.size() / 2;
    }

    private Split splitLeaf(MemorySegment seg, int f, int pos, byte[] entry) {
        List<byte[]> keys = entries(seg);
        keys.add(pos, entry);
        int oldLink = link(seg);
        int k = splitPoint(keys);
        int right = allocPage();
        int rf = pool.pin(file, right);
        try {
            writeNode(pool.page(rf), LEAF, keys.subList(k, keys.size()), null, oldLink);
            pool.markDirty(rf);
        } finally {
            pool.unpin(rf);
        }

        writeNode(seg, LEAF, keys.subList(0, k), null, right);
        pool.markDirty(f);

        return new Split(keys.get(k), right);
    }

    private void promote(int[] path, int depth, byte[] sep, int left, int right) {
        if(depth == 0) {
            newRoot(sep, left, right);
            return;
        }

        int parent = path[depth - 1];
        Split up;
        int f = pool.pin(file, parent);
        try {
            up = insertInner(f, sep, left, right);
        } finally {
            pool.unpin(f);
        }

        if(up != null) {
            promote(path, depth - 1, up.sep, parent, up.right);
        }
    }

    private void newRoot(byte[] sep, int left, int right) {
        int r = allocPage();
        int f = pool.pin(file, r);
        try {
            writeNode(pool.page(f), INNER, List.of(sep), List.of(left), right);
            pool.markDirty(f);
        } finally {
            pool.unpin(f);
        }

        setRoot(0, r);
    }

    private Split insertInner(int f, byte[] sep, int left, int right) {
        MemorySegment seg = pool.page(f);
        List<byte[]> keys = entries(seg);
        List<Integer> kids = children(seg);
        int link = link(seg);
        MemorySegment key = MemorySegment.ofArray(sep);
        int j = upperBound(seg, key, sep.length);
        keys.add(j, sep);
        kids.add(j, left);
        if(j + 1 < kids.size()) {
            kids.set(j + 1, right);
        }

        if(j + 1 >= kids.size()) {
            link = right;
        }

        pool.markDirty(f);
        if(fitsNode(keys, true)) {
            writeNode(seg, INNER, keys, kids, link);
            return null;
        }

        return splitInner(seg, keys, kids, link);
    }

    private static boolean fitsNode(List<byte[]> keys, boolean inner) {
        int size = HDR;
        for(byte[] k : keys) {
            size += 2 + 2 + k.length + (inner ? 4 : 0);
        }

        return size <= FileManager.PAGE;
    }

    private Split splitInner(MemorySegment seg, List<byte[]> keys, List<Integer> kids, int link) {
        int mid = splitPoint(keys);
        byte[] upKey = keys.get(mid);
        int right = allocPage();
        int rf = pool.pin(file, right);
        try {
            writeNode(pool.page(rf), INNER, keys.subList(mid + 1, keys.size()), kids.subList(mid + 1, kids.size()), link);
            pool.markDirty(rf);
        } finally {
            pool.unpin(rf);
        }

        writeNode(seg, INNER, keys.subList(0, mid), kids.subList(0, mid), kids.get(mid));

        return new Split(upKey, right);
    }

    public Cursor scan(byte[] lo, boolean loInc, byte[] hi, boolean hiInc) {
        return new Cursor(lo, loInc, hi, hiInc);
    }

    public final class Cursor {
        private final MemorySegment loSeg;
        private final long loLen;
        private final boolean loInc;
        private final MemorySegment hiSeg;
        private final long hiLen;
        private final boolean hiInc;
        private long[] tids = new long[256];
        private int n;
        private int i;
        private int nextPage = -2;
        private boolean done;

        Cursor(byte[] lo, boolean loInc, byte[] hi, boolean hiInc) {
            this.loSeg = lo == null ? null : MemorySegment.ofArray(lo);
            this.loLen = lo == null ? 0 : lo.length;
            this.loInc = loInc;
            this.hiSeg = hi == null ? null : MemorySegment.ofArray(hi);
            this.hiLen = hi == null ? 0 : hi.length;
            this.hiInc = hiInc;
        }

        public long next() {
            while(i >= n) {
                if(done) {
                    return -1;
                }

                fill();
            }

            return tids[i++];
        }

        private void fill() {
            n = 0;
            i = 0;
            lock.readLock().lock();
            try {
                if(nextPage == -2) {
                    first();
                    return;
                }

                collect(nextPage, 0);
            } finally {
                lock.readLock().unlock();
            }
        }

        private void first() {
            int page = leaf(loSeg, loLen);
            collect(page, startPos(page));
        }

        private int startPos(int page) {
            if(loSeg == null) {
                return 0;
            }

            int f = pool.pin(file, page);
            try {
                return lowerBound(pool.page(f), loSeg, loLen);
            } finally {
                pool.unpin(f);
            }
        }

        private void collect(int page, int from) {
            int f = pool.pin(file, page);
            try {
                MemorySegment seg = pool.page(f);
                int cnt = count(seg);
                if(tids.length < cnt) {
                    tids = new long[cnt];
                }

                for(int k = from; k < cnt && !done; k++) {
                    take(seg, slot(seg, k));
                }

                nextPage = link(seg);
                if(nextPage < 0) {
                    done = true;
                }
            } finally {
                pool.unpin(f);
            }
        }

        private void take(MemorySegment seg, int off) {
            if(loSeg != null && !loInc && comparePrefix(seg, off, loSeg, loLen) == 0) {
                return;
            }

            if(hiSeg != null) {
                int c = comparePrefix(seg, off, hiSeg, hiLen);
                if(c > 0 || (c == 0 && !hiInc)) {
                    done = true;
                    return;
                }
            }

            tids[n++] = tidAt(seg, off + 2 + keyLen(seg, off));
        }
    }
}
