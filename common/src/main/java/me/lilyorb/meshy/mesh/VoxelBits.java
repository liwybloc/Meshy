package me.lilyorb.meshy.mesh;

import java.util.Arrays;

public final class VoxelBits {
    private static final long MASK = 0xffffffffL;

    private static final int[] SCALE = new int[128 + 2 * 18 * 18 * 18 + 1];
    static {
        for (int i = 2; i < SCALE.length; i++) SCALE[i] = (1 << 24) / i;
    }

    private VoxelBits() {}

    public static byte[] encode(final byte[] packed, final int side, final int bits) {
        return encode(packed, side, bits, packed.length);
    }

    public static byte[] encode(final byte[] packed, final int side, final int bits, final int limit) {
        if (packed.length != length(side, bits)) throw new IllegalArgumentException("Bad field size");
        if (limit <= 4) return null;
        final byte[] output = new byte[Math.min(limit, packed.length)];
        final int size = process(packed, output, side, bits, true);
        return size == 0 ? null : Arrays.copyOf(output, size);
    }

    public static byte[] decode(final byte[] encoded, final int side, final int bits) {
        final int length = length(side, bits);
        if (encoded.length < 4 || encoded.length >= length) throw new IllegalArgumentException("Bad voxel length");
        final byte[] packed = new byte[length];
        process(packed, encoded, side, bits, false);
        return packed;
    }

    private static int length(final int side, final int bits) {
        if (side != 16 && side != 18 || bits < 1 || bits > 3) throw new IllegalArgumentException("Bad voxel field");
        return side * side * side * bits / 8;
    }

    private static int process(final byte[] packed, final byte[] stream, final int side,
                               final int bits, final boolean writing) {
        final int[] counts = new int[272];
        final int rows = side * side;
        final int[] history = new int[side + 1];
        long lo = 0, hi = MASK, code = 0;
        int cursor = 0;
        if (!writing) for (int i = 0; i < 4; i++) code = (code << 8) | (stream[cursor++] & 255);
        for (int bit = 0; bit < bits; bit++) {
            if (bit != 0) Arrays.fill(history, 0);
            Arrays.fill(counts, 1);
            counts[0] = counts[255] = 64;
            int repeats = 0;
            int index = bit;
            int here = 0, prior = 0, upper = 0, corner = 0;
            for (int row = 0; row < rows; row++) {
                // each word holds a complete row, low bit first, zero bit aftershifting is the last cell of the preceding row
                final int slot = row % history.length;
                final int adjacent = here;
                final int above = history[(row + 1) % history.length];
                final int diagonal = history[slot];
                final int a = (adjacent << 1) | prior;
                final int b = (above << 1) | upper;
                final int c = (diagonal << 1) | corner;
                prior = adjacent >>> (side - 1);
                upper = above >>> (side - 1);
                corner = diagonal >>> (side - 1);
                int current = here >>> (side - 1);
                int source = 0;
                if (writing && bits == 1) {
                    final int at = index >>> 3;
                    final int low = (packed[at] & 255) | ((packed[at + 1] & 255) << 8);
                    source = side == 16 ? low : ((low | (packed[at + 2] << 16)) >>> (index & 7)) & 0x3ffff;
                } else if (writing) {
                    for (int k = 0, j = index; k < side; k++, j += bits)
                        source |= ((packed[j >>> 3] >>> (j & 7)) & 1) << k;
                }
                // 128..135 code a single copy decision for flat neighborhoods
                final boolean flat = adjacent == above && adjacent == diagonal
                        && (adjacent == 0 || adjacent == (1 << side) - 1);
                for (int k = flat ? -1 : 0; k < side; k++) {
                    final int ctx = k < 0 ? 128 + repeats : ((current >>> k) & 1)
                            | ((a >>> k) & 2) | ((b >>> k) & 2) << 1 | ((a >>> k) & 1) << 3
                            | ((b >>> k) & 1) << 4 | ((c >>> k) & 2) << 4 | ((c >>> k) & 1) << 6;
                    final int zero = counts[ctx * 2], one = counts[ctx * 2 + 1];
                    final long mid = lo + (((hi - lo) * (zero * SCALE[zero + one])) >>> 24);
                    final int value = !writing ? (code <= mid ? 0 : 1)
                            : k < 0 ? (source == above ? 0 : 1) : (source >>> k) & 1;
                    if (k < 0) {
                        repeats = ((repeats << 1) | value) & 7;
                        if (value == 0) {
                            current = above << 1;
                            k = side;
                        }
                    } else current |= value << (k + 1);
                    counts[ctx * 2 + value] += 2;
                    if (value == 0) hi = mid;
                    else lo = mid + 1;
                    while ((lo ^ hi) < 0x1000000L) {
                        if (writing) {
                            if (cursor + 5 >= stream.length) return 0;
                            stream[cursor++] = (byte) (lo >>> 24);
                        } else {
                            if (cursor >= stream.length) throw new IllegalArgumentException("Short voxel field");
                            code = (code << 8 & MASK) | (stream[cursor++] & 255);
                        }
                        lo = lo << 8 & MASK;
                        hi = (hi << 8 & MASK) | 255;
                    }
                }
                history[slot] = here = current >>> 1;
                if (!writing && bits == 1) {
                    final int at = index >>> 3;
                    final int word = here << (index & 7);
                    packed[at] |= (byte) word;
                    packed[at + 1] = (byte) (word >>> 8);
                    if (side == 18) packed[at + 2] = (byte) (word >>> 16);
                } else if (!writing) {
                    for (int set = here; set != 0; set &= set - 1) {
                        final int j = index + Integer.numberOfTrailingZeros(set) * bits;
                        packed[j >>> 3] |= (byte) (1 << (j & 7));
                    }
                }
                index += side * bits;
            }
        }
        if (writing) {
            for (int shift = 24; shift >= 0; shift -= 8) stream[cursor++] = (byte) (lo >>> shift);
        } else if (cursor != stream.length || code != lo) {
            throw new IllegalArgumentException("Bad voxel tail");
        }
        return cursor;
    }
}
