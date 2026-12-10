package basalt.txn;

import basalt.SqlException;

import java.util.HashSet;
import java.util.Set;

public final class TxnLock {
    private final Set<Long> sharers = new HashSet<>();
    private long owner;
    private int exclusiveWaiters;

    public synchronized void shared(long xid) {
        if(owner == xid || sharers.contains(xid)) {
            return;
        }

        while(owner != 0 || exclusiveWaiters > 0) {
            pause();
        }

        sharers.add(xid);
    }

    public synchronized void exclusive(long xid) {
        if(owner == xid) {
            return;
        }

        exclusiveWaiters++;
        try {
            while(owner != 0 || othersSharing(xid)) {
                checkUpgrade(xid);
                pause();
            }

            owner = xid;
        } finally {
            exclusiveWaiters--;
            notifyAll();
        }
    }

    private void checkUpgrade(long xid) {
        if(sharers.contains(xid) && exclusiveWaiters > 1) {
            throw new SqlException("40P01", "deadlock detected");
        }
    }

    private boolean othersSharing(long xid) {
        int n = sharers.size();
        if(sharers.contains(xid)) {
            n--;
        }

        return n > 0;
    }

    private void pause() {
        try {
            wait();
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException("57014", "canceling statement due to user request");
        }
    }

    public synchronized void release(long xid) {
        sharers.remove(xid);
        if(owner == xid) {
            owner = 0;
        }

        notifyAll();
    }
}
