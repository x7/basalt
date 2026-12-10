package basalt.server;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class Wire {
    private final OutputStream out;
    private byte[] buf = new byte[64 * 1024];
    private int pos;
    private int mark = -1;

    Wire(OutputStream out) {
        this.out = out;
    }

    private void ensure(int n) {
        if(pos + n <= buf.length) {
            return;
        }

        buf = Arrays.copyOf(buf, Math.max(buf.length * 2, pos + n));
    }

    Wire begin(char type) {
        ensure(5);
        buf[pos++] = (byte) type;
        mark = pos;
        pos += 4;

        return this;
    }

    void end() throws IOException {
        int len = pos - mark;
        buf[mark] = (byte) (len >>> 24);
        buf[mark + 1] = (byte) (len >>> 16);
        buf[mark + 2] = (byte) (len >>> 8);
        buf[mark + 3] = (byte) len;
        mark = -1;
        if(pos > 256 * 1024) {
            flush();
        }
    }

    Wire i8(int v) {
        ensure(1);
        buf[pos++] = (byte) v;

        return this;
    }

    Wire i16(int v) {
        ensure(2);
        buf[pos++] = (byte) (v >>> 8);
        buf[pos++] = (byte) v;

        return this;
    }

    Wire i32(int v) {
        ensure(4);
        buf[pos++] = (byte) (v >>> 24);
        buf[pos++] = (byte) (v >>> 16);
        buf[pos++] = (byte) (v >>> 8);
        buf[pos++] = (byte) v;

        return this;
    }

    Wire str(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ensure(b.length + 1);
        System.arraycopy(b, 0, buf, pos, b.length);
        pos += b.length;
        buf[pos++] = 0;

        return this;
    }

    Wire bytes(byte[] b) {
        ensure(b.length);
        System.arraycopy(b, 0, buf, pos, b.length);
        pos += b.length;

        return this;
    }

    Wire value(byte[] b) {
        if(b == null) {
            return i32(-1);
        }

        i32(b.length);

        return bytes(b);
    }

    Wire ascii(String s) {
        int n = s.length();
        ensure(n + 4);
        i32(n);
        for(int i = 0; i < n; i++) {
            buf[pos++] = (byte) s.charAt(i);
        }

        return this;
    }

    void raw(byte b) throws IOException {
        ensure(1);
        buf[pos++] = b;
        flush();
    }

    void flush() throws IOException {
        if(pos == 0) {
            return;
        }

        out.write(buf, 0, pos);
        out.flush();
        pos = 0;
        if(buf.length > 1024 * 1024) {
            buf = new byte[64 * 1024];
        }
    }
}
