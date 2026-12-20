package me.lilyorb.meshy.network;

import me.lilyorb.meshy.mesh.OcclusionCode;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.mesh.PackedBiomes;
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
                          List<Quad> quads, List<ModelBlock> models, PackedBiomes packed, SurfaceSeed seed) implements CustomPacketPayload {
    public static final Type<MeshPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "chunk_mesh"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshPayload> CODEC =
            StreamCodec.of((buffer, payload) -> payload.write(buffer), MeshPayload::read);
    private static final int[] EMPTY_PALETTE = new int[0];
    public static final int MAX_QUADS = 4096;
    
    public static final int MAX_PARTS = 4;
    public static final int MAX_SECTIONS = 64;

    public MeshPayload(final int chunkX, final int chunkZ, final int sectionY, final long revision, final int part,
                       final boolean last, final int[] biomeIds, final List<Quad> quads, final List<ModelBlock> models) {
        this(chunkX, chunkZ, sectionY, revision, part, last, biomeIds, quads, models, null);
    }

    public MeshPayload(final int x, final int z, final int y, final long revision, final int part, final boolean last,
                       final int[] ids, final List<Quad> faces, final List<ModelBlock> models, final PackedBiomes field) {
        this(x,z,y,revision,part,last,ids,faces,models,field,null);
    }

    public MeshPayload {
        if (packed != null && biomeIds != null) throw new IllegalArgumentException("Duplicate biome field");
        if (biomeIds != null) biomeIds = SectionBiomes.compact(biomeIds);
    }


    public int[] biomeIds() {
        return packed == null ? biomeIds : packed.unpack();
    }

    public boolean hasBiomes() {
        return packed != null || biomeIds != null;
    }

    public int biomeHash() {
        return packed == null ? Arrays.hashCode(biomeIds) : packed.arrayHash();
    }

    public PackedBiomes field() {
        if (packed != null || biomeIds == null) return packed;
        return biomeIds.length == 1 ? PackedBiomes.single(biomeIds[0]) : new PackedBiomes(biomeIds);
    }

    public int uniformBiome() {
        if (!hasBiomes() || mixedBiomes()) throw new IllegalStateException("Expected a uniform biome field");
        return biome(0);
    }

    public boolean mixedBiomes() {
        return packed == null ? biomeIds != null && biomeIds.length > 1 : !packed.uniform();
    }

    public boolean sameBiomes(final MeshPayload other) {
        if (packed != null && other.packed != null) return packed.equals(other.packed);
        return Arrays.equals(biomeIds(), other.biomeIds());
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
        return readBody(buffer, chunkX, chunkZ, sectionY, revision, part, last, null);
    }

    static MeshPayload readBody(final RegistryFriendlyByteBuf buffer, final int chunkX, final int chunkZ,
                                final int sectionY, final long revision, final int part, final boolean last,
                                final PackedBiomes inherited) {
        final int paletteSize = buffer.readVarInt();
        if (paletteSize < 0 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid mesh palette size: " + paletteSize);
        }
        if (paletteSize > buffer.readableBytes()) throw new IllegalArgumentException("Truncated state palette");
        final int[] palette = paletteSize == 0 ? EMPTY_PALETTE : new int[paletteSize];
        for (int index = 0; index < paletteSize; index++) {
            palette[index] = buffer.readVarInt();
            if (palette[index] <= 0) throw new IllegalArgumentException("Invalid block state");
        }
        final int count = buffer.readVarInt();
        if (count < 0 || count > MAX_QUADS || count > 0 && paletteSize == 0) {
            throw new IllegalArgumentException("Invalid mesh quad count: " + count);
        }
        
        int lastSide = 0;
        final int sharedBiome = count == 0 ? -1 : readSharedBiome(buffer);
        final int start = buffer.readerIndex();
        buffer.skipBytes(count * 5);
        final int bits = stateBits(paletteSize);
        final int faceBits = count >= MAX_QUADS / 2 ? bits : 0;
        final int quadStart = skipPacked(buffer, count, faceBits);
        final Quad[] quads = count == 0 ? null : new Quad[count];
        int area = 0;
        int previousUV = 0;
        int previousState = 0;
        for (int i = 0; i < count; i++) {
            previousUV = (previousUV + buffer.getUnsignedByte(start + i)) & 255;
            final int code = previousUV | ((lastSide += buffer.getUnsignedByte(start + count + i)) & 255) << 8;
            final int direction = code >>> 12 & 7;
            final int plane = (code >>> 8 & 15) + (direction & 1), u = code & 15, v = code >>> 4 & 15;
            final int axis = direction / 2, size = buffer.getUnsignedByte(start + 2 * count + i);
            final int light = buffer.getUnsignedByte(start + 3 * count + i);
            final int ao = buffer.getUnsignedByte(start + 4 * count + i);
            int state = paletteSize == 1 ? 0 : faceBits == 0 ? buffer.readVarInt()
                    : readPacked(buffer, quadStart, faceBits, i);
            if (state < 0 || state >= paletteSize) throw new IllegalArgumentException("Invalid mesh state");
            if (paletteSize > 128) {
                state += previousState;
                if (state >= paletteSize) state -= paletteSize;
                previousState = state;
            }
            final int biome = sharedBiome < 0 ? buffer.readVarInt() : sharedBiome;
            final Quad q = new Quad(palette[state], direction, axis == 0 ? plane : axis == 1 ? v : u,
                    axis == 0 ? u : axis == 1 ? plane : v, axis == 0 ? v : axis == 1 ? u : plane,
                    1 + (size & 15), 1 + (size >>> 4), light, biome,
                    (code & 0x8000) == 0 ? light * 0x01010101 : buffer.readInt(), ao);
            validate(q);
            quads[i] = q;
            area += q.width() * q.height();
        }
        final int modelCount = buffer.readVarInt();
        if (modelCount < 0 || modelCount > 4096 || modelCount > 0 && paletteSize == 0) {
            throw new IllegalArgumentException("Invalid model descriptor count");
        }
        final int modelBiome = modelCount == 0 ? -1 : readSharedBiome(buffer);
        final int base = buffer.readerIndex();
        int previousXZ = 0;
        buffer.skipBytes(modelCount * 4);
        final int modelStart = skipPacked(buffer, modelCount, bits);
        final List<ModelBlock> models = modelCount == 0 ? List.of() : new ArrayList<>(modelCount);
        for (int i = 0; i < modelCount; i++) {
            previousXZ = (previousXZ + buffer.getUnsignedByte(base + i)) & 255;
            final int position = previousXZ | buffer.getUnsignedByte(base + modelCount + i) << 8;
            final int light = buffer.getUnsignedByte(base + modelCount * 2 + i);
            final int flags = buffer.getUnsignedByte(base + modelCount * 3 + i);
            final int state = paletteSize == 1 ? 0 : bits == 0 ? buffer.readVarInt() : readPacked(buffer, modelStart, bits, i);
            if (state < 0 || state >= paletteSize || (flags & 192) == 128)
                throw new IllegalArgumentException("Invalid model descriptor");
            final int biome = modelBiome < 0 ? buffer.readVarInt() : modelBiome;
            final int faces = flags & 63;
            final int heights = faces == 0 ? 0 : buffer.readInt();
            final long ao = (flags & 64) == 0 ? 0 : (flags & 128) != 0
                    ? OcclusionCode.unpack(buffer.readUnsignedByte() << 16 | buffer.readUnsignedShort())
                    : (long) buffer.readUnsignedShort() << 32 | Integer.toUnsignedLong(buffer.readInt());
            final ModelBlock model = new ModelBlock(position, palette[state], light, biome, faces,
                    heights, ao, faces == 0 ? light : buffer.readUnsignedByte());
            validate(model);
            models.add(model);
        }
        final PackedBiomes field = part != 0 ? null : inherited == null ? readBiomes(buffer) : inherited;
        return new MeshPayload(chunkX, chunkZ, sectionY, revision, part, last, null,
                count == 0 ? List.of() : new DecodedFaces(quads, area),
                modelCount == 0 ? List.of() : Collections.unmodifiableList(models), field);
    }

    private void write(final RegistryFriendlyByteBuf buffer) {
        checkHeader();
        buffer.writeVarInt(this.chunkX);
        buffer.writeVarInt(this.chunkZ);
        buffer.writeVarInt(this.sectionY);
        buffer.writeVarLong(this.revision);
        buffer.writeVarInt(this.part);
        buffer.writeBoolean(this.last);
        writeBody(buffer, false);
    }

    void checkHeader() {
        if (revision < 0 || part < 0 || part >= MAX_PARTS || quads.size() > MAX_QUADS
                || models.size() > MAX_QUADS || (biomeIds == null && packed == null) == (part == 0)
                || !last && part == MAX_PARTS - 1) throw new IllegalArgumentException("Invalid mesh header");
    }

    void writeBody(final RegistryFriendlyByteBuf buffer, final boolean inherit) {
        if (quads.isEmpty() && models.isEmpty()) {
            buffer.writeByte(0);
            buffer.writeByte(0);
            buffer.writeByte(0);
            if (part == 0 && !inherit) writeBiomes(buffer);
            return;
        }
        final Int2IntOpenHashMap palette = writePalette(buffer);
        final int stateCount = palette == null ? 1 : palette.size();
        writeDescriptors(buffer, palette, stateCount);
        if (part == 0 && !inherit) writeBiomes(buffer);
    }

    private Int2IntOpenHashMap writePalette(final RegistryFriendlyByteBuf buffer) {
        final int first = quads.isEmpty() ? models.getFirst().stateId() : quads.getFirst().stateId();
        if (uniformState(first)) {
            buffer.writeVarInt(1);
            buffer.writeVarInt(first);
            return null;
        }
        final Int2IntOpenHashMap palette = new Int2IntOpenHashMap();
        final IntArrayList states = new IntArrayList();
        for (final Quad quad : quads) register(palette, states, quad.stateId());
        for (final ModelBlock model : models) register(palette, states, model.stateId());
        buffer.writeVarInt(states.size());
        for (int i = 0; i < states.size(); i++) buffer.writeVarInt(states.getInt(i));
        return palette;
    }

    private boolean uniformState(final int first) {
        for (final Quad q : quads) if (q.stateId() != first) return false;
        for (final ModelBlock m : models) if (m.stateId() != first) return false;
        return true;
    }

    private void writeDescriptors(final RegistryFriendlyByteBuf buffer, final Int2IntOpenHashMap palette,
                                  final int stateCount) {
        final int bits = stateBits(stateCount);
        buffer.writeVarInt(this.quads.size());
        int sharedBiome = quads.isEmpty() ? -1 : quads.getFirst().biomeId();
        for (final Quad q : quads) if (q.biomeId() != sharedBiome) { sharedBiome = -1; break; }
        if (!quads.isEmpty()) buffer.writeVarInt(sharedBiome + 1);
        int previousUV = 0;
        int previousState = 0;
        for (final Quad q : quads) {
            validate(q);
            final int code = location(q);
            buffer.writeByte(code - previousUV);
            previousUV = code;
        }
        int lastSide = 0;
        for (final Quad q : quads) {
            final int side = location(q) >>> 8;
            buffer.writeByte(side - lastSide);
            lastSide = side;
        }
        for (final Quad q : quads) buffer.writeByte(q.width() - 1 | (q.height() - 1) << 4);
        for (final Quad q : quads) buffer.writeByte(q.light());
        for (final Quad q : quads) buffer.writeByte(q.ambientOcclusion());
        final boolean packFaces = bits != 0 && quads.size() >= MAX_QUADS / 2;
        if (packFaces) writePacked(buffer, quads, palette, bits, Quad::stateId);
        for (final Quad q : quads) {
            if (stateCount > 128) {
                final int state = palette.get(q.stateId());
                final int delta = state - previousState;
                buffer.writeVarInt(delta < 0 ? delta + stateCount : delta);
                previousState = state;
            } else if (!packFaces && stateCount != 1) buffer.writeVarInt(palette.get(q.stateId()));
            if (sharedBiome < 0) buffer.writeVarInt(q.biomeId());
            if (q.cornerLights() != q.light() * 0x01010101) buffer.writeInt(q.cornerLights());
        }
        buffer.writeVarInt(this.models.size());
        int modelBiome = models.isEmpty() ? -1 : models.getFirst().biomeId();
        for (final ModelBlock m : models) if (m.biomeId() != modelBiome) { modelBiome = -1; break; }
        if (!models.isEmpty()) buffer.writeVarInt(modelBiome + 1);
        int previousXZ = 0;
        for (final ModelBlock m : models) {
            validate(m);
            buffer.writeByte(m.position() - previousXZ);
            previousXZ = m.position();
        }
        for (final ModelBlock m : models) buffer.writeByte(m.position() >>> 8);
        for (final ModelBlock m : models) buffer.writeByte(m.light());
        int[] masks = null;
        int modelIndex = 0;
        for (final ModelBlock m : models) {
            final int mask = m.faceAo() == 0 ? 0 : OcclusionCode.pack(m.faceAo());
            if (mask != 0) {
                if (masks == null) masks = new int[models.size()];
                masks[modelIndex] = mask;
            }
            modelIndex++;
            buffer.writeByte(m.fluidFaces() | (mask == 0 ? 0 : mask < 0 ? 64 : 192));
        }
        modelIndex = 0;
        if (bits != 0) writePacked(buffer, models, palette, bits, ModelBlock::stateId);
        for (final ModelBlock m : models) {
            if (bits == 0 && stateCount != 1) buffer.writeVarInt(palette.get(m.stateId()));
            if (modelBiome < 0) buffer.writeVarInt(m.biomeId());
            if (m.fluidFaces() != 0) buffer.writeInt(m.fluidHeights());
            final int mask = masks == null ? 0 : masks[modelIndex++];
            if (mask > 0) {
                buffer.writeByte(mask >>> 16);
                buffer.writeShort(mask);
            } else if (mask < 0) {
                buffer.writeShort((int) (m.faceAo() >>> 32));
                buffer.writeInt((int) m.faceAo());
            }
            if (m.fluidFaces() != 0) buffer.writeByte(m.fluidLight());
        }
    }

    
    private static int location(final Quad q) {
        final int axis = q.direction() / 2;
        final int plane = axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
        final int u = axis == 0 ? q.y() : axis == 1 ? q.z() : q.x();
        final int v = axis == 0 ? q.z() : axis == 1 ? q.x() : q.y();
        return u | v << 4 | (plane - (q.direction() & 1)) << 8 | q.direction() << 12
                | (q.cornerLights() == q.light() * 0x01010101 ? 0 : 0x8000);
    }

    private static int readSharedBiome(final FriendlyByteBuf buffer) {
        final int code = buffer.readVarInt();
        if (code < 0 || code > 1_000_001) throw new IllegalArgumentException("Invalid shared biome");
        return code - 1;
    }

    private static PackedBiomes readBiomes(final FriendlyByteBuf buffer) {
        final int header = buffer.readVarInt();
        final boolean repeated = (header & 8192) != 0;
        final int paletteSize = header & ~8192;
        if (repeated && (paletteSize < 2 || paletteSize > 256) || paletteSize < 1 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid biome palette size: " + paletteSize);
        }

        if (paletteSize > buffer.readableBytes()) throw new IllegalArgumentException("Truncated biome palette");
        if (paletteSize == 1) return PackedBiomes.single(buffer.readVarInt());
        final int[] palette = new int[paletteSize];
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = buffer.readVarInt();
            if (palette[i] < 0 || palette[i] > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        }

        final int bits = Integer.SIZE - Integer.numberOfLeadingZeros(paletteSize - 1);
        final int cells = repeated ? 256 : 4096;
        if (buffer.readableBytes() < cells * bits / 8) throw new IllegalArgumentException("Truncated biome indices");
        return PackedBiomes.decode(palette, repeated, buffer::readUnsignedByte);
    }

    private int biome(final int cell) {
        final int id = packed == null ? biomeIds[cell] : packed.get(cell);
        if (id < 0 || id > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        return id;
    }

    private void writeBiomes(final FriendlyByteBuf buffer) {
        if (!mixedBiomes()) {
            buffer.writeVarInt(1);
            buffer.writeVarInt(biome(0));
            return;
        }

        final Int2IntOpenHashMap lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);

        final IntArrayList palette = new IntArrayList();

        final boolean repeated = packed == null ? Arrays.equals(biomeIds, 0, 3840, biomeIds, 256, 4096)
                : packed.repeatedLayers();
        final int cells = repeated ? 256 : 4096;
        for (int i = 0; i < cells; i++) {
            final int biomeId = biome(i);
            int index = lookup.get(biomeId);

            if (index == -1) {
                index = palette.size();
                palette.add(biomeId);
                lookup.put(biomeId, index);
            }
        }

        buffer.writeVarInt(palette.size() | (repeated ? 8192 : 0));
        for (int i = 0; i < palette.size(); i++) {
            buffer.writeVarInt(palette.getInt(i));
        }

        final int bits = 32 - Integer.numberOfLeadingZeros(palette.size() - 1);

        int accumulator = 0, availableBits = 0;

        for (int i = 0; i < cells; i++) {
            final int index = lookup.get(biome(i));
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

    
    public record Quad(int stateId, int direction, int x, int y, int z, int width, int height,
                       int light, int biomeId, int cornerLights, int ambientOcclusion) {
    }

    public record ModelBlock(int position, int stateId, int light, int biomeId, int fluidFaces,
                             int fluidHeights, long faceAo, int fluidLight) {
        public ModelBlock(final int position, final int stateId, final int light, final int biomeId, final int fluidFaces, final int fluidHeights) {
            this(position, stateId, light, biomeId, fluidFaces, fluidHeights, 0L, light);
        }
    }


    private static final class DecodedFaces extends AbstractList<Quad> implements RandomAccess {
        private final Quad[] faces;
        private final int area;

        private DecodedFaces(final Quad[] faces, final int area) {
            this.faces = faces;
            this.area = area;
        }

        @Override public Quad get(final int index) { return faces[index]; }
        @Override public int size() { return faces.length; }
    }

    public int faceArea() {
        if (quads instanceof final DecodedFaces decoded) return decoded.area;
        int sum = 0;
        for (final Quad q : quads) sum += q.width() * q.height();
        return sum;
    }

    private static void register(final Int2IntOpenHashMap palette, final IntArrayList states, final int state) {
        if (palette.containsKey(state)) return;
        if (states.size() == 4096) throw new IllegalArgumentException("Invalid palette size");
        palette.put(state, states.size());
        states.add(state);
    }

    private static int stateBits(final int size) {
        if (size < 2 || size > 16) return 0;
        return size == 2 ? 1 : size <= 4 ? 2 : 4;
    }

    private static int readPacked(final RegistryFriendlyByteBuf buffer, final int start, final int bits, final int i) {
        final int offset = bits * i;
        return buffer.getUnsignedByte(start + (offset >>> 3)) >>> (offset & 7) & ((1 << bits) - 1);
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

    private static int skipPacked(final RegistryFriendlyByteBuf buffer, final int count, final int bits) {
        final int start = buffer.readerIndex();
        if (bits == 0) return start;
        final int length = count * bits;
        final int bytes = (length + 7) >>> 3;
        if (bytes > buffer.readableBytes()) throw new IllegalArgumentException("Truncated state indices");
        buffer.skipBytes(bytes);
        if ((length & 7) != 0 && buffer.getUnsignedByte(start + bytes - 1) >>> (length & 7) != 0)
            throw new IllegalArgumentException("Nonzero state padding");
        return start;
    }

    public int copyFaces(final Quad[] target, final int offset) {
        final int length = quads.size();
        Objects.checkFromIndexSize(offset, length, target.length);
        if (quads instanceof DecodedFaces decoded) {
            System.arraycopy(decoded.faces, 0, target, offset, length);
        } else {
            int cursor = offset;
            for (final Quad q : quads) target[cursor++] = q;
        }
        return offset + length;
    }
}
