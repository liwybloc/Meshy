package me.lilyorb.meshy.util;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;

public final class AuditScene {
    private AuditScene() {}

    // evil bit hack
    public static long sample(final Level level, final int cx, final int cz) {
        long h = 0xcbf29ce484222325L;
        final var registry = level.registryAccess().registryOrThrow(Registries.BIOME);
        final var pos = new BlockPos.MutableBlockPos();
        for (int dx=-1; dx<=1; dx++) for (int dz=-1; dz<=1; dz++) {
            final int sx = cx+dx;
            final int sz = cz+dz;
            final LevelChunk chunk = level.getChunkSource().getChunkNow(sx,sz);
            if (chunk == null) throw new IllegalStateException("Full native neighborhood required");
            for (int y=level.getMinSection(); y<=level.getMaxSection() - 1; y++) {
                final var section = chunk.getSection(level.getSectionIndexFromSectionY(y));

                for (int ly=0; ly<16; ly++)
                    for (int lz=dz<0?8:0; lz<(dz>0?8:16); lz++)
                        for (int lx=dx<0?8:0; lx<(dx>0?8:16); lx++) {
                            final int rx=dx*16+lx;
                            final int rz=dz*16+lz;
                            h = (h ^ registry.getId(section.getNoiseBiome(lx >> 2, ly >> 2, lz >> 2).value())) * 0x100000001b3L;
                            if (rx < -2 || rx > 17 || rz < -2 || rz > 17) continue;
                            pos.set(sx*16+lx,y*16+ly,sz*16+lz);
                            final int light = level.getBrightness(LightLayer.SKY,pos)<<4
                                    | level.getBrightness(LightLayer.BLOCK,pos);
                            h = (h ^ Block.getId(section.getBlockState(lx,ly,lz))) * 0x100000001b3L;
                            h = (h ^ light) * 0x100000001b3L;
                        }
            }
        }
        return h;
    }
}
