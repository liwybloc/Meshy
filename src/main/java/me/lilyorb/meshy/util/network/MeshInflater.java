package me.lilyorb.meshy.util.network;

import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import me.lilyorb.meshy.network.CompressedMeshPayload;
import static me.lilyorb.meshy.util.network.MeshCompressionContext.*;

class MeshInflater implements AutoCloseable {

    private final MeshCompressionContext ctx = new MeshCompressionContext();
    private final Inflater inflater = new Inflater(false);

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
        inflater.reset();
    }

    public ByteBuffer receive(final CompressedMeshPayload payload) throws DataFormatException {
        ensureOpen();
        if (ctx.generation < Long.MAX_VALUE && payload.generation() == ctx.generation + 1
                && payload.sequence() == 0 && ctx.sequence != 0) reset();
        return decompress(payload.input(), payload.generation(), payload.sequence(), payload.uncompressedLength());
    }

    public ByteBuffer decompress(
            final ByteBuffer input,
            final long generation,
            final long sequence,
            final int expectedLength
    ) throws DataFormatException {
        ensureOpen();

        if (generation != ctx.generation || sequence != ctx.sequence) {
            throw new IllegalStateException("Compression dictionary desynchronized");
        }

        if (expectedLength < 1 || expectedLength > MAX_UNCOMPRESSED) {
            throw new IllegalArgumentException("Invalid uncompressed length");
        }

        if (ctx.sequence == Long.MAX_VALUE) {
            throw new IllegalStateException("Compression sequence exhausted");
        }

        final ByteBuffer source = input.duplicate();

        if (!source.hasRemaining() || source.remaining() > MAX_COMPRESSED) {
            throw new IllegalArgumentException("Invalid compressed length");
        }

        inflater.reset();
        inflater.setInput(source);

        final byte[] result = new byte[expectedLength];
        int written = 0;
        boolean supplied = false;

        while (!inflater.finished()) {
            if (inflater.needsDictionary()) {
                if (supplied || ctx.historyLength == 0) {
                    throw new DataFormatException("Missing compression dictionary");
                }

                supplied = true;
                inflater.setDictionary(
                        ctx.history,
                        0,
                        ctx.historyLength
                );

                continue;
            }

            if (written == result.length) {
                throw new DataFormatException("Decompressed payload exceeds expected length");
            }

            final int count = inflater.inflate(
                    result,
                    written,
                    result.length - written
            );

            if (count > 0) {
                written += count;
                continue;
            }

            if (inflater.finished()) {
                break;
            }

            if (inflater.needsInput()) {
                throw new DataFormatException("Truncated compressed payload");
            }

            if (!inflater.needsDictionary()) {
                throw new DataFormatException("Decompression stalled");
            }
        }

        if (supplied != (ctx.historyLength != 0) || written != expectedLength || inflater.getRemaining() != 0) {
            throw new DataFormatException("Invalid decompressed payload length");
        }

        inflater.reset();
        ctx.append(ByteBuffer.wrap(result));
        ctx.sequence++;

        return ByteBuffer.wrap(result);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Decompressor is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }

        closed = true;
        inflater.end();
        ctx.close();
    }
}
