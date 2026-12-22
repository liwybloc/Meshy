package me.lilyorb.meshy.util.network;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.List;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.mesh.ModelNeighborhood;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.mesh.VoxelBits;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import net.minecraft.network.RegistryFriendlyByteBuf;
import static me.lilyorb.meshy.util.network.SurfaceCoverage.*;

public final class SurfaceSeed {
    public static final int MIN_FACES = 32;
    private static final int N = GreedyMesher.INPUT_SIZE;
    private final byte[] solid;
    private final int[] palette;
    private final byte[] indices;
    private final boolean runs;

    private final int[] predictions;
    private final int lightFormat;
    private final byte[] lights;
    private final byte[] fallback;

    private SurfaceSeed(final SectionSnapshot source, final byte[] solid, final int[] palette, final MaterialStream materials,
                        final int lightFormat, final byte[] lights, final byte[] fallback) {
        this.lightFormat = lightFormat;
        this.lights = lights;
        predictions = source.models().isEmpty() ? null : new int[source.models().size()];
        for (int i = 0; i < source.models().size(); i++) {
            final int pos = source.models().get(i).position();
            predictions[i] = pos << 20 | ModelNeighborhood.predict(source.halo(),pos);
        }
        this.fallback = fallback;
        final byte[] spatial = VoxelBits.encode(solid,18,1);
        this.solid = spatial == null || spatial.length > 512 ? solid : spatial;
        this.palette = palette;
        this.indices = materials.bytes();
        this.runs = materials.runs();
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
        final MaterialStream packed = MaterialStream.encode(codes, visible, bits);
        final short[] light = source.lightHalo();
        if (light.length != N) return null;
        boolean constant = true;
        int valid = 0, sample = -1;
        boolean same = true;
        for (final short value : light) {
            if (value < -1 || value > 255) return null;
            if (value >= 0) {
                if (sample < 0) sample = value;
                same &= sample == value;
                valid++;
            }
            constant &= value == light[0];
        }
        final byte[] missing = source.fallback();
        final byte[] fallback = missing == null || allZero(missing) ? null : missing.clone();
        if (constant) return new SurfaceSeed(source, solid, palette, packed, 1,
                new byte[]{(byte) ((light[0]+1) >>> 8), (byte) (light[0]+1)}, fallback);
        final byte[] lights = new byte[N / 8 + (same ? 1 : valid)];
        int j = N / 8;
        for (int i = 0; i < N; i++) {
            if (light[i] < 0) continue;
            lights[i >>> 3] |= (byte) (1 << (i & 7));
            if (!same) lights[j++] = (byte) light[i];
        }
        if (same) lights[j] = (byte) sample;
        final byte[] predicted = coverage(halo);
        if (Arrays.equals(predicted, 0, predicted.length, lights, 0, predicted.length))
            return new SurfaceSeed(source, solid, palette, packed, same ? 5 : 4,
                    Arrays.copyOfRange(lights, predicted.length, lights.length), fallback);
        return new SurfaceSeed(source, solid, palette, packed, same ? 3 : 0, lights, fallback);
    }

    private static boolean allZero(final byte[] data) {
        for (final byte b : data) if (b != 0) return false;
        return true;
    }

    public boolean predicts(final List<ModelBlock> models) {
        if (predictions == null || models.size() != predictions.length) return false;
        for (int i = 0; i < predictions.length; i++) {
            if ((predictions[i] >>> 20) != models.get(i).position()) return false;
        }
        return true;
    }

    public int prediction(final int index) { return predictions[index] & 0xfffff; }

    public void write(final RegistryFriendlyByteBuf buffer) {
        buffer.writeVarInt(solid.length);
        buffer.writeBytes(solid);
        buffer.writeVarInt(palette.length | (runs ? 8192 : 0));
        for (final int id : palette) buffer.writeVarInt(id);
        buffer.writeBytes(indices);
    }

    public boolean worthwhile(final int firstCount) {
        if (firstCount < 384 && lightFormat < 4) return false;
        if (firstCount < MIN_FACES || palette.length > 256) return false;
        if (firstCount < 1536 && lightFormat == 1) return false;
        if (lightFormat >= 4 && fallback == null && palette.length <= 32
                && rawBound() < 768 + firstCount * 7) return true;
        if (lightFormat >= 4 && rawBound() < firstCount * 7) return true;
        return rawBound() < firstCount * 5;
    }

    public int rawBound() {
        return solid.length + lights.length + indices.length + 5 * palette.length
                + (fallback == null ? 0 : 4096) + 8;
    }

    public void writeLight(final RegistryFriendlyByteBuf b) {
        b.writeByte(lightFormat);
        b.writeBytes(lights);
        b.writeBoolean(fallback != null);
        if (fallback != null) b.writeBytes(fallback);
    }

    static final class Decoder {
        private final int[] halo = new int[N];
        private final short[] lights = new short[N];
        private final int[] uniform = new int[1];
        private int[] expanded;
        private PackedBiomes lastMixed;

