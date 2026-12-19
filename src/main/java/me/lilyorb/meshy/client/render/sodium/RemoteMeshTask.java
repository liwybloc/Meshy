package me.lilyorb.meshy.client.render.sodium;

import java.util.*;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.network.MeshPayload;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.*;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.render.chunk.data.*;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.*;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.DefaultMaterials;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.*;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.data.*;
import net.caffeinemc.mods.sodium.client.util.task.CancellationToken;
import net.minecraft.client.Minecraft;
import net.caffeinemc.mods.sodium.client.world.cloned.ChunkRenderContext;
import net.caffeinemc.mods.sodium.client.world.biome.LevelColorCache;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.util.RandomSource;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3dc;
import org.joml.Vector3f;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.NonNull;
import org.slf4j.LoggerFactory;

public final class RemoteMeshTask extends ChunkBuilderMeshingTask {
    private static final AtomicBoolean LOGGED = new AtomicBoolean();
    private static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};
    private final MeshyClient.SectionData data;
    private final SortBehavior sorting;
    private final boolean blocking;
    private final long capture;
    private final long revision;
    private final ChunkRenderContext biomeContext;
    private final long biomeGeneration;

    public RemoteMeshTask(final RenderSection section, final int frame, final Vector3dc camera, final SortBehavior sorting,
                          final boolean blocking, final long capture, final long revision, final MeshyClient.SectionData data,
                          final ChunkRenderContext biomeContext, final long biomeGeneration) {
        super(section, frame, camera, null, sorting, true, blocking, capture);
        this.data = data;
        this.biomeContext = biomeContext;
        this.biomeGeneration = biomeGeneration;
        this.sorting = sorting;
        this.blocking = blocking;
        this.capture = capture;
        this.revision = revision;
    }

    @Override
    public ChunkBuildOutput execute(final ChunkBuildContext context, final CancellationToken token) {
        if (token.isCancelled()) return null;
        final long buildStart = System.nanoTime();
        if (LOGGED.compareAndSet(false, true)) {
            LoggerFactory.getLogger("Meshy").info("Sodium is building Meshy packet geometry through its section pipeline");
        }
        final var info = new BuiltSectionInfo.Builder();
        final var buffers = context.buffers;
        buffers.init(info, section.getSectionIndex());
        final boolean empty = data.quads().isEmpty() && data.models().isEmpty();
        final var collector = sorting == SortBehavior.OFF ? null : new TranslucentGeometryCollector(section.getPosition(), sorting);
        if (!empty) {
            final var parts = new ArrayList<BlockStateModelPart>();
            final var random = RandomSource.create();
            final var instance = new QuadInstance();
            final var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
            final ClientLevel level = Minecraft.getInstance().level;
            if (level == null) return null;
            final LevelColorCache colors = ((SodiumBiomeAccess) (Object) context.cache.getWorldSlice())
                    .meshy$prepareBiomes(this.biomeContext);
            final RemoteTintView tintView = new RemoteTintView(level, colors);
            final boolean ambientOcclusion = Minecraft.getInstance().options.ambientOcclusion().get();
            final int[] origin = new int[3];
            for (final var face : data.quads()) {
                if (token.isCancelled()) return null;
                final int axis = face.direction()/2;
                int u = (axis+1)%3;
                final int v = (axis+2)%3;
                origin[0] = face.x(); origin[1] = face.y(); origin[2] = face.z();
                if ((face.direction() & 1) != 0) origin[axis]--;
                final int startU = origin[u];
                final int startV = origin[v];
                final var state = Block.stateById(face.stateId());
                final var modelForFace = models.get(state);
                for (int row=0; row<face.height(); row++) for (int col=0; col<face.width(); col++) {
                    origin[u] = startU+col; origin[v] = startV+row;
                    final var pos = new BlockPos(section.getOriginX()+origin[0], section.getOriginY()+origin[1], section.getOriginZ()+origin[2]);
                    random.setSeed(state.getSeed(pos));
                    tintView.set(state, pos);
                    parts.clear();
                    modelForFace.collectParts(random, parts);
                    for (final var part : parts) for (final var quad : part.getQuads(DIRECTIONS[face.direction()])) {
                        emit(buffers, info, collector, instance, tintView, quad, origin[0],origin[1],origin[2],
                                face, col, row, ambientOcclusion && part.useAmbientOcclusion()
                                        && state.getLightEmission() == 0 && !state.emissiveRendering());
                    }
                }
            }
            for (final var model : data.models()) {
                if (token.isCancelled()) return null;
                final int x=model.position()&15;
                int y=model.position()>>>8;
                final int z=model.position()>>>4&15;
                final var state = Block.stateById(model.stateId());
                final BlockPos pos = new BlockPos(section.getOriginX()+x,section.getOriginY()+y,section.getOriginZ()+z);
                random.setSeed(state.getSeed(pos));
                tintView.set(state, pos);
                if (model.fluidFaces() != 0 && !state.getFluidState().isEmpty()) {
                    renderFluid(buffers, info, collector, instance, tintView,
                            Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(state.getFluidState()),
                            model.fluidFaces(), model.fluidHeights(), withStateEmission(model.fluidLight(), state), x, y, z);
                }
                parts.clear(); models.get(state).collectParts(random,parts);
                for (final var part : parts) {
                    final boolean smooth = ambientOcclusion && part.useAmbientOcclusion()
                            && state.getLightEmission() == 0 && !state.emissiveRendering();
                    for (final var dir : DIRECTIONS) for (final var quad : part.getQuads(dir)) emitModel(buffers,info,collector,instance,tintView,quad,x,y,z,model,smooth);
                    for (final var quad : part.getQuads(null)) emitModel(buffers,info,collector,instance,tintView,quad,x,y,z,model,smooth);
                }
            }
        }
        if (token.isCancelled()) return null;
        final var type = collector == null ? SortType.NONE : collector.finishRendering();
        final var translucent = collector == null ? null : collector.getTranslucentData(null,this);
        final Map<TerrainRenderPass,BuiltSectionMeshParts> meshes = new HashMap<>();
        for (final var pass : DefaultTerrainRenderPasses.ALL) {
            final boolean sorted = collector != null && pass == DefaultTerrainRenderPasses.TRANSLUCENT;
            final var mesh = buffers.createMesh(pass, 63, sorted && type.needsDirectionMixing, !sorted || type.allowSliceReordering);
            if (mesh != null) { meshes.put(pass,mesh); info.addRenderPass(pass); }
        }
        info.setOcclusionData(new DirectionalVisGraph().resolve());
        final var output = new RemoteBuildOutput(section,submitTime,translucent,info.build(),meshes,
                blocking,capture,this.revision, this.biomeGeneration, this.data);
        if (translucent instanceof final PresentTranslucentData present) {
            final var sorter = present.getSorter(true);
            sorter.writeIndexBuffer(this);
            output.setSorter(sorter);
            output.setContainsNewIndexData(true);
        }
        MeshyClient.recordBuild(System.nanoTime() - buildStart, empty);
        return output;
    }

    private static void emitModel(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
                                  final TranslucentGeometryCollector collector, final QuadInstance instance, final RemoteTintView tintView,
                                  final BakedQuad quad, final int x, final int y, final int z, final MeshPayload.ModelBlock model, final boolean smooth) {
        final int direction = switch (quad.direction()) {
            case WEST -> 0; case EAST -> 1; case DOWN -> 2;
            case UP -> 3; case NORTH -> 4; case SOUTH -> 5;
        };
        final int light = model.light();
        final var face = new MeshPayload.Quad(model.stateId(), direction, x, y, z, 1, 1,
                light, model.biomeId(), light * 0x01010101, (int) (model.faceAo() >>> (direction * 8)) & 255);
        emit(buffers, info, collector, instance, tintView, quad, x, y, z, face, 0, 0, smooth);
    }

    private static void emit(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
                             final TranslucentGeometryCollector collector, final QuadInstance instance, final RemoteTintView tintView,
                             final BakedQuad quad, final int x, final int y, final int z, final MeshPayload.Quad face,
                             final int column, final int row, final boolean smooth) {
        final int tintIndex = quad.materialInfo().tintIndex();
        final var source = tintIndex < 0 ? null : Minecraft.getInstance().getBlockColors()
                .getTintSource(tintView.state, tintIndex);
        int color = -1;
        if (source != null) {
            try {
                color = 0xff000000 | source.colorInWorld(tintView.state, tintView, tintView.position);
            } catch (final RuntimeException ignored) { }
        }
        instance.setColor(ARGB.toABGR(color));
        final var material = DefaultMaterials.forChunkLayer(quad.materialInfo().layer());
        final Direction shadeDirection = quad.materialInfo().shadeDirectionOverride() != null
                ? quad.materialInfo().shadeDirectionOverride() : quad.direction();
        final int faceBrightness = Math.clamp(Math.round(tintView.cardinalLighting()
                .byFace(shadeDirection) * 255), 0, 255);
        instance.setBrightness((short) faceBrightness);
        if (face != null) {
            
            instance.setLightCoords(packedLight(withStateEmission(face.light(), tintView.state)));
            if (smooth) smoothLighting(instance, quad, face, column, row, faceBrightness);
        }
        info.addSprite(quad.materialInfo().sprite());
        buffers.asVanillaSectionBuilder(material,collector).addQuad(x,y,z,quad,instance);
    }

    private static int withStateEmission(final int light, final BlockState state) {
        if (state.emissiveRendering()) return 0xff;
        return (light & 0xf0) | Math.max(light & 15, state.getLightEmission());
    }

    private static int packedLight(final int light) {
        return (light & 15) << 4 | (light >>> 4 & 15) << 20;
    }

    private static void smoothLighting(final QuadInstance instance, final BakedQuad quad,
                                       final MeshPayload.Quad face, final int column, final int row,
                                       final int faceBrightness) {
        final int axis = face.direction() / 2;
        final int u = (axis + 1) % 3;
        final int v = (axis + 2) % 3;
        final int corners = face.cornerLights();
        final int ambient = face.ambientOcclusion();
        if (ambient == 0 && corners == (corners & 255) * 0x01010101) {
            
            instance.setLightCoords(packedLight(corners & 255));
            return;
        }
        for (int vertex = 0; vertex < 4; vertex++) {
            final var position = quad.position(vertex);
            final float tu = Math.clamp((column + component(position, u)) / face.width(), 0, 1);
            final float tv = Math.clamp((row + component(position, v)) / face.height(), 0, 1);
            final int block = Math.clamp(Math.round(interpolate(
                    corners & 15, corners >>> 8 & 15, corners >>> 16 & 15, corners >>> 24 & 15,
                    tu, tv)), 0, 15);
            final int sky = Math.clamp(Math.round(interpolate(
                    corners >>> 4 & 15, corners >>> 12 & 15, corners >>> 20 & 15,
                    corners >>> 28 & 15, tu, tv)), 0, 15);
            final float shade = interpolate(ambient & 3, ambient >>> 2 & 3, ambient >>> 4 & 3,
                    ambient >>> 6 & 3, tu, tv);
            instance.setLightCoords(vertex, packedLight(sky << 4 | block));
            instance.setBrightness(vertex, (short) Math.clamp(Math.round(faceBrightness * (1 - 0.20f * shade)),
                    0, 255));
        }
    }

    private static float component(final org.joml.Vector3fc vector, final int axis) {
        return switch (axis) { case 0 -> vector.x(); case 1 -> vector.y(); default -> vector.z(); };
    }

    private static float interpolate(final float c0, final float c1, final float c2, final float c3,
                                     final float u, final float v) {
        return c0 * (1 - u) * (1 - v) + c1 * (1 - u) * v + c2 * u * v + c3 * u * (1 - v);
    }

    private static void renderFluid(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
                                    final TranslucentGeometryCollector collector, final QuadInstance instance,
                                    final RemoteTintView view, final FluidModel model, final int visibleFaces,
                                    final int fluidHeights, final int fluidLight,
                                    final int x, final int y, final int z) {
        int color = -1;
        if (model.tintSource() != null) {
            try {
                color = 0xff000000 | model.tintSource().colorInWorld(view.state, view, view.position);
            } catch (final RuntimeException ignored) { }
        }
        instance.setColor(ARGB.toABGR(color));
        for (int direction = 0; direction < 6; direction++) {
            if ((visibleFaces & 1 << direction) == 0) continue;
            final Direction side = DIRECTIONS[direction];
            final Material.Baked material = direction == 3 || direction == 2
                    ? model.stillMaterial() : model.flowingMaterial();
            final TextureAtlasSprite sprite = material.sprite();
            final BakedQuad quad = fluidQuad(side, fluidHeights, material);
            info.addSprite(sprite);
            instance.setLightCoords(packedLight(fluidLight));
            instance.setBrightness((short) Math.clamp(Math.round(view.cardinalLighting()
                    .byFace(side) * 255), 0, 255));
            buffers.asVanillaSectionBuilder(DefaultMaterials.forChunkLayer(model.layer()), collector)
                    .addQuad(x, y, z, quad, instance);
        }
    }

    private static BakedQuad fluidQuad(final Direction side, final int heights, final Material.Baked material) {
        final float h0 = (heights & 255) / 255.0f;
        final float h1 = (heights >>> 8 & 255) / 255.0f;
        final float h2 = (heights >>> 16 & 255) / 255.0f;
        final float h3 = (heights >>> 24 & 255) / 255.0f;
        final Vector3f[] corners = switch (side) {
            case UP -> new Vector3f[] {new Vector3f(0, h0, 0), new Vector3f(0, h1, 1),
                    new Vector3f(1, h2, 1), new Vector3f(1, h3, 0)};
            case DOWN -> new Vector3f[] {new Vector3f(0, 0, 0), new Vector3f(1, 0, 0),
                    new Vector3f(1, 0, 1), new Vector3f(0, 0, 1)};
            case NORTH -> new Vector3f[] {new Vector3f(0, 0, 0), new Vector3f(0, h0, 0),
                    new Vector3f(1, h3, 0), new Vector3f(1, 0, 0)};
            case SOUTH -> new Vector3f[] {new Vector3f(0, 0, 1), new Vector3f(1, 0, 1),
                    new Vector3f(1, h2, 1), new Vector3f(0, h1, 1)};
            case WEST -> new Vector3f[] {new Vector3f(0, 0, 0), new Vector3f(0, 0, 1),
                    new Vector3f(0, h1, 1), new Vector3f(0, h0, 0)};
            case EAST -> new Vector3f[] {new Vector3f(1, 0, 0), new Vector3f(1, h3, 0),
                    new Vector3f(1, h2, 1), new Vector3f(1, 0, 1)};
        };
        final TextureAtlasSprite sprite = material.sprite();
        final long uv0 = UVPair.pack(sprite.getU(0), sprite.getV(0));
        final long uv1 = UVPair.pack(sprite.getU(0), sprite.getV(1));
        final long uv2 = UVPair.pack(sprite.getU(1), sprite.getV(1));
        final long uv3 = UVPair.pack(sprite.getU(1), sprite.getV(0));
        return new BakedQuad(corners[0], corners[1], corners[2], corners[3], uv0, uv1, uv2, uv3,
                side, BakedQuad.MaterialInfo.of(material, modelTransparency(material), -1, side, 0));
    }

    private static Transparency modelTransparency(final Material.Baked material) {
        return material.forceTranslucent() ? Transparency.TRANSLUCENT : material.sprite().transparency();
    }

    private static final class RemoteTintView implements BlockAndTintGetter {
        private final ClientLevel level;
        private final LevelColorCache colors;

        private BlockState state;
        private BlockPos position;

        private RemoteTintView(final ClientLevel level, final LevelColorCache colors) {
            this.level = level;
            this.colors = colors;
        }

        private void set(final BlockState state, final BlockPos position) {
            this.state = state;
            this.position = position;
        }

        @Override public int getHeight() { return this.level.getHeight(); }
        @Override public int getMinY() { return this.level.getMinY(); }
        @Override public BlockEntity getBlockEntity(final @NonNull BlockPos pos) { return null; }
        @Override public @NonNull BlockState getBlockState(final BlockPos pos) {
            return pos.equals(this.position) ? this.state : Blocks.AIR.defaultBlockState();
        }
        @Override public @NonNull FluidState getFluidState(final @NonNull BlockPos pos) { return this.getBlockState(pos).getFluidState(); }
        @Override public @NonNull LevelLightEngine getLightEngine() { return this.level.getLightEngine(); }
        @Override public @NonNull CardinalLighting cardinalLighting() { return this.level.cardinalLighting(); }
        @Override
        public int getBlockTint(final @NonNull BlockPos pos,
                                final @NonNull ColorResolver resolver) {
            return this.colors.getColor(resolver, pos.getX(), pos.getY(), pos.getZ());
        }
    }

    public static final class RemoteBuildOutput extends ChunkBuildOutput {
        private final long revision;
        private final long biomeGeneration;
        private final MeshyClient.SectionData source;
        public MeshyClient.SectionData source() { return source; }

        private RemoteBuildOutput(final RenderSection section, final int frame,
                                  final TranslucentData translucent, final BuiltSectionInfo info,
                                  final Map<TerrainRenderPass, BuiltSectionMeshParts> meshes,
                                  final boolean blocking, final long capture, final long revision,
                                  final long biomeGeneration, final MeshyClient.SectionData source) {
            super(section, frame, translucent, info, meshes, blocking, capture);
            this.revision = revision;
            this.biomeGeneration = biomeGeneration;
            this.source = source;
        }

        public long biomeGeneration() { return this.biomeGeneration; }
        public long revision() { return this.revision; }
    }
}
