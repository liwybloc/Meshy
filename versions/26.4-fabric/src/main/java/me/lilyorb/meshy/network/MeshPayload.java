package me.lilyorb.meshy.network;

import java.util.*;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.util.network.SurfaceSeed;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshPayload(int chunkX, int chunkZ, int sectionY, long revision, int part, boolean last, int[] biomeIds,
                          List<Quad> quads, List<ModelBlock> models, PackedBiomes packed, SurfaceSeed seed) implements CustomPacketPayload {
    public static final Type<MeshPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "chunk_mesh"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshPayload> CODEC =
            StreamCodec.of((buffer, payload) -> payload.write(buffer), MeshPayload::read);
    static final int MODEL_GAPS = 1 << 16;
    static final int MODEL_SHARED_LIGHT = 1 << 17;
    static final int MODEL_NO_FLAGS = 1 << 18;
    static final int[] EMPTY_PALETTE = new int[0];
    public static final int MAX_QUADS = 4096;

    public static final int MAX_PARTS = 4;
    public static final int MAX_SECTIONS = 64;

    public MeshPayload(final int chunkX, final int chunkZ, final int sectionY, final long revision, final int part,
                       final boolean last, final int[] biomeIds, final List<Quad> quads, final List<ModelBlock> models) {
        this(chunkX, chunkZ, sectionY, revision, part, last, biomeIds, quads, models, null);
    }

    public MeshPayload(final int x, final int z, final int y, final long revision, final int part, final boolean last,
                       final int[] ids, final List<Quad> faces, final List<ModelBlock> models, final PackedBiomes field) {
        this(x,z,y,revision,part,last,ids,faces,models,field,null);
    }

    public MeshPayload {
        if (packed != null && biomeIds != null) throw new IllegalArgumentException("Duplicate biome field");
        if (biomeIds != null) biomeIds = SectionBiomes.compact(biomeIds);
    }

    public int[] biomeIds() {
        return packed == null ? biomeIds : packed.unpack();
    }

    public boolean hasBiomes() {
        return packed != null || biomeIds != null;
    }

    public int biomeHash() {
        return packed == null ? Arrays.hashCode(biomeIds) : packed.arrayHash();
    }

    public PackedBiomes field() {
        if (packed != null || biomeIds == null) return packed;
        return biomeIds.length == 1 ? PackedBiomes.single(biomeIds[0]) : new PackedBiomes(biomeIds);
    }

    public int uniformBiome() {
        if (!hasBiomes() || mixedBiomes()) throw new IllegalStateException("Expected a uniform biome field");
        return biome(0);
    }

    public boolean mixedBiomes() {
        return packed == null ? biomeIds != null && biomeIds.length > 1 : !packed.uniform();
    }

    public boolean sameBiomes(final MeshPayload other) {
        if (packed != null && other.packed != null) return packed.equals(other.packed);
        return Arrays.equals(biomeIds(), other.biomeIds());
    }

    private static MeshPayload read(final RegistryFriendlyByteBuf buffer) {
        final int chunkX = buffer.readVarInt();
        final int chunkZ = buffer.readVarInt();
        final int sectionY = buffer.readVarInt();
        final long revision = buffer.readVarLong();
        final int part = buffer.readVarInt();
        if (revision < 0 || part < 0 || part >= MAX_PARTS) {
            throw new IllegalArgumentException("Invalid mesh revision or part");
        }
        final int finalFlag = buffer.readUnsignedByte();
        if (finalFlag > 1 || finalFlag == 0 && part == MAX_PARTS - 1)
            throw new IllegalArgumentException("Invalid final part");
        final boolean last = finalFlag != 0;
        return readBody(buffer, chunkX, chunkZ, sectionY, revision, part, last, null);
    }

    public static MeshPayload readBody(final RegistryFriendlyByteBuf buffer, final int chunkX, final int chunkZ,
                                       final int sectionY, final long revision, final int part, final boolean last,
                                       final PackedBiomes inherited) {
        return readBody(buffer,chunkX,chunkZ,sectionY,revision,part,last,inherited,null);
    }

    public static MeshPayload readBody(final RegistryFriendlyByteBuf buffer, final int chunkX, final int chunkZ,
                                       final int sectionY, final long revision, final int part, final boolean last,
                                       final PackedBiomes inherited, final int[] halo) {
        return MeshReader.readBody(buffer, chunkX, chunkZ, sectionY, revision, part, last, inherited, halo);
    }

    private void write(final RegistryFriendlyByteBuf buffer) {
        checkHeader();
        buffer.writeVarInt(this.chunkX);
        buffer.writeVarInt(this.chunkZ);
        buffer.writeVarInt(this.sectionY);
        buffer.writeVarLong(this.revision);
        buffer.writeVarInt(this.part);
        buffer.writeBoolean(this.last);
        writeBody(buffer, false);
    }

    public void checkHeader() {
        if (revision < 0 || part < 0 || part >= MAX_PARTS || quads.size() > MAX_QUADS
                || models.size() > MAX_QUADS || (biomeIds == null && packed == null) == (part == 0)
                || !last && part == MAX_PARTS - 1) throw new IllegalArgumentException("Invalid mesh header");
    }

    public void writeBody(final RegistryFriendlyByteBuf buffer, final boolean inherit) {
        writeBody(buffer, inherit, null);
    }

    public void writeBody(final RegistryFriendlyByteBuf buffer, final boolean inherit, final SurfaceSeed predictor) {
        MeshWriter.writeBody(this, buffer, inherit, predictor);
    }

    int biome(final int cell) {
        final int id = packed == null ? biomeIds[cell] : packed.get(cell);
        if (id < 0 || id > 1_000_000) throw new IllegalArgumentException("Invalid biome registry ID");
        return id;
    }

    void writeBiomes(final FriendlyByteBuf buffer) {
        BiomeWriter.write(buffer, this, biomeIds, packed);
    }

    static void validate(final Quad quad) {
        if (quad.stateId() <= 0 || quad.direction() < 0 || quad.direction() > 5
                || quad.x() < 0 || quad.x() > 16 || quad.y() < 0 || quad.y() > 16
                || quad.z() < 0 || quad.z() > 16 || quad.width() < 1 || quad.width() > 16
                || quad.height() < 1 || quad.height() > 16 || quad.light() < 0 || quad.light() > 255
                || quad.biomeId() < 0 || quad.biomeId() > 1_000_000
                || quad.ambientOcclusion() < 0 || quad.ambientOcclusion() > 255) {
            throw new IllegalArgumentException("Invalid mesh quad");
        }
        final int axis = quad.direction() / 2;
        final int plane = axis == 0 ? quad.x() : axis == 1 ? quad.y() : quad.z();
        final int u = axis == 0 ? quad.y() : axis == 1 ? quad.z() : quad.x();
        final int v = axis == 0 ? quad.z() : axis == 1 ? quad.x() : quad.y();
        if (plane < (quad.direction() & 1) || plane > 15 + (quad.direction() & 1)
                || u + quad.width() > 16 || v + quad.height() > 16) {
            throw new IllegalArgumentException("Mesh quad exceeds its section");
        }
    }

    static void validate(final ModelBlock model) {
        if (model.position() < 0 || model.position() > 4095 || model.stateId() <= 0
                || model.light() < 0 || model.light() > 255 || model.biomeId() < 0
                || model.biomeId() > 1_000_000 || model.fluidFaces() < 0
                || model.fluidFaces() > 63 || model.fluidLight() < 0 || model.fluidLight() > 255
                || model.fluidFaces() == 0 && (model.fluidLight() != model.light() || model.fluidHeights() != 0)
                || (model.faceAo() >>> 48) != 0) {
            throw new IllegalArgumentException("Invalid model descriptor");
        }
    }

    @Override
    public @NonNull Type<MeshPayload> type() {
        return TYPE;
    }

    public record Quad(int stateId, int direction, int x, int y, int z, int width, int height,
                       int light, int biomeId, int cornerLights, int ambientOcclusion) {
    }

    public record ModelBlock(int position, int stateId, int light, int biomeId, int fluidFaces,
                             int fluidHeights, long faceAo, int fluidLight) {
        public ModelBlock(final int position, final int stateId, final int light, final int biomeId, final int fluidFaces, final int fluidHeights) {
            this(position, stateId, light, biomeId, fluidFaces, fluidHeights, 0L, light);
        }
    }

    static final class DecodedFaces extends AbstractList<Quad> implements RandomAccess {
        private final Quad[] faces;
        private final int area;

        DecodedFaces(final Quad[] faces, final int area) {
            this.faces = faces;
            this.area = area;
        }

        @Override public Quad get(final int index) { return faces[index]; }
        @Override public int size() { return faces.length; }
    }

    public int faceArea() {
        if (quads instanceof final DecodedFaces decoded) return decoded.area;
        int sum = 0;
        for (final Quad q : quads) sum += q.width() * q.height();
        return sum;
    }

    static int stateBits(final int size) {
        if (size < 2 || size > 16) return 0;
        return size == 2 ? 1 : size <= 4 ? 2 : 4;
    }

    public int copyFaces(final Quad[] target, final int offset) {
        final int length = quads.size();
        Objects.checkFromIndexSize(offset, length, target.length);
        if (quads instanceof final DecodedFaces decoded) {
            System.arraycopy(decoded.faces, 0, target, offset, length);
        } else {
            int cursor = offset;
            for (final Quad q : quads) target[cursor++] = q;
        }
        return offset + length;
    }
}
