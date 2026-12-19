package me.lilyorb.meshy.mesh;

/** Non-smart fluid corner weighting in the 26.4 and Sodium 0.9.4 renderers. */
public final class FluidSamples {
    private FluidSamples() {}

    public static boolean usesDiagonal(float a, float b) { return a > 0 || b > 0; }

    public static float height(float center, float a, float b, float diagonal) {
        if (!usesDiagonal(a,b)) diagonal = -1;
        if (center >= 1 || a >= 1 || b >= 1 || diagonal >= 1) return 1;
        int wc = weight(center), wa = weight(a), wb = weight(b), wd = weight(diagonal);
        int count = wc + wa + wb + wd;
        return count == 0 ? 0 : (diagonal * wd + a * wa + b * wb + center * wc) / count;
    }

    public static int maxLight(int a, int b) {
        return Math.max(a & 15, b & 15) | Math.max(a & 240, b & 240);
    }

    public static int encode(float height) { return Math.clamp(Math.round(height * 255),0,255); }

    private static int weight(float sample) { return sample < 0 ? 0 : sample >= 0.8f ? 10 : 1; }
}
