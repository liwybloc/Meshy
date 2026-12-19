package me.lilyorb.meshy.server;

import java.util.function.ToIntFunction;

final class LastMaterial<T> {
    private final ToIntFunction<T> classify;
    private T previous;
    private int value;
    private boolean valid;
    LastMaterial(final ToIntFunction<T> classify) { this.classify = classify; }
    int get(final T state) {
        if (!valid || previous != state) {
            value = classify.applyAsInt(state);
            previous = state;
            valid = true;
        }
        return value;
    }
}
