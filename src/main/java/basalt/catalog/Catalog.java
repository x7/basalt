package basalt.catalog;

import basalt.SqlException;
import basalt.types.Type;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Catalog {
    public record Column(String name, Type type, int typmod, boolean notNull, String defaultSql, boolean identity, boolean dropped) {
        public Column withName(String n) {
            return new Column(n, type, typmod, notNull, defaultSql, identity, dropped);
        }

        public Column asDropped() {
            return new Column("........pg.dropped........", type, typmod, false, null, false, true);
        }

        public Column withNotNull(boolean nn) {
            return new Column(name, type, typmod, nn, defaultSql, identity, dropped);
        }
    }

    public record Index(int id, String name, int tableId, int[] columns, boolean unique, boolean primary, int fileId) {
        public Index withFile(int f) {
            return new Index(id, name, tableId, columns, unique, primary, f);
        }
    }

    public record Table(int id, String name, List<Column> columns, List<Index> indexes, int heapFile) {
        public int find(String col) {
            for(int i = 0; i < columns.size(); i++) {
                Column c = columns.get(i);
                if(!c.dropped() && c.name().equals(col)) {
                    return i;
                }
            }

            return -1;
        }

        public int column(String col) {
            int i = find(col);
            if(i < 0) {
                throw new SqlException(SqlException.UNDEFINED_COLUMN, "column \"" + col + "\" of relation \"" + name + "\" does not exist");
            }

            return i;
        }

        public Index primaryKey() {
            for(Index ix : indexes) {
                if(ix.primary()) {
                    return ix;
                }
            }

            return null;
        }

        public Table withColumns(List<Column> cols) {
            return new Table(id, name, List.copyOf(cols), indexes, heapFile);
        }

        public Table withIndexes(List<Index> ixs) {
            return new Table(id, name, columns, List.copyOf(ixs), heapFile);
        }

        public Table withName(String n) {
            return new Table(id, n, columns, indexes, heapFile);
        }

        public Table withHeap(int f) {
            return new Table(id, name, columns, indexes, f);
        }
    }

    private final Map<String, Table> byName;
    private final Map<Integer, Table> byId;
    private final Map<String, Index> indexByName;
    private final int nextId;
    private final long version;
    private final Set<Integer> files;

    private Catalog(Map<String, Table> byName, int nextId, long version) {
        this.byName = byName;
        this.nextId = nextId;
        this.version = version;
        this.byId = new HashMap<>();
        this.indexByName = new HashMap<>();
        Set<Integer> fs = new HashSet<>();
        for(Table t : byName.values()) {
            byId.put(t.id(), t);
            fs.add(t.heapFile());
            for(Index ix : t.indexes()) {
                indexByName.put(ix.name(), ix);
                fs.add(ix.fileId());
            }
        }

        this.files = Set.copyOf(fs);
    }

    public static Catalog empty() {
        return new Catalog(Map.of(), 16384, 0);
    }

    public long version() {
        return version;
    }

    public int nextId() {
        return nextId;
    }

    public Catalog withNextId(int n) {
        return new Catalog(byName, n, version + 1);
    }

    public Table find(String name) {
        return byName.get(name);
    }

    public Table table(String name) {
        Table t = byName.get(name);
        if(t == null) {
            throw new SqlException(SqlException.UNDEFINED_TABLE, "relation \"" + name + "\" does not exist");
        }

        return t;
    }

    public Table byId(int id) {
        return byId.get(id);
    }

    public Index index(String name) {
        return indexByName.get(name);
    }

    public boolean relationExists(String name) {
        return byName.containsKey(name) || indexByName.containsKey(name);
    }

    public Collection<Table> tables() {
        return byName.values();
    }

    public Catalog with(Table t) {
        Map<String, Table> m = new HashMap<>(byName);
        Table old = byId.get(t.id());
        if(old != null) {
            m.remove(old.name());
        }

        m.put(t.name(), t);

        return new Catalog(Map.copyOf(m), nextId, version + 1);
    }

    public Catalog without(int tableId) {
        Map<String, Table> m = new HashMap<>(byName);
        Table old = byId.get(tableId);
        if(old != null) {
            m.remove(old.name());
        }

        return new Catalog(Map.copyOf(m), nextId, version + 1);
    }

    public Set<Integer> files() {
        return files;
    }

    public byte[] serialize() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try(DataOutputStream out = new DataOutputStream(bos)) {
            out.writeInt(nextId);
            out.writeLong(version);
            out.writeInt(byName.size());
            for(Table t : byName.values()) {
                writeTable(out, t);
            }
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }

        return bos.toByteArray();
    }

    private static void writeTable(DataOutputStream out, Table t) throws IOException {
        out.writeInt(t.id());
        out.writeUTF(t.name());
        out.writeInt(t.heapFile());
        out.writeInt(t.columns().size());
        for(Column c : t.columns()) {
            out.writeUTF(c.name());
            out.writeInt(c.type().oid);
            out.writeInt(c.typmod());
            out.writeBoolean(c.notNull());
            out.writeBoolean(c.defaultSql() != null);
            out.writeUTF(c.defaultSql() == null ? "" : c.defaultSql());
            out.writeBoolean(c.identity());
            out.writeBoolean(c.dropped());
        }

        out.writeInt(t.indexes().size());
        for(Index ix : t.indexes()) {
            writeIndex(out, ix);
        }
    }

    private static void writeIndex(DataOutputStream out, Index ix) throws IOException {
        out.writeInt(ix.id());
        out.writeUTF(ix.name());
        out.writeInt(ix.columns().length);
        for(int c : ix.columns()) {
            out.writeInt(c);
        }

        out.writeBoolean(ix.unique());
        out.writeBoolean(ix.primary());
        out.writeInt(ix.fileId());
    }

    public static Catalog deserialize(byte[] data) {
        try(DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            int nextId = in.readInt();
            long version = in.readLong();
            int n = in.readInt();
            Map<String, Table> m = new HashMap<>();
            for(int i = 0; i < n; i++) {
                Table t = readTable(in);
                m.put(t.name(), t);
            }

            return new Catalog(Map.copyOf(m), nextId, version);
        } catch(IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Table readTable(DataInputStream in) throws IOException {
        int id = in.readInt();
        String name = in.readUTF();
        int heap = in.readInt();
        int nc = in.readInt();
        List<Column> cols = new ArrayList<>();
        for(int i = 0; i < nc; i++) {
            String cn = in.readUTF();
            Type type = Type.byOid(in.readInt());
            int typmod = in.readInt();
            boolean nn = in.readBoolean();
            boolean hasDef = in.readBoolean();
            String def = in.readUTF();
            boolean identity = in.readBoolean();
            boolean dropped = in.readBoolean();
            cols.add(new Column(cn, type, typmod, nn, hasDef ? def : null, identity, dropped));
        }

        int ni = in.readInt();
        List<Index> ixs = new ArrayList<>();
        for(int i = 0; i < ni; i++) {
            ixs.add(readIndex(in, id));
        }

        return new Table(id, name, List.copyOf(cols), List.copyOf(ixs), heap);
    }

    private static Index readIndex(DataInputStream in, int tableId) throws IOException {
        int id = in.readInt();
        String name = in.readUTF();
        int[] cols = new int[in.readInt()];
        for(int i = 0; i < cols.length; i++) {
            cols[i] = in.readInt();
        }

        boolean unique = in.readBoolean();
        boolean primary = in.readBoolean();
        int file = in.readInt();

        return new Index(id, name, tableId, cols, unique, primary, file);
    }
}
