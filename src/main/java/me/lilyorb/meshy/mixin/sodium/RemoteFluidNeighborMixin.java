package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = LevelSlice.class, remap = false)
public abstract class RemoteFluidNeighborMixin {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidNeighbor(final int x, final int y, final int z,
                                           final CallbackInfoReturnable<BlockState> info) {
        if (this.level.getChunkSource().getChunk(x >> 4, z >> 4, false) != null) return;
        final BlockState fluid = MeshyClient.fluidBlockAt(x, y, z);
        if (fluid != null) info.setReturnValue(fluid);
    }
}
