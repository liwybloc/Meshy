package me.lilyorb.meshy.mesh;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.IntSupplier;

public final class PackedBiomes {
    private static final PackedBiomes[] COMMON = new PackedBiomes[512];
    static {
        Arrays.setAll(COMMON, id -> new PackedBiomes(1, 0, null, id));
    }

    public static PackedBiomes single(final int id) {
        if (id < 0 || id > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        return id < COMMON.length ? COMMON[id] : new PackedBiomes(1, 0, null, id);
    }

    private final byte[] transport;
    private final int first;
    private final int cellMask;
    private final int bits;
    private final int[] palette;
    private final long[] words;

    public PackedBiomes(final int[] ids) {
        transport = null;
        final int[] source = SectionBiomes.compact(ids);
        first = source[0];
        if (source.length == 1) {
            cellMask = bits = 0;
            palette = null;
            words = null;
            return;
        }
        final int count = Arrays.equals(ids, 0, 3840, ids, 256, 4096) ? 256 : 4096;
        cellMask = count - 1;
        final Int2IntOpenHashMap lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);
        int[] entries = new int[4];
        int max = 0;
        for (int i = 0; i < count; i++) {
            final int id = ids[i];
            max |= id;
            if (lookup.size() >= 512 || lookup.get(id) >= 0) continue;
            final int index = lookup.size();
            if (entries.length == index) entries = Arrays.copyOf(entries, index * 2);
            entries[index] = id;
            lookup.put(id, index);
        }
        final int direct = Integer.SIZE - Integer.numberOfLeadingZeros(max);
        final int indexed = Integer.SIZE - Integer.numberOfLeadingZeros(lookup.size() - 1);
        final boolean usePalette = lookup.size() < 512 && indexed * count + lookup.size() * 32 < direct * count;
        palette = usePalette ? Arrays.copyOf(entries, lookup.size()) : null;
        bits = usePalette ? indexed : direct;
        words = new long[count * bits / Long.SIZE];
        for (int i = 0; i < count; i++) {
            final long value = Integer.toUnsignedLong(usePalette ? lookup.get(ids[i]) : ids[i]);
            put(i, value);
        }
    }

    private PackedBiomes(final int count, final int width, final int[] entries, final int first) {
        transport = null;
        this.first = first;
        cellMask = count - 1;
        bits = width;
        palette = entries;
        words = width == 0 ? null : new long[count * width / Long.SIZE];
    }

    private void put(final int cell, final long value) {
        final int offset = cell * bits;
        final int word = offset >>> 6;
        words[word] |= value << offset;
        if ((offset & 63) + bits > 64) words[word + 1] |= value >>> -offset;
    }

    public static PackedBiomes decodePair(final int a, final int b, final boolean repeated,
                                          final java.util.function.LongSupplier readWord) {
        if (a < 0 || b < 0 || a > 1_000_000 || b > 1_000_000)
            throw new IllegalArgumentException("Invalid biome pair");
        final int cells = repeated ? 256 : 4096;
        final long firstWord = readWord.getAsLong();
        final int firstId = (firstWord & 1) == 0 ? a : b;
        final boolean direct = (a | b) <= 1;
        final var field = new PackedBiomes(cells, 1, direct ? null : new int[]{a, b}, firstId);
        final long invert = direct && a == 1 ? -1L : 0L;
        long variation = 0;
        for (int i = 0; i < field.words.length; i++) {
            final long word = i == 0 ? firstWord : readWord.getAsLong();
            field.words[i] = word ^ invert;
            variation |= word ^ -(firstWord & 1);
        }
        return variation == 0 || a == b ? single(firstId) : field;
    }

    private static PackedBiomes decodeTwoBits(final int[] entries, final int cells, final IntSupplier readByte) {
        final long lanes = 0x5555555555555555L;
        final int firstByte = readByte.getAsInt();
        final int firstIndex = firstByte & 3;
        if (firstIndex >= entries.length) throw new IllegalArgumentException("Invalid biome palette index");
        final var result = new PackedBiomes(cells, 2, entries.clone(), entries[firstIndex]);
        final long repeated = lanes * firstIndex;
        long variation = 0;
        for (int i = 0; i < result.words.length; i++) {
            long word = i == 0 ? firstByte : readByte.getAsInt();
            for (int shift = 8; shift < 64; shift += 8) word |= (long) readByte.getAsInt() << shift;
            if (entries.length == 3 && (word & (word >>> 1) & lanes) != 0)
                throw new IllegalArgumentException("Invalid biome palette index");
            result.words[i] = word;
            variation |= word ^ repeated;
        }
        return variation == 0 ? single(result.first) : result;
    }

