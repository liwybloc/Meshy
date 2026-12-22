package me.lilyorb.meshy.server.diagnostics;

import me.lilyorb.meshy.util.network.MeshBatch;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import me.lilyorb.meshy.server.diagnostics.PacketMeter.Size;
import me.lilyorb.meshy.server.diagnostics.TerrainSample.Kind;

final class TerrainSources {
    private static final SectionSnapshot OMITTED = SectionSnapshot.air(new int[]{0});
    private static final long CAPACITY = 16 << 20;
    private final ArrayDeque<Entry> recent = new ArrayDeque<>();
    private long held;

    private record Entry(WeakReference<CompletableFuture<?>> job, Source source) { }

    record Source(int minimumY, SectionSnapshot[] snapshots, long bytes) {
        void submit(final TerrainWriter writer, final Kind kind, final List<MeshBatch> batches,
                    final Size mesh, final Size lighting, final Size vanilla) {
            final List<MeshBatch> owned = List.copyOf(batches);
            final Source selected = select(owned);
            long cost = selected.bytes();
            for (final var batch : owned) {
                for (final var part : batch.pieces()) {
                    cost += 512L + 80L * (part.quads().size() + part.models().size())
                            + (part.mixedBiomes() ? 32768 : 0) + (part.seed() == null ? 0 : 65536);
                }
            }
            writer.submit(cost, () -> TerrainSample.of(kind, selected.minimumY(), selected.sanitized(), owned, mesh, lighting, vanilla));
        }

        private Source select(final List<MeshBatch> batches) {
            if (batches.get(0).base() == -1) return this;
            final SectionSnapshot[] subset = new SectionSnapshot[snapshots.length];
            java.util.Arrays.fill(subset, OMITTED);
            for (final MeshBatch batch : batches) {
                for (final var part : batch.pieces()) {
                    final int index = part.sectionY() - minimumY;
                    if (index >= 0 && index < subset.length) subset[index] = snapshots[index];
                }
            }
            return new Source(minimumY, subset, TerrainArchive.estimate(subset));
        }

        private SectionSnapshot[] sanitized() {
            final SectionSnapshot[] copy = snapshots.clone();
            for (int i = 0; i < copy.length; i++) {
                final var s = copy[i];
                if (s.halo().length == 0) continue;
                final int[] halo = s.halo().clone();
                for (int j = 0; j < halo.length; j++) {
                    if (halo[j] == 0) continue;
                    final int x = j % 18, y = j / 324, z = j / 18 % 18;
                    if (x == 0 || x == 17 || y == 0 || y == 17 || z == 0 || z == 17
                            || halo[j - 1] != 0 && halo[j + 1] != 0 && halo[j - 18] != 0 && halo[j + 18] != 0
                            && halo[j - 324] != 0 && halo[j + 324] != 0) halo[j] = 1;
                }
                copy[i] = SectionSnapshot.captured(halo, s.lightHalo(), s.biomeIds(), s.models(), s.fallback());
            }
            return copy;
        }
    }

    void add(final CompletableFuture<?> job, final int minimumY, final SectionSnapshot[] snapshots) {
        if (job == null || job.isCompletedExceptionally()) return;
        final long bytes = TerrainArchive.estimate(snapshots);
        if (bytes > CAPACITY) return;
        if (recent.size() >= 32 || held + bytes > CAPACITY) prune();
        while (recent.size() >= 32 || held + bytes > CAPACITY) held -= recent.removeFirst().source().bytes();
        held += bytes;
        recent.addLast(new Entry(new WeakReference<>(job), new Source(minimumY, snapshots, bytes)));
    }

    void prune() {
        if (recent.isEmpty()) return;
        final var iterator = recent.iterator();
        while (iterator.hasNext()) {
            final Entry entry = iterator.next();
            final var job = entry.job().get();
            if (job != null && !job.isCompletedExceptionally()) continue;
            held -= entry.source().bytes();
            iterator.remove();
        }
    }

    boolean update(final TerrainWriter writer, final CompletableFuture<?> job, final List<MeshBatch> batches,
                   final Size mesh, final boolean handoff) {
        final Source source = find(job);
        if (source == null) return false;
        source.submit(writer, handoff ? TerrainSample.Kind.HANDOFF : TerrainSample.Kind.REFRESH,
                batches, mesh, PacketMeter.Size.ZERO, PacketMeter.Size.ZERO);
        return true;
    }

    Source find(final CompletableFuture<?> job) {
        if (job == null) return null;
        for (final Entry entry : recent) if (entry.job().refersTo(job)) return entry.source();
        return null;
    }
}
