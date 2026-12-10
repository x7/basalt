package basalt;

import basalt.server.Server;

import java.nio.file.Path;
import java.util.Locale;

public final class Main {
    public static final String VERSION = "0.1.0";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of("data");
        String host = "127.0.0.1";
        int port = 5433;
        long cache = 1L << 30;
        boolean fsync = true;
        for(int i = 0; i < args.length; i++) {
            String a = args[i];
            switch(a) {
                case "--data", "-D" -> dir = Path.of(args[++i]);
                case "--host" -> host = args[++i];
                case "--port", "-p" -> port = Integer.parseInt(args[++i]);
                case "--cache" -> cache = size(args[++i]);
                case "--fsync" -> fsync = !args[++i].equalsIgnoreCase("off");
                case "--help", "-h" -> {
                    usage();
                    return;
                }
                default -> {
                    System.err.println("unknown option: " + a);
                    usage();
                    System.exit(2);
                }
            }
        }

        Database.Options opts = new Database.Options(dir, cache, fsync, 256L << 20);
        Database db = Database.open(opts);
        Server server = new Server(db, host, port);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(server, db)));
        System.out.println("basalt " + VERSION + " listening on " + host + ":" + server.port() + " (data: " + dir.toAbsolutePath() + ")");
        Thread.currentThread().join();
    }

    private static void shutdown(Server server, Database db) {
        try {
            server.close();
        } catch(Exception e) {
            System.err.println("closing listener: " + e);
        }

        db.close();
    }

    static long size(String s) {
        String v = s.trim().toLowerCase(Locale.ROOT);
        long mult = 1;
        char last = v.charAt(v.length() - 1);
        if(last == 'k' || last == 'm' || last == 'g') {
            mult = last == 'k' ? 1L << 10 : last == 'm' ? 1L << 20 : 1L << 30;
            v = v.substring(0, v.length() - 1);
        }

        return Long.parseLong(v) * mult;
    }

    private static void usage() {
        System.out.println("""
            usage: basalt [options]
              --data DIR      data directory (default ./data)
              --host HOST     listen address (default 127.0.0.1)
              --port N        port (default 5433)
              --cache SIZE    buffer pool size, e.g. 512m or 4g (default 1g)
              --fsync on|off  fsync the WAL on commit (default on)""");
    }
}
