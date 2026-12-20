package me.lilyorb.meshy.client;

import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.PackedModels;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;

import me.lilyorb.meshy.network.MeshBatchPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.LoggerFactory;

public final class MeshyClient implements ClientModInitializer {
    private static final Map<ChunkPos, Column> MESHES = new ConcurrentHashMap<>();
    private static Map<ChunkPos, Change> changes = new HashMap<>();

    public static final class Change {
        private final boolean installed;
        private final int minY;
        private long geometry;
        private long biomes;
        private byte[] edges;

        private Change(final boolean installed, final int minY) {
            this.installed = installed;
            this.minY = minY;
        }

        public boolean installed() { return installed; }
        public boolean geometry(final int y) { return (geometry & bit(y)) != 0; }
        public boolean biomes(final int y) { return (biomes & bit(y)) != 0; }

        private long bit(final int y) {
            final int index = y - minY;
            return index < 0 || index >= Long.SIZE ? 0 : 1L << index;
        }

        public int edges(final int y) {
            final int index = y - minY;
            return edges == null || index < 0 || index >= edges.length ? 0 : edges[index];
        }

        private void record(final Column before, final Column after, final boolean authority) {
            final int count = (before == null ? after : before).sections.length;
            for (int i = 0; i < count; i++) {
                final SectionData old = before == null ? null : before.sections[i];
                final SectionData next = after == null ? null : after.sections[i];
                if (!authority && old == next) continue;
                if (old != next) geometry |= 1L << i;
                if (authority || old == null || next == null || !Objects.equals(old.biomeIds(), next.biomeIds()))
                    biomes |= 1L << i;
                final int mask = (old == null ? 0 : old.fluids().edges()) | (next == null ? 0 : next.fluids().edges());
                if (mask == 0) continue;
                if (edges == null) edges = new byte[count];
                edges[i] |= (byte) mask;
            }
        }
    }

    private static void changing(final ChunkPos pos, final Column before, final Column after) {
        final Column source = before == null ? after : before;
        changes.computeIfAbsent(pos, key -> new Change(before != null, source.minY))
                .record(before, after, before == after);
    }

    public static Map<ChunkPos, Change> drainChanges(final boolean reset) {
        if (reset) {
            RECEIPTS.resetUploads();
            for (final var entry : MESHES.entrySet()) {
                changes.remove(entry.getKey());
                changing(entry.getKey(), null, entry.getValue());
            }
        }
        if (changes.isEmpty()) return Map.of();
        final var result = changes;
        changes = new HashMap<>();
        return result;
    }

    public static final class Column {
        private final long revision;
        private final int minY;
        private final SectionData[] sections;

        private Column(final long revision, final int minY, final SectionData[] sections) {
            this.revision = revision;
            this.minY = minY;
            this.sections = sections;
        }

        public SectionData get(final int y) {
            final int index = y - minY;
            return index < 0 || index >= sections.length ? null : sections[index];
        }
    }

