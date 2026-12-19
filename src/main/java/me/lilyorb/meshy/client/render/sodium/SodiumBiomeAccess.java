package me.lilyorb.meshy.client.render.sodium;

import net.caffeinemc.mods.sodium.client.world.biome.LevelColorCache;
import net.caffeinemc.mods.sodium.client.world.cloned.ChunkRenderContext;

public interface SodiumBiomeAccess {
    LevelColorCache meshy$prepareBiomes(ChunkRenderContext context);
}
