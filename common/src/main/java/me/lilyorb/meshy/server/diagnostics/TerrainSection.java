package me.lilyorb.meshy.server.diagnostics;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.ArrayList;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;

final class TerrainSection {
    private TerrainSection() { }

    static void write(final DataOutput out, final SectionSnapshot section) throws IOException {
        final boolean solid = section.halo().length != 0;
        if (solid && (section.halo().length != GreedyMesher.INPUT_SIZE || section.faceProperties() != null
                || section.lightHalo().length != GreedyMesher.INPUT_SIZE)
                || section.fallback() != null && (!solid || section.fallback().length != 4096)
                || section.biomeIds().length != 1 && section.biomeIds().length != 4096
                || section.models().size() > 4096) throw new IOException("Invalid terrain snapshot");
        out.writeByte((solid ? 1 : 0) | (section.biomeIds().length == 1 ? 2 : 0)
                | (section.fallback() == null ? 0 : 4));
        for (final int biome : section.biomeIds()) out.writeInt(biome);
        for (final int state : section.halo()) out.writeInt(state);
        for (final short light : section.lightHalo()) out.writeShort(light);
        if (section.fallback() != null) out.write(section.fallback());
        out.writeShort(section.models().size());
        for (final ModelBlock model : section.models()) {
            out.writeShort(model.position());
            out.writeInt(model.stateId());
            out.writeByte(model.light());
            out.writeInt(model.biomeId());
            out.writeByte(model.fluidFaces());
            out.writeInt(model.fluidHeights());
            out.writeLong(model.faceAo());
            out.writeByte(model.fluidLight());
        }
    }

    static int checked(final int value, final int min, final int max) throws IOException {
        if (value < min || value > max) throw new IOException("Invalid capture field " + value);
        return value;
    }

    static SectionSnapshot read(final DataInput in) throws IOException {
        final int flags = checked(in.readUnsignedByte(), 0, 7);
        if ((flags & 5) == 4) throw new IOException("Fallback without light");
        final int[] biomes = new int[(flags & 2) == 0 ? 4096 : 1];
        for (int i = 0; i < biomes.length; i++) biomes[i] = checked(in.readInt(), 0, 1_000_000);
        final int[] halo = new int[(flags & 1) == 0 ? 0 : GreedyMesher.INPUT_SIZE];
        for (int i = 0; i < halo.length; i++) halo[i] = checked(in.readInt(), 0, Integer.MAX_VALUE);
        final short[] lights = new short[halo.length];
        for (int i = 0; i < lights.length; i++) lights[i] = (short) checked(in.readShort(), -1, 255);
        final byte[] fallback = (flags & 4) == 0 ? null : new byte[4096];
        if (fallback != null) in.readFully(fallback);
        final int count = checked(in.readUnsignedShort(), 0, 4096);
        final var models = new ArrayList<ModelBlock>(count);
        for (int i = 0; i < count; i++) {
            final var model = new ModelBlock(checked(in.readUnsignedShort(), 0, 4095),
                    checked(in.readInt(), 1, Integer.MAX_VALUE), in.readUnsignedByte(),
                    checked(in.readInt(), 0, 1_000_000), checked(in.readUnsignedByte(), 0, 63),
                    in.readInt(), in.readLong(), in.readUnsignedByte());
            if (model.faceAo() >>> 48 != 0 || model.fluidFaces() == 0
                    && (model.fluidLight() != model.light() || model.fluidHeights() != 0)) {
                throw new IOException("Invalid captured model");
            }
            models.add(model);
        }
        return halo.length == 0 ? SectionSnapshot.noFaces(biomes, models)
                : SectionSnapshot.captured(halo, lights, biomes, models, fallback);
    }
}