    private static volatile boolean negotiated;
    private static final AtomicLong BUILT_SECTIONS = new AtomicLong();
    private static final AtomicLong EMPTY_BUILDS = new AtomicLong();
    private static final AtomicLong BUILD_NANOS = new AtomicLong();
    private static final AtomicLong RETAINED_SECTIONS = new AtomicLong();
    private static int metricsTicks;
    private static long completedChunks;
    private static long rebuildBatches, rebuildRequests, staleOutputs;
    public static void recordRebuildBatch(final int count) { rebuildBatches++; rebuildRequests += count; }
    public static void recordStaleOutput() { staleOutputs++; }
    private static long unloadedChunks;
    private static long assemblyNanos;
    public record SectionData(List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models,
                              FluidIndex fluids, PackedBiomes biomeIds) {
        public SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models, final int[] biomeIds) {
            this(quads, models, biomeIds == null ? null : new PackedBiomes(biomeIds));
        }
        SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models,
                            final PackedBiomes biomeIds) {
            this(MeshyConfig.packedQuads() ? me.lilyorb.meshy.mesh.PackedQuads.pack(quads) : quads,
                    PackedModels.pack(models), FluidIndex.build(models, id -> !Block.stateById(id).getFluidState().isEmpty()), biomeIds);
        }
        public MeshPayload.ModelBlock fluid(final int x, final int y, final int z) {
            final int index = fluids.descriptor(SectionBiomes.index(x, y, z));
            return index < 0 ? null : models.get(index);
        }
    }
    public static Column column(final ChunkPos pos) { return MESHES.get(pos); }
    public static boolean active() { return negotiated && !MESHES.isEmpty(); }
    public static boolean hasMeshChunk(final int x, final int z) {
        return MESHES.containsKey(new ChunkPos(x, z));
    }
    public static void onVanillaChunkForgotten(final ChunkPos pos) {
        final Column column = MESHES.get(pos);
        if (currentLevel != null && column != null) {
            changing(pos, column, column);
            currentLevel.onChunkLoaded(pos);
        }
    }
    public static long revision(final int x, final int z) {
        final Column column = MESHES.get(new ChunkPos(x, z));
        return column == null ? -1 : column.revision;
    }

    private static MeshPayload.ModelBlock fluidAt(final int x, final int y, final int z) {
        final Column sections = MESHES.get(new ChunkPos(x >> 4, z >> 4));
        final SectionData data = sections == null ? null : sections.get(y >> 4);
        return data == null ? null : data.fluid(x, y, z);
    }

    public static BlockState fluidBlockAt(final int x, final int y, final int z) {
        final var model = fluidAt(x, y, z);
        return model == null ? null : Block.stateById(model.stateId());
    }

    public static int fluidLightAt(final int x, final int y, final int z) {
        final var model = fluidAt(x, y, z);
        return model == null ? -1 : model.light();
    }

    public static PackedBiomes biomeIdsAt(final int x, final int y, final int z) {
        final SectionData data = section(x, y, z);
        return data == null ? null : data.biomeIds();
    }

    public static int biomeIdAtBlock(final int x, final int y, final int z) {
        final PackedBiomes biomes = biomeIdsAt(x >> 4, y >> 4, z >> 4);
        return biomes == null ? -1 : biomes.get(SectionBiomes.index(x, y, z));
    }

    public static SectionData section(final int x, final int y, final int z) {
        final Column column = MESHES.get(new ChunkPos(x, z));
        return column == null ? null : column.get(y);
    }

    private static Assembly pending;
    private static final BuildReceipts RECEIPTS = new BuildReceipts();
    private static ClientLevel currentLevel;

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(MeshControlPayload.TYPE, (payload, context) ->
                context.client().execute(() -> control(payload)));
        ClientPlayNetworking.registerGlobalReceiver(MeshBatchPayload.TYPE, (payload, context) ->
                context.client().execute(() -> receive(payload)));
        ClientPlayNetworking.registerGlobalReceiver(MeshAuditRequestPayload.TYPE, (payload, context) ->
                context.client().execute(() -> MeshParityAudit.start(payload)));
        ClientPlayNetworking.registerGlobalReceiver(MeshAuditMeshPayload.TYPE, (payload, context) ->
                context.client().execute(() -> MeshParityAudit.receiveMesh(payload)));
        ClientPlayConnectionEvents.DISCONNECT.register((_, _) -> {
            negotiated = false;
            clear();
            currentLevel = null;
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (currentLevel != client.level) {
                clear();
                currentLevel = client.level;
            }
            RECEIPTS.tick();
            flushReadyAcks();
            MeshParityAudit.tick();
            if (negotiated && client.level != null && ++metricsTicks >= 1200) {
                metricsTicks = 0;
                final long builds = BUILT_SECTIONS.getAndSet(0);
                final long nanos = BUILD_NANOS.getAndSet(0);
                final var metrics = LoggerFactory.getLogger("Meshy metrics");
                final long retained = RETAINED_SECTIONS.getAndSet(0);
                final long empty = EMPTY_BUILDS.getAndSet(0);
                if (metrics.isDebugEnabled()) metrics.debug(
                        "60s client: {} mesh chunks assembled (avg {} ms from manifest), "
                                + "{} Sodium sections built (avg {} ms elapsed), {} unload controls, "
                                + "{} retained sections, {} live meshes, {} pending handoffs, {} queued changes, {} rebuild batches, {} unique batch requests, {} stale outputs, {} empty builds",
                        completedChunks,
                        String.format("%.2f", completedChunks == 0 ? 0 : assemblyNanos / 1_000_000.0 / completedChunks),
                        builds, String.format("%.2f", builds == 0 ? 0 : nanos / 1_000_000.0 / builds),
                        unloadedChunks, retained, MESHES.size(), RECEIPTS.size(), changes.size(),
                        rebuildBatches, rebuildRequests, staleOutputs, empty);
                rebuildBatches = rebuildRequests = staleOutputs = 0;
                completedChunks = 0;
                assemblyNanos = 0;
                unloadedChunks = 0;
            }
        });
        ClientPlayConnectionEvents.JOIN.register((_, _, _) -> {
            if (ClientPlayNetworking.canSend(MeshCapabilitiesPayload.TYPE)) {
                negotiated = FabricLoader.getInstance().getModContainer("sodium")
                        .map(mod -> me.lilyorb.meshy.mesh.RendererVersion.supported(mod.getMetadata().getVersion().getFriendlyString()))
                        .orElse(false);
                ClientPlayNetworking.send(new MeshCapabilitiesPayload(MeshCapabilitiesPayload.PROTOCOL, negotiated));
            }
        });

    }

    public static List<MeshPayload.Quad> getSectionMesh(final ChunkPos pos, final int sectionY) {
        final SectionData data = section(pos.x(), sectionY, pos.z());
        return data == null ? List.of() : data.quads();
    }

    public static void recordBuild(final long nanos, final boolean empty) {
        BUILT_SECTIONS.incrementAndGet();
        if (empty) EMPTY_BUILDS.incrementAndGet();
        BUILD_NANOS.addAndGet(nanos);
    }

    public static void recordRetainedSection() { RETAINED_SECTIONS.incrementAndGet(); }

    public static void scheduled(final ChunkPos pos) {
        final Column column = MESHES.get(pos);
        if (column != null) RECEIPTS.scheduled(pos, column.revision);
    }

    public static void markBuilt(final int x, final int y, final int z, final long revision) {
        RECEIPTS.built(new ChunkPos(x, z), y, revision);
    }

    public static void flushReadyAcks() {
        if (!RECEIPTS.hasReady() || !negotiated || !ClientPlayNetworking.canSend(MeshReadyPayload.TYPE)) return;
        RECEIPTS.flush(ClientPlayNetworking::send);
    }

    private static void clear() {
        MeshParityAudit.clear();
        metricsTicks = 0;
        pending = null;
        RECEIPTS.clear();
        MESHES.clear();
        changes = new HashMap<>();
        rebuildBatches = rebuildRequests = staleOutputs = 0;
        completedChunks = 0;
        unloadedChunks = 0;
        assemblyNanos = 0;
        BUILT_SECTIONS.set(0);
        BUILD_NANOS.set(0);
        EMPTY_BUILDS.set(0);
        RETAINED_SECTIONS.set(0);
    }

    private static void control(final MeshControlPayload payload) {
        if (!negotiated) return;
        if (currentLevel != Minecraft.getInstance().level) { clear(); currentLevel = Minecraft.getInstance().level; }
        final ChunkPos pos = new ChunkPos(payload.chunkX(), payload.chunkZ());
        if (payload.unload()) {
            if (!unload(pos, payload.revision())) return;
            if (currentLevel != null && currentLevel.getChunkSource().getChunk(
                    pos.x(), pos.z(), ChunkStatus.FULL, false) == null) {
                currentLevel.getEntityStorage().stopTicking(pos);
            }
            return;
        }
        throw new IllegalArgumentException("Unexpected legacy mesh manifest");
    }

    static boolean unload(final ChunkPos pos, final long revision) {
        final Column current = MESHES.get(pos);
        if (current == null || revision < current.revision) return false;
        unloadedChunks++;
        RECEIPTS.remove(pos);
        changing(pos, current, null);
        MESHES.remove(pos);
        return true;
    }

    private static void receive(final MeshBatchPayload batch) {
        if (!negotiated) return;
        if (currentLevel != Minecraft.getInstance().level) { clear(); currentLevel = Minecraft.getInstance().level; }
        if (currentLevel == null) return;
        final MeshPayload head = batch.pieces().getFirst();
        final ChunkPos pos = new ChunkPos(head.chunkX(), head.chunkZ());
        final long installed = revision(pos.x(), pos.z());
        if (head.revision() < installed) return;
        final Assembly completed = pending;
        pending = null;
        if (batch.offset() == 0 && completed != null)
            throw new IllegalArgumentException("Interrupted mesh transaction");
        final Assembly transaction = batch.offset() == 0
                ? new Assembly(batch, currentLevel.getMinSectionY(), currentLevel.getMaxSectionY(), installed)
                : completed;
        if (transaction == null) throw new IllegalArgumentException("Missing initial mesh batch");
        if (!transaction.add(batch)) {
            pending = transaction;
            return;
        }
        publish(pos, transaction, batch, currentLevel.getMinSectionY());
        if (batch.base() == -1) currentLevel.onChunkLoaded(pos);
    }

    static void publish(final ChunkPos pos, final Assembly transaction, final MeshBatchPayload batch, final int minY) {
        final SectionData[] next = batch.base() == -1
                ? new SectionData[batch.sections()] : MESHES.get(pos).sections.clone();
        PackedBiomes previous = null;
        for (final var part : transaction.finish()) {
            final int index = part.y() - minY;
            if (next[index] != null && part.field().equals(next[index].biomeIds()))
                previous = next[index].biomeIds();
            else if (!part.field().equals(previous)) previous = part.field();
            next[index] = new SectionData(part.quads(), part.models(), previous);
        }
        final Column column = new Column(transaction.revision(), minY, next);
        final Column before = MESHES.put(pos, column);
        changing(pos, before, column);
        if (batch.needsAck()) RECEIPTS.begin(pos, transaction.revision(), batch.ticket(),
                minY, batch.sections());
        else RECEIPTS.remove(pos);
        completedChunks++;
        assemblyNanos += System.nanoTime() - transaction.started();
    }
}
