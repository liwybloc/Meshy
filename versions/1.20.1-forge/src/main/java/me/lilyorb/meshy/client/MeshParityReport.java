package me.lilyorb.meshy.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import me.lilyorb.meshy.network.MeshAuditResultPayload;
import net.minecraft.client.Minecraft;

public final class MeshParityReport {
    private static long lastTimestampMillis;

    private MeshParityReport() { }

    public static Path write(final MeshAuditResultPayload result, final String details) throws IOException {
        final Path directory = Minecraft.getInstance().gameDirectory.toPath()
                .resolve("meshy").resolve("parity_test");
        Files.createDirectories(directory);
        long timestamp = Math.max(System.currentTimeMillis(), lastTimestampMillis + 1);
        final String body = "Request nonce: " + result.nonce() + "\n"
                + "Paired sections compared: " + result.checkedSections() + "\n"
                + "Missing client chunk: " + result.missingChunks() + "\n"
                + "Server mesh digest mismatches: " + result.digestMismatches() + "\n"
                + "Unresolved paired sections: " + result.missingSections() + "\n"
                + "Incomplete comparison: " + result.unreadyChunks() + "\n"
                + "Mismatched sections: " + result.gpuMismatches() + "\n"
                + "First mismatch: " + (result.firstMismatch().isEmpty() ? "none" : result.firstMismatch()) + "\n"
                + "\nChunk results:\n" + details;
        while (true) {
            final Path path = directory.resolve("parity_test_" + timestamp + ".mpt");
            try {
                Files.writeString(path, "Meshy parity test\nUnix time (milliseconds): "
                                + timestamp + "\n" + body,
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                lastTimestampMillis = timestamp;
                return path;
            } catch (final FileAlreadyExistsException ignored) {
                timestamp++;
            }
        }
    }
}
