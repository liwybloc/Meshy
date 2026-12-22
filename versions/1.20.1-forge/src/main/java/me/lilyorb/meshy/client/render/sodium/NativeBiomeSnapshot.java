package me.lilyorb.meshy.client.render.sodium;

import me.lilyorb.meshy.mesh.PackedBiomes;
import java.util.ArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import me.lilyorb.meshy.client.MeshyClient;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.LevelChunk;

public record NativeBiomeSnapshot(List<Source> sections) {
    private static final NativeBiomeSnapshot EMPTY = new NativeBiomeSnapshot(List.of());
    public static NativeBiomeSnapshot capture(final ClientLevel level, final int x, final int z) {
        return capture(level, level.getChunkSource().getChunk(x, z, false), x, z);
    }

    public static NativeBiomeSnapshot capture(final ClientLevel level, final LevelChunk chunk,
                                               final int x, final int z) {
        if (!hasRemoteNeighbor(x, z)) return EMPTY;
        return captureSections(level, chunk, x, z);
    }

    private static boolean hasRemoteNeighbor(final int x, final int z) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            if (MeshyClient.hasMeshChunk(x + dx, z + dz)) return true;
        }
        return false;
    }

    private static NativeBiomeSnapshot captureSections(final ClientLevel level, final LevelChunk chunk,
                                                        final int x, final int z) {
        final List<Source> sections = new ArrayList<>();
        for (int y = level.getMinSection(); y <= level.getMaxSection() - 1; y++) {
            sections.add(chunk == null ? new Source(null, MeshyClient.biomeIdsAt(x, y, z))
                    : new Source(chunk.getSection(level.getSectionIndexFromSectionY(y)).getBiomes(), null));
        }
        return new NativeBiomeSnapshot(sections);
    }

    public void refresh(final ClientLevel level, final int x, final int z) {
        if (this.sections.isEmpty()) return;
        final NativeBiomeSnapshot next = captureSections(level, level.getChunkSource().getChunk(x, z, false), x, z);
        final var registry = level.registryAccess().registryOrThrow(Registries.BIOME);
        final var rebuilds = new LongOpenHashSet();
        for (int i = 0; i < this.sections.size(); i++) {
            final Source before = this.sections.get(i);
            final Source after = next.sections.get(i);
            final boolean changed = !before.matches(after, registry);
            if (changed) SectionBiomes.forEachNeighbor(x, level.getMinSection() + i, z,
                    level.getMinSection(), level.getMaxSection() - 1, rebuilds::add);
        }
        if (rebuilds.isEmpty()) return;
        final var renderer = SodiumWorldRenderer.instanceNullable();
        if (!(renderer instanceof final SodiumRendererAccess access)) return;
        final var manager = access.meshy$getSectionManager();
        if (manager == null) return;
        for (final var it = rebuilds.iterator(); it.hasNext();) {
            final long key = it.nextLong();
            manager.scheduleRebuild(SectionPos.x(key), SectionPos.y(key),
                    SectionPos.z(key), false);
        }
    }

    public record Source(PalettedContainerRO<Holder<Biome>> nativeData, PackedBiomes remoteData) {
        public boolean matches(final Source other, final Registry<Biome> registry) {
            if (this.equals(other)) return true;
            if (this.uniform() && other.uniform()) return this.id(0, registry) == other.id(0, registry);
            for (int cell = 0; cell < SectionBiomes.SIZE; cell++) {
                if (this.nativeData != null && other.nativeData != null) {
                    if (this.nativeData.get(cell >> 2 & 3, cell >> 10, cell >> 6 & 3)
                            != other.nativeData.get(cell >> 2 & 3, cell >> 10, cell >> 6 & 3)) return false;
                } else if (this.id(cell, registry) != other.id(cell, registry)) return false;
            }
            return true;
        }

        private boolean uniform() {
            return this.nativeData != null ? !this.nativeData.maybeHas(value -> value != this.nativeData.get(0, 0, 0))
                    : this.remoteData == null || this.remoteData.uniform();
        }

        private int id(final int cell, final Registry<Biome> registry) {
            if (this.nativeData != null) return registry.getId(this.nativeData.get(cell >> 2 & 3, cell >> 10, cell >> 6 & 3).value());
            return this.remoteData == null ? -1 : this.remoteData.get(cell);
        }
    }
}
