package me.lilyorb.meshy.util;

import java.util.List;
import java.util.Map;

import me.lilyorb.meshy.Meshy;
import me.lilyorb.meshy.network.CompressedMeshPayload;
import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.server.SectionDelta;
import me.lilyorb.meshy.server.StreamingMetrics;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug.Frame;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug.LightFrame;
import me.lilyorb.meshy.util.network.MeshBatch;
import me.lilyorb.meshy.util.network.MeshBatchCodec;
import me.lilyorb.meshy.util.network.MeshCompressionContext;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.network.PacketDistributor;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

public final class PlayerStreams {

    private PlayerStreams() {
    }

    public static void register() {

        MinecraftForge.EVENT_BUS.addListener(
            PlayerStreams::onServerStopping
        );

        MinecraftForge.EVENT_BUS.addListener(
            PlayerStreams::onPlayerLogout
        );

    }

    private static void onServerStopping(
        final ServerStoppingEvent event
    ) {
        STREAMS.values().forEach(Outbound::close);
        STREAMS.clear();
    }

    private static void onPlayerLogout(
        final PlayerEvent.PlayerLoggedOutEvent event
    ) {
        if (event.getEntity() instanceof final ServerPlayer finalPlayer) {
            final Outbound stream = STREAMS.remove(finalPlayer.connection);

            if (stream != null) {
                stream.close();
            }
        }
    }

    static void queue(
            final ServerPlayer player,
            final LevelChunk chunk,
            final List<MeshBatch> batches
    ) {
        outbound(player).queue(player, chunk, batches);
    }

    static void sendControl(
            final ServerPlayer player,
            final MeshControlPayload packet
    ) {
        flushMeshes(player);

        Meshy.CHANNEL.send(
            PacketDistributor.PLAYER.with(() -> player),
            packet
        );

        BandwidthDebug.control(packet);
        StreamingMetrics.unload();
    }

    static void sendInitialFull(final ServerPlayer player, final ServerLevel level, final LevelChunk chunk) {
        flushMeshes(player);
        final var packet = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
        player.connection.send(packet);
        BandwidthDebug.full(packet);
    }

    static void sendFull(
            final ServerPlayer player,
            final ServerLevel level,
            final LevelChunk chunk
    ) {
        flushMeshes(player);

        final var packet = new ClientboundLevelChunkWithLightPacket(
                chunk,
                level.getLightEngine(),
                null,
                null
        );

        player.connection.send(packet);
        BandwidthDebug.extraFull(packet);
    }

    private static final Map<
            net.minecraft.server.network.ServerGamePacketListenerImpl,
            Outbound
            > STREAMS = new java.util.IdentityHashMap<>();

    private static Outbound outbound(final ServerPlayer player) {
        final Outbound stream = STREAMS.computeIfAbsent(
                player.connection,
                finalIgnored -> new Outbound()
        );

        if (stream.level != player.serverLevel()) {
            if (!stream.pending.isEmpty()) {
                throw new IllegalStateException(
                        "Pending mesh across levels"
                );
            }

            if (stream.encoder.sequence() != 0) {
                stream.encoder.reset();
            }

            stream.level = (ServerLevel) player.serverLevel();
        }

        return stream;
    }

    public static void flushMeshes(final ServerPlayer player) {
        final Outbound stream = STREAMS.get(player.connection);

        if (stream != null) {
            stream.flush(player);
        }
    }

    private static final class Outbound implements AutoCloseable {

        private final MeshCompressionContext.Deflate encoder =
                new MeshCompressionContext.Deflate();

        private final List<MeshBatch> pending =
                new java.util.ArrayList<>(3);

        private final List<byte[]> bodies =
                new java.util.ArrayList<>(3);

        private final List<LevelChunk> chunks =
                new java.util.ArrayList<>(3);

        private ServerLevel level;
        private int size = 1;

