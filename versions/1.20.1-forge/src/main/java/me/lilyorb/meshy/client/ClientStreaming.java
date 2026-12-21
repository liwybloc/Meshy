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
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.common.MinecraftForge;
import me.lilyorb.meshy.Meshy;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.LoggerFactory;
import static me.lilyorb.meshy.client.ClientMeshMetrics.*;
import static me.lilyorb.meshy.client.MeshyClient.*;

public final class ClientStreaming {
    private ClientStreaming() {}

    static volatile boolean negotiated;
    private static Assembly pending;
    static ClientLevel currentLevel;

    static void cancelPending() { pending = null; }

    public static void receive(final Object message, final Connection connection) {
        final var handler = Minecraft.getInstance().getConnection();
        if (handler == null || handler.getConnection() != connection || handler != compressionOwner) return;
        if (message instanceof final MeshControlPayload control) control(control);
        else if (message instanceof final MeshAuditRequestPayload request) MeshParityAudit.start(request);
        else if (message instanceof final MeshAuditMeshPayload mesh) MeshParityAudit.receiveMesh(mesh);
        else if (message instanceof final LightPayload light) {
            final FriendlyByteBuf buffer = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            try {
                buffer.writeVarInt(light.x());
                buffer.writeVarInt(light.z());
                buffer.writeBitSet(light.sky());
                buffer.writeBitSet(light.block());
                buffer.writeBitSet(light.emptySky());
                buffer.writeBitSet(light.emptyBlock());
                buffer.writeCollection(light.skyLayers(), FriendlyByteBuf::writeByteArray);
                buffer.writeCollection(light.blockLayers(), FriendlyByteBuf::writeByteArray);
                new ClientboundLightUpdatePacket(buffer).handle(handler);
            } finally {
                buffer.release();
            }
        } else if (message instanceof final CompressedMeshPayload payload && inflater != null) {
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
        }
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((final ClientPlayerNetworkEvent.LoggingOut event) -> {
            if (compressionOwner != null && event.getConnection() != null
                    && compressionOwner.getConnection() != event.getConnection()) return;
            closeStream();
            negotiated = false;
            clear();
            currentLevel = null;
        });
        MinecraftForge.EVENT_BUS.addListener((final TickEvent.ClientTickEvent event) -> {
            if (event.phase != TickEvent.Phase.END) return;
            final Minecraft client = Minecraft.getInstance();
            if (currentLevel != client.level) {
                clear();
                currentLevel = client.level;
            }
            RECEIPTS.tick();
            flushReadyAcks();
            MeshParityAudit.tick();
            if (negotiated && client.level != null) ClientMeshMetrics.tick(meshCount(), RECEIPTS.size(), changeCount());
        });
        MinecraftForge.EVENT_BUS.addListener((final ClientPlayerNetworkEvent.LoggingIn event) -> {
            closeStream();
            compressionOwner = event.getPlayer().connection;
            negotiated = false;
            if (Meshy.CHANNEL.isRemotePresent(event.getConnection())) {
                negotiated = net.minecraftforge.fml.ModList.get().getModContainerById("embeddium")
                        .map(mod -> me.lilyorb.meshy.mesh.RendererVersion.supported(mod.getModInfo().getVersion().toString()))
                        .orElse(false);
                if (negotiated) inflater = new MeshCompressionContext.Inflate();
                Meshy.CHANNEL.sendToServer(new MeshCapabilitiesPayload(MeshCapabilitiesPayload.PROTOCOL, negotiated));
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
                    pos.x, pos.z, ChunkStatus.FULL, false) == null) {
                ((me.lilyorb.meshy.mixin.ClientLevelAccessor) currentLevel).meshy$entityStorage().stopTicking(pos);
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
        final MeshPayload head = batch.pieces().get(0);
        final ChunkPos pos = new ChunkPos(head.chunkX(), head.chunkZ());
        final long installed = revision(pos.x, pos.z);
        if (head.revision() < installed) return;
        final Assembly completed = pending;
        pending = null;
        if (batch.offset() == 0 && completed != null)
            throw new IllegalArgumentException("Interrupted mesh transaction");
        final Assembly transaction = batch.offset() == 0
                ? new Assembly(batch, currentLevel.getMinSection(), currentLevel.getMaxSection() - 1, installed)
                : completed;
        if (transaction == null) throw new IllegalArgumentException("Missing initial mesh batch");
        if (!transaction.add(batch)) {
            pending = transaction;
            return;
        }
        publish(pos, transaction, batch, currentLevel.getMinSection());
        if (batch.base() == -1) currentLevel.onChunkLoaded(pos);
    }
}
