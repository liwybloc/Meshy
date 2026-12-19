package me.lilyorb.meshy.client.render.sodium;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;

public final class SodiumMeshAudit {
    private SodiumMeshAudit() { }

    public static NativeSectionDump captureNative(final ChunkBuildOutput output) {
        if (net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats.getCurrent()
                != net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats.COMPACT
                || CompactChunkVertex.STRIDE != 20)
            throw new IllegalStateException("Unsupported Sodium vertex format");
        final List<NativePassDump> passes = new ArrayList<>();
        for (final TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            final var mesh = output.getMesh(pass);
            if (mesh == null) continue;
            final ByteBuffer source = mesh.getVertexData().getDirectBuffer().duplicate();
            source.clear();
            source.limit(mesh.getVertexData().getLength());
            final byte[] vertices = new byte[source.remaining()];
            source.get(vertices);
            passes.add(new NativePassDump(DefaultTerrainRenderPasses.getPassIndex(pass),
                    mesh.getVertexSegments().clone(), vertices));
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
