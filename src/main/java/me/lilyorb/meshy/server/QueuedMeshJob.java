package me.lilyorb.meshy.server;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

public final class QueuedMeshJob<T> extends CompletableFuture<T> implements Runnable {
    private final ThreadPoolExecutor executor;
    private volatile Supplier<T> supplier;

    private QueuedMeshJob(final ThreadPoolExecutor executor, final Supplier<T> supplier) {
        this.executor = executor;
        this.supplier = java.util.Objects.requireNonNull(supplier);
    }

    public static <T> QueuedMeshJob<T> submit(final ThreadPoolExecutor executor, final Supplier<T> supplier) {
        final var job = new QueuedMeshJob<>(executor, supplier);
        executor.execute(job);
        return job;
    }

    @Override public boolean cancel(final boolean mayInterruptIfRunning) {
        final boolean cancelled = super.cancel(false);
        if (cancelled) {
            supplier = null;
            executor.remove(this);
        }
        return cancelled;
    }

    @Override public void run() {
        final Supplier<T> work = supplier;
        supplier = null;
        if (work == null || isDone()) return;
        try {
            complete(work.get());
        } catch (final Throwable error) {
            completeExceptionally(error);
        }
    }
}
