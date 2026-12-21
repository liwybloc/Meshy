package me.lilyorb.meshy.client.render.sodium;

import com.mojang.blaze3d.vertex.QuadInstance;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.LeafOcclusion;
import net.minecraft.tags.BlockTags;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.*;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.render.chunk.data.*;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.*;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.*;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.data.*;
import net.caffeinemc.mods.sodium.client.util.task.CancellationToken;
import net.caffeinemc.mods.sodium.client.world.biome.LevelColorCache;
import net.caffeinemc.mods.sodium.client.world.cloned.ChunkRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import org.joml.Vector3dc;
import org.slf4j.LoggerFactory;
import static me.lilyorb.meshy.client.render.sodium.RemoteQuadEmitter.*;

public final class RemoteMeshTask extends ChunkBuilderMeshingTask {
    private static final AtomicBoolean LOGGED = new AtomicBoolean();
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

    private LeafOcclusion.Neighborhood leafSamples() {
        return new LeafOcclusion.Neighborhood(data.leaves(), (dx, dy, dz) -> {
            final var neighbor = MeshyClient.section(section.getChunkX() + dx, section.getChunkY() + dy,
                    section.getChunkZ() + dz);
            return neighbor == null ? null : neighbor.leaves();
        }, this::nativeLeaf);
    }

    private boolean nativeLeaf(final int x, final int y, final int z) {
        final int index = net.caffeinemc.mods.sodium.client.world.LevelSlice.getLocalSectionIndex(
                (x >> 4) + 1, (y >> 4) + 1, (z >> 4) + 1);
        final var clone = biomeContext.getSections()[index];
        final var blocks = clone == null ? null : clone.getBlockData();
        return blocks != null && blocks.get(x & 15, y & 15, z & 15).is(BlockTags.LEAVES);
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
            final RemoteTintView tintView = new RemoteTintView(level, colors, leafSamples());
            final boolean ambientOcclusion = Minecraft.getInstance().options.ambientOcclusion().get();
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
                final var modelForFace = models.get(state);
                for (int row=0; row<face.height(); row++) for (int col=0; col<face.width(); col++) {
                    origin[u] = startU+col; origin[v] = startV+row;
                    tintView.leaves.solid(origin[0], origin[1], origin[2]);
                    final var pos = new BlockPos(section.getOriginX()+origin[0], section.getOriginY()+origin[1], section.getOriginZ()+origin[2]);
                    random.setSeed(state.getSeed(pos));
                    tintView.set(state, pos);
                    parts.clear();
                    modelForFace.collectParts(random, parts);
                    for (final var part : parts) for (final var quad : part.getQuads(DIRECTIONS[face.direction()])) {
                        emit(buffers, info, collector, instance, tintView, quad, origin[0],origin[1],origin[2],
                                face, col, row, false, ambientOcclusion && part.useAmbientOcclusion()
                                        && state.getLightEmission() == 0 && !state.emissiveRendering());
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
                    renderFluid(buffers, info, collector, instance, tintView,
                            Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(state.getFluidState()),
                            model.fluidFaces(), model.fluidHeights(), withStateEmission(model.fluidLight(), state), x, y, z);
                }
                parts.clear(); models.get(state).collectParts(random,parts);
                for (final var part : parts) {
                    final boolean smooth = ambientOcclusion && part.useAmbientOcclusion()
                            && state.getLightEmission() == 0 && !state.emissiveRendering();
                    for (final var dir : DIRECTIONS) {
                        if (tintView.hiddenLeafFace(x, y, z, dir)) continue;
                        for (final var quad : part.getQuads(dir))
                            emitModel(buffers,info,collector,instance,tintView,quad,x,y,z,model,smooth);
                    }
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
