package basalt.storage;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

public final class FileManager implements Closeable {
    public static final int PAGE = 8192;

    private final Path dir;
    private final ConcurrentHashMap<Integer, FileChannel> channels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, AtomicInteger> pages = new ConcurrentHashMap<>();

    public FileManager(Path dir) {
        this.dir = dir;
        try {
            Files.createDirectories(dir);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path path(int id) {
        return dir.resolve(Integer.toString(id));
    }

    private FileChannel channel(int id) {
        return channels.computeIfAbsent(id, k -> open(path(k)));
    }

    private static FileChannel open(Path p) {
        try {
            return FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public AtomicInteger pageCount(int id) {
        return pages.computeIfAbsent(id, k -> new AtomicInteger(diskPages(k)));
    }

    private int diskPages(int id) {
        try {
            return (int) (channel(id).size() / PAGE);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void readFully(FileChannel ch, ByteBuffer bb, long pos) throws IOException {
        while(bb.hasRemaining()) {
            int n = ch.read(bb, pos + bb.position());
            if(n < 0) {
                return;
            }
        }
    }

    public void read(int id, int page, MemorySegment dst) {
        ByteBuffer bb = dst.asByteBuffer();
        long pos = (long) page * PAGE;
        try {
            readFully(channel(id), bb, pos);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        if(bb.hasRemaining()) {
            dst.asSlice(bb.position()).fill((byte) 0);
        }
    }

    public void write(int id, int page, MemorySegment src) {
        ByteBuffer bb = src.asByteBuffer();
        long pos = (long) page * PAGE;
        try {
            FileChannel ch = channel(id);
            while(bb.hasRemaining()) {
                ch.write(bb, pos + bb.position());
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void sync(int id) {
        try {
            channel(id).force(false);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void delete(int id) {
        FileChannel ch = channels.remove(id);
        pages.remove(id);
        try {
            if(ch != null) {
                ch.close();
            }

            Files.deleteIfExists(path(id));
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void truncate(int id) {
        try {
            channel(id).truncate(0);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        pageCount(id).set(0);
    }

    public Set<Integer> onDisk() {
        Set<Integer> out = new HashSet<>();
        try(Stream<Path> s = Files.list(dir)) {
            s.forEach(p -> addId(out, p));
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        return out;
    }

    private static void addId(Set<Integer> out, Path p) {
        try {
            out.add(Integer.parseInt(p.getFileName().toString()));
        } catch(NumberFormatException e) {
            // TODO: warn about stray files in the data dir
        }
    }

    @Override
    public void close() {
        for(FileChannel ch : channels.values()) {
            try {
                ch.close();
            } catch(IOException ignored) {
            }
        }

        channels.clear();
    }
}
