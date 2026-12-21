package me.lilyorb.meshy.client;

import me.lilyorb.meshy.network.CompressedMeshPayload;
import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.util.network.MeshBatch;
import me.lilyorb.meshy.util.network.MeshBatchCodec;
import me.lilyorb.meshy.util.network.MeshCompressionContext;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.LoggerFactory;
import static me.lilyorb.meshy.client.ClientMeshMetrics.*;
import static me.lilyorb.meshy.client.MeshyClient.*;

final class ClientStreaming {
    private ClientStreaming() {}

    static volatile boolean negotiated;
    private static Assembly pending;
    static ClientLevel currentLevel;

    static void cancelPending() { pending = null; }

    static void register() {
        ClientPlayNetworking.registerGlobalReceiver(MeshControlPayload.TYPE, (payload, context) ->
                context.client().execute(() -> control(payload)));
        ClientPlayNetworking.registerGlobalReceiver(LightPayload.TYPE, (payload, context) -> {
            final var handler = context.player().connection;
            context.client().execute(() -> {
                if (handler != context.client().getConnection()) return;
                final var data = new ClientboundLightUpdatePacketData(payload.sky(), payload.block(),
                        payload.emptySky(), payload.emptyBlock(), payload.skyLayers(), payload.blockLayers());
                new ClientboundLightUpdatePacket(payload.x(), payload.z(), data).handle(handler);
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(CompressedMeshPayload.TYPE, (payload, context) -> {
            final var handler = context.player().connection;
            context.client().execute(() -> {
                if (handler != compressionOwner || handler != context.client().getConnection() || inflater == null) return;
                try {
                    final long start = System.nanoTime();
                    final var bytes = inflater.receive(payload);
                    inflateNanos += System.nanoTime() - start;
                    inflated++;
                    final long decodeStart = System.nanoTime();
                    final var batches = MeshBatchCodec.decode(bytes);
                    decodeNanos += System.nanoTime() - decodeStart;
                    decodedBatches += batches.size();
                    for (final MeshBatch batch : batches) receive(batch);
                } catch (final java.util.zip.DataFormatException | RuntimeException error) {
                    LoggerFactory.getLogger("Meshy").warn("Invalid mesh stream", error);
                    closeStream();
                    handler.getConnection().disconnect(net.minecraft.network.chat.Component.literal(
                            "Meshy stream lost synchronization. Reconnect to restart terrain delivery."));
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MeshAuditRequestPayload.TYPE, (payload, context) ->
                context.client().execute(() -> MeshParityAudit.start(payload)));
        ClientPlayNetworking.registerGlobalReceiver(MeshAuditMeshPayload.TYPE, (payload, context) ->
                context.client().execute(() -> MeshParityAudit.receiveMesh(payload)));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, _) -> {
            if (compressionOwner != null && compressionOwner != handler) return;
            closeStream();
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
            if (negotiated && client.level != null) ClientMeshMetrics.tick(meshCount(), RECEIPTS.size(), changeCount());
        });
        ClientPlayConnectionEvents.JOIN.register((handler, _, _) -> {
            closeStream();
            compressionOwner = handler;
            negotiated = false;
            if (ClientPlayNetworking.canSend(MeshCapabilitiesPayload.TYPE)) {
                negotiated = FabricLoader.getInstance().getModContainer("sodium")
                        .map(mod -> me.lilyorb.meshy.mesh.RendererVersion.supported(mod.getMetadata().getVersion().getFriendlyString()))
                        .orElse(false);
                if (negotiated) inflater = new MeshCompressionContext.Inflate();
                ClientPlayNetworking.send(new MeshCapabilitiesPayload(MeshCapabilitiesPayload.PROTOCOL, negotiated));
            }
        });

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

    private static net.minecraft.client.multiplayer.ClientPacketListener compressionOwner;
    private static MeshCompressionContext.Inflate inflater;

    private static void closeStream() {
        if (inflater != null) inflater.close();
        inflater = null;
        compressionOwner = null;
        inflated = inflateNanos = decodedBatches = decodeNanos = 0;
    }

    private static void receive(final MeshBatch batch) {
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
}
