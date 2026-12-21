package me.lilyorb.meshy.server;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;

final class SnapshotFingerprint {
    private SnapshotFingerprint() {}

    public static byte[] fingerprint(final SectionSnapshot[] snapshots, final int minSectionY) {
        try {
            final DigestWords digest = new DigestWords(MessageDigest.getInstance("SHA-256"));
            hash(digest, MeshCapabilitiesPayload.PROTOCOL);
            hash(digest, snapshots.length);
            for (final SectionSnapshot snapshot : snapshots) {
                hash(digest, snapshot.halo().length);
                hash(digest, snapshot.biomeIds().length);
                for (final int biomeId : snapshot.biomeIds()) hash(digest, biomeId);
                for (final int value : snapshot.halo()) hash(digest, value);
                if (snapshot.faceProperties() == null) {
                    final byte[] fallback = snapshot.fallback();
                    hash(digest, fallback == null ? -1 : -2);
                    if (fallback != null) for (final byte value : fallback) hash(digest, value & 255);
                } else for (final int value : snapshot.faceProperties()) hash(digest, value);
                for (final short value : snapshot.lightHalo()) hash(digest, value);
                hash(digest, snapshot.models().size());
                for (final MeshPayload.ModelBlock model : snapshot.models()) {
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
            }
            if (minSectionY != 0) hash(digest, minSectionY);
            return digest.digest();
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static void hash(final DigestWords words, final int value) {
        if (words.buffer.remaining() < Integer.BYTES) words.flush();
        words.buffer.putInt(value);
    }

    static final class DigestWords {
        final MessageDigest digest;
        final java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(8192);
        DigestWords(final MessageDigest digest) { this.digest = digest; }
        void flush() {
            digest.update(buffer.array(), 0, buffer.position());
            buffer.clear();
        }
        byte[] digest() {
            flush();
            return digest.digest();
        }
    }
}
