package me.lilyorb.meshy.util;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.server.DeferredRelights;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.SectionDelta;
import me.lilyorb.meshy.server.StreamingMetrics;
import me.lilyorb.meshy.server.TrackingScan;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import me.lilyorb.meshy.util.network.MeshBatch;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ChunkDelivery {
    private ChunkDelivery() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy");
    static final Map<ServerPlayer, Map<Long, SentChunk>> SENT = new WeakHashMap<>();
    static final Map<ServerPlayer, TrackingScan> CAPABLE = new WeakHashMap<>();
    static final Map<ServerPlayer, Map<Long, Long>> READY = new WeakHashMap<>();
    private static final Map<ServerPlayer, DeferredRelights<ServerLevel>> PENDING_RELIGHTS = new WeakHashMap<>();

    private static final int NEGOTIATION_TICKS = 40;
    private static final int INNER_RING_TICKS = 20;
    private static final int MAX_JOB_TICKS = 200;
    private static final int MAX_FALLBACKS_PER_TICK = 2;

    private record PendingColumn(ServerLevel level, int queuedAt, int firstJobTick) {
        PendingColumn(final ServerLevel level, final int queuedAt) {
            this(level, queuedAt, -1);
        }
    }
    private static final Map<ServerPlayer, Map<Long, PendingColumn>> WAITING = new WeakHashMap<>();

    public static void receive(final ServerPlayer player, final MeshReadyPayload payload) {
        final long key = ChunkPos.asLong(payload.chunkX(), payload.chunkZ());
        final SentChunk current = SENT.getOrDefault(player, Map.of()).get(key);
        if (current != null && current.level() == player.serverLevel() && current.representation() == Representation.FULL
                && current.ticket() == payload.ticket() && current.revision() == payload.revision()) {
            final Long old = READY.computeIfAbsent(player, ignored -> new HashMap<>()).put(key, payload.ticket());
            if (old == null || old.longValue() != payload.ticket()) wake(player);
        }
    }

    public static void receive(final ServerPlayer player, final MeshCapabilitiesPayload payload) {
        if (CAPABLE.containsKey(player)) return;
        final boolean enabled = MeshyConfig.enabled("streaming")
                && payload.protocol() == MeshCapabilitiesPayload.PROTOCOL && payload.rendererAvailable();
        CAPABLE.put(player, enabled ? new TrackingScan() : null);
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((final ServerStoppingEvent event) -> {
            SENT.clear();
            CAPABLE.clear();
            READY.clear();
            PENDING_RELIGHTS.clear();
            WAITING.clear();
        });
        MinecraftForge.EVENT_BUS.addListener((final PlayerEvent.PlayerLoggedOutEvent event) -> {
            if (event.getEntity() instanceof final ServerPlayer player) {
                forget(player);
                CAPABLE.remove(player);
            }
        });
        MinecraftForge.EVENT_BUS.addListener((final PlayerEvent.PlayerChangedDimensionEvent event) -> {
            if (event.getEntity() instanceof final ServerPlayer player) {
                final var sent = SENT.get(player);
                if (sent != null) sent.values().removeIf(value -> value.level() != player.serverLevel());
                READY.remove(player);
                PENDING_RELIGHTS.remove(player);
            }
        });
        MinecraftForge.EVENT_BUS.addListener((final PlayerEvent.Clone event) -> {
            if (event.getOriginal() instanceof final ServerPlayer old && event.getEntity() instanceof final ServerPlayer player) {
                if (CAPABLE.containsKey(old)) {
                    CAPABLE.put(player, CAPABLE.remove(old) == null ? null : new TrackingScan());
                }
                forget(old);
            }
        });
    }

    private static void forget(final ServerPlayer player) {
        SENT.remove(player);
        READY.remove(player);
        PENDING_RELIGHTS.remove(player);
        WAITING.remove(player);
    }

    public static boolean track(final ServerPlayer player, final ChunkPos pos) {
        final ServerLevel level = player.serverLevel();
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
        final var waiting = WAITING.get(player);
        if (waiting != null) waiting.remove(pos.toLong());
        final boolean negotiating = !CAPABLE.containsKey(player) && MeshyConfig.enabled("streaming")
                && me.lilyorb.meshy.Meshy.CHANNEL.isRemotePresent(player.connection.connection);
        if (chunk == null || disabled(player) && (!negotiating || near(player, pos))) {
            wake(player);
            SENT.computeIfAbsent(player, ignored -> new HashMap<>()).put(pos.toLong(), new SentChunk(level, Representation.FULL, -1));
            return false;
        }
        if (!negotiating && (near(player, pos) || chunk.getSections().length > MeshPayload.MAX_SECTIONS))
            return sendChunkData(player, level, chunk);
        WAITING.computeIfAbsent(player, ignored -> new java.util.LinkedHashMap<>()).put(pos.toLong(),
                new PendingColumn(level, level.getServer().getTickCount()));
        return true;
    }

    static void retry(final ServerPlayer player) {
        final var waiting = WAITING.get(player);
        if (waiting == null) return;
        final ChunkPos center = player.chunkPosition();
        final int now = player.serverLevel().getServer().getTickCount();
        final var order = new ArrayList<>(waiting.keySet());
        order.sort(Comparator.comparingInt(key -> distance(center, key)));
        int fallbacks = 0;
        for (final Long key : order) {
            final PendingColumn pending = waiting.get(key);
            if (pending == null) continue;
            final ServerLevel level = pending.level();
            if (level != player.serverLevel()) { waiting.remove(key); continue; }
            final ChunkPos pos = new ChunkPos(key);
            final int age = now - pending.queuedAt();
            final boolean inner = distance(center, key) <= 2;
            if (!CAPABLE.containsKey(player) && !near(player, pos)
                    && age < (inner ? INNER_RING_TICKS : NEGOTIATION_TICKS)) continue;
            final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk == null) continue;
            if (!isMeshReady(player, chunk)) {
                if (pending.firstJobTick() == -1) {
                    final var world = MeshJobs.WORLDS.get(level);
                    if (world != null && world.cache.containsKey(key))
                        waiting.put(key, new PendingColumn(level, pending.queuedAt(), now));
                }
                final boolean stalled = pending.firstJobTick() != -1
                        && now - pending.firstJobTick() >= MAX_JOB_TICKS;
                if (!(inner && age >= INNER_RING_TICKS || stalled)
                        || fallbacks >= MAX_FALLBACKS_PER_TICK) continue;
                fallbacks++;
                wake(player);
                waiting.remove(key);
                SENT.computeIfAbsent(player, ignored -> new HashMap<>()).put(key,
                        new SentChunk(level, Representation.FULL, -1));
                PlayerStreams.sendInitialFull(player, level, chunk);
                StreamingMetrics.fullSent();
                continue;
            }
            waiting.remove(key);
            if (disabled(player)) {
                SENT.computeIfAbsent(player, ignored -> new HashMap<>()).put(key,
                        new SentChunk(level, Representation.FULL, -1));
            }
            if (!sendChunkData(player, level, chunk)) PlayerStreams.sendInitialFull(player, level, chunk);
        }
        if (waiting.isEmpty()) WAITING.remove(player);
    }

    static int distance(final ChunkPos center, final long key) {
        return Math.max(Math.abs(ChunkPos.getX(key) - center.x), Math.abs(ChunkPos.getZ(key) - center.z));
    }

    static void finishDrops(final ServerPlayer player, final Map<Long, SentChunk> chunks) {
        final var lights = PENDING_RELIGHTS.remove(player);
        if (lights == null || chunks == null) return;
        lights.drain(player.serverLevel(), key -> {
            final SentChunk current = chunks.get(key);
            return current != null && current.level() == player.serverLevel()
                    && current.representation() == Representation.MESH;
        }, key -> BandwidthDebug.light(PlayerStreams.sendLight(player, player.serverLevel(), new ChunkPos(key), true)));
    }

    public static boolean isMeshReady(final ServerPlayer player, final LevelChunk chunk) {
        if (disabled(player) || near(player, chunk.getPos())
                || chunk.getSections().length > MeshPayload.MAX_SECTIONS) return true;
        final var world = MeshJobs.WORLDS.get(player.serverLevel());
        final var existing = world == null ? null : world.cache.get(chunk.getPos().toLong());
        if (existing != null && existing.future().isCompletedExceptionally()) return true;
        final CompletableFuture<PreparedChunk> job = MeshJobs.request(player.serverLevel(), chunk);
        return job != null && job.isDone() && !job.isCompletedExceptionally();
    }

    public static CompletableFuture<PreparedChunk> prepareAuditChunk(final ServerPlayer player,
                                                                      final LevelChunk chunk) {
        if (disabled(player)) return null;
        return MeshJobs.request(player.serverLevel(), chunk, true);
    }

    public static boolean sendChunkData(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        if (disabled(player)) return false;
        wake(player);
        final ChunkPos pos = chunk.getPos();
        final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
        final var ready = READY.get(player);
        if (ready != null) ready.remove(pos.toLong());
        final boolean nearby = near(player, pos);
        final CompletableFuture<PreparedChunk> job = nearby || chunk.getSections().length > MeshPayload.MAX_SECTIONS
                ? null : MeshJobs.request(level, chunk);
        final PreparedChunk prepared = job == null || !job.isDone() || job.isCompletedExceptionally()
                ? null : job.getNow(null);
        if (prepared == null || prepared.revision() != MeshJobs.auditRevision(level, pos)) {
            PlayerStreams.flushMeshes(player);
            final SentChunk previous = chunks.put(pos.toLong(), new SentChunk(level, Representation.FULL, -1));
            StreamingMetrics.fullSent();
            if (previous != null && previous.level() == level) sendUnload(player, pos, previous);
            if (nearby && previous != null && previous.representation() == Representation.FULL
                    && previous.ticket() == 0 && previous.level() == level) {
                LOGGER.debug("Vanilla resent nearby chunk {} to {} while Meshy tracking still marked it FULL",
                        pos, player.getName().getString());
            }
            return false;
        }
        final List<MeshBatch> batches = MeshBatch.split(-1, prepared.sectionCount(), 0L, prepared.payloads());
        PlayerStreams.queue(player, chunk, batches);
        StreamingMetrics.meshSent(pos);
        chunks.put(pos.toLong(), new SentChunk(level, Representation.MESH, prepared.revision(), 0,
                new SectionDelta.Base(prepared)));
        return true;
    }

    public static void dropChunk(final ServerPlayer player, final ChunkPos pos) {
        final var waiting = WAITING.get(player);
        if (waiting != null) waiting.remove(pos.toLong());
        final Map<Long, SentChunk> chunks = SENT.get(player);
        if (chunks == null) return;
        final SentChunk previous = chunks.remove(pos.toLong());
        final Map<Long, Long> ready = READY.get(player);
        if (ready != null) ready.remove(pos.toLong());
        sendUnload(player, pos, previous);
    }

    static void sendUnload(final ServerPlayer player, final ChunkPos pos, final SentChunk previous) {
        if (previous == null || disabled(player) || previous.representation() != Representation.MESH
                && previous.ticket() == 0) return;
        PlayerStreams.sendControl(player, new MeshControlPayload(pos.x, pos.z, previous.revision(), true, 0));
    }

    public static boolean disabled(final ServerPlayer player) {
        return CAPABLE.get(player) == null;
    }

    private static void wake(final ServerPlayer player) {
        final TrackingScan scan = CAPABLE.get(player);
        if (scan != null) scan.wake();
    }

    private static boolean near(final ServerPlayer player, final ChunkPos pos) {
        final ChunkPos center = player.chunkPosition();
        final int dx = pos.x - center.x;
        final int dz = pos.z - center.z;
        return me.lilyorb.meshy.server.NearRange.full(dx, dz,
                player.getX() - center.x * 16.0, player.getZ() - center.z * 16.0);
    }

    enum Representation { FULL, MESH }
    record SentChunk(ServerLevel level, Representation representation, long revision,
                     long ticket, SectionDelta.Base sent, int exitTicks) {
        SentChunk(final ServerLevel level, final Representation representation, final long revision,
                  final long ticket, final SectionDelta.Base sent) {
            this(level, representation, revision, ticket, sent, 0);
        }

        SentChunk withExitTicks(final int ticks) {
            return new SentChunk(level, representation, revision, ticket, sent, ticks);
        }

        SentChunk(final ServerLevel level, final Representation representation, final long revision) {
            this(level, representation, revision, 0, null);
        }
    }
}
