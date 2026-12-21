package me.lilyorb.meshy.server;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StreamingMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy metrics");
    private static final AtomicLong MESH_JOBS = new AtomicLong();
    private static final AtomicLong MESH_NANOS = new AtomicLong();
    private static final AtomicLong SNAPSHOTS = new AtomicLong();
    private static final AtomicLong SNAPSHOT_NANOS = new AtomicLong();
    private static final AtomicLong DISK_HITS = new AtomicLong();
    private static final AtomicLong DISK_MISSES = new AtomicLong();
    private static long meshSends;
    private static long lightSends;
    private static long trackedDropLights;
    private static long fullSends;
    private static long promotions;
    private static long demotions;
    private static long unloads;
    private static final Map<Long, Integer> MESH_SENDS_BY_CHUNK = new HashMap<>();

    private StreamingMetrics() { }

    public static void snapshot(final long nanos) {
        SNAPSHOTS.incrementAndGet();
        SNAPSHOT_NANOS.addAndGet(nanos);
    }

    public static synchronized void meshJob(final long nanos, final boolean diskHit) {
        if (diskHit) DISK_HITS.incrementAndGet();
        else DISK_MISSES.incrementAndGet();
        MESH_JOBS.incrementAndGet();
        MESH_NANOS.addAndGet(nanos);
    }

    public static void fullSent() { fullSends++; }
    public static void lightSent(final boolean trackedDrop) { lightSends++; if (trackedDrop) trackedDropLights++; }
    public static void promotion() { promotions++; }
    public static void demotion() { demotions++; }
    public static void unload() { unloads++; }

    public static void meshSent(final ChunkPos pos) {
        meshSends++;
        if (LOGGER.isDebugEnabled() && (MESH_SENDS_BY_CHUNK.size() < 4096 || MESH_SENDS_BY_CHUNK.containsKey(pos.toLong())))
            MESH_SENDS_BY_CHUNK.merge(pos.toLong(), 1, Integer::sum);
    }

    public static synchronized void report(final int queuedJobs) {
        if (meshSends == 0 && fullSends == 0 && lightSends == 0 && unloads == 0
                && MESH_JOBS.get() == 0 && SNAPSHOTS.get() == 0) return;
        final long jobs = MESH_JOBS.getAndSet(0);
        final long snapshots = SNAPSHOTS.getAndSet(0);
        final double meshMs = jobs == 0 ? 0 : MESH_NANOS.getAndSet(0) / 1_000_000.0 / jobs;
        final double snapshotMs = snapshots == 0 ? 0 : SNAPSHOT_NANOS.getAndSet(0) / 1_000_000.0 / snapshots;
        if (!LOGGER.isDebugEnabled()) {
            MESH_SENDS_BY_CHUNK.clear();
            DISK_HITS.set(0);
            DISK_MISSES.set(0);
            meshSends = lightSends = trackedDropLights = fullSends = promotions = demotions = unloads = 0;
            return;
        }
        final String frequent = MESH_SENDS_BY_CHUNK.entrySet().stream()
                .sorted((left, right) -> Integer.compare(right.getValue(), left.getValue()))
                .limit(3)
                .map(entry -> new ChunkPos(entry.getKey()) + "=" + entry.getValue())
                .toList().toString();
        LOGGER.debug("60s chunks: mesh sent {}, light-only sent {} (tracked drops {}), full sent {}, promotions {}, demotions {}, unloads {}, queued {}; "
                        + "snapshots {} avg {} ms, mesh jobs {} avg {} ms, disk hits {}, misses {}, busiest in sample {}",
                meshSends, lightSends, trackedDropLights, fullSends, promotions, demotions, unloads, queuedJobs,
                snapshots, String.format("%.2f", snapshotMs), jobs, String.format("%.2f", meshMs),
                DISK_HITS.getAndSet(0), DISK_MISSES.getAndSet(0), frequent);
        meshSends = lightSends = trackedDropLights = fullSends = promotions = demotions = unloads = 0;
        MESH_SENDS_BY_CHUNK.clear();
    }
}
