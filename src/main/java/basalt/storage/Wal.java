package basalt.storage;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

public final class Wal implements Closeable {
    public static final byte INSERT = 1;
    public static final byte XMAX = 2;
    public static final byte COMMIT = 3;
    public static final byte ABORT = 4;
    public static final byte CATALOG = 5;
    public static final byte SEQ = 6;
    public static final byte CATALOG_CARRY = 7;
    public static final byte PRUNE = 8;
    public static final byte INDEX_DELETE = 9;

    private static final int BUF = 8 << 20;
    private static final ByteBuffer ZEROS = ByteBuffer.allocateDirect(4 << 20);

    private final Path dir;
    private final boolean fsync;
    private FileChannel ch;
    private long fileStart;
    private ByteBuffer cur = ByteBuffer.allocateDirect(BUF);
    private ByteBuffer spare = ByteBuffer.allocateDirect(BUF);
    private long base;
    private long flushed;
    private long requested;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition work = lock.newCondition();
    private final Condition done = lock.newCondition();
    private final Thread flusher;
    private volatile boolean closed;
    private final CRC32C crc = new CRC32C();
    private long written;
    private long filePos;
    private long allocated;

    public Wal(Path dir, long seq, boolean fsync) {
        this.dir = dir;
        this.fsync = fsync;
        this.ch = open(path(dir, seq));
        this.flusher = Thread.ofPlatform().name("basalt-wal").daemon().start(this::flushLoop);
    }

    public static Path path(Path dir, long seq) {
        return dir.resolve(String.format("wal.%08d", seq));
    }

    private static FileChannel open(Path p) {
        try {
            return FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public long append(Rec r) {
        int need = 8 + r.length();
        if(need > BUF) {
            throw new IllegalStateException("WAL record too large: " + need);
        }

        lock.lock();
        try {
            while(cur.remaining() < need) {
                requested = Math.max(requested, base + cur.position());
                work.signal();
                done.awaitUninterruptibly();
            }

            crc.reset();
            crc.update(r.buffer(), 0, r.length());
            cur.putInt(r.length());
            cur.putInt((int) crc.getValue());
            cur.put(r.buffer(), 0, r.length());
            written += need;

            return base + cur.position();
        } finally {
            lock.unlock();
        }
    }

    public long bytesSinceCheckpoint() {
        return written;
    }

    public void waitFlushed(long lsn) {
        lock.lock();
        try {
            while(flushed < lsn) {
                requested = Math.max(requested, lsn);
                work.signal();
                done.awaitUninterruptibly();
            }
        } finally {
            lock.unlock();
        }
    }

    public long end() {
        lock.lock();
        try {
            return base + cur.position();
        } finally {
            lock.unlock();
        }
    }

    public void flushAll() {
        waitFlushed(end());
    }

    private void flushLoop() {
        while(true) {
            ByteBuffer w = swap();
            if(w == null) {
                return;
            }

            long target = base;
            writeOut(w);
            lock.lock();
            try {
                flushed = target;
                done.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private ByteBuffer swap() {
        lock.lock();
        try {
            while(!closed && requested <= flushed) {
                work.awaitUninterruptibly();
            }

            if(closed && cur.position() == 0) {
                return null;
            }

            ByteBuffer w = cur;
            cur = spare;
            spare = w;
            base += w.position();

            return w;
        } finally {
            lock.unlock();
        }
    }

    private void writeOut(ByteBuffer w) {
        w.flip();
        try {
            preallocate(filePos + w.remaining());
            while(w.hasRemaining()) {
                filePos += ch.write(w, filePos);
            }

            if(fsync) {
                ch.force(false);
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            w.clear();
        }
    }

    private void preallocate(long upTo) throws IOException {
        if(!fsync || upTo <= allocated) {
            return;
        }

        while(allocated < upTo) {
            ByteBuffer z = ZEROS.duplicate();
            allocated += ch.write(z, allocated);
        }

        ch.force(true);
    }

    public void rotate(long seq) {
        flushAll();
        lock.lock();
        try {
            ch.close();
            ch = open(path(dir, seq));
            fileStart = base;
            written = 0;
            filePos = 0;
            allocated = 0;
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        flushAll();
        lock.lock();
        try {
            closed = true;
            work.signal();
        } finally {
            lock.unlock();
        }

        try {
            flusher.join();
            ch.close();
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void read(Path file, Consumer<ByteBuffer> sink) {
        if(!Files.exists(file)) {
            return;
        }

        byte[] all;
        try {
            all = Files.readAllBytes(file);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        ByteBuffer bb = ByteBuffer.wrap(all);
        CRC32C c = new CRC32C();
        while(bb.remaining() >= 8) {
            int len = bb.getInt();
            int sum = bb.getInt();
            if(len <= 0 || len > bb.remaining()) {
                return;
            }

            c.reset();
            c.update(all, bb.position(), len);
            if((int) c.getValue() != sum) {
                return;
            }

            sink.accept(ByteBuffer.wrap(Arrays.copyOfRange(all, bb.position(), bb.position() + len)));
            bb.position(bb.position() + len);
        }
    }

    public static final class Rec {
        private byte[] buf = new byte[64];
        private int len;

        public Rec(byte type) {
            put(type);
        }

        private void ensure(int n) {
            if(len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
        }

        public Rec put(byte b) {
            ensure(1);
            buf[len++] = b;

            return this;
        }

        public Rec putInt(int v) {
            ensure(4);
            for(int i = 3; i >= 0; i--) {
                buf[len++] = (byte) (v >>> (i * 8));
            }

            return this;
        }

        public Rec putLong(long v) {
            ensure(8);
            for(int i = 7; i >= 0; i--) {
                buf[len++] = (byte) (v >>> (i * 8));
            }

            return this;
        }

        public Rec putBytes(byte[] b) {
            putInt(b.length);
            ensure(b.length);
            System.arraycopy(b, 0, buf, len, b.length);
            len += b.length;

            return this;
        }

        byte[] buffer() {
            return buf;
        }

        int length() {
            return len;
        }
    }
}
