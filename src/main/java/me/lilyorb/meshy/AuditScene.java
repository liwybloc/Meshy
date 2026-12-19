package me.lilyorb.meshy;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;

/** Debug-only identity check of the full near region used by both Sodium tasks. */
public final class AuditScene {
    private AuditScene() {}
    public static long sample(Level level, int cx, int cz) {
        long h = 0xcbf29ce484222325L;
        var registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        var pos = new BlockPos.MutableBlockPos();
        for (int dx=-1; dx<=1; dx++) for (int dz=-1; dz<=1; dz++) {
            int sx = cx+dx, sz = cz+dz;
            LevelChunk chunk = level.getChunkSource().getChunkNow(sx,sz);
            if (chunk == null) throw new IllegalStateException("Full native neighborhood required");
            for (int y=level.getMinSectionY(); y<=level.getMaxSectionY(); y++) {
                var section = chunk.getSection(level.getSectionIndexFromSectionY(y));
                // Two blocks of state/light context and eight blocks of color context.
                for (int ly=0; ly<16; ly++)
                    for (int lz=dz<0?8:0; lz<(dz>0?8:16); lz++)
                        for (int lx=dx<0?8:0; lx<(dx>0?8:16); lx++) {
                            int rx=dx*16+lx, rz=dz*16+lz;
                            h = (h ^ registry.getId(section.getBiome(lx,ly,lz).value())) * 0x100000001b3L;
                            if (rx < -2 || rx > 17 || rz < -2 || rz > 17) continue;
                            pos.set(sx*16+lx,y*16+ly,sz*16+lz);
                            int light = level.getBrightness(LightLayer.SKY,pos)<<4
                                    | level.getBrightness(LightLayer.BLOCK,pos);
                            h = (h ^ Block.getId(section.getBlockState(lx,ly,lz))) * 0x100000001b3L;
                            h = (h ^ light) * 0x100000001b3L;
                        }
            }
        }
        return h;
    }
}
