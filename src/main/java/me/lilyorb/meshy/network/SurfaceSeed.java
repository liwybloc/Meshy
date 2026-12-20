package me.lilyorb.meshy.network;

import java.util.Arrays;
import java.util.List;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import net.minecraft.network.RegistryFriendlyByteBuf;

public final class SurfaceSeed {
    public static final int MIN_FACES = 1536;
    private static final int N = GreedyMesher.INPUT_SIZE;
    private final byte[] solid;
    private final int[] palette;
    private final byte[] indices;

    private final byte[] lights;
    private final byte[] fallback;

    private SurfaceSeed(final byte[] solid, final int[] palette, final byte[] indices,
                        final byte[] lights, final byte[] fallback) {
        this.lights = lights;
        this.fallback = fallback;
        this.solid = solid;
        this.palette = palette;
        this.indices = indices;
    }

    private static boolean notExposed(final int[] halo, final int at) {
        return halo[at - 1] != 0 && halo[at + 1] != 0 && halo[at - 18] != 0 && halo[at + 18] != 0
                && halo[at - 324] != 0 && halo[at + 324] != 0;
    }

    private static int index(final int cell) {
        return GreedyMesher.index(cell & 15, cell >>> 8, cell >>> 4 & 15);
    }

    private static int width(final int count) {
        return 32 - Integer.numberOfLeadingZeros(count - 1);
    }

    public static SurfaceSeed capture(final SectionSnapshot source) {
        final int[] halo = source.halo();
        if (halo.length != N) return null;
        final byte[] solid = new byte[N / 8];
        for (int i = 0; i < N; i++) if (halo[i] > 0) solid[i >>> 3] |= (byte) (1 << (i & 7));
        final Int2IntOpenHashMap lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);
        final IntArrayList states = new IntArrayList();
        final short[] codes = new short[4096];
        int visible = 0;
        for (int cell = 0; cell < 4096; cell++) {
            final int at = index(cell);
            if (halo[at] == 0 || notExposed(halo, at)) continue;
            final int id = halo[at];
            int code = lookup.get(id);
            if (code == -1) {
                code = states.size();
                states.add(id);
                lookup.put(id, code);
            }
            codes[visible++] = (short) code;
        }
        if (visible == 0) return null;
        final int[] palette = new int[states.size()];
        for (int i=0; i<palette.length; i++) palette[i] = states.getInt(i);
        final int bits = width(palette.length);
        final byte[] packed = new byte[(bits * visible + 7) >>> 3];
        int available = 0, word = 0, cursor = 0;
        for (int i = 0; i < visible; i++) {
            word |= codes[i] << available;
            available += bits;
            while (available >= 8) {
                packed[cursor++] = (byte) word;
                word >>>= 8;
                available -= 8;
            }
        }
        if (available > 0) packed[cursor] = (byte) word;
        final short[] light = source.lightHalo();
        if (light.length != N) return null;
        boolean constant = true;
        int valid = 0;
        for (final short value : light) {
            if (value < -1 || value > 255) return null;
            if (value >= 0) valid++;
            constant &= value == light[0];
        }
        final byte[] missing = source.fallback();
        final byte[] fallback = missing == null || allZero(missing) ? null : missing.clone();
        if (constant) return new SurfaceSeed(solid, palette, packed,
                new byte[]{(byte) ((light[0]+1) >>> 8), (byte) (light[0]+1)}, fallback);
        final byte[] lights = new byte[N / 8 + valid];
        int j = N / 8;
        for (int i = 0; i < N; i++) {
            if (light[i] < 0) continue;
            lights[i >>> 3] |= (byte) (1 << (i & 7));
            lights[j++] = (byte) light[i];
        }
        return new SurfaceSeed(solid, palette, packed, lights, fallback);
    }

    private static boolean allZero(final byte[] data) {
        for (final byte b : data) if (b != 0) return false;
        return true;
    }

    public void write(final RegistryFriendlyByteBuf buffer) {
        buffer.writeBytes(solid);
        buffer.writeVarInt(palette.length);
        for (final int id : palette) buffer.writeVarInt(id);
        buffer.writeBytes(indices);
    }

    public boolean worthwhile(final int firstCount) {
        return firstCount >= MIN_FACES && palette.length <= 256 && rawBound() < firstCount * 4;
    }

    public int rawBound() {
        return solid.length + lights.length + indices.length + 5 * palette.length
                + (fallback == null ? 0 : 4096) + 8;
    }

    public void writeLight(final RegistryFriendlyByteBuf b) {
        b.writeBoolean(lights.length == 2);
        b.writeBytes(lights);
        b.writeBoolean(fallback != null);
        if (fallback != null) b.writeBytes(fallback);
    }

    public static SectionSnapshot read(final RegistryFriendlyByteBuf b, final int[] biomes) {
        final int[] halo = readHalo(b);
        final int format = b.readUnsignedByte();
        final short[] light = new short[N];
        if (format == 1) {
            final int value = b.readUnsignedShort();
            if (value > 256) throw new IllegalArgumentException("Bad constant light");
            Arrays.fill(light, (short) (value-1));
        } else if (format == 0) {
            final int start = b.readerIndex();
            b.skipBytes(N / 8);
            for (int i=0; i<N; i++) {
                final int bit = b.getUnsignedByte(start + (i >>> 3)) >>> (i & 7);
                light[i] = (short) ((bit & 1) == 0 ? -1 : b.readUnsignedByte());
            }
        } else throw new IllegalArgumentException("Bad surface lighting");
        final int mode = b.readUnsignedByte();
        if (mode > 1) throw new IllegalArgumentException("Bad light fallback");
        final byte[] fallback = mode == 1 ? new byte[4096] : null;
        if (fallback != null) for (int i = 0; i < fallback.length; i++) fallback[i] = (byte) b.readUnsignedByte();
        return SectionSnapshot.captured(halo, light, biomes, List.of(), fallback);
    }

    public static int[] readHalo(final RegistryFriendlyByteBuf buffer) {
        final int[] halo = new int[N];
        for (int i = 0; i < N; i += 8) {
            final int word = buffer.readUnsignedByte();
            for (int j = 0; j < 8; j++) halo[i+j] = word >>> j & 1;
        }
        final int count = buffer.readVarInt();
        if (count < 1 || count > 4096 || count > buffer.readableBytes())
            throw new IllegalArgumentException("Invalid surface palette");
        final int[] palette = new int[count];
        for (int i = 0; i < count; i++) {
            palette[i] = buffer.readVarInt();
            if (palette[i] <= 0) throw new IllegalArgumentException("Invalid exposed state");
        }
        final int bits = width(count), mask = (1 << bits) - 1;
        int word = 0, available = 0, visible = 0;
        for (int cell = 0; cell < 4096; cell++) {
            final int at = index(cell);
            if (halo[at] == 0 || notExposed(halo, at)) continue;
            while (available < bits) {
                word |= buffer.readUnsignedByte() << available;
                available += 8;
            }
            final int code = word & mask;
            if (code >= count) throw new IllegalArgumentException("Bad surface index");
            halo[at] = palette[code];
            word >>>= bits;
            available -= bits;
            visible++;
        }
        if (word != 0 || visible < count) throw new IllegalArgumentException("Noncanonical surface tail");
        return halo;
    }
}
