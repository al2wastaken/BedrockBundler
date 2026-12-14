package dev.bedrockbundler.geyser;

import dev.bedrockbundler.common.convert.Converter;
import dev.bedrockbundler.common.spec.Bundle;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.ResourcePackManifest;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.bedrockbundler.geyser.PackUpdates.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class PackUpdatesTest {

    private static final String REGISTRY = "registry-a";

    private static Bundle bundle(String hash, String registryHash) {
        return bundle(hash, registryHash, Converter.CONVERTER_VERSION);
    }

    private static Bundle bundle(String hash, String registryHash, int converterVersion) {
        return new Bundle(Bundle.FORMAT_VERSION, converterVersion, hash, List.of(), List.of(), registryHash);
    }

    private static String hash(char c) {
        return String.valueOf(c).repeat(64);
    }

    /** Writes a bundle the way the plugin's deliverers do: pack first, bundle.json last. */
    private static void deliver(Path folder, Bundle bundle, String packContent) throws IOException {
        bundle.write(folder, packContent.getBytes(StandardCharsets.UTF_8), "{}".getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ decide

    @Test
    void nothingToDoWithoutANewBundle() {
        Bundle startup = bundle(hash('a'), REGISTRY);
        assertEquals(NONE, PackUpdates.decide(startup, null, startup.hash()));
        assertEquals(NONE, PackUpdates.decide(startup, startup, startup.hash()));
    }

    @Test
    void packOnlyChangeIsSwappedIn() {
        Bundle startup = bundle(hash('a'), REGISTRY);
        assertEquals(SWAP_PACK, PackUpdates.decide(startup, bundle(hash('b'), REGISTRY), startup.hash()));
    }

    @Test
    void returningToTheStartupContentAfterASwapIsSwappedInAgain() {
        Bundle startup = bundle(hash('a'), REGISTRY);
        // handledHash is the swapped-in bundle b; the plugin then converts the startup content again.
        assertEquals(SWAP_PACK, PackUpdates.decide(startup, startup, hash('b')));
    }

    @Test
    void itemOrBlockChangesNeedARestart() {
        Bundle startup = bundle(hash('a'), REGISTRY);
        assertEquals(RESTART, PackUpdates.decide(startup, bundle(hash('b'), "registry-b"), startup.hash()));
    }

    @Test
    void noBundleAtStartupMeansNothingIsRegisteredSoARestartIsNeeded() {
        assertEquals(RESTART, PackUpdates.decide(null, bundle(hash('b'), REGISTRY), null));
    }

    @Test
    void bundlesWithoutRegistryHashNeedARestart() {
        assertEquals(RESTART, PackUpdates.decide(bundle(hash('a'), null), bundle(hash('b'), null), hash('a')));
        assertEquals(RESTART, PackUpdates.decide(bundle(hash('a'), REGISTRY), bundle(hash('b'), null), hash('a')));
    }

    @Test
    void otherConverterVersionsAreIncompatible() {
        Bundle startup = bundle(hash('a'), REGISTRY);
        Bundle older = bundle(hash('b'), REGISTRY, Converter.CONVERTER_VERSION - 1);
        assertEquals(INCOMPATIBLE, PackUpdates.decide(startup, older, startup.hash()));
        Bundle otherFormat = new Bundle(Bundle.FORMAT_VERSION + 1, Converter.CONVERTER_VERSION, hash('c'),
                List.of(), List.of(), REGISTRY);
        assertEquals(INCOMPATIBLE, PackUpdates.decide(startup, otherFormat, startup.hash()));
    }

    // ------------------------------------------------------------------ files

    @Test
    void copyPackGivesEachBundleItsOwnFile() throws IOException {
        Path bundleFolder = Files.createTempDirectory("bundle");
        Path live = Files.createTempDirectory("live");
        Bundle first = bundle(hash('b'), REGISTRY);
        deliver(bundleFolder, first, "pack b");

        Path copied = PackUpdates.copyPack(bundleFolder, live, first);
        assertEquals(PackUpdates.liveFile(live, first), copied);
        assertEquals("pack b", Files.readString(copied));

        Bundle second = bundle(hash('c'), REGISTRY);
        deliver(bundleFolder, second, "pack c");
        Path copiedAgain = PackUpdates.copyPack(bundleFolder, live, second);
        assertNotEquals(copied, copiedAgain);
        assertEquals("pack b", Files.readString(copied), "a pack Geyser may be serving is never overwritten");
        assertEquals("pack c", Files.readString(copiedAgain));
    }

    @Test
    void copyPackReusesTheFileOfABundleSeenBefore() throws IOException {
        Path bundleFolder = Files.createTempDirectory("bundle");
        Path live = Files.createTempDirectory("live");
        Bundle bundle = bundle(hash('b'), REGISTRY);
        deliver(bundleFolder, bundle, "pack b");
        Path copied = PackUpdates.copyPack(bundleFolder, live, bundle);
        Files.writeString(bundleFolder.resolve(Bundle.PACK_FILE), "changed underneath");
        assertEquals(copied, PackUpdates.copyPack(bundleFolder, live, bundle));
        assertEquals("pack b", Files.readString(copied));
    }

    @Test
    void copyPackGivesUpWhenANewerBundleArrived() throws IOException {
        Path bundleFolder = Files.createTempDirectory("bundle");
        Path live = Files.createTempDirectory("live");
        Bundle seen = bundle(hash('b'), REGISTRY);
        // bundle.json already names a newer bundle than the one the poller read.
        deliver(bundleFolder, bundle(hash('c'), REGISTRY), "pack c");

        assertNull(PackUpdates.copyPack(bundleFolder, live, seen));
        try (var files = Files.list(live)) {
            assertEquals(0, files.count(), "no pack and no leftover .tmp file");
        }
    }

    @Test
    void oldLivePacksAreDeletedExceptTheCurrentAndPreviousOne() throws IOException {
        Path live = Files.createTempDirectory("live");
        Path older = Files.writeString(live.resolve("older.mcpack"), "1");
        Path previous = Files.writeString(live.resolve("previous.mcpack"), "2");
        Path current = Files.writeString(live.resolve("current.mcpack"), "3");
        Path leftover = Files.writeString(live.resolve("x.mcpack.tmp"), "4");

        assertTrue(PackUpdates.deleteLivePacks(live, current, previous).isEmpty());
        assertFalse(Files.exists(older));
        assertFalse(Files.exists(leftover));
        assertTrue(Files.exists(previous));
        assertTrue(Files.exists(current));

        PackUpdates.deleteLivePacks(live, null, null);
        try (var files = Files.list(live)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void replacedPacksStayDuringTheirGraceTime() throws IOException {
        Path live = Files.createTempDirectory("live");
        Path stray = Files.writeString(live.resolve("stray.mcpack"), "0"); // from an earlier run
        Path a = Files.writeString(live.resolve("a.mcpack"), "1");
        Path b = Files.writeString(live.resolve("b.mcpack"), "2");
        Path c = Files.writeString(live.resolve("c.mcpack"), "3");
        java.time.Instant t0 = java.time.Instant.parse("2026-12-14T12:00:00Z");
        java.time.Duration grace = java.time.Duration.ofMinutes(10);
        java.util.Map<Path, java.time.Instant> retired = new java.util.HashMap<>();
        retired.put(a, t0);                // replaced by b
        retired.put(b, t0.plusSeconds(30)); // replaced by c 30 s later: a must not go yet

        assertTrue(PackUpdates.deleteLivePacks(live, c, retired, t0.plusSeconds(31), grace).isEmpty());
        assertFalse(Files.exists(stray));
        assertTrue(Files.exists(a), "a player who joined just before the swap may still download it");
        assertTrue(Files.exists(b));
        assertTrue(Files.exists(c));

        PackUpdates.deleteLivePacks(live, c, retired, t0.plus(grace).plusSeconds(1), grace);
        assertFalse(Files.exists(a));
        assertTrue(Files.exists(b));
        assertFalse(retired.containsKey(a));

        PackUpdates.deleteLivePacks(live, c, retired, t0.plus(grace).plusSeconds(31), grace);
        assertFalse(Files.exists(b));
        assertTrue(Files.exists(c), "the pack being served is never deleted");
        assertTrue(retired.isEmpty());
    }

    @Test
    void deletingFromAMissingFolderDoesNothing() throws IOException {
        Path missing = Files.createTempDirectory("live").resolve("missing");
        assertTrue(PackUpdates.deleteLivePacks(missing, null, null).isEmpty());
    }

    // ------------------------------------------------------------------ sessions

    @Test
    void swapInReplacesTheStartupPackWithTheSameUuid() {
        UUID uuid = UUID.randomUUID();
        FakePack startup = new FakePack(uuid, "startup");
        FakePack live = new FakePack(uuid, "live");
        FakeSessionEvent event = new FakeSessionEvent(startup, new FakePack(UUID.randomUUID(), "other server pack"));

        PackUpdates.swapIn(event, uuid, live);

        assertSame(live, event.packs.get(uuid));
        assertEquals(2, event.packs.size(), "packs from other sources stay");
    }

    @Test
    void swapInDropsAStartupPackWithAnotherUuid() {
        // The pack name (and so the UUID) changed between startup and the new conversion.
        FakePack startup = new FakePack(UUID.randomUUID(), "startup");
        FakePack live = new FakePack(UUID.randomUUID(), "live");
        FakeSessionEvent event = new FakeSessionEvent(startup);

        PackUpdates.swapIn(event, startup.uuid(), live);

        assertEquals(List.of(live), event.resourcePacks());
    }

    @Test
    void swapInWorksWhenNoPackWasRegisteredAtStartup() {
        FakePack live = new FakePack(UUID.randomUUID(), "live");
        FakeSessionEvent event = new FakeSessionEvent();
        PackUpdates.swapIn(event, null, live);
        assertEquals(List.of(live), event.resourcePacks());
    }

    @Test
    void onlySessionsWithAnOlderOrUnknownPackAreOutdated() {
        Map<String, String> received = Map.of("old", hash('a'), "new", hash('b'));
        List<String> online = List.of("old", "new", "unknown");
        assertEquals(List.of("old", "unknown"), PackUpdates.outdated(online, received::get, hash('b')));
    }

    // ------------------------------------------------------------------ plugin and extension versions

    @Test
    void matchingVersionsGiveNoWarning() {
        assertNull(PackUpdates.versionWarning("0.2.1", "0.2.1"));
    }

    @Test
    void unknownPluginVersionGivesNoWarning() {
        assertNull(PackUpdates.versionWarning(null, "0.2.1"), "plugins before the version file existed");
    }

    @Test
    void differentVersionsAreReported() {
        String warning = PackUpdates.versionWarning("0.2.2", "0.2.1");
        assertNotNull(warning);
        assertTrue(warning.contains("plugin is version 0.2.2"));
        assertTrue(warning.contains("extension is 0.2.1"));
    }

    // ------------------------------------------------------------------ fakes

    private record FakePack(UUID uuid, String name) implements ResourcePack {
        @Override
        public PackCodec codec() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResourcePackManifest manifest() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String contentKey() {
            return "";
        }
    }

    /** Keeps packs by UUID like Geyser's session event. */
    private static final class FakeSessionEvent extends SessionLoadResourcePacksEvent {
        final Map<UUID, ResourcePack> packs = new LinkedHashMap<>();

        FakeSessionEvent(ResourcePack... initial) {
            super(null);
            for (ResourcePack pack : initial) {
                packs.put(pack.uuid(), pack);
            }
        }

        @Override
        public List<ResourcePack> resourcePacks() {
            return new ArrayList<>(packs.values());
        }

        @Override
        @SuppressWarnings("removal")
        public boolean register(ResourcePack pack) {
            return packs.putIfAbsent(pack.uuid(), pack) == null;
        }

        @Override
        public void register(ResourcePack pack, ResourcePackOption<?>... options) {
            if (packs.containsKey(pack.uuid())) {
                throw new IllegalArgumentException("A resource pack with this UUID was already registered!");
            }
            packs.put(pack.uuid(), pack);
        }

        @Override
        public void registerOptions(UUID uuid, ResourcePackOption<?>... options) {
        }

        @Override
        public Collection<ResourcePackOption<?>> options(UUID uuid) {
            return List.of();
        }

        @Override
        public ResourcePackOption<?> option(UUID uuid, ResourcePackOption.Type type) {
            return null;
        }

        @Override
        public boolean unregister(UUID uuid) {
            return packs.remove(uuid) != null;
        }

        @Override
        public void allowVibrantVisuals(boolean enabled) {
        }
    }
}
