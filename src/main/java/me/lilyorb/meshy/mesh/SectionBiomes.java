package me.lilyorb.meshy.mesh;

import java.util.function.LongConsumer;
import net.minecraft.core.SectionPos;

/** Block-resolution rendering biomes in x, z, y order; a single ID represents a uniform section. */
public final class SectionBiomes {
    public static final int SIZE = 4096;

    private SectionBiomes() { }

    public static void forEachNeighbor(final int x, final int y, final int z, final int minY,
                                       final int maxY, final LongConsumer consumer) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            for (int dy = -1; dy <= 1; dy++) {
                if (y + dy < minY || y + dy > maxY) continue;
                consumer.accept(SectionPos.asLong(x + dx, y + dy, z + dz));
            }
        }
    }

    public static int index(final int x, final int y, final int z) {
        return (y & 15) << 8 | (z & 15) << 4 | (x & 15);
    }

    public static int get(final int[] ids, final int x, final int y, final int z) {
        return ids[ids.length == 1 ? 0 : index(x, y, z)];
    }

    public static int[] compact(final int[] ids) {
        if (ids == null || ids.length != 1 && ids.length != SIZE) {
            throw new IllegalArgumentException("Expected one or 4096 biome IDs");
        }
        final int first = ids[0];
        for (final int id : ids) {
            if (id != first) return ids;
        }
        return ids.length == 1 ? ids : new int[] {first};
    }
}
