package me.lilyorb.meshy.client.render.embeddium;

import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;

public interface EmbeddiumBiomeAccess {
    net.minecraft.world.level.BlockAndTintGetter meshy$prepareBiomes(ChunkRenderContext context);
}
