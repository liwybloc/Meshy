package me.lilyorb.meshy.client.render.embeddium;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;

public final class EmbeddiumMeshAudit {
    private EmbeddiumMeshAudit() { }

    public static final class CaptureBudget {
        private final java.util.concurrent.atomic.AtomicLong remaining;

        public CaptureBudget(final long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("Negative capture budget");
            remaining = new java.util.concurrent.atomic.AtomicLong(bytes);
        }

        public void reserve(final int bytes) {
            if (bytes < 0 || bytes % 80 != 0) throw new IllegalArgumentException("Invalid quad bytes");
            long available;
            do {
                available = remaining.get();
                if (bytes > available) throw new IllegalStateException("Parity vertex capture budget exceeded");
            } while (!remaining.compareAndSet(available, available - bytes));
        }
    }

    public static NativeSectionDump captureNative(final ChunkBuildOutput output, final CaptureBudget budget) {
        final List<NativePassDump> passes = new ArrayList<>();
        for (final TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            final var mesh = output.getMesh(pass);
            if (mesh == null) continue;
            final ByteBuffer source = mesh.getVertexData().getDirectBuffer().duplicate();
            source.clear();
            source.limit(mesh.getVertexData().getLength());
            budget.reserve(source.remaining());
            final byte[] vertices = new byte[source.remaining()];
            source.get(vertices);
            final ByteBuffer data = ByteBuffer.wrap(vertices).order(ByteOrder.nativeOrder());
            for (int i = 0; i < vertices.length; i += 20) {
                final int x = Short.toUnsignedInt(data.getShort(i)) << 4;
                final int y = Short.toUnsignedInt(data.getShort(i + 2)) << 4;
                final int z = Short.toUnsignedInt(data.getShort(i + 4)) << 4;
                final int routing = Short.toUnsignedInt(data.getShort(i + 6));
                final int light = data.getInt(i + 16);
                data.putInt(i, x >>> 10 | y >>> 10 << 10 | z >>> 10 << 20);
                data.putInt(i + 4, x & 1023 | (y & 1023) << 10 | (z & 1023) << 20);
                data.putInt(i + 16, light & 255 | (light >>> 8 & 0xff00) | routing << 16);
            }
            final var ranges = mesh.getVertexRanges();
            final int[] segments = new int[ranges.length * 2];
            for (int i = 0; i < ranges.length; i++) {
                segments[2 * i] = ranges[i] == null ? 0 : ranges[i].vertexCount();
                segments[2 * i + 1] = i;
            }
            passes.add(new NativePassDump(java.util.Arrays.asList(DefaultTerrainRenderPasses.ALL).indexOf(pass),
                    segments, vertices));
        }
        return new NativeSectionDump(List.copyOf(passes));
    }

    public record NativeSectionDump(List<NativePassDump> passes) {
        public int vertexCount() {
            int total = 0;
            for (final NativePassDump pass : this.passes) total += pass.vertices().length / CompactChunkVertex.STRIDE;
            return total;
        }

        public void appendTo(final StringBuilder text) {
            for (final NativePassDump pass : this.passes) pass.appendTo(text);
        }
    }

    public record NativePassDump(int pass, int[] segments, byte[] vertices) {
        public void appendTo(final StringBuilder text) {
            text.append("  pass ").append(this.pass).append(" vertex bytes ")
                    .append(this.vertices.length).append(" segments ");
            for (final int segment : this.segments) text.append(segment).append(' ');
            text.append('\n');
            final ByteBuffer data = ByteBuffer.wrap(this.vertices).order(ByteOrder.nativeOrder());
            for (int offset = 0; offset + CompactChunkVertex.STRIDE <= this.vertices.length;
                 offset += CompactChunkVertex.STRIDE) {
                final int high = data.getInt(offset);
                final int low = data.getInt(offset + 4);
                text.append("    vertex ").append(offset / CompactChunkVertex.STRIDE)
                        .append(" x=").append(position(high, low, 0))
                        .append(" y=").append(position(high, low, 10))
                        .append(" z=").append(position(high, low, 20))
                        .append(" position_hi=").append(Integer.toUnsignedString(high, 16))
                        .append(" position_lo=").append(Integer.toUnsignedString(low, 16))
                        .append(" color=").append(Integer.toUnsignedString(data.getInt(offset + 8), 16))
                        .append(" uv=").append(Integer.toUnsignedString(data.getInt(offset + 12), 16))
                        .append(" light_data=").append(Integer.toUnsignedString(data.getInt(offset + 16), 16))
                        .append('\n');
            }
        }

        private static float position(final int high, final int low, final int shift) {
            final int value = ((high >>> shift & 1023) << 10) | (low >>> shift & 1023);
            return value * (32.0f / 1048576.0f) - 8.0f;
        }
    }
}
