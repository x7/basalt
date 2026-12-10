package basalt;

import basalt.catalog.Catalog;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.storage.BTree;
import basalt.storage.BufferPool;
import basalt.storage.FileManager;
import basalt.storage.Heap;
import basalt.storage.KeyCodec;
import basalt.storage.RowCodec;
import basalt.storage.Wal;
import basalt.txn.TxnLock;
import basalt.txn.TxnManager;
import basalt.types.Type;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.StampedLock;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

public final class Database implements Closeable {
    public record Options(Path dir, long cacheBytes, boolean fsync, long checkpointWalBytes) {
        public static Options defaults(Path dir) {
            return new Options(dir, 512L << 20, true, 256L << 20);
        }
    }

    private static final int MAGIC = 0x42534c54;

    private final Options opts;
    private final Path dir;
    private final FileManager files;
    private final BufferPool pool;
    private final ConcurrentHashMap<Integer, Heap> heaps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, BTree> trees = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final AtomicInteger oids = new AtomicInteger(16384);
    private static final long AUTOVACUUM_NANOS = 2_000_000_000L;

    private volatile Catalog catalog = Catalog.empty();
    private TxnManager txns;
    private Wal wal;
    private long checkpointNo;
    private final AtomicLong vacuums = new AtomicLong();
    private Thread vacuumer;
    private long walSeq;
    private volatile boolean closed;
    private volatile Pending pending;
    private final ConcurrentHashMap<Integer, Long> reserved = new ConcurrentHashMap<>();
    private final ReentrantLock pressure = new ReentrantLock();
    private final StampedLock ops = new StampedLock();
    private final TxnLock catalogLock = new TxnLock();
    private final ReentrantLock[] keyLocks = new ReentrantLock[4096];
    private final java.util.concurrent.atomic.AtomicBoolean checkpointing = new java.util.concurrent.atomic.AtomicBoolean();

    private Database(Options opts) {
        this.opts = opts;
        this.dir = opts.dir();
        this.files = new FileManager(dir.resolve("base"));
        this.pool = new BufferPool(files, opts.cacheBytes());
        for(int i = 0; i < keyLocks.length; i++) {
            keyLocks[i] = new ReentrantLock();
        }
    }

    public static Database open(Options opts) {
        Database db = new Database(opts);
        db.recover();
        db.vacuumer = Thread.ofPlatform().daemon().name("basalt-autovacuum").start(db::autovacuum);

        return db;
    }

    public Catalog catalog() {
        return catalog;
    }

    public TxnManager txns() {
        return txns;
    }

    public Heap heap(int file) {
        return heaps.computeIfAbsent(file, f -> new Heap(pool, files, f, reclaim));
    }

    private final Heap.Reclaim reclaim = new Heap.Reclaim() {
        @Override
        public boolean dead(long xmin, long xmax) {
            return txns.deadToAll(xmin, xmax);
        }

        @Override
        public long horizon() {
            return txns.horizon();
        }

        @Override
        public long stamp() {
            return txns.nextXid();
        }

        @Override
        public void log(int file, int page, byte[] plan) {
            wal.append(new Wal.Rec(Wal.PRUNE).putInt(file).putInt(page).putBytes(plan));
        }
    };

    public BTree tree(int file) {
        return trees.computeIfAbsent(file, f -> new BTree(pool, files, f));
    }

    public int allocOid(long xid) {
        int id = oids.getAndIncrement();
        reserved.put(id, xid);

        return id;
    }

    public BufferPool pool() {
        return pool;
    }

    public void freshFile(int file) {
        pool.dropFile(file);
        heaps.remove(file);
        trees.remove(file);
        files.truncate(file);
    }

    public static Type[] types(Table t) {
        Type[] out = new Type[t.columns().size()];
        for(int i = 0; i < out.length; i++) {
            out[i] = t.columns().get(i).type();
        }

        return out;
    }

    public long insert(Table t, Object[] row, long xid) {
        return insert(t, row, xid, false, -1);
    }

