package basalt.types;

import basalt.SqlException;

import java.util.HashMap;
import java.util.Map;

public enum Type {
    BOOL(16, "boolean", 1, 1),
    INT2(21, "smallint", 2, 2),
    INT4(23, "integer", 4, 4),
    INT8(20, "bigint", 8, 8),
    FLOAT4(700, "real", 4, 4),
    FLOAT8(701, "double precision", 8, 8),
    NUMERIC(1700, "numeric", -1, -1),
    TEXT(25, "text", -1, -1),
    VARCHAR(1043, "character varying", -1, -1),
    BPCHAR(1042, "character", -1, -1),
    BYTEA(17, "bytea", -1, -1),
    DATE(1082, "date", 4, 4),
    TIMESTAMP(1114, "timestamp without time zone", 8, 8),
    TIMESTAMPTZ(1184, "timestamp with time zone", 8, 8),
    UUID(2950, "uuid", 16, 16),
    OID(26, "oid", 4, 4),
    NAME(19, "name", 64, -1),
    UNKNOWN(705, "unknown", -2, -1);

    private static final Map<String, Type> NAMES = new HashMap<>();
    private static final Map<Integer, Type> OIDS = new HashMap<>();

    static {
        for(Type t : values()) {
            OIDS.put(t.oid, t);
        }

        alias(BOOL, "bool", "boolean");
        alias(INT2, "int2", "smallint", "smallserial", "serial2");
        alias(INT4, "int4", "int", "integer", "serial", "serial4");
        alias(INT8, "int8", "bigint", "bigserial", "serial8");
        alias(FLOAT4, "float4", "real");
        alias(FLOAT8, "float8", "float", "double");
        alias(NUMERIC, "numeric", "decimal");
        alias(TEXT, "text");
        alias(VARCHAR, "varchar");
        alias(BPCHAR, "char", "bpchar", "character");
        alias(BYTEA, "bytea");
        alias(DATE, "date");
        alias(TIMESTAMP, "timestamp");
        alias(TIMESTAMPTZ, "timestamptz");
        alias(UUID, "uuid");
        alias(OID, "oid", "regclass", "regtype", "regproc");
        alias(NAME, "name");
    }

    public final int oid;
    public final String sqlName;
    public final short wireLen;
    public final int storeLen;

    Type(int oid, String sqlName, int wireLen, int storeLen) {
        this.oid = oid;
        this.sqlName = sqlName;
        this.wireLen = (short) wireLen;
        this.storeLen = storeLen;
    }

    private static void alias(Type t, String... names) {
        for(String n : names) {
            NAMES.put(n, t);
        }
    }

    public static Type byName(String name) {
        Type t = NAMES.get(name);
        if(t == null) {
            throw new SqlException(SqlException.UNDEFINED_OBJECT, "type \"" + name + "\" does not exist");
        }

        return t;
    }

    public static Type byOid(int oid) {
        return OIDS.get(oid);
    }

    public boolean isInteger() {
        return this == INT2 || this == INT4 || this == INT8 || this == OID;
    }

    public boolean isFloat() {
        return this == FLOAT4 || this == FLOAT8;
    }

    public boolean isNumeric() {
        return isInteger() || isFloat() || this == NUMERIC;
    }

    public boolean isText() {
        return this == TEXT || this == VARCHAR || this == BPCHAR || this == NAME;
    }

    public boolean isTemporal() {
        return this == DATE || this == TIMESTAMP || this == TIMESTAMPTZ;
    }

    public boolean fixed() {
        return storeLen > 0;
    }

    public int numericRank() {
        return switch(this) {
            case INT2 -> 1;
            case INT4, OID -> 2;
            case INT8 -> 3;
            case NUMERIC -> 4;
            case FLOAT4 -> 5;
            case FLOAT8 -> 6;
            default -> 0;
        };
    }
}
