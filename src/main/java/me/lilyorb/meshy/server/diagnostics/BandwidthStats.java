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

    BandwidthStats(final long now) {
        start = now;
    }

    void full(final Size packet) {
        fullCount++;
        full = full.plus(packet);
    }

    void mesh(final Size batches, final int count, final Size lighting, final Size baseline) {
        meshCount++;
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
                        + "Additional traffic · %,d B (refresh %,d, handoff %,d, full %,d, light %,d, control %,d)%n"
                        + "Tracked total · %,d B · %.2f KiB/s · initial %.2f vs %.2f KiB/s all full",
                seconds, threshold < 0 ? "off" : "threshold " + threshold + " B",
                failures == 0 ? "" : " · INCOMPLETE, skipped events " + failures,
                fullCount, meshCount, batchCount, sent.framed(), vanilla.framed(), comparison,
                full.framed(), mesh.framed(), light.framed(), sent.raw(), vanilla.raw(), extra.framed(),
                breakdown[Extra.REFRESH.ordinal()], breakdown[Extra.HANDOFF.ordinal()], breakdown[Extra.FULL.ordinal()],
                breakdown[Extra.LIGHT.ordinal()], breakdown[Extra.CONTROL.ordinal()],
                total().framed(), total().framed() / (1024 * seconds), sent.framed() / (1024 * seconds),
                vanilla.framed() / (1024 * seconds));
    }
}
