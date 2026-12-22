package me.lilyorb.meshy.server;

import me.lilyorb.meshy.mesh.FluidSamples;
import me.lilyorb.meshy.mesh.GreedyMesher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import static me.lilyorb.meshy.server.ChunkSnapshot.*;

final class SnapshotNeighbors {
    private SnapshotNeighbors() {}

    static LevelChunk neighborAt(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos) {
        final int index = SnapshotNeighborhood.index(origin.x, origin.z, pos.getX(), pos.getZ());
        return index < 0 ? null : neighborhood[index];
    }

    static boolean modelOccluder(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos) {
        final LevelChunk chunk = neighborAt(neighborhood, origin, pos);
        if (chunk == null) return false;
        final BlockState state = chunk.getBlockState(pos);
        return state.isSolidRender(chunk, pos) || state.is(BlockTags.LEAVES);
    }

    static void captureFaceLight(final ServerLevel level, final ChunkPos chunk,
                                         final int sectionY, final int[] halo, final short[] lightHalo,
                                         final int[] cell, final BlockPos.MutableBlockPos position,
                                         final boolean hasWest, final boolean hasEast,
                                         final boolean hasNorth, final boolean hasSouth,
                                         final int x, final int y, final int z, final int direction) {
        final Direction side = DIRECTIONS[direction];
        final int axis = direction / 2;
        final int u = (axis + 1) % 3;
        final int v = (axis + 2) % 3;
        cell[0] = x + side.getStepX();
        cell[1] = y + side.getStepY();
        cell[2] = z + side.getStepZ();
        final int baseU = cell[u];
        final int baseV = cell[v];
        for (int du = -1; du <= 1; du++) for (int dv = -1; dv <= 1; dv++) {
            cell[u] = baseU + du;
            cell[v] = baseV + dv;
            final int index = GreedyMesher.index(cell[0], cell[1], cell[2]);
            if (lightHalo[index] != -1) continue;
            if (halo[index] != 0 || cell[0] < 0 && !hasWest || cell[0] > 15 && !hasEast
                    || cell[2] < 0 && !hasNorth || cell[2] > 15 && !hasSouth
                    || (cell[0] < 0 || cell[0] > 15) && (cell[2] < 0 || cell[2] > 15)) continue;
            position.set(chunk.x * 16 + cell[0], sectionY * 16 + cell[1], chunk.z * 16 + cell[2]);
            lightHalo[index] = (short) light(level, position);
        }
    }

    static int fluidFaces(final LevelChunk center, final LevelChunk west, final LevelChunk east,
                                  final LevelChunk north, final LevelChunk south,
                                  final BlockPos pos, final BlockState state, final BlockPos.MutableBlockPos adjacent) {
        final var fluid = state.getFluidState();
        if (fluid.isEmpty()) return 0;
        int visible = 0;
        for (int direction = 0; direction < 6; direction++) {
            final Direction side = DIRECTIONS[direction];
            adjacent.set(pos.getX() + side.getStepX(), pos.getY() + side.getStepY(), pos.getZ() + side.getStepZ());
            final LevelChunk chunk = side == Direction.WEST && (pos.getX() & 15) == 0 ? west
                    : side == Direction.EAST && (pos.getX() & 15) == 15 ? east
                    : side == Direction.NORTH && (pos.getZ() & 15) == 0 ? north
                    : side == Direction.SOUTH && (pos.getZ() & 15) == 15 ? south : center;
            if (chunk == null) continue;
            final BlockState neighbor = chunk.getBlockState(adjacent);
            if (fluid.getType().isSame(neighbor.getFluidState().getType())) continue;
            if (side != Direction.UP && neighbor.isSolidRender(chunk, adjacent)) continue;
            visible |= 1 << direction;
        }
        return visible;
    }

    static int fluidHeights(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos,
                            final FluidState fluid, final BlockPos.MutableBlockPos scratch) {
        final float center = fluidSample(neighborhood, origin, scratch.set(pos), fluid);
        if (center >= 1) return -1;
        final float west = fluidSample(neighborhood, origin, scratch.setWithOffset(pos, -1, 0, 0), fluid);
        final float east = fluidSample(neighborhood, origin, scratch.setWithOffset(pos, 1, 0, 0), fluid);
        final float north = fluidSample(neighborhood, origin, scratch.setWithOffset(pos, 0, 0, -1), fluid);
        final float south = fluidSample(neighborhood, origin, scratch.setWithOffset(pos, 0, 0, 1), fluid);
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            final int dx = corner < 2 ? -1 : 1;
            final int dz = corner == 0 || corner == 3 ? -1 : 1;
            final float a = dx < 0 ? west : east;
            final float b = dz < 0 ? north : south;
            final float diagonal = FluidSamples.usesDiagonal(a,b) && a < 1 && b < 1
                    ? fluidSample(neighborhood, origin, scratch.setWithOffset(pos, dx, 0, dz), fluid) : -1;
            packed |= FluidSamples.encode(FluidSamples.height(center,a,b,diagonal)) << (corner * 8);
        }
        return packed;
    }

    private static float fluidSample(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos.MutableBlockPos pos, final FluidState fluid) {
        final LevelChunk chunk = neighborAt(neighborhood, origin, pos);
        if (chunk == null) return fluid.getOwnHeight();
        final BlockState state = chunk.getBlockState(pos);
        final FluidState sample = state.getFluidState();
        if (fluid.getType().isSame(sample.getType())) {
            return fluid.getType().isSame(chunk.getBlockState(pos.move(Direction.UP)).getFluidState().getType())
                    ? 1 : sample.getOwnHeight();
        }
        return state.isSolid() ? -1 : 0;
    }
}
