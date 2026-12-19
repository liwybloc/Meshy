package me.lilyorb.meshy.client.render.sodium;

/** Task creation is synchronous on the render thread; the task then owns its native world slice. */
public final class NativeAuditScope {
    private static final ThreadLocal<Boolean> ACTIVE = ThreadLocal.withInitial(() -> false);

    private NativeAuditScope() { }

    public static boolean active() { return ACTIVE.get(); }

    public static <T> T create(final java.util.function.Supplier<T> factory) {
        final boolean previous = ACTIVE.get();
        ACTIVE.set(true);
        try {
            return factory.get();
        } finally {
            ACTIVE.set(previous);
        }
    }
}
