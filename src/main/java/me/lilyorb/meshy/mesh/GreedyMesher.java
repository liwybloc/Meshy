package me.lilyorb.meshy.mesh;

import java.util.ArrayList;
import java.util.List;

/** Greedy-meshes one 16-cubed section with a one-block neighbor halo. */
public final class GreedyMesher {
    public static final int EXTENT = 18;
    public static final int INPUT_SIZE = EXTENT * EXTENT * EXTENT;

    private GreedyMesher() {
    }

    public static List<Quad> mesh(final int[] states) {
        return mesh(states, (direction, x, y, z) -> 0);
    }

    public static List<Quad> mesh(final int[] states, final FaceProperties properties) {
        if (states.length != INPUT_SIZE) {
            throw new IllegalArgumentException("Expected an 18x18x18 section with neighbor halo");
        }
        final List<Quad> quads = new ArrayList<>();
        final long[] mask = new long[256];
        final int[] position = new int[3];
        for (int axis = 0; axis < 3; axis++) {
            final int u = (axis + 1) % 3;
            final int v = (axis + 2) % 3;
            for (int plane = 0; plane <= 16; plane++) {
                for (int row = 0; row < 16; row++) {
                    for (int column = 0; column < 16; column++) {
                        position[axis] = plane;
                        position[u] = column;
                        position[v] = row;
                        final int before = get(states, position, axis, plane - 1);
                        final int after = get(states, position, axis, plane);
                        if (plane > 0 && before > 0 && after == 0) {
                            position[axis] = plane - 1;
                            mask[row * 16 + column] = key(before, properties.get(axis * 2 + 1,
                                    position[0], position[1], position[2]));
                        } else if (plane < 16 && after > 0 && before == 0) {
                            mask[row * 16 + column] = -key(after, properties.get(axis * 2,
                                    position[0], position[1], position[2]));
                        } else {
                            mask[row * 16 + column] = 0;
                        }
                    }
                }
                for (int row = 0; row < 16; row++) {
                    for (int column = 0; column < 16;) {
                        final long face = mask[row * 16 + column];
                        if (face == 0) {
                            column++;
                            continue;
                        }
                        int width = 1;
                        while (column + width < 16 && mask[row * 16 + column + width] == face) {
                            width++;
                        }
                        int height = 1;
                        outer: while (row + height < 16) {
                            for (int offset = 0; offset < width; offset++) {
                                if (mask[(row + height) * 16 + column + offset] != face) {
                                    break outer;
                                }
                            }
                            height++;
                        }
                        position[axis] = plane;
                        position[u] = column;
                        position[v] = row;
                        final long value = Math.abs(face);
                        quads.add(new Quad((int) (value >>> 32), axis * 2 + (face > 0 ? 1 : 0),
                                position[0], position[1], position[2], width, height, (int) value));
                        for (int dy = 0; dy < height; dy++) {
                            for (int dx = 0; dx < width; dx++) {
                                mask[(row + dy) * 16 + column + dx] = 0;
                            }
                        }
                        column += width;
                    }
                }
            }
        }
        return quads;
    }

    private static long key(final int material, final int property) {
        return ((long) material << 32) | (property & 0xffffffffL);
    }

    @FunctionalInterface
    public interface FaceProperties {
        int get(int direction, int x, int y, int z);
    }

    public static int index(final int x, final int y, final int z) {
        if (x < -1 || x > 16 || y < -1 || y > 16 || z < -1 || z > 16) {
            throw new IndexOutOfBoundsException("Halo coordinates outside -1..16");
        }
        return ((y + 1) * EXTENT + z + 1) * EXTENT + x + 1;
    }

    private static int get(final int[] states, final int[] position, final int axis, final int slice) {
        final int x = axis == 0 ? slice : position[0];
        final int y = axis == 1 ? slice : position[1];
        final int z = axis == 2 ? slice : position[2];
        return states[index(x, y, z)];
    }

    // -X, +X, -Y, +Y, -Z, +Z and width and height follow cyclic axes
    public record Quad(int material, int direction, int x, int y, int z, int width, int height,
                       int property) {
    }
}
