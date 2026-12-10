package basalt.server;

import basalt.Database;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;

public final class Server implements Closeable {
    private final Database db;
    private final ServerSocket listener;
    private volatile boolean closed;

    public Server(Database db, String host, int port) throws IOException {
        this.db = db;
        this.listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(host, port), 1024);
    }

    public int port() {
        return listener.getLocalPort();
    }

    public void start() {
        Thread.ofPlatform().name("basalt-accept").daemon(true).start(this::acceptLoop);
    }

    private void acceptLoop() {
        while(!closed) {
            try {
                Socket s = listener.accept();
                Thread.ofVirtual().name("basalt-conn").start(new Connection(db, s));
            } catch(SocketException e) {
                return;
            } catch(IOException e) {
                System.err.println("accept failed: " + e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        listener.close();
    }
}
