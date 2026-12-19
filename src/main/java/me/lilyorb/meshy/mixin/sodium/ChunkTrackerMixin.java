package me.lilyorb.meshy.mixin.sodium;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import me.lilyorb.meshy.client.MeshyClient;
import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ChunkTracker.class, remap = false)
public abstract class ChunkTrackerMixin {
    @Inject(method = "onChunkStatusRemoved", at = @At("HEAD"), cancellable = true)
    private void meshy$keepRemoteChunkReady(final int x, final int z, final int status,
                                            final CallbackInfo info) {
        if ((status == 1 || status == 2) && MeshyClient.hasMeshChunk(x, z)) info.cancel();
    }

    // FULL chunks no longer have eight FULL neighbors
    @Redirect(method = "updateMerged", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/Long2IntOpenHashMap;get(J)I", ordinal = 1))
    private int meshy$allowMissingNeighbors(Long2IntOpenHashMap map, long key) {
        int status = map.get(key);
        if (status == 3 || !MeshyClient.active()) return status;
        return MeshyClient.hasMeshChunk(net.minecraft.world.level.ChunkPos.getX(key),
                net.minecraft.world.level.ChunkPos.getZ(key)) ? 3 : status;
    }
}
