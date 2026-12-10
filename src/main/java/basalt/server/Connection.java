package basalt.server;

import basalt.Database;
import basalt.SqlException;
import basalt.exec.Plan;
import basalt.exec.Session;
import basalt.types.Type;
import basalt.types.Values;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

final class Connection implements Runnable {
    private static final int SSL_REQUEST = 80877103;
    private static final int GSS_REQUEST = 80877104;
    private static final int CANCEL_REQUEST = 80877102;
    private static final int PROTOCOL_3 = 196608;

    private final Database db;
    private final Socket socket;
    private DataInputStream in;
    private Wire out;
    private Session session;
    private final Map<String, Session.Prepared> statements = new HashMap<>();
    private final Map<String, Portal> portals = new HashMap<>();
    private boolean skipping;

    private static final class Portal {
        final Session.Prepared stmt;
        final Object[] params;
        final short[] formats;
        Session.Result result;
        final long[] sent = new long[1];

        Portal(Session.Prepared stmt, Object[] params, short[] formats) {
            this.stmt = stmt;
            this.params = params;
            this.formats = formats;
        }

        void close() {
            if(result != null) {
                result.close();
                result = null;
            }
        }
    }

    Connection(Database db, Socket socket) {
        this.db = db;
        this.socket = socket;
    }

    @Override
    public void run() {
        try(socket) {
            socket.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
            out = new Wire(socket.getOutputStream());
            if(startup()) {
                loop();
            }
        } catch(EOFException e) {
            return;
        } catch(IOException e) {
            return;
        } finally {
            cleanup();
        }
    }

    private void cleanup() {
        portals.values().forEach(Portal::close);
        if(session != null) {
            session.close();
        }
    }

    private boolean startup() throws IOException {
        while(true) {
            int len = in.readInt();
            int code = in.readInt();
            if(code == SSL_REQUEST || code == GSS_REQUEST) {
                out.raw((byte) 'N');
                continue;
            }

            if(code == CANCEL_REQUEST) {
                in.skipNBytes(len - 8);
                return false;
            }

            if(code != PROTOCOL_3) {
                fatal(SqlException.PROTOCOL, "unsupported frontend protocol " + (code >> 16) + "." + (code & 0xFFFF));
                return false;
            }

            byte[] body = new byte[len - 8];
            in.readFully(body);

            return accept(parseParams(body));
        }
    }

    private static Map<String, String> parseParams(byte[] body) {
        Map<String, String> m = new HashMap<>();
        int pos = 0;
        while(pos < body.length && body[pos] != 0) {
            int k = indexOfZero(body, pos);
            int v = indexOfZero(body, k + 1);
            m.put(new String(body, pos, k - pos, StandardCharsets.UTF_8), new String(body, k + 1, v - k - 1, StandardCharsets.UTF_8));
            pos = v + 1;
        }

        return m;
    }

    private static int indexOfZero(byte[] b, int from) {
        int i = from;
        while(b[i] != 0) {
            i++;
        }

        return i;
    }

    private boolean accept(Map<String, String> params) throws IOException {
        String user = params.getOrDefault("user", "basalt");
        String dbname = params.getOrDefault("database", user);
        session = new Session(db, user, dbname);
        try {
            applyStartup(params);
        } catch(SqlException e) {
            fatal(e.code(), e.getMessage());
            return false;
        }

        out.begin('R').i32(0).end();
        for(String name : List.of("application_name", "client_encoding", "DateStyle", "integer_datetimes", "IntervalStyle",
            "is_superuser", "server_encoding", "server_version", "session_authorization", "standard_conforming_strings", "TimeZone")) {
            out.begin('S').str(name).str(session.settings().get(name.toLowerCase())).end();
        }

        session.drainReported();
        out.begin('K').i32(session.pid()).i32(ThreadLocalRandom.current().nextInt()).end();
        ready();

        return true;
    }

    private void applyStartup(Map<String, String> params) {
        for(Map.Entry<String, String> e : params.entrySet()) {
            String k = e.getKey();
            if(k.equals("user") || k.equals("database") || k.equals("replication")) {
                continue;
            }

            if(k.equals("options")) {
                continue;
            }

            session.settings().put(k.toLowerCase(), e.getValue());
        }

        session.settings().put("client_encoding", "UTF8");
    }

