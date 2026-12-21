package me.lilyorb.meshy.server.diagnostics;

import me.lilyorb.meshy.server.HandoffEvent;
import me.lilyorb.meshy.util.network.MeshBatch;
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
    private long packedLights, originalLightBytes, packedLightBytes;

    void compactLight(final Size original, final Size packed) {
        packedLights++;
        originalLightBytes += original.framed();
        packedLightBytes += packed.framed();
    }

    private Size replaced = Size.ZERO;
    private Size extra = Size.ZERO;
    private final long[] breakdown = new long[Extra.values().length];
    private long failures;
    private final long[] handoffs = new long[HandoffEvent.values().length];

    void handoff(final HandoffEvent event) { handoffs[event.ordinal()]++; }

    private final long[] invalidations = new long[4];
    private long dirty, jobs, checked, collected, suppressed, suppressedCollected, changed, replacements;

    void invalidated(final int reason) {
        invalidations[reason]++;
        dirty++;
    }

    void job() { jobs++; }

    void refresh(final boolean expired, final int sections, final boolean replacement) {
        checked++;
        if (expired) collected++;
        if (sections == 0) {
            suppressed++;
            if (expired) suppressedCollected++;
        }
        if (replacement) replacements++;
        changed += sections;
    }
    private long wins, losses, ties, excess, largestExcess;
    private long fragments, fragmentedBytes;
    private long explicitBytes, better, worse;
    private long surfaceSections, surfaceColumns, surfaceBytes, surfaceVanilla;
    private long quads, models, mixedBiomes;

    void geometry(final java.util.List<MeshBatch> batches,
                  final Size encoded, final Size lighting, final Size baseline, final Size explicit) {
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
        explicitBytes += explicit.framed() + lighting.framed();
        if (encoded.framed() < explicit.framed()) better++;
        if (encoded.framed() > explicit.framed()) worse++;
    }

    BandwidthStats(final long now) {
        start = now;
    }

    void full(final Size packet) {
        fullCount++;
        full = full.plus(packet);
    }

    void mesh(final Size batches, final int count, final Size lighting, final Size baseline) {
        delivery(batches, count, lighting, baseline, 1);
    }

    private long original, compressed, framed, compressionNanos, envelopes, groups;

    void compression(final int raw, final int zlib, final Size size, final long nanos) {
        original += raw;
        compressed += zlib;
        framed += size.framed();
        compressionNanos += nanos;
        envelopes++;
    }

    void delivery(final Size batches, final int count, final Size lighting, final Size baseline, final int columns) {
        meshCount += columns;
        groups++;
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
        return fullCount == 0 && meshCount == 0 && extra.framed() == 0 && failures == 0
                && dirty == 0 && jobs == 0 && checked == 0;
    }

    private String movementSummary(final long initialMargin) {
        final long laterFull = breakdown[Extra.FULL.ordinal()];
        final String fullFraction = extra.framed() == 0 ? "n/a"
                : String.format(Locale.ROOT, "%.2f%%", laterFull * 100.0 / extra.framed());
        final String remoteFraction = replaced.framed() == 0 ? "n/a"
                : String.format(Locale.ROOT, "%+.2f%%", initialMargin * 100.0 / replaced.framed());
        final String remaining = baseline().framed() == 0 ? "n/a"
                : String.format(Locale.ROOT, "%+,d B", initialMargin - extra.framed());
        return "Remote savings " + remoteFraction + " · later full share of extras " + fullFraction
                + " · initial margin after tracked extras " + remaining + " (vanilla updates excluded)";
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
                        + "Compact initial light · %,d columns · %,d B vs %,d B vanilla light · net savings %,d B%n"
                        + "Paired remote · %,d B including light vs %,d B replaced · mean %.1f vs %.1f B%n"
                        + "Delivery groups %,d · Smaller %,d · equal %,d · larger %,d (%,d B excess, peak %,d B) · split columns %,d (%,d B)%n"
                        + "Surface mode · %,d sections in %,d groups · %,d B including light vs %,d B replaced%n"
                        + "Same groups explicit · %,d B including light · surface saved %,d B · smaller %,d, larger %,d%n"
                        + "All remote · %,d quads, %,d models, %,d mixed biome sections · raw envelopes %,d B, light %,d B%n"
                        + "All mesh streams · %,d envelopes · %,d B serialized groups → %,d B zlib → %,d B framed · %.2f ms deflate%n"
                        + "Additional traffic · %,d B (refresh %,d, handoff %,d, full %,d, light %,d, control %,d)%n"
                        + "%s%n"
                        + "Range · %,d holds, %,d quick returns, %,d promotions, %,d cancelled, %,d demotions, %,d recovery full%n"
                        + "Tracked invalidations · block %,d, light %,d, load %,d, unload %,d · jobs submitted %,d%n"
                        + "Refresh decisions · %,d checked (%,d collected), %,d suppressed (%,d collected), %,d sections sent, %,d full replacements%n"
                        + "Tracked total · %,d B · %.2f KiB/s · initial %.2f vs %.2f KiB/s all full",
                seconds, threshold < 0 ? "off" : "threshold " + threshold + " B",
                failures == 0 ? "" : " · INCOMPLETE, skipped events " + failures,
                fullCount, meshCount, batchCount, sent.framed(), vanilla.framed(), comparison,
                full.framed(), mesh.framed(), light.framed(), sent.raw(), vanilla.raw(),
                packedLights, packedLightBytes, originalLightBytes, originalLightBytes - packedLightBytes,
                mesh.framed() + light.framed(), replaced.framed(),
                (mesh.framed()+light.framed()) / (double) Math.max(1,meshCount),
                replaced.framed() / (double) Math.max(1,meshCount),
                groups, wins, ties, losses, excess, largestExcess, fragments, fragmentedBytes,
                surfaceSections, surfaceColumns, surfaceBytes, surfaceVanilla,
                explicitBytes, explicitBytes - surfaceBytes, better, worse,
                quads, models, mixedBiomes, mesh.raw(), light.raw(),
                envelopes, original, compressed, framed, compressionNanos / 1e6, extra.framed(),
                breakdown[Extra.REFRESH.ordinal()], breakdown[Extra.HANDOFF.ordinal()], breakdown[Extra.FULL.ordinal()],
                breakdown[Extra.LIGHT.ordinal()], breakdown[Extra.CONTROL.ordinal()],
                movementSummary(saved), handoffs[HandoffEvent.HELD.ordinal()], handoffs[HandoffEvent.RETURNED.ordinal()],
                handoffs[HandoffEvent.PROMOTED.ordinal()], handoffs[HandoffEvent.CANCELLED.ordinal()],
                handoffs[HandoffEvent.DEMOTED.ordinal()], handoffs[HandoffEvent.RECOVERY.ordinal()],
                invalidations[0], invalidations[1], invalidations[2], invalidations[3], jobs,
                checked, collected, suppressed, suppressedCollected, changed, replacements,
                total().framed(), total().framed() / (1024 * seconds), sent.framed() / (1024 * seconds),
                vanilla.framed() / (1024 * seconds));
    }
}
