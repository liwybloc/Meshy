package me.lilyorb.meshy.util;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStoppingEvent;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import me.lilyorb.meshy.server.MeshGeneration;
import me.lilyorb.meshy.server.MeshParityCommand;
import me.lilyorb.meshy.server.LightInbox;
import me.lilyorb.meshy.server.QueuedMeshJob;
import me.lilyorb.meshy.server.StreamingMetrics;
import me.lilyorb.meshy.server.cache.PersistentMeshCache;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug.Cause;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MeshJobs {
    private MeshJobs() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy");
    private static final int CACHE_LIMIT = 256;
    private static final long SNAPSHOT_BUDGET_NANOS = 2_000_000;
    static final Map<ServerLevel, WorldMeshes> WORLDS = new WeakHashMap<>();
    private static final Map<ServerLevel, LightInbox> LIGHT_DIRTY = new ConcurrentHashMap<>();
    private static ThreadPoolExecutor workers;
    private static long snapshotNanos;

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((final net.minecraftforge.event.level.LevelEvent.Unload event) -> {
            if (!(event.getLevel() instanceof final ServerLevel level)) return;
            LIGHT_DIRTY.remove(level);
            final WorldMeshes world = WORLDS.remove(level);
            if (world != null) world.cache.values().forEach(entry -> entry.future().cancel(false));
        });
        MinecraftForge.EVENT_BUS.addListener((final net.minecraftforge.event.level.ChunkEvent.Load event) -> {
            if (event.getLevel() instanceof final ServerLevel level && event.getChunk() instanceof final LevelChunk chunk)
                level.getServer().execute(() -> neighborsChanged(level, chunk.getPos(), Cause.LOAD));
        });
        MinecraftForge.EVENT_BUS.addListener((final net.minecraftforge.event.level.ChunkEvent.Unload event) -> {
            if (event.getLevel() instanceof final ServerLevel level && event.getChunk() instanceof final LevelChunk chunk)
                level.getServer().execute(() -> neighborsChanged(level, chunk.getPos(), Cause.UNLOAD));
        });
        MinecraftForge.EVENT_BUS.addListener((final net.minecraftforge.event.server.ServerStartedEvent event) -> {
            final var server = event.getServer();
            BandwidthDebug.onStart(server);
            final int count = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
            workers = new ThreadPoolExecutor(count, count, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(count * 2), task -> {
                        final Thread thread = new Thread(task, "Meshy mesher");
                        thread.setDaemon(true);
                        return thread;
                    });
        });
        MinecraftForge.EVENT_BUS.addListener((final ServerStoppingEvent event) -> {
            BandwidthDebug.shutdown();
            if (workers != null) {
                for (final Runnable pending : workers.shutdownNow()) {
                    if (pending instanceof final QueuedMeshJob<?> job) job.cancel(false);
                }
                workers = null;
            }
            WORLDS.clear();
            LIGHT_DIRTY.clear();
            PersistentMeshCache.clear();
            MeshParityCommand.clear();
        });
        MinecraftForge.EVENT_BUS.addListener((final net.minecraftforge.event.TickEvent.ServerTickEvent event) -> {
            if (event.phase == net.minecraftforge.event.TickEvent.Phase.START) snapshotNanos = 0;
        });
    }

    public static CompletableFuture<?> captureJob(final ServerLevel level, final ChunkPos pos, final long revision) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return null;
        final CacheEntry cached = world.cache.get(pos.toLong());
        return cached != null && cached.revision() == revision ? cached.future() : null;
    }

    public static long auditRevision(final ServerLevel level, final ChunkPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        return world == null ? 0 : world.revision(pos.toLong());
    }

    public static void blockChanged(final ServerLevel level, final BlockPos pos) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        final int minX = (pos.getX() - 1) >> 4;
        final int maxX = (pos.getX() + 1) >> 4;
        final int minZ = (pos.getZ() - 1) >> 4;
        final int maxZ = (pos.getZ() + 1) >> 4;
        for (int adjacentX = minX; adjacentX <= maxX; adjacentX++) {
            for (int adjacentZ = minZ; adjacentZ <= maxZ; adjacentZ++) {
                world.invalidate(ChunkPos.asLong(adjacentX, adjacentZ), Cause.BLOCK);
            }
        }
    }

    public static void lightChanged(final ServerLevel level, final SectionPos section) {
        final LightInbox inbox = LIGHT_DIRTY.get(level);
        if (inbox != null) inbox.add(ChunkPos.asLong(section.x(), section.z()));
    }

    static WorldMeshes world(final ServerLevel level) {
        return WORLDS.computeIfAbsent(level, key -> {
            LIGHT_DIRTY.put(key, new LightInbox());
            return new WorldMeshes();
        });
    }

    static void applyLightChanges() {
        for (final var entry : LIGHT_DIRTY.entrySet()) {
            final LightInbox.Batch dirty = entry.getValue().drain();
            if (dirty == null) continue;
            final WorldMeshes world = WORLDS.get(entry.getKey());
            if (world == null) continue;
            if (dirty.all()) {
                for (final long key : world.revisions.keys()) world.invalidate(key, Cause.LIGHT);
                continue;
            }
            final LongConsumer invalidate = key -> world.invalidate(key, Cause.LIGHT);
            for (final long key : dirty.columns()) {
                LightInbox.affected(invalidate, ChunkPos.getX(key), ChunkPos.getZ(key));
            }
        }
    }

    private static void neighborsChanged(final ServerLevel level, final ChunkPos pos, final Cause cause) {
        final WorldMeshes world = WORLDS.get(level);
        if (world == null) return;
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            world.invalidate(ChunkPos.asLong(pos.x + dx, pos.z + dz), cause);
        }
    }

    static CompletableFuture<PreparedChunk> request(final ServerLevel level, final LevelChunk chunk) {
        return request(level, chunk, false);
    }

    static CompletableFuture<PreparedChunk> request(final ServerLevel level, final LevelChunk chunk,
                                                             final boolean audit) {
        final ThreadPoolExecutor executor = workers;
        if (executor == null || chunk.getSections().length > MeshPayload.MAX_SECTIONS) return null;
        final WorldMeshes world = world(level);
        final long key = chunk.getPos().toLong();
        final CacheEntry existing = world.cache.get(key);
        if (existing != null && existing.revision() == world.revision(key)) return existing.future();
        if (existing != null) {
            world.cache.remove(key);
            existing.future().cancel(false);
        }
        if (executor.getQueue().remainingCapacity() == 0
                || !audit && snapshotNanos >= SNAPSHOT_BUDGET_NANOS) return null;
        final long revision = world.revisions.observe(key);
        final long snapshotStart = System.nanoTime();
        final SectionSnapshot[] snapshot = MeshGeneration.snapshot(level, chunk);
        final long elapsed = System.nanoTime() - snapshotStart;
        snapshotNanos += elapsed;
        StreamingMetrics.snapshot(elapsed);
        if (world.revision(key) != revision) return null;
        final ChunkPos pos = chunk.getPos();
        final Path cacheFile = MeshyConfig.enabled("persistent_cache")
                ? PersistentMeshCache.fileFor(level, pos) : null;
        final int minSectionY = chunk.getMinSection();
        final boolean surfaces = MeshyConfig.enabled("surface_encoding");
        try {
            final CompletableFuture<PreparedChunk> future = QueuedMeshJob.submit(executor,
                    () -> {
                        final long jobStart = System.nanoTime();
                        if (cacheFile == null) {
                            final var generated = MeshGeneration.mesh(pos, minSectionY, revision, snapshot).compact(surfaces ? snapshot : null);
                            StreamingMetrics.meshJob(System.nanoTime() - jobStart, false);
                            return generated;
                        }
                        final byte[] fingerprint = MeshGeneration.fingerprint(snapshot, minSectionY);
                        final PersistentMeshCache.StoredChunk stored = PersistentMeshCache.load(
                                cacheFile, pos, fingerprint, revision);
                        if (stored != null && stored.sectionCount() == snapshot.length
                                && stored.payloads().get(0).sectionY() == minSectionY) {
                            final var loaded = new PreparedChunk(revision, stored.sectionCount(), stored.payloads()).compact(surfaces ? snapshot : null);
                            StreamingMetrics.meshJob(System.nanoTime() - jobStart, true);
                            return loaded;
                        }
                        final PreparedChunk prepared = MeshGeneration.mesh(pos, minSectionY, revision, snapshot);
                        PersistentMeshCache.save(cacheFile, pos, fingerprint,
                                new PersistentMeshCache.StoredChunk(prepared.sectionCount(), prepared.payloads()));
                        final var compact = prepared.compact(surfaces ? snapshot : null);
                        StreamingMetrics.meshJob(System.nanoTime() - jobStart, false);
                        return compact;
                    });
            future.exceptionally(error -> {
                if (!(error instanceof java.util.concurrent.CancellationException))
                    LOGGER.error("Failed to mesh chunk {}", pos, error);
                return null;
            });
            BandwidthDebug.job();
            BandwidthDebug.remember(future, minSectionY, snapshot);
            world.cache.put(key, new CacheEntry(revision, future, level.getServer().getTickCount()));
            return future;
        } catch (final RejectedExecutionException exception) {
            return null;
        }
    }

    record CacheEntry(long revision, CompletableFuture<PreparedChunk> future, int created) { }

    static final class WorldMeshes {
        final me.lilyorb.meshy.server.RevisionLedger revisions = new me.lilyorb.meshy.server.RevisionLedger();
        final LinkedHashMap<Long, CacheEntry> cache = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<Long, CacheEntry> eldest) {
                if (this.size() <= CACHE_LIMIT) return false;
                if (!eldest.getValue().future().isDone()) eldest.getValue().future().cancel(false);
                return true;
            }
        };

        long revision(final long key) {
            return this.revisions.current(key);
        }

        private void invalidate(final long key, final Cause cause) {
            if (!this.revisions.invalidate(key)) return;
            BandwidthDebug.invalidated(cause);
            final CacheEntry stale = this.cache.remove(key);
            if (stale != null) stale.future().cancel(false);
        }
    }

    static int queued() { return workers == null ? 0 : workers.getQueue().size(); }
}
