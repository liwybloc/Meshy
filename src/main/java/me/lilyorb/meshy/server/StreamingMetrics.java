package me.lilyorb.meshy.server;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;

import io.netty.buffer.Unpooled;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshPayload;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StreamingMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy metrics");
    private static final AtomicLong MESH_JOBS = new AtomicLong();
    private static final AtomicLong MESH_NANOS = new AtomicLong();
    private static final AtomicLong SNAPSHOTS = new AtomicLong();
    private static final AtomicLong SNAPSHOT_NANOS = new AtomicLong();
    private static final AtomicLong DISK_HITS = new AtomicLong();
    private static final AtomicLong DISK_MISSES = new AtomicLong();
    private static long meshSends;
    private static long fullSends;
    private static long promotions;
    private static long demotions;
    private static long samples;
    private static long meshRaw;
    private static long vanillaRaw;
    private static long meshDeflate;
    private static long vanillaDeflate;

    private StreamingMetrics() { }

    public static void snapshot(final long nanos) {
        SNAPSHOTS.incrementAndGet();
        SNAPSHOT_NANOS.addAndGet(nanos);
    }

    public static void meshJob(final long nanos, final boolean diskHit) {
        if (diskHit) DISK_HITS.incrementAndGet();
        else DISK_MISSES.incrementAndGet();
        MESH_JOBS.incrementAndGet();
        MESH_NANOS.addAndGet(nanos);
    }

    public static void fullSent() { fullSends++; }
    public static void promotion() { promotions++; }
    public static void demotion() { demotions++; }

    public static void meshSent(final ServerLevel level, final ChunkPos pos, final long revision,
                                final int sections, final List<MeshPayload> payloads) {
        meshSends++;
        if (((meshSends - 1) & 63) != 0) return;
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
        if (chunk == null) return;
        try {
            final MeshControlPayload mcp = new MeshControlPayload(pos.x(), pos.z(), revision, false, sections);
            int rawMesh = size(level, mcp);
            int compressedMesh = deflatedSize(level, mcp);
            for (final MeshPayload payload : payloads) {
                rawMesh += size(level, payload);
                compressedMesh += deflatedSize(level, payload);
            }
            final ClientboundLevelChunkWithLightPacket vanilla = new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null);
            final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
            try {
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buffer, vanilla);
                final byte[] bytes = new byte[buffer.readableBytes()];
                buffer.readBytes(bytes);
                meshRaw += rawMesh;
                meshDeflate += compressedMesh;
                vanillaRaw += bytes.length;
                vanillaDeflate += deflate(bytes);
                samples++;
            } finally {
                buffer.release();
            }
        } catch (final RuntimeException exception) {
            LOGGER.debug("Could not sample chunk {} packet sizes", pos, exception);
        }
    }

    public static void report(final int queuedJobs) {
        if (meshSends == 0 && fullSends == 0) return;
        final long jobs = MESH_JOBS.getAndSet(0);
        final long snapshots = SNAPSHOTS.getAndSet(0);
        final double meshMs = jobs == 0 ? 0 : MESH_NANOS.getAndSet(0) / 1_000_000.0 / jobs;
        final double snapshotMs = snapshots == 0 ? 0 : SNAPSHOT_NANOS.getAndSet(0) / 1_000_000.0 / snapshots;
        LOGGER.info("60s chunks: mesh sent {}, full sent {}, promotions {}, demotions {}, queued {}; "
                        + "snapshot avg {} ms, mesh/cache avg {} ms, disk hits {}, misses {}; "
                        + "{} packet samples: mesh {} KiB vs vanilla {} KiB raw, "
                        + "mesh {} KiB vs vanilla {} KiB DEFLATE estimate",
                meshSends, fullSends, promotions, demotions, queuedJobs,
                String.format("%.2f", snapshotMs), String.format("%.2f", meshMs),
                DISK_HITS.getAndSet(0), DISK_MISSES.getAndSet(0), samples,
                meshRaw / 1024, vanillaRaw / 1024, meshDeflate / 1024, vanillaDeflate / 1024);
        meshSends = fullSends = promotions = demotions = samples = 0;
        meshRaw = vanillaRaw = meshDeflate = vanillaDeflate = 0;
    }

    private static int size(final ServerLevel level, final MeshPayload payload) {
        final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            MeshPayload.CODEC.encode(buffer, payload);
            return buffer.readableBytes();
        } finally {
            buffer.release();
        }
    }

    private static int size(final ServerLevel level, final MeshControlPayload payload) {
        final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            MeshControlPayload.CODEC.encode(buffer, payload);
            return buffer.readableBytes();
        } finally {
            buffer.release();
        }
    }

    private static int deflatedSize(final ServerLevel level, final MeshPayload payload) {
        final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            MeshPayload.CODEC.encode(buffer, payload);
            final byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            return deflate(bytes);
        } finally {
            buffer.release();
        }
    }

    private static int deflatedSize(final ServerLevel level, final MeshControlPayload payload) {
        final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            MeshControlPayload.CODEC.encode(buffer, payload);
            final byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            return deflate(bytes);
        } finally {
            buffer.release();
        }
    }

    private static int deflate(final byte[] bytes) {
        try (final Deflater deflater = new Deflater(3)) {
            deflater.setInput(bytes);
            deflater.finish();
            final byte[] output = new byte[8192];
            int size = 0;
            while (!deflater.finished()) size += deflater.deflate(output);
            return size;
        }
    }
}
