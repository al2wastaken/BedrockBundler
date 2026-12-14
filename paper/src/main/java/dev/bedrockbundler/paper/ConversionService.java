package dev.bedrockbundler.paper;

import dev.bedrockbundler.common.convert.ConversionContext;
import dev.bedrockbundler.common.convert.Converter;
import dev.bedrockbundler.common.input.ConversionInput;
import dev.bedrockbundler.common.input.IaBlock;
import dev.bedrockbundler.common.input.IaItem;
import dev.bedrockbundler.common.input.PaintingVariant;
import dev.bedrockbundler.common.java.VanillaAssets;
import dev.bedrockbundler.common.java.VanillaClientJar;
import dev.bedrockbundler.common.spec.Bundle;
import dev.bedrockbundler.paper.deploy.Deployer;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Art;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;

/** Runs conversions off the server thread and hands the result to the deployer. */
final class ConversionService {

    record Status(Instant time, String hash, int items, int blocks, int skippedBlocks, int warnings, boolean converted) {
    }

    private final BedrockBundlerPlugin plugin;
    private final Path bundleFolder;
    private final Deployer deployer;
    private final ConversionContext.Options options;
    private final String packName;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "BedrockBundler-Converter");
        thread.setDaemon(true);
        return thread;
    });
    /** The bundle that existed at startup, i.e. what Geyser most likely loaded its items and blocks from. */
    private final Bundle startupBundle;
    private volatile Status status;
    private volatile dev.bedrockbundler.paper.model.ModelMirror models;
    private volatile Path modelDirectory;

    ConversionService(BedrockBundlerPlugin plugin, Deployer deployer, ConversionContext.Options options, String packName) {
        this.plugin = plugin;
        this.bundleFolder = plugin.getDataFolder().toPath().resolve("bundle");
        this.deployer = deployer;
        this.options = options;
        this.packName = packName;
        this.startupBundle = current();
    }

    /** Converts the .bbmodel files of BetterModel too, and tells the mirror which models the bundle holds. */
    void models(dev.bedrockbundler.paper.model.ModelMirror mirror, Path directory) {
        this.models = mirror;
        this.modelDirectory = directory;
        try {
            Bundle bundle = Bundle.read(bundleFolder);
            if (bundle != null && bundle.converterVersion() == Converter.CONVERTER_VERSION) {
                mirror.bundle(bundle);
            }
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not read the existing Bedrock bundle for the models", e);
        }
    }

    /** The BetterModel files, read in the converter thread. Unreadable files are skipped with a warning. */
    private List<dev.bedrockbundler.common.model.ModelInput> readModels() {
        Path directory = modelDirectory;
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }
        List<dev.bedrockbundler.common.model.ModelInput> inputs = new ArrayList<>();
        try (var files = Files.list(directory)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".bbmodel")) {
                    continue;
                }
                try {
                    inputs.add(new dev.bedrockbundler.common.model.ModelInput(
                            name.substring(0, name.length() - ".bbmodel".length()).toLowerCase(java.util.Locale.ROOT),
                            Files.readAllBytes(file)));
                } catch (IOException e) {
                    plugin.getLogger().warning("Could not read model " + name + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Could not list " + directory + ": " + e.getMessage());
        }
        return inputs;
    }

    Path bundleFolder() {
        return bundleFolder;
    }

    Status status() {
        return status;
    }

    Deployer deployer() {
        return deployer;
    }

    /** Geyser needs a restart: the newest bundle adds, removes or changes items, blocks or models Geyser registered. */
    boolean restartRequired() {
        Bundle current = current();
        return current != null && changed(current) && !current.sameRegistry(startupBundle);
    }

    /**
     * The newest bundle changes only the resource pack. The Geyser extension swaps it in without a restart and sends it
     * to Bedrock players when they (re)join.
     */
    boolean packOnlyUpdate() {
        Bundle current = current();
        return current != null && changed(current) && current.sameRegistry(startupBundle);
    }

    /** What happens to a pack-only update, which depends on whether a Geyser extension receives bundles. */
    String packOnlyNote() {
        return deployer.reachesGeyser()
                ? "Only the resource pack changed: Geyser picks it up without a restart (extension setting "
                        + "hot-reload-seconds) and Bedrock players get it when they rejoin."
                : "Only the resource pack changed. Sync is off, so copy the new pack from " + bundleFolder
                        + " to Geyser yourself.";
    }

    private boolean changed(Bundle current) {
        return startupBundle == null || !current.hash().equals(startupBundle.hash());
    }

    private Bundle current() {
        try {
            return Bundle.read(bundleFolder);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Delivers bundle/, stamped with this plugin's version so the extension can tell when they differ. */
    private void deploy() throws IOException {
        Bundle.writePluginVersion(bundleFolder, plugin.getPluginMeta().getVersion());
        deployer.deploy(bundleFolder);
    }

    /** Re-deploys the bundle from the last run, so remote targets have it right after startup. */
    void deployExisting() {
        executor.execute(() -> {
            try {
                Bundle bundle = Bundle.read(bundleFolder);
                if (bundle == null) {
                    return;
                }
                if (bundle.converterVersion() != Converter.CONVERTER_VERSION) {
                    // Output of an older BedrockBundler may be broken; wait for the reconversion instead.
                    plugin.getLogger().info("The existing Bedrock bundle was made by an older BedrockBundler and is not deployed; "
                            + "it is regenerated once the content plugin has loaded.");
                    return;
                }
                deploy();
            } catch (IOException e) {
                plugin.getLogger().log(Level.WARNING, "Could not deploy existing bundle to " + deployer.describe(), e);
            }
        });
    }

    /** Painting variants of the server registry: vanilla ones and custom ones (ItemsAdderAdditions', datapacks). */
    private List<PaintingVariant> paintings() {
        List<PaintingVariant> paintings = new ArrayList<>();
        try {
            for (Art art : RegistryAccess.registryAccess().getRegistry(RegistryKey.PAINTING_VARIANT)) {
                paintings.add(new PaintingVariant(art.getKey().toString(), art.assetId().asString(),
                        art.getBlockWidth(), art.getBlockHeight()));
            }
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.FINE, "Could not read the painting registry", e);
        }
        paintings.sort(java.util.Comparator.comparing(PaintingVariant::id));
        return paintings;
    }

    /** Must be called on the global (main) thread: the content plugin's registry is read here. */
    void convert(ContentSource source, Map<String, byte[]> javaPack, boolean force, CommandSender sender) {
        List<IaItem> items = source.items();
        List<String> skippedBlocks = new ArrayList<>();
        List<IaBlock> blocks = source.blocks(skippedBlocks);
        ConversionInput input = new ConversionInput(javaPack, items, blocks, paintings(), source.emotes());
        // Per run: the content plugin's configs (menu titles) can change between reloads.
        ConversionContext.Options options = source.adjust(this.options);
        executor.execute(() -> run(input, options, skippedBlocks, force, sender));
    }

    private void run(ConversionInput content, ConversionContext.Options options, List<String> skippedBlocks,
                     boolean force, CommandSender sender) {
        try (VanillaAssets vanilla = vanillaAssets()) {
            ConversionInput input = new ConversionInput(content.javaPack(), content.items(), content.blocks(),
                    content.paintings(), content.emotes(), readModels());
            String hash = Converter.hash(input, options, vanilla);
            Bundle existing = Bundle.read(bundleFolder);
            if (!force && existing != null && hash.equals(existing.hash())
                    && existing.converterVersion() == Converter.CONVERTER_VERSION) {
                deploy();
                Bundle bundle = existing;
                if (models != null) {
                    models.bundle(bundle);
                }
                status = new Status(Instant.now(), hash, bundle.items().size(), bundle.blocks().size(),
                        skippedBlocks.size(), 0, false);
                message(sender, "Content is unchanged; Bedrock bundle is up to date.");
                return;
            }

            long start = System.nanoTime();
            Converter.Result result = Converter.convert(input, options, packName, vanilla);
            result.bundle().write(bundleFolder, result.mcpack(), result.mappings(), result.blockMappings());
            writeWarnings(result.warnings(), skippedBlocks);
            deploy();
            if (models != null) {
                models.bundle(result.bundle());
            }

            status = new Status(Instant.now(), hash, result.bundle().items().size(), result.bundle().blocks().size(),
                    skippedBlocks.size(), result.warnings().size(), true);
            long millis = (System.nanoTime() - start) / 1_000_000;
            message(sender, String.format("Converted %d items and %d blocks for Bedrock in %d ms (%d warnings, see warnings.txt). Deployed to %s.",
                    status.items(), status.blocks(), millis, status.warnings(), deployer.describe()));
            if (!skippedBlocks.isEmpty()) {
                message(sender, skippedBlocks.size() + " entity-based blocks are not converted yet (furniture support comes later).");
            }
            if (restartRequired()) {
                message(sender, "Items, blocks or BetterModel models changed: restart Geyser (or the server running it) so Bedrock players get the new content.");
            } else if (packOnlyUpdate()) {
                message(sender, packOnlyNote());
            }
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "Bedrock conversion failed", e);
            message(sender, "Bedrock conversion failed: " + e.getMessage());
        }
    }

    /**
     * Vanilla textures that custom models use but the content plugin's pack does not carry, from this server
     * version's client jar (downloaded once into {@code vanilla/}). Without it those faces are not drawn on Bedrock.
     */
    private VanillaAssets vanillaAssets() {
        if (!plugin.getConfig().getBoolean("vanilla-textures", true)) {
            return VanillaAssets.NONE;
        }
        return VanillaClientJar.open(plugin.getServer().getMinecraftVersion(),
                plugin.getDataFolder().toPath().resolve("vanilla"), message -> plugin.getLogger().warning(message));
    }

    private void writeWarnings(List<String> warnings, List<String> skippedBlocks) throws IOException {
        List<String> lines = new ArrayList<>(warnings);
        for (String id : skippedBlocks) {
            lines.add("Block " + id + " is entity-based and not converted yet");
        }
        Files.write(plugin.getDataFolder().toPath().resolve("warnings.txt"), lines, StandardCharsets.UTF_8);
    }

    private void message(CommandSender sender, String message) {
        plugin.getLogger().info(message);
        if (sender != null && !(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            if (sender instanceof org.bukkit.entity.Player player) {
                player.getScheduler().run(plugin, t -> player.sendMessage("[BedrockBundler] " + message), null);
            } else {
                Scheduling.global(plugin, () -> sender.sendMessage("[BedrockBundler] " + message));
            }
        }
    }

    void shutdown() {
        executor.shutdownNow();
        deployer.close();
    }
}
