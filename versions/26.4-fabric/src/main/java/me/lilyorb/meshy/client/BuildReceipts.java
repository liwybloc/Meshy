package me.lilyorb.meshy.client;

import java.util.*;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import net.minecraft.world.level.ChunkPos;

public final class BuildReceipts {
    private final Map<ChunkPos, Pending> pending = new HashMap<>();
    private final Set<ChunkPos> ready = new LinkedHashSet<>();

    private static final class Pending {
        private final long revision, ticket;
        private final int minY;
        private final long all;
        private long remaining;
        private int scheduledTicks = -1;

        private Pending(final long revision, final long ticket, final int minY, final int count) {
            if (count < 1 || count > MeshPayload.MAX_SECTIONS || revision < 0 || ticket <= 0
                    || (long) minY + count - 1 > Integer.MAX_VALUE)
                throw new IllegalArgumentException("Invalid build receipt");
            this.revision = revision;
            this.ticket = ticket;
            this.minY = minY;
            all = -1L >>> (64 - count);
            remaining = all;
        }
    }

    public void begin(final ChunkPos pos, final long revision, final long ticket, final int minY, final int count) {
        pending.put(pos, new Pending(revision, ticket, minY, count));
        ready.remove(pos);
    }

    public void built(final ChunkPos pos, final int y, final long revision) {
        final Pending state = pending.get(pos);
        if (state == null || state.revision != revision || state.remaining == 0) return;
        final long offset = (long) y - state.minY;
        if (offset < 0 || offset >= 64) return;
        state.remaining &= ~(1L << offset);
        if (state.remaining == 0) ready.add(pos);
    }

    public void scheduled(final ChunkPos pos, final long revision) {
        final Pending state = pending.get(pos);
        if (state != null && state.revision == revision && state.scheduledTicks < 0) state.scheduledTicks = 0;
    }

    public void tick() {
        if (pending.isEmpty()) return;
        for (final var entry : pending.entrySet()) {
            final Pending state = entry.getValue();
            if (state.scheduledTicks < 0 || state.remaining == 0) continue;
            if (++state.scheduledTicks < 40) continue;
            state.remaining = 0;
            ready.add(entry.getKey());
        }
    }

    public int size() { return pending.size(); }

    public boolean hasReady() { return !ready.isEmpty(); }

    public void flush(final java.util.function.Consumer<MeshReadyPayload> send) {
        for (final var it = ready.iterator(); it.hasNext();) {
            final ChunkPos pos = it.next();
            final Pending state = pending.get(pos);
            send.accept(new MeshReadyPayload(pos.x(), pos.z(), state.revision, state.ticket));
            it.remove();
            pending.remove(pos);
        }
    }

    public void remove(final ChunkPos pos) {
        pending.remove(pos);
        ready.remove(pos);
    }

    public void clear() {
        pending.clear();
        ready.clear();
    }

    public void resetUploads() {
        ready.clear();
        for (final Pending state : pending.values()) {
            state.remaining = state.all;
            state.scheduledTicks = -1;
        }
    }
}
