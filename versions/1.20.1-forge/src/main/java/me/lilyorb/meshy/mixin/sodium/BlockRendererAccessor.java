package me.lilyorb.meshy.mixin.sodium;

import me.jellysquid.mods.sodium.client.model.color.ColorProviderRegistry;
import me.jellysquid.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BlockRenderer.class, remap = false)
public interface BlockRendererAccessor {
    @Accessor("colorProviderRegistry") ColorProviderRegistry meshy$getColorProviders();
}
