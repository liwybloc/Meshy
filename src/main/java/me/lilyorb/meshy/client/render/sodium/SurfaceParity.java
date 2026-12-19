package me.lilyorb.meshy.client.render.sodium;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import me.lilyorb.meshy.network.MeshPayload;

/** Exact comparison of axis-aligned integral unit faces; unsupported geometry remains explicit. */
public final class SurfaceParity {
    private SurfaceParity() { }
    private record Face(int direction, int plane, int u, int v) { }

    public static Result compare(final int sectionY, final List<MeshPayload> pieces,
                                 final SodiumMeshAudit.NativeSectionDump nativeMesh) {
        final Map<Face, Integer> server = new HashMap<>();
        final Map<Face, Integer> client = new HashMap<>();
        int models = 0;
        for (final MeshPayload piece : pieces) {
            models += piece.models().size();
            for (final MeshPayload.Quad quad : piece.quads()) {
                final int axis = quad.direction() / 2;
                final int[] origin = {quad.x(), quad.y(), quad.z()};
                for (int u = 0; u < quad.width(); u++) for (int v = 0; v < quad.height(); v++) {
                    server.merge(new Face(quad.direction(), origin[axis],
                            origin[(axis + 1) % 3] + u, origin[(axis + 2) % 3] + v), 1, Integer::sum);
                }
            }
        }
        int unsupported = 0;
        if (nativeMesh != null) for (final var pass : nativeMesh.passes()) {
            if (pass.vertices().length % 80 != 0) unsupported++;
            final ByteBuffer data = ByteBuffer.wrap(pass.vertices()).order(ByteOrder.LITTLE_ENDIAN);
            for (int offset = 0; offset + 80 <= data.capacity(); offset += 80) {
                final double[][] points = new double[4][3];
                boolean integral = true;
                for (int vertex = 0; vertex < 4; vertex++) {
                    final int high = data.getInt(offset + vertex * 20);
                    final int low = data.getInt(offset + vertex * 20 + 4);
                    for (int axis = 0; axis < 3; axis++) {
                        final int shift = axis * 10;
                        final int value = ((high >>> shift & 1023) << 10) | (low >>> shift & 1023);
                        points[vertex][axis] = value / 32768.0 - 8;
                        integral &= Math.abs(points[vertex][axis] - Math.rint(points[vertex][axis])) < 0.0001;
                    }
                }
                int normalAxis = -1;
                for (int axis = 0; axis < 3; axis++) {
                    boolean constant = true;
                    for (int vertex = 1; vertex < 4; vertex++) constant &= points[vertex][axis] == points[0][axis];
                    if (constant) normalAxis = axis;
                }
                if (!integral || normalAxis < 0) { unsupported++; continue; }
                final int u = (normalAxis + 1) % 3, v = (normalAxis + 2) % 3;
                int minU = Integer.MAX_VALUE, minV = Integer.MAX_VALUE, maxU = Integer.MIN_VALUE, maxV = Integer.MIN_VALUE;
                for (final double[] point : points) {
                    minU = Math.min(minU, (int) Math.rint(point[u])); maxU = Math.max(maxU, (int) Math.rint(point[u]));
                    minV = Math.min(minV, (int) Math.rint(point[v])); maxV = Math.max(maxV, (int) Math.rint(point[v]));
                }
                final double cross = (points[1][u] - points[0][u]) * (points[2][v] - points[0][v])
                        - (points[1][v] - points[0][v]) * (points[2][u] - points[0][u]);
                boolean rectangle = cross != 0 && minU < maxU && minV < maxV
                        && minU >= 0 && minV >= 0 && maxU <= 16 && maxV <= 16;
                double area = 0;
                for (int i = 0; i < 4; i++) area += points[i][u] * points[(i + 1) % 4][v]
                        - points[(i + 1) % 4][u] * points[i][v];
                rectangle &= Math.abs(area) == 2.0 * (maxU - minU) * (maxV - minV);
                final java.util.Set<String> corners = new java.util.HashSet<>();
                for (final double[] point : points) {
                    rectangle &= (point[u] == minU || point[u] == maxU) && (point[v] == minV || point[v] == maxV);
                    corners.add(point[u] + ":" + point[v]);
                }
                if (!rectangle || corners.size() != 4) { unsupported++; continue; }
                final int direction = normalAxis * 2 + (cross > 0 ? 1 : 0);
                for (int x = minU; x < maxU; x++) for (int y = minV; y < maxV; y++) {
                    client.merge(new Face(direction, (int) Math.rint(points[0][normalAxis]), x, y), 1, Integer::sum);
                }
            }
        }
        int missing = 0, extra = 0, duplicates = 0, matching = 0;
        final StringBuilder examples = new StringBuilder();
        for (final var entry : server.entrySet()) {
            matching += Math.min(entry.getValue(), client.getOrDefault(entry.getKey(), 0));
            final int delta = entry.getValue() - client.getOrDefault(entry.getKey(), 0);
            if (delta > 0) { missing += delta; if (examples.length() < 1500) examples.append("  missing ").append(entry.getKey()).append(" count=").append(delta).append('\n'); }
            duplicates += Math.max(0, entry.getValue() - 1);
        }
        for (final var entry : client.entrySet()) {
            final int delta = entry.getValue() - server.getOrDefault(entry.getKey(), 0);
            if (delta > 0) { extra += delta; if (examples.length() < 1500) examples.append("  extra ").append(entry.getKey()).append(" count=").append(delta).append('\n'); }
            duplicates += Math.max(0, entry.getValue() - 1);
        }
        return new Result(sectionY, server.values().stream().mapToInt(Integer::intValue).sum(),
                client.values().stream().mapToInt(Integer::intValue).sum(), matching, missing, extra,
                duplicates, models, unsupported, nativeMesh == null, examples.toString());
    }

    public record Result(int sectionY, int serverFaces, int nativeFaces, int matching, int missing,
                         int extra, int duplicates, int unresolvedModels, int unsupportedNative,
                         boolean missingCapture, String examples) {
        public String status() {
            if (this.missingCapture || this.unresolvedModels > 0 || this.unsupportedNative > 0) return "INCOMPLETE";
            return this.missing > 0 || this.extra > 0 || this.duplicates > 0 ? "FAIL" : "PASS";
        }
        @Override public String toString() {
            return "Section " + this.sectionY + " integral_surface=" + this.status()
                    + " overall_mesh=INCOMPLETE server_faces=" + this.serverFaces
                    + " native_faces=" + this.nativeFaces + " matching=" + this.matching
                    + " missing=" + this.missing + " extra=" + this.extra + " duplicates=" + this.duplicates
                    + " unresolved_models=" + this.unresolvedModels + " unsupported_native=" + this.unsupportedNative
                    + " missing_capture=" + this.missingCapture + "\n"
                    + "  Missing/extra counts concern supported faces only; unsupported surfaces are unresolved.\n"
                    + "  Overall snapshot/configuration identity and model/material parity remain unverified.\n"
                    + "  Coordinates: section-local direction=axis*2+positive, plane=normal coordinate, u/v=cyclic axes.\n"
                    + this.examples;
        }
    }
}
