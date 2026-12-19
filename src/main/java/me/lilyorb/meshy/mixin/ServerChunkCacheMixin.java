package me.lilyorb.meshy.mixin;

import me.lilyorb.meshy.Meshy;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method = "onLightUpdate", at = @At("HEAD"))
    private void meshy$lightChanged(final LightLayer layer, final SectionPos section,
                                    final CallbackInfo info) {
        Meshy.lightChanged(this.level, section);
    }
}
