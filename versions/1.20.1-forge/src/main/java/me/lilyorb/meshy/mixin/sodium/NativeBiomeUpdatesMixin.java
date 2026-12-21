package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.render.embeddium.NativeBiomeSnapshot;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientChunkCache.class)
public abstract class NativeBiomeUpdatesMixin {
    @Shadow @Final private ClientLevel level;
    @Unique private NativeBiomeSnapshot meshy$beforeBiomes;

    @Inject(method = "replaceWithPacketData", at = @At("HEAD"))
    private void meshy$beforeChunk(final int x, final int z, final FriendlyByteBuf data,
                                   final net.minecraft.nbt.CompoundTag tag,
                                   final java.util.function.Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> consumer,
                                   final CallbackInfoReturnable<LevelChunk> info) {
        this.meshy$beforeBiomes = NativeBiomeSnapshot.capture(this.level, x, z);
    }

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void meshy$afterChunk(final int x, final int z, final FriendlyByteBuf data,
                                   final net.minecraft.nbt.CompoundTag tag,
                                   final java.util.function.Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> consumer,
                                  final CallbackInfoReturnable<LevelChunk> info) {
        this.meshy$beforeBiomes.refresh(this.level, x, z);
        this.meshy$beforeBiomes = null;
    }

    @Inject(method = "replaceBiomes", at = @At("HEAD"))
    private void meshy$beforeUpdate(final int x, final int z, final FriendlyByteBuf data, final CallbackInfo info) {
        this.meshy$beforeBiomes = NativeBiomeSnapshot.capture(this.level, x, z);
    }

    @Inject(method = "replaceBiomes", at = @At("RETURN"))
    private void meshy$afterUpdate(final int x, final int z, final FriendlyByteBuf data, final CallbackInfo info) {
        this.meshy$beforeBiomes.refresh(this.level, x, z);
        this.meshy$beforeBiomes = null;
    }
}
