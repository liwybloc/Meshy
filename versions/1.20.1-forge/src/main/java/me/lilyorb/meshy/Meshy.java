package me.lilyorb.meshy;

import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.MeshParityCommand;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import me.lilyorb.meshy.util.ChunkDelivery;
import me.lilyorb.meshy.util.ChunkTransitions;
import me.lilyorb.meshy.util.MeshJobs;
import me.lilyorb.meshy.util.PlayerStreams;
import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshAuditResultPayload;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.network.CompressedMeshPayload;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.network.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.simple.SimpleChannel;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

@Mod("meshy")
public final class Meshy {

    private static final String PROTOCOL = Integer.toString(MeshCapabilitiesPayload.PROTOCOL);

    @SuppressWarnings("removal")
    public static final SimpleChannel CHANNEL =
        NetworkRegistry.newSimpleChannel(
            new ResourceLocation("meshy", "main"),
            () -> PROTOCOL,
            NetworkRegistry.acceptMissingOr(PROTOCOL::equals),
            NetworkRegistry.acceptMissingOr(PROTOCOL::equals)
        );

    public record Codec<T>(java.util.function.BiConsumer<FriendlyByteBuf, T> writer,
                           java.util.function.Function<FriendlyByteBuf, T> reader) {
        public void encode(final FriendlyByteBuf buffer, final T value) { writer.accept(buffer, value); }
        public T decode(final FriendlyByteBuf buffer) { return reader.apply(buffer); }
    }

    private static <T> void bind(final int id, final Class<T> type, final Codec<T> codec,
                                 final NetworkDirection direction,
                                 final java.util.function.BiConsumer<T, NetworkEvent.Context> receiver) {
        CHANNEL.messageBuilder(type, id, direction)
                .encoder((final T message, final FriendlyByteBuf buffer) -> codec.encode(buffer, message))
                .decoder(codec::decode)
                .consumerMainThread((message, supplier) -> receiver.accept(message, supplier.get()))
                .add();
    }

    private static void registerForgeNetwork() {
        bind(0, LightPayload.class, LightPayload.CODEC, NetworkDirection.PLAY_TO_CLIENT,
                (message, context) -> me.lilyorb.meshy.client.ClientStreaming.receive(message, context.getNetworkManager()));
        bind(1, CompressedMeshPayload.class, CompressedMeshPayload.CODEC, NetworkDirection.PLAY_TO_CLIENT,
                (message, context) -> me.lilyorb.meshy.client.ClientStreaming.receive(message, context.getNetworkManager()));
        bind(2, MeshAuditRequestPayload.class, MeshAuditRequestPayload.CODEC, NetworkDirection.PLAY_TO_CLIENT,
                (message, context) -> me.lilyorb.meshy.client.ClientStreaming.receive(message, context.getNetworkManager()));
        bind(3, MeshAuditMeshPayload.class, MeshAuditMeshPayload.CODEC, NetworkDirection.PLAY_TO_CLIENT,
                (message, context) -> me.lilyorb.meshy.client.ClientStreaming.receive(message, context.getNetworkManager()));
        bind(4, MeshControlPayload.class, MeshControlPayload.CODEC, NetworkDirection.PLAY_TO_CLIENT,
                (message, context) -> me.lilyorb.meshy.client.ClientStreaming.receive(message, context.getNetworkManager()));
        bind(5, MeshAuditResultPayload.class, MeshAuditResultPayload.CODEC, NetworkDirection.PLAY_TO_SERVER,
                (message, context) -> MeshParityCommand.receive(java.util.Objects.requireNonNull(context.getSender()), message));
        bind(6, MeshCapabilitiesPayload.class, MeshCapabilitiesPayload.CODEC, NetworkDirection.PLAY_TO_SERVER,
                (message, context) -> ChunkDelivery.receive(java.util.Objects.requireNonNull(context.getSender()), message));
        bind(7, MeshReadyPayload.class, MeshReadyPayload.CODEC, NetworkDirection.PLAY_TO_SERVER,
                (message, context) -> ChunkDelivery.receive(java.util.Objects.requireNonNull(context.getSender()), message));
    }

    public static void send(final ServerPlayer player, final Object message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    public Meshy() {
        MeshyConfig.load();

        registerForgeNetwork();
        registerCommon();
        if (net.minecraftforge.fml.loading.FMLEnvironment.dist.isClient()) {
            me.lilyorb.meshy.client.ClientStreaming.register();
        }

        MinecraftForge.EVENT_BUS.addListener(
            this::onServerTick
        );
    }

    private void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            ChunkTransitions.tick(event.getServer());
        }
    }

    private void registerCommon() {
        MeshParityCommand.register();
        BandwidthDebug.register();
        ChunkDelivery.register();
        MeshJobs.register();
        PlayerStreams.register();
    }

    public static boolean isMeshReady(
            final ServerPlayer player,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.isMeshReady(player, chunk);
    }

    public static CompletableFuture<PreparedChunk> prepareAuditChunk(
            final ServerPlayer player,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.prepareAuditChunk(player, chunk);
    }

    public static CompletableFuture<?> captureJob(
            final ServerLevel level,
            final ChunkPos pos,
            final long revision
    ) {
        return MeshJobs.captureJob(level, pos, revision);
    }

    public static long auditRevision(
            final ServerLevel level,
            final ChunkPos pos
    ) {
        return MeshJobs.auditRevision(level, pos);
    }

    public static boolean sendChunkData(
            final ServerPlayer player,
            final ServerLevel level,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.sendChunkData(player, level, chunk);
    }

    public static void dropChunk(
            final ServerPlayer player,
            final ChunkPos pos
    ) {
        ChunkDelivery.dropChunk(player, pos);
    }

    public static void blockChanged(
            final ServerLevel level,
            final BlockPos pos
    ) {
        MeshJobs.blockChanged(level, pos);
    }

    public static void lightChanged(
            final ServerLevel level,
            final SectionPos section
    ) {
        MeshJobs.lightChanged(level, section);
    }

    public static void flushMeshes(final ServerPlayer player) {
        PlayerStreams.flushMeshes(player);
    }
}
