package me.lilyorb.meshy.util;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.network.CompressedMeshPayload;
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
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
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

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(MeshReadyPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    final ServerPlayer player = context.player();
                    final long key = ChunkPos.pack(payload.chunkX(), payload.chunkZ());
                    final SentChunk current = SENT.getOrDefault(player, Map.of()).get(key);
                    if (current != null && current.level() == player.level() && current.representation() == Representation.FULL
                            && current.ticket() == payload.ticket() && current.revision() == payload.revision()) {
                        final var previous = READY.computeIfAbsent(player, ignored -> new HashMap<>()).put(key, payload.ticket());
                        if (previous == null || previous.longValue() != payload.ticket()) CAPABLE.get(player).wake();
                    }
                }));
        ServerPlayNetworking.registerGlobalReceiver(MeshCapabilitiesPayload.TYPE, (payload, context) ->
                context.server().execute(() -> {
                    if (!MeshyConfig.enabled("streaming") || payload.protocol() != MeshCapabilitiesPayload.PROTOCOL
                            || !payload.rendererAvailable()) return;
                    final ServerPlayer player = context.player();
                    if (CAPABLE.putIfAbsent(player, new TrackingScan()) != null) return;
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
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> {
            SENT.clear();
            CAPABLE.clear();
            READY.clear();
            PENDING_RELIGHTS.clear();
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, _) -> {
            SENT.remove(handler.player);
            CAPABLE.remove(handler.player);
            READY.remove(handler.player);
            PENDING_RELIGHTS.remove(handler.player);
        });
    }

    static void finishDrops(final ServerPlayer player, final Map<Long, SentChunk> chunks) {
        final var lights = PENDING_RELIGHTS.remove(player);
        if (lights == null || chunks == null) return;
        lights.drain(player.level(), key -> {
            final SentChunk current = chunks.get(key);
            return current != null && current.level() == player.level()
                    && current.representation() == Representation.MESH;
        }, key -> BandwidthDebug.light(PlayerStreams.sendLight(player, player.level(), ChunkPos.unpack(key), true)));
    }

    public static boolean isMeshReady(final ServerPlayer player, final LevelChunk chunk) {
        if (disabled(player) || near(player, chunk.getPos())
                || chunk.getSections().length > MeshPayload.MAX_SECTIONS) return true;
        final var world = MeshJobs.WORLDS.get(player.level());
        final var existing = world == null ? null : world.cache.get(chunk.getPos().pack());
        if (existing != null && existing.future().isCompletedExceptionally()) return true;
        final CompletableFuture<PreparedChunk> job = MeshJobs.request(player.level(), chunk);
        return job != null && job.isDone() && !job.isCompletedExceptionally();
    }

    public static CompletableFuture<PreparedChunk> prepareAuditChunk(final ServerPlayer player,
                                                                      final LevelChunk chunk) {
        if (disabled(player)) return null;
        return MeshJobs.request(player.level(), chunk, true);
    }

    public static boolean sendChunkData(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        if (disabled(player)) return false;
        CAPABLE.get(player).wake();
        final ChunkPos pos = chunk.getPos();
        final Map<Long, SentChunk> chunks = SENT.computeIfAbsent(player, ignored -> new HashMap<>());
        final var ready = READY.get(player);
        if (ready != null) ready.remove(pos.pack());
        final boolean nearby = near(player, pos);
        final CompletableFuture<PreparedChunk> job = nearby || chunk.getSections().length > MeshPayload.MAX_SECTIONS
                ? null : MeshJobs.request(level, chunk);
        final PreparedChunk prepared = job == null || !job.isDone() || job.isCompletedExceptionally()
                ? null : job.getNow(null);
        if (prepared == null || prepared.revision() != MeshJobs.auditRevision(level, pos)) {
            PlayerStreams.flushMeshes(player);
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
        final List<MeshBatch> batches = MeshBatch.split(-1, prepared.sectionCount(), 0L, prepared.payloads());
        PlayerStreams.queue(player, chunk, batches);
        StreamingMetrics.meshSent(pos);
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
                PENDING_RELIGHTS.compute(player, (ignored, previous) ->
                        previous != null && previous.belongsTo(player.level())
                                ? previous : new DeferredRelights<>(player.level())).add(pos.pack());
            }
            return;
        }
        final SentChunk previous = chunks.remove(pos.pack());
        final Map<Long, Long> ready = READY.get(player);
        if (ready != null) ready.remove(pos.pack());
        sendUnload(player, pos, previous);
    }

    static void sendUnload(final ServerPlayer player, final ChunkPos pos, final SentChunk previous) {
        if (previous == null || disabled(player) || previous.representation() != Representation.MESH
                && previous.ticket() == 0) return;
        PlayerStreams.sendControl(player, new MeshControlPayload(pos.x(), pos.z(), previous.revision(), true, 0));
    }

    static boolean disabled(final ServerPlayer player) {
        return !CAPABLE.containsKey(player) || !ServerPlayNetworking.canSend(player, CompressedMeshPayload.TYPE)
                || !ServerPlayNetworking.canSend(player, MeshControlPayload.TYPE);
    }

    private static boolean near(final ServerPlayer player, final ChunkPos pos) {
        final ChunkPos center = player.chunkPosition();
        final int dx = pos.x() - center.x();
        final int dz = pos.z() - center.z();
        return me.lilyorb.meshy.server.NearRange.full(dx, dz,
                player.getX() - center.x() * 16.0, player.getZ() - center.z() * 16.0);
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
