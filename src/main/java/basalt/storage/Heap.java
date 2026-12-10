package basalt.storage;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

public final class Heap {
    public static final int HDR = 16;
    public static final int TUPLE_HDR = 24;
    public static final long HEAP_ONLY = 1L << 62;
    public static final long COLD = 1L << 63;

    private static final VarHandle COUNT = ValueLayout.JAVA_SHORT.varHandle();
    private static final VarHandle SLOT = ValueLayout.JAVA_SHORT.varHandle();
    private static final int READY = 4;
    private static final int FREED = 8;
    private static final int PENDING = 2;
    private static final VarHandle XMAX = ValueLayout.JAVA_LONG.varHandle();
    private static final VarHandle NEXT = ValueLayout.JAVA_LONG.varHandle();
    private static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED;

    private final BufferPool pool;
    private final int file;
    private final AtomicInteger pages;
    private volatile int target;
    private final ReentrantLock[] latches = new ReentrantLock[256];
    private final Reclaim reclaim;
    private final AtomicLong kills = new AtomicLong();
    private final Queue<Garbage> garbage = new PriorityBlockingQueue<>(64, Comparator.comparingLong(Garbage::xid));
    private final Set<Integer> listed = ConcurrentHashMap.newKeySet();

    private record Garbage(int page, long xid) {
    }

    public interface Reclaim {
        boolean dead(long xmin, long xmax);

        long horizon();

        long stamp();

        void log(int file, int page, byte[] plan);
    }

    public static final Reclaim KEEP = new Reclaim() {
        @Override
        public boolean dead(long xmin, long xmax) {
            return false;
        }

        @Override
        public long horizon() {
            return 0;
        }

        @Override
        public long stamp() {
            return 0;
        }

        @Override
        public void log(int file, int page, byte[] plan) {
        }
    };

    public Heap(BufferPool pool, FileManager files, int file) {
        this(pool, files, file, KEEP);
    }

    public Heap(BufferPool pool, FileManager files, int file, Reclaim reclaim) {
        this.pool = pool;
        this.file = file;
        this.reclaim = reclaim;
        this.pages = files.pageCount(file);
        this.target = Math.max(0, pages.get() - 1);
        for(int i = 0; i < latches.length; i++) {
            latches[i] = new ReentrantLock();
        }
    }

    public int file() {
        return file;
    }

    public int pages() {
        return pages.get();
    }

    public static long tid(int page, int slot) {
        return ((long) page << 16) | slot;
    }

    public static int pageOf(long tid) {
        return (int) (tid >>> 16);
    }

    public static int slotOf(long tid) {
        return (int) (tid & 0xFFFF);
    }

    public static int count(MemorySegment seg) {
        return ((short) COUNT.getAcquire(seg, 0L)) & 0xFFFF;
    }

    private static int upper(MemorySegment seg) {
        int u = seg.get(SHORT, 2) & 0xFFFF;

        return u == 0 ? FileManager.PAGE : u;
    }

    public static int offset(MemorySegment seg, int slot) {
        return ((short) SLOT.getAcquire(seg, HDR + slot * 4L)) & 0xFFFF;
    }

    private static void setSlot(MemorySegment seg, int slot, int off, int len) {
        seg.set(SHORT, HDR + slot * 4L + 2, (short) len);
        SLOT.setRelease(seg, HDR + slot * 4L, (short) off);
    }

    public static boolean stub(MemorySegment seg, int slot) {
        return length(seg, slot) == TUPLE_HDR;
    }

    public static int length(MemorySegment seg, int slot) {
        return seg.get(SHORT, HDR + slot * 4L + 2) & 0xFFFF;
    }

    public static long xmin(MemorySegment seg, int off) {
        return seg.get(ValueLayout.JAVA_LONG, off) & ~HEAP_ONLY;
    }

    public static boolean heapOnly(MemorySegment seg, int off) {
        return (seg.get(ValueLayout.JAVA_LONG, off) & HEAP_ONLY) != 0;
    }

    public static long next(MemorySegment seg, int off) {
        long n = (long) NEXT.getAcquire(seg, (long) off + 16);

        return n < 0 ? 0 : n;
    }

