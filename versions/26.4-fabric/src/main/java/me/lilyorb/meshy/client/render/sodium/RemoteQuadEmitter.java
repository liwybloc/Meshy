package me.lilyorb.meshy.client.render.sodium;

import com.mojang.blaze3d.platform.Transparency;
import com.mojang.blaze3d.vertex.QuadInstance;
import java.util.*;
import me.lilyorb.meshy.network.MeshPayload;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.*;
import net.caffeinemc.mods.sodium.client.render.chunk.data.*;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.*;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.DefaultMaterials;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.*;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.data.*;
import net.caffeinemc.mods.sodium.client.world.biome.LevelColorCache;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3f;
import org.jspecify.annotations.NonNull;

final class RemoteQuadEmitter {
    private RemoteQuadEmitter() {}

    static final Direction[] DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN,
            Direction.UP, Direction.NORTH, Direction.SOUTH};
    static void emitModel(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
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

    static void emit(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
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

    static int withStateEmission(final int light, final BlockState state) {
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

    static void renderFluid(final ChunkBuildBuffers buffers, final BuiltSectionInfo.Builder info,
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

    static final class RemoteTintView implements BlockAndTintGetter {
        private final ClientLevel level;
        private final LevelColorCache colors;

        private BlockState state;
        private BlockPos position;

        RemoteTintView(final ClientLevel level, final LevelColorCache colors) {
            this.level = level;
            this.colors = colors;
        }

        void set(final BlockState state, final BlockPos position) {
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
}
