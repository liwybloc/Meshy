package me.lilyorb.meshy.network;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

/** Ordered transaction fragments. A base of -1 denotes a complete replacement. */
public record MeshBatchPayload(long base, int sections, int offset, int total, long ticket,
                               List<MeshPayload> pieces) implements CustomPacketPayload {
    public static final Type<MeshBatchPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "batch"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshBatchPayload> CODEC =
            StreamCodec.of((b,p) -> p.write(b), MeshBatchPayload::read);
    public static final int LIMIT = 256 * 1024;

    public MeshBatchPayload(long base, int sections, int offset, int total, boolean ack, List<MeshPayload> pieces) {
        this(base, sections, offset, total, ack ? 1 : 0, pieces);
    }
    public boolean needsAck() { return ticket != 0; }

    public MeshBatchPayload {
        check(base, sections, offset, total, pieces.size());
        pieces = List.copyOf(pieces);
        MeshPayload first = pieces.getFirst();
        if (base >= first.revision() || ticket < 0 || base != -1 && ticket != 0) throw new IllegalArgumentException("Invalid delta");
        int size = 32;
        for (MeshPayload p : pieces) {
            if (p.chunkX() != first.chunkX() || p.chunkZ() != first.chunkZ() || p.revision() != first.revision())
                throw new IllegalArgumentException("Mixed mesh batch");
            size += bound(p);
        }
        if (size > LIMIT) throw new IllegalArgumentException("Oversize mesh batch");
    }

    private static void check(long base, int sections, int offset, int total, int count) {
        if (base < -1 || sections < 1 || sections > MeshPayload.MAX_SECTIONS || total < sections
                || total > sections * MeshPayload.MAX_PARTS || count < 1 || count > total
                || offset < 0 || offset > total - count) throw new IllegalArgumentException("Invalid mesh batch");
    }

    // Includes worst-case registry IDs, both palettes, corner words and fluid-specific data.
    private static int bound(MeshPayload p) {
        int biomes = p.biomeIds() != null && p.biomeIds().length > 1 ? 18432 : 0;
        return 64 + biomes + 20 * p.quads().size() + 25 * p.models().size();
    }

    public static List<MeshBatchPayload> split(long base, int sections, boolean ack, List<MeshPayload> parts) {
        return split(base, sections, ack ? 1L : 0L, parts);
    }
    public static List<MeshBatchPayload> split(long base, int sections, long ticket, List<MeshPayload> parts) {
        List<MeshBatchPayload> result = new ArrayList<>();
        for (int start = 0; start < parts.size();) {
            int end = start, size = 32;
            while (end < parts.size() && (size += bound(parts.get(end))) <= LIMIT) end++;
            if (end == start) throw new IllegalArgumentException("Part exceeds packet budget");
            result.add(new MeshBatchPayload(base, sections, start, parts.size(), ticket, parts.subList(start, end)));
            start = end;
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing mesh");
        return List.copyOf(result);
    }

    private void write(RegistryFriendlyByteBuf b) {
        b.writeVarLong(base + 1);
        b.writeVarInt(sections);
        b.writeVarInt(offset);
        b.writeVarInt(total);
        b.writeVarLong(ticket);
        b.writeVarInt(pieces.size());
        for (MeshPayload piece : pieces) MeshPayload.CODEC.encode(b, piece);
    }

    private static MeshBatchPayload read(RegistryFriendlyByteBuf b) {
        int before = b.readerIndex();
        long base = b.readVarLong() - 1;
        int sections = b.readVarInt(), offset = b.readVarInt(), total = b.readVarInt();
        long ticket = b.readVarLong();
        int count = b.readVarInt();
        if (ticket < 0) throw new IllegalArgumentException("Invalid ticket");
        check(base, sections, offset, total, count);
        List<MeshPayload> pieces = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            pieces.add(MeshPayload.CODEC.decode(b));
            if (b.readerIndex() - before > LIMIT) throw new IllegalArgumentException("Oversize batch");
        }
        return new MeshBatchPayload(base, sections, offset, total, ticket, pieces);
    }

    @Override public @NonNull Type<MeshBatchPayload> type() { return TYPE; }
}
