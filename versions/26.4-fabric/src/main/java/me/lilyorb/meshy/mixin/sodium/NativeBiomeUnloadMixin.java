package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.render.sodium.NativeBiomeSnapshot;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class NativeBiomeUnloadMixin {
    @Inject(method = "unload", at = @At("TAIL"))
    private void meshy$restoreRemoteBiomes(final LevelChunk chunk, final CallbackInfo info) {
        final ClientLevel level = (ClientLevel) (Object) this;
        final var pos = chunk.getPos();
        NativeBiomeSnapshot.capture(level, chunk, pos.x(), pos.z()).refresh(level, pos.x(), pos.z());
    }
}
