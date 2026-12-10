package basalt.exec;

import basalt.catalog.Catalog;
import basalt.catalog.Catalog.Column;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.types.Type;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

final class SystemViews {
    private static final long PG_CATALOG = 11;
    private static final long PUBLIC = 2200;

    private static final Set<String> CATALOG_VIEWS = Set.of("pg_tables", "pg_class", "pg_namespace", "pg_type",
        "pg_attribute", "pg_index", "pg_database", "pg_indexes");
    private static final Set<String> INFO_VIEWS = Set.of("tables", "columns", "schemata");

    boolean handles(String schema, String name) {
        if("information_schema".equals(schema)) {
            return INFO_VIEWS.contains(name);
        }

        return (schema == null || schema.equals("pg_catalog")) && CATALOG_VIEWS.contains(name);
    }

    private record Builder(List<Plan.OutCol> cols, List<List<Expr>> rows) {
        Builder col(String name, Type t) {
            cols.add(new Plan.OutCol(name, t, -1));

            return this;
        }

        void row(Object... vals) {
            List<Expr> r = new ArrayList<>();
            for(int i = 0; i < vals.length; i++) {
                r.add(new Expr.Const(vals[i], cols.get(i).type()));
            }

            rows.add(r);
        }

        Plan plan() {
            return new Ops.ValuesScan(cols, rows);
        }
    }

    private static Builder builder() {
        return new Builder(new ArrayList<>(), new ArrayList<>());
    }

    private static List<Table> tables(Catalog cat) {
        List<Table> out = new ArrayList<>(cat.tables());
        out.sort(Comparator.comparing(Table::name));

        return out;
    }

    Plan plan(String schema, String name, Catalog cat) {
        if("information_schema".equals(schema)) {
            return info(name, cat);
        }

        return switch(name) {
            case "pg_tables" -> pgTables(cat);
            case "pg_class" -> pgClass(cat);
            case "pg_namespace" -> pgNamespace();
            case "pg_type" -> pgType();
            case "pg_attribute" -> pgAttribute(cat);
            case "pg_index" -> pgIndex(cat);
            case "pg_indexes" -> pgIndexes(cat);
            default -> pgDatabase();
        };
    }

    private Plan info(String name, Catalog cat) {
        return switch(name) {
            case "tables" -> infoTables(cat);
            case "columns" -> infoColumns(cat);
            default -> schemata();
        };
    }

    private static Plan pgTables(Catalog cat) {
        Builder b = builder().col("schemaname", Type.NAME).col("tablename", Type.NAME).col("tableowner", Type.NAME)
            .col("tablespace", Type.NAME).col("hasindexes", Type.BOOL).col("hasrules", Type.BOOL)
            .col("hastriggers", Type.BOOL).col("rowsecurity", Type.BOOL);
        for(Table t : tables(cat)) {
            b.row("public", t.name(), "basalt", null, !t.indexes().isEmpty(), false, false, false);
        }

        return b.plan();
    }

    private static Plan pgClass(Catalog cat) {
        Builder b = builder().col("oid", Type.OID).col("relname", Type.NAME).col("relnamespace", Type.OID)
            .col("relkind", Type.TEXT).col("reltuples", Type.FLOAT4).col("relhasindex", Type.BOOL);
        for(Table t : tables(cat)) {
            b.row((long) t.id(), t.name(), PUBLIC, "r", -1.0, !t.indexes().isEmpty());
            for(Index ix : t.indexes()) {
                b.row((long) ix.id(), ix.name(), PUBLIC, "i", -1.0, false);
            }
        }

        return b.plan();
    }

    private static Plan pgNamespace() {
        Builder b = builder().col("oid", Type.OID).col("nspname", Type.NAME);
        b.row(PG_CATALOG, "pg_catalog");
        b.row(PUBLIC, "public");
        b.row(13000L, "information_schema");

        return b.plan();
    }

    private static Plan pgType() {
        Builder b = builder().col("oid", Type.OID).col("typname", Type.NAME).col("typnamespace", Type.OID)
            .col("typlen", Type.INT2).col("typtype", Type.TEXT).col("typbasetype", Type.OID)
            .col("typtypmod", Type.INT4).col("typnotnull", Type.BOOL).col("typelem", Type.OID).col("typrelid", Type.OID)
            .col("typarray", Type.OID);
        for(Type t : Type.values()) {
            b.row((long) t.oid, typname(t), PG_CATALOG, (long) t.wireLen, "b", 0L, -1L, false, 0L, 0L, 0L);
        }

        return b.plan();
    }

