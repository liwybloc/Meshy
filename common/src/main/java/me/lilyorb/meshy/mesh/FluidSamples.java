package me.lilyorb.meshy.mesh;

public final class FluidSamples {
    private FluidSamples() {}

    public static boolean usesDiagonal(final float a, final float b) { return a > 0 || b > 0; }

    public static float height(final float center, final float a, final float b, float diagonal) {
        if (!usesDiagonal(a,b)) diagonal = -1;
        if (center >= 1 || a >= 1 || b >= 1 || diagonal >= 1) return 1;
        final int wc = weight(center);
        final int wa = weight(a);
        final int wb = weight(b);
        final int wd = weight(diagonal);
        final int count = wc + wa + wb + wd;
        return count == 0 ? 0 : (diagonal * wd + a * wa + b * wb + center * wc) / count;
    }

    public static int maxLight(final int a, final int b) {
        return Math.max(a & 15, b & 15) | Math.max(a & 240, b & 240);
    }

    public static int encode(final float height) { return Math.max(0, Math.min(255, Math.round(height * 255))); }

    private static int weight(final float sample) { return sample < 0 ? 0 : sample >= 0.8f ? 10 : 1; }
}
