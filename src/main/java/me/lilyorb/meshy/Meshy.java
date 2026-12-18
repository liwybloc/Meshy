package me.lilyorb.meshy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.server.cache.PersistentMeshCache;
import me.lilyorb.meshy.server.StreamingMetrics;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Meshy implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy");
    private static final boolean MESH_NEARBY_CHUNKS = false;
    private static final int CACHE_LIMIT = 256;
    private static final long SNAPSHOT_BUDGET_NANOS = 2_000_000;
    private static final Map<ServerLevel, WorldMeshes> WORLDS = new WeakHashMap<>();
    private static final Map<ServerPlayer, Map<Long, SentChunk>> SENT = new WeakHashMap<>();
    private static final Map<ServerPlayer, Boolean> CAPABLE = new WeakHashMap<>();
    private static final Map<ServerPlayer, Map<Long, Long>> READY = new WeakHashMap<>();
    private static ThreadPoolExecutor workers;
    private static long snapshotNanos;

    @Override
    public void onInitialize() {
        MeshyConfig.load();
        PayloadTypeRegistry.clientboundPlay().register(MeshPayload.TYPE, MeshPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MeshControlPayload.TYPE, MeshControlPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MeshCapabilitiesPayload.TYPE, MeshCapabilitiesPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MeshReadyPayload.TYPE, MeshReadyPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(MeshReadyPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    final ServerPlayer player = context.player();
                    final long key = ChunkPos.pack(payload.chunkX(), payload.chunkZ());
                    final SentChunk current = SENT.getOrDefault(player, Map.of()).get(key);
                    if (current != null && current.representation() == Representation.FULL
                            && current.demotionAtTick() > 0 && current.revision() == payload.revision()) {
                        READY.computeIfAbsent(player, ignored -> new HashMap<>()).put(key, payload.revision());
                    }
                }));
        ServerPlayNetworking.registerGlobalReceiver(MeshCapabilitiesPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    if (payload.protocol() != MeshCapabilitiesPayload.PROTOCOL || !payload.rendererAvailable()) return;
                    final ServerPlayer player = context.player();
                    CAPABLE.put(player, true);
                    LOGGER.info("Enabled Meshy protocol {} for {}", MeshCapabilitiesPayload.PROTOCOL,
                            player.getName().getString());
                    final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
                    player.getChunkTrackingView().forEach(pos -> {
                        final LevelChunk chunk = player.level().getChunkSource().getChunkNow(pos.x(), pos.z());
                        if (chunk == null) return;
                        chunks.putIfAbsent(pos.pack(), new SentChunk(player.level(), Representation.FULL, -1));
                    });
                }));
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, _) -> neighborsChanged(level, chunk.getPos()));
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> neighborsChanged(level, chunk.getPos()));
        ServerLifecycleEvents.SERVER_STARTED.register(_ -> {
            final int count = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
            workers = new ThreadPoolExecutor(count, count, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(256), task -> {
                        final Thread thread = new Thread(task, "Meshy mesher");
                        thread.setDaemon(true);
                        return thread;
                    });
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> {
            if (workers != null) {
                workers.shutdownNow();
                workers = null;
            }
            WORLDS.clear();
            SENT.clear();
            CAPABLE.clear();
            READY.clear();
            PersistentMeshCache.clear();
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, _) -> {
            SENT.remove(handler.player);
            CAPABLE.remove(handler.player);
            READY.remove(handler.player);
        });
        ServerTickEvents.START_SERVER_TICK.register(_ -> snapshotNanos = 0);
        ServerTickEvents.END_SERVER_TICK.register(Meshy::tick);
    }

    public static boolean isMeshReady(final ServerPlayer player, final LevelChunk chunk) {
        if (!enabled(player) || near(player, chunk.getPos())) return true;
        final CompletableFuture<PreparedChunk> job = request(player.level(), chunk);
        return job != null && job.isDone() && !job.isCompletedExceptionally();
    }

    public static boolean sendChunkData(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        if (!enabled(player)) return false;
        final ChunkPos pos = chunk.getPos();
        final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
        if (near(player, pos)) {
            final SentChunk previous = chunks.put(pos.pack(), new SentChunk(level, Representation.FULL, -1));
            StreamingMetrics.fullSent();
            if (previous != null && previous.representation() == Representation.FULL
                    && previous.demotionAtTick() == 0 && previous.level() == level) {
                LOGGER.info("Vanilla resent nearby chunk {} to {} while Meshy tracking still marked it FULL",
                        pos, player.getName().getString());
            }
            if (MESH_NEARBY_CHUNKS) {
                final CompletableFuture<PreparedChunk> job = request(level, chunk);
                if (job != null && job.isDone()) sendMesh(player, pos, job.getNow(null));
            }
            return false;
        }
        final CompletableFuture<PreparedChunk> job = request(level, chunk);
        if (job == null || job.isCompletedExceptionally() || !job.isDone()) {
            chunks.put(pos.pack(), new SentChunk(level, Representation.FULL, -1));
            return false;
        }
        final PreparedChunk prepared = job.getNow(null);
        if (prepared == null) return false;
        sendMesh(player, pos, prepared);
        chunks.put(pos.pack(), new SentChunk(level, Representation.MESH, prepared.revision(), 0,
                prepared.contentHash()));
        return true;
    }

    public static void dropChunk(final ServerPlayer player, final ChunkPos pos) {
        final Map<Long, SentChunk> chunks = SENT.get(player);
        if (chunks == null) return;
        final SentChunk previous = chunks.remove(pos.pack());
        final Map<Long, Long> ready = READY.get(player);
        if (ready != null) ready.remove(pos.pack());
        if (previous != null && (previous.representation() == Representation.MESH
                || previous.demotionAtTick() > 0) && enabled(player)) {
            ServerPlayNetworking.send(player, new MeshControlPayload(pos.x(), pos.z(), previous.revision(), true, 0));
        }
    }

    public static void blockChanged(final ServerLevel level, final BlockPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        final int x = pos.getX() >> 4;
        final int z = pos.getZ() >> 4;
        world.invalidate(ChunkPos.pack(x, z));
        if ((pos.getX() & 15) == 0) world.invalidate(ChunkPos.pack(x - 1, z));
        if ((pos.getX() & 15) == 15) world.invalidate(ChunkPos.pack(x + 1, z));
        if ((pos.getZ() & 15) == 0) world.invalidate(ChunkPos.pack(x, z - 1));
        if ((pos.getZ() & 15) == 15) world.invalidate(ChunkPos.pack(x, z + 1));
    }

    private static void neighborsChanged(final ServerLevel level, final ChunkPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        world.invalidate(pos.pack());
        world.invalidate(ChunkPos.pack(pos.x() - 1, pos.z()));
        world.invalidate(ChunkPos.pack(pos.x() + 1, pos.z()));
        world.invalidate(ChunkPos.pack(pos.x(), pos.z() - 1));
        world.invalidate(ChunkPos.pack(pos.x(), pos.z() + 1));
    }

    private static void tick(final MinecraftServer server) {
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!enabled(player)) {
                SENT.remove(player);
                continue;
            }
            final Map<Long, SentChunk> chunks = SENT.get(player);
            if (chunks == null) continue;
            final ServerLevel level = player.level();
            final Iterator<Map.Entry<Long, SentChunk>> iterator = chunks.entrySet().iterator();
            while (iterator.hasNext()) {
                final Map.Entry<Long, SentChunk> entry = iterator.next();
                final ChunkPos pos = ChunkPos.unpack(entry.getKey());
                final SentChunk current = entry.getValue();
                if (current.level() != level || !player.getChunkTrackingView().contains(pos)) {
                    iterator.remove();
                    continue;
                }
                if (near(player, pos)) {
                    if (current.representation() == Representation.MESH) {
                        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
                        if (chunk != null) {
                            player.connection.send(new ClientboundLevelChunkWithLightPacket(
                                    chunk, level.getLightEngine(), null, null));
                            StreamingMetrics.fullSent();
                            StreamingMetrics.promotion();
                            ServerPlayNetworking.send(player, new MeshControlPayload(
                                    pos.x(), pos.z(), current.revision(), true, 0));
                            entry.setValue(new SentChunk(level, Representation.FULL, -1));
                        }
                    } else if (current.demotionAtTick() > 0) {
                        ServerPlayNetworking.send(player, new MeshControlPayload(
                                pos.x(), pos.z(), current.revision(), true, 0));
                        final Map<Long, Long> ready = READY.get(player);
                        if (ready != null) ready.remove(pos.pack());
                        entry.setValue(new SentChunk(level, Representation.FULL, -1));
                    }
                    continue;
                }
                final WorldMeshes world = WORLDS.computeIfAbsent(level, ignored -> new WorldMeshes());
                if (current.representation() == Representation.MESH
                        && current.revision() == world.revision(pos.pack())) continue;
                if (current.representation() == Representation.FULL && current.demotionAtTick() > 0
                        && current.revision() == world.revision(pos.pack())) {
                    final Map<Long, Long> ready = READY.get(player);
                    if (ready != null && ready.getOrDefault(pos.pack(), -1L) == current.revision()) {
                        player.connection.send(new ClientboundForgetLevelChunkPacket(pos));
                        StreamingMetrics.demotion();
                        ready.remove(pos.pack());
                        entry.setValue(new SentChunk(level, Representation.MESH, current.revision(), 0,
                                current.contentHash()));
                    }
                    continue;
                }
                final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
                if (chunk == null) continue;
                final CompletableFuture<PreparedChunk> job = request(level, chunk);
                if (job == null || !job.isDone() || job.isCompletedExceptionally()) continue;
                final PreparedChunk prepared = job.getNow(null);
                if (prepared == null || prepared.revision() != world.revision(pos.pack())) continue;
                if (current.representation() == Representation.MESH
                        && current.contentHash() == prepared.contentHash()) {
                    entry.setValue(new SentChunk(level, Representation.MESH, prepared.revision(), 0,
                            prepared.contentHash()));
                    continue;
                }
                sendMesh(player, pos, prepared);
                if (current.representation() == Representation.FULL) {
                    entry.setValue(new SentChunk(level, Representation.FULL, prepared.revision(),
                            server.getTickCount() + 1, prepared.contentHash()));
                } else {
                    entry.setValue(new SentChunk(level, Representation.MESH, prepared.revision(), 0,
                            prepared.contentHash()));
                }
            }
        }
        if (server.getTickCount() % 1200 == 0) {
            StreamingMetrics.report(workers == null ? 0 : workers.getQueue().size());
        }
    }

    private static boolean enabled(final ServerPlayer player) {
        return CAPABLE.containsKey(player) && ServerPlayNetworking.canSend(player, MeshPayload.TYPE)
                && ServerPlayNetworking.canSend(player, MeshControlPayload.TYPE);
    }

    private static boolean near(final ServerPlayer player, final ChunkPos pos) {
        final ChunkPos center = player.chunkPosition();
        final int dx = pos.x() - center.x();
        final int dz = pos.z() - center.z();
        if (Math.abs(dx) > 2 || Math.abs(dz) > 2) return false;
        final double localX = player.getX() - center.x() * 16.0;
        final double localZ = player.getZ() - center.z() * 16.0;
        final boolean xReady = Math.abs(dx) <= 1 || dx == 2 && localX >= 10 || dx == -2 && localX <= 6;
        final boolean zReady = Math.abs(dz) <= 1 || dz == 2 && localZ >= 10 || dz == -2 && localZ <= 6;
        return xReady && zReady;
    }

    private static CompletableFuture<PreparedChunk> request(final ServerLevel level, final LevelChunk chunk) {
        final ThreadPoolExecutor executor = workers;
        if (executor == null) return null;
        final WorldMeshes world = WORLDS.computeIfAbsent(level, ignored -> new WorldMeshes());
        final long key = chunk.getPos().pack();
        final long revision = world.revision(key);
        final CacheEntry existing = world.cache.get(key);
        if (existing != null && existing.revision() == revision && !existing.future().isCompletedExceptionally())
            return existing.future();
        if (existing != null) world.cache.remove(key);
        if (executor.getQueue().remainingCapacity() == 0 || snapshotNanos >= SNAPSHOT_BUDGET_NANOS) return null;
        final long snapshotStart = System.nanoTime();
        final SectionSnapshot[] snapshot = snapshot(level, chunk);
        snapshotNanos += System.nanoTime() - snapshotStart;
        StreamingMetrics.snapshot(System.nanoTime() - snapshotStart);
        final ChunkPos pos = chunk.getPos();
        final Path cacheFile = PersistentMeshCache.fileFor(level, pos);
        try {
            final CompletableFuture<PreparedChunk> future = CompletableFuture.supplyAsync(
                    () -> {
                        final long jobStart = System.nanoTime();
                        final byte[] fingerprint = fingerprint(snapshot);
                        final PersistentMeshCache.StoredChunk stored = PersistentMeshCache.load(
                                cacheFile, pos, fingerprint, revision);
                        if (stored != null) {
                            StreamingMetrics.meshJob(System.nanoTime() - jobStart, true);
                            return new PreparedChunk(revision, stored.sectionCount(), stored.payloads());
                        }
                        final PreparedChunk prepared = mesh(pos, chunk.getMinSectionY(), revision, snapshot);
                        PersistentMeshCache.save(cacheFile, pos, fingerprint,
                                new PersistentMeshCache.StoredChunk(prepared.sectionCount(), prepared.payloads()));
                        StreamingMetrics.meshJob(System.nanoTime() - jobStart, false);
                        return prepared;
                    }, executor);
            future.exceptionally(error -> {
                LOGGER.error("Failed to mesh chunk {}", pos, error);
                return null;
            });
            world.cache.put(key, new CacheEntry(revision, future));
            return future;
        } catch (final RejectedExecutionException exception) {
            return null;
        }
    }

    private static void sendMesh(final ServerPlayer player, final ChunkPos pos, final PreparedChunk prepared) {
        if (prepared == null) return;
        ServerPlayNetworking.send(player, new MeshControlPayload(pos.x(), pos.z(),
                prepared.revision(), false, prepared.sectionCount()));
        for (final MeshPayload payload : prepared.payloads()) ServerPlayNetworking.send(player, payload);
        StreamingMetrics.meshSent(player.level(), pos, prepared.revision(),
                prepared.sectionCount(), prepared.payloads());
    }

    private static SectionSnapshot[] snapshot(final ServerLevel level, final LevelChunk chunk) {
        final LevelChunkSection[] sections = chunk.getSections();
        final SectionSnapshot[] snapshots = new SectionSnapshot[sections.length];
        final ChunkPos pos = chunk.getPos();
        final LevelChunk west = level.getChunkSource().getChunkNow(pos.x() - 1, pos.z());
        final LevelChunk east = level.getChunkSource().getChunkNow(pos.x() + 1, pos.z());
        final LevelChunk north = level.getChunkSource().getChunkNow(pos.x(), pos.z() - 1);
        final LevelChunk south = level.getChunkSource().getChunkNow(pos.x(), pos.z() + 1);
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final int[] halo = new int[GreedyMesher.INPUT_SIZE];
            final int[] faceProperties = new int[6 * 4096];
            final List<MeshPayload.ModelBlock> models = new ArrayList<>();
            final LevelChunkSection section = sections[sectionIndex];
            if (!section.hasOnlyAir()) {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    final BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;
                    final int id = material(state);
                    if (id > 0) {
                        halo[GreedyMesher.index(x, y, z)] = id;
                    } else {
                        final BlockPos worldPos = new BlockPos(pos.x() * 16 + x,
                                (chunk.getMinSectionY() + sectionIndex) * 16 + y, pos.z() * 16 + z);
                        final int faces = fluidFaces(chunk, west, east, north, south, worldPos, state);
                        if (faces == 0 && state.getRenderShape() == RenderShape.INVISIBLE
                                && x > 0 && x < 15 && z > 0 && z < 15) continue;
                        models.add(new MeshPayload.ModelBlock(y << 8 | z << 4 | x, Block.getId(state),
                                light(level, worldPos), biome(level, worldPos), faces,
                                faces == 0 ? 0 : fluidHeights(level, worldPos, state.getFluidState())));
                    }
                }
            }
            copyHorizontalHalo(halo, west, sectionIndex, -1, 0);
            copyHorizontalHalo(halo, east, sectionIndex, 16, 0);
            copyHorizontalHalo(halo, north, sectionIndex, -1, 2);
            copyHorizontalHalo(halo, south, sectionIndex, 16, 2);
            copyVerticalHalo(halo, sections, sectionIndex - 1, -1);
            copyVerticalHalo(halo, sections, sectionIndex + 1, 16);
            if (!section.hasOnlyAir()) {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    if (halo[GreedyMesher.index(x, y, z)] == 0) continue;
                    final BlockPos worldPos = new BlockPos(pos.x() * 16 + x,
                            (chunk.getMinSectionY() + sectionIndex) * 16 + y, pos.z() * 16 + z);
                    final int cell = y << 8 | z << 4 | x;
                    for (int direction = 0; direction < 6; direction++) {
                        final Direction side = DIRECTIONS[direction];
                        if (halo[GreedyMesher.index(x + side.getStepX(), y + side.getStepY(),
                                z + side.getStepZ())] != 0) continue;
                        final BlockPos outside = worldPos.relative(side);
                        faceProperties[direction * 4096 + cell] = biome(level, worldPos) << 8
                                | light(level, outside);
                    }
                }
            }
            snapshots[sectionIndex] = new SectionSnapshot(halo, faceProperties, List.copyOf(models));
        }
        return snapshots;
    }

    private static int material(final BlockState state) {
        return state.isSolidRender() && !state.hasBlockEntity() ? Block.getId(state) : 0;
    }

    private static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};

    private static int light(final ServerLevel level, final BlockPos pos) {
        return level.getBrightness(LightLayer.SKY, pos) << 4 | level.getBrightness(LightLayer.BLOCK, pos);
    }

    private static int biome(final ServerLevel level, final BlockPos pos) {
        return Math.max(0, level.registryAccess().lookupOrThrow(Registries.BIOME).getId(level.getBiome(pos).value()));
    }

    private static int fluidFaces(final LevelChunk center, final LevelChunk west, final LevelChunk east,
                                  final LevelChunk north, final LevelChunk south,
                                  final BlockPos pos, final BlockState state) {
        if (state.getFluidState().isEmpty()) return 0;
        int visible = 0;
        for (int direction = 0; direction < 6; direction++) {
            final Direction side = DIRECTIONS[direction];
            final BlockPos adjacent = pos.relative(side);
            final LevelChunk chunk = side == Direction.WEST && (pos.getX() & 15) == 0 ? west
                    : side == Direction.EAST && (pos.getX() & 15) == 15 ? east
                    : side == Direction.NORTH && (pos.getZ() & 15) == 0 ? north
                    : side == Direction.SOUTH && (pos.getZ() & 15) == 15 ? south : center;
            if (chunk != null && chunk.getBlockState(adjacent).getFluidState().getType()
                    != state.getFluidState().getType()) visible |= 1 << direction;
        }
        return visible;
    }

    private static int fluidHeights(final ServerLevel level, final BlockPos pos, final FluidState fluid) {
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            final int dx = corner == 0 || corner == 1 ? -1 : 1;
            final int dz = corner == 0 || corner == 3 ? -1 : 1;
            final float height = fluidCorner(level, pos, fluid, dx, dz);
            packed |= Math.clamp(Math.round(height * 255), 0, 255) << (corner * 8);
        }
        return packed;
    }

    private static float fluidCorner(final ServerLevel level, final BlockPos pos, final FluidState fluid,
                                     final int dx, final int dz) {
        final BlockPos[] samples = {pos, pos.offset(dx, 0, 0), pos.offset(0, 0, dz), pos.offset(dx, 0, dz)};
        float height = 0;
        int weight = 0;
        for (final BlockPos sample : samples) {
            final float value = fluidSample(level, sample, fluid);
            if (value >= 1) return 1;
            if (value < 0) continue;
            final int contribution = value >= 0.8f ? 10 : 1;
            height += value * contribution;
            weight += contribution;
        }
        return weight == 0 ? fluid.getOwnHeight() : height / weight;
    }

    private static float fluidSample(final ServerLevel level, final BlockPos pos, final FluidState fluid) {
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return fluid.getOwnHeight();
        final BlockState state = chunk.getBlockState(pos);
        final FluidState sample = state.getFluidState();
        if (sample.getType() == fluid.getType()) {
            return chunk.getBlockState(pos.above()).getFluidState().getType() == fluid.getType()
                    ? 1 : sample.getOwnHeight();
        }
        return state.isSolid() ? -1 : 0;
    }

    private static void copyHorizontalHalo(final int[] halo, final LevelChunk neighbor,
                                           final int sectionIndex, final int edge, final int axis) {
        if (neighbor == null || sectionIndex >= neighbor.getSections().length) return;
        final LevelChunkSection section = neighbor.getSections()[sectionIndex];
        if (section.hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int y = 0; y < 16; y++) for (int u = 0; u < 16; u++) {
            final BlockState state = axis == 0 ? section.getBlockState(source, y, u)
                    : section.getBlockState(u, y, source);
            halo[axis == 0 ? GreedyMesher.index(edge, y, u) : GreedyMesher.index(u, y, edge)] = material(state);
        }
    }

    private static void copyVerticalHalo(final int[] halo, final LevelChunkSection[] sections,
                                         final int sectionIndex, final int edge) {
        if (sectionIndex < 0 || sectionIndex >= sections.length || sections[sectionIndex].hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            halo[GreedyMesher.index(x, edge, z)] = material(sections[sectionIndex].getBlockState(x, source, z));
        }
    }

    private static PreparedChunk mesh(final ChunkPos pos, final int minSectionY,
                                      final long revision, final SectionSnapshot[] snapshots) {
        final List<MeshPayload> payloads = new ArrayList<>();
        int sectionCount = 0;
        for (int sectionIndex = 0; sectionIndex < snapshots.length; sectionIndex++) {
            final SectionSnapshot snapshot = snapshots[sectionIndex];
            final List<GreedyMesher.Quad> geometry = GreedyMesher.mesh(snapshot.halo(),
                    (direction, x, y, z) -> snapshot.faceProperties()[direction * 4096
                            + (y << 8 | z << 4 | x)]);
            final List<MeshPayload.ModelBlock> models = snapshots[sectionIndex].models();
            if (geometry.isEmpty() && models.isEmpty()) continue;
            sectionCount++;
            final List<MeshPayload.Quad> quads = new ArrayList<>(geometry.size());
            for (final GreedyMesher.Quad quad : geometry) {
                quads.add(new MeshPayload.Quad(quad.material(), quad.direction(), quad.x(), quad.y(),
                        quad.z(), quad.width(), quad.height(), quad.property() & 255,
                        quad.property() >>> 8, cornerLights(snapshot, quad), cornerAo(snapshot, quad)));
            }
            final int parts = Math.max((quads.size() + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS,
                    (models.size() + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS);
            for (int part = 0; part < parts; part++) {
                final int quadStart = Math.min(part * MeshPayload.MAX_QUADS, quads.size());
                final int modelStart = Math.min(part * MeshPayload.MAX_QUADS, models.size());
                payloads.add(new MeshPayload(pos.x(), pos.z(), minSectionY + sectionIndex, revision,
                        part, part == parts - 1,
                        List.copyOf(quads.subList(quadStart, Math.min(quadStart + MeshPayload.MAX_QUADS, quads.size()))),
                        List.copyOf(models.subList(modelStart,
                                Math.min(modelStart + MeshPayload.MAX_QUADS, models.size())))));
            }
        }
        return new PreparedChunk(revision, sectionCount, List.copyOf(payloads));
    }

    private static int cornerLights(final SectionSnapshot snapshot, final GreedyMesher.Quad quad) {
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            final int column = corner == 0 || corner == 1 ? 0 : quad.width();
            final int row = corner == 0 || corner == 3 ? 0 : quad.height();
            packed |= cornerLight(snapshot, quad, column, row) << (corner * 8);
        }
        return packed;
    }

    private static int cornerLight(final SectionSnapshot snapshot, final GreedyMesher.Quad quad,
                                   final int column, final int row) {
        final int axis = quad.direction() / 2;
        final int u = (axis + 1) % 3;
        final int v = (axis + 2) % 3;
        final int[] origin = {quad.x(), quad.y(), quad.z()};
        final int[] cell = origin.clone();
        cell[axis] -= (quad.direction() & 1) == 0 ? 0 : 1;
        int sky = 0;
        int block = 0;
        int count = 0;
        for (int du = -1; du <= 0; du++) for (int dv = -1; dv <= 0; dv++) {
            cell[u] = origin[u] + column + du;
            cell[v] = origin[v] + row + dv;
            if (cell[u] < 0 || cell[u] > 15 || cell[v] < 0 || cell[v] > 15) continue;
            if (snapshot.halo()[GreedyMesher.index(cell[0], cell[1], cell[2])] == 0) continue;
            final int outside = cell[axis] + ((quad.direction() & 1) == 0 ? -1 : 1);
            cell[axis] = outside;
            final boolean exposed = snapshot.halo()[GreedyMesher.index(cell[0], cell[1], cell[2])] == 0;
            cell[axis] -= (quad.direction() & 1) == 0 ? -1 : 1;
            if (!exposed) continue;
            final int property = snapshot.faceProperties()[quad.direction() * 4096
                    + (cell[1] << 8 | cell[2] << 4 | cell[0])];
            sky += property >>> 4 & 15;
            block += property & 15;
            count++;
        }
        if (count == 0) return quad.property() & 255;
        return Math.round((float) sky / count) << 4 | Math.round((float) block / count);
    }

    private static int cornerAo(final SectionSnapshot snapshot, final GreedyMesher.Quad quad) {
        final int axis = quad.direction() / 2;
        final int u = (axis + 1) % 3;
        final int v = (axis + 2) % 3;
        final int[] origin = {quad.x(), quad.y(), quad.z()};
        final int outside = origin[axis] + ((quad.direction() & 1) == 0 ? -1 : 0);
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            final boolean highU = corner == 2 || corner == 3;
            final boolean highV = corner == 1 || corner == 2;
            final int insideU = origin[u] + (highU ? quad.width() - 1 : 0);
            final int insideV = origin[v] + (highV ? quad.height() - 1 : 0);
            final int outsideU = insideU + (highU ? 1 : -1);
            final int outsideV = insideV + (highV ? 1 : -1);
            final int[] sample = origin.clone();
            sample[axis] = outside;
            sample[u] = outsideU;
            sample[v] = insideV;
            int shade = opaque(snapshot.halo(), sample) ? 1 : 0;
            sample[u] = insideU;
            sample[v] = outsideV;
            shade += opaque(snapshot.halo(), sample) ? 1 : 0;
            sample[u] = outsideU;
            shade += opaque(snapshot.halo(), sample) ? 1 : 0;
            packed |= shade << (corner * 2);
        }
        return packed;
    }

    private static boolean opaque(final int[] halo, final int[] coordinates) {
        return halo[GreedyMesher.index(coordinates[0], coordinates[1], coordinates[2])] > 0;
    }

    private static byte[] fingerprint(final SectionSnapshot[] snapshots) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            hash(digest, MeshCapabilitiesPayload.PROTOCOL);
            for (final SectionSnapshot snapshot : snapshots) {
                for (final int value : snapshot.halo()) hash(digest, value);
                for (final int value : snapshot.faceProperties()) hash(digest, value);
                hash(digest, snapshot.models().size());
                for (final MeshPayload.ModelBlock model : snapshot.models()) {
                    hash(digest, model.position());
                    hash(digest, model.stateId());
                    hash(digest, model.light());
                    hash(digest, model.biomeId());
                    hash(digest, model.fluidFaces());
                    hash(digest, model.fluidHeights());
                }
            }
            return digest.digest();
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void hash(final MessageDigest digest, final int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static long contentHash(final int sectionCount, final List<MeshPayload> payloads) {
        long value = 0xcbf29ce484222325L ^ sectionCount;
        for (final MeshPayload payload : payloads) {
            value = (value ^ payload.sectionY()) * 0x100000001b3L;
            value = (value ^ payload.part()) * 0x100000001b3L;
            value = (value ^ (payload.last() ? 1 : 0)) * 0x100000001b3L;
            value = (value ^ payload.quads().hashCode()) * 0x100000001b3L;
            value = (value ^ payload.models().hashCode()) * 0x100000001b3L;
        }
        return value;
    }

    private enum Representation { FULL, MESH }
    private record SentChunk(ServerLevel level, Representation representation, long revision,
                             long demotionAtTick, long contentHash) {
        private SentChunk(final ServerLevel level, final Representation representation, final long revision) {
            this(level, representation, revision, 0, 0);
        }
    }
    private record SectionSnapshot(int[] halo, int[] faceProperties, List<MeshPayload.ModelBlock> models) { }
    private record PreparedChunk(long revision, int sectionCount, List<MeshPayload> payloads, long contentHash) {
        private PreparedChunk(final long revision, final int sectionCount, final List<MeshPayload> payloads) {
            this(revision, sectionCount, payloads, Meshy.contentHash(sectionCount, payloads));
        }
    }
    private record CacheEntry(long revision, CompletableFuture<PreparedChunk> future) { }

    private static final class WorldMeshes {
        private long nextRevision = 1;
        private final Map<Long, Long> revisions = new HashMap<>();
        private final LinkedHashMap<Long, CacheEntry> cache = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<Long, CacheEntry> eldest) {
                return this.size() > CACHE_LIMIT;
            }
        };

        private long revision(final long key) {
            return this.revisions.getOrDefault(key, 0L);
        }

        private void invalidate(final long key) {
            this.revisions.put(key, this.nextRevision++);
            this.cache.remove(key);
        }
    }
}
