package me.lilyorb.meshy.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;

import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.LoggerFactory;

public final class MeshyClient implements ClientModInitializer {
    private static final Map<ChunkPos, Map<Integer, SectionData>> MESHES = new HashMap<>();
    private static final Map<ChunkPos, Map<Integer, SectionData>> FLUID_VIEW = new ConcurrentHashMap<>();
    private static final Map<ChunkPos, Map<Integer, SectionData>> MESH_VIEW =
            Collections.unmodifiableMap(MESHES);
    private static boolean negotiated;
    private static final AtomicLong BUILT_SECTIONS = new AtomicLong();
    private static final AtomicLong BUILD_NANOS = new AtomicLong();
    private static long completedChunks;
    private static long assemblyNanos;
    public record SectionData(List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models,
                              int[] fluidStates) {
        public SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models) {
            this(quads, models, fluidIndex(models));
        }
    }
    public static Map<ChunkPos, Map<Integer, SectionData>> meshes() { return MESH_VIEW; }
    public static boolean active() { return negotiated; }
    public static boolean hasMeshChunk(final int x, final int z) {
        return FLUID_VIEW.containsKey(new ChunkPos(x, z));
    }
    public static long revision(final int x, final int z) {
        return REVISIONS.getOrDefault(new ChunkPos(x, z), -1L);
    }
    public static BlockState fluidBlockAt(final int x, final int y, final int z) {
        final Map<Integer, SectionData> sections = FLUID_VIEW.get(new ChunkPos(x >> 4, z >> 4));
        if (sections == null) return null;
        final SectionData section = sections.get(y >> 4);
        if (section == null || section.fluidStates() == null) return null;
        final int id = section.fluidStates()[(y & 15) << 8 | (z & 15) << 4 | (x & 15)];
        return id == 0 ? null : Block.stateById(id);
    }
    public static SectionData section(int x, int y, int z) {
        return MESHES.getOrDefault(new ChunkPos(x,z), Map.of()).get(y);
    }
    private static final Map<ChunkPos, PendingChunk> PENDING = new HashMap<>();
    private static final Map<ChunkPos, Long> REVISIONS = new HashMap<>();
    private static final Map<ChunkPos, Set<Integer>> BUILT = new HashMap<>();
    private static final Map<ChunkPos, Long> ACKED = new HashMap<>();
    private static ClientLevel currentLevel;

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(MeshControlPayload.TYPE, (payload, context) ->
                context.client().execute(() -> control(payload)));
        ClientPlayNetworking.registerGlobalReceiver(MeshPayload.TYPE, (payload, context) ->
                context.client().execute(() -> receive(payload)));
        ClientPlayConnectionEvents.DISCONNECT.register((_, _) -> { clear(); negotiated = false; });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (currentLevel != client.level) {
                clear();
                currentLevel = client.level;
            }
            if (negotiated && client.level != null && client.level.getGameTime() % 1200 == 0
                    && (completedChunks > 0 || BUILT_SECTIONS.get() > 0)) {
                final long builds = BUILT_SECTIONS.getAndSet(0);
                final long nanos = BUILD_NANOS.getAndSet(0);
                LoggerFactory.getLogger("Meshy metrics").info(
                        "60s client: {} mesh chunks assembled (avg {} ms from manifest), "
                                + "{} Sodium sections built (avg {} ms CPU)",
                        completedChunks,
                        String.format("%.2f", completedChunks == 0 ? 0 : assemblyNanos / 1_000_000.0 / completedChunks),
                        builds, String.format("%.2f", builds == 0 ? 0 : nanos / 1_000_000.0 / builds));
                completedChunks = 0;
                assemblyNanos = 0;
            }
        });
        ClientPlayConnectionEvents.JOIN.register((_, _, _) -> {
            if (ClientPlayNetworking.canSend(MeshCapabilitiesPayload.TYPE)) {
                negotiated = FabricLoader.getInstance().getModContainer("sodium")
                        .map(mod -> mod.getMetadata().getVersion().getFriendlyString().startsWith("0.9.4"))
                        .orElse(false);
                ClientPlayNetworking.send(new MeshCapabilitiesPayload(MeshCapabilitiesPayload.PROTOCOL, negotiated));
            }
        });

    }

    public static List<MeshPayload.Quad> getSectionMesh(final ChunkPos pos, final int sectionY) {
        final SectionData data = section(pos.x(), sectionY, pos.z());
        return data == null ? List.of() : data.quads();
    }

    public static void recordBuild(final long nanos) {
        BUILT_SECTIONS.incrementAndGet();
        BUILD_NANOS.addAndGet(nanos);
    }

    public static void markBuilt(final int x, final int y, final int z, final long revision) {
        final ChunkPos pos = new ChunkPos(x, z);
        if (REVISIONS.getOrDefault(pos, -1L) != revision) return;
        if (!MESHES.getOrDefault(pos, Map.of()).containsKey(y)) return;
        BUILT.computeIfAbsent(pos, ignored -> new HashSet<>()).add(y);
    }

    public static void flushReadyAcks() {
        if (!negotiated || !ClientPlayNetworking.canSend(MeshReadyPayload.TYPE)) return;
        for (final var entry : MESHES.entrySet()) {
            final ChunkPos pos = entry.getKey();
            final long revision = REVISIONS.getOrDefault(pos, -1L);
            if (revision < 0 || ACKED.getOrDefault(pos, -1L) == revision) continue;
            if (!BUILT.getOrDefault(pos, Set.of()).containsAll(entry.getValue().keySet())) continue;
            ClientPlayNetworking.send(new MeshReadyPayload(pos.x(), pos.z(), revision));
            ACKED.put(pos, revision);
        }
    }

    private static void clear() {
        PENDING.clear();
        REVISIONS.clear();
        MESHES.clear();
        FLUID_VIEW.clear();
        BUILT.clear();
        ACKED.clear();
        completedChunks = 0;
        assemblyNanos = 0;
        BUILT_SECTIONS.set(0);
        BUILD_NANOS.set(0);
    }

    private static void control(final MeshControlPayload payload) {
        if (currentLevel != Minecraft.getInstance().level) { clear(); currentLevel = Minecraft.getInstance().level; }
        final ChunkPos pos = new ChunkPos(payload.chunkX(), payload.chunkZ());
        final long current = REVISIONS.getOrDefault(pos, -1L);
        if (payload.unload()) {
            if (payload.revision() < current) return;
            PENDING.remove(pos);
            MESHES.remove(pos);
            FLUID_VIEW.remove(pos);
            REVISIONS.remove(pos);
            BUILT.remove(pos);
            ACKED.remove(pos);
            return;
        }
        if (payload.revision() < current) return;
        if (payload.sectionCount() == 0) {
            PENDING.remove(pos);
            MESHES.put(pos, Map.of());
            FLUID_VIEW.put(pos, Map.of());
            REVISIONS.put(pos, payload.revision());
            BUILT.remove(pos);
            ACKED.remove(pos);
            flushReadyAcks();
            return;
        }
        PENDING.put(pos, new PendingChunk(payload.revision(), payload.sectionCount()));
    }

    private static void receive(final MeshPayload payload) {
        if (currentLevel != Minecraft.getInstance().level) { clear(); currentLevel = Minecraft.getInstance().level; }
        final ChunkPos pos = new ChunkPos(payload.chunkX(), payload.chunkZ());
        final PendingChunk pending = PENDING.get(pos);
        if (pending == null || pending.revision != payload.revision()) return;
        final PendingSection section =
                pending.parts.computeIfAbsent(payload.sectionY(), ignored -> new PendingSection());
        if (section.complete) return;
        if (payload.last()) section.lastPart = payload.part();
        section.parts.putIfAbsent(payload.part(), payload);
        if (section.lastPart < 0 || section.parts.size() < section.lastPart + 1) return;
        final List<MeshPayload.Quad> merged = new ArrayList<>();
        final List<MeshPayload.ModelBlock> models = new ArrayList<>();
        for (int part = 0; part <= section.lastPart; part++) {
            final MeshPayload piece = section.parts.get(part);
            if (piece == null) return;
            merged.addAll(piece.quads());
            models.addAll(piece.models());
        }
        section.complete = true;
        pending.sections.put(payload.sectionY(),
                new SectionData(List.copyOf(merged), List.copyOf(models)));
        if (pending.sections.size() == pending.sectionCount) {
            completedChunks++;
            assemblyNanos += System.nanoTime() - pending.startedAt;
            PENDING.remove(pos);
            MESHES.put(pos, Map.copyOf(pending.sections));
            FLUID_VIEW.put(pos, MESHES.get(pos));
            REVISIONS.put(pos, pending.revision);
            BUILT.remove(pos);
            ACKED.remove(pos);
        }
    }

    private static final class PendingChunk {
        private final long revision;
        private final int sectionCount;
        private final long startedAt = System.nanoTime();
        private final Map<Integer, PendingSection> parts = new HashMap<>();
        private final Map<Integer, SectionData> sections = new HashMap<>();

        private PendingChunk(final long revision, final int sectionCount) {
            this.revision = revision;
            this.sectionCount = sectionCount;
        }
    }

    private static int[] fluidIndex(final List<MeshPayload.ModelBlock> models) {
        int[] states = null;
        for (final MeshPayload.ModelBlock model : models) {
            if (Block.stateById(model.stateId()).getFluidState().isEmpty()) continue;
            if (states == null) states = new int[4096];
            states[model.position()] = model.stateId();
        }
        return states;
    }

    private static final class PendingSection {
        private int lastPart = -1;
        private boolean complete;
        private final Map<Integer, MeshPayload> parts = new HashMap<>();
    }
}
