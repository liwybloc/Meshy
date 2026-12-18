package me.lilyorb.meshy.mixin.sodium;

import java.util.*;
import me.lilyorb.meshy.client.MeshyClient;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class NativeWorldRendererMixin {
    @Shadow private RenderSectionManager renderSectionManager;
    @Shadow private ClientLevel level;
    @Unique private RenderSectionManager meshy$manager;
    @Unique private final Map<ChunkPos, Map<Integer, MeshyClient.SectionData>> meshy$installed = new HashMap<>();

    @Inject(method = "processChunkEvents", at = @At("TAIL"))
    private void meshy$syncSections(CallbackInfo ci) {
        if (meshy$manager != renderSectionManager) {
            meshy$installed.clear();
            meshy$manager = renderSectionManager;
        }
        if (level == null || renderSectionManager == null) return;
        final var tracker = ChunkTrackerHolder.get(level);
        var desired = MeshyClient.meshes();
        for (var iterator = meshy$installed.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var pos = entry.getKey();
            final boolean full = level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null;
            final var replacement = desired.get(pos);
            if (replacement == entry.getValue()) continue;
            if (replacement == null) {
                meshy$refreshFluidNeighbors(pos, entry.getValue());
                if (full) {
                    for (int sectionY = level.getMinSectionY(); sectionY <= level.getMaxSectionY(); sectionY++)
                        renderSectionManager.scheduleRebuild(pos.x(), sectionY, pos.z(), false);
                } else {
                    tracker.onChunkStatusRemoved(pos.x(), pos.z(), 3);
                }
                iterator.remove();
                continue;
            }
            for (final int sectionY : entry.getValue().keySet()) {
                renderSectionManager.scheduleRebuild(pos.x(), sectionY, pos.z(), false);
            }
            for (final int sectionY : replacement.keySet()) {
                if (!entry.getValue().containsKey(sectionY))
                    renderSectionManager.onSectionAdded(pos.x(), sectionY, pos.z());
            }
            entry.setValue(replacement);
            meshy$refreshFluidNeighbors(pos, replacement);
        }
        for (var entry : desired.entrySet()) {
            var pos = entry.getKey();
            if (meshy$installed.get(pos) == entry.getValue()) continue;
            tracker.onChunkStatusAdded(pos.x(), pos.z(), 3);
            if (level.getChunkSource().getChunk(pos.x(), pos.z(), false) != null) {
                for (final int sectionY : entry.getValue().keySet())
                    renderSectionManager.onSectionAdded(pos.x(), sectionY, pos.z());
                for (int sectionY = level.getMinSectionY(); sectionY <= level.getMaxSectionY(); sectionY++)
                    renderSectionManager.scheduleRebuild(pos.x(), sectionY, pos.z(), false);
            }
            meshy$installed.put(pos, entry.getValue());
            meshy$refreshFluidNeighbors(pos, entry.getValue());
        }
    }

    @Unique
    private void meshy$refreshFluidNeighbors(final ChunkPos pos,
                                             final Map<Integer, MeshyClient.SectionData> sections) {
        final int[][] offsets = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        for (int direction = 0; direction < offsets.length; direction++) {
            final int x = pos.x() + offsets[direction][0];
            final int z = pos.z() + offsets[direction][1];
            if (this.level.getChunkSource().getChunk(x, z, false) == null) continue;
            for (final var section : sections.entrySet()) {
                if (!meshy$hasFluidEdge(section.getValue().fluidStates(), direction)) continue;
                this.renderSectionManager.scheduleRebuild(x, section.getKey(), z, false);
                this.renderSectionManager.scheduleRebuild(x, section.getKey() - 1, z, false);
                this.renderSectionManager.scheduleRebuild(x, section.getKey() + 1, z, false);
            }
        }
    }

    @Unique
    private static boolean meshy$hasFluidEdge(final int[] states, final int direction) {
        if (states == null) return false;
        for (int y = 0; y < 16; y++) for (int u = 0; u < 16; u++) {
            final int x = direction == 0 ? 0 : direction == 1 ? 15 : u;
            final int z = direction == 2 ? 0 : direction == 3 ? 15 : u;
            if (states[y << 8 | z << 4 | x] != 0) return true;
        }
        return false;
    }
}
