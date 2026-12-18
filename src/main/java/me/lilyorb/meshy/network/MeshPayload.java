package me.lilyorb.meshy.network;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshPayload(int chunkX, int chunkZ, int sectionY, long revision, int part, boolean last,
                          List<Quad> quads, List<ModelBlock> models) implements CustomPacketPayload {
    public static final Type<MeshPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "chunk_mesh"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshPayload> CODEC =
            StreamCodec.of((buffer, payload) -> payload.write(buffer), MeshPayload::read);
    public static final int MAX_QUADS = 4096;

    private static MeshPayload read(final RegistryFriendlyByteBuf buffer) {
        final int chunkX = buffer.readVarInt();
        final int chunkZ = buffer.readVarInt();
        final int sectionY = buffer.readVarInt();
        final long revision = buffer.readVarLong();
        final int part = buffer.readVarInt();
        if (revision < 0 || part < 0 || part > 64) {
            throw new IllegalArgumentException("Invalid mesh revision or part");
        }
        final boolean last = buffer.readBoolean();
        final int paletteSize = buffer.readVarInt();
        if (paletteSize < 0 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid mesh palette size: " + paletteSize);
        }
        final int[] palette = new int[paletteSize];
        for (int index = 0; index < paletteSize; index++) {
            palette[index] = buffer.readVarInt();
        }
        final int count = buffer.readVarInt();
        if (count < 0 || count > MAX_QUADS) {
            throw new IllegalArgumentException("Invalid mesh quad count: " + count);
        }
        final List<Quad> quads = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            final int state = buffer.readVarInt();
            if (state < 0 || state >= paletteSize) {
                throw new IllegalArgumentException("Invalid mesh state index: " + state);
            }
            final int geometry = buffer.readVarInt();
            final Quad quad = new Quad(palette[state], geometry & 7, (geometry >>> 3) & 31,
                    (geometry >>> 8) & 31, (geometry >>> 13) & 31,
                    ((geometry >>> 18) & 15) + 1, ((geometry >>> 22) & 15) + 1, 0, 0, 0, 0);
            validate(quad);
            final int light = buffer.readUnsignedByte();
            final int biome = buffer.readVarInt();
            final int flags = buffer.readUnsignedByte();
            if ((flags & ~3) != 0) throw new IllegalArgumentException("Invalid mesh lighting flags");
            final Quad sampled = new Quad(quad.stateId(), quad.direction(), quad.x(), quad.y(), quad.z(),
                    quad.width(), quad.height(), light, biome,
                    (flags & 1) == 0 ? light * 0x01010101 : buffer.readInt(),
                    (flags & 2) == 0 ? 0 : buffer.readUnsignedByte());
            validate(sampled);
            quads.add(sampled);
        }
        final int modelCount = buffer.readVarInt();
        if (modelCount < 0 || modelCount > 4096) {
            throw new IllegalArgumentException("Invalid model descriptor count");
        }
        final List<ModelBlock> models = new ArrayList<>(modelCount);
        for (int index = 0; index < modelCount; index++) {
            final int state = buffer.readVarInt();
            final int position = buffer.readShort() & 0xffff;
            if (state < 0 || state >= paletteSize || position > 4095) {
                throw new IllegalArgumentException("Invalid model descriptor");
            }
            final int light = buffer.readUnsignedByte();
            final int biome = buffer.readVarInt();
            final int fluidFaces = buffer.readUnsignedByte();
            final ModelBlock model = new ModelBlock(position, palette[state], light, biome, fluidFaces,
                    fluidFaces == 0 ? 0 : buffer.readInt());
            validate(model);
            models.add(model);
        }
        return new MeshPayload(chunkX, chunkZ, sectionY, revision, part, last,
                List.copyOf(quads), List.copyOf(models));
    }

    private void write(final RegistryFriendlyByteBuf buffer) {
        buffer.writeVarInt(this.chunkX);
        buffer.writeVarInt(this.chunkZ);
        buffer.writeVarInt(this.sectionY);
        buffer.writeVarLong(this.revision);
        buffer.writeVarInt(this.part);
        buffer.writeBoolean(this.last);
        final Map<Integer, Integer> palette = new HashMap<>();
        for (final Quad quad : this.quads) {
            palette.computeIfAbsent(quad.stateId(), ignored -> palette.size());
        }
        for (final ModelBlock model : this.models) {
            palette.computeIfAbsent(model.stateId(), ignored -> palette.size());
        }
        buffer.writeVarInt(palette.size());
        final int[] states = new int[palette.size()];
        palette.forEach((state, index) -> states[index] = state);
        for (final int state : states) {
            buffer.writeVarInt(state);
        }
        buffer.writeVarInt(this.quads.size());
        for (final Quad quad : this.quads) {
            validate(quad);
            buffer.writeVarInt(palette.get(quad.stateId()));
            buffer.writeVarInt(quad.direction() | quad.x() << 3 | quad.y() << 8 | quad.z() << 13
                    | (quad.width() - 1) << 18 | (quad.height() - 1) << 22);
            buffer.writeByte(quad.light());
            buffer.writeVarInt(quad.biomeId());
            final boolean variedLight = quad.cornerLights() != quad.light() * 0x01010101;
            buffer.writeByte((variedLight ? 1 : 0) | (quad.ambientOcclusion() != 0 ? 2 : 0));
            if (variedLight) buffer.writeInt(quad.cornerLights());
            if (quad.ambientOcclusion() != 0) buffer.writeByte(quad.ambientOcclusion());
        }
        buffer.writeVarInt(this.models.size());
        for (final ModelBlock model : this.models) {
            validate(model);
            buffer.writeVarInt(palette.get(model.stateId()));
            buffer.writeShort(model.position());
            buffer.writeByte(model.light());
            buffer.writeVarInt(model.biomeId());
            buffer.writeByte(model.fluidFaces());
            if (model.fluidFaces() != 0) buffer.writeInt(model.fluidHeights());
        }
    }

    private static void validate(final Quad quad) {
        if (quad.stateId() <= 0 || quad.direction() < 0 || quad.direction() > 5
                || quad.x() < 0 || quad.x() > 16 || quad.y() < 0 || quad.y() > 16
                || quad.z() < 0 || quad.z() > 16 || quad.width() < 1 || quad.width() > 16
                || quad.height() < 1 || quad.height() > 16 || quad.light() < 0 || quad.light() > 255
                || quad.biomeId() < 0 || quad.biomeId() > 1_000_000
                || quad.ambientOcclusion() < 0 || quad.ambientOcclusion() > 255) {
            throw new IllegalArgumentException("Invalid mesh quad");
        }
        final int axis = quad.direction() / 2;
        final int[] coordinates = {quad.x(), quad.y(), quad.z()};
        if (coordinates[(axis + 1) % 3] + quad.width() > 16
                || coordinates[(axis + 2) % 3] + quad.height() > 16) {
            throw new IllegalArgumentException("Mesh quad exceeds its section");
        }
    }

    private static void validate(final ModelBlock model) {
        if (model.position() < 0 || model.position() > 4095 || model.stateId() <= 0
                || model.light() < 0 || model.light() > 255 || model.biomeId() < 0
                || model.biomeId() > 1_000_000 || model.fluidFaces() < 0
                || model.fluidFaces() > 63) {
            throw new IllegalArgumentException("Invalid model descriptor");
        }
    }

    @Override
    public @NonNull Type<MeshPayload> type() {
        return TYPE;
    }

    // -X, +X, -Y, +Y, -Z, +Z and width and height follow cyclic axes
    public record Quad(int stateId, int direction, int x, int y, int z, int width, int height,
                       int light, int biomeId, int cornerLights, int ambientOcclusion) {
    }

    public record ModelBlock(int position, int stateId, int light, int biomeId, int fluidFaces,
                             int fluidHeights) {
    }

}