        private int[] biomes(final PackedBiomes field) {
            if (field.uniform()) {
                uniform[0] = field.get(0);
                return uniform;
            }
            if (lastMixed == field) return expanded;
            if (expanded == null) expanded = new int[SectionBiomes.SIZE];
            final int count = field.repeatedLayers() ? 256 : SectionBiomes.SIZE;
            for (int i = 0; i < count; i++) expanded[i] = field.get(i);
            for (int i = count; i < expanded.length; i <<= 1) System.arraycopy(expanded, 0, expanded, i, i);
            lastMixed = field;
            return expanded;
        }

        int[] readSolids(final RegistryFriendlyByteBuf buffer) {
            return readHalo(buffer, halo);
        }

        SectionSnapshot section(final RegistryFriendlyByteBuf buffer, final PackedBiomes field) {
            return readLight(buffer, biomes(field), halo, lights);
        }
    }

    public static SectionSnapshot read(final RegistryFriendlyByteBuf b, final int[] biomes) {
        return readLight(b, biomes, readHalo(b), new short[N]);
    }

    private static SectionSnapshot readLight(final RegistryFriendlyByteBuf b, final int[] biomes,
                                             final int[] halo, final short[] light) {
        final int format = b.readUnsignedByte();

        if (format == 1) {
            final int value = b.readUnsignedShort();
            if (value > 256) throw new IllegalArgumentException("Bad constant light");
            Arrays.fill(light, (short) (value-1));
        } else if (format == 0 || format == 3 || format == 4 || format == 5) {
            final byte[] mask = format >= 4 ? coverage(halo) : null;
            final int start = b.readerIndex();
            if (mask == null) b.skipBytes(N / 8);
            final int shared = format == 3 || format == 5 ? b.readUnsignedByte() : -1;
            Arrays.fill(light, (short) -1);
            for (int i = 0; i < N / 8; i++) {
                int bits = mask == null ? b.getUnsignedByte(start + i) : mask[i] & 255;
                while (bits != 0) {
                    final int cell = (i << 3) + Integer.numberOfTrailingZeros(bits);
                    light[cell] = (short) (shared >= 0 ? shared : b.readUnsignedByte());
                    bits &= bits - 1;
                }
            }
        } else throw new IllegalArgumentException("Bad surface lighting");
        final int mode = b.readUnsignedByte();
        if (mode > 1) throw new IllegalArgumentException("Bad light fallback");
        final byte[] fallback = mode == 1 ? new byte[4096] : null;
        if (fallback != null) b.readBytes(fallback);
        return SectionSnapshot.captured(halo, light, biomes, List.of(), fallback);
    }

    public static int[] readHalo(final RegistryFriendlyByteBuf buffer) {
        return readHalo(buffer, new int[N]);
    }

    private static int[] readHalo(final RegistryFriendlyByteBuf buffer, final int[] halo) {
        final int length = buffer.readVarInt();
        if (length < 4 || length > N / 8 || length > buffer.readableBytes())
            throw new IllegalArgumentException("Bad occupancy size");
        final byte[] data = new byte[length];
        buffer.readBytes(data);
        final byte[] occupancy = length == N / 8 ? data : VoxelBits.decode(data,18,1);
        for (int i = 0; i < N; i += 8) {
            final int word = occupancy[i >>> 3] & 255;
            for (int j = 0; j < 8; j++) halo[i+j] = word >>> j & 1;
        }
        final int header = buffer.readVarInt();
        final boolean runs = (header & 8192) != 0;
        final int count = header & ~8192;
        if (runs && count < 2) throw new IllegalArgumentException("Invalid material mode");
        if (count < 1 || count > 4096 || count > buffer.readableBytes())
            throw new IllegalArgumentException("Invalid surface palette");
        final int[] palette = new int[count];
        for (int i = 0; i < count; i++) {
            palette[i] = buffer.readVarInt();
            if (palette[i] <= 0) throw new IllegalArgumentException("Invalid exposed state");
        }
        final int bits = width(count), mask = (1 << bits) - 1;
        int word = 0, available = 0, visible = 0, left = 0, repeated = 0;
        for (int cell = 0; cell < 4096; cell++) {
            final int at = index(cell);
            if (halo[at] == 0 || notExposed(halo, at)) continue;
            if (runs) {
                if (left == 0) {
                    final int token = buffer.readVarInt();
                    left = (token >>> bits) + 1;
                    final int entry = token & mask;
                    if (entry >= count || left > 4096 - visible) throw new IllegalArgumentException("Bad material run");
                    repeated = palette[entry];
                }
                halo[at] = repeated;
                left--;
                visible++;
                continue;
            }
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
        if (left != 0 || word != 0 || visible < count) throw new IllegalArgumentException("Noncanonical surface tail");
        return halo;
    }
}