    private static boolean distinct(final int[] entries) {
        for (int i = 1; i < entries.length; i++)
            for (int j = 0; j < i; j++) if (entries[i] == entries[j]) return false;
        return true;
    }

    public static PackedBiomes decode(final int[] entries, final boolean repeated, final IntSupplier readByte) {
        if (entries.length == 0 || entries.length > (repeated ? 256 : 4096))
            throw new IllegalArgumentException("Invalid palette length");
        if (entries.length == 1) return single(entries[0]);
        final int cells = repeated ? 256 : 4096;
        final int indexed = Integer.SIZE - Integer.numberOfLeadingZeros(entries.length - 1);
        int max = 0;
        for (final int id : entries) max |= id;
        final int direct = Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(max));
        final boolean usePalette = entries.length < 512 && indexed * cells + entries.length * 32 < direct * cells;
        if (indexed == 2 && usePalette && distinct(entries)) return decodeTwoBits(entries, cells, readByte);
        final int mask = (1 << indexed) - 1;
        int accumulator = 0;
        int available = 0;
        final int[] dictionary = usePalette ? entries.clone() : null;
        PackedBiomes result = null;
        boolean uniform = true;
        for (int i = 0; i < cells; i++) {
            while (available < indexed) {
                accumulator |= readByte.getAsInt() << available;
                available += 8;
            }
            final int index = accumulator & mask;
            if (index >= entries.length) throw new IllegalArgumentException("Invalid biome palette index");
            accumulator >>>= indexed;
            available -= indexed;
            final int id = entries[index];
            if (i == 0) result = new PackedBiomes(cells, usePalette ? indexed : direct, dictionary, id);
            uniform &= result.first == id;
            result.put(i, usePalette ? index : id);
        }
        return uniform ? single(result.first) : result;
    }

    public int arrayHash() {
        if (uniform()) return 31 + first;
        int hash = 1;
        for (int i = 0; i < SectionBiomes.SIZE; i++) hash = 31 * hash + get(i);
        return hash;
    }

    public boolean uniform() {
        return bits == 0;
    }

    public int get(final int cell) {
        Objects.checkIndex(cell, SectionBiomes.SIZE);
        if (uniform()) return first;
        final int offset = (cell & cellMask) * bits;
        final int word = offset >>> 6;
        long value = words[word] >>> offset;
        if ((offset & 63) + bits > 64) value |= words[word + 1] << -offset;
        final int index = (int) (value & ((1L << bits) - 1));
        return palette == null ? index : palette[index];
    }

    public boolean repeatedLayers() {
        return cellMask == 255;
    }

    public int[] unpack() {
        if (uniform()) return new int[] {first};
        final int[] ids = new int[SectionBiomes.SIZE];
        for (int i = 0; i < ids.length; i++) ids[i] = get(i);
        return ids;
    }

    public int paletteSize() {
        return palette == null ? 0 : palette.length;
    }

    public int paletteId(final int index) {
        return palette[index];
    }

    public long indexWord(final int index) {
        return words[index];
    }

    public int indexWords() {
        return words == null ? 0 : words.length;
    }

    private PackedBiomes(final PackedBiomes field, final byte[] transport) {
        this.transport = transport;
        first = field.first;
        cellMask = field.cellMask;
        bits = field.bits;
        palette = field.palette;
        words = field.words;
    }

    public PackedBiomes forTransport() {
        if (palette == null || repeatedLayers() || bits != 1 || transport != null) return this;
        final byte[] data = new byte[words.length * 8];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (words[i >>> 3] >>> ((i & 7) * 8));
        final byte[] encoded = VoxelBits.encode(data,16,bits);
        return encoded == null || encoded.length + 8 >= data.length ? this : new PackedBiomes(this,encoded);
    }

    public int transportLength() { return transport == null ? 0 : transport.length; }

    public void writeTransport(final java.util.function.IntConsumer sink) {
        for (final byte b : transport) sink.accept(b & 255);
    }

    public int wireBound() {
        if (uniform()) return 4;
        final int cells = cellMask + 1;
        final int entries = palette == null ? Math.min(cells, 1 << bits) : palette.length;
        final int width = Integer.SIZE - Integer.numberOfLeadingZeros(entries - 1);
        return 2 + entries * 3 + cells * width / 8;
    }

    public int arrayBytes() {
        return uniform() ? 0 : words.length * Long.BYTES + (palette == null ? 0 : palette.length * Integer.BYTES);
    }

    @Override
    public boolean equals(final Object other) {
        return this == other || other instanceof final PackedBiomes b && first == b.first
                && bits == b.bits && cellMask == b.cellMask && Arrays.equals(palette, b.palette)
                && Arrays.equals(words, b.words);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * first + Arrays.hashCode(palette)) + Arrays.hashCode(words);
    }
}
