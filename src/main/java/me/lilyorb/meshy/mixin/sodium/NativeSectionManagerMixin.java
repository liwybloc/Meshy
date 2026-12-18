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
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class NativeSectionManagerMixin {
    @Unique private static final MeshyClient.SectionData MESHY_EMPTY =
            new MeshyClient.SectionData(java.util.List.of(), java.util.List.of());
    @Shadow @Final private ClientLevel level;
    @Shadow private Vector3dc cameraPosition;
    @Shadow @Final private SortBehavior sortBehavior;
    @Shadow @Final private JobDurationEstimator jobDurationEstimator;
    @Shadow @Final private MeshTaskSizeEstimator meshTaskSizeEstimator;
    @Shadow @Final private UploadDurationEstimator jobUploadDurationEstimator;

    @Redirect(method = "onSectionAdded", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;hasOnlyAir()Z"))
    private boolean meshy$remoteNotEmpty(LevelChunkSection section, int x, int y, int z) {
        return MeshyClient.section(x,y,z) == null && section.hasOnlyAir();
    }

    @Inject(method = "createRebuildTask", at = @At("HEAD"), cancellable = true)
    private void meshy$compileRemote(RenderSection section, int frame, boolean blocking, long capture,
                                    CallbackInfoReturnable<ChunkBuilderMeshingTask> cir) {
        var data = MeshyClient.section(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        if (!MeshyClient.hasMeshChunk(section.getChunkX(), section.getChunkZ())) return;
        var task = new RemoteMeshTask(section, frame, cameraPosition, sortBehavior, blocking, capture,
                MeshyClient.revision(section.getChunkX(), section.getChunkZ()),
                data == null ? MESHY_EMPTY : data);
        task.calculateEstimations(jobDurationEstimator, meshTaskSizeEstimator, jobUploadDurationEstimator);
        cir.setReturnValue(task);
    }

    @Inject(method = "updateWithResult", at = @At("TAIL"))
    private void meshy$recordUploadedSection(final Viewport viewport, final RenderSection section,
                                             final ChunkBuildOutput output,
                                             final java.util.List<RenderSection> immediate,
                                             final CallbackInfoReturnable<Integer> info) {
        if (output instanceof RemoteMeshTask.RemoteBuildOutput remote) {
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
