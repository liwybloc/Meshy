package me.lilyorb.meshy.server;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.PackedModels;
import me.lilyorb.meshy.mesh.PackedQuads;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.util.network.MeshDigest;
import me.lilyorb.meshy.util.network.SurfaceSeed;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import static me.lilyorb.meshy.server.FaceLighting.*;
import static me.lilyorb.meshy.server.SnapshotFingerprint.*;

public final class MeshGeneration {
    private MeshGeneration() { }

    public static SectionSnapshot[] snapshot(final ServerLevel level, final LevelChunk chunk) {
        return ChunkSnapshot.snapshot(level, chunk);
    }

    public static PreparedChunk mesh(final ChunkPos pos, final int minSectionY,
                                      final long revision, final SectionSnapshot[] snapshots) {
        final List<MeshPayload> payloads = new ArrayList<>(snapshots.length);
        int sectionCount = 0;
        final LightingScratch scratch = new LightingScratch();
        for (int sectionIndex = 0; sectionIndex < snapshots.length; sectionIndex++) {
            final SectionSnapshot snapshot = snapshots[sectionIndex];
            if (snapshot.halo().length == 0 && snapshot.models().size() <= MeshPayload.MAX_QUADS) {
                payloads.add(new MeshPayload(pos.x(), pos.z(), minSectionY + sectionIndex, revision,
                        0, true, snapshot.biomeIds(), List.of(), List.copyOf(snapshot.models())));
                sectionCount++;
                continue;
            }
            final List<MeshPayload.ModelBlock> models = snapshot.models();
            sectionCount++;
            final List<MeshPayload.Quad> quads = faces(snapshot, scratch, 0);
            if (quads.size() <= MeshPayload.MAX_QUADS && models.size() <= MeshPayload.MAX_QUADS) {
                payloads.add(new MeshPayload(pos.x(), pos.z(), minSectionY + sectionIndex, revision,
                        0, true, snapshot.biomeIds(), List.copyOf(quads), List.copyOf(models)));
                continue;
            }
            final int parts = Math.max(1, Math.max((quads.size() + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS,
                    (models.size() + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS));
            for (int part = 0; part < parts; part++) {
                final int quadStart = Math.min(part * MeshPayload.MAX_QUADS, quads.size());
                final int modelStart = Math.min(part * MeshPayload.MAX_QUADS, models.size());
                payloads.add(new MeshPayload(pos.x(), pos.z(), minSectionY + sectionIndex, revision,
                        part, part == parts - 1,
                        part == 0 ? snapshot.biomeIds : null,
                        List.copyOf(quads.subList(quadStart, Math.min(quadStart + MeshPayload.MAX_QUADS, quads.size()))),
                        List.copyOf(models.subList(modelStart,
                                Math.min(modelStart + MeshPayload.MAX_QUADS, models.size())))));
            }
        }
        return new PreparedChunk(revision, sectionCount, List.copyOf(payloads));
    }

    public static List<MeshPayload.Quad> restoreFaces(final SectionSnapshot snapshot, final int expected) {
        if (expected < 1 || expected > 3 * 17 * 256) throw new IllegalArgumentException("Invalid face budget");
        final var quads = faces(snapshot, new LightingScratch(), expected);
        if (quads.size() != expected) throw new IllegalArgumentException("Surface face count mismatch");
        return java.util.Collections.unmodifiableList(quads);
    }

    public static byte[] fingerprint(final SectionSnapshot[] snapshots) {
        return fingerprint(snapshots, 0);
    }

    public static byte[] fingerprint(final SectionSnapshot[] snapshots, final int minSectionY) {
        return SnapshotFingerprint.fingerprint(snapshots, minSectionY);
    }

    public record SectionSnapshot(int[] halo, int[] faceProperties, short[] lightHalo, int[] biomeIds,
                                  List<MeshPayload.ModelBlock> models, byte[] fallback) {
        public SectionSnapshot(final int[] halo, final int[] faceProperties, final short[] lightHalo,
                               final int[] biomeIds, final List<MeshPayload.ModelBlock> models) {
            this(halo, faceProperties, lightHalo, biomeIds, models, null);
        }

        public static SectionSnapshot captured(final int[] halo, final short[] lightHalo, final int[] biomeIds,
                                               final List<MeshPayload.ModelBlock> models, final byte[] fallback) {
            return new SectionSnapshot(halo, null, lightHalo, SectionBiomes.compact(biomeIds), List.copyOf(models), fallback);
        }

        int property(final int direction, final int x, final int y, final int z) {
            final int cell = SectionBiomes.index(x, y, z);
            if (faceProperties != null) return faceProperties[direction * 4096 + cell];
            final int stride = STRIDE[direction >> 1];
            final int outside = GreedyMesher.index(x, y, z) + ((direction & 1) == 0 ? -stride : stride);
            final int light = lightHalo[outside];
            return SectionBiomes.get(biomeIds, x, y, z) << 8 | (light >= 0 ? light : fallback == null ? 0 : fallback[cell] & 255);
        }

        private static final int[] NONE = new int[0];
        private static final short[] NO_LIGHT = new short[0];
        public static SectionSnapshot air(final int[] biomes) {
            return noFaces(biomes, List.of());
        }
        public static SectionSnapshot noFaces(final int[] biomes, final List<MeshPayload.ModelBlock> models) {
            return new SectionSnapshot(NONE, NONE, NO_LIGHT, SectionBiomes.compact(biomes), List.copyOf(models));
        }
    }
    public static final class SectionHashes {
        private final byte[] data;

        private SectionHashes(final List<MeshPayload> parts, final int count) {
            data = new byte[count * 32];
            final DigestWords digest;
            try {
                digest = new DigestWords(MessageDigest.getInstance("SHA-256"));
            } catch (final NoSuchAlgorithmException error) {
                throw new IllegalStateException(error);
            }
            int offset = 0;
            for (final MeshPayload part : parts) {
                hash(digest, part.chunkX());
                hash(digest, part.chunkZ());
                hash(digest, part.sectionY());
                hash(digest, part.part());
                final int[] ids = part.biomeIds();
                hash(digest, ids == null ? 0 : ids.length);
                if (ids != null) for (final int id : ids) hash(digest, id);
                hash(digest, part.quads().size());
                for (final MeshPayload.Quad q : part.quads()) {
                    hash(digest, q.stateId());
                    hash(digest, q.direction());
                    hash(digest, q.x());
                    hash(digest, q.y());
                    hash(digest, q.z());
                    hash(digest, q.width());
                    hash(digest, q.height());
                    hash(digest, q.light());
                    hash(digest, q.biomeId());
                    hash(digest, q.cornerLights());
                    hash(digest, q.ambientOcclusion());
                }
                hash(digest, part.models().size());
                for (final MeshPayload.ModelBlock model : part.models()) {
                    hash(digest, model.position());
                    hash(digest, model.stateId());
                    hash(digest, model.light());
                    hash(digest, model.biomeId());
                    hash(digest, model.fluidFaces());
                    hash(digest, model.fluidHeights());
                    hash(digest, (int) model.faceAo());
                    hash(digest, (int) (model.faceAo() >>> 32));
                    hash(digest, model.fluidLight());
                }
                if (part.last()) {
                    System.arraycopy(digest.digest(), 0, data, offset, 32);
                    offset += 32;
                }
            }
            if (offset != data.length) throw new IllegalArgumentException("Incomplete column");
        }

        boolean same(final SectionHashes other, final int section) {
            final int i = section * 32;
            return Arrays.equals(data, i, i + 32, other.data, i, i + 32);
        }
    }

    public record PreparedChunk(long revision, int sectionCount, List<MeshPayload> payloads, long contentHash,
                                SectionHashes hashes) {
        public PreparedChunk(final long revision, final int count, final List<MeshPayload> parts, final long hash) {
            this(revision, count, parts, hash, null);
        }

        public PreparedChunk compact() { return compact(null); }

        public PreparedChunk compact(final SectionSnapshot[] snapshots) {
            final List<MeshPayload> packed = new ArrayList<>(payloads.size());
            MeshPayload previous = null;
            PackedBiomes field = null;
            int index = -1;
            for (final MeshPayload p : payloads) {
                if (p.part() == 0) index++;
                if (p.part() == 0) {
                    if (previous == null || !previous.sameBiomes(p))
                        field = p.field().forTransport();
                    previous = p;
                }
                SurfaceSeed seed = null;
                if (snapshots != null && p.part() == 0 && p.quads().size() >= SurfaceSeed.MIN_FACES) {
                    final SectionSnapshot snapshot = snapshots[index];
                    if (snapshot.faceProperties() == null) {
                        final var candidate = SurfaceSeed.capture(snapshot);
                        if (candidate != null && candidate.worthwhile(p.quads().size())) seed = candidate;
                    }
                }
                packed.add(new MeshPayload(p.chunkX(), p.chunkZ(), p.sectionY(), revision, p.part(), p.last(),
                        null, PackedQuads.forTransport(p.quads()), PackedModels.forTransport(p.models()), p.part() == 0 ? field : null, seed));
            }
            return new PreparedChunk(revision, sectionCount, List.copyOf(packed), contentHash,
                    new SectionHashes(payloads, sectionCount));
        }

        public PreparedChunk(final long revision, final int sectionCount, final List<MeshPayload> payloads) {
            this(revision, sectionCount, payloads, MeshDigest.contentHash(sectionCount, payloads));
        }
    }
}
