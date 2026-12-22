package me.lilyorb.meshy.server.diagnostics;

import me.lilyorb.meshy.server.HandoffEvent;
import java.util.List;
import java.util.function.Consumer;
import me.lilyorb.meshy.Meshy;
import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.network.CompressedMeshPayload;
import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import me.lilyorb.meshy.server.diagnostics.BandwidthStats.Extra;
import me.lilyorb.meshy.server.diagnostics.PacketMeter.Size;
import me.lilyorb.meshy.util.network.MeshBatch;
import me.lilyorb.meshy.util.network.MeshBatchCodec;
import me.lilyorb.meshy.util.network.MeshCompressionContext;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BandwidthDebug {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy bandwidth");
    static BandwidthDebug active;
    private final PacketMeter meter;
    final int threshold;
    BandwidthStats total;
    private BandwidthStats window;
    private long since;
    private boolean warned;
    static TerrainWriter writer;
    static TerrainSources sources;
    static long missed;

    private BandwidthDebug(final MinecraftServer server) {
        threshold = server.getCompressionThreshold();
        meter = new PacketMeter(server.registryAccess(), threshold);
        reset();
    }

    public static void register() { BandwidthCommands.register(); }

    public static void remember(final java.util.concurrent.CompletableFuture<?> job, final int minimumY,
                                final SectionSnapshot[] snapshots) {
        if (sources != null && !writer.stopped()) sources.add(job,minimumY,snapshots);
    }

    public static void shutdown() {
        close();
        if (writer != null) writer.awaitShutdown();
        writer = null;
        sources = null;
    }

    public static void onStart(final MinecraftServer server) {
        close();
        if (Boolean.TRUE.equals(MeshyConfig.get().getBoolean("bandwidth_debug"))) open(server);
    }

    static boolean open(final MinecraftServer server) {
        try {
            active = new BandwidthDebug(server);
            LOGGER.info("Meshy bandwidth estimates enabled. Encoding comparison packets costs server CPU.");
            return true;
        } catch (final RuntimeException | LinkageError error) {
            LOGGER.warn("Could not start Meshy bandwidth estimates", error);
            return false;
        }
    }

    public static void close() {
        if (writer != null) writer.stop();
        sources = null;
        if (active == null) return;
        final BandwidthDebug previous = active;
        active = null;
        previous.meter.close();
    }

    void reset() {
        since = System.nanoTime();
        total = new BandwidthStats(since);
        window = new BandwidthStats(since);
    }

    public enum Cause { BLOCK, LIGHT, LOAD, UNLOAD }

    public static void invalidated(final Cause cause) {
        if (active == null) return;
        active.total.invalidated(cause.ordinal());
        active.window.invalidated(cause.ordinal());
    }

    public static void handoff(final HandoffEvent event) {
        if (active == null) return;
        active.total.handoff(event);
        active.window.handoff(event);
    }

    public static void job() {
        if (active == null) return;
        active.total.job();
        active.window.job();
    }

    public static void refresh(final boolean expired, final int sections, final boolean replacement) {
        if (active == null) return;
        active.total.refresh(expired, sections, replacement);
        active.window.refresh(expired, sections, replacement);
    }

    public static void tick() {
        if (sources != null) {
            if (writer.stopped()) sources = null;
            else sources.prune();
        }
        if (active == null) return;
        final long now = System.nanoTime();
        if (now - active.since < 60_000_000_000L) return;
        if (!active.window.empty()) LOGGER.info("{}", active.window.summary(now, active.threshold));
        active.since = now;
        active.window = new BandwidthStats(now);
    }

    private void sample(final Consumer<BandwidthDebug> action) {
        try {
            action.accept(this);
        } catch (final RuntimeException | LinkageError error) {
            total.failed();
            window.failed();
            if (warned) return;
            warned = true;
            LOGGER.warn("Skipping incomplete bandwidth sample. Further errors are counted in the report.", error);
        }
    }

    public static void full(final ClientboundLevelChunkWithLightPacket packet) {
        if (active == null) return;
        active.sample(debug -> {
            final Size size = debug.meter.measure(packet);
            debug.total.full(size);
            debug.window.full(size);
        });
    }

    public record Frame(CompressedMeshPayload packet, CompressedMeshPayload explicit, long nanos) {}

    public static boolean enabled() { return active != null; }

    public static CompressedMeshPayload preview(final MeshCompressionContext.Deflate encoder,
                                                final List<MeshBatch> parts) {
        if (parts.stream().noneMatch(part -> part.surfaceSections() > 0)) return null;
        try {
            return encoder.preview(MeshBatchCodec.encode(parts.stream().map(MeshBatch::explicit).toList()));
        } catch (final RuntimeException error) {
            active.total.failed();
            active.window.failed();
            return null;
        }
    }

    public record LightFrame(ClientboundLightUpdatePacket original, LightPayload compact) {
        private Size measure(final PacketMeter meter) {
            return compact == null ? meter.measure(original) : meter.measure(compact);
        }
    }

    public static void remote(final ServerLevel level, final List<LevelChunk> chunks, final List<MeshBatch> batches,
                              final List<LightFrame> lights, final List<Frame> frames) {
        if (active == null) return;
        active.sample(debug -> {
            Size mesh = Size.ZERO;
            Size explicit = Size.ZERO;
            Size light = Size.ZERO;
            Size baseline = Size.ZERO;
            for (final Frame frame : frames) {
                final Size measured = debug.measure(frame);
                mesh = mesh.plus(measured);
                explicit = explicit.plus(frame.explicit() == null ? measured : debug.meter.measure(frame.explicit()));
            }
            for (int i = 0; i < chunks.size(); i++) {
                final LevelChunk chunk = chunks.get(i);
                final LightFrame frame = lights.get(i);
                final Size oneLight = frame.measure(debug.meter);
                if (frame.compact() != null) {
                    final Size original = debug.meter.measure(frame.original());
                    debug.total.compactLight(original, oneLight);
                    debug.window.compactLight(original, oneLight);
                }
                final Size oneFull = debug.meter.measure(new ClientboundLevelChunkWithLightPacket(
                        chunk, level.getLightEngine(), null, null));
                light = light.plus(oneLight);
                baseline = baseline.plus(oneFull);
                if (sources == null || writer.stopped()) continue;
                final List<MeshBatch> column = chunks.size() == 1 ? batches : List.of(batches.get(i));
                final var first = column.getFirst().pieces().getFirst();
                final var source = sources.find(Meshy.captureJob(level, chunk.getPos(), first.revision()));
                if (source == null) {
                    missed++;
                    continue;
                }
                final int n = chunks.size();
                final Size share = new Size(mesh.raw() / n + (i < mesh.raw() % n ? 1 : 0),
                        mesh.framed() / n + (i < mesh.framed() % n ? 1 : 0));
                source.submit(writer, TerrainSample.Kind.INITIAL, column, share, oneLight, oneFull);
            }
            debug.total.delivery(mesh, frames.size(), light, baseline, chunks.size());
            debug.window.delivery(mesh, frames.size(), light, baseline, chunks.size());
            debug.total.geometry(batches, mesh, light, baseline, explicit);
            debug.window.geometry(batches, mesh, light, baseline, explicit);
        });
    }

    private Size measure(final Frame frame) {
        final Size measured = meter.measure(frame.packet());
        total.compression(frame.packet().uncompressedLength(), frame.packet().compressedLength(), measured, frame.nanos());
        window.compression(frame.packet().uncompressedLength(), frame.packet().compressedLength(), measured, frame.nanos());
        return measured;
    }

    private void extra(final Extra kind, final Size size) {
        total.extra(kind, size);
        window.extra(kind, size);
    }

    public static void updates(final java.util.concurrent.CompletableFuture<?> job, final List<MeshBatch> batches,
                               final List<Frame> frames, final boolean handoff) {
        if (active == null) return;
        active.sample(debug -> {
            Size mesh = Size.ZERO;
            for (final Frame frame : frames) mesh = mesh.plus(debug.measure(frame));
            debug.extra(handoff ? Extra.HANDOFF : Extra.REFRESH, mesh);
            if (sources == null || writer.stopped()) return;
            if (!sources.update(writer, job, batches, mesh, handoff)) missed++;
        });
    }

    public static void extraFull(final ClientboundLevelChunkWithLightPacket packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.FULL, debug.meter.measure(packet)));
    }

    public static void light(final LightFrame packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.LIGHT, packet.measure(debug.meter)));
    }

    public static void forget(final ClientboundForgetLevelChunkPacket packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.HANDOFF, debug.meter.measure(packet)));
    }

    public static void control(final MeshControlPayload packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.CONTROL, debug.meter.measure(packet)));
    }
}
