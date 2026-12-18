package basalt.types;

import basalt.SqlException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

public final class Values {
    private static final DateTimeFormatter TS_IN = new DateTimeFormatterBuilder()
        .appendPattern("uuuu-MM-dd")
        .optionalStart().optionalStart().appendLiteral(' ').optionalEnd().optionalStart().appendLiteral('T').optionalEnd()
        .appendPattern("HH:mm")
        .optionalStart().appendPattern(":ss").optionalEnd()
        .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
        .optionalEnd()
        .parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
        .toFormatter(Locale.ROOT)
        .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private static final DateTimeFormatter DATE_IN = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT)
        .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private static final BigDecimal INT8_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal INT8_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    private Values() {
    }

    public static Object parse(String s, Type t, int typmod) {
        return switch(t) {
            case BOOL -> parseBool(s);
            case INT2, INT4, INT8, OID -> parseInt(s, t);
            case FLOAT4, FLOAT8 -> parseFloat(s, t);
            case NUMERIC -> fitNumeric(parseNumeric(s), typmod);
            case TEXT, NAME, UNKNOWN -> s;
            case VARCHAR -> fitVarchar(s, typmod, false);
            case BPCHAR -> fitBpchar(s, typmod, false);
            case BYTEA -> parseBytea(s);
            case DATE -> parseDate(s);
            case TIMESTAMP -> parseTimestamp(s);
            case TIMESTAMPTZ -> parseTimestamptz(s);
            case UUID -> parseUuid(s);
        };
    }

    static SqlException badTemporal(Type t, String s, DateTimeParseException e) {
        if(e.getCause() instanceof java.time.DateTimeException) {
            return new SqlException("22008", "date/time field value out of range: \"" + s + "\"");
        }

        return new SqlException(SqlException.INVALID_DATETIME, "invalid input syntax for type " + t.sqlName + ": \"" + s + "\"");
    }

    static SqlException badInput(Type t, String s) {
        return new SqlException(SqlException.INVALID_TEXT, "invalid input syntax for type " + t.sqlName + ": \"" + s + "\"");
    }

    public static Boolean parseBool(String s) {
        String v = s.trim().toLowerCase(Locale.ROOT);
        switch(v) {
            case "t", "true", "y", "yes", "on", "1":
                return Boolean.TRUE;
            case "f", "false", "n", "no", "off", "0":
                return Boolean.FALSE;
            default:
                throw badInput(Type.BOOL, s);
        }
    }

    public static Long parseInt(String s, Type t) {
        long v;
        try {
            v = Long.parseLong(s.trim());
        } catch(NumberFormatException e) {
            throw badInput(t, s);
        }

        return checkInt(v, t);
    }

    public static Long checkInt(long v, Type t) {
        if(t == Type.INT4 && (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE)) {
            throw new SqlException(SqlException.OUT_OF_RANGE, "integer out of range");
        }

        if(t == Type.INT2 && (v < Short.MIN_VALUE || v > Short.MAX_VALUE)) {
            throw new SqlException(SqlException.OUT_OF_RANGE, "smallint out of range");
        }

        if(t == Type.OID && (v < 0 || v > 0xFFFFFFFFL)) {
            throw new SqlException(SqlException.OUT_OF_RANGE, "OID out of range");
        }

        return v;
    }

    public static Double parseFloat(String s, Type t) {
        String v = s.trim();
        switch(v.toLowerCase(Locale.ROOT)) {
            case "nan":
                return Double.NaN;
            case "infinity", "inf", "+infinity", "+inf":
                return Double.POSITIVE_INFINITY;
            case "-infinity", "-inf":
                return Double.NEGATIVE_INFINITY;
            default:
                break;
        }

        try {
            double d = Double.parseDouble(v);
            if(t == Type.FLOAT4) {
                d = (float) d;
            }

            return d;
        } catch(NumberFormatException e) {
            throw badInput(t, s);
        }
    }

    public static BigDecimal parseNumeric(String s) {
        try {
            return new BigDecimal(s.trim());
        } catch(NumberFormatException e) {
            throw badInput(Type.NUMERIC, s);
        }
    }

    public static BigDecimal fitNumeric(BigDecimal v, int typmod) {
        if(typmod < 4) {
            return v;
        }

        int precision = ((typmod - 4) >> 16) & 0xFFFF;
        int scale = (typmod - 4) & 0xFFFF;
        BigDecimal r = v.setScale(scale, RoundingMode.HALF_UP);
        if(r.precision() - r.scale() > precision - scale) {
            throw new SqlException(SqlException.OUT_OF_RANGE, "numeric field overflow");
        }

        return r;
    }

    public static String fitVarchar(String s, int typmod, boolean explicit) {
        if(typmod < 4) {
            return s;
        }

        int max = typmod - 4;
        if(s.codePointCount(0, s.length()) <= max) {
            return s;
        }

        String cut = s.substring(0, s.offsetByCodePoints(0, max));
        if(explicit || s.substring(cut.length()).isBlank()) {
            return cut;
        }

        throw new SqlException(SqlException.STRING_TOO_LONG, "value too long for type character varying(" + max + ")");
    }

    public static String fitBpchar(String s, int typmod, boolean explicit) {
        if(typmod < 4) {
            return s;
        }

        int max = typmod - 4;
        int len = s.codePointCount(0, s.length());
        if(len == max) {
            return s;
        }

        if(len < max) {
            return s + " ".repeat(max - len);
        }

        String cut = s.substring(0, s.offsetByCodePoints(0, max));
        if(explicit || s.substring(cut.length()).isBlank()) {
            return cut;
        }

        throw new SqlException(SqlException.STRING_TOO_LONG, "value too long for type character(" + max + ")");
    }

    public static byte[] parseBytea(String s) {
        if(s.startsWith("\\x")) {
            try {
                return HexFormat.of().parseHex(s.substring(2));
            } catch(IllegalArgumentException e) {
                throw badInput(Type.BYTEA, s);
            }
        }

        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static LocalDate parseDate(String s) {
        String v = s.trim();
        try {
            if(v.length() > 10) {
                return parseTimestamp(v).toLocalDate();
            }

            return LocalDate.parse(v, DATE_IN);
        } catch(DateTimeParseException e) {
            throw badTemporal(Type.DATE, s, e);
        }
    }

    public static LocalDateTime parseTimestamp(String s) {
        String v = s.trim();
        int cut = offsetStart(v);
        if(cut > 0) {
            v = v.substring(0, cut).trim();
        }

        try {
            return LocalDateTime.parse(v, TS_IN);
        } catch(DateTimeParseException e) {
            throw badTemporal(Type.TIMESTAMP, s, e);
        }
    }

    public static Instant parseTimestamptz(String s) {
        String v = s.trim();
        int cut = offsetStart(v);
        ZoneOffset off = ZoneOffset.UTC;
        if(cut > 0) {
            off = parseOffset(v.substring(cut).trim(), s);
            v = v.substring(0, cut).trim();
        }

        try {
            return LocalDateTime.parse(v, TS_IN).toInstant(off);
        } catch(DateTimeParseException e) {
            throw badTemporal(Type.TIMESTAMPTZ, s, e);
        }
    }

    private static int offsetStart(String v) {
        if(v.endsWith("Z") || v.endsWith("z")) {
            return v.length() - 1;
        }

        if(v.length() <= 10) {
            return -1;
        }

        for(int i = v.length() - 1; i > 10; i--) {
            char c = v.charAt(i);
            if(c == '+' || c == '-') {
                return i;
            }
        }

        return -1;
    }

    private static ZoneOffset parseOffset(String o, String orig) {
        if(o.equalsIgnoreCase("z") || o.equalsIgnoreCase("utc")) {
            return ZoneOffset.UTC;
        }

        String v = o;
        if(v.length() == 3) {
            v = v + ":00";
        }

        if(v.length() == 5 && v.indexOf(':') < 0) {
            v = v.substring(0, 3) + ":" + v.substring(3);
        }

        try {
            return ZoneOffset.of(v);
        } catch(RuntimeException e) {
            throw badInput(Type.TIMESTAMPTZ, orig);
        }
    }

    public static java.util.UUID parseUuid(String s) {
        String v = s.trim().replace("{", "").replace("}", "").replace("-", "");
        if(v.length() != 32) {
            throw badInput(Type.UUID, s);
        }

        try {
            long hi = Long.parseUnsignedLong(v.substring(0, 16), 16);
            long lo = Long.parseUnsignedLong(v.substring(16), 16);

            return new java.util.UUID(hi, lo);
        } catch(NumberFormatException e) {
            throw badInput(Type.UUID, s);
        }
    }

    public static String format(Object v, Type t) {
        return switch(t) {
            case BOOL -> ((Boolean) v) ? "t" : "f";
            case FLOAT8 -> formatDouble((Double) v, 15);
            case FLOAT4 -> formatFloat((Double) v);
            case NUMERIC -> ((BigDecimal) v).toPlainString();
            case BYTEA -> "\\x" + HexFormat.of().formatHex((byte[]) v);
            case TIMESTAMP -> formatTimestamp((LocalDateTime) v);
            case TIMESTAMPTZ -> formatTimestamp(LocalDateTime.ofInstant((Instant) v, ZoneOffset.UTC)) + "+00";
            default -> v.toString();
        };
    }

    public static String asText(Object v, Type t) {
        if(v instanceof Boolean b) {
            return b ? "true" : "false";
        }

        return v instanceof String s ? s : format(v, t);
    }

    public static String formatFloat(double d) {
        if(Double.isNaN(d) || Double.isInfinite(d)) {
            return formatDouble(d, 6);
        }

        return formatShortest(new BigDecimal(Float.toString((float) d)), 6);
    }

    public static String formatDouble(double d, int digits) {
        if(Double.isNaN(d)) {
            return "NaN";
        }

        if(Double.isInfinite(d)) {
            return d > 0 ? "Infinity" : "-Infinity";
        }

        if(d == 0) {
            return (1 / d) < 0 ? "-0" : "0";
        }

        return formatShortest(new BigDecimal(Double.toString(d)), digits);
    }

    private static String formatShortest(BigDecimal raw, int digits) {
        BigDecimal v = raw.stripTrailingZeros();
        int exp = v.precision() - v.scale() - 1;
        if(exp >= -4 && exp < digits) {
            return v.toPlainString();
        }

        String ds = v.unscaledValue().abs().toString();
        StringBuilder sb = new StringBuilder();
        if(v.signum() < 0) {
            sb.append('-');
        }

        sb.append(ds.charAt(0));
        if(ds.length() > 1) {
            sb.append('.').append(ds, 1, ds.length());
        }

        sb.append('e').append(exp < 0 ? '-' : '+');
        int a = Math.abs(exp);
        if(a < 10) {
            sb.append('0');
        }

        sb.append(a);

        return sb.toString();
    }

    public static String formatTimestamp(LocalDateTime ts) {
        StringBuilder sb = new StringBuilder(26);
        sb.append(ts.toLocalDate()).append(' ');
        LocalTime t = ts.toLocalTime();
        pad2(sb, t.getHour()).append(':');
        pad2(sb, t.getMinute()).append(':');
        pad2(sb, t.getSecond());
        int micros = t.getNano() / 1000;
        if(micros == 0) {
            return sb.toString();
        }

        String f = String.format("%06d", micros);
        int end = f.length();
        while(f.charAt(end - 1) == '0') {
            end--;
        }

        sb.append('.').append(f, 0, end);

        return sb.toString();
    }

    private static StringBuilder pad2(StringBuilder sb, int v) {
        if(v < 10) {
            sb.append('0');
        }

        return sb.append(v);
    }

    public static int compare(Object a, Object b) {
        if(a instanceof Long x && b instanceof Long y) {
            return Long.compare(x, y);
        }

        if(a instanceof String x && b instanceof String y) {
            return x.compareTo(y);
        }

        if(a instanceof Double x && b instanceof Double y) {
            return Double.compare(x, y);
        }

        return compareSlow(a, b);
    }

    private static int compareSlow(Object a, Object b) {
        if(a instanceof Number x && b instanceof Number y) {
            return compareNumbers(x, y);
        }

        if(a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.compareUnsigned(x, y);
        }

        if(a instanceof java.util.UUID x && b instanceof java.util.UUID y) {
            int c = Long.compareUnsigned(x.getMostSignificantBits(), y.getMostSignificantBits());

            return c != 0 ? c : Long.compareUnsigned(x.getLeastSignificantBits(), y.getLeastSignificantBits());
        }

        @SuppressWarnings("unchecked")
        Comparable<Object> c = (Comparable<Object>) a;

        return c.compareTo(b);
    }

    private static int compareNumbers(Number x, Number y) {
        if(x instanceof Double || y instanceof Double) {
            return Double.compare(x.doubleValue(), y.doubleValue());
        }

        return toDecimal(x).compareTo(toDecimal(y));
    }

    public static BigDecimal toDecimal(Object n) {
        if(n instanceof BigDecimal d) {
            return d;
        }

        if(n instanceof Long l) {
            return BigDecimal.valueOf(l);
        }

        return new BigDecimal(Double.toString(((Number) n).doubleValue()));
    }

    public static boolean equal(Object a, Object b) {
        return compare(a, b) == 0;
    }

    public static Object cast(Object v, Type from, Type to, int typmod, boolean explicit) {
        if(v == null) {
            return null;
        }

        if(from == to && typmod < 0) {
            return v;
        }

        if(to.isText()) {
            String s = asText(v, from);
            if(from == Type.BPCHAR && to != Type.BPCHAR) {
                s = s.stripTrailing();
            }

            if(to == Type.VARCHAR) {
                return fitVarchar(s, typmod, explicit);
            }

            if(to == Type.BPCHAR) {
                return fitBpchar(s, typmod, explicit);
            }

            return s;
        }

        if(from.isText() || from == Type.UNKNOWN) {
            return parse(((String) v).trim(), to, typmod);
        }

        return castValue(v, from, to, typmod);
    }

    private static Object castValue(Object v, Type from, Type to, int typmod) {
        if(to.isInteger()) {
            return toInteger(v, from, to);
        }

        if(to.isFloat()) {
            return toDouble(v, from, to);
        }

        if(to == Type.NUMERIC) {
            return fitNumeric(toDecimalChecked(v, from), typmod);
        }

        if(to == Type.BOOL && from.isInteger()) {
            return ((Long) v) != 0;
        }

        if(to == Type.DATE) {
            return toDate(v, from);
        }

        if(to == Type.TIMESTAMP) {
            return toTimestamp(v, from);
        }

        if(to == Type.TIMESTAMPTZ) {
            return toTimestamptz(v, from);
        }

        if(from == to) {
            return v;
        }

        throw cannotCast(from, to);
    }

    public static SqlException cannotCast(Type from, Type to) {
        return new SqlException(SqlException.DATATYPE_MISMATCH, "cannot cast type " + from.sqlName + " to " + to.sqlName);
    }

    private static Long toInteger(Object v, Type from, Type to) {
        if(from.isInteger()) {
            return checkInt((Long) v, to);
        }

        if(from == Type.BOOL) {
            return ((Boolean) v) ? 1L : 0L;
        }

        if(from.isFloat()) {
            double d = Math.rint((Double) v);
            if(Double.isNaN(d) || d < -9.223372036854776E18 || d >= 9.223372036854776E18) {
                throw new SqlException(SqlException.OUT_OF_RANGE, outOfRange(to));
            }

            return checkInt((long) d, to);
        }

        if(from == Type.NUMERIC) {
            BigDecimal r = ((BigDecimal) v).setScale(0, RoundingMode.HALF_UP);
            if(r.compareTo(INT8_MIN) < 0 || r.compareTo(INT8_MAX) > 0) {
                throw new SqlException(SqlException.OUT_OF_RANGE, outOfRange(to));
            }

            return checkInt(r.longValueExact(), to);
        }

        throw cannotCast(from, to);
    }

    private static String outOfRange(Type t) {
        return switch(t) {
            case INT2 -> "smallint out of range";
            case INT8 -> "bigint out of range";
            default -> "integer out of range";
        };
    }

    private static Double toDouble(Object v, Type from, Type to) {
        if(!from.isNumeric()) {
            throw cannotCast(from, to);
        }

        double d = ((Number) v).doubleValue();
        if(to == Type.FLOAT4) {
            return (double) (float) d;
        }

        return d;
    }

    private static BigDecimal toDecimalChecked(Object v, Type from) {
        if(!from.isNumeric()) {
            throw cannotCast(from, Type.NUMERIC);
        }

        if(v instanceof Double d && (d.isNaN() || d.isInfinite())) {
            throw new SqlException(SqlException.NOT_SUPPORTED, "cannot convert " + formatDouble(d, 15) + " to numeric");
        }

        return toDecimal(v);
    }

    private static LocalDate toDate(Object v, Type from) {
        if(v instanceof LocalDateTime ts) {
            return ts.toLocalDate();
        }

        if(v instanceof Instant i) {
            return LocalDateTime.ofInstant(i, ZoneOffset.UTC).toLocalDate();
        }

        throw cannotCast(from, Type.DATE);
    }

    private static LocalDateTime toTimestamp(Object v, Type from) {
        if(v instanceof LocalDate d) {
            return d.atStartOfDay();
        }

        if(v instanceof Instant i) {
            return LocalDateTime.ofInstant(i, ZoneOffset.UTC);
        }

        throw cannotCast(from, Type.TIMESTAMP);
    }

    private static Instant toTimestamptz(Object v, Type from) {
        if(v instanceof LocalDate d) {
            return d.atStartOfDay().toInstant(ZoneOffset.UTC);
        }

        if(v instanceof LocalDateTime ts) {
            return ts.toInstant(ZoneOffset.UTC);
        }

        throw cannotCast(from, Type.TIMESTAMPTZ);
    }

    public static Object normalizeKey(Object v) {
        if(v instanceof BigDecimal d) {
            return d.signum() == 0 ? BigDecimal.ZERO : d.stripTrailingZeros();
        }

        if(v instanceof byte[] b) {
            return new BytesKey(b);
        }

        if(v instanceof Double d && d == 0) {
            return 0.0;
        }

        return v;
    }

    public static long micros(Instant i) {
        return Math.addExact(Math.multiplyExact(i.getEpochSecond(), 1_000_000L), i.getNano() / 1000);
    }

    public static Instant fromMicros(long m) {
        return Instant.ofEpochSecond(Math.floorDiv(m, 1_000_000L), Math.floorMod(m, 1_000_000L) * 1000L);
    }

    public static long micros(LocalDateTime ts) {
        return micros(ts.toInstant(ZoneOffset.UTC));
    }

    public static LocalDateTime timestampFromMicros(long m) {
        return LocalDateTime.ofInstant(fromMicros(m), ZoneOffset.UTC);
    }

    public static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }

    public static BigInteger unscaled(BigDecimal d) {
        return d.unscaledValue();
    }

    public record BytesKey(byte[] bytes) {
        @Override
        public boolean equals(Object o) {
            return o instanceof BytesKey k && Arrays.equals(bytes, k.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }
}