    public long insert(Table t, Object[] row, long xid, boolean heapOnly, int preferPage) {
        byte[] data = RowCodec.encode(types(t), row);
        long xmin = heapOnly ? xid | Heap.HEAP_ONLY : xid;
        relieve();

        return shared(() -> {
            Heap h = heap(t.heapFile());
            LongConsumer log = at -> logInsert(t, xmin, at, data);
            if(heapOnly) {
                return h.insertOn(preferPage, data, xmin, log);
            }

            long tid = h.insert(data, xmin, preferPage, log);
            indexRow(t, row, tid, null);

            return tid;
        });
    }

    private <T> T shared(Supplier<T> work) {
        long stamp = ops.readLock();
        try {
            return work.get();
        } finally {
            ops.unlockRead(stamp);
        }
    }

    private void shared(Runnable work) {
        shared(() -> {
            work.run();
            return null;
        });
    }

    private void logInsert(Table t, long xmin, long tid, byte[] data) {
        wal.append(new Wal.Rec(Wal.INSERT).putLong(xmin).putInt(t.heapFile()).putInt(t.id()).putLong(tid).putBytes(data));
    }

    public void indexRow(Table t, Object[] row, long tid, Index only) {
        KeyCodec kc = new KeyCodec();
        for(Index ix : t.indexes()) {
            if(only != null && ix.id() != only.id()) {
                continue;
            }

            tree(ix.fileId()).insert(key(kc, t, ix, row).withTid(tid));
        }
    }

    public static KeyCodec key(KeyCodec kc, Table t, Index ix, Object[] row) {
        kc.reset();
        for(int c : ix.columns()) {
            kc.add(t.columns().get(c).type(), row[c]);
        }

        return kc;
    }

    public void delete(Table t, long tid, long xid) {
        setXmax(t, tid, xid, 0);
    }

    public void setXmax(Table t, long tid, long xid, long next) {
        Wal.Rec rec = new Wal.Rec(Wal.XMAX).putLong(xid).putInt(t.heapFile()).putLong(tid).putLong(next);
        relieve();
        shared(() -> heap(t.heapFile()).setXmax(tid, xid, next, () -> wal.append(rec)));
    }

    public void vacuum(int tableId) {
        long owner = -vacuums.incrementAndGet();
        catalogLock.shared(owner);
        try {
            Table t = catalog.byId(tableId);
            if(t != null) {
                vacuumTable(t);
            }
        } finally {
            catalogLock.release(owner);
        }
    }

    private void vacuumTable(Table t) {
        Heap h = heap(t.heapFile());
        h.resetKills();
        Set<Long> dead = new HashSet<>();
        int n = h.pages();
        for(int p = 0; p < n; p++) {
            relieve();
            int page = p;
            shared(() -> h.vacuum(page, dead));
        }

        if(dead.isEmpty()) {
            return;
        }

        for(Index ix : t.indexes()) {
            vacuumIndex(tree(ix.fileId()), dead);
        }

        Map<Integer, List<Integer>> byPage = new HashMap<>();
        dead.forEach(tid -> byPage.computeIfAbsent(Heap.pageOf(tid), k -> new ArrayList<>()).add(Heap.slotOf(tid)));
        byPage.forEach((page, slots) -> {
            relieve();
            shared(() -> h.release(page, slots));
        });
    }

    private void vacuumIndex(BTree tree, Set<Long> dead) {
        int leaf = tree.firstLeaf();
        while(leaf >= 0) {
            relieve();
            int cur = leaf;
            leaf = shared(() -> tree.vacuumLeaf(cur, dead::contains, gone -> logIndexDelete(tree.file(), gone)));
        }
    }

    private void logIndexDelete(int file, List<byte[]> entries) {
        Wal.Rec rec = new Wal.Rec(Wal.INDEX_DELETE).putInt(file).putInt(entries.size());
        entries.forEach(rec::putBytes);
        wal.append(rec);
    }

    private void autovacuum() {
        while(!closed) {
            LockSupport.parkNanos(AUTOVACUUM_NANOS);
            catalog.tables().forEach(this::maybeVacuum);
        }
    }

    private void maybeVacuum(Table t) {
        Heap h = heap(t.heapFile());
        if(closed || h.kills() < Math.max(1000, h.pages() * 12L)) {
            return;
        }

        try {
            vacuum(t.id());
        } catch(RuntimeException e) {
            System.err.println("autovacuum of " + t.name() + " failed: " + e);
        }
    }

