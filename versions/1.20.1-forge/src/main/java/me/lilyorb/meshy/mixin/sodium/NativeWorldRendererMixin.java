package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.client.render.sodium.RemoteTaskFactory;
import me.lilyorb.meshy.mesh.SectionBiomes;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.sodium.SodiumRendererAccess;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class NativeWorldRendererMixin implements SodiumRendererAccess {
    @Shadow private RenderSectionManager renderSectionManager;
    @Shadow private ClientLevel world;
    @Unique private RenderSectionManager meshy$manager;

    @Inject(method = "unloadWorld", at = @At("HEAD"))
    private void meshy$releaseManager(final CallbackInfo ci) {
        meshy$manager = null;
    }

    @Inject(method = "reload", at = @At("HEAD"))
    private void meshy$reportReload(final CallbackInfo ci) {
        if (world == null || MeshyClient.inactive()) return;
        final String caller = StackWalker.getInstance().walk(frames -> frames
                .skip(1).limit(10).map(frame -> frame.getClassName() + "." + frame.getMethodName())
                .collect(java.util.stream.Collectors.joining(" <- ")));
        org.slf4j.LoggerFactory.getLogger("Meshy").info(
                "Embeddium full renderer reload with active Meshy terrain (render distance {}), callers: {}",
                net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance(), caller);
    }

    @Override public RenderSectionManager meshy$getSectionManager() { return this.renderSectionManager; }

    @Inject(method = "processChunkEvents", at = @At("TAIL"))
    private void meshy$syncSections(final CallbackInfo ci) {
        if (world == null || renderSectionManager == null) return;
        final boolean reset = meshy$manager != renderSectionManager;
        if (reset) {
            meshy$manager = renderSectionManager;
        }
        final var changes = MeshyClient.drainChanges(reset);
        if (changes.isEmpty()) return;
        final var tracker = ChunkTrackerHolder.get(world);
        final var storage = ((RenderSectionManagerAccessor) (Object) renderSectionManager).meshy$getRenderSections();
        final LongSet rebuilds = new LongOpenHashSet();
        final LongSet biomeRebuilds = new LongOpenHashSet();
        final LongSet cloneInvalidations = new LongOpenHashSet();
        for (final var change : changes.entrySet()) {
            final ChunkPos pos = change.getKey();
            final var dirty = change.getValue();
            final var next = MeshyClient.column(pos);
            meshy$refreshFluidNeighbors(pos, dirty, rebuilds);
            meshy$refreshBiomeNeighbors(pos, dirty, biomeRebuilds, cloneInvalidations);
            final boolean full = world.getChunkSource().getChunk(pos.x, pos.z, false) != null;
            if (next == null) {
                if (!full) tracker.onChunkStatusRemoved(pos.x, pos.z, 3);
                for (int y = world.getMinSection(); y <= world.getMaxSection() - 1; y++) {
                    final long key = SectionPos.asLong(pos.x, y, pos.z);
                    cloneInvalidations.add(key);
                    if (full && dirty.installed()) rebuilds.add(key);
                    if (!full && storage.containsKey(key)) renderSectionManager.onSectionRemoved(pos.x, y, pos.z);
                }
                continue;
            }
            if (!dirty.installed()) {
                tracker.onChunkStatusAdded(pos.x, pos.z, 3);
                for (int y = world.getMinSection(); y <= world.getMaxSection() - 1; y++) {
                    renderSectionManager.onSectionAdded(pos.x, y, pos.z);
                    if (full) rebuilds.add(SectionPos.asLong(pos.x, y, pos.z));
                }
            } else {
                for (int y = world.getMinSection(); y <= world.getMaxSection() - 1; y++) {
                    if (!dirty.geometry(y)) continue;
                    rebuilds.add(SectionPos.asLong(pos.x, y, pos.z));
                }
            }
        }

        final var factory = (RemoteTaskFactory) renderSectionManager;
        for (final var it = cloneInvalidations.iterator(); it.hasNext();) factory.meshy$invalidateClone(it.nextLong());
        for (final var it = biomeRebuilds.iterator(); it.hasNext();) {
            final long key = it.nextLong();
            final int x = SectionPos.x(key);
            final int y = SectionPos.y(key);
            final int z = SectionPos.z(key);
            final var data = MeshyClient.section(x, y, z);
            final boolean full = world.getChunkSource().getChunk(x, z, false) != null;
            if (me.lilyorb.meshy.client.BiomeRebuildPolicy.needsBuild(full,
                    MeshyClient.hasMeshChunk(x, z), data != null && (!data.quads().isEmpty() || !data.models().isEmpty())))
                rebuilds.add(key);
        }
        MeshyClient.recordRebuildBatch(rebuilds.size());
        for (final var it = rebuilds.iterator(); it.hasNext();) {
            final long key = it.nextLong();
            renderSectionManager.scheduleRebuild(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
        }
        for (final ChunkPos pos : changes.keySet()) MeshyClient.scheduled(pos);
    }

    @Unique
    private void meshy$refreshFluidNeighbors(final ChunkPos pos, final MeshyClient.Change dirty, final LongSet rebuilds) {
        for (int y = world.getMinSection(); y <= world.getMaxSection() - 1; y++) {
            final int mask = dirty.edges(y);
            if (mask == 0) continue;
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                final int needed = (dx == 0 ? 0 : dx < 0 ? 1 : 2) | (dz == 0 ? 0 : dz < 0 ? 4 : 8);
                if ((mask & needed) != needed) continue;
                final int x = pos.x + dx;
                final int z = pos.z + dz;
                if (world.getChunkSource().getChunk(x, z, false) == null) continue;
                for (int sy = Math.max(world.getMinSection(), y - 1); sy <= Math.min(world.getMaxSection() - 1, y + 1); sy++)
                    rebuilds.add(SectionPos.asLong(x, sy, z));
            }
        }
    }

    @Unique
    private void meshy$refreshBiomeNeighbors(
            final ChunkPos pos,
            final MeshyClient.Change dirty,
            final LongSet rebuilds, final LongSet cloneInvalidations
    ) {
        if (this.world.getChunkSource().getChunk(pos.x, pos.z, false) != null) return;
        for (int sectionY = world.getMinSection(); sectionY <= world.getMaxSection() - 1; sectionY++) {
            if (!dirty.biomes(sectionY) && !dirty.foliage(sectionY)) continue;
            cloneInvalidations.add(SectionPos.asLong(pos.x, sectionY, pos.z));
            SectionBiomes.forEachNeighbor(pos.x, sectionY, pos.z,
                    this.world.getMinSection(), this.world.getMaxSection() - 1, rebuilds::add);
        }

    }
}