    public static long successor(MemorySegment seg, int off) {
        return link(seg, off) & ~COLD;
    }

    private static long link(MemorySegment seg, int off) {
        return (long) NEXT.getAcquire(seg, (long) off + 16);
    }

    public static void setNext(MemorySegment seg, int off, long next) {
        NEXT.setRelease(seg, (long) off + 16, next);
    }

    public static long xmax(MemorySegment seg, int off) {
        return (long) XMAX.getAcquire(seg, (long) off + 8);
    }

    private static int fits(MemorySegment seg, int size, boolean newSlot) {
        int slots = count(seg) + (newSlot ? 1 : 0);
        int start = (upper(seg) - size) & ~7;

        return start < HDR + slots * 4 ? -1 : start;
    }

    private int reusable(MemorySegment seg, int page) {
        promote(seg);
        if(seg.get(SHORT, READY) == 0) {
            return -1;
        }

        int n = count(seg);
        for(int s = page == 0 ? 1 : 0; s < n; s++) {
            if(offset(seg, s) == 0 && length(seg, s) == 0) {
                return s;
            }
        }

        seg.set(SHORT, READY, (short) 0);

        return -1;
    }

    private void promote(MemorySegment seg) {
        long freed = seg.get(ValueLayout.JAVA_LONG, FREED);
        if(freed == 0 || reclaim.horizon() <= freed) {
            return;
        }

        int n = count(seg);
        int ready = 0;
        for(int s = 0; s < n; s++) {
            if(offset(seg, s) == 0 && length(seg, s) == PENDING) {
                setSlot(seg, s, 0, 0);
            }

            ready += offset(seg, s) == 0 && length(seg, s) == 0 ? 1 : 0;
        }

        seg.set(SHORT, READY, (short) ready);
        seg.set(ValueLayout.JAVA_LONG, FREED, 0L);
    }

    public long insert(byte[] data, long xmin) {
        return insert(data, xmin, -1, null);
    }

    public long insertOn(int page, byte[] data, long xmin, LongConsumer onInsert) {
        if(page < 0 || page >= pages.get()) {
            return -1;
        }

        int size = TUPLE_HDR + data.length;
        long tid = tryPage(page, data, xmin, size, false, onInsert);
        if(tid >= 0 || !compact(page)) {
            return tid;
        }

        return tryPage(page, data, xmin, size, false, onInsert);
    }

    public long insert(byte[] data, long xmin, int prefer, LongConsumer onInsert) {
        int size = TUPLE_HDR + data.length;
        long hit = insertOn(prefer, data, xmin, onInsert);
        if(hit >= 0) {
            return hit;
        }

        while(true) {
            int page = target;
            boolean fresh = page >= pages.get();
            long tid = tryPage(page, data, xmin, size, fresh, onInsert);
            if(tid >= 0) {
                return tid;
            }

            if(target == page) {
                target = nextTarget(page);
            }
        }
    }

    private int nextTarget(int page) {
        while(true) {
            Garbage g = garbage.poll();
            if(g != null && g.xid() >= reclaim.horizon()) {
                garbage.add(g);
                g = null;
            }

            if(g == null) {
                return Math.max(pages.get(), page + 1);
            }

            if(reclaimed(g.page(), page)) {
                return g.page();
            }
        }
    }

    private boolean reclaimed(int page, int current) {
        listed.remove(page);
        if(page == current) {
            return false;
        }

        compact(page);

        return room(page) >= FileManager.PAGE / 5;
    }

    private int room(int page) {
        int frame = pool.pin(file, page);
        try {
            MemorySegment seg = pool.page(frame);

            return upper(seg) - HDR - count(seg) * 4;
        } finally {
            pool.unpin(frame);
        }
    }

    private void note(int page, long xid) {
        if(page != target && listed.add(page)) {
            garbage.add(new Garbage(page, xid));
        }
    }

    public long kills() {
        return kills.get();
    }

    public void resetKills() {
        kills.set(0);
    }

