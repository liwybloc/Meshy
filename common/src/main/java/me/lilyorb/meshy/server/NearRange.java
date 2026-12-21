package me.lilyorb.meshy.server;

public final class NearRange {
    private NearRange() {}

    public static final int DEMOTE = 3;

    public static int advanceExit(final int previous, final int dx, final int dz,
                                  final double localX, final double localZ) {
        if (full(dx, dz, localX, localZ)) return 0;
        if (previous >= DEMOTE || outsideMargin(dx, localX) || outsideMargin(dz, localZ)) return DEMOTE;
        return previous + 1;
    }

    private static boolean outsideMargin(final int d, final double local) {
        return (d<-1 || d>1) && (d!=2 || !(local >= 8)) && (d!=-2 || !(local <= 8));
    }

    public static boolean full(final int dx, final int dz, final double localX, final double localZ) {
        return axis(dx,localX) && axis(dz,localZ);
    }
    private static boolean axis(final int d, final double local) {
        return d >= -1 && d <= 1 || d == 2 && local >= 10 || d == -2 && local <= 6;
    }
}
