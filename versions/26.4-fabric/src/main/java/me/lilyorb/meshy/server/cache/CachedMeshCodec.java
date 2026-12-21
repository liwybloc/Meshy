package me.lilyorb.meshy.server.cache;

import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import me.lilyorb.meshy.network.MeshPayload;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.level.ChunkPos;
import static me.lilyorb.meshy.server.cache.PersistentMeshCache.*;

final class CachedMeshCodec {
    private CachedMeshCodec() {}

    static byte[] encode(final StoredChunk chunk) throws IOException {
        final ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        final Deflater deflater = new Deflater(1);
        try (final DataOutputStream output = new DataOutputStream(new java.io.BufferedOutputStream(
                new DeflaterOutputStream(compressed, deflater, 8192), 8192))) {
            int remaining = MAX_BYTES;
            output.writeInt(chunk.sectionCount());
            output.writeInt(chunk.payloads().size());
            final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
            try {
                for (final MeshPayload payload : chunk.payloads()) {
                    buffer.clear();
                    MeshPayload.CODEC.encode(buffer, payload);
                    remaining -= buffer.readableBytes();
                    if (remaining < 0) throw new IOException("Mesh exceeds cache budget");
                    final int length = buffer.readableBytes();
                    output.writeInt(length);
                    buffer.readBytes(output, length);
                }
            } finally {
                buffer.release();
            }
        } finally {
            deflater.end();
        }
        return compressed.toByteArray();
    }

    static StoredChunk decode(final byte[] compressed, final ChunkPos pos,
                                      final long revision) throws IOException {
        try (final DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(new InflaterInputStream(
                new ByteArrayInputStream(compressed)), 8192))) {
            final int sections = input.readInt();
            final int count = input.readInt();
            if (sections < 1 || sections > MeshPayload.MAX_SECTIONS || count < sections
                    || count > sections * MeshPayload.MAX_PARTS) return null;
            final List<MeshPayload> payloads = new ArrayList<>(count);
            int total = 0, completed = 0, part = 0, area = 0, models = 0;
            long y = 0, wireRevision = -1;
            byte[] bytes = null;
            for (int index = 0; index < count; index++) {
                final int length = input.readInt();
                if (length <= 0 || length > 256 * 1024 || length > MAX_BYTES - total) return null;
                total += length;
                if (bytes == null || bytes.length < length) bytes = new byte[length];
                input.readFully(bytes, 0, length);
                final RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(
                        Unpooled.wrappedBuffer(bytes, 0, length), RegistryAccess.EMPTY);
                try {
                    final MeshPayload stored = MeshPayload.CODEC.decode(buffer);
                    if (index == 0) { y = stored.sectionY(); wireRevision = stored.revision(); }
                    if (buffer.isReadable() || stored.chunkX() != pos.x() || stored.chunkZ() != pos.z()
                            || stored.revision() != wireRevision || stored.sectionY() != y
                            || stored.part() != part) return null;
                    area += stored.faceArea();
                    models += stored.models().size();
                    if (area > 3 * 17 * 256 || models > 4096) return null;
                    if (stored.last()) {
                        completed++;
                        y++;
                        part = area = models = 0;
                    }
                    else part++;
                    payloads.add(new MeshPayload(pos.x(), pos.z(), stored.sectionY(), revision,
                            stored.part(), stored.last(), null, stored.quads(), stored.models(), stored.packed()));
                } finally {
                    buffer.release();
                }
            }
            if (completed != sections || part != 0 || input.read() != -1) return null;
            return new StoredChunk(sections, List.copyOf(payloads));
        }
    }
}
