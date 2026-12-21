package me.lilyorb.meshy.client.render.sodium;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.mixin.sodium.BlockRendererAccessor;
import me.lilyorb.meshy.client.LeafOcclusion;
import net.minecraft.tags.BlockTags;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.compile.*;
import me.jellysquid.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import me.jellysquid.mods.sodium.client.render.chunk.data.*;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.*;
import me.jellysquid.mods.sodium.client.util.task.CancellationToken;
import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import org.slf4j.LoggerFactory;
import static me.lilyorb.meshy.client.render.sodium.RemoteQuadEmitter.*;

public final class RemoteMeshTask extends ChunkBuilderMeshingTask {
    private static final AtomicBoolean LOGGED = new AtomicBoolean();
    private final MeshyClient.SectionData data;
    private final RenderSection section;
    private final int frame;
    private final net.minecraft.world.phys.Vec3 camera;
    private final long revision;
    private final ChunkRenderContext biomeContext;
    private final long biomeGeneration;

    public RemoteMeshTask(final RenderSection section, final int frame, final net.minecraft.world.phys.Vec3 camera,
                          final long revision, final MeshyClient.SectionData data,
                          final ChunkRenderContext biomeContext, final long biomeGeneration) {
        super(section, biomeContext, frame);
        this.section = section;
        this.frame = frame;
        this.camera = camera;
        this.data = data;
        this.biomeContext = biomeContext;
        this.biomeGeneration = biomeGeneration;
        this.revision = revision;
    }

    private LeafOcclusion.Neighborhood leafSamples() {
        return new LeafOcclusion.Neighborhood(data.leaves(), (dx, dy, dz) -> {
            final var neighbor = MeshyClient.section(section.getChunkX() + dx, section.getChunkY() + dy,
                    section.getChunkZ() + dz);
            return neighbor == null ? null : neighbor.leaves();
        }, this::nativeLeaf);
    }

    private boolean nativeLeaf(final int x, final int y, final int z) {
        final int index = 13 + (x >> 4) + (z >> 4) * 3 + (y >> 4) * 9;
        final var clone = biomeContext.getSections()[index];
        final var blocks = clone == null ? null : clone.getBlockData();
        return blocks != null && blocks.get(x & 15, y & 15, z & 15).is(BlockTags.LEAVES);
    }

