package me.lilyorb.meshy.client;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.mesh.PackedModels;
import me.lilyorb.meshy.mesh.SectionBiomes;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.util.network.MeshBatch;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import static me.lilyorb.meshy.client.ClientStreaming.*;

public final class MeshyClient implements ClientModInitializer {
    private static final Map<ChunkPos, Column> MESHES = new ConcurrentHashMap<>();
    private static Map<ChunkPos, Change> changes = new HashMap<>();

    public static final class Change {
        private final boolean installed;
        private final int minY;
        private long geometry;
        private long biomes;
        private long foliage;
        private byte[] edges;

        private Change(final boolean installed, final int minY) {
            this.installed = installed;
            this.minY = minY;
        }

        public boolean installed() { return installed; }
        public boolean geometry(final int y) { return (geometry & bit(y)) != 0; }
        public boolean foliage(final int y) { return (foliage & bit(y)) != 0; }
        public boolean biomes(final int y) { return (biomes & bit(y)) != 0; }

        private long bit(final int y) {
            final int index = y - minY;
            return index < 0 || index >= Long.SIZE ? 0 : 1L << index;
        }

        public int edges(final int y) {
            final int index = y - minY;
            return edges == null || index < 0 || index >= edges.length ? 0 : edges[index];
        }

        private void record(final Column before, final Column after, final boolean authority) {
            final int count = (before == null ? after : before).sections.length;
            for (int i = 0; i < count; i++) {
                final SectionData old = before == null ? null : before.sections[i];
                final SectionData next = after == null ? null : after.sections[i];
                if (!authority && old == next) continue;
                if (old != next) geometry |= 1L << i;
                if (old != null && next != null && old.leaves().boundaryChanged(next.leaves()))
                    foliage |= 1L << i;
                if (authority || old == null || next == null || !Objects.equals(old.biomeIds(), next.biomeIds()))
                    biomes |= 1L << i;
                final int mask = (old == null ? 0 : old.fluids().edges()) | (next == null ? 0 : next.fluids().edges());
                if (mask == 0) continue;
                if (edges == null) edges = new byte[count];
                edges[i] |= (byte) mask;
            }
        }
    }

    private static void changing(final ChunkPos pos, final Column before, final Column after) {
        final Column source = before == null ? after : before;
        changes.computeIfAbsent(pos, key -> new Change(before != null, source.minY))
                .record(before, after, before == after);
    }

    public static Map<ChunkPos, Change> drainChanges(final boolean reset) {
        if (reset) {
            RECEIPTS.resetUploads();
            for (final var entry : MESHES.entrySet()) {
                changes.remove(entry.getKey());
                changing(entry.getKey(), null, entry.getValue());
            }
        }
        if (changes.isEmpty()) return Map.of();
        final var result = changes;
        changes = new HashMap<>();
        return result;
    }

    public static final class Column {
        private final long revision;
        private final int minY;
        private final SectionData[] sections;

        private Column(final long revision, final int minY, final SectionData[] sections) {
            this.revision = revision;
            this.minY = minY;
            this.sections = sections;
        }

        public SectionData get(final int y) {
            final int index = y - minY;
            return index < 0 || index >= sections.length ? null : sections[index];
        }
    }

