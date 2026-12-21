package me.lilyorb.meshy.mixin;

import me.lilyorb.meshy.util.ChunkDelivery;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
public abstract class PlayerChunkSenderMixin {
    @Inject(method = "trackChunk", at = @At("HEAD"), cancellable = true)
    private void meshy$track(final ChunkPos pos, final Packet<?> packet, final CallbackInfo info) {
        if (packet instanceof final ClientboundLevelChunkWithLightPacket full) {
            if (ChunkDelivery.track((ServerPlayer) (Object) this, pos)) info.cancel();
            else BandwidthDebug.full(full);
        }
    }

    @Inject(method = "untrackChunk", at = @At("RETURN"))
    private void meshy$drop(final ChunkPos pos, final CallbackInfo info) {
        ChunkDelivery.dropChunk((ServerPlayer) (Object) this, pos);
    }
}