    private void ready() throws IOException {
        out.begin('Z').i8(session.status()).end();
        out.flush();
    }

    private void fatal(String code, String msg) throws IOException {
        out.begin('E').i8('S').str("FATAL").i8('V').str("FATAL").i8('C').str(code).i8('M').str(msg).i8(0).end();
        out.flush();
    }

    private void loop() throws IOException {
        while(true) {
            int type = in.read();
            if(type < 0) {
                return;
            }

            int len = in.readInt();
            byte[] body = new byte[len - 4];
            in.readFully(body);
            if(type == 'X') {
                return;
            }

            dispatch(type, new Reader(body));
        }
    }

    private void dispatch(int type, Reader r) throws IOException {
        if(type == 'Q') {
            simpleQuery(r.cstr());
            return;
        }

        if(type == 'S') {
            sync();
            return;
        }

        if(type == 'H') {
            out.flush();
            return;
        }

        if(skipping) {
            return;
        }

        try {
            extended(type, r);
        } catch(SqlException e) {
            failExtended(e);
        } catch(RuntimeException e) {
            failExtended(internal(e));
        }
    }

    private void extended(int type, Reader r) throws IOException {
        switch(type) {
            case 'P' -> parse(r);
            case 'B' -> bind(r);
            case 'D' -> describe(r);
            case 'E' -> execute(r);
            case 'C' -> close(r);
            case 'd', 'c', 'f' -> {
            }
            default -> throw new SqlException(SqlException.PROTOCOL, "invalid frontend message type " + (char) type);
        }
    }

    private void failExtended(SqlException e) throws IOException {
        session.error();
        error(e);
        skipping = true;
    }

    private static SqlException internal(RuntimeException e) {
        e.printStackTrace();

        return new SqlException(SqlException.INTERNAL, "internal error: " + e);
    }

    private void simpleQuery(String sql) throws IOException {
        List<Session.Prepared> list;
        try {
            list = session.parse(sql);
        } catch(SqlException e) {
            session.error();
            error(e);
            ready();

            return;
        }

        if(list.isEmpty()) {
            out.begin('I').end();
        }

        for(Session.Prepared p : list) {
            if(!runSimple(p)) {
                break;
            }
        }

        ready();
    }

    private boolean runSimple(Session.Prepared p) throws IOException {
        Session.Result res = null;
        try {
            res = session.execute(p, new Object[0]);
            send(res, null, 0, true, new long[1]);
            res.close();
            session.statementDone();
            reportChanges();

            return true;
        } catch(SqlException e) {
            closeQuietly(res);
            session.error();
            error(e);
        } catch(RuntimeException e) {
            closeQuietly(res);
            session.error();
            error(internal(e));
        }

        return false;
    }

    private static void closeQuietly(Session.Result res) {
        if(res != null) {
            res.close();
        }
    }

    private boolean send(Session.Result res, short[] formats, long max, boolean describe, long[] sent) throws IOException {
        notices();
        if(res.copy != null) {
            copyIn(res);
            return true;
        }

        if(res.rows == null) {
            complete(res.tag);
            return true;
        }

        if(describe) {
            rowDescription(res.cols, formats);
        }

        Type[] types = res.cols.stream().map(Plan.OutCol::type).toArray(Type[]::new);
        long n = 0;
        while(max <= 0 || n < max) {
            Object[] row = res.rows.next();
            if(row == null) {
                sent[0] += n;
                complete(res.countTag ? res.tag + " " + sent[0] : res.tag);

                return true;
            }

            dataRow(row, types, formats);
            n++;
        }

        sent[0] += n;
        out.begin('s').end();

        return false;
    }

    private void complete(String tag) throws IOException {
        if(tag.isEmpty()) {
            out.begin('I').end();
            return;
        }

        out.begin('C').str(tag).end();
    }

