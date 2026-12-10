package basalt.storage;

import basalt.SqlException;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

public final class BufferPool {
    public static final int PAGE = FileManager.PAGE;
    private static final int CLEANUP = Integer.MIN_VALUE / 2;

    private final FileManager files;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment mem;
    private final MemorySegment[] slices;
    private final int frames;
    private final long[] frameKey;
    private final AtomicIntegerArray pins;
    private final boolean[] dirty;
    private final byte[] ref;
    private final ConcurrentHashMap<Long, Integer> table;
    private final ReentrantLock missLock = new ReentrantLock();
    private int hand;
    private final AtomicInteger dirtyCount = new AtomicInteger();

    public BufferPool(FileManager files, long bytes) {
        this.files = files;
        this.frames = (int) Math.max(64, bytes / PAGE);
        this.mem = arena.allocate((long) frames * PAGE, 4096);
        this.slices = new MemorySegment[frames];
        for(int i = 0; i < frames; i++) {
            slices[i] = mem.asSlice((long) i * PAGE, PAGE);
        }

        this.frameKey = new long[frames];
        java.util.Arrays.fill(frameKey, -1);
        this.pins = new AtomicIntegerArray(frames);
        this.dirty = new boolean[frames];
        this.ref = new byte[frames];
        this.table = new ConcurrentHashMap<>(frames * 2);
    }

    public static long key(int file, int page) {
        return ((long) file << 32) | (page & 0xFFFFFFFFL);
    }

    public int frames() {
        return frames;
    }

    public int dirtyCount() {
        return dirtyCount.get();
    }

    public MemorySegment page(int frame) {
        return slices[frame];
    }

    public int pin(int file, int page) {
        return pin(file, page, false);
    }

    public int pin(int file, int page, boolean fresh) {
        long key = key(file, page);
        while(true) {
            Integer f = table.get(key);
            int got = f == null ? load(key, file, page, fresh) : -1;
            if(got >= 0) {
                return got;
            }

            if(f != null && tryPin(f, key)) {
                return f;
            }

            Thread.yield();
        }
    }

    private boolean tryPin(int f, long key) {
        while(true) {
            int p = pins.get(f);
            if(p < 0) {
                return false;
            }

            if(pins.compareAndSet(f, p, p + 1)) {
                break;
            }
        }

        if(frameKey[f] != key) {
            pins.decrementAndGet(f);
            return false;
        }

        ref[f] = 1;

        return true;
    }

    private int load(long key, int file, int page, boolean fresh) {
        missLock.lock();
        try {
            if(table.containsKey(key)) {
                return -1;
            }

            int v = victim();
            long old = frameKey[v];
            if(old != -1) {
                table.remove(old);
            }

            frameKey[v] = key;
            if(fresh) {
                slices[v].fill((byte) 0);
            }

            if(!fresh) {
                files.read(file, page, slices[v]);
            }

            ref[v] = 1;
            pins.set(v, 1);
            table.put(key, v);

            return v;
        } finally {
            missLock.unlock();
        }
    }

    private int victim() {
        for(int n = 0; n < frames * 3; n++) {
            int f = hand;
            hand = (hand + 1) % frames;
            if(dirty[f] || pins.get(f) != 0) {
                continue;
            }

            if(ref[f] != 0) {
                ref[f] = 0;
                continue;
            }

            if(!pins.compareAndSet(f, 0, -1)) {
                continue;
            }

            if(!dirty[f]) {
                return f;
            }

            pins.set(f, 0);
        }

        throw new SqlException(SqlException.PROGRAM_LIMIT, "out of buffer space: too many changed pages in one transaction; raise --cache");
    }

    public boolean tryCleanup(int frame) {
        return pins.compareAndSet(frame, 1, CLEANUP);
    }

    public void endCleanup(int frame) {
        pins.set(frame, 1);
    }

    public void unpin(int frame) {
        pins.decrementAndGet(frame);
    }

    public void markDirty(int frame) {
        if(dirty[frame]) {
            return;
        }

        dirty[frame] = true;
        dirtyCount.incrementAndGet();
    }

    public record DirtyPage(int frame, int file, int page) {
    }

    public List<DirtyPage> dirtyPages() {
        List<DirtyPage> out = new ArrayList<>();
        for(int f = 0; f < frames; f++) {
            if(dirty[f]) {
                long k = frameKey[f];
                out.add(new DirtyPage(f, (int) (k >>> 32), (int) k));
            }
        }

        return out;
    }

    public void clearDirty(List<DirtyPage> pages) {
        for(DirtyPage p : pages) {
            dirty[p.frame()] = false;
        }

        dirtyCount.addAndGet(-pages.size());
    }

    public void dropFile(int file) {
        missLock.lock();
        try {
            for(int f = 0; f < frames; f++) {
                dropFrame(f, file);
            }
        } finally {
            missLock.unlock();
        }
    }

    private void dropFrame(int f, int file) {
        long k = frameKey[f];
        if(k == -1 || (int) (k >>> 32) != file) {
            return;
        }

        if(dirty[f]) {
            dirty[f] = false;
            dirtyCount.decrementAndGet();
        }

        table.remove(k);
        frameKey[f] = -1;
    }

    public void close() {
        arena.close();
    }
}
