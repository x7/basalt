package basalt;

public class SqlException extends RuntimeException {
    public static final String SYNTAX = "42601";
    public static final String UNDEFINED_TABLE = "42P01";
    public static final String UNDEFINED_COLUMN = "42703";
    public static final String UNDEFINED_FUNCTION = "42883";
    public static final String UNDEFINED_OBJECT = "42704";
    public static final String DUPLICATE_TABLE = "42P07";
    public static final String DUPLICATE_OBJECT = "42710";
    public static final String DUPLICATE_COLUMN = "42701";
    public static final String AMBIGUOUS_COLUMN = "42702";
    public static final String DATATYPE_MISMATCH = "42804";
    public static final String GROUPING = "42803";
    public static final String UNIQUE_VIOLATION = "23505";
    public static final String NOT_NULL_VIOLATION = "23502";
    public static final String OUT_OF_RANGE = "22003";
    public static final String DIVISION_BY_ZERO = "22012";
    public static final String INVALID_TEXT = "22P02";
    public static final String STRING_TOO_LONG = "22001";
    public static final String INVALID_DATETIME = "22007";
    public static final String CARDINALITY = "21000";
    public static final String FAILED_TXN = "25P02";
    public static final String ACTIVE_TXN = "25001";
    public static final String NO_ACTIVE_TXN = "25P01";
    public static final String NOT_SUPPORTED = "0A000";
    public static final String PROTOCOL = "08P01";
    public static final String INVALID_PARAMETER = "22023";
    public static final String UNDEFINED_PARAMETER = "42704";
    public static final String INVALID_CURSOR = "34000";
    public static final String INVALID_STATEMENT = "26000";
    public static final String INTERNAL = "XX000";
    public static final String PROGRAM_LIMIT = "54000";

    public static final String SERIALIZATION = "40001";

    private final String code;
    private final String detail;

    public SqlException(String code, String message) {
        this(code, message, null);
    }

    public SqlException(String code, String message, String detail) {
        super(message, null, false, false);
        this.code = code;
        this.detail = detail;
    }

    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    public static SqlException syntax(String msg) {
        return new SqlException(SYNTAX, msg);
    }

    public static SqlException unsupported(String what) {
        return new SqlException(NOT_SUPPORTED, what + " is not supported yet");
    }
}
