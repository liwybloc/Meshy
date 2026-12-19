package me.lilyorb.meshy.mesh;

public final class RendererVersion {
    private RendererVersion() {}

    public static boolean supported(final String version) {
        return version.equals("0.9.4") || version.startsWith("0.9.4+");
    }
}
