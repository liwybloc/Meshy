package me.lilyorb.meshy.server;

import java.util.*;

public final class RevisionLedger {
    private long next = 1;
    private final Map<Long,Long> values = new HashMap<>();
    public long observe(final long key) { return values.computeIfAbsent(key, ignored -> next++); }
    public long current(final long key) { return currentTracked(key); }
    public long currentTracked(final Long key) { return values.getOrDefault(key,0L); }
    public boolean invalidate(final long key) {
        if (!values.containsKey(key)) return false;
        values.put(key,next++);
        return true;
    }
    public void retain(final Set<Long> live) { values.keySet().retainAll(live); }
    public int size() { return values.size(); }
}
