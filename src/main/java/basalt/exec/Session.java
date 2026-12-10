package basalt.exec;

import basalt.Database;
import basalt.SqlException;
import basalt.catalog.Catalog;
import basalt.sql.Ast;
import basalt.sql.Parser;
import basalt.txn.TxnManager.Snapshot;
import basalt.types.Type;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class Session {
    private static final AtomicInteger PIDS = new AtomicInteger(1000);
    static final SystemViews SYSTEM = new SystemViews();

    public static final class Prepared {
        final String sql;
        final Ast.Stmt stmt;
        final Type[] declared;
        Type[] paramTypes;
        List<Plan.OutCol> cols;
        Object bound;
        Catalog boundTo;

        Prepared(String sql, Ast.Stmt stmt, Type[] declared) {
            this.sql = sql;
            this.stmt = stmt;
            this.declared = declared;
        }

        public Type[] paramTypes() {
            return paramTypes;
        }

        public List<Plan.OutCol> cols() {
            return cols;
        }

        public boolean empty() {
            return stmt == null;
        }

        public boolean isCopy() {
            return stmt instanceof Ast.Copy;
        }
    }

    public interface CopyIn {
        void data(byte[] buf, int off, int len);

        long finish();

        void abort();
    }

    public static final class Result {
        public final List<Plan.OutCol> cols;
        public final Plan.RowIter rows;
        public final String tag;
        public final boolean countTag;
        public final CopyIn copy;
        private final Runnable onClose;
        private boolean closed;

        Result(List<Plan.OutCol> cols, Plan.RowIter rows, String tag, boolean countTag, CopyIn copy, Runnable onClose) {
            this.cols = cols;
            this.rows = rows;
            this.tag = tag;
            this.countTag = countTag;
            this.copy = copy;
            this.onClose = onClose;
        }

        static Result command(String tag) {
            return new Result(null, null, tag, false, null, null);
        }

        public void close() {
            if(closed) {
                return;
            }

            closed = true;
            if(rows != null) {
                rows.close();
            }

            if(onClose != null) {
                onClose.run();
            }
        }
    }

    final Database db;
    private final String user;
    private final String database;
    private final int pid = PIDS.incrementAndGet();
    private final Map<String, String> settings = new LinkedHashMap<>();
    private final List<String> reported = new ArrayList<>();
    private final List<Notice> notices = new ArrayList<>();

    public record Notice(String severity, String code, String message) {
    }

    private long xid;
    private Snapshot txnSnap;
    private boolean inTxn;
    private boolean explicit;
    private boolean failed;
    private boolean repeatable;

    boolean repeatable() {
        return repeatable;
    }

    private Catalog pending;
    private Instant txnStart;

    public Session(Database db, String user, String database) {
        this.db = db;
        this.user = user;
        this.database = database;
        Settings.defaults(settings, user);
    }

    public String user() {
        return user;
    }

    public String database() {
        return database;
    }

    public int pid() {
        return pid;
    }

    public Map<String, String> settings() {
        return settings;
    }

    public char status() {
        if(!inTxn || !explicit) {
            return 'I';
        }

        return failed ? 'E' : 'T';
    }

    public List<String> drainReported() {
        List<String> out = new ArrayList<>(reported);
        reported.clear();

        return out;
    }

    public List<Notice> drainNotices() {
        List<Notice> out = new ArrayList<>(notices);
        notices.clear();

        return out;
    }

    Catalog catalog() {
        return pending != null ? pending : db.catalog();
    }

    String set(String name, String value) {
        Settings.set(settings, reported, name, value);

        return value;
    }

    long currentXid() {
        ensureXid();

        return xid;
    }

    public List<Prepared> parse(String sql) {
        List<Prepared> out = new ArrayList<>();
        for(Ast.Stmt st : Parser.parse(sql)) {
            out.add(new Prepared(sql, st, null));
        }

        return out;
    }

    public Prepared prepare(String sql, Type[] declared) {
        List<Ast.Stmt> stmts = Parser.parse(sql);
        if(stmts.size() > 1) {
            throw SqlException.syntax("cannot insert multiple commands into a prepared statement");
        }

        Prepared p = new Prepared(sql, stmts.isEmpty() ? null : stmts.get(0), declared);
        bind(p);

        return p;
    }

    private void bind(Prepared p) {
        Binder.Params params = new Binder.Params(p.declared);
        Binder b = new Binder(catalog(), params, null, SYSTEM);
        p.boundTo = catalog();
        p.cols = null;
        p.bound = null;
        Ast.Stmt st = p.stmt instanceof Ast.Explain e ? e.stmt() : p.stmt;
        switch(st) {
            case Ast.Query q -> p.bound = b.query(q);
            case Ast.Insert ins -> p.bound = new Dml.Insert(ins, b);
            case Ast.Update u -> p.bound = new Dml.Update(u, b);
            case Ast.Delete d -> p.bound = new Dml.Delete(d, b);
            case null, default -> {
            }
        }

        p.paramTypes = params.finish();
        p.cols = describe(p);
    }

    private List<Plan.OutCol> describe(Prepared p) {
        if(p.stmt instanceof Ast.Explain) {
            return List.of(new Plan.OutCol("QUERY PLAN", Type.TEXT, -1));
        }

        if(p.stmt instanceof Ast.Show s) {
            return Settings.showCols(s.name());
        }

        return switch(p.bound) {
            case Plan plan -> plan.cols();
            case Dml.Insert i -> i.returning == null ? null : i.returning.cols();
            case Dml.Update u -> u.returning == null ? null : u.returning.cols();
            case Dml.Delete d -> d.returning == null ? null : d.returning.cols();
            case null, default -> null;
        };
    }

    public void refresh(Prepared p) {
        if(p.bound != null && p.boundTo != catalog()) {
            bind(p);
        }
    }

    public Result execute(Prepared p, Object[] params) {
        Ast.Stmt st = p.stmt;
        if(st == null) {
            return Result.command("");
        }

        if(failed && !(st instanceof Ast.Commit) && !(st instanceof Ast.Rollback)) {
            throw new SqlException(SqlException.FAILED_TXN, "current transaction is aborted, commands ignored until end of transaction block");
        }

        Result control = txnControl(st);
        if(control != null) {
            return control;
        }

        if(!inTxn) {
            begin(false, null);
        }

        lockFor(st instanceof Ast.Explain e ? e.stmt() : st);
        if(p.boundTo == null || (p.bound != null && p.boundTo != catalog()) || (p.bound == null && needsBinding(st))) {
            bind(p);
        }

        return run(p, st, params);
    }

    private void lockFor(Ast.Stmt st) {
        boolean dml = st instanceof Ast.Insert || st instanceof Ast.Update || st instanceof Ast.Delete || st instanceof Ast.Copy;
        if(dml) {
            ensureXid();
            db.catalogLock().shared(xid);

            return;
        }

        boolean passive = st instanceof Ast.Query || st instanceof Ast.SetVar || st instanceof Ast.Show || st instanceof Ast.Noop || st instanceof Ast.Explain || st instanceof Ast.Vacuum;
        if(!passive) {
            ensureXid();
            db.catalogLock().exclusive(xid);
        }
    }

    private static boolean needsBinding(Ast.Stmt st) {
        return st instanceof Ast.Query || st instanceof Ast.Insert || st instanceof Ast.Update || st instanceof Ast.Delete;
    }

    private Result run(Prepared p, Ast.Stmt st, Object[] params) {
        return switch(st) {
            case Ast.Query q -> query((Plan) p.bound, params);
            case Ast.Insert i -> dml(p, params, "INSERT 0");
            case Ast.Update u -> dml(p, params, "UPDATE");
            case Ast.Delete d -> dml(p, params, "DELETE");
            case Ast.Explain e -> explain(p, e, params);
            case Ast.SetVar v -> setVar(v);
            case Ast.Show s -> show(s);
            case Ast.Noop n -> Result.command(n.tag());
            case Ast.Copy c -> copy(c);
            case Ast.Vacuum v -> vacuum(v);
            default -> ddl(st);
        };
    }

    private Result vacuum(Ast.Vacuum v) {
        if(explicit) {
            throw new SqlException(SqlException.ACTIVE_TXN, "VACUUM cannot run inside a transaction block");
        }

        Catalog cat = catalog();
        List<Catalog.Table> tables = new ArrayList<>(cat.tables());
        if(!v.tables().isEmpty()) {
            tables = v.tables().stream().map(cat::table).toList();
        }

        tables.forEach(t -> db.vacuum(t.id()));

        return Result.command("VACUUM");
    }

    private Result txnControl(Ast.Stmt st) {
        if(st instanceof Ast.Begin b) {
            if(inTxn && explicit) {
                notices.add(new Notice("WARNING", "25001", "there is already a transaction in progress"));
                return Result.command("BEGIN");
            }

            if(!inTxn) {
                begin(true, b.isolation());
                return Result.command("BEGIN");
            }

            explicit = true;
            applyIsolation(b.isolation());

            return Result.command("BEGIN");
        }

        if(st instanceof Ast.Commit) {
            if(!explicit) {
                notices.add(new Notice("WARNING", "25P01", "there is no transaction in progress"));
            }

            boolean wasFailed = failed;
            end(!failed);

            return Result.command(wasFailed ? "ROLLBACK" : "COMMIT");
        }

        if(st instanceof Ast.Rollback) {
            if(!explicit) {
                notices.add(new Notice("WARNING", "25P01", "there is no transaction in progress"));
            }

            end(false);
            return Result.command("ROLLBACK");
        }

        return null;
    }

    private void begin(boolean isExplicit, String isolation) {
        inTxn = true;
        explicit = isExplicit;
        failed = false;
        txnStart = Instant.now();
        repeatable = false;
        applyIsolation(isolation == null ? settings.get("default_transaction_isolation") : isolation);
    }

    private void applyIsolation(String iso) {
        if(iso == null) {
            return;
        }

        String v = iso.toLowerCase(Locale.ROOT);
        repeatable = v.contains("repeatable") || v.contains("serializable");
    }

    private void ensureXid() {
        if(xid != 0) {
            return;
        }

        xid = db.txns().begin();
    }

    private void end(boolean commit) {
        try {
            if(xid != 0 && commit) {
                db.commit(xid, pending, !"off".equals(settings.get("synchronous_commit")));
            }

            if(xid != 0 && !commit) {
                db.abort(xid);
            }
        } finally {
            db.txns().release(txnSnap);
            xid = 0;
            txnSnap = null;
            pending = null;
            inTxn = false;
            explicit = false;
            failed = false;
            repeatable = false;
        }
    }

    public void statementDone() {
        if(inTxn && !explicit) {
            end(true);
        }
    }

    public void error() {
        if(!inTxn) {
            return;
        }

        if(!explicit) {
            end(false);
            return;
        }

        if(xid != 0) {
            db.abort(xid);
            xid = 0;
            pending = null;
        }

        failed = true;
    }

    public void close() {
        if(inTxn) {
            end(false);
        }
    }

    private Snapshot snapshot() {
        if(repeatable && txnSnap != null) {
            return txnSnap;
        }

        Snapshot s = db.txns().snapshot();
        db.waitFlushed(s.commitLsn());
        if(repeatable) {
            txnSnap = s;
        }

        return s;
    }

    private void releaseStatement(Snapshot s) {
        if(s != txnSnap) {
            db.txns().release(s);
        }
    }

    Ctx context(Object[] params, boolean write) {
        if(write) {
            ensureXid();
        }

        return new Ctx(db, this, params, txnStart, snapshot(), xid);
    }

    private Result query(Plan plan, Object[] params) {
        Ctx ctx = context(params, false);
        Plan.RowIter it;
        try {
            it = plan.open(ctx);
        } catch(RuntimeException e) {
            releaseStatement(ctx.snap);
            throw e;
        }

        return new Result(plan.cols(), it, "SELECT", true, null, () -> releaseStatement(ctx.snap));
    }

    private Result dml(Prepared p, Object[] params, String tag) {
        Ctx ctx = context(params, true);
        try {
            Dml.Outcome o = switch(p.bound) {
                case Dml.Insert i -> i.run(ctx);
                case Dml.Update u -> u.run(ctx, repeatable);
                case Dml.Delete d -> d.run(ctx, repeatable);
                default -> throw new IllegalStateException();
            };
            if(o.rows() == null) {
                return Result.command(tag + " " + o.count());
            }

            return new Result(p.cols, Plan.of(o.rows()), tag, true, null, null);
        } finally {
            releaseStatement(ctx.snap);
        }
    }

    private Result explain(Prepared p, Ast.Explain e, Object[] params) {
        List<String> lines = new ArrayList<>();
        Plan plan = switch(p.bound) {
            case Plan q -> q;
            case Dml.Update u -> header(lines, "Update on " + u.table.name(), u.scan);
            case Dml.Delete d -> header(lines, "Delete on " + d.table.name(), d.scan);
            case Dml.Insert i -> header(lines, "Insert on " + i.table.name(), i.query);
            case null, default -> throw SqlException.unsupported("EXPLAIN for this statement");
        };
        if(plan != null) {
            plan.explain(lines, lines.isEmpty() ? 0 : 1);
        }

        if(e.analyze() && p.bound instanceof Plan q) {
            analyze(q, params, lines);
        }

        List<Object[]> rows = lines.stream().map(l -> new Object[] { l }).toList();

        return new Result(p.cols, Plan.of(rows), "EXPLAIN", false, null, null);
    }

    private static Plan header(List<String> lines, String label, Plan child) {
        lines.add(label);

        return child;
    }

    private void analyze(Plan q, Object[] params, List<String> lines) {
        Ctx ctx = context(params, false);
        long t0 = System.nanoTime();
        try {
            int n = q.collect(ctx).size();
            double ms = (System.nanoTime() - t0) / 1e6;
            lines.add("Rows: " + n);
            lines.add(String.format(Locale.ROOT, "Execution Time: %.3f ms", ms));
        } finally {
            releaseStatement(ctx.snap);
        }
    }

    private Result setVar(Ast.SetVar v) {
        if(v.name().equals("transaction_isolation")) {
            applyIsolation(v.value());
            return Result.command("SET");
        }

        if(v.value() == null) {
            Settings.reset(settings, reported, v.name(), user);
            return Result.command("RESET");
        }

        set(v.name(), v.value());

        return Result.command("SET");
    }

    private Result show(Ast.Show s) {
        if(s.name().equals("transaction_isolation")) {
            String iso = repeatable ? "repeatable read" : "read committed";
            return new Result(Settings.showCols(s.name()), Plan.of(List.<Object[]>of(new Object[] { iso })), "SHOW", false, null, null);
        }

        List<Object[]> rows = Settings.show(settings, s.name());

        return new Result(Settings.showCols(s.name()), Plan.of(rows), "SHOW", false, null, null);
    }

    private Result ddl(Ast.Stmt st) {
        Ctx ctx = context(new Object[0], true);
        try {
            Ddl ddl = new Ddl(ctx, catalog());
            String tag = ddl.run(st);
            notices.addAll(ddl.notices());
            if(ddl.changed()) {
                pending = ddl.result().withNextId(db.nextOid());
                db.logCatalog(xid, pending);
            }

            return Result.command(tag);
        } finally {
            releaseStatement(ctx.snap);
        }
    }

    private Result copy(Ast.Copy c) {
        Ctx ctx = context(new Object[0], true);
        try {
            CopyIn in = new Copy(ctx, catalog().table(c.table()), c);

            return new Result(null, null, "COPY", false, in, () -> releaseStatement(ctx.snap));
        } catch(RuntimeException e) {
            releaseStatement(ctx.snap);
            throw e;
        }
    }
}
