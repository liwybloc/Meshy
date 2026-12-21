package me.lilyorb.meshy.client;

import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.LoggerFactory;

final class ClientMeshMetrics {
    private ClientMeshMetrics() {}

    private static final AtomicLong BUILT_SECTIONS = new AtomicLong();
    private static final AtomicLong EMPTY_BUILDS = new AtomicLong();
    private static final AtomicLong BUILD_NANOS = new AtomicLong();
    private static final AtomicLong RETAINED_SECTIONS = new AtomicLong();
    private static int metricsTicks;
    private static long completedChunks;
    private static long rebuildBatches, rebuildRequests, staleOutputs;
    private static long unloadedChunks;
    private static long assemblyNanos;
    static long inflated, inflateNanos, decodedBatches, decodeNanos;

    static void rebuilt(final int count) {
        rebuildBatches++;
        rebuildRequests += count;
    }

    static void built(final long nanos, final boolean empty) {
        BUILT_SECTIONS.incrementAndGet();
        if (empty) EMPTY_BUILDS.incrementAndGet();
        BUILD_NANOS.addAndGet(nanos);
    }

    static void published(final long started) {
        completedChunks++;
        assemblyNanos += System.nanoTime() - started;
    }

    static void stale() { staleOutputs++; }
    static void retained() { RETAINED_SECTIONS.incrementAndGet(); }
    static void unloaded() { unloadedChunks++; }

    static void clearCounters() {
        metricsTicks = 0;
        rebuildBatches = rebuildRequests = staleOutputs = 0;
        completedChunks = 0;
        unloadedChunks = 0;
        assemblyNanos = 0;
        BUILT_SECTIONS.set(0);
        BUILD_NANOS.set(0);
        EMPTY_BUILDS.set(0);
        RETAINED_SECTIONS.set(0);
    }

    static void tick(final int live, final int pending, final int changes) {
        if (++metricsTicks < 1200) return;
        metricsTicks = 0;
        final long builds = BUILT_SECTIONS.getAndSet(0);
        final long nanos = BUILD_NANOS.getAndSet(0);
        final var metrics = LoggerFactory.getLogger("Meshy metrics");
        metrics.debug("Meshy over 60s · {} envelopes, {} ms inflate, {} batches, {} ms decode",
                inflated, inflateNanos / 1e6, decodedBatches, decodeNanos / 1e6);
        inflated = inflateNanos = decodedBatches = decodeNanos = 0;
        final long retained = RETAINED_SECTIONS.getAndSet(0);
        final long empty = EMPTY_BUILDS.getAndSet(0);
        if (metrics.isDebugEnabled()) metrics.debug(
                "60s client: {} mesh chunks assembled (avg {} ms from manifest), "
                        + "{} Sodium sections built (avg {} ms elapsed), {} unload controls, "
                        + "{} retained sections, {} live meshes, {} pending handoffs, {} queued changes, {} rebuild batches, {} unique batch requests, {} stale outputs, {} empty builds",
                completedChunks,
                String.format("%.2f", completedChunks == 0 ? 0 : assemblyNanos / 1_000_000.0 / completedChunks),
                builds, String.format("%.2f", builds == 0 ? 0 : nanos / 1_000_000.0 / builds),
                unloadedChunks, retained, live, pending, changes,
                rebuildBatches, rebuildRequests, staleOutputs, empty);
        rebuildBatches = rebuildRequests = staleOutputs = 0;
        completedChunks = 0;
        assemblyNanos = 0;
        unloadedChunks = 0;
    }
}