    public void vacuum(int page, Set<Long> dead) {
        compact(page);
        int frame = pool.pin(file, page);
        try {
            collectKilled(pool.page(frame), page, dead);
        } finally {
            pool.unpin(frame);
        }

        if(room(page) >= FileManager.PAGE / 5) {
            note(page, 0);
        }
    }

    public boolean release(int page, List<Integer> slots) {
        return rewrite(page, seg -> {
            List<Integer> still = slots.stream().filter(s -> killed(seg, s)).toList();

            return still.isEmpty() ? null : encode(still, List.of());
        });
    }

    private static void collectKilled(MemorySegment seg, int page, Set<Long> dead) {
        int n = count(seg);
        for(int s = 0; s < n; s++) {
            if(killed(seg, s)) {
                dead.add(tid(page, s));
            }
        }
    }

    private static boolean killed(MemorySegment seg, int slot) {
        return offset(seg, slot) == 0 && length(seg, slot) == 1;
    }

    private ReentrantLock latch(int page) {
        return latches[page & (latches.length - 1)];
    }

    private long tryPage(int page, byte[] data, long xmin, int size, boolean fresh, LongConsumer onInsert) {
        int frame = pool.pin(file, page, fresh);
        if(fresh) {
            pages.accumulateAndGet(page + 1, Math::max);
        }

        ReentrantLock latch = latch(page);
        latch.lock();
        try {
            MemorySegment seg = pool.page(frame);
            int slot = reusable(seg, page);
            int start = fits(seg, size, slot < 0);
            if(start < 0) {
                return -1;
            }

            long tid = tid(page, write(seg, start, data, xmin, slot));
            if(onInsert != null) {
                onInsert.accept(tid);
            }

            pool.markDirty(frame);

            return tid;
        } finally {
            latch.unlock();
            pool.unpin(frame);
        }
    }

    private static int write(MemorySegment seg, int start, byte[] data, long xmin, int reuse) {
        int slot = reuse >= 0 ? reuse : count(seg);
        seg.set(ValueLayout.JAVA_LONG, start, xmin);
        seg.set(ValueLayout.JAVA_LONG, start + 8, 0L);
        seg.set(ValueLayout.JAVA_LONG, start + 16, 0L);
        MemorySegment.copy(data, 0, seg, ValueLayout.JAVA_BYTE, start + TUPLE_HDR, data.length);
        setSlot(seg, slot, start, TUPLE_HDR + data.length);
        seg.set(SHORT, 2, (short) start);
        if(reuse < 0) {
            COUNT.setRelease(seg, 0L, (short) (slot + 1));
        }

        if(reuse >= 0) {
            seg.set(SHORT, READY, (short) Math.max(0, seg.get(SHORT, READY) - 1));
        }

        return slot;
    }

    public void touch(int page) {
        if(page >= pages.get()) {
            pages.accumulateAndGet(page + 1, Math::max);
        }
    }

    public void claimPage(int page) {
        pages.accumulateAndGet(page + 1, Math::max);
        if(page > target) {
            target = page;
        }
    }

    public void insertAt(long tid, byte[] data, long xmin) {
        int page = pageOf(tid);
        int slot = slotOf(tid);
        boolean fresh = page >= pages.get();
        claimPage(page);
        int frame = pool.pin(file, page, fresh);
        try {
            MemorySegment seg = pool.page(frame);
            int n = count(seg);
            if(slot < n && offset(seg, slot) != 0) {
                return;
            }

            int start = fits(seg, TUPLE_HDR + data.length, slot >= n);
            if(start < 0 || slot > n) {
                throw new IllegalStateException("replay mismatch at " + file + ":" + page + "/" + slot);
            }

            write(seg, start, data, xmin, slot < n ? slot : -1);
            pool.markDirty(frame);
        } finally {
            pool.unpin(frame);
        }
    }

    public void setXmax(long tid, long xmax, long next) {
        setXmax(tid, xmax, next, null);
    }

    public void setXmax(long tid, long xmax, long next, Runnable onSet) {
        note(pageOf(tid), xmax);
        onTuple(tid, (seg, off) -> {
            setNext(seg, off, next);
            XMAX.setRelease(seg, (long) off + 8, xmax);
            if(onSet != null) {
                onSet.run();
            }

            return true;
        });
    }

