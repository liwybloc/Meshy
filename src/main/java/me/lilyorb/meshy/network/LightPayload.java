package me.lilyorb.meshy.network;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record LightPayload(int x, int z, BitSet sky, BitSet block, BitSet emptySky, BitSet emptyBlock,
                           List<byte[]> skyLayers, List<byte[]> blockLayers) implements CustomPacketPayload {
    public static final Type<LightPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "l"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LightPayload> CODEC =
            StreamCodec.of(LightPayload::write, LightPayload::read);
    private static final int SIZE = 2048;
    private static final int PLANE = 128;
    private static final int MIXED = 16;

    public boolean useful() {
        if (sky.length() > 64 || block.length() > 64 || emptySky.length() > 64 || emptyBlock.length() > 64)
            return false;
        int saved = 0;
        for (final var layers : List.of(skyLayers, blockLayers)) {
            for (final byte[] layer : layers) {
                if (layer.length != SIZE) return false;
                if (saved < 4096) saved += trimmed(layer);
            }
        }
        return saved >= 4096;
    }

    private static int trimmed(final byte[] layer) {
        final int start = edge(layer, 0, 1, SIZE);
        return start + edge(layer, SIZE - 1, -1, SIZE - start);
    }

    private static int edge(final byte[] layer, final int first, final int step, final int limit) {
        final byte fill = layer[first];
        if (fill != 0 && fill != -1) return 0;
        int n = 0;
        while (n < limit && layer[first + n * step] == fill) n++;
        return n / PLANE * PLANE;
    }

    private static long mask(final BitSet bits) {
        if (bits.length() > 64) throw new IllegalArgumentException("Oversized light mask");
        return bits.isEmpty() ? 0 : bits.toLongArray()[0];
    }

    private static BitSet mask(final RegistryFriendlyByteBuf b) {
        return BitSet.valueOf(new long[]{b.readVarLong()});
    }

    private static void check(final BitSet data, final BitSet empty, final int count) {
        if (data.intersects(empty) || data.cardinality() != count)
            throw new IllegalArgumentException("Invalid light masks");
    }

    private static void write(final RegistryFriendlyByteBuf b, final LightPayload p) {
        check(p.sky, p.emptySky, p.skyLayers.size());
        check(p.block, p.emptyBlock, p.blockLayers.size());
        b.writeVarInt(p.x);
        b.writeVarInt(p.z);
        b.writeVarLong(mask(p.sky));
        b.writeVarLong(mask(p.block));
        b.writeVarLong(mask(p.emptySky));
        b.writeVarLong(mask(p.emptyBlock));
        for (final byte[] layer : p.skyLayers) writeLayer(b, layer);
        for (final byte[] layer : p.blockLayers) writeLayer(b, layer);
    }

    private static LightPayload read(final RegistryFriendlyByteBuf b) {
        final int x = b.readVarInt(), z = b.readVarInt();
        final BitSet sky = mask(b), block = mask(b), emptySky = mask(b), emptyBlock = mask(b);
        check(sky, emptySky, sky.cardinality());
        check(block, emptyBlock, block.cardinality());
        final var result = new LightPayload(x, z, sky, block, emptySky, emptyBlock,
                readLayers(b, sky.cardinality()), readLayers(b, block.cardinality()));
        if (b.readableBytes() != 0) throw new IllegalArgumentException("Trailing light bytes");
        return result;
    }

    private static void writeLayer(final RegistryFriendlyByteBuf b, final byte[] layer) {
        if (layer.length != SIZE) throw new IllegalArgumentException("Bad light layer");
        final int value = layer[0] & 15;
        int end = 0;
        while (end < SIZE && (layer[end] & 255) == value * 17) end++;
        if (end == SIZE) {
            b.writeByte(value);
            return;
        }
        final int start = edge(layer, 0, 1, SIZE);
        final int tail = edge(layer, SIZE - 1, -1, SIZE - start);
        b.writeByte(MIXED | (start != 0 && layer[0] == -1 ? 1 : 0)
                | (tail != 0 && layer[SIZE - 1] == -1 ? 2 : 0));
        b.writeByte((start / PLANE << 4) | (tail / PLANE));
        b.writeBytes(layer, start, SIZE - start - tail);
    }

    private static List<byte[]> readLayers(final RegistryFriendlyByteBuf b, final int count) {
        final List<byte[]> layers = new ArrayList<>(count);
        for (int n = 0; n < count; n++) {
            final int mode = b.readUnsignedByte();
            final byte[] layer = new byte[SIZE];
            if (mode < 16) Arrays.fill(layer, (byte) (mode * 17));
            else if (mode < MIXED + 4) {
                final int lengths = b.readUnsignedByte();
                final int start = (lengths >>> 4) * PLANE;
                final int end = SIZE - (lengths & 15) * PLANE;
                if (start > end) throw new IllegalArgumentException("Invalid light span");
                if ((mode & 1) != 0) Arrays.fill(layer, 0, start, (byte) -1);
                b.readBytes(layer, start, end - start);
                if ((mode & 2) != 0) Arrays.fill(layer, end, SIZE, (byte) -1);
            } else throw new IllegalArgumentException("Invalid light mode");
            layers.add(layer);
        }
        return layers;
    }

    @Override
    public @NonNull Type<LightPayload> type() { return TYPE; }
}
