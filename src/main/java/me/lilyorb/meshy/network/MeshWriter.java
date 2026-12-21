package me.lilyorb.meshy.network;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.*;
import me.lilyorb.meshy.mesh.ModelNeighborhood;
import me.lilyorb.meshy.mesh.OcclusionCode;
import me.lilyorb.meshy.util.network.SurfaceSeed;
import net.minecraft.network.RegistryFriendlyByteBuf;
import static me.lilyorb.meshy.network.MeshPayload.*;

final class MeshWriter {
    private MeshWriter() {}

    public static void writeBody(final MeshPayload payload, final RegistryFriendlyByteBuf buffer, final boolean inherit, final SurfaceSeed predictor) {
        if (payload.quads().isEmpty() && payload.models().isEmpty()) {
            buffer.writeByte(0);
            buffer.writeByte(0);
            buffer.writeByte(0);
            if (payload.part() == 0 && !inherit) payload.writeBiomes(buffer);
            return;
        }
        final Int2IntOpenHashMap palette = writePalette(payload, buffer);
        final int stateCount = palette == null ? 1 : palette.size();
        writeDescriptors(payload, buffer, palette, stateCount, inherit, predictor);
    }

    private static Int2IntOpenHashMap writePalette(final MeshPayload payload, final RegistryFriendlyByteBuf buffer) {
        final int first = payload.quads().isEmpty() ? payload.models().getFirst().stateId() : payload.quads().getFirst().stateId();
        if (uniformState(payload, first)) {
            buffer.writeVarInt(1);
            buffer.writeVarInt(first);
            return null;
        }
        final Int2IntOpenHashMap palette = new Int2IntOpenHashMap();
        final IntArrayList states = new IntArrayList();
        for (final Quad quad : payload.quads()) register(palette, states, quad.stateId());
        for (final ModelBlock model : payload.models()) register(palette, states, model.stateId());
        buffer.writeVarInt(states.size());
        for (int i = 0; i < states.size(); i++) buffer.writeVarInt(states.getInt(i));
        return palette;
    }

    private static boolean uniformState(final MeshPayload payload, final int first) {
        for (final Quad q : payload.quads()) if (q.stateId() != first) return false;
        for (final ModelBlock m : payload.models()) if (m.stateId() != first) return false;
        return true;
    }

