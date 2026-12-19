package me.lilyorb.meshy.server;

public final class SnapshotNeighborhood {
    private SnapshotNeighborhood() { }

    public static int index(final int chunkX, final int chunkZ, final int blockX, final int blockZ) {
        final int dx = (blockX >> 4) - chunkX;
        final int dz = (blockZ >> 4) - chunkZ;
        return dx < -1 || dx > 1 || dz < -1 || dz > 1 ? -1 : (dz + 1) * 3 + dx + 1;
    }
}
