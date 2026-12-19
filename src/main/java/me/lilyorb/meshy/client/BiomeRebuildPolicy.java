package me.lilyorb.meshy.client;

public final class BiomeRebuildPolicy {
    private BiomeRebuildPolicy() { }
    public static boolean needsBuild(final boolean nativeChunk, final boolean remoteChunk, final boolean remoteGeometry) {
        return nativeChunk || remoteChunk && remoteGeometry;
    }
}
