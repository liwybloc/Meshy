package me.lilyorb.meshy.mesh;

public final class RendererVersion {
    private RendererVersion() {}

    public static boolean supported(final String version) {
        return "0.3.31".equals(version) || "0.3.31+mc1.20.1".equals(version);
    }
}
