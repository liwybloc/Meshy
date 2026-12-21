package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.sodium.SodiumBiomeAccess;
import net.caffeinemc.mods.sodium.client.world.biome.LevelBiomeSlice;
import net.caffeinemc.mods.sodium.client.world.biome.LevelColorCache;
import net.caffeinemc.mods.sodium.client.world.cloned.ChunkRenderContext;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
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

@Mixin(value = LevelSlice.class, remap = false)
public abstract class RemoteFluidNeighborMixin implements SodiumBiomeAccess {
    @Shadow @Final private LevelBiomeSlice biomeSlice;
    @Shadow @Final private LevelColorCache biomeColors;

    @Override
    public LevelColorCache meshy$prepareBiomes(
            final ChunkRenderContext context) {
        this.biomeSlice.update(this.level, context);
        this.biomeColors.update(context);
        return this.biomeColors;
    }

    @Shadow @Final private ClientLevel level;
    @Shadow private BoundingBox volume;

    @Inject(method = "getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidNeighbor(final int x, final int y, final int z,
                                           final CallbackInfoReturnable<BlockState> info) {
        if (MeshyClient.inactive()) return;
        final BlockState fluid = MeshyClient.fluidBlockAt(x, y, z);
        if (fluid != null && this.level.getChunkSource().getChunk(x >> 4, z >> 4, false) == null)
            info.setReturnValue(fluid);
    }
    @Inject(method = "getBrightness(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I",
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidLight(final LightLayer layer, final BlockPos pos,
                                        final CallbackInfoReturnable<Integer> info) {
        if (MeshyClient.inactive() || this.volume == null || !this.volume.isInside(pos.getX(), pos.getY(), pos.getZ())) return;
        final int light = MeshyClient.fluidLightAt(pos.getX(), pos.getY(), pos.getZ());
        if (light >= 0 && this.level.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, false) == null)
            info.setReturnValue(layer == LightLayer.SKY ? light >> 4 : light & 15);
    }

    @Inject(method = "getRawBrightness(Lnet/minecraft/core/BlockPos;I)I",
            at = @At("HEAD"), cancellable = true)
    private void meshy$remoteFluidRawLight(final BlockPos pos, final int skyDarken,
                                           final CallbackInfoReturnable<Integer> info) {
        if (MeshyClient.inactive() || this.volume == null || !this.volume.isInside(pos.getX(), pos.getY(), pos.getZ())) return;
        final int light = MeshyClient.fluidLightAt(pos.getX(), pos.getY(), pos.getZ());
        if (light >= 0 && this.level.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, false) == null)
            info.setReturnValue(Math.max((light >> 4) - skyDarken, light & 15));
    }
}