    public static void recordRebuildBatch(final int count) { ClientMeshMetrics.rebuilt(count); }
    public static void recordStaleOutput() { ClientMeshMetrics.stale(); }
    public record SectionData(List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models,
                              FluidIndex fluids, PackedBiomes biomeIds, LeafOcclusion.Mask leaves) {
        public SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models, final int[] biomeIds) {
            this(quads, models, biomeIds == null ? null : new PackedBiomes(biomeIds));
        }
        SectionData(final List<MeshPayload.Quad> quads, final List<MeshPayload.ModelBlock> models,
                            final PackedBiomes biomeIds) {
            this(MeshyConfig.packedQuads() ? me.lilyorb.meshy.mesh.PackedQuads.pack(quads) : quads,
                    PackedModels.pack(models), FluidIndex.build(models, id -> !Block.stateById(id).getFluidState().isEmpty()), biomeIds,
                    LeafOcclusion.Mask.build(models, id -> Block.stateById(id).is(net.minecraft.tags.BlockTags.LEAVES)));
        }
        public MeshPayload.ModelBlock fluid(final int x, final int y, final int z) {
            final int index = fluids.descriptor(SectionBiomes.index(x, y, z));
            return index < 0 ? null : models.get(index);
        }
    }
    public static Column column(final ChunkPos pos) { return MESHES.get(pos); }
    static int meshCount() { return MESHES.size(); }
    static int changeCount() { return changes.size(); }
    public static boolean inactive() { return !negotiated || MESHES.isEmpty(); }
    public static boolean hasMeshChunk(final int x, final int z) {
        return MESHES.containsKey(new ChunkPos(x, z));
    }
    public static void onVanillaChunkForgotten(final ChunkPos pos) {
        final Column column = MESHES.get(pos);
        if (currentLevel != null && column != null) {
            changing(pos, column, column);
            currentLevel.onChunkLoaded(pos);
        }
    }
    public static long revision(final int x, final int z) {
        final Column column = MESHES.get(new ChunkPos(x, z));
        return column == null ? -1 : column.revision;
    }

    private static long fluidAt(final int x, final int y, final int z) {
        final Column sections = MESHES.get(new ChunkPos(x >> 4, z >> 4));
        final SectionData data = sections == null ? null : sections.get(y >> 4);
        if (data == null) return -1L;
        final int index = data.fluids().descriptor(SectionBiomes.index(x, y, z));
        return index < 0 ? -1L : PackedModels.stateAndLight(data.models(), index);
    }

    public static BlockState fluidBlockAt(final int x, final int y, final int z) {
        final long sample = fluidAt(x, y, z);
        return sample < 0 ? null : Block.stateById((int) (sample >>> 8));
    }

    public static int fluidLightAt(final int x, final int y, final int z) {
        final long sample = fluidAt(x, y, z);
        return sample < 0 ? -1 : (int) sample & 255;
    }

    public static PackedBiomes biomeIdsAt(final int x, final int y, final int z) {
        final SectionData data = section(x, y, z);
        return data == null ? null : data.biomeIds();
    }

    public static SectionData section(final int x, final int y, final int z) {
        final Column column = MESHES.get(new ChunkPos(x, z));
        return column == null ? null : column.get(y);
    }

    static final BuildReceipts RECEIPTS = new BuildReceipts();
    @Override
    public void onInitializeClient() {
        ClientStreaming.register();
    }

    public static void recordBuild(final long nanos, final boolean empty) {
        ClientMeshMetrics.built(nanos, empty);
    }

    public static void recordRetainedSection() { ClientMeshMetrics.retained(); }

    public static void scheduled(final ChunkPos pos) {
        if (!RECEIPTS.waiting(pos)) return;
        final Column column = MESHES.get(pos);
        if (column == null) return;
        long geometry = 0;
        for (int i = 0; i < column.sections.length; i++) {
            final SectionData section = column.sections[i];
            if (section == null || !section.quads().isEmpty() || !section.models().isEmpty()) geometry |= 1L << i;
        }
        RECEIPTS.scheduled(pos, column.revision, geometry);
    }

    public static void markBuilt(final int x, final int y, final int z, final long revision) {
        RECEIPTS.built(new ChunkPos(x, z), y, revision);
    }

    public static void flushReadyAcks() {
        if (!RECEIPTS.hasReady() || !negotiated || !ClientPlayNetworking.canSend(MeshReadyPayload.TYPE)) return;
        RECEIPTS.flush(ClientPlayNetworking::send);
    }

    static void clear() {
        MeshParityAudit.clear();
        ClientMeshMetrics.clearCounters();
        ClientStreaming.cancelPending();
        RECEIPTS.clear();
        MESHES.clear();
        changes = new HashMap<>();
    }

    static boolean unload(final ChunkPos pos, final long revision) {
        final Column current = MESHES.get(pos);
        if (current == null || revision < current.revision) return false;
        ClientMeshMetrics.unloaded();
        RECEIPTS.remove(pos);
        changing(pos, current, null);
        MESHES.remove(pos);
        return true;
    }

    static void publish(final ChunkPos pos, final Assembly transaction, final MeshBatch batch, final int minY) {
        final SectionData[] next = batch.base() == -1
                ? new SectionData[batch.sections()] : MESHES.get(pos).sections.clone();
        PackedBiomes previous = null;
        SectionData empty = null;
        for (final var part : transaction.finish()) {
            final int index = part.y() - minY;
            if (next[index] != null && part.field().equals(next[index].biomeIds()))
                previous = next[index].biomeIds();
            else if (!part.field().equals(previous)) previous = part.field();
            if (part.quads().isEmpty() && part.models().isEmpty()) {
                if (empty == null || empty.biomeIds() != previous)
                    empty = new SectionData(List.of(), List.of(), previous);
                next[index] = empty;
            } else next[index] = new SectionData(part.quads(), part.models(), previous);
        }
        final Column column = new Column(transaction.revision(), minY, next);
        final Column before = MESHES.put(pos, column);
        changing(pos, before, column);
        if (batch.needsAck()) RECEIPTS.begin(pos, transaction.revision(), batch.ticket(),
                minY, batch.sections());
        else RECEIPTS.remove(pos);
        ClientMeshMetrics.published(transaction.started());
    }
}