    public void prune(long root, long target) {
        if(pageOf(root) != pageOf(target)) {
            return;
        }

        onTuple(root, (seg, off) -> {
            if(offset(seg, slotOf(target)) == 0) {
                return false;
            }

            setNext(seg, off, target);
            return true;
        });
    }

    public boolean casXmax(long tid, long expect, long xmax) {
        return onTuple(tid, (seg, off) -> XMAX.compareAndSet(seg, (long) off + 8, expect, xmax));
    }

    private interface TupleOp {
        boolean apply(MemorySegment seg, int off);
    }

    private boolean onTuple(long tid, TupleOp op) {
        int frame = pool.pin(file, pageOf(tid));
        ReentrantLock latch = latch(pageOf(tid));
        latch.lock();
        try {
            MemorySegment seg = pool.page(frame);
            int off = offset(seg, slotOf(tid));
            boolean changed = off != 0 && op.apply(seg, off);
            if(changed) {
                pool.markDirty(frame);
            }

            return changed;
        } finally {
            latch.unlock();
            pool.unpin(frame);
        }
    }

    private boolean compact(int page) {
        return rewrite(page, seg -> plan(seg, page));
    }

    private boolean rewrite(int page, Function<MemorySegment, byte[]> planner) {
        int frame = pool.pin(file, page);
        ReentrantLock latch = latch(page);
        latch.lock();
        try {
            byte[] plan = cleanup(frame, planner);
            if(plan == null) {
                return false;
            }

            reclaim.log(file, page, plan);
            pool.markDirty(frame);

            return true;
        } finally {
            latch.unlock();
            pool.unpin(frame);
        }
    }

    private byte[] cleanup(int frame, Function<MemorySegment, byte[]> planner) {
        if(!pool.tryCleanup(frame)) {
            return null;
        }

        try {
            MemorySegment seg = pool.page(frame);
            promote(seg);
            byte[] plan = planner.apply(seg);
            if(plan != null) {
                apply(seg, plan);
            }

            return plan;
        } finally {
            pool.endCleanup(frame);
        }
    }

    public void replayPrune(int page, byte[] plan) {
        int frame = pool.pin(file, page);
        try {
            apply(pool.page(frame), plan);
            pool.markDirty(frame);
        } finally {
            pool.unpin(frame);
        }
    }

    private static final byte LINK = 0;
    private static final byte STUB = 1;
    private static final byte KILL = 2;

    private record Link(int slot, long next, byte mode) {
    }

    private byte[] plan(MemorySegment seg, int page) {
        int n = count(seg);
        boolean[] reached = new boolean[n];
        List<Integer> freed = new ArrayList<>();
        List<Link> links = new ArrayList<>();
        boolean changed = false;
        for(int s = 0; s < n; s++) {
            int off = offset(seg, s);
            if(off != 0 && !heapOnly(seg, off)) {
                changed |= planChain(seg, page, s, reached, freed, links);
            }
        }

        for(int s = 0; s < n; s++) {
            int off = offset(seg, s);
            if(off != 0 && !reached[s] && heapOnly(seg, off) && reclaim.dead(xmin(seg, off), xmax(seg, off))) {
                freed.add(s);
            }
        }

        if(freed.isEmpty() && !changed) {
            return null;
        }

        return encode(freed, links);
    }

    private byte[] encode(List<Integer> freed, List<Link> links) {
        ByteBuffer bb = ByteBuffer.allocate(16 + freed.size() * 2 + links.size() * 11);
        bb.putLong(reclaim.stamp()).putInt(freed.size());
        freed.forEach(f -> bb.putShort(f.shortValue()));
        bb.putInt(links.size());
        links.forEach(l -> bb.putShort((short) l.slot()).putLong(l.next()).put(l.mode()));

        return bb.array();
    }

