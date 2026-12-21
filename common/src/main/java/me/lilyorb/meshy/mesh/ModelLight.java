package me.lilyorb.meshy.mesh;

/** Samples the plane outside a full model face, in Meshy's existing corner order. */
public final class ModelLight {
    private ModelLight() {}

    @FunctionalInterface
    public interface Sampler {
        int at(int x, int y, int z, int fallback);
    }

    public static long face(final Sampler samples, final int x, final int y, final int z,
                           final int direction, final int fallback, final boolean smooth) {
        final int axis = direction / 2;
        final int sign = (direction & 1) == 0 ? -1 : 1;
        final int bx = x + (axis == 0 ? sign : 0);
        final int by = y + (axis == 1 ? sign : 0);
        final int bz = z + (axis == 2 ? sign : 0);
        final int center = samples.at(bx, by, bz, fallback);
        if (!smooth) return ((center & 240) << 8 | (center & 15) << 4) * 0x0001000100010001L;
        final int u = (axis + 1) % 3, v = (axis + 2) % 3;
        final int u0 = sample(samples, bx, by, bz, u, v, -1, 0, center);
        final int u1 = sample(samples, bx, by, bz, u, v, 1, 0, center);
        final int v0 = sample(samples, bx, by, bz, u, v, 0, -1, center);
        final int v1 = sample(samples, bx, by, bz, u, v, 0, 1, center);
        long result = 0;
        for (int c = 0; c < 4; c++) {
            final int du = c >= 2 ? 1 : -1;
            final int dv = c == 1 || c == 2 ? 1 : -1;
            final int diagonal = sample(samples, bx, by, bz, u, v, du, dv, center);
            result |= (long) average(center, du < 0 ? u0 : u1, dv < 0 ? v0 : v1, diagonal) << (c * 16);
        }
        return result;
    }

    private static int sample(final Sampler s, final int x, final int y, final int z,
                              final int u, final int v, final int du, final int dv, final int fallback) {
        return s.at(x + (u == 0 ? du : v == 0 ? dv : 0),
                y + (u == 1 ? du : v == 1 ? dv : 0),
                z + (u == 2 ? du : v == 2 ? dv : 0), fallback);
    }

    private static int average(final int a, final int b, final int c, final int d) {
        final int min = Math.min(Math.min(a == 0 ? 256 : a, b == 0 ? 256 : b),
                Math.min(c == 0 ? 256 : c, d == 0 ? 256 : d));
        if (min == 256) return 0;
        return (expand(Math.max(a, min)) + expand(Math.max(b, min))
                + expand(Math.max(c, min)) + expand(Math.max(d, min))) * 4;
    }

    private static int expand(final int light) {
        return (light & 240) << 4 | light & 15;
    }

    public static int packed(final long corners, final float u, final float v) {
        if ((u == 0 || u == 1) && (v == 0 || v == 1)) {
            final int corner = u == 0 ? (v == 0 ? 0 : 1) : (v == 0 ? 3 : 2);
            final int pair = (int) (corners >>> (corner * 16));
            return (pair & 0xff00) << 8 | pair & 255;
        }
        return channel(corners, u, v) | channel(corners >>> 8, u, v) << 16;
    }

    private static int channel(final long corners, final float u, final float v) {
        return Math.round((corners & 255) * (1-u) * (1-v) + (corners >>> 16 & 255) * (1-u) * v
                + (corners >>> 32 & 255) * u * v + (corners >>> 48 & 255) * u * (1-v));
    }
}
