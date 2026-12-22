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
        if (batches.isEmpty()) throw new IOException("Missing capture batches");
        final MeshBatch first = batches.get(0);
        final MeshPayload head = first.pieces().get(0);
        final List<MeshPayload> pieces = new ArrayList<>(first.total());
        checked(snapshots.length, 1, MeshPayload.MAX_SECTIONS);
        checked(minimumY, -4096, 4096);
        checked(head.chunkX(), -2_000_000, 2_000_000);
        checked(head.chunkZ(), -2_000_000, 2_000_000);
        checked(batches.size(), 1, first.total());
        checkAmounts(mesh, true);
        checkAmounts(light, kind == Kind.INITIAL);
        checkAmounts(vanilla, kind == Kind.INITIAL);
        long mask = 0;
        int previous = -1;
        int part = 0;
        for (final MeshBatch batch : batches) {
            if (batch.offset() != pieces.size() || batch.total() != first.total()
                    || batch.base() != first.base() || batch.ticket() != first.ticket()
                    || batch.sections() != first.sections()) throw new IOException("Broken capture sequence");
            for (final MeshPayload piece : batch.pieces()) {
                final int index = checked(piece.sectionY() - minimumY, 0, snapshots.length - 1);
                if (piece.chunkX() != head.chunkX() || piece.chunkZ() != head.chunkZ()
                        || piece.revision() != head.revision() || piece.part() != part
                        || (part == 0 ? index <= previous : index != previous))
                    throw new IOException("Mixed or out-of-order terrain transaction");
                previous = index;
                part = piece.last() ? 0 : part + 1;
                mask |= 1L << index;
                pieces.add(piece);
            }
        }
        if (part != 0 || pieces.size() != first.total() || Long.bitCount(mask) != first.sections()) {
            throw new IOException("Partial terrain transaction");
        }
        checkHeader(kind, head.revision(), first.base(), first.ticket(), snapshots.length, mask);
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

    private static void checkHeader(final Kind kind, final long revision, final long base,
                                    final long ticket, final int count, final long mask) throws IOException {
        final long all = -1L >>> (64 - count);
        if (mask == 0 || (mask & ~all) != 0 || base < -1 || base >= revision || ticket < 0
                || base == -1 && mask != all || base != -1 && (ticket != 0 || kind == Kind.INITIAL)
                || kind != Kind.HANDOFF && ticket != 0) throw new IOException("Invalid capture transaction");
    }

    private static void checkAmounts(final Size size, final boolean required) throws IOException {
        final int max = required ? 128 << 20 : 0;
        final int min = required ? 1 : 0;
        if (size.raw() < min || size.raw() > max || size.framed() < min || size.framed() > max)
            throw new IOException("Invalid capture byte counts");
    }

    private static Size size(final DataInput in, final boolean required) throws IOException {
        final Size value = new Size(in.readInt(), in.readInt());
        checkAmounts(value, required);
        return value;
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
        checkHeader(kind, revision, base, ticket, count, mask);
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
