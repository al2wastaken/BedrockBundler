package dev.bedrockbundler.common.version;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VersionsTest {

    @Test
    void numbersCompareNumerically() {
        assertTrue(Versions.newer("0.2.10", "0.2.9"));
        assertTrue(Versions.newer("1.30.0", "1.29.1"));
        assertFalse(Versions.newer("0.2.1", "0.2.1"));
        assertTrue(Versions.atLeast("1.29", "1.29.0"), "missing parts count as 0");
        assertTrue(Versions.atLeast("v2.12.0", "2.11.0"), "a leading v is allowed");
    }

    @Test
    void aReleaseIsNewerThanItsPreRelease() {
        assertTrue(Versions.newer("0.2.1", "0.2.1-beta"));
        assertFalse(Versions.newer("0.2.1-beta", "0.2.1"), "Modrinth's 0.2.1-beta is the running 0.2.1, not newer");
        assertTrue(Versions.newer("0.2.2-beta", "0.2.1"));
        assertTrue(Versions.newer("1.0.0-rc", "1.0.0-beta"));
        assertTrue(Versions.atLeast("2.12.0-SNAPSHOT", "2.11.0"));
        assertFalse(Versions.atLeast("2.11.0-SNAPSHOT", "2.11.0"));
    }

    @Test
    void unparsableVersionsNeverMatch() {
        assertNull(Versions.parse("dev"));
        assertNull(Versions.parse(null));
        assertFalse(Versions.newer("dev", "0.1"));
        assertFalse(Versions.atLeast("unknown", "1.0"));
        assertNull(Versions.parse("99999999999999.1"));
    }

    @Test
    void sameReleaseIgnoresTheSuffix() {
        assertTrue(Versions.sameRelease("0.2.1", "0.2.1-beta"));
        assertFalse(Versions.sameRelease("0.2.1", "0.2.2-beta"));
        assertEquals("0.2.1-beta", Versions.parse("0.2.1-BETA").toString());
    }

    // ------------------------------------------------------------------ update check

    /** Shaped like Modrinth's /v2/project/bedrockbundler/version response. */
    private static String versions(String... entries) {
        return "[" + String.join(",", entries) + "]";
    }

    private static String version(String number, String type, String status, String... loaders) {
        StringBuilder loaderJson = new StringBuilder();
        for (String loader : loaders) {
            loaderJson.append(loaderJson.isEmpty() ? "" : ",").append('"').append(loader).append('"');
        }
        return "{\"id\":\"x\",\"version_number\":\"" + number + "\",\"version_type\":\"" + type + "\",\"status\":\""
                + status + "\",\"loaders\":[" + loaderJson + "],\"game_versions\":[\"1.21.4\"]}";
    }

    @Test
    void theRunningReleaseIsNotAnUpdateOfItself() {
        String json = versions(version("0.2.1-beta", "beta", "listed", "folia", "paper", "purpur"),
                version("0.2.0-beta", "beta", "listed", "folia", "paper", "purpur"));
        assertNull(UpdateCheck.newest(json, "0.2.1", "paper"));
    }

    @Test
    void theNewestNewerVersionIsFound() {
        String json = versions(version("0.2.2-beta", "beta", "listed", "paper"),
                version("0.3.0", "release", "listed", "paper"),
                version("0.2.1-beta", "beta", "listed", "paper"));
        UpdateCheck.Update update = UpdateCheck.newest(json, "0.2.1", "paper");
        assertNotNull(update);
        assertEquals("0.3.0", update.version());
        assertEquals("release", update.type());
        assertEquals("https://modrinth.com/plugin/bedrockbundler/version/0.3.0", update.url());
    }

    @Test
    void alphasUnlistedVersionsAndOtherLoadersAreSkipped() {
        String json = versions(version("0.9.0-alpha", "alpha", "listed", "paper"),
                version("0.8.0", "release", "draft", "paper"),
                version("0.7.0", "release", "listed", "fabric"),
                version("0.2.5", "release", "listed", "paper"));
        assertEquals("0.2.5", UpdateCheck.newest(json, "0.2.1", "paper").version());
        assertEquals("0.9.0-alpha", UpdateCheck.newest(json, "0.2.1-alpha", "paper").version(),
                "alphas are offered to alpha users");
    }

    @Test
    void anUnparsableRunningVersionGivesNoUpdate() {
        assertNull(UpdateCheck.newest(versions(version("9.9.9", "release", "listed", "paper")), "dev", "paper"));
    }

    @Test
    void aBrokenResponseThrowsForTheCallerToLog() {
        assertThrows(RuntimeException.class, () -> UpdateCheck.newest("{\"error\":\"not_found\"}", "0.2.1", "paper"));
    }

    @Test
    void userAgentNamesTheProjectAndVersionOnly() {
        assertEquals("al2wastaken/BedrockBundler/0.2.1 (github.com/al2wastaken/BedrockBundler)", UpdateCheck.userAgent("0.2.1"));
    }

    // ------------------------------------------------------------------ requirements

    @Test
    void supportedVersionsGiveNoMessages() {
        assertEquals(List.of(), Requirements.check(Map.of("Nexo", "1.30.0", "ItemsAdder", "4.0.18",
                "Geyser-Spigot", "2.12.0-SNAPSHOT")));
        assertEquals(List.of(), Requirements.check(Map.of()), "plugins that are not installed are not checked");
    }

    @Test
    void olderVersionsAreReported() {
        List<String> messages = Requirements.check(Map.of("Nexo", "1.28.5", "Geyser-Spigot", "2.10.1"));
        assertEquals(2, messages.size());
        assertTrue(messages.get(0).startsWith("Nexo 1.28.5 is older than supported (1.29"));
        assertTrue(messages.get(1).startsWith("Geyser-Spigot 2.10.1 is older than supported (2.11.0"));
        assertTrue(Requirements.check(Map.of("ItemsAdder", "3.6.3")).get(0).contains("older than supported"));
    }

    @Test
    void betterModelNeedsGeyser212() {
        List<String> messages = Requirements.check(Map.of("BetterModel", "1.10.0", "Geyser-Spigot", "2.11.3"));
        assertEquals(1, messages.size());
        assertTrue(messages.get(0).startsWith("BetterModel models need Geyser 2.12.0 or newer"));

        assertEquals(List.of(), Requirements.check(Map.of("BetterModel", "1.10.0", "Geyser-Spigot", "2.12.0-SNAPSHOT")));
        assertEquals(List.of(), Requirements.check(Map.of("Geyser-Spigot", "2.11.3")), "no models, no message");
        // Older than supported: only the general message, not a second one.
        assertEquals(1, Requirements.check(Map.of("BetterModel", "1.10.0", "Geyser-Spigot", "2.10.1")).size());
    }

    @Test
    void untestedNewerLinesGetASofterNotice() {
        List<String> messages = Requirements.check(Map.of("ItemsAdder", "4.1.0"));
        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("newer than the tested 4.0.x"));
    }

    @Test
    void unparsableVersionsAreNotReported() {
        assertEquals(List.of(), Requirements.check(Map.of("Nexo", "dev-build")));
    }
}
