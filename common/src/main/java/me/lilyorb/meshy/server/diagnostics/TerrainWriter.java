package me.lilyorb.meshy.server.diagnostics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class TerrainWriter {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy capture");
    private static final long BACKLOG = 16 << 20;
    private final ArrayBlockingQueue<Job> pending = new ArrayBlockingQueue<>(12);
    private final AtomicLong held = new AtomicLong();
    private final Thread thread;
    private final Path target;
    private volatile boolean stopped;
    private volatile boolean failed;
    private final int[] counts = new int[TerrainSample.Kind.values().length];
    private int written;
    private volatile int rejected;
    private volatile String failure;
    private long budget = TerrainArchive.MAX_BYTES;
    private int submitted;
    private int dropped;

    interface Source {
        TerrainSample prepare() throws IOException;
    }

    private record Job(long weight, Source source) { }

    TerrainWriter(final Path directory, final int threshold) {
        target = directory.resolve(UUID.randomUUID() + ".mtc.gz");
        thread = new Thread(() -> write(threshold), "Meshy terrain capture");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void submit(final long weight, final Source source) {
        if (stopped) return;
        if (weight <= 0 || weight > BACKLOG || weight > BACKLOG - held.get()) {
            dropped++;
            return;
        }
        if (weight > budget || submitted >= TerrainArchive.MAX_EVENTS) {
            stopped = true;
            return;
        }
        held.addAndGet(weight);
        if (!pending.offer(new Job(weight, source))) {
            held.addAndGet(-weight);
            dropped++;
            return;
        }
        submitted++;
        budget -= weight;
        if (submitted >= TerrainArchive.MAX_EVENTS) stopped = true;
    }

    boolean stopped() { return stopped; }
    boolean busy() { return thread.isAlive(); }
    Path target() { return target; }
    synchronized void stop() { stopped = true; }

    private synchronized void recorded(final TerrainSample.Kind kind) {
        counts[kind.ordinal()]++;
        written++;
    }

    synchronized String status() {
        final String state = failed ? "failed" : !stopped ? "recording" : busy() ? "finishing" : "saved";
        return state + " " + written + "/" + submitted + " events, dropped " + dropped
                + ", rejected " + rejected + ", initial "
                + counts[TerrainSample.Kind.INITIAL.ordinal()] + ", refresh " + counts[TerrainSample.Kind.REFRESH.ordinal()]
                + ", handoff " + counts[TerrainSample.Kind.HANDOFF.ordinal()]
                + ", file meshy/captures/" + target.getFileName()
                + (state.equals("saved") ? "" : ".part")
                + (failure == null ? "" : ", error " + failure);
    }

    void awaitShutdown() {
        stop();
        try {
            thread.join(2000);
        } catch (final InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void write(final int threshold) {
        final Path temp = target.resolveSibling(target.getFileName() + ".part");
        try {
            Files.createDirectories(target.getParent());
            try (final var raw = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW);
                 final var archive = new TerrainArchive(raw, threshold)) {
                while (!stopped || !pending.isEmpty()) {
                    final Job job = pending.poll(100, TimeUnit.MILLISECONDS);
                    if (job == null) continue;
                    try {
                        final TerrainSample sample;
                        try {
                            sample = job.source().prepare();
                        } catch (final IOException | RuntimeException error) {
                            rejected++;
                            if (rejected == 1) LOGGER.warn("Skipping invalid Meshy capture sample", error);
                            continue;
                        }
                        archive.append(sample);
                        recorded(sample.kind());
                    } finally {
                        held.addAndGet(-job.weight());
                    }
                }
            }
            Files.move(temp, target);
            LOGGER.info("Saved {} terrain samples to {}", written, target);
        } catch (final Exception | LinkageError error) {
            failure = error.getClass().getSimpleName();
            failed = true;
            stop();
            pending.clear();
            LOGGER.warn("Local terrain capture failed", error);
        }
    }
}
