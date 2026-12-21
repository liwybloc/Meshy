package me.lilyorb.meshy.util.network;

import java.util.Arrays;

record MaterialStream(byte[] bytes, boolean runs) {
    static MaterialStream encode(final short[] codes, final int visible, final int bits) {
        final int bytes = (visible * bits + 7) >>> 3;
        final byte[] packed = new byte[bytes];
        if (bytes >= 24) {
            int n = 0;
            for (int i = 0; i < visible;) {
                int end = i + 1;
                while (end < visible && codes[end] == codes[i]) end++;
                int token = ((end - i - 1) << bits) | codes[i];
                if (n + 4 > bytes * 3 / 4) break;
                while (token >= 128) {
                    packed[n++] = (byte) (token | 128);
                    token >>>= 7;
                }
                packed[n++] = (byte) token;
                i = end;
                if (i == visible) return new MaterialStream(Arrays.copyOf(packed, n), true);
            }
        }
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
        return new MaterialStream(packed, false);
    }
}
