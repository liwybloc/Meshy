package me.lilyorb.meshy.server.diagnostics;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.List;
import java.util.function.Consumer;
import me.lilyorb.meshy.MeshyConfig;
import me.lilyorb.meshy.network.MeshBatchPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.server.diagnostics.BandwidthStats.Extra;
import me.lilyorb.meshy.server.diagnostics.PacketMeter.Size;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BandwidthDebug {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy bandwidth");
    private static BandwidthDebug active;
    private final PacketMeter meter;
    private final int threshold;
    private BandwidthStats total;
    private BandwidthStats window;
    private long since;
    private boolean warned;

    private BandwidthDebug(final MinecraftServer server) {
        threshold = server.getCompressionThreshold();
        meter = new PacketMeter(server.registryAccess(), threshold);
        reset();
    }

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) ->
                dispatcher.register(Commands.literal("meshy").then(command())));
    }

    static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("bandwidth")
                .requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_ADMINS))
                .executes(context -> status(context.getSource(), false))
                .then(Commands.literal("status").executes(context -> status(context.getSource(), false)))
                .then(Commands.literal("start").executes(context -> start(context.getSource())))
                .then(Commands.literal("reset").executes(context -> reset(context.getSource())))
                .then(Commands.literal("stop").executes(context -> status(context.getSource(), true)));
    }

    public static void onStart(final MinecraftServer server) {
        close();
        if (Boolean.TRUE.equals(MeshyConfig.get().getBoolean("bandwidth_debug"))) open(server);
    }

    private static boolean open(final MinecraftServer server) {
        try {
            active = new BandwidthDebug(server);
            LOGGER.info("Meshy bandwidth estimates enabled. Encoding comparison packets costs server CPU.");
            return true;
        } catch (final RuntimeException | LinkageError error) {
            LOGGER.warn("Could not start Meshy bandwidth estimates", error);
            return false;
        }
    }

    public static void close() {
        if (active == null) return;
        final BandwidthDebug previous = active;
        active = null;
        previous.meter.close();
    }

    private static int start(final CommandSourceStack source) {
        if (active != null) return status(source, false);
        if (!open(source.getServer())) {
            source.sendFailure(Component.literal("Could not start estimates. Check the server log."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("Meshy bandwidth estimates started. Extra encoding costs server CPU."), false);
        return 1;
    }

    private static int status(final CommandSourceStack source, final boolean stop) {
        if (active == null) {
            source.sendSuccess(() -> Component.literal("Meshy bandwidth estimates off. Use /meshy bandwidth start."), false);
            return 0;
        }
        final String report = active.total.summary(System.nanoTime(), active.threshold);
        if (stop) close();
        source.sendSuccess(() -> Component.literal(report + (stop ? "\nMeasurement stopped." : "")), false);
        return 1;
    }

    private static int reset(final CommandSourceStack source) {
        if (active == null) return status(source, false);
        active.reset();
        source.sendSuccess(() -> Component.literal("Meshy bandwidth counters reset."), false);
        return 1;
    }

    private void reset() {
        since = System.nanoTime();
        total = new BandwidthStats(since);
        window = new BandwidthStats(since);
    }

    public static void tick() {
        if (active == null) return;
        final long now = System.nanoTime();
        if (now - active.since < 60_000_000_000L) return;
        if (!active.window.empty()) LOGGER.info("{}", active.window.summary(now, active.threshold));
        active.since = now;
        active.window = new BandwidthStats(now);
    }

    private void sample(final Consumer<BandwidthDebug> action) {
        try {
            action.accept(this);
        } catch (final RuntimeException | LinkageError error) {
            total.failed();
            window.failed();
            if (warned) return;
            warned = true;
            LOGGER.warn("Skipping incomplete bandwidth sample. Further errors are counted in the report.", error);
        }
    }

    public static void full(final ClientboundLevelChunkWithLightPacket packet) {
        if (active == null) return;
        active.sample(debug -> {
            final Size size = debug.meter.measure(packet);
            debug.total.full(size);
            debug.window.full(size);
        });
    }

    public static void remote(final ServerLevel level, final LevelChunk chunk, final List<MeshBatchPayload> batches,
                              final ClientboundLightUpdatePacket lighting) {
        if (active == null) return;
        active.sample(debug -> {
            final Size mesh = debug.batches(batches);
            final Size light = debug.meter.measure(lighting);
            final Size baseline = debug.meter.measure(new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null));
            debug.total.mesh(mesh, batches.size(), light, baseline);
            debug.window.mesh(mesh, batches.size(), light, baseline);
            debug.total.geometry(batches, mesh, light, baseline);
            debug.window.geometry(batches, mesh, light, baseline);
        });
    }

    private Size batches(final List<MeshBatchPayload> batches) {
        Size sum = Size.ZERO;
        for (final MeshBatchPayload packet : batches) sum = sum.plus(meter.measure(packet));
        return sum;
    }

    private void extra(final Extra kind, final Size size) {
        total.extra(kind, size);
        window.extra(kind, size);
    }

    public static void updates(final List<MeshBatchPayload> batches, final boolean handoff) {
        if (active != null) active.sample(debug ->
                debug.extra(handoff ? Extra.HANDOFF : Extra.REFRESH, debug.batches(batches)));
    }

    public static void extraFull(final ClientboundLevelChunkWithLightPacket packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.FULL, debug.meter.measure(packet)));
    }

    public static void light(final ClientboundLightUpdatePacket packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.LIGHT, debug.meter.measure(packet)));
    }

    public static void forget(final ClientboundForgetLevelChunkPacket packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.HANDOFF, debug.meter.measure(packet)));
    }

    public static void control(final MeshControlPayload packet) {
        if (active != null) active.sample(debug -> debug.extra(Extra.CONTROL, debug.meter.measure(packet)));
    }
}
