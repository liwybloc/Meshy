package me.lilyorb.meshy.server;

import me.lilyorb.meshy.mesh.SectionBiomes;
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
        final LevelChunk west = level.getChunkSource().getChunkNow(pos.x() - 1, pos.z());
        final LevelChunk east = level.getChunkSource().getChunkNow(pos.x() + 1, pos.z());
        final LevelChunk north = level.getChunkSource().getChunkNow(pos.x(), pos.z() - 1);
        final LevelChunk south = level.getChunkSource().getChunkNow(pos.x(), pos.z() + 1);
        final var biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final LevelChunkSection section = sections[sectionIndex];
            int[] biomeIds = new int[] {biomeRegistry.getId(section.getBiome(0, 0, 0).value())};

            if (section.getBiomes().bitsPerEntry() != 0) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            final int id = biomeRegistry.getId(section.getBiome(x, y, z).value());
                            if (biomeIds.length == 1 && id != biomeIds[0]) {
                                final int first = biomeIds[0];
                                biomeIds = new int[4096];
                                Arrays.fill(biomeIds, first);
                            }
                            if (biomeIds.length != 1) biomeIds[biomeIndex(x, y, z)] = id;
                        }
                    }
                }
            }

            if (section.hasOnlyAir()) {
                snapshots[sectionIndex] = SectionSnapshot.air(biomeIds);
                continue;
            }
            final int[] halo = new int[GreedyMesher.INPUT_SIZE];
            final int[] faceProperties = new int[6 * 4096];
            final short[] lightHalo = new short[GreedyMesher.INPUT_SIZE];
            Arrays.fill(lightHalo, (short) -1);
            final int[] lightCell = new int[3];
            final BlockPos.MutableBlockPos lightPosition = new BlockPos.MutableBlockPos();
            final List<MeshPayload.ModelBlock> models = new ArrayList<>();
            {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    final BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;
                    final int id = material(state);
                    if (id > 0) {
                        halo[GreedyMesher.index(x, y, z)] = id;
                    } else {
                        final BlockPos worldPos = new BlockPos(pos.x() * 16 + x,
                                (chunk.getMinSectionY() + sectionIndex) * 16 + y, pos.z() * 16 + z);
                        final int faces = fluidFaces(chunk, west, east, north, south, worldPos, state);
                        if (faces == 0 && state.getRenderShape() == RenderShape.INVISIBLE
                                && x > 0 && x < 15 && z > 0 && z < 15) continue;
                        final int blockLight = light(level, worldPos);
                        models.add(new MeshPayload.ModelBlock(y << 8 | z << 4 | x, Block.getId(state),
                                blockLight, SectionBiomes.get(biomeIds, x, y, z), faces,
                                faces == 0 ? 0 : fluidHeights(level, worldPos, state.getFluidState()),
                                modelAo(level, worldPos), faces == 0 ? blockLight
                                        : FluidSamples.maxLight(blockLight, light(level, worldPos.above()))));
                    }
                }
            }
            copyHorizontalHalo(halo, west, sectionIndex, -1, 0);
            copyHorizontalHalo(halo, east, sectionIndex, 16, 0);
            copyHorizontalHalo(halo, north, sectionIndex, -1, 2);
            copyHorizontalHalo(halo, south, sectionIndex, 16, 2);
            copyVerticalHalo(halo, sections, sectionIndex - 1, -1);
            copyVerticalHalo(halo, sections, sectionIndex + 1, 16);
            {
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    if (halo[GreedyMesher.index(x, y, z)] == 0) continue;
                    final int cell = y << 8 | z << 4 | x;
                    for (int direction = 0; direction < 6; direction++) {
                        final Direction side = DIRECTIONS[direction];
                        if (halo[GreedyMesher.index(x + side.getStepX(), y + side.getStepY(),
                                z + side.getStepZ())] != 0) continue;
                        captureFaceLight(level, pos, chunk.getMinSectionY() + sectionIndex,
                                halo, lightHalo, lightCell, lightPosition,
                                west != null, east != null, north != null, south != null,
                                x, y, z, direction);
                        final int outsideLight = lightHalo[GreedyMesher.index(
                                x + side.getStepX(), y + side.getStepY(), z + side.getStepZ())];
                        faceProperties[direction * 4096 + cell] = SectionBiomes.get(biomeIds, x, y, z) << 8
                                | (outsideLight >= 0 ? outsideLight : light(level, lightPosition.set(pos.x() * 16 + x,
                                        (chunk.getMinSectionY() + sectionIndex) * 16 + y + 1, pos.z() * 16 + z)));
                    }
                }
            }
            snapshots[sectionIndex] = new SectionSnapshot(halo, faceProperties, lightHalo, SectionBiomes.compact(biomeIds), List.copyOf(models));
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

    private static boolean modelOccluder(ServerLevel level, BlockPos pos) {
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return false;
        final BlockState state = chunk.getBlockState(pos);
        return state.isSolidRender() || state.is(BlockTags.LEAVES);
    }

    private static long modelAo(ServerLevel level, BlockPos pos) {
        long result = 0;
        for (int d = 0; d < 6; d++) {
            final BlockPos outside = pos.relative(DIRECTIONS[d]);
            final int u = (d / 2 + 1) % 3, v = (d / 2 + 2) % 3;
            for (int c = 0; c < 4; c++) {
                final Direction du = DIRECTIONS[u * 2 + (c >= 2 ? 1 : 0)];
                final Direction dv = DIRECTIONS[v * 2 + (c == 1 || c == 2 ? 1 : 0)];
                int shade = (modelOccluder(level, outside.relative(du)) ? 1 : 0)
                        + (modelOccluder(level, outside.relative(dv)) ? 1 : 0)
                        + (modelOccluder(level, outside.relative(du).relative(dv)) ? 1 : 0);
                result |= (long) shade << (d * 8 + c * 2);
            }
        }
        return result;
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
                                  final BlockPos pos, final BlockState state) {
        if (state.getFluidState().isEmpty()) return 0;
        int visible = 0;
        for (int direction = 0; direction < 6; direction++) {
            final Direction side = DIRECTIONS[direction];
            final BlockPos adjacent = pos.relative(side);
            final LevelChunk chunk = side == Direction.WEST && (pos.getX() & 15) == 0 ? west
                    : side == Direction.EAST && (pos.getX() & 15) == 15 ? east
                    : side == Direction.NORTH && (pos.getZ() & 15) == 0 ? north
                    : side == Direction.SOUTH && (pos.getZ() & 15) == 15 ? south : center;
            if (chunk != null && chunk.getBlockState(adjacent).getFluidState().getType()
                    != state.getFluidState().getType()) visible |= 1 << direction;
        }
        return visible;
    }

    private static int fluidHeights(final ServerLevel level, final BlockPos pos, final FluidState fluid) {
        float center = fluidSample(level,pos,fluid);
        if (center >= 1) return -1;
        float west = fluidSample(level,pos.offset(-1,0,0),fluid);
        float east = fluidSample(level,pos.offset(1,0,0),fluid);
        float north = fluidSample(level,pos.offset(0,0,-1),fluid);
        float south = fluidSample(level,pos.offset(0,0,1),fluid);
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            int dx = corner < 2 ? -1 : 1;
            int dz = corner == 0 || corner == 3 ? -1 : 1;
            float a = dx < 0 ? west : east, b = dz < 0 ? north : south;
            float diagonal = FluidSamples.usesDiagonal(a,b) && a < 1 && b < 1
                    ? fluidSample(level,pos.offset(dx,0,dz),fluid) : -1;
            packed |= FluidSamples.encode(FluidSamples.height(center,a,b,diagonal)) << (corner * 8);
        }
        return packed;
    }

    private static float fluidSample(final ServerLevel level, final BlockPos pos, final FluidState fluid) {
        final LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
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
                                           final int sectionIndex, final int edge, final int axis) {
        if (neighbor == null || sectionIndex >= neighbor.getSections().length) return;
        final LevelChunkSection section = neighbor.getSections()[sectionIndex];
        if (section.hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int y = 0; y < 16; y++) for (int u = 0; u < 16; u++) {
            final BlockState state = axis == 0 ? section.getBlockState(source, y, u)
                    : section.getBlockState(u, y, source);
            halo[axis == 0 ? GreedyMesher.index(edge, y, u) : GreedyMesher.index(u, y, edge)] = material(state);
        }
    }

    private static void copyVerticalHalo(final int[] halo, final LevelChunkSection[] sections,
                                         final int sectionIndex, final int edge) {
        if (sectionIndex < 0 || sectionIndex >= sections.length || sections[sectionIndex].hasOnlyAir()) return;
        final int source = edge == -1 ? 15 : 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            halo[GreedyMesher.index(x, edge, z)] = material(sections[sectionIndex].getBlockState(x, source, z));
        }
    }

    public static PreparedChunk mesh(final ChunkPos pos, final int minSectionY,
                                      final long revision, final SectionSnapshot[] snapshots) {
        final List<MeshPayload> payloads = new ArrayList<>();
        int sectionCount = 0;
        for (int sectionIndex = 0; sectionIndex < snapshots.length; sectionIndex++) {
            final SectionSnapshot snapshot = snapshots[sectionIndex];
            if (snapshot.halo().length == 0) {
                payloads.add(new MeshPayload(pos.x(), pos.z(), minSectionY + sectionIndex, revision,
                        0, true, snapshot.biomeIds(), List.of(), List.of()));
                sectionCount++;
                continue;
            }
            final List<GreedyMesher.Quad> geometry = GreedyMesher.mesh(snapshot.halo(),
                    (direction, x, y, z) -> snapshot.faceProperties()[direction * 4096
                            + (y << 8 | z << 4 | x)]);
            final List<MeshPayload.ModelBlock> models = snapshots[sectionIndex].models();
            sectionCount++;
            final List<MeshPayload.Quad> quads = new ArrayList<>(geometry.size());
            for (final GreedyMesher.Quad quad : geometry) {
                appendLitQuads(snapshot, quad, quads);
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

    private static void appendLitQuads(final SectionSnapshot snapshot, final GreedyMesher.Quad quad,
                                       final List<MeshPayload.Quad> output) {
        final int width = quad.width(), height = quad.height();
        if (width == 1 && height == 1) {
            output.add(new MeshPayload.Quad(quad.material(), quad.direction(), quad.x(), quad.y(), quad.z(),
                    1, 1, quad.property() & 255, quad.property() >>> 8,
                    cornerLights(snapshot, quad), cornerAo(snapshot, quad)));
            return;
        }
        final int[] lights = new int[width * height];
        final int[] ao = new int[width * height];
        final boolean[] used = new boolean[width * height];
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            final GreedyMesher.Quad cell = subQuad(quad, col, row, 1, 1);
            lights[i] = cornerLights(snapshot, cell);
            ao[i] = cornerAo(snapshot, cell);
        }
        for (int row = 0; row < height; row++) for (int col = 0; col < width; col++) {
            final int i = row * width + col;
            if (used[i]) continue;
            int w = 1, h = 1;
            // Interpolating one varying set of corners over multiple blocks is not equivalent
            // to interpolating each block's own corners. Constant fields can be merged safely.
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
            final GreedyMesher.Quad part = subQuad(quad, col, row, w, h);
            output.add(new MeshPayload.Quad(part.material(), part.direction(), part.x(), part.y(),
                    part.z(), w, h, part.property() & 255, part.property() >>> 8, lights[i], ao[i]));
            for (int dy = 0; dy < h; dy++) for (int dx = 0; dx < w; dx++) {
                used[(row + dy) * width + col + dx] = true;
            }
        }
    }

    private static boolean sameLighting(final int a, final int b, final int[] lights,
                                        final int[] ao, final boolean[] used) {
        return !used[b] && lights[a] == lights[b] && ao[a] == ao[b];
    }

    private static GreedyMesher.Quad subQuad(final GreedyMesher.Quad quad, final int col,
                                             final int row, final int width, final int height) {
        final int axis = quad.direction() / 2;
        final int[] origin = {quad.x(), quad.y(), quad.z()};
        origin[(axis + 1) % 3] += col;
        origin[(axis + 2) % 3] += row;
        return new GreedyMesher.Quad(quad.material(), quad.direction(), origin[0], origin[1],
                origin[2], width, height, quad.property());
    }

    private static final int[] STRIDE = {1, GreedyMesher.EXTENT * GreedyMesher.EXTENT, GreedyMesher.EXTENT};

    private static int coord(GreedyMesher.Quad q, int axis) {
        return axis == 0 ? q.x() : axis == 1 ? q.y() : q.z();
    }

    private static int outside(GreedyMesher.Quad q) {
        return GreedyMesher.index(q.x(), q.y(), q.z())
                - ((q.direction() & 1) == 0 ? STRIDE[q.direction() / 2] : 0);
    }

    // Called on individual cells only, in low-low, low-high, high-high, high-low order.
    private static int cornerLights(SectionSnapshot snapshot, GreedyMesher.Quad q) {
        final int axis = q.direction() / 2, u = (axis + 1) % 3, v = (axis + 2) % 3;
        final int center = outside(q), face = q.property() & 255;
        int packed = 0;
        for (int c = 0; c < 4; c++) {
            int du = c >= 2 ? 1 : -1, dv = c == 1 || c == 2 ? 1 : -1;
            int light = face;
            if ((coord(q, u) + du & ~15) == 0 && (coord(q, v) + dv & ~15) == 0) {
                int sky = 0, block = 0, count = 0;
                for (int j = 0; j < 4; j++) {
                    int i = center + (j & 1) * du * STRIDE[u] + (j >>> 1) * dv * STRIDE[v];
                    int sample = snapshot.lightHalo()[i];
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

    private static int cornerAo(SectionSnapshot snapshot, GreedyMesher.Quad q) {
        final int axis = q.direction() / 2, center = outside(q);
        final int u = STRIDE[(axis + 1) % 3], v = STRIDE[(axis + 2) % 3];
        final int[] halo = snapshot.halo();
        int packed = 0;
        for (int c = 0; c < 4; c++) {
            int du = c >= 2 ? u : -u, dv = c == 1 || c == 2 ? v : -v;
            int shade = (halo[center + du] > 0 ? 1 : 0) + (halo[center + dv] > 0 ? 1 : 0)
                    + (halo[center + du + dv] > 0 ? 1 : 0);
            packed |= shade << (c * 2);
        }
        return packed;
    }

    private static int biomeIndex(final int x, final int y, final int z) {
        return SectionBiomes.index(x, y, z);
    }

    public static byte[] fingerprint(final SectionSnapshot[] snapshots) {
        try {
            final DigestWords digest = new DigestWords(MessageDigest.getInstance("SHA-256"));
            hash(digest, MeshCapabilitiesPayload.PROTOCOL);
            hash(digest, snapshots.length);
            for (final SectionSnapshot snapshot : snapshots) {
                hash(digest, snapshot.halo().length);
                hash(digest, snapshot.biomeIds().length);
                for (final int biomeId : snapshot.biomeIds()) hash(digest, biomeId);
                for (final int value : snapshot.halo()) hash(digest, value);
                for (final int value : snapshot.faceProperties()) hash(digest, value);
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
        DigestWords(MessageDigest digest) { this.digest = digest; }
        void flush() {
            digest.update(buffer.array(), 0, buffer.position());
            buffer.clear();
        }
        byte[] digest() {
            flush();
            return digest.digest();
        }
    }

    public record SectionSnapshot(int[] halo, int[] faceProperties, short[] lightHalo, int[] biomeIds, List<MeshPayload.ModelBlock> models) {
        private static final int[] NONE = new int[0];
        private static final short[] NO_LIGHT = new short[0];
        public static SectionSnapshot air(int[] biomes) {
            return new SectionSnapshot(NONE, NONE, NO_LIGHT, SectionBiomes.compact(biomes), List.of());
        }
    }
    public record PreparedChunk(long revision, int sectionCount, List<MeshPayload> payloads, long contentHash) {
        public PreparedChunk(final long revision, final int sectionCount, final List<MeshPayload> payloads) {
            this(revision, sectionCount, payloads, MeshDigest.contentHash(sectionCount, payloads));
        }
    }
}
