package me.lilyorb.meshy.server;

import java.util.*;

/** Server-thread generation numbers. Never allocate entries for unseen lighting updates. */
public final class RevisionLedger {
    private long next = 1;
    private final Map<Long,Long> values = new HashMap<>();
    public long observe(long key) { return values.computeIfAbsent(key, unused -> next++); }
    public long current(long key) { return values.getOrDefault(key,0L); }
    public void invalidate(long key) { if (values.containsKey(key)) values.put(key,next++); }
    public void retain(Set<Long> live) { values.keySet().retainAll(live); }
    public int size() { return values.size(); }
}
