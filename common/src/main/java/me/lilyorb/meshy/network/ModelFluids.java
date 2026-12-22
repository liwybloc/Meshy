package me.lilyorb.meshy.network;

import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

final class ModelFluids {
    static final int COMPACT = 1 << 19;
    private static final int[] HEIGHTS = new int[16];

    static {
        for (int mask = 0; mask < HEIGHTS.length; mask++) {
            for (int shift = 0; shift < 4; shift++) {
                HEIGHTS[mask] |= ((mask & 1 << shift) == 0 ? 227 : 255) << (shift * 8);
            }
        }
    }

    private ModelFluids() {}

    static int code(final ModelBlock model) {
        final int height = model.fluidHeights();
        final int mask = (height >>> 2 & 1) | (height >>> 9 & 2) | (height >>> 16 & 4) | (height >>> 23 & 8);
        if (height != HEIGHTS[mask]) return -1;
        return switch (model.fluidLight() - model.light()) {
            case 0 -> mask;
            case 1 -> mask | 16;
            case 16 -> mask | 32;
            case 17 -> mask | 48;
            default -> -1;
        };
    }

    static int height(final int code) {
        if (code > 63) throw new IllegalArgumentException("Invalid compact fluid code");
        return HEIGHTS[code & 15];
    }

    static int light(final int code, final int light) {
        return light + (code >>> 4 & 1) + (code >>> 5 << 4);
    }
}