    private void notices() throws IOException {
        for(Session.Notice n : session.drainNotices()) {
            out.begin('N').i8('S').str(n.severity()).i8('V').str(n.severity()).i8('C').str(n.code()).i8('M').str(n.message()).i8(0).end();
        }
    }

    private void reportChanges() throws IOException {
        for(String name : session.drainReported()) {
            String v = session.settings().get(name.toLowerCase());
            out.begin('S').str(name).str(v == null ? "" : v).end();
        }
    }

    private static int format(short[] formats, int i) {
        if(formats == null || formats.length == 0) {
            return 0;
        }

        return formats.length == 1 ? formats[0] : formats[i];
    }

    private void rowDescription(List<Plan.OutCol> cols, short[] formats) throws IOException {
        out.begin('T').i16(cols.size());
        for(int i = 0; i < cols.size(); i++) {
            Plan.OutCol c = cols.get(i);
            Type t = c.type() == Type.UNKNOWN ? Type.TEXT : c.type();
            out.str(c.name()).i32(0).i16(0).i32(t.oid).i16(t.wireLen).i32(c.typmod()).i16(format(formats, i));
        }

        out.end();
    }

    private void dataRow(Object[] row, Type[] types, short[] formats) throws IOException {
        out.begin('D').i16(types.length);
        for(int i = 0; i < types.length; i++) {
            Object v = row[i];
            if(v == null) {
                out.i32(-1);
                continue;
            }

            if(format(formats, i) == 1) {
                out.value(Binary.encode(v, types[i]));
                continue;
            }

            text(v, types[i]);
        }

        out.end();
    }

    private void text(Object v, Type t) {
        if(v instanceof Long l && t.isInteger()) {
            out.ascii(Long.toString(l));
            return;
        }

        if(v instanceof String s) {
            out.value(s.getBytes(StandardCharsets.UTF_8));
            return;
        }

        out.value(Values.format(v, t).getBytes(StandardCharsets.UTF_8));
    }

    private void error(SqlException e) throws IOException {
        out.begin('E').i8('S').str("ERROR").i8('V').str("ERROR").i8('C').str(e.code()).i8('M').str(e.getMessage());
        if(e.detail() != null) {
            out.i8('D').str(e.detail());
        }

        out.i8(0).end();
    }

    private void copyIn(Session.Result res) throws IOException {
        out.begin('G').i8(0).i16(0).end();
        out.flush();
        SqlException failure = null;
        while(true) {
            int type = in.read();
            if(type < 0) {
                throw new EOFException();
            }

            int len = in.readInt();
            byte[] body = new byte[len - 4];
            in.readFully(body);
            if(type == 'd' && failure == null) {
                failure = feed(res.copy, body);
                continue;
            }

            if(type == 'c' || type == 'f') {
                finishCopy(res, type == 'f' ? new Reader(body).cstr() : null, failure);
                return;
            }
        }
    }

    private static SqlException feed(Session.CopyIn copy, byte[] body) {
        try {
            copy.data(body, 0, body.length);
            return null;
        } catch(SqlException e) {
            return e;
        } catch(RuntimeException e) {
            return internal(e);
        }
    }

