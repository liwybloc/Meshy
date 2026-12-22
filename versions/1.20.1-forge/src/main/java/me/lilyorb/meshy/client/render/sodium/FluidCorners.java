package me.lilyorb.meshy.client.render.sodium;

final class FluidCorners {
    private static final int NW = 0, SW = 1, SE = 2, NE = 3;
    private static final int TOP = 4;
    private static final byte[] FACES = {
            NW, SW, SW | TOP, NW | TOP,
            NE, NE | TOP, SE | TOP, SE,
            NW, NE, SE, SW,
            NW | TOP, SW | TOP, SE | TOP, NE | TOP,
            NW, NW | TOP, NE | TOP, NE,
            SW, SE, SE | TOP, SW | TOP
    };

    private FluidCorners() {}

    static int corner(final int direction, final int vertex) {
        return FACES[direction * 4 + vertex];
    }

    static int x(final int corner) {
        return (corner & 2) >>> 1;
    }

    static int z(final int corner) {
        return (corner ^ (corner >>> 1)) & 1;
    }

    static float y(final int corner, final int heights) {
        return (corner & TOP) == 0 ? 0 : (heights >>> ((corner & 3) * 8) & 255) / 255.0f;
    }
}