    private List<Integer> chain(MemorySegment seg, int page, int root, boolean[] reached) {
        List<Integer> out = new ArrayList<>();
        int s = root;
        while(s >= 0 && s < reached.length && !reached[s] && offset(seg, s) != 0) {
            reached[s] = true;
            out.add(s);
            long next = next(seg, offset(seg, s));
            s = next != 0 && pageOf(next) == page ? slotOf(next) : -1;
        }

        return out;
    }

    private boolean planChain(MemorySegment seg, int page, int root, boolean[] reached, List<Integer> freed, List<Link> links) {
        List<Integer> chain = chain(seg, page, root, reached);
        int live = -1;
        for(int i = 0; i < chain.size() && live < 0; i++) {
            int off = offset(seg, chain.get(i));
            live = reclaim.dead(xmin(seg, off), xmax(seg, off)) ? -1 : i;
        }

        int rootOff = offset(seg, root);
        if(live == 0) {
            long cur = link(seg, rootOff);
            if(cur != 0) {
                links.add(new Link(root, cur, LINK));
            }

            return false;
        }

        int stop = live < 0 ? chain.size() : live;
        freed.addAll(chain.subList(1, stop));
        if(live < 0) {
            links.add(new Link(root, 0, KILL));
            return true;
        }

        long next = tid(page, chain.get(live));
        links.add(new Link(root, next, STUB));

        return stop > 1 || !stub(seg, root) || link(seg, rootOff) != next;
    }

    private void apply(MemorySegment seg, byte[] plan) {
        ByteBuffer bb = ByteBuffer.wrap(plan);
        long stamp = bb.getLong();
        int nf = bb.getInt();
        for(int i = 0; i < nf; i++) {
            setSlot(seg, bb.getShort() & 0xFFFF, 0, PENDING);
        }

        int nl = bb.getInt();
        for(int i = 0; i < nl; i++) {
            applyLink(seg, bb.getShort() & 0xFFFF, bb.getLong(), bb.get());
        }

        if(nf > 0) {
            seg.set(ValueLayout.JAVA_LONG, FREED, Math.max(stamp, seg.get(ValueLayout.JAVA_LONG, FREED)));
        }

        pack(seg);
    }

    private void applyLink(MemorySegment seg, int slot, long next, byte mode) {
        if(mode == KILL) {
            setSlot(seg, slot, 0, 1);
            kills.incrementAndGet();

            return;
        }

        setNext(seg, offset(seg, slot), next);
        if(mode == STUB) {
            setSlot(seg, slot, offset(seg, slot), TUPLE_HDR);
        }
    }

    private static void pack(MemorySegment seg) {
        int n = count(seg);
        byte[] tmp = new byte[FileManager.PAGE];
        int[] moved = new int[n];
        int upper = FileManager.PAGE;
        for(int s = 0; s < n; s++) {
            int off = offset(seg, s);
            if(off == 0) {
                continue;
            }

            int len = length(seg, s);
            upper = (upper - len) & ~7;
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off, tmp, upper, len);
            moved[s] = upper;
        }

        MemorySegment.copy(tmp, upper, seg, ValueLayout.JAVA_BYTE, upper, FileManager.PAGE - upper);
        for(int s = 0; s < n; s++) {
            if(moved[s] != 0) {
                setSlot(seg, s, moved[s], length(seg, s));
            }
        }

        seg.set(SHORT, 2, (short) upper);
    }

    public long[] header(long tid) {
        int frame = pool.pin(file, pageOf(tid));
        try {
            MemorySegment seg = pool.page(frame);
            int off = offset(seg, slotOf(tid));

            return new long[] { xmin(seg, off), xmax(seg, off), next(seg, off) };
        } finally {
            pool.unpin(frame);
        }
    }

    public byte[] data(long tid) {
        int frame = pool.pin(file, pageOf(tid));
        try {
            MemorySegment seg = pool.page(frame);
            int slot = slotOf(tid);
            int off = offset(seg, slot);
            int len = length(seg, slot) - TUPLE_HDR;
            byte[] out = new byte[len];
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off + TUPLE_HDR, out, 0, len);

            return out;
        } finally {
            pool.unpin(frame);
        }
    }

    public BufferPool pool() {
        return pool;
    }
}
