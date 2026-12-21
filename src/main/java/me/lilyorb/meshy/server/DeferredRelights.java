package me.lilyorb.meshy.server;

import java.util.HashSet;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

public final class DeferredRelights<L> {
    private final L level;
    private final Set<Long> positions = new HashSet<>();

    public DeferredRelights(final L level) { this.level = level; }

    public boolean belongsTo(final L current) { return level == current; }

    public void add(final long key) { positions.add(key); }

    public void drain(final L current, final LongPredicate stillRemote, final LongConsumer send) {
        if (belongsTo(current)) {
            for (final long key : positions) if (stillRemote.test(key)) send.accept(key);
        }
        positions.clear();
    }
}
