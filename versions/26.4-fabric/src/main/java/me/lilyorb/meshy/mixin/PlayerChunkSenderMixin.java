package me.lilyorb.meshy.mixin;

import java.util.ArrayList;
import java.util.List;

import it.unimi.dsi.fastutil.longs.LongSet;
import me.lilyorb.meshy.Meshy;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerChunkSender.class)
public class PlayerChunkSenderMixin {
    @Shadow @Final private LongSet pendingChunks;
    @Unique private ServerPlayer meshy$player;

    @Inject(method = "sendNextChunks", at = @At("HEAD"))
    private void meshy$beginBatch(final ServerPlayer player, final CallbackInfo info) {
        this.meshy$player = player;
    }

    @Inject(method = "sendNextChunks", at = @At("RETURN"))
    private void meshy$endBatch(final ServerPlayer player, final CallbackInfo info) {
        Meshy.flushMeshes(player);
        this.meshy$player = null;
    }

    @Inject(method = "sendNextChunks", at = @At(value = "NEW",
            target = "net/minecraft/network/protocol/game/ClientboundChunkBatchFinishedPacket"))
    private void meshy$flushBeforeFinish(final ServerPlayer player, final CallbackInfo info) {
        Meshy.flushMeshes(player);
    }

    @Inject(method = "collectChunksToSend", at = @At("RETURN"), cancellable = true)
    private void meshy$waitForMeshes(final ChunkMap chunkMap, final ChunkPos playerPos,
                                     final CallbackInfoReturnable<List<LevelChunk>> info) {
        if (this.meshy$player == null) {
            return;
        }
        final List<LevelChunk> ready = new ArrayList<>();
        for (final LevelChunk chunk : info.getReturnValue()) {
            if (Meshy.isMeshReady(this.meshy$player, chunk)) {
                ready.add(chunk);
            } else {
                this.pendingChunks.add(chunk.getPos().pack());
            }
        }
        info.setReturnValue(ready);
    }

    @Inject(method = "dropChunk", at = @At("RETURN"))
    private void meshy$dropMesh(final ServerPlayer player, final ChunkPos pos, final CallbackInfo info) {
        Meshy.dropChunk(player, pos);
    }

    @ModifyArg(method = "sendChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send(Lnet/minecraft/network/protocol/Packet;)V"),
            index = 0)
    private static Packet<?> meshy$measureFull(final Packet<?> packet) {
        if (packet instanceof final ClientboundLevelChunkWithLightPacket full) BandwidthDebug.full(full);
        return packet;
    }

    @Inject(method = "sendChunk", at = @At("HEAD"), cancellable = true)
    private static void meshy$sendMesh(final ServerGamePacketListenerImpl connection, final ServerLevel level,
                                       final LevelChunk chunk, final CallbackInfo info) {
        if (Meshy.sendChunkData(connection.player, level, chunk)) {
            info.cancel();
        }
    }
}
