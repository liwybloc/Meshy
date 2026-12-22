package me.lilyorb.meshy.network;

import java.util.*;
import me.lilyorb.meshy.mesh.ModelNeighborhood;
import me.lilyorb.meshy.mesh.OcclusionCode;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.VoxelBits;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import static me.lilyorb.meshy.network.MeshPayload.*;

final class MeshReader {
    private MeshReader() {}

    public static MeshPayload readBody(final RegistryFriendlyByteBuf buffer, final int chunkX, final int chunkZ,
                                       final int sectionY, final long revision, final int part, final boolean last,
                                       final PackedBiomes inherited, final int[] halo) {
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
        final int modelHeader = buffer.readVarInt();
        final boolean sharedAo = (modelHeader & 8192) != 0;
        final boolean bitmap = (modelHeader & 16384) != 0;
        final boolean localBiomes = (modelHeader & 32768) != 0;
        final boolean gaps = (modelHeader & MODEL_GAPS) != 0;
        final boolean sharedLight = (modelHeader & MODEL_SHARED_LIGHT) != 0;
        final boolean noFlags = (modelHeader & MODEL_NO_FLAGS) != 0;
        final boolean compactFluids = (modelHeader & ModelFluids.COMPACT) != 0;
        final boolean spatial = (modelHeader & MeshWriter.MODEL_SPATIAL) != 0;
        if (spatial && !bitmap) throw new IllegalArgumentException("Missing model occupancy");
        final boolean spatialGrid = (modelHeader & MeshWriter.SPATIAL_GRID) != 0;
        if (spatialGrid && !sharedAo) throw new IllegalArgumentException("Missing occlusion grid");
        final int modelCount = modelHeader & ~(MeshWriter.SPATIAL_GRID | MeshWriter.MODEL_SPATIAL | ModelFluids.COMPACT | 8192 | 16384 | 32768 | MODEL_GAPS | MODEL_SHARED_LIGHT | MODEL_NO_FLAGS);
        if (compactFluids && (modelCount < 4 || noFlags)) throw new IllegalArgumentException("Invalid fluid encoding");
        if ((gaps || sharedLight || noFlags) && modelCount < 8 || gaps && (bitmap || modelCount >= 256))
            throw new IllegalArgumentException("Invalid compact models");
        if (bitmap && modelCount < (spatial ? 24 : 256) || localBiomes && (part != 0 || modelCount == 0))
            throw new IllegalArgumentException("Invalid model modes");
        if (sharedAo && modelCount < 128) throw new IllegalArgumentException("Invalid AO grid");
        if (modelCount < 0 || modelCount > 4096 || modelCount > 0 && paletteSize == 0) {
            throw new IllegalArgumentException("Invalid model descriptor count");
        }
        final PackedBiomes early = localBiomes && inherited == null ? readBiomes(buffer) : inherited;
        final int modelBiome = modelCount == 0 || localBiomes ? -1 : readSharedBiome(buffer);
        final byte[] grid = spatialGrid ? readField(buffer, 18) : sharedAo ? new byte[ModelNeighborhood.BYTES] : null;
        if (sharedAo && !spatialGrid) buffer.readBytes(grid);
        final byte[] positions = spatial ? readField(buffer, 16) : null;
        final int base = buffer.readerIndex();
        int previousXZ = 0;
        final int attributes = base + (spatial || gaps ? 0 : bitmap ? 512 : modelCount * 2);
        final int flagsStart = attributes + (sharedLight ? 1 : modelCount);
        buffer.skipBytes(flagsStart - base + (noFlags ? 0 : modelCount));
        int cursor = 0;
        final int modelStart = skipPacked(buffer, modelCount, bits);
        final List<ModelBlock> models = modelCount == 0 ? List.of() : new ArrayList<>(modelCount);
        for (int i = 0; i < modelCount; i++) {
            final int position;
            if (bitmap) {
                cursor = nextPosition(buffer, positions, base, cursor);
                if (cursor == 4096) throw new IllegalArgumentException("Short model map");
                position = cursor++;
            } else if (gaps) {
                final int gap = buffer.readVarInt();
                if (gap < 0 || gap >= 4096 - cursor) throw new IllegalArgumentException("Invalid model gap");
                position = cursor + gap;
                cursor = position + 1;
            } else {
                previousXZ = (previousXZ + buffer.getUnsignedByte(base + i)) & 255;
                position = previousXZ | buffer.getUnsignedByte(base + modelCount + i) << 8;
            }
            if (position >= 4096) throw new IllegalArgumentException("Invalid position");
            final int light = buffer.getUnsignedByte(attributes + (sharedLight ? 0 : i));
            final int flags = noFlags ? 0 : buffer.getUnsignedByte(flagsStart + i);
            final int state = paletteSize == 1 ? 0 : bits == 0 ? buffer.readVarInt() : readPacked(buffer, modelStart, bits, i);
            if (state < 0 || state >= paletteSize || (flags & 192) == 128)
                throw new IllegalArgumentException("Invalid model descriptor");
            final int biome = localBiomes ? early.get(position) : modelBiome < 0 ? buffer.readVarInt() : modelBiome;
            final int faces = flags & 63;
            final int code = faces != 0 && compactFluids ? buffer.readUnsignedByte() : 255;
            final int heights = faces == 0 ? 0 : code == 255 ? buffer.readInt() : ModelFluids.height(code);
            final int fluidLight = faces == 0 ? light : code == 255 ? buffer.readUnsignedByte() : ModelFluids.light(code, light);
            if (sharedAo && ((flags & 192) != 0 || position > 4095))
                throw new IllegalArgumentException("Invalid shared occlusion");
            final long ao;
            if ((flags & 192) == 64) {
                ao = (long) buffer.readUnsignedShort() << 32 | Integer.toUnsignedLong(buffer.readInt());
            } else {
                final int mask = sharedAo ? ModelNeighborhood.mask(grid, position)
                        : (flags & 128) == 0 ? 0 : buffer.readUnsignedByte() << 16 | buffer.readUnsignedShort();
                ao = OcclusionCode.unpack(halo == null ? mask : mask ^ ModelNeighborhood.predict(halo, position));
            }
            final ModelBlock model = new ModelBlock(position, palette[state], light, biome, faces,
                    heights, ao, fluidLight);
            validate(model);
            models.add(model);
        }
        if (bitmap && nextPosition(buffer, positions, base, cursor) != 4096)
            throw new IllegalArgumentException("Long model map");
        final PackedBiomes field = part != 0 ? null : early == null ? readBiomes(buffer) : early;
        return new MeshPayload(chunkX, chunkZ, sectionY, revision, part, last, null,
                count == 0 ? List.of() : new DecodedFaces(quads, area),
                modelCount == 0 ? List.of() : Collections.unmodifiableList(models), field);
    }

