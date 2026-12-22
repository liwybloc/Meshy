package me.lilyorb.meshy.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import me.lilyorb.meshy.mesh.FluidSamples;
import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.SectionSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import static me.lilyorb.meshy.server.SnapshotNeighbors.*;

final class ChunkSnapshot {
    private ChunkSnapshot() {}

    public static SectionSnapshot[] snapshot(final ServerLevel level, final LevelChunk chunk) {
        final LevelChunkSection[] sections = chunk.getSections();
        final SectionSnapshot[] snapshots = new SectionSnapshot[sections.length];
        final ChunkPos pos = chunk.getPos();

        final LevelChunk[] neighborhood = new LevelChunk[9];
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            neighborhood[(dz + 1) * 3 + dx + 1] = dx == 0 && dz == 0 ? chunk
                    : level.getChunkSource().getChunkNow(pos.x + dx, pos.z + dz);
        }
        final LevelChunk west = neighborhood[3], east = neighborhood[5];
        final LevelChunk north = neighborhood[1], south = neighborhood[7];
        final var biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        final int[] lightCell = new int[3];
        final BlockPos.MutableBlockPos lightPosition = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos modelPosition = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos aoPosition = new BlockPos.MutableBlockPos();
        final ModelAo ao = new ModelAo();
        final LastMaterial<BlockState> materials = new LastMaterial<>(ChunkSnapshot::material);
        final BlockPos.MutableBlockPos fluidPosition = new BlockPos.MutableBlockPos();
        final int minSectionY = chunk.getMinSection();
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final LevelChunkSection section = sections[sectionIndex];
            final int firstBiome = biomeRegistry.getId(section.getNoiseBiome(0, 0, 0).value());
            int[] biomeIds = new int[] {firstBiome};
            if (sectionIndex > 0) {
                final int[] prior = snapshots[sectionIndex - 1].biomeIds();
                if (prior.length == 1 && prior[0] == firstBiome) biomeIds = prior;
            }

