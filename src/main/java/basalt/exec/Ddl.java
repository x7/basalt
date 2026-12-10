package basalt.exec;

import basalt.SqlException;
import basalt.catalog.Catalog;
import basalt.catalog.Catalog.Column;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.sql.Ast;
import basalt.sql.Parser;
import basalt.storage.KeyCodec;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Ddl {
    private final Ctx ctx;
    private final Catalog start;
    private Catalog cat;
    private final List<Session.Notice> notices = new ArrayList<>();

    Ddl(Ctx ctx, Catalog cat) {
        this.ctx = ctx;
        this.start = cat;
        this.cat = cat;
    }

    boolean changed() {
        return cat != start;
    }

    Catalog result() {
        return cat;
    }

    List<Session.Notice> notices() {
        return notices;
    }

    String run(Ast.Stmt st) {
        return switch(st) {
            case Ast.CreateTable c -> createTable(c);
            case Ast.DropTable d -> dropTables(d);
            case Ast.CreateIndex c -> createIndex(c);
            case Ast.DropIndex d -> dropIndexes(d);
            case Ast.AlterTable a -> alter(a);
            case Ast.Truncate t -> truncate(t);
            default -> throw SqlException.unsupported(st.getClass().getSimpleName());
        };
    }

    private void skip(String msg, String code) {
        notices.add(new Session.Notice("NOTICE", code, msg));
    }

    private int oid() {
        return ctx.db.allocOid(ctx.own);
    }

    private void checkFree(String name) {
        if(cat.relationExists(name)) {
            throw new SqlException(SqlException.DUPLICATE_TABLE, "relation \"" + name + "\" already exists");
        }
    }

    private Column column(Ast.ColumnDef def) {
        Ast.TypeName tn = def.type();
        if(def.defaultSql() != null) {
            validateDefault(def);
        }

        return new Column(def.name(), tn.type(), tn.typmod(), def.notNull(), def.defaultSql(), def.identity(), false);
    }

    private void validateDefault(Ast.ColumnDef def) {
        Binder b = new Binder(cat, new Binder.Params(null), null, null);
        b.clause = "DEFAULT";
        Column probe = new Column(def.name(), def.type().type(), def.type().typmod(), false, null, false, false);
        b.assign(b.bind(Parser.parseExpr(def.defaultSql())), probe);
    }

    private String createTable(Ast.CreateTable c) {
        if(cat.relationExists(c.name()) && c.ifNotExists()) {
            skip("relation \"" + c.name() + "\" already exists, skipping", "42P07");
            return "CREATE TABLE";
        }

        checkFree(c.name());
        List<Column> cols = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for(Ast.ColumnDef d : c.columns()) {
            if(!names.add(d.name())) {
                throw new SqlException(SqlException.DUPLICATE_COLUMN, "column \"" + d.name() + "\" specified more than once");
            }

            cols.add(column(d));
        }

        Table t = new Table(oid(), c.name(), List.copyOf(cols), List.of(), oid());
        cat = cat.with(t);
        for(Ast.ColumnDef d : c.columns()) {
            if(d.primaryKey() || d.unique()) {
                addKey(t.id(), new Ast.TableConstraint(null, d.primaryKey(), List.of(d.name())));
            }
        }

        for(Ast.TableConstraint tc : c.constraints()) {
            addKey(t.id(), tc);
        }

        return "CREATE TABLE";
    }

    private String keyName(Table t, Ast.TableConstraint tc) {
        if(tc.name() != null) {
            return tc.name();
        }

        String base = tc.primary() ? t.name() + "_pkey" : t.name() + "_" + String.join("_", tc.columns()) + "_key";

        return unique(base);
    }

    private String unique(String base) {
        String name = base;
        for(int i = 1; cat.relationExists(name); i++) {
            name = base + i;
        }

        return name;
    }

    private void addKey(int tableId, Ast.TableConstraint tc) {
        Table t = cat.byId(tableId);
        if(tc.primary() && t.primaryKey() != null) {
            throw new SqlException("42P16", "multiple primary keys for table \"" + t.name() + "\" are not allowed");
        }

        int[] cols = resolve(t, tc.columns());
        if(tc.primary()) {
            t = requireNotNull(t, cols);
        }

        String name = keyName(t, tc);
        checkFree(name);
        Index ix = new Index(oid(), name, t.id(), cols, true, tc.primary(), oid());
        addIndex(t, ix);
    }

    private static int[] resolve(Table t, List<String> names) {
        int[] cols = new int[names.size()];
        for(int i = 0; i < cols.length; i++) {
            cols[i] = t.column(names.get(i));
            KeyCodec.checkIndexable(t.columns().get(cols[i]).type());
        }

        return cols;
    }

    private Table requireNotNull(Table t, int[] cols) {
        List<Column> next = new ArrayList<>(t.columns());
        for(int c : cols) {
            if(!next.get(c).notNull()) {
                checkNoNulls(t, c);
            }

            next.set(c, next.get(c).withNotNull(true));
        }

        Table nt = t.withColumns(next);
        cat = cat.with(nt);

        return nt;
    }

    private void checkNoNulls(Table t, int col) {
        for(Object[] row : liveRows(t)) {
            if(row[col] == null) {
                String msg = "column \"" + t.columns().get(col).name() + "\" of relation \"" + t.name() + "\" contains null values";
                throw new SqlException(SqlException.NOT_NULL_VIOLATION, msg);
            }
        }
    }

    private List<Object[]> liveRows(Table t) {
        boolean[] need = new boolean[t.columns().size()];
        java.util.Arrays.fill(need, true);
        Scans.SeqScan scan = new Scans.SeqScan(t, basalt.Database.types(t), need, true);

        return scan.collect(ctx);
    }

    private void addIndex(Table t, Index ix) {
        if(ix.unique()) {
            checkDuplicates(t, ix);
        }

        List<Index> ixs = new ArrayList<>(t.indexes());
        ixs.add(ix);
        Table nt = t.withIndexes(ixs);
        cat = cat.with(nt);
        ctx.db.buildIndex(nt, ix);
    }

    private void checkDuplicates(Table t, Index ix) {
        Map<Object, Boolean> seen = new HashMap<>();
        int[] cols = ix.columns();
        for(Object[] row : liveRows(t)) {
            if(Dml.probeKey(t, ix, row) == null) {
                continue;
            }

            if(seen.put(Ops.key(row, cols), Boolean.TRUE) != null) {
                SqlException dup = Dml.duplicate(t, ix, row);
                throw new SqlException(SqlException.UNIQUE_VIOLATION, "could not create unique index \"" + ix.name() + "\"", dup.detail().replace("already exists", "is duplicated"));
            }
        }
    }

    private String dropTables(Ast.DropTable d) {
        for(String name : d.names()) {
            Table t = cat.find(name);
            if(t == null && d.ifExists()) {
                skip("table \"" + name + "\" does not exist, skipping", "00000");
                continue;
            }

            if(t == null) {
                throw new SqlException(SqlException.UNDEFINED_TABLE, "table \"" + name + "\" does not exist");
            }

            cat = cat.without(t.id());
        }

        return "DROP TABLE";
    }

    private String createIndex(Ast.CreateIndex c) {
        Table t = cat.table(c.table());
        String name = c.name() != null ? c.name() : unique(t.name() + "_" + String.join("_", c.columns()) + "_idx");
        if(cat.relationExists(name) && c.ifNotExists()) {
            skip("relation \"" + name + "\" already exists, skipping", "42P07");
            return "CREATE INDEX";
        }

        checkFree(name);
        int[] cols = resolve(t, c.columns());
        addIndex(t, new Index(oid(), name, t.id(), cols, c.unique(), false, oid()));

        return "CREATE INDEX";
    }

    private String dropIndexes(Ast.DropIndex d) {
        for(String name : d.names()) {
            Index ix = cat.index(name);
            if(ix == null && d.ifExists()) {
                skip("index \"" + name + "\" does not exist, skipping", "00000");
                continue;
            }

            if(ix == null) {
                throw new SqlException(SqlException.UNDEFINED_OBJECT, "index \"" + name + "\" does not exist");
            }

            dropIndex(cat.byId(ix.tableId()), ix.name());
        }

        return "DROP INDEX";
    }

    private void dropIndex(Table t, String name) {
        List<Index> ixs = new ArrayList<>(t.indexes());
        ixs.removeIf(ix -> ix.name().equals(name));
        cat = cat.with(t.withIndexes(ixs));
    }

    private String alter(Ast.AlterTable a) {
        Table t = cat.find(a.table());
        if(t == null && a.ifExists()) {
            skip("relation \"" + a.table() + "\" does not exist, skipping", "00000");
            return "ALTER TABLE";
        }

        if(t == null) {
            throw new SqlException(SqlException.UNDEFINED_TABLE, "relation \"" + a.table() + "\" does not exist");
        }

        int id = t.id();
        for(Ast.AlterAction act : a.actions()) {
            alterOne(id, act);
        }

        return "ALTER TABLE";
    }

    private void alterOne(int id, Ast.AlterAction act) {
        Table t = cat.byId(id);
        switch(act) {
            case Ast.AddColumn ac -> addColumn(t, ac);
            case Ast.AddConstraint ac -> addKey(id, ac.constraint());
            case Ast.DropColumn dc -> dropColumn(t, dc);
            case Ast.RenameTable rt -> renameTable(t, rt.to());
            case Ast.RenameColumn rc -> renameColumn(t, rc);
        }
    }

    private void addColumn(Table t, Ast.AddColumn ac) {
        String name = ac.column().name();
        if(t.find(name) >= 0 && ac.ifNotExists()) {
            skip("column \"" + name + "\" of relation \"" + t.name() + "\" already exists, skipping", "42701");
            return;
        }

        if(t.find(name) >= 0) {
            throw new SqlException(SqlException.DUPLICATE_COLUMN, "column \"" + name + "\" of relation \"" + t.name() + "\" already exists");
        }

        Column col = column(ac.column());
        List<Column> cols = new ArrayList<>(t.columns());
        cols.add(col);
        Table nt = t.withColumns(cols);
        cat = cat.with(nt);
        if(col.defaultSql() != null || col.identity() || col.notNull()) {
            fillColumn(t, nt, cols.size() - 1);
        }

        Ast.ColumnDef def = ac.column();
        if(def.primaryKey() || def.unique()) {
            addKey(nt.id(), new Ast.TableConstraint(null, def.primaryKey(), List.of(name)));
        }
    }

    private void fillColumn(Table old, Table nt, int col) {
        Dml.Insert filler = new Dml.Insert(new Ast.Insert(nt.name(), List.of(), List.of(), null, null, null), new Binder(cat, new Binder.Params(null), null, null));
        BitSet indexed = Dml.indexedColumns(nt);
        int n = old.columns().size();
        for(Object[] row : liveRows(old)) {
            long tid = (Long) row[n];
            Object[] before = java.util.Arrays.copyOf(row, n + 1);
            before[n] = null;
            Object[] after = before.clone();
            after[col] = filler.defaultValue(col, ctx);
            Dml.applyUpdate(ctx, nt, tid, before, after, indexed);
        }
    }

    private void dropColumn(Table t, Ast.DropColumn dc) {
        int idx = t.find(dc.name());
        if(idx < 0 && dc.ifExists()) {
            skip("column \"" + dc.name() + "\" of relation \"" + t.name() + "\" does not exist, skipping", "00000");
            return;
        }

        idx = t.column(dc.name());
        List<Column> cols = new ArrayList<>(t.columns());
        cols.set(idx, cols.get(idx).asDropped());
        List<Index> ixs = new ArrayList<>();
        for(Index ix : t.indexes()) {
            if(!contains(ix.columns(), idx)) {
                ixs.add(ix);
            }
        }

        cat = cat.with(t.withColumns(cols).withIndexes(ixs));
    }

    private static boolean contains(int[] arr, int v) {
        for(int x : arr) {
            if(x == v) {
                return true;
            }
        }

        return false;
    }

    private void renameTable(Table t, String to) {
        checkFree(to);
        cat = cat.with(t.withName(to));
    }

    private void renameColumn(Table t, Ast.RenameColumn rc) {
        int idx = t.column(rc.from());
        if(t.find(rc.to()) >= 0) {
            throw new SqlException(SqlException.DUPLICATE_COLUMN, "column \"" + rc.to() + "\" of relation \"" + t.name() + "\" already exists");
        }

        List<Column> cols = new ArrayList<>(t.columns());
        cols.set(idx, cols.get(idx).withName(rc.to()));
        cat = cat.with(t.withColumns(cols));
    }

    private String truncate(Ast.Truncate tr) {
        for(String name : tr.tables()) {
            Table t = cat.table(name);
            List<Index> ixs = new ArrayList<>();
            t.indexes().forEach(ix -> ixs.add(ix.withFile(oid())));
            cat = cat.with(t.withHeap(oid()).withIndexes(ixs));
        }

        return "TRUNCATE TABLE";
    }
}