    private static byte[] readField(final RegistryFriendlyByteBuf buffer, final int side) {
        final int length = buffer.readVarInt();
        if (length < 4 || length >= side * side * side / 8 || length > buffer.readableBytes())
            throw new IllegalArgumentException("Invalid model field length");
        final byte[] bytes = new byte[length];
        buffer.readBytes(bytes);
        return VoxelBits.decode(bytes, side, 1);
    }

    private static int nextPosition(final RegistryFriendlyByteBuf buffer, final byte[] positions, final int base, int cursor) {
        while (cursor < 4096) {
            final int index = cursor >>> 3;
            final int bits = (positions == null ? buffer.getUnsignedByte(base + index) : positions[index] & 255) >>> (cursor & 7);
            if (bits != 0) return cursor + Integer.numberOfTrailingZeros(bits);
            cursor = (cursor | 7) + 1;
        }
        return 4096;
    }

    private static int readSharedBiome(final FriendlyByteBuf buffer) {
        final int code = buffer.readVarInt();
        if (code < 0 || code > 1_000_001) throw new IllegalArgumentException("Invalid shared biome");
        return code - 1;
    }

    private static PackedBiomes readBiomes(final FriendlyByteBuf buffer) {
        final int header = buffer.readVarInt();
        final boolean repeated = (header & 8192) != 0;
        final boolean spatial = (header & 16384) != 0;
        final int paletteSize = header & ~(8192 | 16384);
        if (spatial && (repeated || paletteSize < 2 || paletteSize > 8))
            throw new IllegalArgumentException("Bad spatial biome header");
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
        if (spatial) {
            final int length = buffer.readVarInt();
            if (length < 4 || length >= bits * 512 || length > buffer.readableBytes())
                throw new IllegalArgumentException("Bad spatial biome length");
            final byte[] data = new byte[length];
            buffer.readBytes(data);
            final var raw = java.nio.ByteBuffer.wrap(VoxelBits.decode(data,16,bits));
            if (paletteSize == 2) return PackedBiomes.decodePair(palette[0], palette[1], false,
                    () -> Long.reverseBytes(raw.getLong()));
            return PackedBiomes.decode(palette, false, () -> raw.get() & 255);
        }
        if (buffer.readableBytes() < cells * bits / 8) throw new IllegalArgumentException("Truncated biome indices");
        if (paletteSize == 2) return PackedBiomes.decodePair(palette[0], palette[1], repeated,
                () -> Long.reverseBytes(buffer.readLong()));
        return PackedBiomes.decode(palette, repeated, buffer::readUnsignedByte);
    }

    private static int readPacked(final RegistryFriendlyByteBuf buffer, final int start, final int bits, final int i) {
        final int offset = bits * i;
        return buffer.getUnsignedByte(start + (offset >>> 3)) >>> (offset & 7) & ((1 << bits) - 1);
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
}
