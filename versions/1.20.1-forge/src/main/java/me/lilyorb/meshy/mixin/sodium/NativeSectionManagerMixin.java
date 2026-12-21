package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.embeddium.NativeAuditScope;
import me.lilyorb.meshy.client.render.embeddium.RemoteMeshTask;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.lilyorb.meshy.client.render.embeddium.RemoteTaskFactory;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import me.jellysquid.mods.sodium.client.world.cloned.ClonedChunkSection;
import me.jellysquid.mods.sodium.client.world.cloned.ClonedChunkSectionCache;
import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class NativeSectionManagerMixin implements RemoteTaskFactory {
    @Unique private static final MeshyClient.SectionData MESHY_EMPTY =
            new MeshyClient.SectionData(java.util.List.of(), java.util.List.of(), null);
    @Shadow @Final private ClientLevel world;
    @Shadow @Final private Thread renderThread;
    @Shadow @Final private ClonedChunkSectionCache sectionCache;
    @Unique private final java.util.Map<RenderSection, Long> meshy$biomeGenerations = new java.util.WeakHashMap<>();
    @Shadow protected abstract RenderSection getRenderSection(int x, int y, int z);
    @Inject(method = "scheduleRebuild", at = @At("HEAD"))
    private void meshy$invalidateBiomeGeneration(final int x, final int y, final int z, final boolean important, final CallbackInfo ci) {
        if (Thread.currentThread() != renderThread || !MeshyClient.hasMeshChunk(x, z)) return;
        final RenderSection section = getRenderSection(x, y, z);
        if (section != null) meshy$biomeGenerations.merge(section, 1L, Long::sum);
    }

    @Shadow private net.minecraft.world.phys.Vec3 cameraPosition;

    @Inject(method = "onSectionRemoved", at = @At("HEAD"), cancellable = true)
    private void meshy$retainRemoteSection(final int x, final int y, final int z, final CallbackInfo info) {
        if (MeshyClient.hasMeshChunk(x, z)) {
            MeshyClient.recordRetainedSection();
            info.cancel();
        }
    }

    // onSectionAdded returns early when a section already exist
    @Inject(method = "onSectionAdded", at = @At(value = "INVOKE",
            target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSectionManager;connectNeighborNodes(Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;)V"))
    private void meshy$queueRemote(final int x, final int y, final int z, final CallbackInfo info) {
        final var data = MeshyClient.section(x, y, z);
        if (data == null || data.quads().isEmpty() && data.models().isEmpty()) return;
        final RenderSection section = getRenderSection(x, y, z);
        if (section != null && section.getPendingUpdate() == null)
            section.setPendingUpdate(me.jellysquid.mods.sodium.client.render.chunk.ChunkUpdateType.INITIAL_BUILD);
    }

    @Unique
    private ChunkRenderContext meshy$biomeContext(final RenderSection section) {
        final SectionPos pos = SectionPos.of(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        final ClonedChunkSection[] snapshots = new ClonedChunkSection[27];
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 3; y++) {
                for (int z = 0; z < 3; z++) {
                    snapshots[y * 9 + z * 3 + x] = sectionCache.acquire(
                            pos.x() + x - 1, pos.y() + y - 1, pos.z() + z - 1);
                }
            }
        }
        return new ChunkRenderContext(pos, snapshots, new BoundingBox(
                pos.minBlockX() - 2, pos.minBlockY() - 2, pos.minBlockZ() - 2,
                pos.maxBlockX() + 2, pos.maxBlockY() + 2, pos.maxBlockZ() + 2));
    }

    @Inject(method = "createRebuildTask", at = @At("HEAD"), cancellable = true)
    private void meshy$compileRemote(final RenderSection section, final int frame,
                                     final CallbackInfoReturnable<ChunkBuilderMeshingTask> cir) {
        if (NativeAuditScope.active()) return;
        final var data = MeshyClient.section(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        if (!MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ())) return;
        cir.setReturnValue(meshy$createRemote(section, frame, false, 0,
                MeshyClient.revision(section.getChunkX(), section.getChunkZ()), data == null ? MESHY_EMPTY : data));
    }

    @Override
    public void meshy$invalidateClone(final long key) { sectionCache.invalidate(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key)); }

    @Override
    public RemoteMeshTask meshy$createRemote(final RenderSection section, final int frame, final boolean blocking, final long capture,
                                             final long revision, final MeshyClient.SectionData data) {
        return new RemoteMeshTask(section, frame, cameraPosition, revision, data, meshy$biomeContext(section),
                meshy$biomeGenerations.getOrDefault(section, 0L));
    }

    @Inject(method = "processChunkBuildResults", at = @At("HEAD"))
    private void meshy$discardStaleRemote(final java.util.ArrayList<ChunkBuildOutput> outputs, final CallbackInfo info) {
        outputs.removeIf(output -> {
            if (output.isIndexOnlyUpload()) return false;
            final RenderSection section = output.render;
            if (!(output instanceof RemoteMeshTask.RemoteBuildOutput)
                    && !MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ())) return false;
            if (!section.isDisposed() && getRenderSection(section.getChunkX(), section.getChunkY(),
                    section.getChunkZ()) == section) {
                final var installed = MeshyClient.section(section.getChunkX(), section.getChunkY(), section.getChunkZ());
                if (output instanceof final RemoteMeshTask.RemoteBuildOutput remote
                        && (installed == remote.source() || installed == null && remote.source() == MESHY_EMPTY
                        && MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ()))
                        && meshy$biomeGenerations.getOrDefault(section, 0L) == remote.biomeGeneration()) return false;
                if (output.buildTime < section.getLastSubmittedFrame()) {
                    MeshyClient.recordStaleOutput();
                    output.delete();
                    return true;
                }
                section.setBuildCancellationToken(null);
                section.setPendingUpdate(section.isBuilt()
                        ? me.jellysquid.mods.sodium.client.render.chunk.ChunkUpdateType.REBUILD
                        : me.jellysquid.mods.sodium.client.render.chunk.ChunkUpdateType.INITIAL_BUILD);
            }
            MeshyClient.recordStaleOutput();
            output.delete();
            return true;
        });
    }

    @Inject(method = "processChunkBuildResults", at = @At("TAIL"))
    private void meshy$ackUploadedChunks(final java.util.ArrayList<ChunkBuildOutput> results, final CallbackInfo info) {
        for (final var output : results) {
            final RenderSection section = output.render;
            if (output instanceof final RemoteMeshTask.RemoteBuildOutput remote && !section.isDisposed()
                    && section.getLastBuiltFrame() == output.buildTime)
                MeshyClient.markBuilt(section.getChunkX(), section.getChunkY(), section.getChunkZ(), remote.revision());
        }
        MeshyClient.flushReadyAcks();
    }
}
