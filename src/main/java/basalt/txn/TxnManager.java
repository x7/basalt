package basalt.txn;

import basalt.SqlException;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

public final class TxnManager {
    public enum Status { COMMITTED, ABORTED, IN_PROGRESS }

    private final TreeMap<Long, Integer> lows = new TreeMap<>();
    private final ConcurrentHashMap<Long, CountDownLatch> running = new ConcurrentHashMap<>();
    private final Map<Long, Long> waitsFor = new HashMap<>();
    private volatile long nextXid;
    private volatile long[] active = new long[0];
    private volatile long[] aborted;
    private volatile long horizon;
    private long lastCommitLsn;

    public TxnManager(long nextXid, long[] aborted) {
        this.nextXid = Math.max(1, nextXid);
        long[] a = aborted.clone();
        Arrays.sort(a);
        this.aborted = a;
        this.horizon = this.nextXid;
    }

    public record Snapshot(long xmax, long[] active, long[] aborted, long commitLsn) {
        public boolean committed(long xid) {
            if(xid >= xmax) {
                return false;
            }

            if(active.length > 0 && Arrays.binarySearch(active, xid) >= 0) {
                return false;
            }

            return aborted.length == 0 || Arrays.binarySearch(aborted, xid) < 0;
        }

        public boolean visible(long xmin, long xmaxT, long own) {
            if(xmin == own) {
                return xmaxT != own;
            }

            if(!committed(xmin)) {
                return false;
            }

            if(xmaxT == 0) {
                return true;
            }

            if(xmaxT == own) {
                return false;
            }

            return !committed(xmaxT);
        }

        long low() {
            return active.length > 0 ? active[0] : xmax;
        }
    }

    public synchronized Snapshot snapshot() {
        Snapshot s = new Snapshot(nextXid, active, aborted, lastCommitLsn);
        lows.merge(s.low(), 1, Integer::sum);

        return s;
    }

    public synchronized void release(Snapshot s) {
        if(s == null) {
            return;
        }

        Integer n = lows.get(s.low());
        if(n == null) {
            return;
        }

        if(n == 1) {
            lows.remove(s.low());
        }

        if(n > 1) {
            lows.put(s.low(), n - 1);
        }

        updateHorizon();
    }

    private void updateHorizon() {
        long h = active.length > 0 ? active[0] : nextXid;
        if(!lows.isEmpty()) {
            h = Math.min(h, lows.firstKey());
        }

        horizon = Math.max(horizon, h);
    }

    public Status status(long xid) {
        long[] act = active;
        if(act.length > 0 && Arrays.binarySearch(act, xid) >= 0) {
            return Status.IN_PROGRESS;
        }

        if(xid >= nextXid) {
            return Status.IN_PROGRESS;
        }

        long[] ab = aborted;
        if(ab.length > 0 && Arrays.binarySearch(ab, xid) >= 0) {
            return Status.ABORTED;
        }

        return Status.COMMITTED;
    }

    public boolean deadToAll(long xmin, long xmax) {
        long[] ab = aborted;
        if(ab.length > 0 && Arrays.binarySearch(ab, xmin) >= 0) {
            return true;
        }

        return xmax != 0 && xmax < horizon && (ab.length == 0 || Arrays.binarySearch(ab, xmax) < 0);
    }

    public long horizon() {
        return horizon;
    }

    public long nextXid() {
        return nextXid;
    }

    public long[] aborted() {
        return aborted.clone();
    }

    public long[] activeXids() {
        return active.clone();
    }

    public synchronized long begin() {
        long xid = nextXid;
        running.put(xid, new CountDownLatch(1));
        long[] a = Arrays.copyOf(active, active.length + 1);
        a[a.length - 1] = xid;
        active = a;
        nextXid = xid + 1;

        return xid;
    }

    private static long[] without(long[] arr, long x) {
        int i = Arrays.binarySearch(arr, x);
        if(i < 0) {
            return arr;
        }

        long[] out = new long[arr.length - 1];
        System.arraycopy(arr, 0, out, 0, i);
        System.arraycopy(arr, i + 1, out, i, arr.length - i - 1);

        return out;
    }

    public void commit(long xid, long lsn) {
        synchronized(this) {
            active = without(active, xid);
            lastCommitLsn = Math.max(lastCommitLsn, lsn);
            updateHorizon();
        }

        wake(xid);
    }

    public void abort(long xid) {
        synchronized(this) {
            long[] a = Arrays.copyOf(aborted, aborted.length + 1);
            a[a.length - 1] = xid;
            Arrays.sort(a);
            aborted = a;
            active = without(active, xid);
            updateHorizon();
        }

        wake(xid);
    }

    private void wake(long xid) {
        CountDownLatch l = running.remove(xid);
        if(l != null) {
            l.countDown();
        }
    }

    public void await(long me, long other) {
        CountDownLatch latch = running.get(other);
        if(latch == null) {
            return;
        }

        synchronized(this) {
            waitsFor.put(me, other);
            checkDeadlock(me);
        }

        try {
            latch.await();
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException("57014", "canceling statement due to user request");
        } finally {
            synchronized(this) {
                waitsFor.remove(me);
            }
        }
    }

    private void checkDeadlock(long me) {
        Long cur = waitsFor.get(me);
        int guard = 0;
        while(cur != null && guard++ < 10_000) {
            if(cur == me) {
                waitsFor.remove(me);
                throw new SqlException("40P01", "deadlock detected");
            }

            cur = waitsFor.get(cur);
        }
    }
}
