package me.lilyorb.meshy;

import java.util.HashMap;
import me.lilyorb.meshy.server.SectionDelta;
import me.lilyorb.meshy.server.QueuedMeshJob;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import me.lilyorb.meshy.network.MeshAuditResultPayload;
import me.lilyorb.meshy.network.MeshBatchPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.server.cache.PersistentMeshCache;
import me.lilyorb.meshy.server.StreamingMetrics;
import me.lilyorb.meshy.server.MeshParityCommand;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import me.lilyorb.meshy.server.MeshGeneration;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Meshy implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy");
    private static final int CACHE_LIMIT = 256;
    private static final long SNAPSHOT_BUDGET_NANOS = 2_000_000;
    private static final Map<ServerLevel, WorldMeshes> WORLDS = new WeakHashMap<>();
    private static final Map<ServerPlayer, Map<Long, SentChunk>> SENT = new WeakHashMap<>();
    private static final Map<ServerPlayer, Boolean> CAPABLE = new WeakHashMap<>();
    private static final Map<ServerPlayer, Map<Long, Long>> READY = new WeakHashMap<>();
    private static final Map<ServerLevel, Set<Long>> LIGHT_DIRTY = new ConcurrentHashMap<>();
    private static ThreadPoolExecutor workers;
    private static long snapshotNanos;
    private static long nextTicket;

    @Override
    public void onInitialize() {
        MeshyConfig.load();
        PayloadTypeRegistry.clientboundPlay().register(MeshBatchPayload.TYPE, MeshBatchPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MeshAuditRequestPayload.TYPE, MeshAuditRequestPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MeshAuditMeshPayload.TYPE, MeshAuditMeshPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MeshAuditResultPayload.TYPE, MeshAuditResultPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MeshControlPayload.TYPE, MeshControlPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MeshCapabilitiesPayload.TYPE, MeshCapabilitiesPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MeshReadyPayload.TYPE, MeshReadyPayload.CODEC);
        MeshParityCommand.register();
        BandwidthDebug.register();
        ServerPlayNetworking.registerGlobalReceiver(MeshReadyPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    final ServerPlayer player = context.player();
                    final long key = ChunkPos.pack(payload.chunkX(), payload.chunkZ());
                    final SentChunk current = SENT.getOrDefault(player, Map.of()).get(key);
                    if (current != null && current.level() == player.level() && current.representation() == Representation.FULL
                            && current.ticket() == payload.ticket() && current.revision() == payload.revision()) {
                        READY.computeIfAbsent(player, ignored -> new HashMap<>()).put(key, payload.ticket());
                    }
                }));
        ServerPlayNetworking.registerGlobalReceiver(MeshCapabilitiesPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    if (!MeshyConfig.enabled("streaming") || payload.protocol() != MeshCapabilitiesPayload.PROTOCOL
                            || !payload.rendererAvailable()) return;
                    final ServerPlayer player = context.player();
                    if (CAPABLE.putIfAbsent(player, true) != null) return;
                    LOGGER.debug("Enabled Meshy protocol {} for {}", MeshCapabilitiesPayload.PROTOCOL,
                            player.getName().getString());
                    final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
                    player.getChunkTrackingView().forEach(pos -> {
                        if (player.connection.chunkSender.isPending(pos.pack())) return;
                        final LevelChunk chunk = player.level().getChunkSource().getChunkNow(pos.x(), pos.z());
                        if (chunk == null) return;
                        chunks.putIfAbsent(pos.pack(), new SentChunk(player.level(), Representation.FULL, -1));
                    });
                }));
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, _) -> neighborsChanged(level, chunk.getPos()));
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> neighborsChanged(level, chunk.getPos()));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            BandwidthDebug.onStart(server);
            final int count = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
            workers = new ThreadPoolExecutor(count, count, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(count * 2), task -> {
                        final Thread thread = new Thread(task, "Meshy mesher");
                        thread.setDaemon(true);
                        return thread;
                    });
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> {
            BandwidthDebug.close();
            if (workers != null) {
                for (final Runnable pending : workers.shutdownNow()) {
                    if (pending instanceof final QueuedMeshJob<?> job) job.cancel(false);
                }
                workers = null;
            }
            WORLDS.clear();
            SENT.clear();
            CAPABLE.clear();
            READY.clear();
            LIGHT_DIRTY.clear();
            PersistentMeshCache.clear();
            MeshParityCommand.clear();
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
        if (disabled(player) || near(player, chunk.getPos())
                || chunk.getSections().length > MeshPayload.MAX_SECTIONS) return true;
        final var world = WORLDS.get(player.level());
        final var existing = world == null ? null : world.cache.get(chunk.getPos().pack());
        if (existing != null && existing.future().isCompletedExceptionally()) return true;
        final CompletableFuture<PreparedChunk> job = request(player.level(), chunk);
        return job != null && job.isDone() && !job.isCompletedExceptionally();
    }

    public static CompletableFuture<PreparedChunk> prepareAuditChunk(final ServerPlayer player,
                                                                      final LevelChunk chunk) {
        if (disabled(player)) return null;
        return request(player.level(), chunk, true);
    }

    public static long auditRevision(final ServerLevel level, final ChunkPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        return world == null ? 0 : world.revision(pos.pack());
    }

    public static boolean sendChunkData(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        if (disabled(player)) return false;
        final ChunkPos pos = chunk.getPos();
        final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
        final var ready = READY.get(player);
        if (ready != null) ready.remove(pos.pack());
        final boolean nearby = near(player, pos);
        final CompletableFuture<PreparedChunk> job = nearby || chunk.getSections().length > MeshPayload.MAX_SECTIONS
                ? null : request(level, chunk);
        final PreparedChunk prepared = job == null || !job.isDone() || job.isCompletedExceptionally()
                ? null : job.getNow(null);
        if (prepared == null || prepared.revision() != auditRevision(level, pos)) {
            final SentChunk previous = chunks.put(pos.pack(), new SentChunk(level, Representation.FULL, -1));
            StreamingMetrics.fullSent();
            if (previous != null && previous.level() == level) sendUnload(player, pos, previous);
            if (nearby && previous != null && previous.representation() == Representation.FULL
                    && previous.ticket() == 0 && previous.level() == level) {
                LOGGER.debug("Vanilla resent nearby chunk {} to {} while Meshy tracking still marked it FULL",
                        pos, player.getName().getString());
            }
            return false;
        }
        final List<MeshBatchPayload> batches = sendMesh(player, pos, SectionDelta.full(prepared), 0);
        final ClientboundLightUpdatePacket light = sendLight(player, level, pos, false);
        BandwidthDebug.remote(level, chunk, batches, light);
        chunks.put(pos.pack(), new SentChunk(level, Representation.MESH, prepared.revision(), 0,
                new SectionDelta.Base(prepared)));
        return true;
    }

    public static void dropChunk(final ServerPlayer player, final ChunkPos pos) {
        final Map<Long, SentChunk> chunks = SENT.get(player);
        if (chunks == null) return;
        if (player.getChunkTrackingView().contains(pos)) {
            final SentChunk current = chunks.get(pos.pack());
            if (current != null && current.level() == player.level()
                    && current.representation() == Representation.MESH) {
                BandwidthDebug.light(sendLight(player, player.level(), pos, true));
            }
            return;
        }
        final SentChunk previous = chunks.remove(pos.pack());
        final Map<Long, Long> ready = READY.get(player);
        if (ready != null) ready.remove(pos.pack());
        sendUnload(player, pos, previous);
    }

    private static void sendUnload(final ServerPlayer player, final ChunkPos pos, final SentChunk previous) {
        if (previous == null || disabled(player) || previous.representation() != Representation.MESH
                && previous.ticket() == 0) return;
        sendControl(player, new MeshControlPayload(pos.x(), pos.z(), previous.revision(), true, 0));
    }

    private static void sendControl(final ServerPlayer player, final MeshControlPayload packet) {
        ServerPlayNetworking.send(player, packet);
        BandwidthDebug.control(packet);
        StreamingMetrics.unload();
    }

    public static void blockChanged(final ServerLevel level, final BlockPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        final int minX = (pos.getX() - 1) >> 4;
        final int maxX = (pos.getX() + 1) >> 4;
        final int minZ = (pos.getZ() - 1) >> 4;
        final int maxZ = (pos.getZ() + 1) >> 4;
        for (int adjacentX = minX; adjacentX <= maxX; adjacentX++) {
            for (int adjacentZ = minZ; adjacentZ <= maxZ; adjacentZ++) {
                world.invalidate(ChunkPos.pack(adjacentX, adjacentZ));
            }
        }
    }

    public static void lightChanged(final ServerLevel level, final SectionPos section) {
        final long key = ChunkPos.pack(section.x(), section.z());
        LIGHT_DIRTY.compute(level, (_, dirty) -> {
            if (dirty == null) dirty = new HashSet<>();
            dirty.add(key);
            return dirty;
        });
    }

    private static void applyLightChanges() {
        for (final ServerLevel level : LIGHT_DIRTY.keySet()) {
            final Set<Long> dirty = LIGHT_DIRTY.remove(level);
            final WorldMeshes world = WORLDS.get(level);
            if (dirty == null || world == null) continue;
            final Set<Long> affected = new HashSet<>();
            for (final long key : dirty) {
                final ChunkPos pos = ChunkPos.unpack(key);
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                    affected.add(ChunkPos.pack(pos.x() + dx, pos.z() + dz));
                }
            }
            for (final long key : affected) world.invalidate(key);
        }
    }

    private static void neighborsChanged(final ServerLevel level, final ChunkPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            world.invalidate(ChunkPos.pack(pos.x() + dx, pos.z() + dz));
        }
    }

    private static void tick(final MinecraftServer server) {
        BandwidthDebug.tick();
        applyLightChanges();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (disabled(player)) {
                SENT.remove(player);
                READY.remove(player);
                continue;
            }
            final Map<Long, SentChunk> chunks = SENT.get(player);
            if (chunks == null) continue;
            final ServerLevel level = player.level();
            final var view = player.getChunkTrackingView();
            final ChunkPos center = player.chunkPosition();
            final double localX = player.getX() - center.x() * 16.0;
            final double localZ = player.getZ() - center.z() * 16.0;
            final WorldMeshes world = WORLDS.computeIfAbsent(level, ignored -> new WorldMeshes());
            final Iterator<Map.Entry<Long, SentChunk>> iterator = chunks.entrySet().iterator();
            while (iterator.hasNext()) {
                final Map.Entry<Long, SentChunk> entry = iterator.next();
                final Long key = entry.getKey();
                final SentChunk current = entry.getValue();
                if (current.level() != level) {
                    final var ready = READY.get(player);
                    if (ready != null) ready.remove(entry.getKey());
                    iterator.remove();
                    continue;
                }
                final int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
                if (!view.contains(x, z)) {
                    sendUnload(player, ChunkPos.unpack(key), current);
                    final Map<Long, Long> ready = READY.get(player);
                    if (ready != null) ready.remove(key);
                    iterator.remove();
                    continue;
                }
                final boolean nearby = me.lilyorb.meshy.server.NearRange.full(
                        x - center.x(), z - center.z(), localX, localZ);
                if (nearby && current.representation() == Representation.FULL && current.ticket() == 0) continue;
                if (!nearby && current.representation() == Representation.MESH
                        && current.revision() == world.revisions.currentTracked(key)) continue;
                final ChunkPos pos = ChunkPos.unpack(key);
                if (nearby) {
                    final MeshControlPayload mcp = new MeshControlPayload(
                            pos.x(), pos.z(), current.revision(), true, 0);
                    if (current.representation() == Representation.MESH) {
                        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
                        if (chunk != null) {
                            sendFull(player, level, chunk);
                            StreamingMetrics.fullSent();
                            StreamingMetrics.promotion();
                            sendControl(player, mcp);
                            entry.setValue(new SentChunk(level, Representation.FULL, -1));
                        }
                    } else if (current.ticket() > 0) {
                        sendControl(player, mcp);
                        final Map<Long, Long> ready = READY.get(player);
                        if (ready != null) ready.remove(pos.pack());
                        entry.setValue(new SentChunk(level, Representation.FULL, -1));
                    }
                    continue;
                }
                final boolean waiting = current.ticket() != 0;
                if (waiting) {
                    final Map<Long, Long> ready = READY.get(player);
                    if (ready == null || ready.getOrDefault(pos.pack(), -1L) != current.ticket()) continue;
                    if (current.revision() == world.revision(pos.pack())) {
                        finishDemotion(player, level, pos);
                        entry.setValue(new SentChunk(level, Representation.MESH, current.revision(), 0, current.sent()));
                        continue;
                    }
                }
                final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
                if (chunk == null) continue;
                final CompletableFuture<PreparedChunk> job = request(level, chunk);
                if (job == null || !job.isDone()) continue;
                if (job.isCompletedExceptionally()) {
                    if (current.representation() == Representation.MESH || current.ticket() != 0) {
                        sendFull(player, level, chunk);
                        sendUnload(player,pos,current);
                        if (waiting) READY.get(player).remove(pos.pack());
                        entry.setValue(new SentChunk(level,Representation.FULL,-1));
                        StreamingMetrics.fullSent();
                    }
                    continue;
                }
                final PreparedChunk prepared = job.getNow(null);
                if (prepared == null || prepared.revision() != world.revision(pos.pack())) continue;
                final boolean begin = current.representation() == Representation.FULL && !waiting;
                final SectionDelta delta = begin || current.sent() == null || !MeshyConfig.enabled("section_deltas")
                        ? SectionDelta.full(prepared) : current.sent().changes(prepared);
                final long ticket = begin ? ++nextTicket : 0;
                if (delta.sections() != 0) {
                    BandwidthDebug.updates(sendMesh(player, pos, delta, ticket), begin || waiting);
                }
                if (waiting) finishDemotion(player, level, pos);
                entry.setValue(new SentChunk(level, begin ? Representation.FULL : Representation.MESH,
                        prepared.revision(), ticket, delta.sent(prepared)));
            }
        }
        if (server.getTickCount() % 100 == 0) {
            WORLDS.forEach((level, world) -> {
                final Set<Long> live = new HashSet<>();
                SENT.values().forEach(chunks -> chunks.forEach((key, state) -> {
                    if (state.level() == level && (state.representation() == Representation.MESH
                            || state.ticket() != 0)) live.add(key);
                }));
                world.cache.entrySet().removeIf(entry -> entry.getValue().future().isDone()
                        && !live.contains(entry.getKey()) && server.getTickCount() - entry.getValue().created() >= 100);
                live.addAll(world.cache.keySet());
                world.revisions.retain(live);
            });
        }
        if (server.getTickCount() % 1200 == 0) {
            StreamingMetrics.report(workers == null ? 0 : workers.getQueue().size());
        }
    }

    private static boolean disabled(final ServerPlayer player) {
        return !CAPABLE.containsKey(player) || !ServerPlayNetworking.canSend(player, MeshBatchPayload.TYPE)
                || !ServerPlayNetworking.canSend(player, MeshControlPayload.TYPE);
    }

    private static boolean near(final ServerPlayer player, final ChunkPos pos) {
        final ChunkPos center = player.chunkPosition();
        final int dx = pos.x() - center.x();
        final int dz = pos.z() - center.z();
        return me.lilyorb.meshy.server.NearRange.full(dx, dz,
                player.getX() - center.x() * 16.0, player.getZ() - center.z() * 16.0);
    }

    private static CompletableFuture<PreparedChunk> request(final ServerLevel level, final LevelChunk chunk) {
        return request(level, chunk, false);
    }

    private static CompletableFuture<PreparedChunk> request(final ServerLevel level, final LevelChunk chunk,
                                                             final boolean audit) {
        final ThreadPoolExecutor executor = workers;
        if (executor == null || chunk.getSections().length > MeshPayload.MAX_SECTIONS) return null;
        final WorldMeshes world = WORLDS.computeIfAbsent(level, ignored -> new WorldMeshes());
        final long key = chunk.getPos().pack();
        final long revision = world.revisions.observe(key);
        final CacheEntry existing = world.cache.get(key);
        if (existing != null && existing.revision() == revision) return existing.future();
        if (existing != null) {
            world.cache.remove(key);
            existing.future().cancel(false);
        }
        if (executor.getQueue().remainingCapacity() == 0
                || !audit && snapshotNanos >= SNAPSHOT_BUDGET_NANOS) return null;
        final long snapshotStart = System.nanoTime();
        final SectionSnapshot[] snapshot = MeshGeneration.snapshot(level, chunk);
        final long elapsed = System.nanoTime() - snapshotStart;
        snapshotNanos += elapsed;
        StreamingMetrics.snapshot(elapsed);
        if (world.revision(key) != revision) return null;
        final ChunkPos pos = chunk.getPos();
        final Path cacheFile = MeshyConfig.enabled("persistent_cache")
                ? PersistentMeshCache.fileFor(level, pos) : null;
        final int minSectionY = chunk.getMinSectionY();
        final boolean surfaces = MeshyConfig.enabled("surface_encoding");
        try {
            final CompletableFuture<PreparedChunk> future = QueuedMeshJob.submit(executor,
                    () -> {
                        final long jobStart = System.nanoTime();
                        if (cacheFile == null) {
                            final var generated = MeshGeneration.mesh(pos, minSectionY, revision, snapshot).compact(surfaces ? snapshot : null);
                            StreamingMetrics.meshJob(System.nanoTime() - jobStart, false);
                            return generated;
                        }
                        final byte[] fingerprint = MeshGeneration.fingerprint(snapshot, minSectionY);
                        final PersistentMeshCache.StoredChunk stored = PersistentMeshCache.load(
                                cacheFile, pos, fingerprint, revision);
                        if (stored != null && stored.sectionCount() == snapshot.length
                                && stored.payloads().getFirst().sectionY() == minSectionY) {
                            final var loaded = new PreparedChunk(revision, stored.sectionCount(), stored.payloads()).compact(surfaces ? snapshot : null);
                            StreamingMetrics.meshJob(System.nanoTime() - jobStart, true);
                            return loaded;
                        }
                        final PreparedChunk prepared = MeshGeneration.mesh(pos, minSectionY, revision, snapshot);
                        PersistentMeshCache.save(cacheFile, pos, fingerprint,
                                new PersistentMeshCache.StoredChunk(prepared.sectionCount(), prepared.payloads()));
                        final var compact = prepared.compact(surfaces ? snapshot : null);
                        StreamingMetrics.meshJob(System.nanoTime() - jobStart, false);
                        return compact;
                    });
            future.exceptionally(error -> {
                if (!(error instanceof java.util.concurrent.CancellationException))
                    LOGGER.error("Failed to mesh chunk {}", pos, error);
                return null;
            });
            world.cache.put(key, new CacheEntry(revision, future, level.getServer().getTickCount()));
            return future;
        } catch (final RejectedExecutionException exception) {
            return null;
        }
    }

    private static void finishDemotion(final ServerPlayer player, final ServerLevel level, final ChunkPos pos) {
        final ClientboundForgetLevelChunkPacket forget = new ClientboundForgetLevelChunkPacket(pos);
        player.connection.send(forget);
        BandwidthDebug.forget(forget);
        BandwidthDebug.light(sendLight(player, level, pos, false));
        StreamingMetrics.demotion();
        READY.get(player).remove(pos.pack());
    }

    private static void sendFull(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        final var packet = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
        player.connection.send(packet);
        BandwidthDebug.extraFull(packet);
    }

    private static List<MeshBatchPayload> sendMesh(final ServerPlayer player, final ChunkPos pos,
                                                   final SectionDelta prepared, final long ticket) {
        final List<MeshBatchPayload> batches = MeshBatchPayload.split(
                prepared.base(), prepared.sections(), ticket, prepared.pieces());
        for (final MeshBatchPayload batch : batches) ServerPlayNetworking.send(player, batch);
        StreamingMetrics.meshSent(pos);
        return batches;
    }

    private static ClientboundLightUpdatePacket sendLight(final ServerPlayer player, final ServerLevel level,
                                                          final ChunkPos pos, final boolean trackedDrop) {
        final var packet = new ClientboundLightUpdatePacket(pos, level.getLightEngine(), null, null);
        player.connection.send(packet);
        StreamingMetrics.lightSent(trackedDrop);
        return packet;
    }

    private enum Representation { FULL, MESH }
    private record SentChunk(ServerLevel level, Representation representation, long revision,
                             long ticket, SectionDelta.Base sent) {
        private SentChunk(final ServerLevel level, final Representation representation, final long revision) {
            this(level, representation, revision, 0, null);
        }
    }
    private record CacheEntry(long revision, CompletableFuture<PreparedChunk> future, int created) { }

    private static final class WorldMeshes {
        private final me.lilyorb.meshy.server.RevisionLedger revisions = new me.lilyorb.meshy.server.RevisionLedger();
        private final LinkedHashMap<Long, CacheEntry> cache = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<Long, CacheEntry> eldest) {
                if (this.size() <= CACHE_LIMIT) return false;
                if (!eldest.getValue().future().isDone()) eldest.getValue().future().cancel(false);
                return true;
            }
        };

        private long revision(final long key) {
            return this.revisions.current(key);
        }

        private void invalidate(final long key) {
            this.revisions.invalidate(key);
            final CacheEntry stale = this.cache.remove(key);
            if (stale != null) stale.future().cancel(false);
        }
    }
}