        private void queue(
                final ServerPlayer player,
                final LevelChunk chunk,
                final List<MeshBatch> batches
        ) {
            if (batches.size() != 1) {
                flush(player);

                final List<Frame> frames = sendParts(
                        player,
                        batches,
                        true
                );

                final var light = sendLight(
                        player,
                        level,
                        chunk.getPos(),
                        false
                );

                if (BandwidthDebug.enabled()) {
                    BandwidthDebug.remote(
                            level,
                            List.of(chunk),
                            batches,
                            List.of(light),
                            frames
                    );
                }

                return;
            }

            final MeshBatch batch = batches.get(0);
            final byte[] body = MeshBatchCodec.encode(batch);

            if (size + 4 + body.length >
                    CompressedMeshPayload.MAX_UNCOMPRESSED) {
                flush(player);
            }

            pending.add(batch);
            bodies.add(body);
            chunks.add(chunk);

            size += 4 + body.length;

            if (pending.size() == 3) {
                flush(player);
            }
        }

        private void flush(final ServerPlayer player) {
            if (pending.isEmpty()) {
                return;
            }

            try {
                final Frame frame = send(
                        player,
                        MeshBatchCodec.frame(bodies),
                        pending,
                        true
                );

                final List<LightFrame> lights =
                        new java.util.ArrayList<>(chunks.size());

                for (final LevelChunk chunk : chunks) {
                    lights.add(
                            sendLight(
                                    player,
                                    level,
                                    chunk.getPos(),
                                    false
                            )
                    );
                }

                if (BandwidthDebug.enabled()) {
                    BandwidthDebug.remote(
                            level,
                            chunks,
                            pending,
                            lights,
                            List.of(frame)
                    );
                }

            } finally {
                pending.clear();
                bodies.clear();
                chunks.clear();
                size = 1;
            }
        }

        private List<Frame> sendParts(
                final ServerPlayer player,
                final List<MeshBatch> parts,
                final boolean initial
        ) {
            final List<Frame> frames =
                    new java.util.ArrayList<>(parts.size());

            for (final MeshBatch part : parts) {
                final List<MeshBatch> one = List.of(part);

                frames.add(
                        send(
                                player,
                                MeshBatchCodec.encode(one),
                                one,
                                initial
                        )
                );
            }

            return frames;
        }

        private Frame send(
                final ServerPlayer player,
                final java.nio.ByteBuffer input,
                final List<MeshBatch> parts,
                final boolean initial
        ) {
            if (encoder.sequence() == 256) {
                encoder.reset();
            }

            final boolean measure = BandwidthDebug.enabled();

            final CompressedMeshPayload alternative =
                    measure && initial
                            ? BandwidthDebug.preview(encoder, parts)
                            : null;

            final long start = measure
                    ? System.nanoTime()
                    : 0;

            final var payload = encoder.send(input);

            final long nanos = measure
                    ? System.nanoTime() - start
                    : 0;

            Meshy.CHANNEL.send(
                PacketDistributor.PLAYER.with(() -> player),
                payload
            );

            return new Frame(payload, alternative, nanos);
        }

        @Override
        public void close() {
            encoder.close();
        }
    }

    static void sendMesh(
            final ServerPlayer player,
            final ChunkPos pos,
            final SectionDelta prepared,
            final long ticket,
            final java.util.concurrent.CompletableFuture<?> job,
            final boolean handoff
    ) {
        final List<MeshBatch> batches = MeshBatch.split(
                prepared.base(),
                prepared.sections(),
                ticket,
                prepared.pieces()
        );

        flushMeshes(player);
        StreamingMetrics.meshSent(pos);

        final List<Frame> frames = outbound(player).sendParts(player, batches, false);
        BandwidthDebug.updates(job, batches, frames, handoff);
    }

    static LightFrame sendLight(
            final ServerPlayer player,
            final ServerLevel level,
            final ChunkPos pos,
            final boolean trackedDrop
    ) {
        final var packet = new ClientboundLightUpdatePacket(
                pos,
                level.getLightEngine(),
                null,
                null
        );

        final var data = packet.getLightData();

        final var encoded = new LightPayload(
                packet.getX(),
                packet.getZ(),
                data.getSkyYMask(),
                data.getBlockYMask(),
                data.getEmptySkyYMask(),
                data.getEmptyBlockYMask(),
                data.getSkyUpdates(),
                data.getBlockUpdates()
        );

        final boolean compact = encoded.useful();

        if (compact) {
            Meshy.CHANNEL.send(
                PacketDistributor.PLAYER.with(() -> player),
                encoded
            );
        } else {
            player.connection.send(packet);
        }

        StreamingMetrics.lightSent(trackedDrop);

        return new LightFrame(
                packet,
                compact ? encoded : null
        );
    }
}
