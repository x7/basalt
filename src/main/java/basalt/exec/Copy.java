package basalt.exec;

import basalt.SqlException;
import basalt.catalog.Catalog.Column;
import basalt.catalog.Catalog.Table;
import basalt.sql.Ast;
import basalt.types.Values;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class Copy implements Session.CopyIn {
    private final Ctx ctx;
    private final Table table;
    private final Ast.Copy spec;
    private final Dml.Insert inserter;
    private final Column[] cols;
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
    private long count;
    private long lineNo;
    private boolean done;
    private byte[] bin = new byte[0];
    private int binLen;
    private boolean headerSeen;

    Copy(Ctx ctx, Table table, Ast.Copy spec) {
        this.ctx = ctx;
        this.table = table;
        this.spec = spec;
        List<String> names = spec.columns() == null ? List.of() : spec.columns();
        Ast.Insert shape = new Ast.Insert(table.name(), names, List.of(), null, null, null);
        Binder b = new Binder(ctx.session.catalog(), new Binder.Params(null), null, null);
        this.inserter = new Dml.Insert(shape, b);
        this.cols = new Column[inserter.target.length];
        for(int i = 0; i < cols.length; i++) {
            cols[i] = table.columns().get(inserter.target[i]);
        }
    }

    @Override
    public void data(byte[] buf, int off, int len) {
        if(spec.binary()) {
            binaryData(buf, off, len);
            return;
        }

        int start = off;
        int end = off + len;
        for(int i = off; i < end; i++) {
            if(buf[i] == '\n') {
                emit(buf, start, i);
                start = i + 1;
            }
        }

        partial.write(buf, start, end - start);
    }

    private void emit(byte[] buf, int from, int to) {
        if(partial.size() == 0) {
            line(new String(buf, from, to - from, StandardCharsets.UTF_8));
            return;
        }

        partial.write(buf, from, to - from);
        line(partial.toString(StandardCharsets.UTF_8));
        partial.reset();
    }

    @Override
    public long finish() {
        if(spec.binary() && binLen > 0 && !done) {
            throw new SqlException("22P04", "unexpected EOF in COPY data");
        }

        if(partial.size() > 0) {
            line(partial.toString(StandardCharsets.UTF_8));
            partial.reset();
        }

        return count;
    }

    @Override
    public void abort() {
        partial.reset();
    }

    private void line(String raw) {
        lineNo++;
        String text = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
        if(done || text.equals("\\.")) {
            done = true;
            return;
        }

        if(spec.header() && lineNo == 1) {
            return;
        }

        List<String> fields = spec.csv() ? csvFields(text) : textFields(text);
        if(fields.size() < cols.length) {
            throw new SqlException("22P04", "missing data for column \"" + cols[fields.size()].name() + "\"");
        }

        if(fields.size() > cols.length) {
            throw new SqlException("22P04", "extra data after last expected column");
        }

        Object[] src = new Object[cols.length];
        for(int i = 0; i < src.length; i++) {
            String f = fields.get(i);
            src[i] = f == null ? null : Values.parse(f, cols[i].type(), cols[i].typmod());
        }

        insert(inserter.build(src, ctx));
    }

    private void binaryData(byte[] buf, int off, int len) {
        if(bin.length < binLen + len) {
            bin = java.util.Arrays.copyOf(bin, Math.max(bin.length * 2, binLen + len));
        }

        System.arraycopy(buf, off, bin, binLen, len);
        binLen += len;
        int pos = headerSeen ? 0 : binaryHeader();
        if(pos < 0) {
            return;
        }

        for(int next = tuple(pos); next >= 0; next = tuple(pos)) {
            pos = next;
        }

        System.arraycopy(bin, pos, bin, 0, binLen - pos);
        binLen -= pos;
    }

    private static final byte[] SIGNATURE = { 'P', 'G', 'C', 'O', 'P', 'Y', '\n', (byte) 0xFF, '\r', '\n', 0 };

    private int binaryHeader() {
        if(binLen < 19) {
            return -1;
        }

        if(!java.util.Arrays.equals(bin, 0, 11, SIGNATURE, 0, 11)) {
            throw new SqlException("22P04", "COPY file signature not recognized");
        }

        int end = 19 + intAt(15);
        if(binLen < end) {
            return -1;
        }

        headerSeen = true;

        return end;
    }

    private int intAt(int pos) {
        return java.nio.ByteBuffer.wrap(bin, pos, 4).getInt();
    }

    private int tuple(int pos) {
        if(done || pos + 2 > binLen) {
            return -1;
        }

        short n = java.nio.ByteBuffer.wrap(bin, pos, 2).getShort();
        if(n == -1) {
            done = true;
            return -1;
        }

        if(n != cols.length) {
            throw new SqlException("22P04", "row field count is " + n + ", expected " + cols.length);
        }

        int end = tupleEnd(pos + 2, n);
        if(end < 0) {
            return -1;
        }

        Object[] src = new Object[n];
        int p = pos + 2;
        for(int i = 0; i < n; i++) {
            int l = intAt(p);
            p += 4;
            src[i] = l < 0 ? null : binaryField(i, p, l);
            p += Math.max(l, 0);
        }

        insert(inserter.build(src, ctx));

        return end;
    }

    private int tupleEnd(int p, int fields) {
        for(int i = 0; i < fields; i++) {
            if(p + 4 > binLen) {
                return -1;
            }

            p += 4 + Math.max(intAt(p), 0);
        }

        return p <= binLen ? p : -1;
    }

    private Object binaryField(int i, int from, int len) {
        Object v = basalt.server.Binary.decode(java.util.Arrays.copyOfRange(bin, from, from + len), cols[i].type());

        return Values.cast(v, cols[i].type(), cols[i].type(), cols[i].typmod(), false);
    }

    private void insert(Object[] row) {
        Dml.checkNotNull(table, row);
        Dml.insertUnique(ctx, table, row);
        count++;
    }

    private List<String> textFields(String line) {
        List<String> out = new ArrayList<>();
        char delim = spec.delimiter();
        String nul = spec.nullText() == null ? "\\N" : spec.nullText();
        int from = 0;
        for(int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if(c == '\\') {
                i++;
                continue;
            }

            if(c == delim) {
                out.add(textField(line.substring(from, i), nul));
                from = i + 1;
            }
        }

        out.add(textField(line.substring(from), nul));

        return out;
    }

    private static String textField(String raw, String nul) {
        if(raw.equals(nul)) {
            return null;
        }

        if(raw.indexOf('\\') < 0) {
            return raw;
        }

        StringBuilder sb = new StringBuilder(raw.length());
        for(int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if(c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                continue;
            }

            sb.append(unescape(raw.charAt(++i)));
        }

        return sb.toString();
    }

    private static char unescape(char e) {
        return switch(e) {
            case 't' -> '\t';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'v' -> '\u000B';
            default -> e;
        };
    }

    // TODO: quoted CSV values spanning several lines
    private List<String> csvFields(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char delim = spec.delimiter() == '\t' ? ',' : spec.delimiter();
        String nul = spec.nullText() == null ? "" : spec.nullText();
        boolean quoted = false;
        boolean wasQuoted = false;
        for(int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if(quoted && c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                cur.append('"');
                i++;
                continue;
            }

            if(c == '"') {
                quoted = !quoted;
                wasQuoted = true;
                continue;
            }

            if(c == delim && !quoted) {
                out.add(!wasQuoted && cur.toString().equals(nul) ? null : cur.toString());
                cur.setLength(0);
                wasQuoted = false;
                continue;
            }

            cur.append(c);
        }

        out.add(!wasQuoted && cur.toString().equals(nul) ? null : cur.toString());

        return out;
    }
}