            if (section.getBiomes().maybeHas(biome -> biome != section.getNoiseBiome(0, 0, 0))) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            final int id = biomeRegistry.getId(section.getNoiseBiome(x >> 2, y >> 2, z >> 2).value());
                            if (biomeIds.length == 1 && id != biomeIds[0]) {
                                final int first = biomeIds[0];
                                biomeIds = new int[4096];
                                Arrays.fill(biomeIds, 0, biomeIndex(x, y, z), first);
                            }
                            if (biomeIds.length != 1) biomeIds[biomeIndex(x, y, z)] = id;
                        }
                    }
                }
            }

            if (sectionIndex > 0 && Arrays.equals(snapshots[sectionIndex - 1].biomeIds(), biomeIds))
                biomeIds = snapshots[sectionIndex - 1].biomeIds();
            if (section.hasOnlyAir()) {
                snapshots[sectionIndex] = SectionSnapshot.air(biomeIds);
                continue;
            }
            int[] halo = null;
            boolean exposed = false;
            byte[] fallback = null;
            final List<MeshPayload.ModelBlock> models = new ArrayList<>();
            {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    final BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;
                    final int id = materials.get(state);
                    if (id > 0) {
                        if (halo == null) halo = new int[GreedyMesher.INPUT_SIZE];
                        halo[GreedyMesher.index(x, y, z)] = id;
                    } else {
                        final BlockPos worldPos = modelPosition.set(pos.x * 16 + x,
                                (minSectionY + sectionIndex) * 16 + y, pos.z * 16 + z);
                        final int faces = fluidFaces(chunk, west, east, north, south, worldPos, state, fluidPosition);
                        if (faces == 0 && state.getRenderShape() == RenderShape.INVISIBLE
                                && x > 0 && x < 15 && z > 0 && z < 15) continue;
                        final int blockLight = light(level, worldPos);
                        models.add(new MeshPayload.ModelBlock(y << 8 | z << 4 | x, Block.getId(state),
                                blockLight, SectionBiomes.get(biomeIds, x, y, z), faces,
                                faces == 0 ? 0 : fluidHeights(neighborhood, pos, worldPos, state.getFluidState(), fluidPosition),
                                ao.sample((dx, dy, dz) -> modelOccluder(neighborhood, pos, aoPosition.set(worldPos.getX() + dx, worldPos.getY() + dy, worldPos.getZ() + dz))), faces == 0 ? blockLight
                                        : FluidSamples.maxLight(blockLight, light(level, fluidPosition.setWithOffset(worldPos, 0, 1, 0)))));
                    }
                }
            }
            if (halo == null) {
                snapshots[sectionIndex] = SectionSnapshot.noFaces(biomeIds, models);
                continue;
            }
            final short[] lightHalo = new short[GreedyMesher.INPUT_SIZE];
            Arrays.fill(lightHalo, (short) -1);
            copyHorizontalHalo(halo, west, sectionIndex, -1, 0, materials);
            copyHorizontalHalo(halo, east, sectionIndex, 16, 0, materials);
            copyHorizontalHalo(halo, north, sectionIndex, -1, 2, materials);
            copyHorizontalHalo(halo, south, sectionIndex, 16, 2, materials);
            copyVerticalHalo(halo, sections, sectionIndex - 1, -1, materials);
            copyVerticalHalo(halo, sections, sectionIndex + 1, 16, materials);
            {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    if (halo[GreedyMesher.index(x, y, z)] == 0) continue;
                    final int cell = y << 8 | z << 4 | x;
                    for (int direction = 0; direction < 6; direction++) {
                        final Direction side = DIRECTIONS[direction];
                        if (halo[GreedyMesher.index(x + side.getStepX(), y + side.getStepY(),
                                z + side.getStepZ())] != 0) continue;
                        captureFaceLight(level, pos, minSectionY + sectionIndex,
                                halo, lightHalo, lightCell, lightPosition,
                                west != null, east != null, north != null, south != null,
                                x, y, z, direction);
                        final int outsideLight = lightHalo[GreedyMesher.index(
                                x + side.getStepX(), y + side.getStepY(), z + side.getStepZ())];
                        exposed = true;
                        if (outsideLight >= 0) continue;
                        if (fallback == null) fallback = new byte[4096];
                        fallback[cell] = (byte) light(level, lightPosition.set(pos.x * 16 + x,
                                (minSectionY + sectionIndex) * 16 + y + 1, pos.z * 16 + z));
                    }
                }
            }
            snapshots[sectionIndex] = !exposed
                    ? SectionSnapshot.noFaces(biomeIds, models)
                    : SectionSnapshot.captured(halo, lightHalo, biomeIds, models, fallback);
        }
        return snapshots;
    }

    private static int material(final BlockState state) {
        return state.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO) && !state.hasBlockEntity() ? Block.getId(state) : 0;
    }

    static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};

    static int light(final ServerLevel level, final BlockPos pos) {
        return level.getBrightness(LightLayer.SKY, pos) << 4 | level.getBrightness(LightLayer.BLOCK, pos);
    }

    private static void copyHorizontalHalo(final int[] halo, final LevelChunk neighbor,
                                           final int sectionIndex, final int edge, final int axis,
                                           final LastMaterial<BlockState> materials) {
        if (neighbor == null || sectionIndex >= neighbor.getSections().length) return;
        final LevelChunkSection section = neighbor.getSections()[sectionIndex];
        if (section.hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int y = 0; y < 16; y++) for (int u = 0; u < 16; u++) {
            final BlockState state = axis == 0 ? section.getBlockState(source, y, u)
                    : section.getBlockState(u, y, source);
            halo[axis == 0 ? GreedyMesher.index(edge, y, u) : GreedyMesher.index(u, y, edge)] = materials.get(state);
        }
    }

    private static void copyVerticalHalo(final int[] halo, final LevelChunkSection[] sections,
                                         final int sectionIndex, final int edge, final LastMaterial<BlockState> materials) {
        if (sectionIndex < 0 || sectionIndex >= sections.length || sections[sectionIndex].hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            halo[GreedyMesher.index(x, edge, z)] = materials.get(sections[sectionIndex].getBlockState(x, source, z));
        }
    }

    private static int biomeIndex(final int x, final int y, final int z) {
        return SectionBiomes.index(x, y, z);
    }
}
