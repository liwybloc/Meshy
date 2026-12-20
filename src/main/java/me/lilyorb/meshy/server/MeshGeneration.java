package me.lilyorb.meshy.server;

import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.mesh.PackedQuads;
import me.lilyorb.meshy.mesh.PackedModels;
import me.lilyorb.meshy.mesh.PackedBiomes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import me.lilyorb.meshy.mesh.GreedyMesher;
import me.lilyorb.meshy.mesh.FluidSamples;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshDigest;
import me.lilyorb.meshy.network.MeshPayload;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;

public final class MeshGeneration {
    private MeshGeneration() { }

    public static SectionSnapshot[] snapshot(final ServerLevel level, final LevelChunk chunk) {
        final LevelChunkSection[] sections = chunk.getSections();
        final SectionSnapshot[] snapshots = new SectionSnapshot[sections.length];
        final ChunkPos pos = chunk.getPos();
        
        final LevelChunk[] neighborhood = new LevelChunk[9];
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            neighborhood[(dz + 1) * 3 + dx + 1] = dx == 0 && dz == 0 ? chunk
                    : level.getChunkSource().getChunkNow(pos.x() + dx, pos.z() + dz);
        }
        final LevelChunk west = neighborhood[3], east = neighborhood[5];
        final LevelChunk north = neighborhood[1], south = neighborhood[7];
        final var biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        final int[] lightCell = new int[3];
        final BlockPos.MutableBlockPos lightPosition = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos modelPosition = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos aoPosition = new BlockPos.MutableBlockPos();
        final ModelAo ao = new ModelAo();
        final LastMaterial<BlockState> materials = new LastMaterial<>(MeshGeneration::material);
        final BlockPos.MutableBlockPos fluidPosition = new BlockPos.MutableBlockPos();
        final int minSectionY = chunk.getMinSectionY();
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final LevelChunkSection section = sections[sectionIndex];
            final int firstBiome = biomeRegistry.getId(section.getBiome(0, 0, 0).value());
            int[] biomeIds = new int[] {firstBiome};
            if (sectionIndex > 0) {
                final int[] prior = snapshots[sectionIndex - 1].biomeIds();
                if (prior.length == 1 && prior[0] == firstBiome) biomeIds = prior;
            }

