package me.lilyorb.meshy.client;

/** Only for biome-only dependency changes; geometry replacements always rebuild. */
public final class BiomeRebuildPolicy {
    private BiomeRebuildPolicy() { }
    public static boolean needsBuild(boolean nativeChunk, boolean remoteChunk, boolean remoteGeometry) {
        return nativeChunk || remoteChunk && remoteGeometry;
    }
}
