package me.lilyorb.meshy.server.diagnostics;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import me.lilyorb.meshy.Meshy;
import me.lilyorb.meshy.server.diagnostics.BandwidthStats.Extra;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import static me.lilyorb.meshy.server.diagnostics.BandwidthDebug.*;

final class BandwidthCommands {
    private BandwidthCommands() {}

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) ->
                dispatcher.register(Commands.literal("meshy").then(command()).then(captureCommand())));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> captureCommand() {
        return Commands.literal("capture").requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_ADMINS))
                .then(Commands.literal("start").executes(context -> startCapture(context.getSource())))
                .then(Commands.literal("stop").executes(context -> {
                    if (writer != null) writer.stop();
                    sources = null;
                    return captureStatus(context.getSource());
                }))
                .then(Commands.literal("status").executes(context -> captureStatus(context.getSource())));
    }

    private static int startCapture(final CommandSourceStack source) {
        if (writer != null && writer.busy()) return captureStatus(source);
        final MinecraftServer server = source.getServer();
        if (active == null && !open(server)) {
            source.sendFailure(Component.literal("Cannot measure vanilla packets"));
            return 0;
        }
        final var directory = server.getServerDirectory().resolve("meshy").resolve("captures");
        writer = new TerrainWriter(directory,active.threshold);
        sources = new TerrainSources();
        missed = 0;
        source.sendSuccess(() -> Component.literal("Meshy capture enabled with bandwidth estimates. "
                + "Local files include chunk coordinates, terrain, biomes and light."),false);
        return captureStatus(source);
    }

    private static int captureStatus(final CommandSourceStack source) {
        final String message = writer == null ? "No Meshy capture" : writer.status() + ", unavailable " + missed;
        source.sendSuccess(() -> Component.literal(message),false);
        return 1;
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
}
