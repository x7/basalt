package basalt;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ConcurrencyTest extends ServerHarness {
    interface Work {
        void run(Connection c, int worker) throws SQLException;
    }

    private void parallel(int threads, Work work) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<CompletableFuture<Void>> jobs = new ArrayList<>();
        for(int i = 0; i < threads; i++) {
            int worker = i;
            jobs.add(CompletableFuture.runAsync(() -> runWorker(work, worker), pool));
        }

        CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        pool.shutdown();
    }

    private void runWorker(Work work, int worker) {
        try(Connection c = connect()) {
            work.run(c, worker);
        } catch(SQLException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void hotRowUpdatesAreNeverLost() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table counter (id int primary key, v int not null)");
            exec(c, "insert into counter values (1, 0), (2, 0), (3, 0)");
        }

        parallel(16, (c, w) -> {
            for(int i = 0; i < 300; i++) {
                exec(c, "update counter set v = v + 1 where id = " + ThreadLocalRandom.current().nextInt(1, 4));
            }
        });

        try(Connection c = connect()) {
            assertEquals(16 * 300, scalar(c, "select sum(v) from counter"));
        }
    }

    @Test
    void racingInsertsKeepKeysUnique() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table u (id int primary key, who int)");
        }

        AtomicInteger won = new AtomicInteger();
        AtomicInteger dup = new AtomicInteger();
        parallel(8, (c, w) -> {
            for(int id = 0; id < 400; id++) {
                try {
                    exec(c, "insert into u values (" + id + ", " + w + ")");
                    won.incrementAndGet();
                } catch(SQLException e) {
                    assertEquals("23505", e.getSQLState());
                    dup.incrementAndGet();
                }
            }
        });

        assertEquals(400, won.get());
        assertEquals(7 * 400, dup.get());
        try(Connection c = connect()) {
            assertEquals(400, scalar(c, "select count(*) from u"));
            assertEquals(400, scalar(c, "select count(distinct id) from u"));
        }
    }

    @Test
    void concurrentUpsertsCountEveryHit() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table hits (k int primary key, n int not null)");
        }

        parallel(8, (c, w) -> {
            for(int i = 0; i < 250; i++) {
                int k = ThreadLocalRandom.current().nextInt(10);
                exec(c, "insert into hits values (" + k + ", 1) on conflict (k) do update set n = hits.n + 1");
            }
        });

        try(Connection c = connect()) {
            assertEquals(8 * 250, scalar(c, "select sum(n) from hits"));
            assertTrue(scalar(c, "select count(*) from hits") <= 10);
        }
    }

    @Test
    void crossedUpdatesReportDeadlock() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table d (id int primary key, v int)");
            exec(c, "insert into d values (1, 0), (2, 0)");
        }

        try(Connection a = connect(); Connection b = connect()) {
            a.setAutoCommit(false);
            b.setAutoCommit(false);
            exec(a, "update d set v = 1 where id = 1");
            exec(b, "update d set v = 2 where id = 2");
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> stateOf(a, "update d set v = 1 where id = 2"));
            Thread.sleep(200);
            String second = stateOf(b, "update d set v = 2 where id = 1");
            String states = first.get(10, TimeUnit.SECONDS) + "," + second;
            assertTrue(states.contains("40P01"), states);
            a.rollback();
            b.rollback();
        }
    }

    private static String stateOf(Connection c, String sql) {
        try {
            exec(c, sql);

            return "ok";
        } catch(SQLException e) {
            return e.getSQLState();
        }
    }

    @Test
    void repeatableReadRejectsConcurrentUpdate() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table rr (id int primary key, v int)");
            exec(c, "insert into rr values (1, 0)");
        }

        try(Connection a = connect(); Connection b = connect()) {
            a.setAutoCommit(false);
            a.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            assertEquals(0, scalar(a, "select v from rr where id = 1"));
            exec(b, "update rr set v = 5 where id = 1");
            assertEquals(0, scalar(a, "select v from rr where id = 1"));
            assertEquals("40001", stateOf(a, "update rr set v = v + 1 where id = 1"));
            a.rollback();
        }
    }

    @Test
    void readersNeverBlockOnWriters() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table w (id int primary key, v int)");
            exec(c, "insert into w values (1, 10)");
        }

        try(Connection a = connect(); Connection b = connect()) {
            a.setAutoCommit(false);
            exec(a, "update w set v = 20 where id = 1");
            assertEquals(10, scalar(b, "select v from w where id = 1"));
            a.commit();
            assertEquals(20, scalar(b, "select v from w where id = 1"));
        } catch(SQLException e) {
            fail(e);
        }
    }
}
