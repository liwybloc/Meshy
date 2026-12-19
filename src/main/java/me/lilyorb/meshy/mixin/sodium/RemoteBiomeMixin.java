package me.lilyorb.meshy.mixin.sodium;

import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.client.MeshyClient;
import net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSection;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ClonedChunkSection.class, remap = false)
public abstract class RemoteBiomeMixin {

    @Shadow
    @Final
    @Mutable
    private PalettedContainerRO<Holder<Biome>> biomeData;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void meshy$remoteBiomes(
            final Level level,
            final LevelChunk chunk,
            final LevelChunkSection section,
            final SectionPos pos,
            final CallbackInfo ci
    ) {
        if (!(level instanceof final ClientLevel clientLevel)) return;

        
        if (clientLevel.getChunkSource()
                .getChunk(pos.x(), pos.z(), false) != null) {
            return;
        }

        final var biomeIds = MeshyClient.biomeIdsAt(
                pos.x(), pos.y(), pos.z()
        );

        if (biomeIds == null) return;

        final var registry = level.registryAccess()
                .lookupOrThrow(Registries.BIOME);

        final var first = registry.get(biomeIds.get(0));
        if (first.isEmpty()) return;
        final PalettedContainer<Holder<Biome>> container = PalettedContainerFactory.create(registry)
                .createForBiomes().recreate(first.get(), 0);
        if (!biomeIds.uniform()) {
            final var palette = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Holder<Biome>>();
            for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                final int id = biomeIds.get(SectionBiomes.index(x, y, z));
                if (id == biomeIds.get(0)) continue;
                Holder<Biome> biome = palette.get(id);
                if (biome == null) {
                    biome = registry.get(id).orElse(null);
                    if (biome == null) return;
                    palette.put(id, biome);
                }
                container.setUnchecked(x, y, z, biome);
            }
        }
        this.biomeData = container;
    }
}
