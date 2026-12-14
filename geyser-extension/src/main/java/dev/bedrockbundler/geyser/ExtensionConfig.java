package dev.bedrockbundler.geyser;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** {@code extensions/bedrockbundler/config.properties}. */
record ExtensionConfig(Source source, String folder, String url, String token, int timeoutSeconds,
                       int hotReloadSeconds, boolean reconnectPlayers, int reconnectDelaySeconds) {

    enum Source {
        /** The BedrockBundler Paper plugin on this server writes the bundle into ./bundle. */
        LOCAL,
        /** Copy the bundle from a shared folder the Paper plugin writes to (sync.type FOLDER). */
        FOLDER,
        /** Download the bundle from the Paper plugin's HTTP endpoint (sync.type HTTP). */
        HTTP
    }

    private static final String DEFAULT = """
            # BedrockBundler Geyser extension
            #
            # Where to get the converted bundle (Nexo or ItemsAdder content) when Geyser starts:
            #   LOCAL  - the BedrockBundler plugin runs on this same server and writes it here (default)
            #   FOLDER - copy it from 'folder' (BedrockBundler plugin config: sync.type FOLDER)
            #   HTTP   - download it from 'url' (BedrockBundler plugin config: sync.type HTTP)
            source=LOCAL

            # FOLDER: absolute path of the shared folder
            folder=

            # HTTP: http://<backend-address>:<sync.http.port>/bedrockbundler/bundle
            url=
            # HTTP: the value of sync.http.token in the plugin's config.yml
            token=
            timeout-seconds=30

            # Resource pack updates without a Geyser restart. When a new conversion changes only the resource
            # pack (textures, item models, icons, fonts) and not the items, blocks or entity models themselves, the new
            # pack is picked up while Geyser runs and sent to every Bedrock player who joins afterwards.
            # New, removed or changed items, blocks and entity models still need a Geyser restart.
            # How often to look for a new bundle, in seconds; 0 turns this off.
            hot-reload-seconds=10
            # Bedrock clients only take packs when they join. true: players who are online when a new pack
            # arrives are reconnected to the same address (a short loading screen) so they get it right away.
            reconnect-players=false
            # Seconds between the chat notice and the reconnect.
            reconnect-delay-seconds=5
            """;

    static ExtensionConfig load(Path dataFolder) throws IOException {
        Path file = dataFolder.resolve("config.properties");
        // BedrockBundler was called BedrockAdder (extension id bedrockadder): keep its sync settings.
        Path legacy = dataFolder.resolveSibling("bedrockadder").resolve("config.properties");
        if (!Files.exists(file)) {
            Files.createDirectories(dataFolder);
            if (Files.isRegularFile(legacy)) {
                Files.copy(legacy, file);
            } else {
                Files.writeString(file, DEFAULT, StandardCharsets.UTF_8);
            }
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        Source source;
        try {
            source = Source.valueOf(properties.getProperty("source", "LOCAL").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            source = Source.LOCAL;
        }
        return new ExtensionConfig(source,
                properties.getProperty("folder", "").trim(),
                properties.getProperty("url", "").trim(),
                properties.getProperty("token", "").trim(),
                integer(properties, "timeout-seconds", 30),
                Math.max(0, integer(properties, "hot-reload-seconds", 10)),
                Boolean.parseBoolean(properties.getProperty("reconnect-players", "false").trim()),
                Math.max(0, integer(properties, "reconnect-delay-seconds", 5)));
    }

    private static int integer(Properties properties, String key, int fallback) {
        try {
            return Integer.parseInt(properties.getProperty(key, String.valueOf(fallback)).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** The plugin's hash endpoint next to the bundle URL ({@code .../bedrockbundler/bundle} → {@code .../hash}). */
    String hashUrl() {
        String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        int slash = base.lastIndexOf('/');
        return slash < 0 ? base : base.substring(0, slash) + "/hash";
    }
}
