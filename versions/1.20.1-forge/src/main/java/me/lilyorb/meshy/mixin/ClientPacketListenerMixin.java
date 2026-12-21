package me.lilyorb.meshy.mixin;

import me.lilyorb.meshy.client.MeshyClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Inject(method = "handleForgetLevelChunk", at = @At("TAIL"))
    private void meshy$retainMeshEntityTicking(final ClientboundForgetLevelChunkPacket packet,
                                               final CallbackInfo info) {
        MeshyClient.onVanillaChunkForgotten(new net.minecraft.world.level.ChunkPos(packet.getX(), packet.getZ()));
    }
}
