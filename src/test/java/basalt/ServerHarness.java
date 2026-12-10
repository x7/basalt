package basalt;

import basalt.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

abstract class ServerHarness {
    @TempDir
    Path dir;

    Database db;
    Server server;

    void start() throws Exception {
        start(64L << 20);
    }

    void start(long cache) throws Exception {
        db = Database.open(new Database.Options(dir, cache, false, 256L << 20));
        server = new Server(db, "127.0.0.1", 0);
        server.start();
    }

    void crashAndRestart() throws Exception {
        long cache = (long) db.pool().frames() * basalt.storage.BufferPool.PAGE;
        server.close();
        db.crashForTesting();
        start(cache);
    }

    @AfterEach
    void stop() throws Exception {
        if(server != null) {
            server.close();
        }

        if(db != null) {
            db.close();
        }
    }

    Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port() + "/postgres?user=postgres");
    }

    static void exec(Connection c, String sql) throws SQLException {
        try(Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static long scalar(Connection c, String sql) throws SQLException {
        try(Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();

            return rs.getLong(1);
        }
    }
}
