package me.lilyorb.meshy.network;

import me.lilyorb.meshy.mesh.SectionBiomes;
import java.util.*;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshPayload(int chunkX, int chunkZ, int sectionY, long revision, int part, boolean last, int[] biomeIds,
                          List<Quad> quads, List<ModelBlock> models) implements CustomPacketPayload {
    public static final Type<MeshPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "chunk_mesh"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshPayload> CODEC =
            StreamCodec.of((buffer, payload) -> payload.write(buffer), MeshPayload::read);
    public static final int MAX_QUADS = 4096;
    // 17 planes on three axes, each covering at most 256 input cells.
    public static final int MAX_PARTS = 4;
    public static final int MAX_SECTIONS = 64;

    public MeshPayload {
        if (biomeIds != null) biomeIds = SectionBiomes.compact(biomeIds);
    }


    private static MeshPayload read(final RegistryFriendlyByteBuf buffer) {
        final int chunkX = buffer.readVarInt();
        final int chunkZ = buffer.readVarInt();
        final int sectionY = buffer.readVarInt();
        final long revision = buffer.readVarLong();
        final int part = buffer.readVarInt();
        if (revision < 0 || part < 0 || part >= MAX_PARTS) {
            throw new IllegalArgumentException("Invalid mesh revision or part");
        }
        final int finalFlag = buffer.readUnsignedByte();
        if (finalFlag > 1 || finalFlag == 0 && part == MAX_PARTS - 1)
            throw new IllegalArgumentException("Invalid final part");
        final boolean last = finalFlag != 0;
        final int paletteSize = buffer.readVarInt();
        if (paletteSize < 0 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid mesh palette size: " + paletteSize);
        }
        final int[] palette = new int[paletteSize];
        for (int index = 0; index < paletteSize; index++) {
            palette[index] = buffer.readVarInt();
            if (palette[index] <= 0) throw new IllegalArgumentException("Invalid block state");
        }
        final int count = buffer.readVarInt();
        if (count < 0 || count > MAX_QUADS) {
            throw new IllegalArgumentException("Invalid mesh quad count: " + count);
        }
        // Five fixed byte columns. Absolute reads avoid a second set of staging arrays.
        int lastSide = 0;
        final int sharedBiome = count == 0 ? -1 : readSharedBiome(buffer);
        final int start = buffer.readerIndex();
        buffer.skipBytes(count * 5);
        final List<Quad> quads = new ArrayList<>(count);
        int previousUV = 0;
        for (int i = 0; i < count; i++) {
            previousUV = (previousUV + buffer.getUnsignedByte(start + i)) & 255;
            final int code = previousUV | ((lastSide += buffer.getUnsignedByte(start + count + i)) & 255) << 8;
            final int direction = code >>> 12 & 7;
            final int plane = (code >>> 8 & 15) + (direction & 1), u = code & 15, v = code >>> 4 & 15;
            final int axis = direction / 2, size = buffer.getUnsignedByte(start + 2 * count + i);
            final int light = buffer.getUnsignedByte(start + 3 * count + i);
            final int ao = buffer.getUnsignedByte(start + 4 * count + i);
            final int state = paletteSize == 1 ? 0 : buffer.readVarInt();
            if (state < 0 || state >= paletteSize) throw new IllegalArgumentException("Invalid mesh state");
            final int biome = sharedBiome < 0 ? buffer.readVarInt() : sharedBiome;
            final Quad q = new Quad(palette[state], direction, axis == 0 ? plane : axis == 1 ? v : u,
                    axis == 0 ? u : axis == 1 ? plane : v, axis == 0 ? v : axis == 1 ? u : plane,
                    1 + (size & 15), 1 + (size >>> 4), light, biome,
                    (code & 0x8000) == 0 ? light * 0x01010101 : buffer.readInt(), ao);
            validate(q);
            quads.add(q);
        }
        final int modelCount = buffer.readVarInt();
        if (modelCount < 0 || modelCount > 4096) {
            throw new IllegalArgumentException("Invalid model descriptor count");
        }
        final List<ModelBlock> models = new ArrayList<>(modelCount);
        final int modelBiome = modelCount == 0 ? -1 : readSharedBiome(buffer);
        final int base = buffer.readerIndex();
        int previousXZ = 0;
        buffer.skipBytes(modelCount * 4);
        for (int i = 0; i < modelCount; i++) {
            previousXZ = (previousXZ + buffer.getUnsignedByte(base + i)) & 255;
            int position = previousXZ | buffer.getUnsignedByte(base + modelCount + i) << 8;
            int light = buffer.getUnsignedByte(base + modelCount * 2 + i);
            int flags = buffer.getUnsignedByte(base + modelCount * 3 + i);
            int state = paletteSize == 1 ? 0 : buffer.readVarInt();
            if (state < 0 || state >= paletteSize || (flags & 128) != 0)
                throw new IllegalArgumentException("Invalid model descriptor");
            int biome = modelBiome < 0 ? buffer.readVarInt() : modelBiome, faces = flags & 63;
            int heights = faces == 0 ? 0 : buffer.readInt();
            long ao = (flags & 64) == 0 ? 0 : (long) buffer.readUnsignedShort() << 32
                    | Integer.toUnsignedLong(buffer.readInt());
            ModelBlock model = new ModelBlock(position, palette[state], light, biome, faces,
                    heights, ao, faces == 0 ? light : buffer.readUnsignedByte());
            validate(model);
            models.add(model);
        }
        final int[] biomeIds = part == 0 ? readBiomes(buffer) : null;
        return new MeshPayload(chunkX, chunkZ, sectionY, revision, part, last, biomeIds,
                List.copyOf(quads), List.copyOf(models));
    }

    private void write(final RegistryFriendlyByteBuf buffer) {
        if (revision < 0 || part < 0 || part >= MAX_PARTS || quads.size() > MAX_QUADS
                || models.size() > MAX_QUADS || (biomeIds != null) != (part == 0)
                || !last && part == MAX_PARTS - 1) throw new IllegalArgumentException("Invalid mesh header");
        buffer.writeVarInt(this.chunkX);
        buffer.writeVarInt(this.chunkZ);
        buffer.writeVarInt(this.sectionY);
        buffer.writeVarLong(this.revision);
        buffer.writeVarInt(this.part);
        buffer.writeBoolean(this.last);
        final Map<Integer, Integer> palette = new HashMap<>();
        for (final Quad quad : this.quads) {
            palette.computeIfAbsent(quad.stateId(), ignored -> palette.size());
        }
        for (final ModelBlock model : this.models) {
            palette.computeIfAbsent(model.stateId(), ignored -> palette.size());
        }
        if (palette.size() > 4096) throw new IllegalArgumentException("Invalid palette size");
        buffer.writeVarInt(palette.size());
        final int[] states = new int[palette.size()];
        palette.forEach((state, index) -> states[index] = state);
        for (final int state : states) {
            buffer.writeVarInt(state);
        }
        buffer.writeVarInt(this.quads.size());
        int sharedBiome = quads.isEmpty() ? -1 : quads.getFirst().biomeId();
        for (Quad q : quads) if (q.biomeId() != sharedBiome) { sharedBiome = -1; break; }
        if (!quads.isEmpty()) buffer.writeVarInt(sharedBiome + 1);
        int previousUV = 0;
        for (Quad q : quads) {
            validate(q);
            int code = location(q);
            buffer.writeByte(code - previousUV);
            previousUV = code;
        }
        int lastSide = 0;
        for (Quad q : quads) {
            int side = location(q) >>> 8;
            buffer.writeByte(side - lastSide);
            lastSide = side;
        }
        for (Quad q : quads) buffer.writeByte(q.width() - 1 | (q.height() - 1) << 4);
        for (Quad q : quads) buffer.writeByte(q.light());
        for (Quad q : quads) buffer.writeByte(q.ambientOcclusion());
        for (Quad q : quads) {
            if (palette.size() != 1) buffer.writeVarInt(palette.get(q.stateId()));
            if (sharedBiome < 0) buffer.writeVarInt(q.biomeId());
            if (q.cornerLights() != q.light() * 0x01010101) buffer.writeInt(q.cornerLights());
        }
        buffer.writeVarInt(this.models.size());
        int modelBiome = models.isEmpty() ? -1 : models.getFirst().biomeId();
        for (ModelBlock m : models) if (m.biomeId() != modelBiome) { modelBiome = -1; break; }
        if (!models.isEmpty()) buffer.writeVarInt(modelBiome + 1);
        int previousXZ = 0;
        for (ModelBlock m : models) {
            validate(m);
            buffer.writeByte(m.position() - previousXZ);
            previousXZ = m.position();
        }
        for (ModelBlock m : models) buffer.writeByte(m.position() >>> 8);
        for (ModelBlock m : models) buffer.writeByte(m.light());
        for (ModelBlock m : models) buffer.writeByte(m.fluidFaces() | (m.faceAo() == 0 ? 0 : 64));
        for (ModelBlock m : models) {
            if (palette.size() != 1) buffer.writeVarInt(palette.get(m.stateId()));
            if (modelBiome < 0) buffer.writeVarInt(m.biomeId());
            if (m.fluidFaces() != 0) buffer.writeInt(m.fluidHeights());
            if (m.faceAo() != 0) {
                buffer.writeShort((int) (m.faceAo() >>> 32));
                buffer.writeInt((int) m.faceAo());
            }
            if (m.fluidFaces() != 0) buffer.writeByte(m.fluidLight());
        }
        if (this.part == 0) {
            writeBiomes(buffer, this.biomeIds);
        }
    }

    // U and V follow the greedy scan. Encode the owner to fit plane 16 into four bits.
    private static int location(Quad q) {
        int axis = q.direction() / 2;
        int plane = axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
        int u = axis == 0 ? q.y() : axis == 1 ? q.z() : q.x();
        int v = axis == 0 ? q.z() : axis == 1 ? q.x() : q.y();
        return u | v << 4 | (plane - (q.direction() & 1)) << 8 | q.direction() << 12
                | (q.cornerLights() == q.light() * 0x01010101 ? 0 : 0x8000);
    }

    private static int readSharedBiome(FriendlyByteBuf buffer) {
        int code = buffer.readVarInt();
        if (code < 0 || code > 1_000_001) throw new IllegalArgumentException("Invalid shared biome");
        return code - 1;
    }

    private static int[] readBiomes(final FriendlyByteBuf buffer) {
        final int paletteSize = buffer.readVarInt();
        if (paletteSize < 1 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid biome palette size: " + paletteSize);
        }

        final int[] palette = new int[paletteSize];
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = buffer.readVarInt();
            if (palette[i] < 0 || palette[i] > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        }

        if (paletteSize == 1) {
            return palette;
        }

        final int[] biomeIds = new int[4096];
        final int bits = 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
        final int mask = (1 << bits) - 1;

        int accumulator = 0, availableBits = 0;

        for (int i = 0; i < 4096; i++) {
            while (availableBits < bits) {
                accumulator |= buffer.readUnsignedByte() << availableBits;
                availableBits += 8;
            }

            final int index = accumulator & mask;

            if (index >= paletteSize) {
                throw new IllegalArgumentException("Invalid biome palette index: " + index);
            }

            biomeIds[i] = palette[index];

            accumulator >>>= bits;
            availableBits -= bits;
        }

        return biomeIds;
    }

    private static void writeBiomes(final FriendlyByteBuf buffer, final int[] biomeIds) {
        for (final int id : biomeIds) {
            if (id < 0 || id > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        }
        final int first = biomeIds[0];
        boolean uniform = true;
        for (final int id : biomeIds) {
            if (id != first) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            buffer.writeVarInt(1);
            buffer.writeVarInt(first);
            return;
        }

        final Int2IntOpenHashMap lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);

        final IntArrayList palette = new IntArrayList();

        for (int i = 0; i < 4096; i++) {
            final int biomeId = biomeIds[i];
            int index = lookup.get(biomeId);

            if (index == -1) {
                index = palette.size();
                palette.add(biomeId);
                lookup.put(biomeId, index);
            }
        }

        buffer.writeVarInt(palette.size());
        for (int i = 0; i < palette.size(); i++) {
            buffer.writeVarInt(palette.getInt(i));
        }

        final int bits = 32 - Integer.numberOfLeadingZeros(palette.size() - 1);

        int accumulator = 0, availableBits = 0;

        for (final int id : biomeIds) {
            final int index = lookup.get(id);
            accumulator |= index << availableBits;
            availableBits += bits;

            while (availableBits >= 8) {
                buffer.writeByte(accumulator & 0xFF);
                accumulator >>>= 8;
                availableBits -= 8;
            }
        }
    }

    private static void validate(final Quad quad) {
        if (quad.stateId() <= 0 || quad.direction() < 0 || quad.direction() > 5
                || quad.x() < 0 || quad.x() > 16 || quad.y() < 0 || quad.y() > 16
                || quad.z() < 0 || quad.z() > 16 || quad.width() < 1 || quad.width() > 16
                || quad.height() < 1 || quad.height() > 16 || quad.light() < 0 || quad.light() > 255
                || quad.biomeId() < 0 || quad.biomeId() > 1_000_000
                || quad.ambientOcclusion() < 0 || quad.ambientOcclusion() > 255) {
            throw new IllegalArgumentException("Invalid mesh quad");
        }
        final int axis = quad.direction() / 2;
        final int plane = axis == 0 ? quad.x() : axis == 1 ? quad.y() : quad.z();
        final int u = axis == 0 ? quad.y() : axis == 1 ? quad.z() : quad.x();
        final int v = axis == 0 ? quad.z() : axis == 1 ? quad.x() : quad.y();
        if (plane < (quad.direction() & 1) || plane > 15 + (quad.direction() & 1)
                || u + quad.width() > 16 || v + quad.height() > 16) {
            throw new IllegalArgumentException("Mesh quad exceeds its section");
        }
    }

    private static void validate(final ModelBlock model) {
        if (model.position() < 0 || model.position() > 4095 || model.stateId() <= 0
                || model.light() < 0 || model.light() > 255 || model.biomeId() < 0
                || model.biomeId() > 1_000_000 || model.fluidFaces() < 0
                || model.fluidFaces() > 63 || model.fluidLight() < 0 || model.fluidLight() > 255
                || model.fluidFaces() == 0 && (model.fluidLight() != model.light() || model.fluidHeights() != 0)
                || (model.faceAo() >>> 48) != 0) {
            throw new IllegalArgumentException("Invalid model descriptor");
        }
    }

    @Override
    public @NonNull Type<MeshPayload> type() {
        return TYPE;
    }

    // -X, +X, -Y, +Y, -Z, +Z and width and height follow cyclic axes
    public record Quad(int stateId, int direction, int x, int y, int z, int width, int height,
                       int light, int biomeId, int cornerLights, int ambientOcclusion) {
    }

    public record ModelBlock(int position, int stateId, int light, int biomeId, int fluidFaces,
                             int fluidHeights, long faceAo, int fluidLight) {
        public ModelBlock(int position, int stateId, int light, int biomeId, int fluidFaces, int fluidHeights) {
            this(position, stateId, light, biomeId, fluidFaces, fluidHeights, 0L, light);
        }
    }

}