    private void finishCopy(Session.Result res, String failMsg, SqlException failure) {
        if(failMsg != null) {
            res.copy.abort();
            throw new SqlException("57014", "COPY from stdin failed: " + failMsg);
        }

        if(failure != null) {
            res.copy.abort();
            throw failure;
        }

        long n = res.copy.finish();
        try {
            complete("COPY " + n);
        } catch(IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void parse(Reader r) throws IOException {
        String name = r.cstr();
        String sql = r.cstr();
        int n = r.i16();
        Type[] declared = new Type[n];
        for(int i = 0; i < n; i++) {
            int oid = r.i32();
            declared[i] = oid == 0 ? null : Type.byOid(oid);
        }

        Session.Prepared p = session.prepare(sql, declared);
        statements.put(name, p);
        out.begin('1').end();
    }

    private Session.Prepared statement(String name) {
        Session.Prepared p = statements.get(name);
        if(p == null) {
            throw new SqlException(SqlException.INVALID_STATEMENT, "prepared statement \"" + name + "\" does not exist");
        }

        return p;
    }

    private void bind(Reader r) throws IOException {
        String portal = r.cstr();
        Session.Prepared p = statement(r.cstr());
        short[] pf = r.shorts();
        int n = r.i16();
        session.refresh(p);
        Type[] types = p.paramTypes();
        Object[] params = new Object[n];
        for(int i = 0; i < n; i++) {
            byte[] raw = r.value();
            Type t = i < types.length ? types[i] : Type.TEXT;
            params[i] = raw == null ? null : decodeParam(raw, t, format(pf, i));
        }

        short[] rf = r.shorts();
        Portal old = portals.put(portal, new Portal(p, params, rf));
        if(old != null) {
            old.close();
        }

        out.begin('2').end();
    }

    private static Object decodeParam(byte[] raw, Type t, int fmt) {
        if(fmt == 1) {
            return Binary.decode(raw, t);
        }

        return Values.parse(new String(raw, StandardCharsets.UTF_8), t, -1);
    }

    private void describe(Reader r) throws IOException {
        char kind = (char) r.i8();
        String name = r.cstr();
        if(kind == 'S') {
            Session.Prepared p = statement(name);
            session.refresh(p);
            out.begin('t').i16(p.paramTypes().length);
            for(Type t : p.paramTypes()) {
                out.i32(t.oid);
            }

            out.end();
            describeRows(p.cols(), null);

            return;
        }

        Portal portal = portal(name);
        describeRows(portal.stmt.cols(), portal.formats);
    }

    private void describeRows(List<Plan.OutCol> cols, short[] formats) throws IOException {
        if(cols == null) {
            out.begin('n').end();
            return;
        }

        rowDescription(cols, formats);
    }

    private Portal portal(String name) {
        Portal p = portals.get(name);
        if(p == null) {
            throw new SqlException(SqlException.INVALID_CURSOR, "portal \"" + name + "\" does not exist");
        }

        return p;
    }

    private void execute(Reader r) throws IOException {
        Portal p = portal(r.cstr());
        int max = r.i32();
        if(p.result == null) {
            p.result = session.execute(p.stmt, p.params);
        }

        boolean done = send(p.result, p.formats, max, false, p.sent);
        if(done) {
            p.close();
            reportChanges();
        }
    }

    private void close(Reader r) throws IOException {
        char kind = (char) r.i8();
        String name = r.cstr();
        if(kind == 'S') {
            statements.remove(name);
        }

        if(kind == 'P') {
            Portal p = portals.remove(name);
            if(p != null) {
                p.close();
            }
        }

        out.begin('3').end();
    }

    private void sync() throws IOException {
        Portal unnamed = portals.remove("");
        if(unnamed != null) {
            unnamed.close();
        }

        if(!skipping) {
            finishImplicit();
        }

        skipping = false;
        ready();
    }

    private void finishImplicit() throws IOException {
        try {
            session.statementDone();
        } catch(SqlException e) {
            session.error();
            error(e);
        }
    }

    private static final class Reader {
        private final byte[] b;
        private int pos;

        Reader(byte[] b) {
            this.b = b;
        }

        int i8() {
            return b[pos++] & 0xFF;
        }

        int i16() {
            int v = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
            pos += 2;

            return (short) v;
        }

        int i32() {
            int v = ((b[pos] & 0xFF) << 24) | ((b[pos + 1] & 0xFF) << 16) | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            pos += 4;

            return v;
        }

        String cstr() {
            int end = pos;
            while(b[end] != 0) {
                end++;
            }

            String s = new String(b, pos, end - pos, StandardCharsets.UTF_8);
            pos = end + 1;

            return s;
        }

        short[] shorts() {
            int n = i16();
            short[] out = new short[n];
            for(int i = 0; i < n; i++) {
                out[i] = (short) i16();
            }

            return out;
        }

        byte[] value() {
            int len = i32();
            if(len < 0) {
                return null;
            }

            byte[] out = new byte[len];
            System.arraycopy(b, pos, out, 0, len);
            pos += len;

            return out;
        }
    }
}
