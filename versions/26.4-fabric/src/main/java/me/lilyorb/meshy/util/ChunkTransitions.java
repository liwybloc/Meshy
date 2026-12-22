package me.lilyorb.meshy.util;

import me.lilyorb.meshy.server.HandoffEvent;
import me.lilyorb.meshy.server.NearRange;
import me.lilyorb.meshy.server.TrackingScan;
import net.minecraft.server.level.ChunkTrackingView;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.util.ChunkDelivery.Representation;
import me.lilyorb.meshy.util.ChunkDelivery.SentChunk;
import me.lilyorb.meshy.util.MeshJobs.WorldMeshes;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.SectionDelta;
import me.lilyorb.meshy.server.StreamingMetrics;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

public final class ChunkTransitions {
    private ChunkTransitions() {}

    private static long nextTicket;

    public static void tick(final MinecraftServer server) {
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) PlayerStreams.flushMeshes(player);
        BandwidthDebug.tick();
        MeshJobs.applyLightChanges();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) updatePlayer(player);
        if (server.getTickCount() % 100 == 0) prune(server);
        if (server.getTickCount() % 1200 == 0) {
            StreamingMetrics.report(MeshJobs.queued());
        }
    }

    private static void updatePlayer(final ServerPlayer player) {
        if (ChunkDelivery.disabled(player)) {
            ChunkDelivery.SENT.remove(player);
            ChunkDelivery.finishDrops(player, null);
            ChunkDelivery.READY.remove(player);
            return;
        }
        final Map<Long, SentChunk> chunks = ChunkDelivery.SENT.get(player);
        if (chunks == null) {
            ChunkDelivery.finishDrops(player, null);
            return;
        }
        final ServerLevel level = player.level();
        final var view = player.getChunkTrackingView();
        final ChunkPos center = player.chunkPosition();
        final double localX = player.getX() - center.x() * 16.0;
        final double localZ = player.getZ() - center.z() * 16.0;
        final WorldMeshes world = MeshJobs.world(level);
        final TrackingScan scan = ChunkDelivery.CAPABLE.get(player);
        if (!(view instanceof ChunkTrackingView.Positioned)) scan.wake();
        if (!scan.begin(world, view, world.revisions.changes(), center.pack(), localX, localZ)) {
            ChunkDelivery.finishDrops(player, chunks);
            return;
        }
        final Iterator<Map.Entry<Long, SentChunk>> iterator = chunks.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<Long, SentChunk> entry = iterator.next();
            final Long key = entry.getKey();
            final SentChunk current = entry.getValue();
            if (current.level() != level) {
                final var ready = ChunkDelivery.READY.get(player);
                if (ready != null) ready.remove(entry.getKey());
                iterator.remove();
                continue;
            }
            final int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
            if (!view.contains(x, z)) {
                ChunkDelivery.sendUnload(player, ChunkPos.unpack(key), current);
                final Map<Long, Long> ready = ChunkDelivery.READY.get(player);
                if (ready != null) ready.remove(key);
                iterator.remove();
                continue;
            }
            final int dx = x - center.x(), dz = z - center.z();
            if (current.representation() == Representation.FULL && current.ticket() == 0) {
                final int prior = current.exitTicks();
                final int next = NearRange.advanceExit(prior, dx, dz, localX, localZ);
                if (prior != next) {
                    if (next == 1) BandwidthDebug.handoff(HandoffEvent.HELD);
                    if (next == 0 && prior < NearRange.DEMOTE) BandwidthDebug.handoff(HandoffEvent.RETURNED);
                    entry.setValue(current.withExitTicks(next));
                }
                if (next == NearRange.DEMOTE) updateRemote(player, level, ChunkPos.unpack(key), entry, world, scan);
                else if (next > 0) scan.wake();
                continue;
            }
            final boolean nearby = NearRange.full(dx, dz, localX, localZ);
            if (!nearby && current.representation() == Representation.MESH
                    && current.revision() == world.revisions.currentTracked(key)) continue;
            final ChunkPos pos = ChunkPos.unpack(key);
            if (nearby) promote(player, level, pos, entry, scan);
            else updateRemote(player, level, pos, entry, world, scan);
        }
        ChunkDelivery.finishDrops(player, chunks);
    }

    private static void promote(final ServerPlayer player, final ServerLevel level, final ChunkPos pos,
                                final Map.Entry<Long, SentChunk> entry, final TrackingScan scan) {
        final SentChunk current = entry.getValue();
        final MeshControlPayload mcp = new MeshControlPayload(
                pos.x(), pos.z(), current.revision(), true, 0);
        if (current.representation() == Representation.MESH) {
            final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
            if (chunk != null) {
                PlayerStreams.sendFull(player, level, chunk);
                StreamingMetrics.fullSent();
                StreamingMetrics.promotion();
                BandwidthDebug.handoff(HandoffEvent.PROMOTED);
                PlayerStreams.sendControl(player, mcp);
                entry.setValue(new SentChunk(level, Representation.FULL, -1));
            } else scan.wake();
        } else if (current.ticket() > 0) {
            BandwidthDebug.handoff(HandoffEvent.CANCELLED);
            PlayerStreams.sendControl(player, mcp);
            final Map<Long, Long> ready = ChunkDelivery.READY.get(player);
            if (ready != null) ready.remove(pos.pack());
            entry.setValue(new SentChunk(level, Representation.FULL, -1));
        }
    }

    private static void updateRemote(final ServerPlayer player, final ServerLevel level, final ChunkPos pos,
                                     final Map.Entry<Long, SentChunk> entry, final WorldMeshes world,
                                     final TrackingScan scan) {
        final SentChunk current = entry.getValue();
        final boolean waiting = current.ticket() != 0;
        if (waiting) {
            final Map<Long, Long> ready = ChunkDelivery.READY.get(player);
            if (ready == null || ready.getOrDefault(pos.pack(), -1L) != current.ticket()) return;
            if (current.revision() == world.revision(pos.pack())) {
                finishDemotion(player, level, pos);
                entry.setValue(new SentChunk(level, Representation.MESH, current.revision(), 0, current.sent()));
                return;
            }
        }
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
        if (chunk == null) {
            scan.wake();
            return;
        }
        if (chunk.getSections().length > me.lilyorb.meshy.network.MeshPayload.MAX_SECTIONS) return;
        final CompletableFuture<PreparedChunk> job = MeshJobs.request(level, chunk);
        if (job == null || !job.isDone()) {
            scan.wake();
            return;
        }
        if (job.isCompletedExceptionally()) {
            if (current.representation() == Representation.MESH || waiting) {
                if (!waiting) {
                    PlayerStreams.sendFull(player, level, chunk);
                    BandwidthDebug.handoff(HandoffEvent.RECOVERY);
                    StreamingMetrics.fullSent();
                }
                ChunkDelivery.sendUnload(player, pos, current);
                if (waiting) ChunkDelivery.READY.get(player).remove(pos.pack());
                entry.setValue(new SentChunk(level, Representation.FULL, -1));
            }
            return;
        }
        final PreparedChunk prepared = job.getNow(null);
        if (prepared == null || prepared.revision() != world.revision(pos.pack())) {
            scan.wake();
            return;
        }
        final boolean begin = current.representation() == Representation.FULL && !waiting;
        final boolean compare = !begin && current.sent() != null && MeshyConfig.enabled("section_deltas");
        final PreparedChunk previous = compare ? current.sent().get() : null;
        final SectionDelta delta = compare ? current.sent().changes(prepared) : SectionDelta.full(prepared);
        java.lang.ref.Reference.reachabilityFence(previous);
        if (!begin && !waiting) BandwidthDebug.refresh(compare && previous == null,
                delta.sections(), delta.base() == -1);
        final long ticket = begin ? ++nextTicket : 0;
        if (delta.sections() != 0) {
            PlayerStreams.sendMesh(player, pos, delta, ticket, job, begin || waiting);
        }
        if (waiting) finishDemotion(player, level, pos);
        entry.setValue(new SentChunk(level, begin ? Representation.FULL : Representation.MESH,
                prepared.revision(), ticket, delta.sent(prepared)));
    }

    private static void prune(final MinecraftServer server) {
        MeshJobs.WORLDS.forEach((level, world) -> {
            final Set<Long> live = new HashSet<>();
            ChunkDelivery.SENT.values().forEach(chunks -> chunks.forEach((key, state) -> {
                if (state.level() == level && (state.representation() == Representation.MESH
                        || state.ticket() != 0)) live.add(key);
            }));
            world.cache.entrySet().removeIf(entry -> entry.getValue().future().isDone()
                    && !live.contains(entry.getKey()) && server.getTickCount() - entry.getValue().created() >= 100);
            live.addAll(world.cache.keySet());
            world.revisions.retain(live);
        });
    }

    private static void finishDemotion(final ServerPlayer player, final ServerLevel level, final ChunkPos pos) {
        final ClientboundForgetLevelChunkPacket forget = new ClientboundForgetLevelChunkPacket(pos);
        PlayerStreams.flushMeshes(player);
        player.connection.send(forget);
        BandwidthDebug.forget(forget);
        BandwidthDebug.light(PlayerStreams.sendLight(player, level, pos, false));
        StreamingMetrics.demotion();
        BandwidthDebug.handoff(HandoffEvent.DEMOTED);
        ChunkDelivery.READY.get(player).remove(pos.pack());
    }
}
