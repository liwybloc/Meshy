package me.lilyorb.meshy.server;

import java.util.HashSet;
import java.util.Set;
import java.util.function.LongConsumer;

public final class LightInbox {
    private static final int LIMIT = 4096;
    private Set<Long> pending;
    private boolean occupied;
    private long last;
    private boolean overflow;

    public record Batch(boolean all, Set<Long> columns) {}

    private static long key(final int x, final int z) {
        return Integer.toUnsignedLong(x) | (long) z << 32;
    }

    public static void affected(final LongConsumer invalidate, final int x, final int z) {
        invalidate.accept(key(x, z));
        invalidate.accept(key(x - 1, z));
        invalidate.accept(key(x + 1, z));
        invalidate.accept(key(x, z - 1));
        invalidate.accept(key(x, z + 1));
    }

    public synchronized void add(final long key) {
        if (overflow || occupied && last == key) return;
        if (!occupied) {
            last = key;
            occupied = true;
            return;
        }
        if (pending == null) {
            pending = new HashSet<>();
            pending.add(last);
        }
        last = key;
        if (!pending.add(key) || pending.size() <= LIMIT) return;
        pending = null;
        overflow = true;
    }

    public synchronized Batch drain() {
        if (!occupied) return null;
        final Set<Long> columns = pending == null ? Set.of(last) : pending;
        final Batch batch = new Batch(overflow, overflow ? Set.of() : columns);
        occupied = false;
        pending = null;
        overflow = false;
        return batch;
    }
}
