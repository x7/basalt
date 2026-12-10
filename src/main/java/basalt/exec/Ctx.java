package basalt.exec;

import basalt.Database;
import basalt.txn.TxnManager.Snapshot;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class Ctx {
    public final Database db;
    public final Session session;
    public final Object[] params;
    public final Instant now;
    public final Snapshot snap;
    public final long own;
    final Map<Object, Object> cache = new java.util.IdentityHashMap<>();
    final java.util.ArrayList<Object[]> outer = new java.util.ArrayList<>();

    public Ctx(Database db, Session session, Object[] params, Instant now, Snapshot snap, long own) {
        this.db = db;
        this.session = session;
        this.params = params;
        this.now = now;
        this.snap = snap;
        this.own = own;
    }

    public boolean visible(long xmin, long xmax) {
        return snap.visible(xmin, xmax, own);
    }
}
