package me.lilyorb.meshy.client.render.embeddium;

import me.jellysquid.mods.sodium.client.model.quad.BakedQuadView;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadOrientation;
import me.jellysquid.mods.sodium.client.util.ModelQuadUtil;
import org.embeddedt.embeddium.render.chunk.ChunkColorWriter;
import me.lilyorb.meshy.network.MeshPayload;
import me.jellysquid.mods.sodium.client.render.chunk.compile.*;
import me.jellysquid.mods.sodium.client.render.chunk.data.*;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.*;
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
        final int light = model.light();
        final var face = new MeshPayload.Quad(model.stateId(), direction, x, y, z, 1, 1,
                light, model.biomeId(), light * 0x01010101, (int) (model.faceAo() >>> (direction * 8)) & 255);
        emit(buffers, tintView, quad, x, y, z, face, 0, 0, smooth);
    }

    static void emit(final ChunkBuildBuffers buffers, final RemoteTintView tintView,
                             final BakedQuad quad, final int x, final int y, final int z, final MeshPayload.Quad face,
                             final int column, final int row, final boolean smooth) {
        final var state = tintView.state;
        final int tint = quad.isTinted() ? Minecraft.getInstance().getBlockColors()
                .getColor(state, tintView, tintView.position, quad.getTintIndex()) : -1;
        final var material = DefaultMaterials.forRenderLayer(ItemBlockRenderTypes.getChunkRenderType(state));
        final float brightness = tintView.getShade(quad.getDirection(), quad.isShade());
        final int axis = face.direction() / 2;
        final int corners = face.cornerLights();
        final int ao = face.ambientOcclusion();
        final int[] raw = quad.getVertices();
        final BakedQuadView baked = (BakedQuadView) (Object) quad;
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
                shade *= 1 - 0.2f * interpolate(ao & 3, ao >>> 2 & 3, ao >>> 4 & 3, ao >>> 6 & 3, u, v);
            }
            vertex.light = ModelQuadUtil.mergeBakedLight(baked.getLight(i), packedLight(withStateEmission(light, tintView)));
            tintView.shades[i] = shade;
            tintView.lights[i] = vertex.light;
            vertex.color = color(baked.getColor(i), tint, shade);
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
        return corners;
    }

    static final class RemoteTintView implements BlockAndTintGetter {
        private final ClientLevel level;
        private final BlockAndTintGetter colors;

        private final Vertex[] ordered = new Vertex[4];
        private final float[] shades = new float[4];
        private final int[] lights = new int[4];
        private final Vertex[] vertices = Vertex.uninitializedQuad();
        private BlockState state;
        private BlockPos position;

        RemoteTintView(final ClientLevel level, final BlockAndTintGetter colors) {
            this.level = level;
            this.colors = colors;
        }

        void set(final BlockState state, final BlockPos position) {
            this.state = state;
            this.position = position;
        }

        @Override public int getHeight() { return this.level.getHeight(); }
        @Override public int getMinBuildHeight() { return this.level.getMinBuildHeight(); }
        @Override public BlockEntity getBlockEntity(final BlockPos pos) { return null; }
        @Override public BlockState getBlockState(final BlockPos pos) {
            return pos.equals(this.position) ? this.state : Blocks.AIR.defaultBlockState();
        }
        @Override public FluidState getFluidState(final BlockPos pos) { return this.getBlockState(pos).getFluidState(); }
        @Override public LevelLightEngine getLightEngine() { return this.level.getLightEngine(); }
        @Override public float getShade(final Direction side, final boolean shade) { return level.getShade(side, shade); }
        @Override
        public int getBlockTint(final BlockPos pos,
                                final ColorResolver resolver) {
            return this.colors.getBlockTint(pos, resolver);
        }
    }
}
