package me.lilyorb.meshy.mesh;

public final class RendererVersion {
    private RendererVersion() {}

    public static boolean supported(final String version) {
        return "0.9.4".equals(version) || "0.9.4+mc26.4".equals(version);
    }
}