    @Override
    public ChunkBuildOutput execute(final ChunkBuildContext context, final CancellationToken token) {
        if (token.isCancelled()) return null;
        final long buildStart = System.nanoTime();
        if (LOGGED.compareAndSet(false, true)) {
            LoggerFactory.getLogger("Meshy").info("Embeddium is building Meshy packet geometry through its section pipeline");
        }
        final var info = new BuiltSectionInfo.Builder();
        final var buffers = context.buffers;
        buffers.init(info, section.getSectionIndex());
        final boolean empty = data.quads().isEmpty() && data.models().isEmpty();
        if (!empty) {
            final var random = RandomSource.create();
            final var models = context.cache.getBlockModels();
            final ClientLevel level = Minecraft.getInstance().level;
            if (level == null) return null;
            final var colors = ((SodiumBiomeAccess) (Object) context.cache.getWorldSlice())
                    .meshy$prepareBiomes(this.biomeContext);
            final var providers = ((BlockRendererAccessor) (Object) context.cache.getBlockRenderer())
                    .meshy$getColorProviders();
            final RemoteTintView tintView = new RemoteTintView(level, colors, leafSamples(), providers);
            final boolean ambientOcclusion = Minecraft.useAmbientOcclusion();
            final int[] origin = new int[3];
            for (final var face : data.quads()) {
                if (token.isCancelled()) return null;
                final int axis = face.direction()/2;
                final int u = (axis+1)%3;
                final int v = (axis+2)%3;
                origin[0] = face.x(); origin[1] = face.y(); origin[2] = face.z();
                if ((face.direction() & 1) != 0) origin[axis]--;
                final int startU = origin[u];
                final int startV = origin[v];
                final var state = Block.stateById(face.stateId());
                final var modelForFace = models.getBlockModel(state);
                for (int row=0; row<face.height(); row++) for (int col=0; col<face.width(); col++) {
                    origin[u] = startU+col; origin[v] = startV+row;
                    tintView.leaves.solid(origin[0], origin[1], origin[2]);
                    final var pos = new BlockPos(section.getOriginX()+origin[0], section.getOriginY()+origin[1], section.getOriginZ()+origin[2]);
                    random.setSeed(state.getSeed(pos));
                    tintView.set(state, pos);
                    for (final var quad : modelForFace.getQuads(state, DIRECTIONS[face.direction()], random)) {
                        emit(buffers, tintView, quad, origin[0], origin[1], origin[2], face, col, row, false,
                                ambientOcclusion && modelForFace.useAmbientOcclusion()
                                        && state.getLightEmission() == 0 && !state.emissiveRendering(tintView, pos));
                    }
                }
            }
            for (final var model : data.models()) {
                if (token.isCancelled()) return null;
                final int x=model.position()&15;
                final int y=model.position()>>>8;
                final int z=model.position()>>>4&15;
                final var state = Block.stateById(model.stateId());
                final BlockPos pos = new BlockPos(section.getOriginX()+x,section.getOriginY()+y,section.getOriginZ()+z);
                random.setSeed(state.getSeed(pos));
                tintView.set(state, pos);
                if (model.fluidFaces() != 0 && !state.getFluidState().isEmpty()) {
                    renderFluid(buffers, tintView, model.fluidFaces(), model.fluidHeights(),
                            withStateEmission(model.fluidLight(), tintView), x, y, z);
                }
                if (state.getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL) continue;
                final var baked = models.getBlockModel(state);
                final boolean smooth = ambientOcclusion && baked.useAmbientOcclusion()
                        && state.getLightEmission() == 0 && !state.emissiveRendering(tintView, pos);
                for (int i = 0; i <= DIRECTIONS.length; i++) {
                    random.setSeed(state.getSeed(pos));
                    final var side = i == DIRECTIONS.length ? null : DIRECTIONS[i];
                    if (side != null && tintView.hiddenLeafFace(x, y, z, side)) continue;
                    for (final var quad : baked.getQuads(state, side, random))
                        emitModel(buffers, tintView, quad, x, y, z, model, smooth);
                }
            }
        }
        if (token.isCancelled()) return null;
        final Map<TerrainRenderPass,BuiltSectionMeshParts> meshes = new HashMap<>();
        for (final var pass : DefaultTerrainRenderPasses.ALL) {
            final var mesh = buffers.createMesh(pass);
            if (mesh == null) continue;
            if (pass.isSorted()) ChunkBufferSorter.sort(mesh.getIndexData(), mesh.getSortState(),
                    (float) camera.x - section.getOriginX(), (float) camera.y - section.getOriginY(),
                    (float) camera.z - section.getOriginZ());
            meshes.put(pass, mesh);
            info.addRenderPass(pass);
        }
        info.setOcclusionData(new net.minecraft.client.renderer.chunk.VisGraph().resolve());
        final var output = new RemoteBuildOutput(section, frame, info.build(), meshes,
                this.revision, this.biomeGeneration, this.data);
        MeshyClient.recordBuild(System.nanoTime() - buildStart, empty);
        return output;
    }

    public static final class RemoteBuildOutput extends ChunkBuildOutput {
        private final long revision;
        private final long biomeGeneration;
        private final MeshyClient.SectionData source;
        public MeshyClient.SectionData source() { return source; }

        private RemoteBuildOutput(final RenderSection section, final int frame,
                                  final BuiltSectionInfo info,
                                  final Map<TerrainRenderPass, BuiltSectionMeshParts> meshes,
                                  final long revision,
                                  final long biomeGeneration, final MeshyClient.SectionData source) {
            super(section, info, meshes, frame);
            this.revision = revision;
            this.biomeGeneration = biomeGeneration;
            this.source = source;
        }

        public long biomeGeneration() { return this.biomeGeneration; }
        public long revision() { return this.revision; }
    }
}
