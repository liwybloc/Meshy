package me.lilyorb.meshy.client;

import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.MeshyConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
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
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.LoggerFactory;

public final class MeshyClient implements ClientModInitializer {
    private static final Map<ChunkPos, Map<Integer, SectionData>> MESHES = new ConcurrentHashMap<>();
    private static final Set<ChunkPos> CHANGED = new HashSet<>();
    private static final Set<ChunkPos> AUTHORITY_CHANGED = new HashSet<>();
    public static Set<ChunkPos> drainAuthorityChanges() {
        if (AUTHORITY_CHANGED.isEmpty()) return Set.of();
        final var result = Set.copyOf(AUTHORITY_CHANGED);
        AUTHORITY_CHANGED.clear();
        return result;
    }
    public static Set<ChunkPos> drainChanges(final boolean reset) {
        if (reset) CHANGED.addAll(MESHES.keySet());
        if (CHANGED.isEmpty()) return Set.of();
        final var result = Set.copyOf(CHANGED);
        CHANGED.clear();
        return result;
    }
    private static final Map<ChunkPos, Map<Integer, SectionData>> MESH_VIEW =
            Collections.unmodifiableMap(MESHES);
    private static volatile boolean negotiated;
    private static final AtomicLong BUILT_SECTIONS = new AtomicLong();
    private static final AtomicLong EMPTY_BUILDS = new AtomicLong();
    private static final AtomicLong BUILD_NANOS = new AtomicLong();
    private static final AtomicLong RETAINED_SECTIONS = new AtomicLong();
    private static long completedChunks;
    private static long rebuildBatches, rebuildRequests, staleOutputs;
    public static void recordRebuildBatch(final int count) { rebuildBatches++; rebuildRequests += count; }
    public static void recordStaleOutput() { staleOutputs++; }
    private static long unloadedChunks;
    private static long assemblyNanos;
    public record SectionData(List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models,
                              FluidIndex fluids, int[] biomeIds) {
        public SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models, final int[] biomeIds) {
            this(MeshyConfig.packedQuads() ? me.lilyorb.meshy.mesh.PackedQuads.pack(quads) : quads,
                    models, FluidIndex.build(models, id -> !Block.stateById(id).getFluidState().isEmpty()), biomeIds);
        }
        public MeshPayload.ModelBlock fluid(final int x, final int y, final int z) {
            final int index = fluids.descriptor(SectionBiomes.index(x, y, z));
            return index < 0 ? null : models.get(index);
        }
    }
    public static Map<ChunkPos, Map<Integer, SectionData>> meshes() { return MESH_VIEW; }
    public static boolean active() { return negotiated && !MESHES.isEmpty(); }
    public static boolean hasMeshChunk(final int x, final int z) {
        return MESHES.containsKey(new ChunkPos(x, z));
    }
    public static void onVanillaChunkForgotten(final ChunkPos pos) {
        if (currentLevel != null && MESHES.containsKey(pos)) {
            AUTHORITY_CHANGED.add(pos);
            CHANGED.add(pos);
            currentLevel.onChunkLoaded(pos);
        }
    }
    public static long revision(final int x, final int z) {
        return REVISIONS.getOrDefault(new ChunkPos(x, z), -1L);
    }

    private static MeshPayload.ModelBlock fluidAt(final int x, final int y, final int z) {
        final Map<Integer, SectionData> sections = MESHES.get(new ChunkPos(x >> 4, z >> 4));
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

        public static int[] biomeIdsAt(final int sectionX, final int sectionY, final int sectionZ) {
        final Map<Integer, SectionData> sections = MESHES.get(new ChunkPos(sectionX, sectionZ));
        if (sections == null) return null;

        final SectionData section = sections.get(sectionY);
        return section == null || section.biomeIds() == null ? null : section.biomeIds();
    }

    public static int biomeIdAtBlock(final int x, final int y, final int z) {
        final Map<Integer, SectionData> sections = MESHES.get(new ChunkPos(x >> 4, z >> 4));
        if (sections == null) return -1;
        final SectionData section = sections.get(y >> 4);
        if (section == null || section.biomeIds() == null) return -1;
        return SectionBiomes.get(section.biomeIds(), x, y, z);
    }

    public static SectionData section(final int x, final int y, final int z) {
        return MESHES.getOrDefault(new ChunkPos(x,z), Map.of()).get(y);
    }
    
    private static Assembly pending;
    private static final Map<ChunkPos, Long> NEED_ACK = new HashMap<>();
    private static final Map<ChunkPos, Long> REVISIONS = new HashMap<>();
    private static final Map<ChunkPos, Set<Integer>> BUILT = new HashMap<>();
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
            MeshParityAudit.tick();
            if (negotiated && client.level != null && client.level.getGameTime() % 1200 == 0
                    && (completedChunks > 0 || BUILT_SECTIONS.get() > 0)) {
                final long builds = BUILT_SECTIONS.getAndSet(0);
                final long nanos = BUILD_NANOS.getAndSet(0);
                LoggerFactory.getLogger("Meshy metrics").info(
                        "60s client: {} mesh chunks assembled (avg {} ms from manifest), "
                                + "{} Sodium sections built (avg {} ms elapsed), {} unload controls, "
                                + "{} retained sections, {} live meshes, {} rebuild batches, {} unique batch requests, {} stale outputs, {} empty builds",
                        completedChunks,
                        String.format("%.2f", completedChunks == 0 ? 0 : assemblyNanos / 1_000_000.0 / completedChunks),
                        builds, String.format("%.2f", builds == 0 ? 0 : nanos / 1_000_000.0 / builds),
                        unloadedChunks, RETAINED_SECTIONS.getAndSet(0), MESHES.size(), rebuildBatches, rebuildRequests, staleOutputs, EMPTY_BUILDS.getAndSet(0));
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

    public static void markBuilt(final int x, final int y, final int z, final long revision) {
        final ChunkPos pos = new ChunkPos(x, z);
        if (!NEED_ACK.containsKey(pos) || REVISIONS.getOrDefault(pos, -1L) != revision) return;
        if (!MESHES.getOrDefault(pos, Map.of()).containsKey(y)) return;
        BUILT.computeIfAbsent(pos, ignored -> new HashSet<>()).add(y);
    }

    public static void flushReadyAcks() {
        if (!negotiated || !ClientPlayNetworking.canSend(MeshReadyPayload.TYPE)) return;
        for (final var it = NEED_ACK.keySet().iterator(); it.hasNext();) {
            final ChunkPos pos = it.next();
            final long revision = REVISIONS.getOrDefault(pos, -1L);
            if (revision < 0) continue;
            if (!BUILT.getOrDefault(pos, Set.of()).containsAll(MESHES.get(pos).keySet())) continue;
            ClientPlayNetworking.send(new MeshReadyPayload(pos.x(), pos.z(), revision, NEED_ACK.get(pos)));
            it.remove();
            BUILT.remove(pos);
        }
    }

    private static void clear() {
        MeshParityAudit.clear();
        pending = null;
        NEED_ACK.clear();
        REVISIONS.clear();
        MESHES.clear();
        CHANGED.clear();
        AUTHORITY_CHANGED.clear();
        BUILT.clear();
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
        final long current = REVISIONS.getOrDefault(pos, -1L);
        if (payload.unload()) {
            if (payload.revision() < current) return;
            unloadedChunks++;
            pending = null;
            NEED_ACK.remove(pos);
            MESHES.remove(pos);
            CHANGED.add(pos);
            REVISIONS.remove(pos);
            BUILT.remove(pos);
            if (currentLevel != null && currentLevel.getChunkSource().getChunk(
                    pos.x(), pos.z(), ChunkStatus.FULL, false) == null) {
                currentLevel.getEntityStorage().stopTicking(pos);
            }
            return;
        }
        throw new IllegalArgumentException("Unexpected legacy mesh manifest");
    }

    private static void receive(final MeshBatchPayload batch) {
        if (!negotiated) return;
        if (currentLevel != Minecraft.getInstance().level) { clear(); currentLevel = Minecraft.getInstance().level; }
        if (currentLevel == null) return;
        final MeshPayload head = batch.pieces().getFirst();
        final ChunkPos pos = new ChunkPos(head.chunkX(), head.chunkZ());
        final long installed = REVISIONS.getOrDefault(pos, -1L);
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
        final Map<Integer, SectionData> next = batch.base() == -1
                ? HashMap.newHashMap(batch.sections()) : new HashMap<>(MESHES.get(pos));
        for (final var s : transaction.finish())
            next.put(s.y(), new SectionData(s.quads(), s.models(), s.biomes()));
        final var published = Map.copyOf(next);
        MESHES.put(pos, published);
        CHANGED.add(pos);
        REVISIONS.put(pos, transaction.revision());
        BUILT.remove(pos);
        if (batch.needsAck()) NEED_ACK.put(pos,batch.ticket());
        else NEED_ACK.remove(pos);
        completedChunks++;
        assemblyNanos += System.nanoTime() - transaction.started();
        if (batch.base() == -1) currentLevel.onChunkLoaded(pos);
    }
}
