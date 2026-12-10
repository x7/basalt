package basalt;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpaceTest extends ServerHarness {
    private int pages(String table) {
        return db.heap(db.catalog().table(table).heapFile()).pages();
    }

    private int indexPages(String table) {
        return db.tree(db.catalog().table(table).indexes().getFirst().fileId()).pages();
    }

    private static void updateRounds(Connection c, int rounds) throws Exception {
        for(int i = 1; i <= rounds; i++) {
            exec(c, "update acc set bal = bal + 1");
            if(i % 10 == 0) {
                exec(c, "vacuum acc");
            }
        }
    }

    @Test
    void repeatedUpdatesReuseSpace() throws Exception {
        start();
        int heapMid;
        int indexMid;
        try(Connection c = connect()) {
            exec(c, "create table acc (id int primary key, bal int, pad text)");
            exec(c, "insert into acc select g, 0, repeat('x', 80) from generate_series(1, 2000) g");
            updateRounds(c, 100);
            heapMid = pages("acc");
            indexMid = indexPages("acc");
            updateRounds(c, 100);
        }

        int heapEnd = pages("acc");
        int indexEnd = indexPages("acc");
        System.out.println("heap " + heapMid + " -> " + heapEnd + ", index " + indexMid + " -> " + indexEnd);
        assertTrue(heapEnd <= heapMid * 1.1, "heap kept growing: " + heapMid + " -> " + heapEnd + " pages");
        assertTrue(indexEnd <= indexMid * 1.1, "index kept growing: " + indexMid + " -> " + indexEnd + " pages");

        crashAndRestart();
        try(Connection c = connect()) {
            assertEquals(2000, scalar(c, "select count(*) from acc"));
            assertEquals(400_000, scalar(c, "select sum(bal) from acc"));
            assertEquals(200, scalar(c, "select bal from acc where id = 1234"));
            exec(c, "update acc set bal = bal + 1 where id = 1234");
            assertEquals(201, scalar(c, "select bal from acc where id = 1234"));
            assertEquals(2000, scalar(c, "select count(*) from acc where id between 1 and 2000"));
        }
    }

    @Test
    void firstSlotIsNeverReusedAsSuccessor() throws Exception {
        start();
        try(Connection c = connect(); Statement st = c.createStatement()) {
            exec(c, "create table one (id int primary key, v int)");
            exec(c, "insert into one values (1, 0)");
            exec(c, "update one set id = 2");
            exec(c, "vacuum one");
            for(int i = 0; i < 20; i++) {
                assertEquals(1, st.executeUpdate("update one set v = v + 1"));
            }

            assertEquals(20, scalar(c, "select v from one where id = 2"));
        }
    }

    @Test
    void vacuumReusesDeletedSpace() throws Exception {
        start();
        int first;
        try(Connection c = connect()) {
            exec(c, "create table logs (id int primary key, body text)");
            exec(c, "insert into logs select g, repeat('y', 200) from generate_series(1, 20000) g");
            first = pages("logs");
            exec(c, "delete from logs where id <= 20000");
            exec(c, "vacuum logs");
            exec(c, "insert into logs select g, repeat('z', 200) from generate_series(20001, 40000) g");
        }

        int second = pages("logs");
        assertTrue(second < first * 1.2, "heap grew from " + first + " to " + second + " pages");

        crashAndRestart();
        try(Connection c = connect()) {
            assertEquals(20000, scalar(c, "select count(*) from logs"));
            assertEquals(0, scalar(c, "select count(*) from logs where id <= 20000"));
            assertEquals(1, scalar(c, "select count(*) from logs where id = 33333"));
            assertEquals(20000, scalar(c, "select count(*) from logs where body like 'z%'"));
        }
    }
}
