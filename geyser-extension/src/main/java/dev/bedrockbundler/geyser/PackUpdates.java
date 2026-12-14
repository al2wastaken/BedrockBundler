package dev.bedrockbundler.geyser;

import dev.bedrockbundler.common.convert.Converter;
import dev.bedrockbundler.common.spec.Bundle;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The decisions and file handling behind resource pack updates without a Geyser restart, kept apart from the
 * extension so they can be tested without a running Geyser.
 */
final class PackUpdates {

    /** What to do with a bundle that showed up in bundle/ while Geyser runs. */
    enum Action {
        /** Nothing new: no bundle, or one that was already handled. */
        NONE,
        /** Same items and blocks as at startup: swap the pack in for joining players. */
        SWAP_PACK,
        /** Items, blocks or entity models differ from what Geyser registered: only a restart can load it. */
        RESTART,
        /** Made by another BedrockBundler version: the plugin and extension must be updated together. */
        INCOMPATIBLE
    }

    private PackUpdates() {
    }

    /**
     * @param startup     the bundle Geyser registered items and blocks from, or null if it had none
     * @param next        the bundle now in bundle/, or null
     * @param handledHash hash of the newest bundle already handled, or null
     */
    static Action decide(Bundle startup, Bundle next, String handledHash) {
        if (next == null || next.hash().equals(handledHash)) {
            return Action.NONE;
        }
        if (next.formatVersion() != Bundle.FORMAT_VERSION || next.converterVersion() != Converter.CONVERTER_VERSION) {
            return Action.INCOMPATIBLE;
        }
        return next.sameRegistry(startup) ? Action.SWAP_PACK : Action.RESTART;
    }

    /** The file a bundle's pack is served from once swapped in; one per bundle, never overwritten. */
    static Path liveFile(Path liveFolder, Bundle bundle) {
        return liveFolder.resolve(bundle.hash().substring(0, 16) + ".mcpack");
    }

    /**
     * Copies the pack of {@code next} from bundle/ to its own file in live/. Returns null when bundle/ moved on to
     * another bundle meanwhile: deliverers move bundle.json last, so a pack read after the spec is never older than it,
     * and a spec that is unchanged after the copy means the copied pack belongs to it.
     */
    static Path copyPack(Path bundleFolder, Path liveFolder, Bundle next) throws IOException {
        Files.createDirectories(liveFolder);
        Path target = liveFile(liveFolder, next);
        if (Files.isRegularFile(target)) {
            return target;
        }
        Path tmp = liveFolder.resolve(target.getFileName() + ".tmp");
        Files.copy(bundleFolder.resolve(Bundle.PACK_FILE), tmp, StandardCopyOption.REPLACE_EXISTING);
        Bundle after = Bundle.read(bundleFolder);
        if (after == null || !after.hash().equals(next.hash())) {
            Files.deleteIfExists(tmp);
            return null;
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    /**
     * Deletes swapped-in packs other than {@code keep} and {@code previous} (either may be null). The previous one
     * stays for players who may still be downloading it; it goes with the next swap or restart.
     *
     * @return files that could not be deleted
     */
    static List<Path> deleteLivePacks(Path liveFolder, Path keep, Path previous) throws IOException {
        List<Path> failed = new ArrayList<>();
        if (!Files.isDirectory(liveFolder)) {
            return failed;
        }
        try (Stream<Path> files = Files.list(liveFolder)) {
            for (Path file : files.toList()) {
                if (file.equals(keep) || file.equals(previous)) {
                    continue;
                }
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    failed.add(file);
                }
            }
        }
        return failed;
    }

    /**
     * Deletes swapped-in packs other than {@code keep}, except those taken out of service less than {@code grace} ago:
     * players who joined just before a swap may still be downloading them. Packs with no entry in {@code retired}
     * (left from an earlier run, half-copied files) go at once. Deleted files leave {@code retired}.
     *
     * @return files that could not be deleted
     */
    static List<Path> deleteLivePacks(Path liveFolder, Path keep, Map<Path, Instant> retired, Instant now, Duration grace)
            throws IOException {
        List<Path> failed = new ArrayList<>();
        if (!Files.isDirectory(liveFolder)) {
            return failed;
        }
        try (Stream<Path> files = Files.list(liveFolder)) {
            for (Path file : files.toList()) {
                Instant at = retired.get(file);
                if (file.equals(keep) || (at != null && now.isBefore(at.plus(grace)))) {
                    continue;
                }
                try {
                    Files.deleteIfExists(file);
                    retired.remove(file);
                } catch (IOException e) {
                    failed.add(file);
                }
            }
        }
        return failed;
    }

    /**
     * Replaces the pack registered at startup with {@code live} for one joining session. The live pack has the same
     * UUID unless the pack name changed; its new manifest version is what makes the client download it.
     */
    static void swapIn(SessionLoadResourcePacksEvent event, UUID startupPack, ResourcePack live) {
        if (startupPack != null) {
            event.unregister(startupPack);
        }
        event.unregister(live.uuid());
        event.register(live, new ResourcePackOption<?>[0]);
    }

    /**
     * Sessions that should be reconnected for a new pack: those not known to have received the bundle {@code hash}.
     *
     * @param received bundle hash each session got its pack from (null when unknown)
     */
    static <C> List<C> outdated(Iterable<? extends C> online, java.util.function.Function<C, String> received, String hash) {
        List<C> outdated = new ArrayList<>();
        for (C connection : online) {
            if (!hash.equals(received.apply(connection))) {
                outdated.add(connection);
            }
        }
        return outdated;
    }

    /**
     * A warning when the plugin that delivered the bundle and this extension are different BedrockBundler versions,
     * or null when they match or the plugin is too old to say.
     */
    static String versionWarning(String pluginVersion, String extensionVersion) {
        if (pluginVersion == null || extensionVersion == null || pluginVersion.equals(extensionVersion)) {
            return null;
        }
        return "The BedrockBundler plugin is version " + pluginVersion + " but this Geyser extension is "
                + extensionVersion + ". Use the BedrockBundlerExtension.jar of the same release as the plugin "
                + "(on Geyser-Spigot the plugin installs it; restart once more), or content may not match.";
    }
}
