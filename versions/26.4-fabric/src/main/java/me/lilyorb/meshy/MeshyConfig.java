
package me.lilyorb.meshy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import com.moandjiezana.toml.Toml;

import net.fabricmc.loader.api.FabricLoader;

public final class MeshyConfig {

    private static Toml config;

    private MeshyConfig() {
    }

    public static void load() {
        final Path configDir = FabricLoader.getInstance().getConfigDir();

        final Path path = configDir.resolve("meshy.toml");

        try {
            Files.createDirectories(path.getParent());

            if (Files.notExists(path)) {
                try (final InputStream template =
                             MeshyConfig.class.getResourceAsStream("/meshy.toml")) {

                    if (template == null) {
                        throw new IllegalStateException(
                                "Missing bundled Meshy config template"
                        );
                    }

                    Files.copy(template, path);
                }
            }

            config = new Toml().read(path.toFile());

        } catch (final IOException exception) {
            throw new IllegalStateException(
                    "Could not load Meshy config: " + path,
                    exception
            );
        }
    }

    public static boolean packedQuads() {
        return config == null ||
                !Boolean.FALSE.equals(config.getBoolean("packed_quads"));
    }

    public static boolean enabled(final String feature) {
        return !Boolean.FALSE.equals(get().getBoolean(feature));
    }

    public static Toml get() {
        if (config == null) {
            throw new IllegalStateException(
                    "Meshy config has not been loaded"
            );
        }

        return config;
    }
}
