package me.lilyorb.meshy.util.network;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.Deflater;
import me.lilyorb.meshy.network.CompressedMeshPayload;

public final class MeshCompressionContext implements AutoCloseable {

    private static final int WINDOW_SIZE = 32768;
    private static final int BUFFER_SIZE = 8192;
    private static final int COMPRESSION_LEVEL = 4;
    static final int MAX_UNCOMPRESSED = CompressedMeshPayload.MAX_UNCOMPRESSED;
    static final int MAX_COMPRESSED = CompressedMeshPayload.MAX_COMPRESSED;

    final byte[] history = new byte[WINDOW_SIZE];

    int historyLength;
    long sequence;
    long generation;

    void append(final ByteBuffer input) {
        final ByteBuffer source = input.duplicate();
        final int length = source.remaining();

        if (length >= WINDOW_SIZE) {
            source.position(source.limit() - WINDOW_SIZE);
            source.get(history, 0, WINDOW_SIZE);
            historyLength = WINDOW_SIZE;
            return;
        }

        final int retained = Math.min(historyLength, WINDOW_SIZE - length);

        System.arraycopy(
                history,
                historyLength - retained,
                history,
                0,
                retained
        );

        source.get(history, retained, length);
        historyLength = retained + length;
    }

    public long sequence() {
        return sequence;
    }

    public long generation() {
        return generation;
    }

    public void reset() {
        if (generation == Long.MAX_VALUE) {
            throw new IllegalStateException("Compression generation exhausted");
        }

        Arrays.fill(history, (byte) 0);
        historyLength = 0;
        sequence = 0;
        generation++;
    }

    @Override
    public void close() {
        Arrays.fill(history, (byte) 0);
        historyLength = 0;
    }

    public static final class Deflate implements AutoCloseable {

        private final MeshCompressionContext ctx = new MeshCompressionContext();
        private final Deflater deflater = new Deflater(COMPRESSION_LEVEL, false);
        private final byte[] buffer = new byte[BUFFER_SIZE];

        private boolean closed;

        public long sequence() {
            return ctx.sequence();
        }

        public long generation() {
            return ctx.generation();
        }

        public void reset() {
            ensureOpen();
            ctx.reset();
            deflater.reset();
        }

        public CompressedMeshPayload send(final ByteBuffer input) {
            return envelope(input, true);
        }

        public CompressedMeshPayload preview(final ByteBuffer input) {
            return envelope(input, false);
        }

        private CompressedMeshPayload envelope(final ByteBuffer input, final boolean commit) {
            final long number = sequence();
            final ByteBuffer bytes = compress(input, commit);
            return new CompressedMeshPayload(generation(), number, input.remaining(), bytes.array());
        }

        public ByteBuffer compress(final ByteBuffer input) {
            return compress(input, true);
        }

        private ByteBuffer compress(final ByteBuffer input, final boolean commit) {
            ensureOpen();

            final ByteBuffer source = input.duplicate();
            final int length = source.remaining();

            if (length < 1 || length > MAX_UNCOMPRESSED) {
                throw new IllegalArgumentException("Invalid input length");
            }

            if (ctx.sequence == Long.MAX_VALUE) {
                throw new IllegalStateException("Compression sequence exhausted");
            }

            deflater.reset();

            if (ctx.historyLength > 0) {
                deflater.setDictionary(
                        ctx.history,
                        0,
                        ctx.historyLength
                );
            }

            deflater.setInput(source);
            deflater.finish();

            final int first = deflater.deflate(buffer);
            final byte[] result;
            if (deflater.finished()) {
                result = Arrays.copyOf(buffer, first);
            } else {
                final var output = new ByteArrayOutputStream(BUFFER_SIZE * 2);
                output.write(buffer, 0, first);
                while (!deflater.finished()) {
                    final int written = deflater.deflate(buffer);
                    if (written == 0 && !deflater.finished()) throw new IllegalStateException("Compression stalled");
                    if (written > MAX_COMPRESSED - output.size())
                        throw new IllegalArgumentException("Compressed payload exceeds limit");
                    output.write(buffer, 0, written);
                }
                result = output.toByteArray();
            }

            deflater.reset();
            if (commit) {
                ctx.append(input);
                ctx.sequence++;
            }

            return ByteBuffer.wrap(result);
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException("Compressor is closed");
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }

            closed = true;
            deflater.end();
            ctx.close();
        }
    }

    public static final class Inflate extends MeshInflater {}
}