    public void prune(int heapFile, long root, long target) {
        shared(() -> heap(heapFile).prune(root, target));
    }

    public boolean lockRow(Table t, long tid, long expect, long xid) {
        return shared(() -> heap(t.heapFile()).casXmax(tid, expect, xid));
    }

    public TxnLock catalogLock() {
        return catalogLock;
    }

    public int keyStripe(int index, byte[] key) {
        int h = index * 31 + java.util.Arrays.hashCode(key);
        h ^= h >>> 16;

        return h & (keyLocks.length - 1);
    }

    public ReentrantLock keyLock(int stripe) {
        return keyLocks[stripe];
    }

    private long append(Wal.Rec rec) {
        return shared(() -> wal.append(rec));
    }

    private record Pending(long xid, Catalog catalog) {
    }

    public void logCatalog(long xid, Catalog c) {
        shared(() -> {
            pending = new Pending(xid, c);
            wal.append(new Wal.Rec(Wal.CATALOG).putLong(xid).putBytes(c.serialize()));
        });
    }

    private void settle(long xid) {
        reserved.values().removeIf(x -> x == xid);
        Pending p = pending;
        if(p != null && p.xid() == xid) {
            pending = null;
        }
    }

    public long nextval(long key, long start) {
        AtomicLong seq = sequences.computeIfAbsent(key, k -> new AtomicLong(start - 1));
        return shared(() -> {
            long v = seq.incrementAndGet();
            wal.append(new Wal.Rec(Wal.SEQ).putLong(key).putLong(v));

            return v;
        });
    }

    public void bumpSequence(long key, long atLeast) {
        AtomicLong seq = sequences.computeIfAbsent(key, k -> new AtomicLong(0));
        long cur = seq.get();
        if(atLeast <= cur) {
            return;
        }

        seq.accumulateAndGet(atLeast, Math::max);
        append(new Wal.Rec(Wal.SEQ).putLong(key).putLong(atLeast));
    }

    public void dropSequence(long key) {
        sequences.remove(key);
    }

    public long commit(long xid, Catalog newCatalog, boolean sync) {
        long lsn = shared(() -> {
            long at = wal.append(new Wal.Rec(Wal.COMMIT).putLong(xid));
            if(newCatalog != null) {
                catalog = newCatalog;
            }

            txns.commit(xid, at);
            settle(xid);

            return at;
        });

        catalogLock.release(xid);
        if(sync) {
            wal.waitFlushed(lsn);
        }

        maybeCheckpoint();

        return lsn;
    }

    public void abort(long xid) {
        shared(() -> {
            wal.append(new Wal.Rec(Wal.ABORT).putLong(xid));
            txns.abort(xid);
            settle(xid);
        });

        catalogLock.release(xid);
    }

    public void waitFlushed(long lsn) {
        if(lsn > 0) {
            wal.waitFlushed(lsn);
        }
    }

    public void buildIndex(Table t, Index ix) {
        Heap h = heap(t.heapFile());
        Type[] types = types(t);
        Object[] row = new Object[types.length];
        BufferPool bp = pool;
        for(int p = 0; p < h.pages(); p++) {
            relieve();
            int page = p;
            shared(() -> {
                int f = bp.pin(h.file(), page);
                try {
                    indexPage(t, ix, bp.page(f), page, types, row);
                } finally {
                    bp.unpin(f);
                }
            });
        }
    }

    private void indexPage(Table t, Index ix, MemorySegment seg, int page, Type[] types, Object[] row) {
        int n = Heap.count(seg);
        for(int s = 0; s < n; s++) {
            int off = Heap.offset(seg, s);
            if(off == 0 || Heap.heapOnly(seg, off)) {
                continue;
            }

            long root = Heap.tid(page, s);
            if(Heap.next(seg, off) == 0 && !Heap.stub(seg, s)) {
                RowCodec.decode(seg, off + Heap.TUPLE_HDR, types, row, null);
                indexRow(t, row, root, ix);
                continue;
            }

            indexChain(t, ix, root, row, types);
        }
    }

