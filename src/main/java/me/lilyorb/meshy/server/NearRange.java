package me.lilyorb.meshy.server;

/** Never substitute geometry for the current chunk or its immediate neighbors. */
public final class NearRange {
    private NearRange() {}
    public static boolean full(int dx, int dz, double localX, double localZ) {
        return axis(dx,localX) && axis(dz,localZ);
    }
    private static boolean axis(int d, double local) {
        return d >= -1 && d <= 1 || d == 2 && local >= 10 || d == -2 && local <= 6;
    }
}
