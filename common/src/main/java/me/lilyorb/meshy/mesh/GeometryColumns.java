package me.lilyorb.meshy.mesh;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

abstract class GeometryColumns<T> extends AbstractList<T> implements RandomAccess {
    private static final ThreadLocal<Writer> LOCAL = ThreadLocal.withInitial(() -> new Writer(512));
    private final long[] words;
    private final int count;

    GeometryColumns(final long[] words, final int count) {
        this.words = words;
        this.count = count;
    }

    @Override public int size() { return count; }

    @Override public boolean equals(final Object other) {
        if (other == this) return true;
        if (other instanceof final GeometryColumns<?> columns && getClass() == columns.getClass())
            return count == columns.count && Arrays.equals(words, columns.words);
        return super.equals(other);
    }

    int position(final int index) {
        Objects.checkIndex(index, count);
        return (int) (words[3 + (index >>> 2)] >>> (16 * index)) & 65535;
    }

    long field(final int column, final int index) {
        final long header = words[column];
        final int start = (int) (header >>> 32);
        final int entries = (int) header >>> 8;
        final int bits = (int) header & 255;
        if (bits == 0) return entries == 0 ? 0 : words[start];
        final int offset = index * bits;
        final int word = start + entries + (offset >>> 6);
        long value = words[word] >>> offset;
        if ((offset & 63) + bits > 64) value |= words[word + 1] << -offset;
        value &= (1L << bits) - 1;
        return entries == 0 ? value : words[start + (int) value];
    }

    static <E> long[] encode(final List<E> source, final int budget, final ToIntFunction<E> position,
                             final ToLongFunction<E> first, final ToLongFunction<E> second,
                             final ToLongFunction<E> third) {
        final int count = source.size();
        if (count < 32 || count > 16384 || !(source instanceof RandomAccess)) return null;
        Writer writer = LOCAL.get();
        if (writer.codes.length < count) {
            writer = new Writer(Integer.highestOneBit(count - 1) << 1);
            if (count <= 4096) LOCAL.set(writer);
        }
        writer.cursor = 3 + ((count + 3) >>> 2);
        Arrays.fill(writer.data, 0, writer.cursor, 0L);
        for (int i = 0; i < count; i++)
            writer.data[3 + (i >>> 2)] |= (long) position.applyAsInt(source.get(i)) << (i * 16);
        final int limit = budget - budget / 16;
        if (!writer.write(source, first, 0, limit) || !writer.write(source, second, 1, limit)
                || !writer.write(source, third, 2, limit)) return null;
        return Arrays.copyOf(writer.data, writer.cursor);
    }

    private static final class Writer {
        private final long[] data;
        private final int[] codes;
        private final int[] slots;
        private int cursor;

        private Writer(final int capacity) {
            data = new long[4 * capacity];
            codes = new int[capacity];
            slots = new int[2 * capacity];
        }

        private <E> boolean write(final List<E> source, final ToLongFunction<E> field,
                                  final int column, final int budget) {
            final int count = source.size();
            final int mask = (Integer.highestOneBit(count - 1) << 2) - 1;
            Arrays.fill(slots, 0, mask + 1, 0);
            int entries = 0;
            long union = 0;
            for (int i = 0; i < count; i++) {
                final long value = field.applyAsLong(source.get(i));
                union |= value;
                final long mixed = value * 0x9e3779b97f4a7c15L;
                int slot = (int) (mixed ^ (mixed >>> 32)) & mask;
                int probes = 0;
                while (slots[slot] != 0 && data[cursor + slots[slot] - 1] != value) {
                    if (++probes == 64) return false;
                    slot = (slot + 1) & mask;
                }
                if (slots[slot] == 0) {
                    data[cursor + entries] = value;
                    slots[slot] = ++entries;
                }
                codes[i] = slots[slot] - 1;
            }
            final int direct = Long.SIZE - Long.numberOfLeadingZeros(union);
            final int indexed = Integer.SIZE - Integer.numberOfLeadingZeros(entries - 1);
            final boolean palette = entries + length(count, indexed) < length(count, direct);
            final int bits = palette ? indexed : direct;
            final int size = palette ? entries : 0;
            final int start = cursor + size;
            final int end = start + length(count, bits);
            if (end >= budget || bits == Long.SIZE) return false;
            data[column] = (long) cursor << 32 | size << 8 | bits;
            cursor = end;
            if (bits == 0) return true;
            Arrays.fill(data, start, end, 0L);
            for (int i = 0; i < count; i++) {
                final long value = palette ? codes[i] : field.applyAsLong(source.get(i));
                final int offset = i * bits;
                final int word = start + (offset >>> 6);
                data[word] |= value << offset;
                if ((offset & 63) + bits > 64) data[word + 1] |= value >>> -offset;
            }
            return true;
        }

        private static int length(final int count, final int bits) {
            return (count * bits + 63) >>> 6;
        }
    }
}
