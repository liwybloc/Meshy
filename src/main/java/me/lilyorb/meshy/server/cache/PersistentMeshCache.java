package me.lilyorb.meshy.server.cache;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.zip.CRC32C;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import io.netty.buffer.Unpooled;
import me.lilyorb.meshy.mixin.MinecraftServerStorageAccessor;
import me.lilyorb.meshy.network.MeshPayload;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PersistentMeshCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy cache");
    private static final int MAGIC = 0x4d455348;
    private static final int VERSION = 16;
    private static final long REGION_LIMIT = 64L * 1024 * 1024;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    
    private static final List<Map<Path, Region>> STRIPES = new ArrayList<>();
    static {
        for (int i = 0; i < 16; i++) STRIPES.add(new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(final Map.Entry<Path, Region> entry) { return size() > 8; }
        });
    }

    private static Map<Path, Region> stripe(final Path file) {
        return STRIPES.get(file.hashCode() & 15);
    }

    private PersistentMeshCache() { }

    public static Path fileFor(final ServerLevel level, final ChunkPos pos) {
        final Path dimension = ((MinecraftServerStorageAccessor) level.getServer())
                .meshy$storageSource().getDimensionPath(level.dimension());
        return dimension.resolve("region").resolve("m." + (pos.x() >> 5) + "."
                + (pos.z() >> 5) + ".meshy");
    }

    public static StoredChunk load(final Path file, final ChunkPos pos, final byte[] fingerprint,
                                   final long revision) {
        try {
            if (fingerprint.length != 32 || revision < 0) return null;
            final Path key = file.toAbsolutePath().normalize();
            final var index = stripe(key);
            final byte[] compressed;
            final Entry loadedEntry;
            synchronized (index) {
                final Region region = index.computeIfAbsent(key, Region::new);
                compressed = region.load(pos, fingerprint);
                loadedEntry = region.entries.get(pos.pack());
            }
            if (compressed == null) return null;
            try {
                final StoredChunk chunk = decode(compressed, pos, revision);
                if (chunk != null) return chunk;
            } catch (final IOException | RuntimeException invalid) {
                
            }
            synchronized (index) {
                final Region region = index.get(key);
                if (region != null) {
                    final Entry entry = region.entries.get(pos.pack());
                    if (entry != null && entry == loadedEntry) region.entries.remove(pos.pack());
                }
            }
            return null;
        } catch (final IOException | RuntimeException exception) {
            LOGGER.warn("Cannot read mesh cache {}", file, exception);
            return null;
        }
    }

    public static void save(final Path file, final ChunkPos pos, final byte[] fingerprint,
                            final StoredChunk chunk) {
        try {
            if (fingerprint.length != 32 || chunk.sectionCount() < 1
                    || chunk.sectionCount() > MeshPayload.MAX_SECTIONS
                    || chunk.payloads().size() < chunk.sectionCount()
                    || chunk.payloads().size() > chunk.sectionCount() * MeshPayload.MAX_PARTS) return;
            final Path key = file.toAbsolutePath().normalize();
            final var index = stripe(key);
            synchronized (index) {
                final Region region = index.get(key);
                if (region != null && region.indexed && region.contains(pos, fingerprint)) return;
            }
            final byte[] bytes = encode(chunk);
            if (bytes.length > MAX_BYTES) return;
            synchronized (index) {
                index.computeIfAbsent(key, Region::new).save(pos, fingerprint, bytes);
            }
        } catch (final IOException | RuntimeException exception) {
            LOGGER.warn("Cannot write mesh cache {}", file, exception);
        }
    }

    public static void clear() {
        for (final var index : STRIPES) synchronized (index) { index.clear(); }
    }

    public record StoredChunk(int sectionCount, List<MeshPayload> payloads) { }
    private record Entry(byte[] fingerprint, long offset, int length, int crc) { }

    private static final class Region {
        private final Path path;
        private final Map<Long, Entry> entries = new HashMap<>();
        private boolean indexed;
        private long validEnd;

        private Region(final Path path) { this.path = path; }

        private byte[] load(final ChunkPos pos, final byte[] fingerprint) throws IOException {
            this.index();
            final Entry entry = this.entries.get(pos.pack());
            if (entry == null || !Arrays.equals(entry.fingerprint(), fingerprint)) return null;
            try (final RandomAccessFile file = new RandomAccessFile(this.path.toFile(), "r")) {
                if (file.length() < entry.offset() + entry.length()) {
                    indexed = false;
                    return null;
                }
                file.seek(entry.offset());
                final byte[] bytes = new byte[entry.length()];
                file.readFully(bytes);
                if (crc(bytes) == entry.crc()) return bytes;
                this.entries.remove(pos.pack());
                return null;
            }
        }

        private boolean contains(final ChunkPos pos, final byte[] fingerprint) throws IOException {
            final Entry old = entries.get(pos.pack());
            return old != null && Arrays.equals(old.fingerprint(), fingerprint)
                    && Files.isRegularFile(path) && Files.size(path) >= validEnd;
        }

        private void save(final ChunkPos pos, final byte[] fingerprint, final byte[] bytes) throws IOException {
            this.index();
            if (contains(pos, fingerprint)) return;
            final Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            try (final RandomAccessFile file = new RandomAccessFile(this.path.toFile(), "rw")) {
                if (this.validEnd == 0 || this.validEnd + 48 + bytes.length > REGION_LIMIT
                        || file.length() < this.validEnd) {
                    
                    this.entries.clear();
                    file.setLength(0);
                    file.writeInt(MAGIC);
                    file.writeInt(VERSION);
                    this.validEnd = 8;
                }
                if (file.length() != validEnd) file.setLength(validEnd);
                file.seek(this.validEnd);
                file.writeInt(pos.x());
                file.writeInt(pos.z());
                file.write(fingerprint);
                file.writeInt(bytes.length);
                final int checksum = crc(bytes);
                file.writeInt(checksum);
                final long offset = file.getFilePointer();
                file.write(bytes);
                this.validEnd = file.getFilePointer();
                this.entries.put(pos.pack(), new Entry(fingerprint.clone(), offset, bytes.length, checksum));
            }
        }

        private void index() throws IOException {
            if (this.indexed) return;
            this.validEnd = 0;
            this.entries.clear();
            if (!Files.isRegularFile(this.path)) { this.indexed = true; return; }
            try (final RandomAccessFile file = new RandomAccessFile(this.path.toFile(), "r")) {
                final long end = Math.min(file.length(), REGION_LIMIT);
                if (end < 8 || file.readInt() != MAGIC || file.readInt() != VERSION) {
                    this.indexed = true;
                    return;
                }
                this.validEnd = 8;
                while (validEnd + 48 <= end) {
                    final int x = file.readInt();
                    final int z = file.readInt();
                    final byte[] fingerprint = new byte[32];
                    file.readFully(fingerprint);
                    final int length = file.readInt();
                    final int checksum = file.readInt();
                    final long offset = file.getFilePointer();
                    if (length <= 0 || length > MAX_BYTES || offset + length > end) break;
                    file.seek(offset + length);
                    if (this.entries.size() >= 1024 && !this.entries.containsKey(ChunkPos.pack(x, z))) break;
                    this.entries.put(ChunkPos.pack(x, z), new Entry(fingerprint, offset, length, checksum));
                    this.validEnd = offset + length;
                }
                this.indexed = true;
            }
        }
    }

    private static byte[] encode(final StoredChunk chunk) throws IOException {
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

    private static StoredChunk decode(final byte[] compressed, final ChunkPos pos,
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

    private static int crc(final byte[] bytes) {
        final CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }
}