    private void indexChain(Table t, Index ix, long root, Object[] row, Type[] types) {
        KeyCodec kc = new KeyCodec();
        Set<ByteBuffer> keys = new HashSet<>();
        long tid = root;
        do {
            tid = chainKey(t, ix, kc, tid, row, types, keys);
        } while(tid != 0);

        BTree tree = tree(ix.fileId());
        for(ByteBuffer k : keys) {
            byte[] entry = java.util.Arrays.copyOf(k.array(), k.capacity() + 8);
            ByteBuffer.wrap(entry).putLong(k.capacity(), root);
            tree.insert(entry);
        }
    }

    private long chainKey(Table t, Index ix, KeyCodec kc, long tid, Object[] row, Type[] types, Set<ByteBuffer> keys) {
        int f = pool.pin(t.heapFile(), Heap.pageOf(tid));
        try {
            MemorySegment seg = pool.page(f);
            int slot = Heap.slotOf(tid);
            int off = Heap.offset(seg, slot);
            if(!Heap.stub(seg, slot)) {
                RowCodec.decode(seg, off + Heap.TUPLE_HDR, types, row, null);
                keys.add(ByteBuffer.wrap(key(kc, t, ix, row).toArray()));
            }

            return Heap.next(seg, off);
        } finally {
            pool.unpin(f);
        }
    }

    public int nextOid() {
        return oids.get();
    }

    private void relieve() {
        int limit = pool.frames() * 3 / 4;
        if(wal == null || pool.dirtyCount() < limit) {
            return;
        }

        pressure.lock();
        try {
            if(pool.dirtyCount() >= limit) {
                checkpoint();
            }
        } finally {
            pressure.unlock();
        }
    }

    private void maybeCheckpoint() {
        boolean walFull = wal.bytesSinceCheckpoint() > opts.checkpointWalBytes();
        boolean poolFull = pool.dirtyCount() > pool.frames() / 2;
        if(!walFull && !poolFull) {
            return;
        }

        if(checkpointing.compareAndSet(false, true)) {
            Thread.ofVirtual().start(this::checkpointQuietly);
        }
    }

    private void checkpointQuietly() {
        try {
            checkpoint();
        } catch(RuntimeException e) {
            System.err.println("checkpoint failed: " + e);
        } finally {
            checkpointing.set(false);
        }
    }

    public void checkpoint() {
        long stamp = ops.writeLock();
        try {
            if(closed) {
                return;
            }

            doCheckpoint();
        } finally {
            ops.unlockWrite(stamp);
        }
    }

    private synchronized void doCheckpoint() {
        wal.flushAll();
        List<BufferPool.DirtyPage> dirty = pool.dirtyPages();
        long next = checkpointNo + 1;
        writeDoublewrite(next, dirty);
        writeControl(next, walSeq + 1);
        Set<Integer> touched = new HashSet<>();
        for(BufferPool.DirtyPage d : dirty) {
            files.write(d.file(), d.page(), pool.page(d.frame()));
            touched.add(d.file());
        }

        touched.forEach(files::sync);
        deleteQuietly(dir.resolve("doublewrite"));
        pool.clearDirty(dirty);
        wal.rotate(walSeq + 1);
        Pending p = pending;
        if(p != null) {
            wal.append(new Wal.Rec(Wal.CATALOG_CARRY).putLong(p.xid()).putBytes(p.catalog().serialize()));
        }

        deleteQuietly(Wal.path(dir, walSeq));
        checkpointNo = next;
        walSeq++;
        dropUnreferenced();
    }