    private static String typname(Type t) {
        return t.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static Plan pgAttribute(Catalog cat) {
        Builder b = builder().col("attrelid", Type.OID).col("attname", Type.NAME).col("atttypid", Type.OID)
            .col("attnum", Type.INT2).col("attnotnull", Type.BOOL).col("attisdropped", Type.BOOL)
            .col("atttypmod", Type.INT4).col("attlen", Type.INT2).col("atthasdef", Type.BOOL);
        for(Table t : tables(cat)) {
            for(int i = 0; i < t.columns().size(); i++) {
                Column c = t.columns().get(i);
                b.row((long) t.id(), c.name(), (long) c.type().oid, (long) i + 1, c.notNull(), c.dropped(), (long) c.typmod(), (long) c.type().wireLen, c.defaultSql() != null);
            }
        }

        return b.plan();
    }

    private static String indkey(Index ix) {
        StringBuilder sb = new StringBuilder();
        for(int c : ix.columns()) {
            sb.append(sb.isEmpty() ? "" : " ").append(c + 1);
        }

        return sb.toString();
    }

    private static Plan pgIndex(Catalog cat) {
        Builder b = builder().col("indexrelid", Type.OID).col("indrelid", Type.OID).col("indnatts", Type.INT2)
            .col("indisunique", Type.BOOL).col("indisprimary", Type.BOOL).col("indkey", Type.TEXT);
        for(Table t : tables(cat)) {
            for(Index ix : t.indexes()) {
                b.row((long) ix.id(), (long) t.id(), (long) ix.columns().length, ix.unique(), ix.primary(), indkey(ix));
            }
        }

        return b.plan();
    }

    static String indexDef(Table t, Index ix) {
        List<String> names = new ArrayList<>();
        for(int c : ix.columns()) {
            names.add(t.columns().get(c).name());
        }

        String kind = ix.unique() ? "CREATE UNIQUE INDEX " : "CREATE INDEX ";

        return kind + ix.name() + " ON public." + t.name() + " USING btree (" + String.join(", ", names) + ")";
    }

    private static Plan pgIndexes(Catalog cat) {
        Builder b = builder().col("schemaname", Type.NAME).col("tablename", Type.NAME).col("indexname", Type.NAME)
            .col("tablespace", Type.NAME).col("indexdef", Type.TEXT);
        for(Table t : tables(cat)) {
            for(Index ix : t.indexes()) {
                b.row("public", t.name(), ix.name(), null, indexDef(t, ix));
            }
        }

        return b.plan();
    }

    private static Plan pgDatabase() {
        Builder b = builder().col("oid", Type.OID).col("datname", Type.NAME).col("encoding", Type.INT4)
            .col("datallowconn", Type.BOOL);
        b.row(5L, "postgres", 6L, true);

        return b.plan();
    }

    private static Plan infoTables(Catalog cat) {
        Builder b = builder().col("table_catalog", Type.NAME).col("table_schema", Type.NAME)
            .col("table_name", Type.NAME).col("table_type", Type.TEXT);
        for(Table t : tables(cat)) {
            b.row("postgres", "public", t.name(), "BASE TABLE");
        }

        return b.plan();
    }

    private static Plan infoColumns(Catalog cat) {
        Builder b = builder().col("table_catalog", Type.NAME).col("table_schema", Type.NAME).col("table_name", Type.NAME)
            .col("column_name", Type.NAME).col("ordinal_position", Type.INT4).col("column_default", Type.TEXT)
            .col("is_nullable", Type.TEXT).col("data_type", Type.TEXT).col("character_maximum_length", Type.INT4)
            .col("is_identity", Type.TEXT);
        for(Table t : tables(cat)) {
            columnRows(b, t);
        }

        return b.plan();
    }

    private static void columnRows(Builder b, Table t) {
        long pos = 0;
        for(Column c : t.columns()) {
            if(c.dropped()) {
                continue;
            }

            pos++;
            b.row("postgres", "public", t.name(), c.name(), pos, c.defaultSql(), c.notNull() ? "NO" : "YES",
                c.type().sqlName, maxLength(c), c.identity() ? "YES" : "NO");
        }
    }

    private static Long maxLength(Column c) {
        boolean chars = c.type() == Type.VARCHAR || c.type() == Type.BPCHAR;

        return chars && c.typmod() >= 4 ? (long) c.typmod() - 4 : null;
    }

    private static Plan schemata() {
        Builder b = builder().col("catalog_name", Type.NAME).col("schema_name", Type.NAME).col("schema_owner", Type.NAME);
        b.row("postgres", "pg_catalog", "basalt");
        b.row("postgres", "information_schema", "basalt");
        b.row("postgres", "public", "basalt");

        return b.plan();
    }
}
