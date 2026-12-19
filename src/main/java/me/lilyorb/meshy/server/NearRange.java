package me.lilyorb.meshy.server;

public final class NearRange {
    private NearRange() {}
    public static boolean full(final int dx, final int dz, final double localX, final double localZ) {
        return axis(dx,localX) && axis(dz,localZ);
    }
    private static boolean axis(final int d, final double local) {
        return d >= -1 && d <= 1 || d == 2 && local >= 10 || d == -2 && local <= 6;
    }
}
