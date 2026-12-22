package me.lilyorb.meshy.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;

final class FaceLighting {
    private FaceLighting() {}

    static List<MeshPayload.Quad> faces(final SectionSnapshot snapshot, final LightingScratch scratch,
                                                final int expected) {
        final List<MeshPayload.Quad> output = expected == 0 ? new ArrayList<>() : new ArrayList<>(expected);
        if (snapshot.halo().length != 0) GreedyMesher.emit(snapshot.halo(), snapshot::property, quad -> {
            if (expected != 0 && output.size() >= expected) throw new IllegalArgumentException("Surface exceeds budget");
            appendLitQuads(snapshot, quad, output, scratch);
        });
        return output;
    }

    static final class LightingScratch {
        private int[] lights;
        private int[] ao;
        private boolean[] used;

        private void prepare(final int cells) {
            if (lights != null) {
                Arrays.fill(used, 0, cells, false);
                return;
            }
            lights = new int[256];
            ao = new int[256];
            used = new boolean[256];
        }
    }

    private static void appendLitQuads(final SectionSnapshot snapshot, final GreedyMesher.Quad quad,
                                       final List<MeshPayload.Quad> output, final LightingScratch scratch) {
        final int width = quad.width(), height = quad.height();
        if (width == 1 && height == 1) {
            output.add(new MeshPayload.Quad(quad.material(), quad.direction(), quad.x(), quad.y(), quad.z(),
                    1, 1, quad.property() & 255, quad.property() >>> 8,
                    cornerLights(snapshot, quad, 0, 0), cornerAo(snapshot, quad, 0, 0)));
            return;
        }
        scratch.prepare(width * height);
        final int[] lights = scratch.lights;
        final int[] ao = scratch.ao;
        final boolean[] used = scratch.used;
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            lights[i] = cornerLights(snapshot, quad, col, row);
            ao[i] = cornerAo(snapshot, quad, col, row);
        }
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            if (used[i]) continue;
            int w = 1, h = 1;

            if (lights[i] == (lights[i] & 255) * 0x01010101
                    && ao[i] == (ao[i] & 3) * 0x55) {
                while (col + w < width && sameLighting(i, i + w, lights, ao, used)) w++;
                outer: while (row + h < height) {
                    for (int dx = 0; dx < w; dx++) {
                        if (!sameLighting(i, (row + h) * width + col + dx, lights, ao, used)) break outer;
                    }
                    h++;
                }
            }
            final int axis = quad.direction() / 2;
            final int x = quad.x() + (axis == 0 ? 0 : axis == 1 ? row : col);
            final int y = quad.y() + (axis == 1 ? 0 : axis == 2 ? row : col);
            final int z = quad.z() + (axis == 2 ? 0 : axis == 0 ? row : col);
            output.add(new MeshPayload.Quad(quad.material(), quad.direction(), x, y, z,
                    w, h, quad.property() & 255, quad.property() >>> 8, lights[i], ao[i]));
            for (int dy = 0; dy < h; dy++) for (int dx = 0; dx < w; dx++) {
                used[(row + dy) * width + col + dx] = true;
            }
        }
    }

    private static boolean sameLighting(final int a, final int b, final int[] lights,
                                        final int[] ao, final boolean[] used) {
        return !used[b] && lights[a] == lights[b] && ao[a] == ao[b];
    }

    static final int[] STRIDE = {1, GreedyMesher.EXTENT * GreedyMesher.EXTENT, GreedyMesher.EXTENT};

    private static int coord(final GreedyMesher.Quad q, final int axis) {
        return axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
    }

    private static int outside(final GreedyMesher.Quad q) {
        return GreedyMesher.index(q.x(), q.y(), q.z())
                - ((q.direction() & 1) == 0 ? STRIDE[q.direction() / 2] : 0);
    }

    private static int sample(final SectionSnapshot snapshot, final int index) {
        final int value = snapshot.lightHalo()[index];
        if (value < 0 || snapshot.halo()[index] != 0) return 0;
        return 65536 | (value & 240) << 4 | (value & 15);
    }

    private static int blend(final int sum, final int face) {
        final int count = sum >>> 16;
        if (count == 0) return face;
        final int sky = ((sum >>> 8 & 255) + (count >> 1)) / count;
        final int block = ((sum & 255) + (count >> 1)) / count;
        return Math.max((face >>> 4) - 2, sky) << 4 | Math.max((face & 15) - 2, block);
    }

    private static int cornerLights(final SectionSnapshot snapshot, final GreedyMesher.Quad q,
                                    final int col, final int row) {
        final int axis = q.direction() / 2, u = (axis + 1) % 3, v = (axis + 2) % 3;
        final int du = STRIDE[u], dv = STRIDE[v];
        final int x = coord(q, u) + col, y = coord(q, v) + row;
        final int center = outside(q) + col * du + row * dv, face = q.property() & 255;
        final int middle = sample(snapshot, center);
        final int left = middle + sample(snapshot, center - du);
        final int right = middle + sample(snapshot, center + du);
        final int top = sample(snapshot, center - dv);
        final int bottom = sample(snapshot, center + dv);
        final int a = x == 0 || y == 0 ? face : blend(left + top + sample(snapshot, center - du - dv), face);
        final int b = x == 0 || y == 15 ? face : blend(left + bottom + sample(snapshot, center - du + dv), face);
        final int c = x == 15 || y == 15 ? face : blend(right + bottom + sample(snapshot, center + du + dv), face);
        final int d = x == 15 || y == 0 ? face : blend(right + top + sample(snapshot, center + du - dv), face);
        return a | b << 8 | c << 16 | d << 24;
    }

    private static int cornerAo(final SectionSnapshot snapshot, final GreedyMesher.Quad q,
                                final int col, final int row) {
        final int axis = q.direction() / 2;
        final int u = STRIDE[(axis + 1) % 3], v = STRIDE[(axis + 2) % 3];
        final int center = outside(q) + col * u + row * v;
        final int[] halo = snapshot.halo();
        int packed = 0;
        for (int c = 0; c < 4; c++) {
            final int du = c >= 2 ? u : -u;
            final int dv = c == 1 || c == 2 ? v : -v;
            final int shade = (halo[center + du] > 0 ? 1 : 0) + (halo[center + dv] > 0 ? 1 : 0)
                    + (halo[center + du + dv] > 0 ? 1 : 0);
            packed |= shade << (c * 2);
        }
        return packed;
    }
}
