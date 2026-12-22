package me.lilyorb.meshy.server;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class RevisionLedger {
    private static final class Entry {
        private long revision;
        private boolean dirty;

        private Entry(final long revision) {
            this.revision = revision;
        }
    }

    private long next = 1;
    private long changes;
    private final Map<Long, Entry> values = new HashMap<>();

    public long observe(final long key) {
        final Entry entry = values.computeIfAbsent(key, ignored -> new Entry(next++));
        entry.dirty = false;
        return entry.revision;
    }

    public long current(final long key) { return currentTracked(key); }

    public long currentTracked(final Long key) {
        final Entry entry = values.get(key);
        return entry == null ? 0 : entry.revision;
    }

    public boolean invalidate(final long key) {
        final Entry entry = values.get(key);
        if (entry == null || entry.dirty) return false;
        entry.dirty = true;
        entry.revision = next++;
        changes++;
        return true;
    }

    public long changes() { return changes; }
    public void retain(final Set<Long> live) { values.keySet().retainAll(live); }
    public Set<Long> keys() { return Set.copyOf(values.keySet()); }
    public int size() { return values.size(); }
}
