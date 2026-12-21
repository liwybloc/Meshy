package me.lilyorb.meshy.server.diagnostics;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;

final class TerrainArchive implements AutoCloseable {
    private static final int MAGIC = 0x4d544331;
    static final int MAX_EVENTS = 2048;
    static final int MAX_BYTES = 256 << 20;
    private final DataOutputStream out;
    private long remaining = MAX_BYTES;
    private int events;

    interface Reader {
        void accept(int protocol, int threshold, TerrainSample sample) throws IOException;
    }

    static long estimate(final SectionSnapshot[] sections) {
        long bytes = 256;
        for (final SectionSnapshot s : sections) {
            bytes += 256 + 4L * (s.biomeIds().length + s.halo().length)
                    + 2L * s.lightHalo().length + 80L * s.models().size()
                    + (s.fallback() == null ? 0 : s.fallback().length);
        }
        return bytes;
    }

    TerrainArchive(final OutputStream stream, final int threshold) throws IOException {
        out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(stream, 32768), 65536));
        out.writeInt(MAGIC);
        out.writeInt(MeshCapabilitiesPayload.PROTOCOL);
        out.writeInt(Math.max(-1, threshold));
    }

    void append(final TerrainSample sample) throws IOException {
        remaining -= estimate(sample.snapshots());
        if (remaining < 0 || events >= MAX_EVENTS) throw new IOException("Terrain archive limit exceeded");
        out.writeInt(++events);
        sample.write(out);
    }

    @Override
    public void close() throws IOException {
        try (out) {
            out.writeInt(0);
            out.writeInt(events);
        }
    }

    static void read(final Path path, final Reader reader) throws IOException {
        if (Files.size(path) > MAX_BYTES + (1 << 20)) throw new IOException("Terrain file too large");
        try (final InputStream stream = Files.newInputStream(path);
             final var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(stream, 32768), 65536))) {
            if (in.readInt() != MAGIC) throw new IOException("Unsupported terrain format");
            final int protocol = TerrainSection.checked(in.readInt(), 1, Integer.MAX_VALUE);
            final int threshold = TerrainSection.checked(in.readInt(), -1, Integer.MAX_VALUE);
            long remaining = MAX_BYTES;
            int events = 0;
            for (int index = in.readInt(); index != 0; index = in.readInt()) {
                if (++events > MAX_EVENTS || index != events) throw new IOException("Invalid event sequence");
                final TerrainSample sample = TerrainSample.read(in);
                remaining -= estimate(sample.snapshots());
                if (remaining < 0) throw new IOException("Terrain expansion limit exceeded");
                reader.accept(protocol, threshold, sample);
            }
            if (in.readInt() != events || in.read() != -1) throw new IOException("Invalid archive footer");
        }
    }
}
