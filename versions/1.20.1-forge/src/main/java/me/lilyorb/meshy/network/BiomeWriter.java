package me.lilyorb.meshy.network;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.*;
import me.lilyorb.meshy.mesh.PackedBiomes;
import net.minecraft.network.FriendlyByteBuf;

final class BiomeWriter {
    private BiomeWriter() {}

    static void write(final FriendlyByteBuf buffer, final MeshPayload payload,
                      final int[] biomeIds, final PackedBiomes packed) {
        if (!payload.mixedBiomes()) {
            buffer.writeVarInt(1);
            buffer.writeVarInt(payload.biome(0));
            return;
        }

        if (packed != null && packed.paletteSize() != 0) {
            buffer.writeVarInt(packed.paletteSize() | (packed.repeatedLayers() ? 8192 : 0)
                    | (packed.transportLength() == 0 ? 0 : 16384));
            for (int i = 0; i < packed.paletteSize(); i++) {
                final int id = packed.paletteId(i);
                if (id < 0 || id > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
                buffer.writeVarInt(id);
            }
            if (packed.transportLength() != 0) {
                buffer.writeVarInt(packed.transportLength());
                packed.writeTransport(buffer::writeByte);
                return;
            }
            for (int i = 0; i < packed.indexWords(); i++) buffer.writeLong(Long.reverseBytes(packed.indexWord(i)));
            return;
        }

        final Int2IntOpenHashMap lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);

        final IntArrayList palette = new IntArrayList();

        final boolean repeated = packed == null ? Arrays.equals(biomeIds, 0, 3840, biomeIds, 256, 4096)
                : packed.repeatedLayers();
        final int cells = repeated ? 256 : 4096;
        for (int i = 0; i < cells; i++) {
            final int biomeId = payload.biome(i);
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
            final int index = lookup.get(payload.biome(i));
            accumulator |= index << availableBits;
            availableBits += bits;

            while (availableBits >= 8) {
                buffer.writeByte(accumulator & 0xFF);
                accumulator >>>= 8;
                availableBits -= 8;
            }
        }
    }
}
