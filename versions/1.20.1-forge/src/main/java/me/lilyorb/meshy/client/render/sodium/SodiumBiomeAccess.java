package me.lilyorb.meshy.client.render.sodium;

import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;

public interface SodiumBiomeAccess {
    net.minecraft.world.level.BlockAndTintGetter meshy$prepareBiomes(ChunkRenderContext context);
}