    private void dropUnreferenced() {
        Set<Integer> live = new HashSet<>(catalog.files());
        live.addAll(reserved.keySet());
        Pending p = pending;
        if(p != null) {
            live.addAll(p.catalog().files());
        }

        for(int f : files.onDisk()) {
            if(live.contains(f)) {
                continue;
            }

            pool.dropFile(f);
            heaps.remove(f);
            trees.remove(f);
            files.delete(f);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeDoublewrite(long ckpt, List<BufferPool.DirtyPage> dirty) {
        Path p = dir.resolve("doublewrite");
        CRC32C crc = new CRC32C();
        try(FileChannel ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer head = ByteBuffer.allocate(12).putLong(ckpt).putInt(dirty.size()).flip();
            crc.update(head.duplicate());
            writeAll(ch, head);
            ByteBuffer ids = ByteBuffer.allocate(8);
            for(BufferPool.DirtyPage d : dirty) {
                ids.clear().putInt(d.file()).putInt(d.page()).flip();
                crc.update(ids.duplicate());
                writeAll(ch, ids);
                ByteBuffer page = pool.page(d.frame()).asByteBuffer();
                crc.update(page.duplicate());
                writeAll(ch, page);
            }

            writeAll(ch, ByteBuffer.allocate(4).putInt((int) crc.getValue()).flip());
            if(opts.fsync()) {
                ch.force(false);
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeAll(FileChannel ch, ByteBuffer bb) throws IOException {
        while(bb.hasRemaining()) {
            ch.write(bb);
        }
    }

    private void applyDoublewrite() {
        Path p = dir.resolve("doublewrite");
        if(!Files.exists(p)) {
            return;
        }

        byte[] all;
        try {
            all = Files.readAllBytes(p);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        if(all.length < 16) {
            deleteQuietly(p);
            return;
        }

        CRC32C crc = new CRC32C();
        crc.update(all, 0, all.length - 4);
        ByteBuffer bb = ByteBuffer.wrap(all);
        boolean valid = (int) crc.getValue() == bb.getInt(all.length - 4);
        if(valid && bb.getLong(0) == checkpointNo) {
            restorePages(bb);
        }

        deleteQuietly(p);
    }

    private void restorePages(ByteBuffer bb) {
        bb.position(8);
        int n = bb.getInt();
        Set<Integer> touched = new HashSet<>();
        for(int i = 0; i < n; i++) {
            int file = bb.getInt();
            int page = bb.getInt();
            MemorySegment seg = MemorySegment.ofArray(bb.array()).asSlice(bb.position(), FileManager.PAGE);
            files.write(file, page, seg);
            touched.add(file);
            bb.position(bb.position() + FileManager.PAGE);
        }

        touched.forEach(files::sync);
    }

    private void writeControl(long ckpt, long seq) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try(DataOutputStream out = new DataOutputStream(bos)) {
            out.writeInt(MAGIC);
            out.writeInt(2);
            out.writeLong(ckpt);
            out.writeLong(seq);
            out.writeLong(txns.nextXid());
            out.writeInt(oids.get());
            writeLongs(out, txns.aborted());
            writeLongs(out, txns.activeXids());
            out.writeInt(sequences.size());
            for(Map.Entry<Long, AtomicLong> e : sequences.entrySet()) {
                out.writeLong(e.getKey());
                out.writeLong(e.getValue().get());
            }

            byte[] cat = catalog.serialize();
            out.writeInt(cat.length);
            out.write(cat);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        byte[] body = bos.toByteArray();
        CRC32C crc = new CRC32C();
        crc.update(body);
        ByteBuffer full = ByteBuffer.allocate(body.length + 4).put(body).putInt((int) crc.getValue()).flip();
        atomicWrite(dir.resolve("control"), full);
    }

    private static void writeLongs(DataOutputStream out, long[] vals) throws IOException {
        out.writeInt(vals.length);
        for(long x : vals) {
            out.writeLong(x);
        }
    }

    private static long[] readLongs(DataInputStream in) throws IOException {
        long[] out = new long[in.readInt()];
        for(int i = 0; i < out.length; i++) {
            out[i] = in.readLong();
        }

        return out;
    }

    private void atomicWrite(Path target, ByteBuffer data) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try(FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            writeAll(ch, data);
            if(opts.fsync()) {
                ch.force(true);
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        syncDir();
    }

    private void syncDir() {
        if(!opts.fsync()) {
            return;
        }

        try(FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch(IOException e) {
            // TODO: some filesystems refuse to fsync a directory
        }
    }

    private record Control(long ckpt, long walSeq, long nextXid, int nextOid, long[] aborted, long[] inProgress, Map<Long, Long> seqs, Catalog catalog) {
    }

    private Control readControl() {
        Path p = dir.resolve("control");
        if(!Files.exists(p)) {
            return null;
        }

        byte[] all;
        try {
            all = Files.readAllBytes(p);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        CRC32C crc = new CRC32C();
        crc.update(all, 0, all.length - 4);
        if((int) crc.getValue() != ByteBuffer.wrap(all).getInt(all.length - 4)) {
            throw new IllegalStateException("control file is corrupt");
        }

        return parseControl(all);
    }

    private static Control parseControl(byte[] all) {
        try(DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(all))) {
            if(in.readInt() != MAGIC || in.readInt() != 2) {
                throw new IllegalStateException("not a Basalt data directory");
            }

            long ckpt = in.readLong();
            long seq = in.readLong();
            long nextXid = in.readLong();
            int nextOid = in.readInt();
            long[] aborted = readLongs(in);
            long[] inProgress = readLongs(in);
            Map<Long, Long> seqs = new HashMap<>();
            int ns = in.readInt();
            for(int i = 0; i < ns; i++) {
                seqs.put(in.readLong(), in.readLong());
            }

            byte[] cat = new byte[in.readInt()];
            in.readFully(cat);

            return new Control(ckpt, seq, nextXid, nextOid, aborted, inProgress, seqs, Catalog.deserialize(cat));
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void recover() {
        try {
            Files.createDirectories(dir);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        Control c = readControl();
        if(c == null) {
            c = new Control(0, 1, 1, 16384, new long[0], new long[0], Map.of(), Catalog.empty());
        }

        checkpointNo = c.ckpt();
        walSeq = c.walSeq();
        catalog = c.catalog();
        oids.set(Math.max(c.nextOid(), catalog.nextId()));
        c.seqs().forEach((k, v) -> sequences.put(k, new AtomicLong(v)));
        applyDoublewrite();
        Replay r = replay(c);
        txns = new TxnManager(r.nextXid, r.aborted);
        cleanWalFiles(walSeq);
        walSeq = walSeq + 1;
        wal = new Wal(dir, walSeq, opts.fsync());
        checkpoint();
        cleanWalFiles(walSeq);
    }

    private static long walSeqOf(Path p) {
        String n = p.getFileName().toString();

        return n.startsWith("wal.") ? Long.parseLong(n.substring(4)) : Long.MAX_VALUE;
    }

    private void cleanWalFiles(long keepFrom) {
        try(Stream<Path> s = Files.list(dir)) {
            for(Path p : s.filter(f -> walSeqOf(f) < keepFrom).toList()) {
                Files.deleteIfExists(p);
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record Replay(long nextXid, long[] aborted) {
    }

    private Replay replay(Control c) {
        Path file = Wal.path(dir, walSeq);
        Set<Long> committed = new HashSet<>();
        Set<Long> ended = new HashSet<>();
        long[] maxXid = { c.nextXid() - 1 };
        Wal.read(file, bb -> scanStatus(bb, committed, ended, maxXid));
        Wal.read(file, bb -> apply(bb, committed));
        List<Long> aborted = new ArrayList<>();
        for(long x : c.aborted()) {
            aborted.add(x);
        }

        for(long x : c.inProgress()) {
            if(!committed.contains(x)) {
                aborted.add(x);
            }
        }

        for(long x = c.nextXid(); x <= maxXid[0]; x++) {
            if(!committed.contains(x)) {
                aborted.add(x);
            }
        }

        return new Replay(maxXid[0] + 1, aborted.stream().mapToLong(Long::longValue).toArray());
    }

    private void scanStatus(ByteBuffer bb, Set<Long> committed, Set<Long> ended, long[] maxXid) {
        byte type = bb.get();
        if(type == Wal.SEQ || type == Wal.PRUNE || type == Wal.INDEX_DELETE) {
            return;
        }

        long xid = bb.getLong() & ~Heap.HEAP_ONLY;
        maxXid[0] = Math.max(maxXid[0], xid);
        if(type == Wal.COMMIT) {
            committed.add(xid);
        }

        if(type == Wal.COMMIT || type == Wal.ABORT) {
            ended.add(xid);
        }

        if(type == Wal.CATALOG || type == Wal.CATALOG_CARRY) {
            byte[] cat = bytes(bb);
            oids.accumulateAndGet(Catalog.deserialize(cat).nextId(), Math::max);
        }
    }

    private static byte[] bytes(ByteBuffer bb) {
        byte[] b = new byte[bb.getInt()];
        bb.get(b);

        return b;
    }

    private void apply(ByteBuffer bb, Set<Long> committed) {
        byte type = bb.get();
        switch(type) {
            case Wal.INSERT -> replayInsert(bb);
            case Wal.XMAX -> replayXmax(bb);
            case Wal.CATALOG -> replayCatalog(bb, committed, false);
            case Wal.CATALOG_CARRY -> replayCatalog(bb, committed, true);
            case Wal.SEQ -> replaySeq(bb);
            case Wal.PRUNE -> replayPrune(bb);
            case Wal.INDEX_DELETE -> replayIndexDelete(bb);
            default -> {
            }
        }
    }

    private void replayInsert(ByteBuffer bb) {
        long xmin = bb.getLong();
        int heapFile = bb.getInt();
        int tableId = bb.getInt();
        long tid = bb.getLong();
        byte[] data = bytes(bb);
        Table t = catalog.byId(tableId);
        if(t == null || t.heapFile() != heapFile) {
            return;
        }

        heap(heapFile).insertAt(tid, data, xmin);
        if((xmin & Heap.HEAP_ONLY) != 0) {
            return;
        }

        Type[] types = types(t);
        Object[] row = new Object[types.length];
        RowCodec.decode(MemorySegment.ofArray(data), 0, types, row, null);
        indexRow(t, row, tid, null);
    }

    private void replayXmax(ByteBuffer bb) {
        long xmax = bb.getLong();
        int heapFile = bb.getInt();
        long tid = bb.getLong();
        long next = bb.getLong();
        if(!catalog.files().contains(heapFile)) {
            return;
        }

        heap(heapFile).setXmax(tid, xmax, next);
    }

    private void replayPrune(ByteBuffer bb) {
        int heapFile = bb.getInt();
        int page = bb.getInt();
        byte[] plan = bytes(bb);
        if(catalog.files().contains(heapFile)) {
            heap(heapFile).replayPrune(page, plan);
        }
    }

    private void replayIndexDelete(ByteBuffer bb) {
        int file = bb.getInt();
        int n = bb.getInt();
        List<byte[]> entries = new ArrayList<>(n);
        for(int i = 0; i < n; i++) {
            entries.add(bytes(bb));
        }

        if(catalog.files().contains(file)) {
            tree(file).delete(entries);
        }
    }

    private void replayCatalog(ByteBuffer bb, Set<Long> committed, boolean carried) {
        long xid = bb.getLong();
        byte[] cat = bytes(bb);
        if(!committed.contains(xid)) {
            return;
        }

        Catalog next = Catalog.deserialize(cat);
        if(carried) {
            catalog = next;
            return;
        }

        Set<Integer> before = catalog.files();
        for(int f : next.files()) {
            if(!before.contains(f)) {
                freshFile(f);
            }
        }

        Catalog prev = catalog;
        catalog = next;
        for(Table t : next.tables()) {
            buildNewIndexes(prev, t);
        }
    }

    private void buildNewIndexes(Catalog prev, Table t) {
        Table old = prev.byId(t.id());
        Set<Integer> had = new HashSet<>();
        if(old != null && old.heapFile() == t.heapFile()) {
            old.indexes().forEach(ix -> had.add(ix.fileId()));
        }

        for(Index ix : t.indexes()) {
            if(!had.contains(ix.fileId())) {
                buildIndex(t, ix);
            }
        }
    }

    private void replaySeq(ByteBuffer bb) {
        long key = bb.getLong();
        long v = bb.getLong();
        sequences.computeIfAbsent(key, k -> new AtomicLong(0)).accumulateAndGet(v, Math::max);
    }

    private void stopAutovacuum() {
        LockSupport.unpark(vacuumer);
        try {
            vacuumer.join();
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if(closed) {
            return;
        }

        closed = true;
        stopAutovacuum();
        checkpoint();
        wal.close();
        files.close();
        pool.close();
    }

    public void crashForTesting() {
        closed = true;
        stopAutovacuum();
        wal.close();
        files.close();
        pool.close();
    }
}
