package basalt.server;

import basalt.SqlException;
import basalt.types.Type;
import basalt.types.Values;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

public final class Binary {
    private static final long PG_EPOCH_DAYS = 10957;
    private static final long PG_EPOCH_MICROS = 946_684_800_000_000L;

    private Binary() {
    }

    static boolean supported(Type t) {
        return t != Type.UNKNOWN;
    }

    static byte[] encode(Object v, Type t) {
        return switch(t) {
            case BOOL -> new byte[] { (byte) ((Boolean) v ? 1 : 0) };
            case INT2 -> ByteBuffer.allocate(2).putShort((short) (long) (Long) v).array();
            case INT4, OID -> ByteBuffer.allocate(4).putInt((int) (long) (Long) v).array();
            case INT8 -> ByteBuffer.allocate(8).putLong((Long) v).array();
            case FLOAT4 -> ByteBuffer.allocate(4).putFloat((float) (double) (Double) v).array();
            case FLOAT8 -> ByteBuffer.allocate(8).putDouble((Double) v).array();
            case BYTEA -> (byte[]) v;
            case DATE -> ByteBuffer.allocate(4).putInt((int) (((LocalDate) v).toEpochDay() - PG_EPOCH_DAYS)).array();
            case TIMESTAMP -> ByteBuffer.allocate(8).putLong(Values.micros((LocalDateTime) v) - PG_EPOCH_MICROS).array();
            case TIMESTAMPTZ -> ByteBuffer.allocate(8).putLong(Values.micros((Instant) v) - PG_EPOCH_MICROS).array();
            case UUID -> uuid((UUID) v);
            case NUMERIC -> numeric((BigDecimal) v);
            default -> Values.format(v, t).getBytes(StandardCharsets.UTF_8);
        };
    }

    private static byte[] uuid(UUID u) {
        return ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    public static Object decode(byte[] b, Type t) {
        ByteBuffer bb = ByteBuffer.wrap(b);

        return switch(t) {
            case BOOL -> b[0] != 0;
            case INT2 -> (long) bb.getShort();
            case INT4 -> (long) bb.getInt();
            case OID -> bb.getInt() & 0xFFFFFFFFL;
            case INT8 -> integer(bb, b.length);
            case FLOAT4 -> (double) bb.getFloat();
            case FLOAT8 -> b.length == 4 ? (double) bb.getFloat() : bb.getDouble();
            case BYTEA -> b;
            case DATE -> LocalDate.ofEpochDay(bb.getInt() + PG_EPOCH_DAYS);
            case TIMESTAMP -> Values.timestampFromMicros(bb.getLong() + PG_EPOCH_MICROS);
            case TIMESTAMPTZ -> Values.fromMicros(bb.getLong() + PG_EPOCH_MICROS);
            case UUID -> new UUID(bb.getLong(), bb.getLong());
            case NUMERIC -> numeric(bb);
            default -> new String(b, StandardCharsets.UTF_8);
        };
    }

    private static long integer(ByteBuffer bb, int len) {
        if(len == 2) {
            return bb.getShort();
        }

        if(len == 4) {
            return bb.getInt();
        }

        return bb.getLong();
    }

    static byte[] numeric(BigDecimal v) {
        int dscale = Math.max(v.scale(), 0);
        String plain = v.abs().setScale(dscale).toPlainString();
        int dot = plain.indexOf('.');
        String ip = dot < 0 ? plain : plain.substring(0, dot);
        String fp = dot < 0 ? "" : plain.substring(dot + 1);
        ip = "0".repeat((4 - ip.length() % 4) % 4) + ip;
        fp = fp + "0".repeat((4 - fp.length() % 4) % 4);
        String all = ip + fp;
        int n = all.length() / 4;
        short[] digits = new short[n];
        for(int i = 0; i < n; i++) {
            digits[i] = Short.parseShort(all.substring(i * 4, i * 4 + 4));
        }

        int weight = ip.length() / 4 - 1;
        int first = 0;
        while(first < n && digits[first] == 0) {
            first++;
            weight--;
        }

        int last = n;
        while(last > first && digits[last - 1] == 0) {
            last--;
        }

        int nd = last - first;
        ByteBuffer bb = ByteBuffer.allocate(8 + nd * 2);
        bb.putShort((short) nd).putShort((short) (nd == 0 ? 0 : weight)).putShort((short) (v.signum() < 0 ? 0x4000 : 0)).putShort((short) dscale);
        for(int i = first; i < last; i++) {
            bb.putShort(digits[i]);
        }

        return bb.array();
    }

    private static BigDecimal numeric(ByteBuffer bb) {
        int nd = bb.getShort();
        int weight = bb.getShort();
        int sign = bb.getShort() & 0xFFFF;
        int dscale = bb.getShort();
        if(sign == 0xC000) {
            throw new SqlException(SqlException.INVALID_TEXT, "NaN is not supported for numeric");
        }

        BigInteger acc = BigInteger.ZERO;
        BigInteger base = BigInteger.valueOf(10000);
        for(int i = 0; i < nd; i++) {
            acc = acc.multiply(base).add(BigInteger.valueOf(bb.getShort()));
        }

        BigDecimal r = new BigDecimal(acc).scaleByPowerOfTen((weight - nd + 1) * 4);
        r = r.setScale(dscale, java.math.RoundingMode.HALF_UP);

        return sign == 0x4000 ? r.negate() : r;
    }
}
