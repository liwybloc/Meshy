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
    private static final long CAPACITY = 16 << 20;
    private final ArrayDeque<Entry> recent = new ArrayDeque<>();
    private long held;

    private record Entry(WeakReference<CompletableFuture<?>> job, Source source) { }

    record Source(int minimumY, SectionSnapshot[] snapshots, long bytes) {
        void submit(final TerrainWriter writer, final Kind kind, final List<MeshBatch> batches,
                    final Size mesh, final Size lighting, final Size vanilla) {
            final List<MeshBatch> owned = List.copyOf(batches);
            long cost = bytes;
            for (final var batch : owned) {
                for (final var part : batch.pieces()) {
                    cost += 512L + 80L * (part.quads().size() + part.models().size())
                            + (part.mixedBiomes() ? 32768 : 0) + (part.seed() == null ? 0 : 65536);
                }
            }
            writer.submit(cost, () -> TerrainSample.of(kind, minimumY, sanitized(), owned, mesh, lighting, vanilla));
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
        final long bytes = TerrainArchive.estimate(snapshots);
        if (bytes > CAPACITY) return;
        while (recent.size() >= 32 || held + bytes > CAPACITY) held -= recent.removeFirst().source().bytes();
        held += bytes;
        recent.addLast(new Entry(new WeakReference<>(job), new Source(minimumY, snapshots, bytes)));
    }

    Source find(final CompletableFuture<?> job) {
        if (job == null) return null;
        for (final Entry entry : recent) if (entry.job().refersTo(job)) return entry.source();
        return null;
    }
}