    private static void writeDescriptors(final MeshPayload payload, final RegistryFriendlyByteBuf buffer, final Int2IntOpenHashMap palette,
                                  final int stateCount, final boolean inherit, final SurfaceSeed predictor) {
        final int bits = stateBits(stateCount);
        buffer.writeVarInt(payload.quads().size());
        int sharedBiome = payload.quads().isEmpty() ? -1 : payload.quads().getFirst().biomeId();
        for (final Quad q : payload.quads()) if (q.biomeId() != sharedBiome) { sharedBiome = -1; break; }
        if (!payload.quads().isEmpty()) buffer.writeVarInt(sharedBiome + 1);
        int previousUV = 0;
        int previousState = 0;
        for (final Quad q : payload.quads()) {
            validate(q);
            final int code = location(q);
            buffer.writeByte(code - previousUV);
            previousUV = code;
        }
        int lastSide = 0;
        for (final Quad q : payload.quads()) {
            final int side = location(q) >>> 8;
            buffer.writeByte(side - lastSide);
            lastSide = side;
        }
        for (final Quad q : payload.quads()) buffer.writeByte(q.width() - 1 | (q.height() - 1) << 4);
        for (final Quad q : payload.quads()) buffer.writeByte(q.light());
        for (final Quad q : payload.quads()) buffer.writeByte(q.ambientOcclusion());
        final boolean packFaces = bits != 0 && payload.quads().size() >= MAX_QUADS / 2;
        if (packFaces) writePacked(buffer, payload.quads(), palette, bits, Quad::stateId);
        for (final Quad q : payload.quads()) {
            if (stateCount > 128) {
                final int state = palette.get(q.stateId());
                final int delta = state - previousState;
                buffer.writeVarInt(delta < 0 ? delta + stateCount : delta);
                previousState = state;
            } else if (!packFaces && stateCount != 1) buffer.writeVarInt(palette.get(q.stateId()));
            if (sharedBiome < 0) buffer.writeVarInt(q.biomeId());
            if (q.cornerLights() != q.light() * 0x01010101) buffer.writeInt(q.cornerLights());
        }
        boolean ordered = true;
        boolean fluids = false;
        int commonLight = payload.models().isEmpty() ? -1 : payload.models().getFirst().light();
        boolean localBiomes = payload.part() == 0 && !payload.models().isEmpty() && payload.mixedBiomes();
        int lastPosition = -1;
        int[] masks = null;
        int modelIndex = 0;
        for (final ModelBlock m : payload.models()) {
            validate(m);
            if (m.position() <= lastPosition) ordered = false;
            if (m.light() != commonLight) commonLight = -1;
            if (m.fluidFaces() != 0) fluids = true;
            lastPosition = m.position();
            if (localBiomes && payload.biome(m.position()) != m.biomeId()) localBiomes = false;
            final int original = m.faceAo() == 0 ? 0 : OcclusionCode.pack(m.faceAo());
            final int mask = predictor == null || original < 0 ? original : original ^ predictor.prediction(modelIndex);
            if (mask != 0) {
                if (masks == null) masks = new int[payload.models().size()];
                masks[modelIndex] = mask;
            }
            modelIndex++;
        }
        final byte[] grid = ModelNeighborhood.encode(payload.models(), masks);
        final int count = payload.models().size();
        final boolean bitmap = ordered && count >= 256;
        final boolean gaps = ordered && !bitmap && count >= 8;
        final boolean sharedLight = count >= 8 && commonLight >= 0;
        final boolean noFlags = count >= 8 && !fluids && (masks == null || grid != null);
        buffer.writeVarInt(count | (gaps ? MODEL_GAPS : 0) | (sharedLight ? MODEL_SHARED_LIGHT : 0)
                | (noFlags ? MODEL_NO_FLAGS : 0) | (grid == null ? 0 : 8192)
                | (bitmap ? 16384 : 0) | (localBiomes ? 32768 : 0));
        if (localBiomes && !inherit) payload.writeBiomes(buffer);
        int modelBiome = payload.models().isEmpty() ? -1 : payload.models().getFirst().biomeId();
        for (final ModelBlock m : payload.models()) if (m.biomeId() != modelBiome) { modelBiome = -1; break; }
        if (!payload.models().isEmpty() && !localBiomes) buffer.writeVarInt(modelBiome + 1);
        if (grid != null) buffer.writeBytes(grid);
        if (bitmap) {
            final byte[] positions = new byte[512];
            for (final ModelBlock m : payload.models()) positions[m.position() >>> 3] |= (byte) (1 << (m.position() & 7));
            buffer.writeBytes(positions);
        } else if (!gaps) {
            int previousXZ = 0;
            for (final ModelBlock m : payload.models()) {
                buffer.writeByte(m.position() - previousXZ);
                previousXZ = m.position();
            }
            for (final ModelBlock m : payload.models()) buffer.writeByte(m.position() >>> 8);
        }
        if (sharedLight) buffer.writeByte(commonLight);
        else for (final ModelBlock m : payload.models()) buffer.writeByte(m.light());
        modelIndex = 0;
        if (!noFlags) for (final ModelBlock m : payload.models()) {
            final int mask = grid != null || masks == null ? 0 : masks[modelIndex++];
            buffer.writeByte(m.fluidFaces() | (mask == 0 ? 0 : mask < 0 ? 64 : 192));
        }
        modelIndex = 0;
        if (bits != 0) writePacked(buffer, payload.models(), palette, bits, ModelBlock::stateId);
        int next = 0;
        for (final ModelBlock m : payload.models()) {
            if (gaps) {
                buffer.writeVarInt(m.position() - next);
                next = m.position() + 1;
            }
            if (bits == 0 && stateCount != 1) buffer.writeVarInt(palette.get(m.stateId()));
            if (!localBiomes && modelBiome < 0) buffer.writeVarInt(m.biomeId());
            if (m.fluidFaces() != 0) buffer.writeInt(m.fluidHeights());
            final int mask = grid != null || masks == null ? 0 : masks[modelIndex++];
            if (mask > 0) {
                buffer.writeByte(mask >>> 16);
                buffer.writeShort(mask);
            } else if (mask < 0) {
                buffer.writeShort((int) (m.faceAo() >>> 32));
                buffer.writeInt((int) m.faceAo());
            }
            if (m.fluidFaces() != 0) buffer.writeByte(m.fluidLight());
        }
        if (payload.part() == 0 && !inherit && !localBiomes) payload.writeBiomes(buffer);
    }

    private static int location(final Quad q) {
        final int axis = q.direction() / 2;
        final int plane = axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
        final int u = axis == 0 ? q.y() : axis == 1 ? q.z() : q.x();
        final int v = axis == 0 ? q.z() : axis == 1 ? q.x() : q.y();
        return u | v << 4 | (plane - (q.direction() & 1)) << 8 | q.direction() << 12
                | (q.cornerLights() == q.light() * 0x01010101 ? 0 : 0x8000);
    }

    private static void register(final Int2IntOpenHashMap palette, final IntArrayList states, final int state) {
        if (palette.containsKey(state)) return;
        if (states.size() == 4096) throw new IllegalArgumentException("Invalid palette size");
        palette.put(state, states.size());
        states.add(state);
    }

    private static <T> void writePacked(final RegistryFriendlyByteBuf buffer, final List<T> entries,
                                        final Int2IntOpenHashMap palette, final int bits,
                                        final java.util.function.ToIntFunction<T> state) {
        int packed = 0, used = 0;
        for (final T item : entries) {
            packed |= palette.get(state.applyAsInt(item)) << used;
            used += bits;
            if (used != 8) continue;
            buffer.writeByte(packed);
            packed = used = 0;
        }
        if (used != 0) buffer.writeByte(packed);
    }
}
