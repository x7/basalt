package basalt;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecoveryTest extends ServerHarness {
    @Test
    void recoveryDropsInFlightTransactions() throws Exception {
        start();
        Connection open = connect();
        try(Connection c = connect()) {
            exec(c, "create table r (id int primary key, v text)");
            exec(c, "insert into r select g, 'before' from generate_series(1, 100) g");
            open.setAutoCommit(false);
            exec(open, "insert into r values (1000, 'ghost')");
            exec(open, "update r set v = 'ghost' where id = 1");
            db.checkpoint();
            exec(c, "insert into r values (101, 'after')");
            exec(open, "insert into r values (1001, 'ghost')");
        }

        crashAndRestart();
        open.close();
        try(Connection c = connect()) {
            assertEquals(101, scalar(c, "select count(*) from r"));
            assertEquals(0, scalar(c, "select count(*) from r where v = 'ghost'"));
            assertEquals(1, scalar(c, "select count(*) from r where id = 1 and v = 'before'"));
            exec(c, "update r set v = 'again' where id = 1");
            assertEquals(1, scalar(c, "select count(*) from r where v = 'again'"));
        }
    }

    @Test
    void ddlSpanningCheckpointSurvives() throws Exception {
        start();
        try(Connection c = connect()) {
            c.setAutoCommit(false);
            exec(c, "create table big (id int primary key, v text)");
            exec(c, "insert into big select g, 'v' || g from generate_series(1, 5000) g");
            db.checkpoint();
            exec(c, "insert into big select g, 'v' || g from generate_series(5001, 10000) g");
            exec(c, "create index big_v on big (v)");
            c.commit();
        }

        crashAndRestart();
        try(Connection c = connect()) {
            assertEquals(10000, scalar(c, "select count(*) from big"));
            assertEquals(1, scalar(c, "select count(*) from big where v = 'v77'"));
            assertEquals(1, scalar(c, "select count(*) from big where v = 'v9000'"));
            SQLException dup = assertThrows(SQLException.class, () -> exec(c, "insert into big values (42, 'x')"));
            assertEquals("23505", dup.getSQLState());
        }
    }

    @Test
    void uncommittedDdlVanishes() throws Exception {
        start();
        Connection open = connect();
        open.setAutoCommit(false);
        exec(open, "create table ghost (id int primary key)");
        exec(open, "insert into ghost select g from generate_series(1, 1000) g");
        db.checkpoint();
        exec(open, "insert into ghost values (5000)");
        crashAndRestart();
        open.close();
        try(Connection c = connect()) {
            SQLException missing = assertThrows(SQLException.class, () -> scalar(c, "select count(*) from ghost"));
            assertEquals("42P01", missing.getSQLState());
            exec(c, "create table ghost (id int primary key)");
            exec(c, "insert into ghost values (1)");
            assertEquals(1, scalar(c, "select count(*) from ghost"));
        }
    }

    @Test
    void transactionLargerThanCache() throws Exception {
        start(4L << 20);
        try(Connection c = connect()) {
            exec(c, "create table wide (id int primary key, pad text)");
            exec(c, "insert into wide select g, repeat('x', 200) || g from generate_series(1, 100000) g");
            assertEquals(100000, scalar(c, "select count(*) from wide"));
            assertEquals(1, scalar(c, "select count(*) from wide where id = 77777"));
            exec(c, "update wide set pad = 'short' where id % 2 = 0");
        }

        crashAndRestart();
        try(Connection c = connect()) {
            assertEquals(100000, scalar(c, "select count(*) from wide"));
            assertEquals(50000, scalar(c, "select count(*) from wide where pad = 'short'"));
            assertEquals(5000050000L, scalar(c, "select sum(id) from wide"));
        }
    }

    @Test
    void largeUncommittedTransactionRollsBack() throws Exception {
        start(4L << 20);
        Connection open = connect();
        try(Connection c = connect()) {
            exec(c, "create table keep (id int primary key, pad text)");
            exec(c, "insert into keep values (1, 'one')");
        }

        open.setAutoCommit(false);
        exec(open, "insert into keep select g, repeat('y', 300) from generate_series(2, 60000) g");
        exec(open, "update keep set pad = 'changed' where id = 1");
        crashAndRestart();
        open.close();
        try(Connection c = connect()) {
            assertEquals(1, scalar(c, "select count(*) from keep"));
            assertEquals(1, scalar(c, "select count(*) from keep where pad = 'one'"));
            exec(c, "insert into keep values (2, 'two')");
            assertEquals(2, scalar(c, "select count(*) from keep"));
        }
    }

    @Test
    void indexBuiltOverUpdatedFirstRow() throws Exception {
        start();
        try(Connection c = connect()) {
            exec(c, "create table ic (id int, v text)");
            exec(c, "insert into ic values (1, 'a'), (2, 'b')");
            exec(c, "update ic set v = 'z' where id = 1");
            exec(c, "create index ic_id on ic (id)");
            assertEquals(1, scalar(c, "select count(*) from ic where id = 1"));
        }
    }
}
