package me.lilyorb.meshy.client.render.sodium;

import me.jellysquid.mods.sodium.client.model.color.ColorProviderRegistry;
import me.jellysquid.mods.sodium.client.model.quad.blender.BlendedColorProvider;
import me.jellysquid.mods.sodium.client.world.WorldSlice;
import me.jellysquid.mods.sodium.client.model.quad.BakedQuadView;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadOrientation;
import me.jellysquid.mods.sodium.client.util.ModelQuadUtil;
import org.embeddedt.embeddium.render.chunk.ChunkColorWriter;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.mesh.ModelLight;
import me.lilyorb.meshy.client.LeafOcclusion;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import me.jellysquid.mods.sodium.client.render.chunk.compile.*;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.DefaultMaterials;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder.Vertex;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.NotNull;
import org.joml.Vector3f;

final class RemoteQuadEmitter {
    private RemoteQuadEmitter() {}

    static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};
    static void emitModel(final ChunkBuildBuffers buffers, final RemoteTintView tintView,
                                  final BakedQuad quad, final int x, final int y, final int z, final MeshPayload.ModelBlock model, final boolean smooth) {
        final int direction = switch (quad.getDirection()) {
            case WEST -> 0; case EAST -> 1; case DOWN -> 2;
            case UP -> 3; case NORTH -> 4; case SOUTH -> 5;
        };
        final Direction side = DIRECTIONS[direction];
        final BlockPos pos = tintView.position;
        final int light = tintView.leaf && !smooth ? tintView.sampleLight(pos.getX() + side.getStepX(),
                pos.getY() + side.getStepY(), pos.getZ() + side.getStepZ(), model.light()) : model.light();
        final int corners = light * 0x01010101;
        final var face = new MeshPayload.Quad(model.stateId(), direction, x, y, z, 1, 1,
                light, model.biomeId(), corners, (int) (model.faceAo() >>> (direction * 8)) & 255);
        emit(buffers, tintView, quad, x, y, z, face, 0, 0, true, smooth);
    }

    static void emit(final ChunkBuildBuffers buffers, final RemoteTintView tintView,
                             final BakedQuad quad, final int x, final int y, final int z, final MeshPayload.Quad face,
                             final int column, final int row, final boolean model, final boolean smooth) {
        final var state = tintView.state;
        final BakedQuadView baked = (BakedQuadView) (Object) quad;
        final boolean blended = quad.isTinted() && tintView.blendLeaf(baked);
        final int tint = !blended && quad.isTinted() ? Minecraft.getInstance().getBlockColors()
                .getColor(state, tintView, tintView.position, quad.getTintIndex()) : -1;
        final var material = DefaultMaterials.forRenderLayer(ItemBlockRenderTypes.getChunkRenderType(state));
        final float brightness = tintView.getShade(quad.getDirection(), quad.isShade());
        final int axis = face.direction() / 2;
        final int corners = face.cornerLights();
        final int ao = face.ambientOcclusion();
        final int extra = smooth ? tintView.leaves.contribution(x, y, z, face.direction(), model) : 0;
        final long canopy = smooth ? tintView.canopyLight(face, model, extra) : -1L;
        final int[] raw = quad.getVertices();
        final var shift = state.getOffset(tintView, tintView.position);
        final var vertices = tintView.vertices;
        for (int i = 0; i < 4; i++) {
            final int offset = i * (raw.length / 4);
            final Vertex vertex = vertices[i];
            vertex.x = x + (float) shift.x + Float.intBitsToFloat(raw[offset]);
            vertex.y = y + (float) shift.y + Float.intBitsToFloat(raw[offset + 1]);
            vertex.z = z + (float) shift.z + Float.intBitsToFloat(raw[offset + 2]);
            vertex.u = Float.intBitsToFloat(raw[offset + 4]);
            vertex.v = Float.intBitsToFloat(raw[offset + 5]);
            int light = face.light();
            float shade = brightness;
            if (smooth) {
                final float u = net.minecraft.util.Mth.clamp((column + Float.intBitsToFloat(raw[offset + (axis + 1) % 3])) / face.width(), 0, 1);
                final float v = net.minecraft.util.Mth.clamp((row + Float.intBitsToFloat(raw[offset + (axis + 2) % 3])) / face.height(), 0, 1);
                final int block = Math.round(interpolate(corners & 15, corners >>> 8 & 15,
                        corners >>> 16 & 15, corners >>> 24 & 15, u, v));
                final int sky = Math.round(interpolate(corners >>> 4 & 15, corners >>> 12 & 15,
                        corners >>> 20 & 15, corners >>> 28 & 15, u, v));
                light = sky << 4 | block;
                final float foliage = extra == 0 ? 0 : LeafOcclusion.blend(extra,
                        net.minecraft.util.Mth.clamp(Float.intBitsToFloat(raw[offset + (axis + 1) % 3]), 0, 1),
                        net.minecraft.util.Mth.clamp(Float.intBitsToFloat(raw[offset + (axis + 2) % 3]), 0, 1));
                shade *= 1 - 0.2f * Math.min(4, foliage
                        + interpolate(ao & 3, ao >>> 2 & 3, ao >>> 4 & 3, ao >>> 6 & 3, u, v));
            }
            final int coords = canopy == -1L ? packedLight(withStateEmission(light, tintView))
                    : ModelLight.packed(canopy,
                            net.minecraft.util.Mth.clamp(Float.intBitsToFloat(raw[offset + (axis + 1) % 3]), 0, 1),
                            net.minecraft.util.Mth.clamp(Float.intBitsToFloat(raw[offset + (axis + 2) % 3]), 0, 1));
            vertex.light = ModelQuadUtil.mergeBakedLight(baked.getLight(i), coords);
            tintView.shades[i] = shade;
            tintView.lights[i] = vertex.light;
            vertex.color = blended ? ChunkColorWriter.get().writeColor(
                    ModelQuadUtil.mixARGBColors(tintView.leafColors[i], baked.getColor(i)), shade)
                    : color(baked.getColor(i), tint, shade);
        }
        final var builder = buffers.get(material);
        builder.addSprite(quad.getSprite());
        final var orientation = ModelQuadOrientation.orientByBrightness(tintView.shades, tintView.lights);
        for (int i = 0; i < 4; i++) tintView.ordered[i] = vertices[orientation.getVertexIndex(i)];
        builder.getVertexBuffer(baked.getNormalFace()).push(tintView.ordered, material);
    }

    private static int color(final int abgr, final int tint, final float shade) {
        final int abgrTint = 0xff000000 | (tint & 255) << 16 | tint & 0xff00 | (tint >>> 16 & 255);
        return ChunkColorWriter.get().writeColor(ModelQuadUtil.mixARGBColors(abgrTint, abgr), shade);
    }

    static int withStateEmission(final int light, final RemoteTintView view) {
        if (view.state.emissiveRendering(view, view.position)) return 0xff;
        return (light & 0xf0) | Math.max(light & 15, view.state.getLightEmission());
    }

    private static int packedLight(final int light) {
        return (light & 15) << 4 | (light >>> 4 & 15) << 20;
    }

    private static float interpolate(final float c0, final float c1, final float c2, final float c3,
                                     final float u, final float v) {
        return c0 * (1 - u) * (1 - v) + c1 * (1 - u) * v + c2 * u * v + c3 * u * (1 - v);
    }

    static void renderFluid(final ChunkBuildBuffers buffers, final RemoteTintView view, final int visibleFaces,
                            final int fluidHeights, final int fluidLight, final int x, final int y, final int z) {
        final FluidState fluid = view.state.getFluidState();
        final var material = DefaultMaterials.forFluidState(fluid);
        final var builder = buffers.get(material);
        final var sprites = net.minecraftforge.client.ForgeHooksClient.getFluidSprites(view, view.position, fluid);
        final int tint = net.minecraftforge.client.extensions.common.IClientFluidTypeExtensions.of(fluid)
                .getTintColor(fluid, view, view.position);
        for (int direction = 0; direction < 6; direction++) {
            if ((visibleFaces & 1 << direction) == 0) continue;
            final Direction side = DIRECTIONS[direction];
            final var sprite = sprites[side.getAxis().isVertical() ? 0 : 1];
            final var corners = fluidQuad(side, fluidHeights);
            final var vertices = view.vertices;
            for (int i = 0; i < 4; i++) {
                final var vertex = vertices[i];
                final var point = corners[i];
                vertex.x = x + point.x;
                vertex.y = y + point.y;
                vertex.z = z + point.z;
                vertex.color = color(-1, tint, view.getShade(side, true));
                vertex.light = packedLight(fluidLight);
                vertex.u = sprite.getU(16 * (side.getAxis() == Direction.Axis.X ? point.z : point.x));
                vertex.v = sprite.getV(16 * (side.getAxis().isVertical() ? point.z : 1 - point.y));
            }
            builder.addSprite(sprite);
            builder.getVertexBuffer(ModelQuadFacing.fromDirection(side)).push(vertices, material);
        }
    }

    private static Vector3f[] fluidQuad(final Direction side, final int heights) {
        final float h0 = (heights & 255) / 255.0f;
        final float h1 = (heights >>> 8 & 255) / 255.0f;
        final float h2 = (heights >>> 16 & 255) / 255.0f;
        final float h3 = (heights >>> 24 & 255) / 255.0f;
        return switch (side) {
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
    }

    static final class RemoteTintView implements BlockAndTintGetter {
        private final ClientLevel level;
        final LeafOcclusion.Neighborhood leaves;
        private final BlockAndTintGetter colors;
        private final ColorProviderRegistry providers;
        private final int[] leafColors = new int[4];

        private boolean blendLeaf(final BakedQuadView quad) {
            if (!leaf || !(colors instanceof WorldSlice slice)) return false;
            final var provider = providers.getColorProvider(state.getBlock());
            if (!(provider instanceof BlendedColorProvider<?>)) return false;
            provider.getColors(slice, position, state, quad, leafColors);
            return true;
        }

        private final Vertex[] ordered = new Vertex[4];
        private final float[] shades = new float[4];
        private final int[] lights = new int[4];
        private final Vertex[] vertices = Vertex.uninitializedQuad();
        private record LightLayers(DataLayer sky, DataLayer block) {}
        private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LightLayers> lightLayers =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        private final ModelLight.Sampler lightSampler = this::sampleLight;
        private int sampleLight(final int x, final int y, final int z, final int fallback) {
            final long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
            LightLayers layers = lightLayers.get(key);
            if (layers == null) {
                final var section = SectionPos.of(key);
                final var engine = level.getLightEngine();
                layers = new LightLayers(engine.getLayerListener(LightLayer.SKY).getDataLayerData(section),
                        engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(section));
                lightLayers.put(key, layers);
            }
            final int sky = layers.sky() == null ? fallback >>> 4 : layers.sky().get(x & 15, y & 15, z & 15);
            final int block = layers.block() == null ? fallback & 15 : layers.block().get(x & 15, y & 15, z & 15);
            return sky << 4 | block;
        }

        private BlockState state;
        private boolean leaf;
        private boolean opaqueLeaf;

        boolean hiddenLeafFace(final int x, final int y, final int z, final Direction side) {
            return leaf && leaves.hidden(x + side.getStepX(), y + side.getStepY(), z + side.getStepZ(), opaqueLeaf);
        }

        long canopyLight(final MeshPayload.Quad face, final boolean model, final int extra) {
            if (!leaf && (model || (extra == 0 && !state.is(BlockTags.LOGS)))) return -1L;
            return ModelLight.face(lightSampler, position.getX(), position.getY(), position.getZ(),
                    face.direction(), face.light(), true);
        }
        private BlockPos position;

        RemoteTintView(final ClientLevel level, final BlockAndTintGetter colors, final LeafOcclusion.Neighborhood leaves,
                       final ColorProviderRegistry providers) {
            this.providers = providers;
            this.leaves = leaves;
            this.level = level;
            this.colors = colors;
        }

        void set(final BlockState state, final BlockPos position) {
            this.state = state;
            this.leaf = state.is(BlockTags.LEAVES);
            this.opaqueLeaf = leaf && ItemBlockRenderTypes.getChunkRenderType(state) == net.minecraft.client.renderer.RenderType.solid();
            this.position = position;
        }

        @Override public int getHeight() { return this.level.getHeight(); }
        @Override public int getMinBuildHeight() { return this.level.getMinBuildHeight(); }
        @Override public BlockEntity getBlockEntity(final @NotNull BlockPos pos) { return null; }
        @Override public @NotNull BlockState getBlockState(final BlockPos pos) {
            return pos.equals(this.position) ? this.state : Blocks.AIR.defaultBlockState();
        }
        @Override public @NotNull FluidState getFluidState(final @NotNull BlockPos pos) { return this.getBlockState(pos).getFluidState(); }
        @Override public @NotNull LevelLightEngine getLightEngine() { return this.level.getLightEngine(); }
        @Override public float getShade(final @NotNull Direction side, final boolean shade) { return level.getShade(side, shade); }
        @Override
        public int getBlockTint(final @NotNull BlockPos pos,
                                final @NotNull ColorResolver resolver) {
            return this.colors.getBlockTint(pos, resolver);
        }
    }
}
