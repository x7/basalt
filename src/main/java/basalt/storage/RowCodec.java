package basalt.storage;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

public final class RowCodec {
    static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED;
    static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED;
    static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;
    static final ValueLayout.OfFloat FLOAT = ValueLayout.JAVA_FLOAT_UNALIGNED;
    static final ValueLayout.OfDouble DOUBLE = ValueLayout.JAVA_DOUBLE_UNALIGNED;

    public static final int MAX_ROW = FileManager.PAGE - 16 - 4 - 16;

    private RowCodec() {
    }

    public static byte[] encode(Type[] types, Object[] row) {
        int n = types.length;
        byte[][] var = new byte[n][];
        int size = 2 + (n + 7) / 8;
        for(int i = 0; i < n; i++) {
            Object v = row[i];
            if(v == null) {
                continue;
            }

            size += sizeOf(types[i], v, var, i);
        }

        if(size > MAX_ROW) {
            throw new SqlException(SqlException.PROGRAM_LIMIT, "row is too big: size " + size + ", maximum size " + MAX_ROW);
        }

        byte[] out = new byte[size];
        MemorySegment seg = MemorySegment.ofArray(out);
        seg.set(SHORT, 0, (short) n);
        long pos = 2 + (n + 7) / 8;
        for(int i = 0; i < n; i++) {
            if(row[i] == null) {
                out[2 + (i >> 3)] |= (byte) (1 << (i & 7));
                continue;
            }

            pos = put(seg, pos, types[i], row[i], var[i]);
        }

        return out;
    }

    private static int sizeOf(Type t, Object v, byte[][] var, int i) {
        if(t.fixed()) {
            return t.storeLen;
        }

        byte[] b = varBytes(t, v);
        if(b.length > 65535) {
            throw new SqlException(SqlException.PROGRAM_LIMIT, "value too long to store (" + b.length + " bytes)");
        }

        var[i] = b;

        return 2 + b.length;
    }

    private static byte[] varBytes(Type t, Object v) {
        if(t == Type.BYTEA) {
            return (byte[]) v;
        }

        if(t == Type.NUMERIC) {
            return ((BigDecimal) v).toString().getBytes(StandardCharsets.US_ASCII);
        }

        return ((String) v).getBytes(StandardCharsets.UTF_8);
    }

    private static long put(MemorySegment seg, long pos, Type t, Object v, byte[] var) {
        switch(t) {
            case BOOL -> seg.set(ValueLayout.JAVA_BYTE, pos, (byte) (((Boolean) v) ? 1 : 0));
            case INT2 -> seg.set(SHORT, pos, (short) (long) (Long) v);
            case INT4, OID -> seg.set(INT, pos, (int) (long) (Long) v);
            case INT8 -> seg.set(LONG, pos, (Long) v);
            case FLOAT4 -> seg.set(FLOAT, pos, (float) (double) (Double) v);
            case FLOAT8 -> seg.set(DOUBLE, pos, (Double) v);
            case DATE -> seg.set(INT, pos, (int) ((LocalDate) v).toEpochDay());
            case TIMESTAMP -> seg.set(LONG, pos, Values.micros((LocalDateTime) v));
            case TIMESTAMPTZ -> seg.set(LONG, pos, Values.micros((Instant) v));
            case UUID -> putUuid(seg, pos, (UUID) v);
            default -> {
                seg.set(SHORT, pos, (short) var.length);
                MemorySegment.copy(var, 0, seg, ValueLayout.JAVA_BYTE, pos + 2, var.length);

                return pos + 2 + var.length;
            }
        }

        return pos + t.storeLen;
    }

    private static void putUuid(MemorySegment seg, long pos, UUID u) {
        seg.set(LONG, pos, u.getMostSignificantBits());
        seg.set(LONG, pos + 8, u.getLeastSignificantBits());
    }

    public static void decode(MemorySegment seg, long base, Type[] types, Object[] out, boolean[] need) {
        int natts = seg.get(SHORT, base) & 0xFFFF;
        long bitmap = base + 2;
        long pos = bitmap + (natts + 7) / 8;
        int n = Math.min(natts, types.length);
        for(int i = 0; i < n; i++) {
            boolean isNull = (seg.get(ValueLayout.JAVA_BYTE, bitmap + (i >> 3)) & (1 << (i & 7))) != 0;
            if(isNull) {
                out[i] = null;
                continue;
            }

            Type t = types[i];
            if(need != null && !need[i]) {
                pos += t.fixed() ? t.storeLen : 2 + (seg.get(SHORT, pos) & 0xFFFF);
                continue;
            }

            pos = get(seg, pos, t, out, i);
        }

        for(int i = n; i < types.length; i++) {
            out[i] = null;
        }
    }

    private static long get(MemorySegment seg, long pos, Type t, Object[] out, int i) {
        switch(t) {
            case BOOL -> out[i] = seg.get(ValueLayout.JAVA_BYTE, pos) != 0;
            case INT2 -> out[i] = (long) seg.get(SHORT, pos);
            case INT4 -> out[i] = (long) seg.get(INT, pos);
            case OID -> out[i] = seg.get(INT, pos) & 0xFFFFFFFFL;
            case INT8 -> out[i] = seg.get(LONG, pos);
            case FLOAT4 -> out[i] = (double) seg.get(FLOAT, pos);
            case FLOAT8 -> out[i] = seg.get(DOUBLE, pos);
            case DATE -> out[i] = LocalDate.ofEpochDay(seg.get(INT, pos));
            case TIMESTAMP -> out[i] = Values.timestampFromMicros(seg.get(LONG, pos));
            case TIMESTAMPTZ -> out[i] = Values.fromMicros(seg.get(LONG, pos));
            case UUID -> out[i] = new UUID(seg.get(LONG, pos), seg.get(LONG, pos + 8));
            default -> {
                int len = seg.get(SHORT, pos) & 0xFFFF;
                byte[] b = new byte[len];
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, pos + 2, b, 0, len);
                out[i] = fromBytes(t, b);

                return pos + 2 + len;
            }
        }

        return pos + t.storeLen;
    }

    private static Object fromBytes(Type t, byte[] b) {
        if(t == Type.BYTEA) {
            return b;
        }

        if(t == Type.NUMERIC) {
            return new BigDecimal(new String(b, StandardCharsets.US_ASCII));
        }

        return new String(b, StandardCharsets.UTF_8);
    }
}
