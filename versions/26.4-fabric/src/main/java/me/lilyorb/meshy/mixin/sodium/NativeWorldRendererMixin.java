package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.mesh.SectionBiomes;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.client.render.sodium.SodiumRendererAccess;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class NativeWorldRendererMixin implements SodiumRendererAccess {
    @Shadow private RenderSectionManager renderSectionManager;
    @Shadow private ClientLevel level;
    @Unique private RenderSectionManager meshy$manager;

    @Inject(method = "unloadLevel", at = @At("HEAD"))
    private void meshy$releaseManager(final CallbackInfo ci) {
        meshy$manager = null;
    }

    @Override public RenderSectionManager meshy$getSectionManager() { return this.renderSectionManager; }

    @Inject(method = "processChunkEvents", at = @At("TAIL"))
    private void meshy$syncSections(final CallbackInfo ci) {
        if (level == null || renderSectionManager == null) return;
        final boolean reset = meshy$manager != renderSectionManager;
        if (reset) {
            meshy$manager = renderSectionManager;
        }
        final var changes = MeshyClient.drainChanges(reset);
        if (changes.isEmpty()) return;
        final var tracker = ChunkTrackerHolder.get(level);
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
            final boolean full = level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null;
            if (next == null) {
                if (!full) tracker.onChunkStatusRemoved(pos.x(), pos.z(), 3);
                for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
                    final long key = SectionPos.asLong(pos.x(), y, pos.z());
                    cloneInvalidations.add(key);
                    if (full && dirty.installed()) rebuilds.add(key);
                    if (!full && storage.hasSectionConsistent(key)) renderSectionManager.onSectionRemoved(pos.x(), y, pos.z());
                }
                continue;
            }
            if (!dirty.installed()) {
                tracker.onChunkStatusAdded(pos.x(), pos.z(), 3);
                for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
                    renderSectionManager.onSectionAdded(pos.x(), y, pos.z());
                    if (full) rebuilds.add(SectionPos.asLong(pos.x(), y, pos.z()));
                }
            } else {
                for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
                    if (!dirty.geometry(y)) continue;
                    rebuilds.add(SectionPos.asLong(pos.x(), y, pos.z()));
                }
            }
        }

        final var factory = (me.lilyorb.meshy.client.render.sodium.RemoteTaskFactory) renderSectionManager;
        for (final var it = cloneInvalidations.iterator(); it.hasNext();) factory.meshy$invalidateClone(it.nextLong());
        for (final var it = biomeRebuilds.iterator(); it.hasNext();) {
            final long key = it.nextLong();
            final int x = SectionPos.x(key);
            final int y = SectionPos.y(key);
            final int z = SectionPos.z(key);
            final var data = MeshyClient.section(x, y, z);
            final boolean full = level.getChunkSource().getChunk(x, z, false) != null;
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
        for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
            final int mask = dirty.edges(y);
            if (mask == 0) continue;
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                final int needed = (dx == 0 ? 0 : dx < 0 ? 1 : 2) | (dz == 0 ? 0 : dz < 0 ? 4 : 8);
                if ((mask & needed) != needed) continue;
                final int x = pos.x() + dx;
                final int z = pos.z() + dz;
                if (level.getChunkSource().getChunk(x, z, false) == null) continue;
                for (int sy = Math.max(level.getMinSectionY(), y - 1); sy <= Math.min(level.getMaxSectionY(), y + 1); sy++)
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
        if (this.level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null) return;
        for (int sectionY = level.getMinSectionY(); sectionY <= level.getMaxSectionY(); sectionY++) {
            if (!dirty.biomes(sectionY) && !dirty.foliage(sectionY)) continue;
            cloneInvalidations.add(SectionPos.asLong(pos.x(), sectionY, pos.z()));
            SectionBiomes.forEachNeighbor(pos.x(), sectionY, pos.z(),
                    this.level.getMinSectionY(), this.level.getMaxSectionY(), rebuilds::add);
        }

    }
}
