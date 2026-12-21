package me.lilyorb.meshy.client.render.embeddium;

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
