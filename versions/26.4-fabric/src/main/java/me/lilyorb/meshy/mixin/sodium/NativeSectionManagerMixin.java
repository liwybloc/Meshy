package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.sodium.RemoteMeshTask;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.estimation.*;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.SortBehavior;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSection;
import net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSectionCache;
import net.caffeinemc.mods.sodium.client.world.cloned.ChunkRenderContext;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class NativeSectionManagerMixin implements me.lilyorb.meshy.client.render.sodium.RemoteTaskFactory {
    @Unique private static final MeshyClient.SectionData MESHY_EMPTY =
            new MeshyClient.SectionData(java.util.List.of(), java.util.List.of(), null);
    @Shadow @Final private ClientLevel level;
    @Shadow @Final private ClonedChunkSectionCache sectionCache;
    @Unique private final java.util.Map<RenderSection, Long> meshy$biomeGenerations = new java.util.WeakHashMap<>();
    @Shadow protected abstract RenderSection getRenderSection(int x, int y, int z);
    @Shadow protected abstract boolean upgradePendingUpdate(RenderSection section, int update);

    @Inject(method = "scheduleRebuild", at = @At("HEAD"))
    private void meshy$invalidateBiomeGeneration(final int x, final int y, final int z, final boolean important, final CallbackInfo ci) {
        if (!MeshyClient.hasMeshChunk(x, z)) return;
        final RenderSection section = getRenderSection(x, y, z);
        if (section != null) meshy$biomeGenerations.merge(section, 1L, Long::sum);
    }

    @Shadow private Vector3dc cameraPosition;
    @Shadow @Final private SortBehavior sortBehavior;
    @Shadow @Final private JobDurationEstimator jobDurationEstimator;
    @Shadow @Final private MeshTaskSizeEstimator meshTaskSizeEstimator;
    @Shadow @Final private UploadDurationEstimator jobUploadDurationEstimator;

    @Inject(method = "onSectionRemoved", at = @At("HEAD"), cancellable = true)
    private void meshy$retainRemoteSection(final int x, final int y, final int z, final CallbackInfo info) {
        if (MeshyClient.hasMeshChunk(x, z)) {
            MeshyClient.recordRetainedSection();
            info.cancel();
        }
    }

    @Redirect(method = "onSectionAdded", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;hasOnlyAir()Z"))
    private boolean meshy$remoteNotEmpty(final LevelChunkSection section, final int x, final int y, final int z) {
        final var data = MeshyClient.section(x, y, z);
        return data == null ? section.hasOnlyAir() : data.quads().isEmpty() && data.models().isEmpty();
    }

    @Unique
    private ChunkRenderContext meshy$biomeContext(final RenderSection section) {
        final SectionPos pos = SectionPos.of(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        final ClonedChunkSection[] snapshots = new ClonedChunkSection[27];
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 3; y++) {
                for (int z = 0; z < 3; z++) {
                    snapshots[LevelSlice.getLocalSectionIndex(x, y, z)] = sectionCache.acquire(
                            pos.x() + x - 1, pos.y() + y - 1, pos.z() + z - 1);
                }
            }
        }
        return new ChunkRenderContext(pos, snapshots, new BoundingBox(
                pos.minBlockX() - 2, pos.minBlockY() - 2, pos.minBlockZ() - 2,
                pos.maxBlockX() + 2, pos.maxBlockY() + 2, pos.maxBlockZ() + 2), java.util.List.of());
    }

    @Inject(method = "createRebuildTask", at = @At("HEAD"), cancellable = true)
    private void meshy$compileRemote(final RenderSection section, final int frame, final boolean blocking, final long capture,
                                     final CallbackInfoReturnable<ChunkBuilderMeshingTask> cir) {
        if (me.lilyorb.meshy.client.render.sodium.NativeAuditScope.active()) return;
        final var data = MeshyClient.section(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        if (!MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ())) return;
        cir.setReturnValue(meshy$createRemote(section, frame, blocking, capture,
                MeshyClient.revision(section.getChunkX(), section.getChunkZ()), data == null ? MESHY_EMPTY : data));
    }

    @Override
    public void meshy$invalidateClone(final long key) { sectionCache.invalidate(key); }

    @Override
    public RemoteMeshTask meshy$createRemote(final RenderSection section, final int frame, final boolean blocking, final long capture,
                                             final long revision, final MeshyClient.SectionData data) {
        final var task = new RemoteMeshTask(section, frame, cameraPosition, sortBehavior, blocking, capture,
                revision, data, data.quads().isEmpty() && data.models().isEmpty()
                        ? null : meshy$biomeContext(section),
                meshy$biomeGenerations.getOrDefault(section, 0L));
        task.calculateEstimations(jobDurationEstimator, meshTaskSizeEstimator, jobUploadDurationEstimator);
        return task;
    }

    @Inject(method = "applyBuildOutputs", at = @At("HEAD"))
    private void meshy$discardStaleRemote(final java.util.ArrayList<BuilderTaskOutput> outputs,
            final CallbackInfoReturnable<java.util.List<RenderSection>> callback) {
        outputs.removeIf(output -> {
            if (!(output instanceof ChunkBuildOutput)) return false;
            final RenderSection section = output.section;
            if (!(output instanceof RemoteMeshTask.RemoteBuildOutput)
                    && !MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ())) return false;
            if (!section.isDisposed() && getRenderSection(section.getChunkX(), section.getChunkY(),
                    section.getChunkZ()) == section) {
                final var installed = MeshyClient.section(section.getChunkX(), section.getChunkY(), section.getChunkZ());
                if (output instanceof final RemoteMeshTask.RemoteBuildOutput remote
                        && (installed == remote.source() || installed == null && remote.source() == MESHY_EMPTY
                        && MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ()))
                        && meshy$biomeGenerations.getOrDefault(section, 0L) == remote.biomeGeneration()) return false;
                upgradePendingUpdate(section, section.isBuilt()
                        ? net.caffeinemc.mods.sodium.client.render.chunk.ChunkUpdateTypes.REBUILD
                        : net.caffeinemc.mods.sodium.client.render.chunk.ChunkUpdateTypes.INITIAL_BUILD);
            }
            MeshyClient.recordStaleOutput();
            output.destroy();
            return true;
        });
    }

    @Inject(method = "updateWithResult", at = @At("TAIL"))
    private void meshy$recordUploadedSection(final Viewport viewport, final RenderSection section,
                                             final ChunkBuildOutput output,
                                             final java.util.List<RenderSection> immediate,
                                             final CallbackInfoReturnable<Integer> info) {
        if (output instanceof final RemoteMeshTask.RemoteBuildOutput remote) {
            MeshyClient.markBuilt(section.getChunkX(), section.getChunkY(), section.getChunkZ(),
                    remote.revision());
        }
    }

    @Inject(method = "processChunkBuildResults", at = @At("TAIL"))
    private void meshy$ackUploadedChunks(final java.util.ArrayList<BuilderTaskOutput> results,
                                         final Viewport viewport, final UniformBufferManager buffers,
                                         final CallbackInfoReturnable<Integer> info) {
        MeshyClient.flushReadyAcks();
    }
}
