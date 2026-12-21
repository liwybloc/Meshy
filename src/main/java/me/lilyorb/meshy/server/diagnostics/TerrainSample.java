package me.lilyorb.meshy.server.diagnostics;

import me.lilyorb.meshy.util.network.MeshBatch;
import static me.lilyorb.meshy.server.diagnostics.TerrainSection.checked;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import me.lilyorb.meshy.util.network.MeshDigest;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import me.lilyorb.meshy.server.diagnostics.PacketMeter.Size;

record TerrainSample(Kind kind, int x, int z, long revision, long base, long ticket, int minimumY,
                     SectionSnapshot[] snapshots, long mask, int fragments, long fingerprint,
                     Size mesh, Size lighting, Size vanilla) {
    enum Kind { INITIAL, REFRESH, HANDOFF }

    static TerrainSample of(final Kind kind, final int minimumY, final SectionSnapshot[] snapshots,
                            final List<MeshBatch> batches, final Size mesh, final Size light,
                            final Size vanilla) throws IOException {
        final MeshBatch first = batches.getFirst();
        final MeshPayload head = first.pieces().getFirst();
        final List<MeshPayload> pieces = new ArrayList<>(first.total());
        long mask = 0;
        for (final MeshBatch batch : batches) {
            if (batch.offset() != pieces.size() || batch.total() != first.total()
                    || batch.base() != first.base() || batch.ticket() != first.ticket()
                    || batch.sections() != first.sections()) throw new IOException("Broken capture sequence");
            for (final MeshPayload piece : batch.pieces()) {
                final int index = checked(piece.sectionY() - minimumY, 0, snapshots.length - 1);
                mask |= 1L << index;
                pieces.add(piece);
            }
        }
        if (pieces.size() != first.total() || Long.bitCount(mask) != first.sections()) {
            throw new IOException("Partial terrain transaction");
        }
        return new TerrainSample(kind, head.chunkX(), head.chunkZ(), head.revision(), first.base(),
                first.ticket(), minimumY, snapshots, mask, batches.size(),
                MeshDigest.contentHash(first.sections(), pieces), mesh, light, vanilla);
    }

    void write(final DataOutput out) throws IOException {
        out.writeByte(kind.ordinal());
        out.writeInt(x);
        out.writeInt(z);
        out.writeLong(revision);
        out.writeLong(base);
        out.writeLong(ticket);
        out.writeInt(minimumY);
        out.writeByte(snapshots.length);
        out.writeLong(mask);
        out.writeShort(fragments);
        out.writeLong(fingerprint);
        for (final Size size : List.of(mesh, lighting, vanilla)) {
            out.writeInt(Math.toIntExact(size.raw()));
            out.writeInt(Math.toIntExact(size.framed()));
        }
        for (final SectionSnapshot section : snapshots) TerrainSection.write(out, section);
    }

    private static Size size(final DataInput in, final boolean required) throws IOException {
        final int max = required ? 128 << 20 : 0;
        final int min = required ? 1 : 0;
        return new Size(checked(in.readInt(), min, max), checked(in.readInt(), min, max));
    }

    static TerrainSample read(final DataInput in) throws IOException {
        final Kind kind = Kind.values()[checked(in.readUnsignedByte(), 0, Kind.values().length - 1)];
        final int x = checked(in.readInt(), -2_000_000, 2_000_000);
        final int z = checked(in.readInt(), -2_000_000, 2_000_000);
        final long revision = in.readLong();
        final long base = in.readLong();
        final long ticket = in.readLong();
        final int minimumY = checked(in.readInt(), -4096, 4096);
        final int count = checked(in.readUnsignedByte(), 1, MeshPayload.MAX_SECTIONS);
        final long mask = in.readLong();
        final long all = -1L >>> (64 - count);
        if (mask == 0 || (mask & ~all) != 0 || base < -1 || base >= revision || ticket < 0
                || base == -1 && mask != all || base != -1 && (ticket != 0 || kind == Kind.INITIAL)
                || kind != Kind.HANDOFF && ticket != 0) throw new IOException("Invalid capture transaction");
        final int fragments = checked(in.readUnsignedShort(), 1, Long.bitCount(mask) * MeshPayload.MAX_PARTS);
        final long fingerprint = in.readLong();
        final Size mesh = size(in, true);
        final Size light = size(in, kind == Kind.INITIAL);
        final Size vanilla = size(in, kind == Kind.INITIAL);
        final SectionSnapshot[] sections = new SectionSnapshot[count];
        for (int i = 0; i < count; i++) sections[i] = TerrainSection.read(in);
        return new TerrainSample(kind, x, z, revision, base, ticket, minimumY, sections, mask,
                fragments, fingerprint, mesh, light, vanilla);
    }
}
