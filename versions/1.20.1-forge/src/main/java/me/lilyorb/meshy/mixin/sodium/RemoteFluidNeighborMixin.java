package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.embeddium.EmbeddiumBiomeAccess;
import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;
import me.jellysquid.mods.sodium.client.world.WorldSlice;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = WorldSlice.class, remap = false)
public abstract class RemoteFluidNeighborMixin implements EmbeddiumBiomeAccess {
    @Shadow public abstract void copyData(ChunkRenderContext context);

    @Override
    public net.minecraft.world.level.BlockAndTintGetter meshy$prepareBiomes(final ChunkRenderContext context) {
        copyData(context);
        return (net.minecraft.world.level.BlockAndTintGetter) (Object) this;
    }

    @Shadow @Final public ClientLevel world;
    @Shadow private BoundingBox volume;

    @Inject(method = "getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidNeighbor(final int x, final int y, final int z,
                                           final CallbackInfoReturnable<BlockState> info) {
        if (MeshyClient.inactive()) return;
        final BlockState fluid = MeshyClient.fluidBlockAt(x, y, z);
        if (fluid != null && this.world.getChunkSource().getChunk(x >> 4, z >> 4, false) == null)
            info.setReturnValue(fluid);
    }
    @Inject(method = {"getBrightness(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", "m_45517_(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I"},
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidLight(final LightLayer layer, final BlockPos pos,
                                        final CallbackInfoReturnable<Integer> info) {
        if (MeshyClient.inactive() || this.volume == null || !this.volume.isInside(pos.getX(), pos.getY(), pos.getZ())) return;
        final int light = MeshyClient.fluidLightAt(pos.getX(), pos.getY(), pos.getZ());
        if (light >= 0 && this.world.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, false) == null)
            info.setReturnValue(layer == LightLayer.SKY ? light >> 4 : light & 15);
    }

    @Inject(method = {"getRawBrightness(Lnet/minecraft/core/BlockPos;I)I", "m_45524_(Lnet/minecraft/core/BlockPos;I)I"},
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidRawLight(final BlockPos pos, final int skyDarken,
                                           final CallbackInfoReturnable<Integer> info) {
        if (MeshyClient.inactive() || this.volume == null || !this.volume.isInside(pos.getX(), pos.getY(), pos.getZ())) return;
        final int light = MeshyClient.fluidLightAt(pos.getX(), pos.getY(), pos.getZ());
        if (light >= 0 && this.world.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, false) == null)
            info.setReturnValue(Math.max((light >> 4) - skyDarken, light & 15));
    }
}
