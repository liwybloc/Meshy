package me.lilyorb.meshy.server.diagnostics;

import java.util.Locale;
import me.lilyorb.meshy.server.diagnostics.PacketMeter.Size;

final class BandwidthStats {
    enum Extra { REFRESH, HANDOFF, FULL, LIGHT, CONTROL }

    private final long start;
    private long fullCount;
    private long meshCount;
    private long batchCount;
    private Size full = Size.ZERO;
    private Size mesh = Size.ZERO;
    private Size light = Size.ZERO;
    private Size replaced = Size.ZERO;
    private Size extra = Size.ZERO;
    private final long[] breakdown = new long[Extra.values().length];
    private long failures;
    private long wins, losses, ties, excess, largestExcess;
    private long fragments, fragmentedBytes;
    private long surfaceSections, surfaceColumns, surfaceBytes, surfaceVanilla;
    private long quads, models, mixedBiomes;

    void geometry(final java.util.List<me.lilyorb.meshy.network.MeshBatchPayload> batches,
                  final Size encoded, final Size lighting, final Size baseline) {
        int surfaces = 0;
        for (final var batch : batches) {
            surfaces += batch.surfaceSections();
            for (final var piece : batch.pieces()) {
                quads += piece.quads().size();
                models += piece.models().size();
                if (piece.mixedBiomes()) mixedBiomes++;
            }
        }
        if (surfaces == 0) return;
        surfaceSections += surfaces;
        surfaceColumns++;
        surfaceBytes += encoded.framed() + lighting.framed();
        surfaceVanilla += baseline.framed();
    }

    BandwidthStats(final long now) {
        start = now;
    }

    void full(final Size packet) {
        fullCount++;
        full = full.plus(packet);
    }

    void mesh(final Size batches, final int count, final Size lighting, final Size baseline) {
        meshCount++;
        final long remote = batches.framed() + lighting.framed();
        final long difference = remote - baseline.framed();
        if (difference > 0) {
            losses++;
            excess += difference;
            largestExcess = Math.max(largestExcess,difference);
        } else if (difference < 0) wins++;
        else ties++;
        if (count > 1) {
            fragments++;
            fragmentedBytes += remote;
        }
        batchCount += count;
        mesh = mesh.plus(batches);
        light = light.plus(lighting);
        replaced = replaced.plus(baseline);
    }

    void extra(final Extra kind, final Size packet) {
        extra = extra.plus(packet);
        breakdown[kind.ordinal()] += packet.framed();
    }

    void failed() { failures++; }

    Size initial() { return full.plus(mesh).plus(light); }
    Size baseline() { return full.plus(replaced); }
    Size total() { return initial().plus(extra); }

    boolean empty() {
        return fullCount == 0 && meshCount == 0 && extra.framed() == 0 && failures == 0;
    }

    String summary(final long now, final int threshold) {
        final double seconds = Math.max(0.001, (now - start) / 1e9);
        final Size sent = initial();
        final Size vanilla = baseline();
        final long saved = vanilla.framed() - sent.framed();
        final String comparison = vanilla.framed() == 0 ? "no initial deliveries"
                : String.format(Locale.ROOT, "%,d B %s (%.2f%%)", Math.abs(saved),
                        saved < 0 ? "more" : "saved", Math.abs(saved * 100.0 / vanilla.framed()));
        return String.format(Locale.ROOT,
                "Meshy server estimate over %.1f s, compression %s%s%n"
                        + "Initial delivery · %,d full + %,d remote (%,d batches) · %,d B hybrid vs %,d B all full · %s%n"
                        + "Framed · full %,d B, meshes %,d B, lighting %,d B · before framing and compression %,d vs %,d B%n"
                        + "Paired remote · %,d B including light vs %,d B replaced · mean %.1f vs %.1f B%n"
                        + "Smaller %,d · equal %,d · larger %,d (%,d B excess, peak %,d B) · split columns %,d (%,d B)%n"
                        + "Surface mode · %,d sections in %,d columns · %,d B including light vs %,d B replaced%n"
                        + "All remote · %,d quads, %,d models, %,d mixed biome sections · raw mesh %,d B, light %,d B%n"
                        + "Additional traffic · %,d B (refresh %,d, handoff %,d, full %,d, light %,d, control %,d)%n"
                        + "Tracked total · %,d B · %.2f KiB/s · initial %.2f vs %.2f KiB/s all full",
                seconds, threshold < 0 ? "off" : "threshold " + threshold + " B",
                failures == 0 ? "" : " · INCOMPLETE, skipped events " + failures,
                fullCount, meshCount, batchCount, sent.framed(), vanilla.framed(), comparison,
                full.framed(), mesh.framed(), light.framed(), sent.raw(), vanilla.raw(),
                mesh.framed() + light.framed(), replaced.framed(),
                (mesh.framed()+light.framed()) / (double) Math.max(1,meshCount),
                replaced.framed() / (double) Math.max(1,meshCount),
                wins, ties, losses, excess, largestExcess, fragments, fragmentedBytes,
                surfaceSections, surfaceColumns, surfaceBytes, surfaceVanilla,
                quads, models, mixedBiomes, mesh.raw(), light.raw(), extra.framed(),
                breakdown[Extra.REFRESH.ordinal()], breakdown[Extra.HANDOFF.ordinal()], breakdown[Extra.FULL.ordinal()],
                breakdown[Extra.LIGHT.ordinal()], breakdown[Extra.CONTROL.ordinal()],
                total().framed(), total().framed() / (1024 * seconds), sent.framed() / (1024 * seconds),
                vanilla.framed() / (1024 * seconds));
    }
}
