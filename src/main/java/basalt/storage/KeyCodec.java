package basalt.storage;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.UUID;

public final class KeyCodec {
    private byte[] buf = new byte[64];
    private int len;

    public static void checkIndexable(Type t) {
        if(t == Type.NUMERIC) {
            throw SqlException.unsupported("indexes on numeric columns");
        }
    }

    public KeyCodec reset() {
        len = 0;
        return this;
    }

    public KeyCodec nonNull() {
        put((byte) 1);

        return this;
    }

    public int length() {
        return len;
    }

    public byte[] toArray() {
        return Arrays.copyOf(buf, len);
    }

    public byte[] withTid(long tid) {
        byte[] out = Arrays.copyOf(buf, len + 8);
        putLong(out, len, tid);

        return out;
    }

    private void ensure(int extra) {
        if(len + extra > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + extra));
        }
    }

    private void put(byte b) {
        ensure(1);
        buf[len++] = b;
    }

    private void putLongBE(long v) {
        ensure(8);
        putLong(buf, len, v);
        len += 8;
    }

    static void putLong(byte[] b, int off, long v) {
        for(int i = 7; i >= 0; i--) {
            b[off + i] = (byte) v;
            v >>>= 8;
        }
    }

    public static long getLong(byte[] b, int off) {
        long v = 0;
        for(int i = 0; i < 8; i++) {
            v = (v << 8) | (b[off + i] & 0xFF);
        }

        return v;
    }

    public KeyCodec add(Type t, Object v) {
        if(v == null) {
            put((byte) 2);
            return this;
        }

        put((byte) 1);
        switch(t) {
            case BOOL -> put((byte) (((Boolean) v) ? 1 : 0));
            case INT2, INT4, INT8, OID -> putLongBE(((Long) v) ^ Long.MIN_VALUE);
            case FLOAT4, FLOAT8 -> putLongBE(doubleBits((Double) v));
            case DATE -> putLongBE(((LocalDate) v).toEpochDay() ^ Long.MIN_VALUE);
            case TIMESTAMP -> putLongBE(Values.micros((LocalDateTime) v) ^ Long.MIN_VALUE);
            case TIMESTAMPTZ -> putLongBE(Values.micros((Instant) v) ^ Long.MIN_VALUE);
            case UUID -> putUuid((UUID) v);
            case BYTEA -> putEscaped((byte[]) v);
            case BPCHAR -> putEscaped(((String) v).stripTrailing().getBytes(StandardCharsets.UTF_8));
            case TEXT, VARCHAR, NAME, UNKNOWN -> putEscaped(((String) v).getBytes(StandardCharsets.UTF_8));
            default -> throw SqlException.unsupported("indexes on " + t.sqlName + " columns");
        }

        return this;
    }

    private static long doubleBits(double d) {
        double n = d == 0 ? 0.0 : d;
        long bits = Double.isNaN(n) ? 0x7ff8000000000000L : Double.doubleToLongBits(n);

        return bits < 0 ? ~bits : bits ^ Long.MIN_VALUE;
    }

    private void putUuid(UUID u) {
        putLongBE(u.getMostSignificantBits());
        putLongBE(u.getLeastSignificantBits());
    }

    private void putEscaped(byte[] b) {
        ensure(b.length + 2);
        for(byte x : b) {
            if(x != 0) {
                put(x);
                continue;
            }

            put((byte) 0);
            put((byte) 0xFF);
        }

        put((byte) 0);
        put((byte) 1);
    }

    public static int compare(byte[] a, byte[] b) {
        return Arrays.compareUnsigned(a, b);
    }

    public static boolean startsWith(byte[] entry, byte[] prefix) {
        if(entry.length < prefix.length) {
            return false;
        }

        return Arrays.equals(entry, 0, prefix.length, prefix, 0, prefix.length);
    }

    public static long tidOf(byte[] entry) {
        return getLong(entry, entry.length - 8);
    }
}