            if (section.getBiomes().bitsPerEntry() != 0) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            final int id = biomeRegistry.getId(section.getBiome(x, y, z).value());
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
                        final BlockPos worldPos = modelPosition.set(pos.x() * 16 + x,
                                (minSectionY + sectionIndex) * 16 + y, pos.z() * 16 + z);
                        final int faces = fluidFaces(chunk, west, east, north, south, worldPos, state, fluidPosition);
                        if (faces == 0 && state.getRenderShape() == RenderShape.INVISIBLE
                                && x > 0 && x < 15 && z > 0 && z < 15) continue;
                        final int blockLight = light(level, worldPos);
                        models.add(new MeshPayload.ModelBlock(y << 8 | z << 4 | x, Block.getId(state),
                                blockLight, SectionBiomes.get(biomeIds, x, y, z), faces,
                                faces == 0 ? 0 : fluidHeights(neighborhood, pos, worldPos, state.getFluidState()),
                                ao.sample((dx, dy, dz) -> modelOccluder(neighborhood, pos, aoPosition.set(worldPos.getX() + dx, worldPos.getY() + dy, worldPos.getZ() + dz))), faces == 0 ? blockLight
                                        : FluidSamples.maxLight(blockLight, light(level, worldPos.above()))));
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
                        fallback[cell] = (byte) light(level, lightPosition.set(pos.x() * 16 + x,
                                (minSectionY + sectionIndex) * 16 + y + 1, pos.z() * 16 + z));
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
        return state.isSolidRender() && !state.hasBlockEntity() ? Block.getId(state) : 0;
    }

    private static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};

    private static int light(final ServerLevel level, final BlockPos pos) {
        return level.getBrightness(LightLayer.SKY, pos) << 4 | level.getBrightness(LightLayer.BLOCK, pos);
    }

    private static LevelChunk neighborAt(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos) {
        final int index = SnapshotNeighborhood.index(origin.x(), origin.z(), pos.getX(), pos.getZ());
        return index < 0 ? null : neighborhood[index];
    }

    private static boolean modelOccluder(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos) {
        final LevelChunk chunk = neighborAt(neighborhood, origin, pos);
        if (chunk == null) return false;
        final BlockState state = chunk.getBlockState(pos);
        return state.isSolidRender() || state.is(BlockTags.LEAVES);
    }

    private static void captureFaceLight(final ServerLevel level, final ChunkPos chunk,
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
            position.set(chunk.x() * 16 + cell[0], sectionY * 16 + cell[1], chunk.z() * 16 + cell[2]);
            lightHalo[index] = (short) light(level, position);
        }
    }

    private static int fluidFaces(final LevelChunk center, final LevelChunk west, final LevelChunk east,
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
            if (chunk != null && chunk.getBlockState(adjacent).getFluidState().getType()
                    != fluid.getType()) visible |= 1 << direction;
        }
        return visible;
    }

    private static int fluidHeights(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos, final FluidState fluid) {
        final float center = fluidSample(neighborhood,origin,pos,fluid);
        if (center >= 1) return -1;
        final float west = fluidSample(neighborhood,origin,pos.offset(-1,0,0),fluid);
        final float east = fluidSample(neighborhood,origin,pos.offset(1,0,0),fluid);
        final float north = fluidSample(neighborhood,origin,pos.offset(0,0,-1),fluid);
        final float south = fluidSample(neighborhood,origin,pos.offset(0,0,1),fluid);
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            final int dx = corner < 2 ? -1 : 1;
            final int dz = corner == 0 || corner == 3 ? -1 : 1;
            final float a = dx < 0 ? west : east;
            final float b = dz < 0 ? north : south;
            final float diagonal = FluidSamples.usesDiagonal(a,b) && a < 1 && b < 1
                    ? fluidSample(neighborhood,origin,pos.offset(dx,0,dz),fluid) : -1;
            packed |= FluidSamples.encode(FluidSamples.height(center,a,b,diagonal)) << (corner * 8);
        }
        return packed;
    }

    private static float fluidSample(final LevelChunk[] neighborhood, final ChunkPos origin, final BlockPos pos, final FluidState fluid) {
        final LevelChunk chunk = neighborAt(neighborhood, origin, pos);
        if (chunk == null) return fluid.getOwnHeight();
        final BlockState state = chunk.getBlockState(pos);
        final FluidState sample = state.getFluidState();
        if (sample.getType() == fluid.getType()) {
            return chunk.getBlockState(pos.above()).getFluidState().getType() == fluid.getType()
                    ? 1 : sample.getOwnHeight();
        }
        return state.isSolid() ? -1 : 0;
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

    private static List<MeshPayload.Quad> faces(final SectionSnapshot snapshot, final LightingScratch scratch,
                                                final int expected) {
        final List<MeshPayload.Quad> output = expected == 0 ? new ArrayList<>() : new ArrayList<>(expected);
        if (snapshot.halo().length != 0) GreedyMesher.emit(snapshot.halo(), snapshot::property, quad -> {
            if (expected != 0 && output.size() >= expected) throw new IllegalArgumentException("Surface exceeds budget");
            appendLitQuads(snapshot, quad, output, scratch);
        });
        return output;
    }

    private static final class LightingScratch {
        private int[] lights;
        private int[] ao;
        private boolean[] used;

        private void prepare(final int cells) {
            if (lights != null) {
                Arrays.fill(used, 0, cells, false);
                return;
            }
            lights = new int[256];
            ao = new int[256];
            used = new boolean[256];
        }
    }

    private static void appendLitQuads(final SectionSnapshot snapshot, final GreedyMesher.Quad quad,
                                       final List<MeshPayload.Quad> output, final LightingScratch scratch) {
        final int width = quad.width(), height = quad.height();
        if (width == 1 && height == 1) {
            output.add(new MeshPayload.Quad(quad.material(), quad.direction(), quad.x(), quad.y(), quad.z(),
                    1, 1, quad.property() & 255, quad.property() >>> 8,
                    cornerLights(snapshot, quad, 0, 0), cornerAo(snapshot, quad, 0, 0)));
            return;
        }
        scratch.prepare(width * height);
        final int[] lights = scratch.lights;
        final int[] ao = scratch.ao;
        final boolean[] used = scratch.used;
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            lights[i] = cornerLights(snapshot, quad, col, row);
            ao[i] = cornerAo(snapshot, quad, col, row);
        }
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            if (used[i]) continue;
            int w = 1, h = 1;
            
            
            if (lights[i] == (lights[i] & 255) * 0x01010101
                    && ao[i] == (ao[i] & 3) * 0x55) {
                while (col + w < width && sameLighting(i, i + w, lights, ao, used)) w++;
                outer: while (row + h < height) {
                    for (int dx = 0; dx < w; dx++) {
                        if (!sameLighting(i, (row + h) * width + col + dx, lights, ao, used)) break outer;
                    }
                    h++;
                }
            }
            final int axis = quad.direction() / 2;
            final int x = quad.x() + (axis == 0 ? 0 : axis == 1 ? row : col);
            final int y = quad.y() + (axis == 1 ? 0 : axis == 2 ? row : col);
            final int z = quad.z() + (axis == 2 ? 0 : axis == 0 ? row : col);
            output.add(new MeshPayload.Quad(quad.material(), quad.direction(), x, y, z,
                    w, h, quad.property() & 255, quad.property() >>> 8, lights[i], ao[i]));
            for (int dy = 0; dy < h; dy++) for (int dx = 0; dx < w; dx++) {
                used[(row + dy) * width + col + dx] = true;
            }
        }
    }

    private static boolean sameLighting(final int a, final int b, final int[] lights,
                                        final int[] ao, final boolean[] used) {
        return !used[b] && lights[a] == lights[b] && ao[a] == ao[b];
    }

    private static final int[] STRIDE = {1, GreedyMesher.EXTENT * GreedyMesher.EXTENT, GreedyMesher.EXTENT};

    private static int coord(final GreedyMesher.Quad q, final int axis) {
        return axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
    }

    private static int outside(final GreedyMesher.Quad q) {
        return GreedyMesher.index(q.x(), q.y(), q.z())
                - ((q.direction() & 1) == 0 ? STRIDE[q.direction() / 2] : 0);
    }

    
    private static int cornerLights(final SectionSnapshot snapshot, final GreedyMesher.Quad q,
                                    final int col, final int row) {
        final int axis = q.direction() / 2, u = (axis + 1) % 3, v = (axis + 2) % 3;
        final int center = outside(q) + col * STRIDE[u] + row * STRIDE[v], face = q.property() & 255;
        int packed = 0;
        for (int c = 0; c < 4; c++) {
            final int du = c >= 2 ? 1 : -1;
            final int dv = c == 1 || c == 2 ? 1 : -1;
            int light = face;
            if ((coord(q, u) + col + du & ~15) == 0 && (coord(q, v) + row + dv & ~15) == 0) {
                int sky = 0, block = 0, count = 0;
                for (int j = 0; j < 4; j++) {
                    final int i = center + (j & 1) * du * STRIDE[u] + (j >>> 1) * dv * STRIDE[v];
                    final int sample = snapshot.lightHalo()[i];
                    if (snapshot.halo()[i] != 0 || sample < 0) continue;
                    sky += sample >>> 4 & 15;
                    block += sample & 15;
                    count++;
                }
                if (count > 0) {
                    light = Math.max((face >>> 4) - 2, Math.round((float) sky / count)) << 4
                            | Math.max((face & 15) - 2, Math.round((float) block / count));
                }
            }
            packed |= light << (c * 8);
        }
        return packed;
    }

    private static int cornerAo(final SectionSnapshot snapshot, final GreedyMesher.Quad q,
                                final int col, final int row) {
        final int axis = q.direction() / 2;
        final int u = STRIDE[(axis + 1) % 3], v = STRIDE[(axis + 2) % 3];
        final int center = outside(q) + col * u + row * v;
        final int[] halo = snapshot.halo();
        int packed = 0;
        for (int c = 0; c < 4; c++) {
            final int du = c >= 2 ? u : -u;
            final int dv = c == 1 || c == 2 ? v : -v;
            final int shade = (halo[center + du] > 0 ? 1 : 0) + (halo[center + dv] > 0 ? 1 : 0)
                    + (halo[center + du + dv] > 0 ? 1 : 0);
            packed |= shade << (c * 2);
        }
        return packed;
    }

    private static int biomeIndex(final int x, final int y, final int z) {
        return SectionBiomes.index(x, y, z);
    }

    public static byte[] fingerprint(final SectionSnapshot[] snapshots) {
        return fingerprint(snapshots, 0);
    }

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

    private static void hash(final DigestWords words, final int value) {
        if (words.buffer.remaining() < Integer.BYTES) words.flush();
        words.buffer.putInt(value);
    }

    private static final class DigestWords {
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

        private int property(final int direction, final int x, final int y, final int z) {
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
    public record PreparedChunk(long revision, int sectionCount, List<MeshPayload> payloads, long contentHash) {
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
                        field = p.field();
                    previous = p;
                }
                me.lilyorb.meshy.network.SurfaceSeed seed = null;
                if (snapshots != null && p.part() == 0 && p.quads().size() >= me.lilyorb.meshy.network.SurfaceSeed.MIN_FACES) {
                    final SectionSnapshot snapshot = snapshots[index];
                    if (snapshot.faceProperties() == null) {
                        final var candidate = me.lilyorb.meshy.network.SurfaceSeed.capture(snapshot);
                        if (candidate != null && candidate.worthwhile(p.quads().size())) seed = candidate;
                    }
                }
                packed.add(new MeshPayload(p.chunkX(), p.chunkZ(), p.sectionY(), revision, p.part(), p.last(),
                        null, PackedQuads.forTransport(p.quads()), PackedModels.forTransport(p.models()), p.part() == 0 ? field : null, seed));
            }
            return new PreparedChunk(revision, sectionCount, List.copyOf(packed), contentHash);
        }

        public PreparedChunk(final long revision, final int sectionCount, final List<MeshPayload> payloads) {
            this(revision, sectionCount, payloads, MeshDigest.contentHash(sectionCount, payloads));
        }
    }
}
