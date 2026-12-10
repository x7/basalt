package basalt.exec;

import basalt.SqlException;
import basalt.types.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class Settings {
    private Settings() {
    }

    private static final Map<String, String> CANONICAL = Map.of(
        "datestyle", "DateStyle",
        "timezone", "TimeZone",
        "intervalstyle", "IntervalStyle");

    static final Set<String> REPORTED = Set.of("application_name", "client_encoding", "datestyle", "integer_datetimes",
        "intervalstyle", "is_superuser", "server_encoding", "server_version", "session_authorization",
        "standard_conforming_strings", "timezone");

    private static final Set<String> KNOWN = Set.of("application_name", "client_encoding", "datestyle", "timezone",
        "intervalstyle", "extra_float_digits", "search_path", "statement_timeout", "lock_timeout",
        "idle_in_transaction_session_timeout", "synchronous_commit", "default_transaction_isolation",
        "client_min_messages", "standard_conforming_strings", "work_mem", "maintenance_work_mem",
        "max_parallel_workers_per_gather", "jit", "enable_seqscan", "enable_indexscan", "enable_hashjoin",
        "enable_nestloop", "enable_mergejoin", "enable_bitmapscan", "random_page_cost", "row_security", "bytea_output",
        "xmloption", "session_replication_role", "default_transaction_read_only", "transaction_read_only",
        "server_version", "server_version_num", "server_encoding", "integer_datetimes", "is_superuser",
        "session_authorization", "max_identifier_length", "lc_messages", "lc_monetary", "lc_numeric", "lc_time",
        "timezone_abbreviations", "check_function_bodies", "plan_cache_mode", "default_table_access_method",
        "max_connections", "shared_buffers", "fsync", "wal_level", "password_encryption", "temp_buffers",
        "effective_cache_size", "default_transaction_deferrable", "role", "geqo", "cursor_tuple_fraction");

    static String display(String name) {
        return CANONICAL.getOrDefault(name, name);
    }

    static void defaults(Map<String, String> m, String user) {
        m.put("application_name", "");
        m.put("client_encoding", "UTF8");
        m.put("datestyle", "ISO, MDY");
        m.put("timezone", "UTC");
        m.put("intervalstyle", "postgres");
        m.put("integer_datetimes", "on");
        m.put("is_superuser", "on");
        m.put("server_encoding", "UTF8");
        m.put("server_version", "17.0");
        m.put("server_version_num", "170000");
        m.put("session_authorization", user);
        m.put("standard_conforming_strings", "on");
        m.put("extra_float_digits", "1");
        m.put("search_path", "\"$user\", public");
        m.put("statement_timeout", "0");
        m.put("lock_timeout", "0");
        m.put("synchronous_commit", "on");
        m.put("default_transaction_isolation", "read committed");
        m.put("client_min_messages", "notice");
        m.put("max_identifier_length", "63");
        m.put("bytea_output", "hex");
        m.put("transaction_read_only", "off");
        m.put("default_transaction_read_only", "off");
        m.put("lc_messages", "C");
        m.put("lc_monetary", "C");
        m.put("lc_numeric", "C");
        m.put("lc_time", "C");
        m.put("max_connections", "10000");
        m.put("fsync", "on");
        m.put("work_mem", "4MB");
    }

    static void set(Map<String, String> m, List<String> reported, String rawName, String value) {
        String name = rawName.toLowerCase(Locale.ROOT);
        if(!KNOWN.contains(name) && !name.contains(".")) {
            throw new SqlException(SqlException.UNDEFINED_PARAMETER, "unrecognized configuration parameter \"" + rawName + "\"");
        }

        String v = normalize(name, value);
        m.put(name, v);
        if(REPORTED.contains(name)) {
            reported.add(display(name));
        }
    }

    private static String normalize(String name, String value) {
        if(name.equals("client_encoding")) {
            String up = value.toUpperCase(Locale.ROOT).replace("-", "");
            if(!up.equals("UTF8") && !up.equals("UNICODE")) {
                throw new SqlException(SqlException.NOT_SUPPORTED, "only UTF8 client encoding is supported");
            }

            return "UTF8";
        }

        if(name.equals("timezone") && (value.equalsIgnoreCase("utc") || value.equalsIgnoreCase("gmt") || value.equals("0"))) {
            return "UTC";
        }

        return value;
    }

    static void reset(Map<String, String> m, List<String> reported, String rawName, String user) {
        String name = rawName.toLowerCase(Locale.ROOT);
        Map<String, String> fresh = new java.util.HashMap<>();
        defaults(fresh, user);
        if(name.equals("all")) {
            m.clear();
            m.putAll(fresh);

            return;
        }

        if(fresh.containsKey(name)) {
            m.put(name, fresh.get(name));
        }

        if(!fresh.containsKey(name)) {
            m.remove(name);
        }

        if(REPORTED.contains(name)) {
            reported.add(display(name));
        }
    }

    static List<Plan.OutCol> showCols(String rawName) {
        if(rawName.equalsIgnoreCase("all")) {
            return List.of(new Plan.OutCol("name", Type.TEXT, -1), new Plan.OutCol("setting", Type.TEXT, -1), new Plan.OutCol("description", Type.TEXT, -1));
        }

        return List.of(new Plan.OutCol(display(rawName.toLowerCase(Locale.ROOT)), Type.TEXT, -1));
    }

    static List<Object[]> show(Map<String, String> m, String rawName) {
        String name = rawName.toLowerCase(Locale.ROOT);
        if(name.equals("all")) {
            List<Object[]> rows = new ArrayList<>();
            m.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> rows.add(new Object[] { display(e.getKey()), e.getValue(), "" }));

            return rows;
        }

        String v = m.get(name);
        if(v == null) {
            throw new SqlException(SqlException.UNDEFINED_PARAMETER, "unrecognized configuration parameter \"" + rawName + "\"");
        }

        return List.<Object[]>of(new Object[] { v });
    }
}
