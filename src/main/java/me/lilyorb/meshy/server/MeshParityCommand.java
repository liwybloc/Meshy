package me.lilyorb.meshy.server;

import java.util.Map;
import java.util.WeakHashMap;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import me.lilyorb.meshy.Meshy;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import me.lilyorb.meshy.network.MeshAuditResultPayload;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

public final class MeshParityCommand {
    private record Pending(long nonce, net.minecraft.server.level.ServerLevel level, ChunkPos pos, long revision) {}
    private static final Map<ServerPlayer, Pending> PENDING = new WeakHashMap<>();
    private static long nextNonce;
    private static final Map<ServerPlayer, Long> LAST_START = new WeakHashMap<>();

    private MeshParityCommand() { }

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) -> dispatcher.register(
                Commands.literal("meshy").then(Commands.literal("parity_test")
                        .executes(context -> run(context.getSource())))));
        ServerPlayNetworking.registerGlobalReceiver(MeshAuditResultPayload.TYPE, (result, context) ->
                context.server().execute(() -> receive(context.player(), result)));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, _) -> {
            LAST_START.remove(handler.player);
            PENDING.remove(handler.player);
        });
    }

    public static void clear() { PENDING.clear(); LAST_START.clear(); }

    private static int run(final CommandSourceStack source) throws CommandSyntaxException {
        final ServerPlayer player = source.getPlayerOrException();
        final long now = System.nanoTime();
        final Long last = LAST_START.get(player);
        if (last != null && now - last < 30_000_000_000L) {
            source.sendFailure(Component.literal("Please wait 30 seconds between Meshy audits."));
            return 0;
        }
        if (!ServerPlayNetworking.canSend(player, MeshAuditRequestPayload.TYPE)
                || !ServerPlayNetworking.canSend(player, MeshAuditMeshPayload.TYPE)) {
            source.sendFailure(Component.literal("Meshy parity test requires a compatible Meshy client."));
            return 0;
        }
        final ChunkPos pos = player.chunkPosition();
        final LevelChunk chunk = player.level().getChunkSource().getChunkNow(pos.x(), pos.z());
        if (chunk == null) {
            source.sendFailure(Component.literal("The current chunk is not loaded yet."));
            return 0;
        }
        LAST_START.put(player, now);
        final var job = Meshy.prepareAuditChunk(player, chunk);
        if (job == null) {
            source.sendFailure(Component.literal("Mesh worker queue is full; try again shortly."));
            return 0;
        }
        final long nonce = ++nextNonce;
        final var level = player.level();
        final Pending pending = new Pending(nonce, level, pos, Meshy.auditRevision(level,pos));
        PENDING.put(player, pending);
        job.whenComplete((prepared, error) -> source.getServer().execute(() -> {
            if (PENDING.get(player) != pending) return;
            if (error != null || prepared == null || player.level() != level
                    || !player.chunkPosition().equals(pos)
                    || prepared.revision() != Meshy.auditRevision(level, pos)) {
                PENDING.remove(player);
                player.sendSystemMessage(Component.literal("Meshy parity preparation failed or the chunk changed."));
                return;
            }
            final long scene;
            try {
                scene = me.lilyorb.meshy.AuditScene.sample(level,pos.x(),pos.z());
            } catch (final IllegalStateException missing) {
                PENDING.remove(player);
                player.sendSystemMessage(Component.literal("Meshy parity needs nine loaded chunks."));
                return;
            }
            player.connection.send(new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null));
            ServerPlayNetworking.send(player, new MeshAuditRequestPayload(nonce, pos.x(), pos.z(),
                    prepared.revision(), prepared.contentHash(), prepared.sectionCount(),
                    prepared.payloads().size(),scene));
            for (final var piece : prepared.payloads()) {
                ServerPlayNetworking.send(player, new MeshAuditMeshPayload(nonce, piece));
            }
            player.sendSystemMessage(Component.literal("Meshy parity: sent current chunk data and "
                    + prepared.payloads().size() + " server mesh parts; waiting for Sodium's native build."));
        }));
        source.sendSuccess(() -> Component.literal("Preparing parity test for current chunk " + pos + "..."), false);
        return 1;
    }

    private static void receive(final ServerPlayer player, final MeshAuditResultPayload result) {
        final Pending pending = PENDING.get(player);
        if (pending == null || pending.nonce() != result.nonce()) return;
        PENDING.remove(player);
        if (player.level() != pending.level() || !pending.pos().equals(player.chunkPosition())
                || Meshy.auditRevision(player.level(),pending.pos()) != pending.revision()) {
            player.sendSystemMessage(Component.literal("Meshy parity INCOMPLETE. Player or source chunk changed."));
            return;
        }
        final boolean incomplete = result.missingChunks() != 0 || result.staleChunks() != 0
                || result.digestMismatches() != 0 || result.missingSections() != 0 || result.unreadyChunks() != 0
                || result.checkedSections() == 0;
        final String status = incomplete ? "INCOMPLETE" : result.gpuMismatches() > 0 ? "FAIL" : "MATCH";
        player.sendSystemMessage(Component.literal("Meshy production vertex comparison " + status + " · "
                + result.checkedSections() + " paired sections, " + result.gpuMismatches()
                + " mismatches. See meshy/parity_test in your game directory."));
        if (!result.firstMismatch().isEmpty()) {
            player.sendSystemMessage(Component.literal("First mismatch: " + result.firstMismatch()));
        }
    }
}
