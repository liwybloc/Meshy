package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.mesh.SectionBiomes;
import java.util.*;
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
    @Unique private final Map<ChunkPos, Map<Integer, MeshyClient.SectionData>> meshy$installed = new HashMap<>();

    @Override public RenderSectionManager meshy$getSectionManager() { return this.renderSectionManager; }

    @Inject(method = "processChunkEvents", at = @At("TAIL"))
    private void meshy$syncSections(CallbackInfo ci) {
        if (level == null || renderSectionManager == null) return;
        boolean reset = meshy$manager != renderSectionManager;
        if (reset) {
            meshy$installed.clear();
            meshy$manager = renderSectionManager;
        }
        final var changes = MeshyClient.drainChanges(reset);
        final var authorityChanges = MeshyClient.drainAuthorityChanges();
        if (changes.isEmpty()) return;
        final var tracker = ChunkTrackerHolder.get(level);
        final Set<Long> rebuilds = new HashSet<>();
        final Set<Long> biomeRebuilds = new HashSet<>();
        final Set<Long> cloneInvalidations = new HashSet<>();
        for (ChunkPos pos : changes) {
            var old = meshy$installed.get(pos);
            var next = MeshyClient.meshes().get(pos);
            if (old == next) {
                if (next != null && authorityChanges.contains(pos)) {
                    meshy$refreshBiomeNeighbors(pos, Map.of(), next, biomeRebuilds, cloneInvalidations);
                    meshy$refreshFluidNeighbors(pos, Map.of(), next, rebuilds);
                }
                continue;
            }
            boolean full = level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null;
            if (next == null) {
                meshy$installed.remove(pos);
                meshy$refreshFluidNeighbors(pos, old, Map.of(), rebuilds);
                meshy$refreshBiomeNeighbors(pos, old, Map.of(), biomeRebuilds, cloneInvalidations);
                if (!full) tracker.onChunkStatusRemoved(pos.x(), pos.z(), 3);
                else for (int y : old.keySet()) rebuilds.add(SectionPos.asLong(pos.x(), y, pos.z()));
                continue;
            }
            if (old == null) {
                tracker.onChunkStatusAdded(pos.x(), pos.z(), 3);
                for (int y : next.keySet()) {
                    renderSectionManager.onSectionAdded(pos.x(), y, pos.z());
                    if (full) rebuilds.add(SectionPos.asLong(pos.x(), y, pos.z()));
                }
            } else {
                for (int y : next.keySet()) {
                    if (old.get(y) == next.get(y)) continue;
                    rebuilds.add(SectionPos.asLong(pos.x(), y, pos.z()));
                }
            }
            meshy$installed.put(pos, next);
            meshy$refreshFluidNeighbors(pos, old == null ? Map.of() : old, next, rebuilds);
            meshy$refreshBiomeNeighbors(pos, old == null || authorityChanges.contains(pos) ? Map.of() : old, next, biomeRebuilds, cloneInvalidations);
        }
        // Cache entries are sources, whereas rebuild keys are consumers. Invalidate
        // sources even when they contain no geometry or have no render section.
        var factory = (me.lilyorb.meshy.client.render.sodium.RemoteTaskFactory) (Object) renderSectionManager;
        for (long key : cloneInvalidations) factory.meshy$invalidateClone(key);
        for (long key : biomeRebuilds) {
            int x = SectionPos.x(key), y = SectionPos.y(key), z = SectionPos.z(key);
            var data = MeshyClient.section(x, y, z);
            boolean full = level.getChunkSource().getChunk(x, z, false) != null;
            if (me.lilyorb.meshy.client.BiomeRebuildPolicy.needsBuild(full,
                    MeshyClient.hasMeshChunk(x, z), data != null && (!data.quads().isEmpty() || !data.models().isEmpty())))
                rebuilds.add(key);
        }
        MeshyClient.recordRebuildBatch(rebuilds.size());
        for (long key : rebuilds) renderSectionManager.scheduleRebuild(SectionPos.x(key),
                SectionPos.y(key), SectionPos.z(key), false);
    }

    @Unique
    private void meshy$refreshFluidNeighbors(ChunkPos pos, Map<Integer, MeshyClient.SectionData> before,
                                             Map<Integer, MeshyClient.SectionData> after, Set<Long> rebuilds) {
        var keys = new HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (int y : keys) {
            var a = before.get(y);
            var b = after.get(y);
            if (a == b) continue;
            int mask = (a == null ? 0 : a.fluids().edges()) | (b == null ? 0 : b.fluids().edges());
            if (mask == 0) continue;
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int needed = (dx == 0 ? 0 : dx < 0 ? 1 : 2) | (dz == 0 ? 0 : dz < 0 ? 4 : 8);
                if ((mask & needed) != needed) continue;
                int x = pos.x() + dx, z = pos.z() + dz;
                if (level.getChunkSource().getChunk(x, z, false) == null) continue;
                for (int sy = Math.max(level.getMinSectionY(), y - 1); sy <= Math.min(level.getMaxSectionY(), y + 1); sy++)
                    rebuilds.add(SectionPos.asLong(x, sy, z));
            }
        }
    }

    @Unique
    private void meshy$refreshBiomeNeighbors(
            final ChunkPos pos,
            final Map<Integer, MeshyClient.SectionData> previous,
            final Map<Integer, MeshyClient.SectionData> replacement,
            final Set<Long> rebuilds, final Set<Long> cloneInvalidations
    ) {
        final Set<Integer> changed = new HashSet<>(previous.keySet());
        changed.addAll(replacement.keySet());

        for (final int sectionY : changed) {
            final var oldData = previous.get(sectionY);
            final var newData = replacement.get(sectionY);

            final int[] oldBiomes =
                    oldData == null ? null : oldData.biomeIds();

            final int[] newBiomes =
                    newData == null ? null : newData.biomeIds();

            // Skip sections whose biome data has not changed.
            if (Arrays.equals(oldBiomes, newBiomes)) continue;

            // Native biome containers remain authoritative while the full chunk is loaded.
            if (this.level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null) continue;
            cloneInvalidations.add(SectionPos.asLong(pos.x(), sectionY, pos.z()));
            SectionBiomes.forEachNeighbor(pos.x(), sectionY, pos.z(),
                    this.level.getMinSectionY(), this.level.getMaxSectionY(), rebuilds::add);
        }

    }
}
