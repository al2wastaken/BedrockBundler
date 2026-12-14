package dev.bedrockbundler.geyser;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ExtensionConfigTest {

    @Test
    void defaultsTurnOnPackUpdatesButNotReconnects() throws IOException {
        Path folder = Files.createTempDirectory("bb-ext");
        ExtensionConfig config = ExtensionConfig.load(folder);
        assertTrue(Files.isRegularFile(folder.resolve("config.properties")));
        assertEquals(ExtensionConfig.Source.LOCAL, config.source());
        assertEquals(10, config.hotReloadSeconds());
        assertFalse(config.reconnectPlayers());
        assertEquals(5, config.reconnectDelaySeconds());
    }

    @Test
    void configsWrittenBeforePackUpdatesKeepWorking() throws IOException {
        Path folder = Files.createTempDirectory("bb-ext");
        Files.writeString(folder.resolve("config.properties"), """
                source=HTTP
                url=http://10.0.0.2:8765/bedrockbundler/bundle
                token=abcdefghijklmnopqrstuvwxyz
                timeout-seconds=12
                """, StandardCharsets.UTF_8);
        ExtensionConfig config = ExtensionConfig.load(folder);
        assertEquals(12, config.timeoutSeconds());
        assertEquals(10, config.hotReloadSeconds());
        assertEquals("http://10.0.0.2:8765/bedrockbundler/hash", config.hashUrl());
    }

    @Test
    void hashUrlToleratesATrailingSlash() throws IOException {
        Path folder = Files.createTempDirectory("bb-ext");
        Files.writeString(folder.resolve("config.properties"), "url=http://backend:8765/bedrockbundler/bundle/\n",
                StandardCharsets.UTF_8);
        assertEquals("http://backend:8765/bedrockbundler/hash", ExtensionConfig.load(folder).hashUrl());
    }

    @Test
    void invalidValuesFallBack() throws IOException {
        Path folder = Files.createTempDirectory("bb-ext");
        Files.writeString(folder.resolve("config.properties"), """
                hot-reload-seconds=-5
                reconnect-players=TRUE
                reconnect-delay-seconds=soon
                """, StandardCharsets.UTF_8);
        ExtensionConfig config = ExtensionConfig.load(folder);
        assertEquals(0, config.hotReloadSeconds());
        assertTrue(config.reconnectPlayers());
        assertEquals(5, config.reconnectDelaySeconds());
    }
}
