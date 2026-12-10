package basalt;

import basalt.storage.BTree;
import basalt.storage.BufferPool;
import basalt.storage.FileManager;
import basalt.storage.Heap;
import basalt.storage.KeyCodec;
import basalt.types.Type;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StorageTest {
    @TempDir
    Path dir;

    @Test
    void btreeKeepsOrderThroughSplits() {
        FileManager fm = new FileManager(dir);
        BufferPool pool = new BufferPool(fm, 64L << 20);
        BTree tree = new BTree(pool, fm, 1);
        Random rnd = new Random(42);
        TreeMap<String, Long> expect = new TreeMap<>();
        KeyCodec kc = new KeyCodec();
        for(long i = 0; i < 50_000; i++) {
            String k = "key-" + rnd.nextInt(1_000_000) + "-" + "x".repeat(rnd.nextInt(40));
            expect.put(k, i);
            tree.insert(kc.reset().add(Type.TEXT, k).withTid(i));
        }

        List<Long> got = new ArrayList<>();
        BTree.Cursor c = tree.scan(null, true, null, true);
        for(long t = c.next(); t >= 0; t = c.next()) {
            got.add(t);
        }

        assertEquals(50_000, got.size());
        String probe = expect.ceilingKey("key-5");
        byte[] prefix = kc.reset().add(Type.TEXT, probe).toArray();
        BTree.Cursor one = tree.scan(prefix, true, prefix, true);
        assertEquals(expect.get(probe), one.next());
    }

    @Test
    void integerRangeScan() {
        FileManager fm = new FileManager(dir);
        BufferPool pool = new BufferPool(fm, 16L << 20);
        BTree tree = new BTree(pool, fm, 2);
        KeyCodec kc = new KeyCodec();
        List<Long> order = new ArrayList<>();
        for(long i = -5000; i < 5000; i++) {
            order.add(i);
        }

        java.util.Collections.shuffle(order, new Random(7));
        for(long v : order) {
            tree.insert(kc.reset().add(Type.INT8, v).withTid(v + 100_000));
        }

        byte[] lo = kc.reset().add(Type.INT4, -10L).toArray();
        byte[] hi = kc.reset().add(Type.INT4, 10L).toArray();
        BTree.Cursor c = tree.scan(lo, false, hi, true);
        List<Long> got = new ArrayList<>();
        for(long t = c.next(); t >= 0; t = c.next()) {
            got.add(t - 100_000);
        }

        List<Long> want = new ArrayList<>();
        for(long v = -9; v <= 10; v++) {
            want.add(v);
        }

        assertEquals(want, got);
    }

    @Test
    void heapRoundTrip() {
        FileManager fm = new FileManager(dir);
        BufferPool pool = new BufferPool(fm, 16L << 20);
        Heap heap = new Heap(pool, fm, 3);
        List<Long> tids = new ArrayList<>();
        for(int i = 0; i < 10_000; i++) {
            tids.add(heap.insert(("row " + i).getBytes(), 7));
        }

        assertArrayEquals("row 9999".getBytes(), heap.data(tids.get(9999)));
        heap.setXmax(tids.get(5), 9, 0);
        assertEquals(9, heap.header(tids.get(5))[1]);
        assertEquals(7, heap.header(tids.get(5))[0]);
    }
}
