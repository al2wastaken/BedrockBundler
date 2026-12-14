package dev.bedrockbundler.paper;

import dev.bedrockbundler.common.convert.ConversionContext;
import dev.bedrockbundler.common.java.JavaPack;
import dev.bedrockbundler.common.version.Requirements;
import dev.bedrockbundler.paper.deploy.Deployer;
import dev.bedrockbundler.paper.deploy.FolderDeployer;
import dev.bedrockbundler.paper.deploy.HttpDeployer;
import dev.bedrockbundler.paper.deploy.LocalGeyserDeployer;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import dev.bedrockbundler.paper.nexo.NexoSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.logging.Level;

public final class BedrockBundlerPlugin extends JavaPlugin {

    private Settings settings;
    private ConversionService conversion;
    private FurnitureMirror furniture;
    private DisplayMirrors displays;
    private dev.bedrockbundler.paper.model.ModelMirror models;
    private BedrockPlayers bedrockPlayers;
    private ContentSource source;
    private EmotePlayer emotePlayer;
    private UpdateChecker updateChecker;

    @Override
    public void onEnable() {
        migrateLegacyFolder();
        source = detectSource();
        if (source == null) {
            getLogger().severe("Neither Nexo nor ItemsAdder is installed (or this build has no hook for it); BedrockBundler is disabled.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        saveDefaultConfig();
        if (getConfig().getString("sync.http.token", "").isEmpty()) {
            byte[] token = new byte[24];
            new SecureRandom().nextBytes(token);
            getConfig().set("sync.http.token", HexFormat.of().formatHex(token));
            saveConfig();
        }
        settings = Settings.load(getConfig());
        checkDependencies();
        if (settings.updateCheck()) {
            updateChecker = new UpdateChecker(this);
            updateChecker.start();
        }

        Deployer deployer;
        try {
            deployer = createDeployer();
        } catch (IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "Could not set up sync type " + settings.syncType() + "; bundles are only written locally", e);
            deployer = offDeployer();
        }
        conversion = new ConversionService(this, deployer,
                new ConversionContext.Options(settings.iconSize(), settings.fonts(), settings.fontCellUnits(), settings.guiOffsetX()),
                settings.packName());
        conversion.deployExisting();
        getLogger().info("Bedrock bundles go to: " + deployer.describe());

        bedrockPlayers = BedrockPlayers.detect(getServer());
        if (settings.furniture()) {
            BedrockPlayers bedrock = bedrockPlayers;
            if (bedrock == null) {
                getLogger().warning("Furniture for Bedrock needs Floodgate or Geyser-Spigot on this server; it is disabled.");
            } else {
                furniture = new FurnitureMirror(this, bedrock, source, settings.furnitureYawOffset(), settings.furnitureYOffset());
                furniture.start();
                getLogger().info("Showing " + source.pluginName() + " furniture to Bedrock players (detected via " + bedrock.source() + ")");
            }
        }

        if (settings.displays().any()) {
            if (bedrockPlayers == null) {
                getLogger().warning("Display mirrors for Bedrock need Floodgate or Geyser-Spigot on this server; they are disabled.");
            } else {
                displays = new DisplayMirrors(this, bedrockPlayers, source, settings.displays(),
                        settings.furnitureYawOffset(), settings.furnitureYOffset());
                displays.start();
                getLogger().info("Showing display entities and item frames to Bedrock players (detected via " + bedrockPlayers.source() + ")");
            }
        }

        startModels();

        source.enable(this);
        getLogger().info("Converting " + source.pluginName() + " content for Bedrock" + (Scheduling.isFolia() ? " (Folia scheduling)" : ""));
        PluginCommand command = getCommand("bedrockbundler");
        if (command != null) {
            BedrockBundlerCommand executor = new BedrockBundlerCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }
    }

    @Override
    public void onDisable() {
        if (updateChecker != null) {
            updateChecker.stop();
        }
        if (models != null) {
            models.stop();
        }
        if (furniture != null) {
            furniture.stop();
        }
        if (displays != null) {
            displays.stop();
        }
        if (conversion != null) {
            conversion.shutdown();
        }
    }

    /** Warns about installed plugins older than BedrockBundler supports (or newer than tested). */
    private void checkDependencies() {
        Map<String, String> installed = new java.util.HashMap<>();
        for (Requirements.Requirement requirement : Requirements.PLUGINS) {
            Plugin plugin = getServer().getPluginManager().getPlugin(requirement.plugin());
            if (plugin != null) {
                installed.put(requirement.plugin(), plugin.getPluginMeta().getVersion());
            }
        }
        Plugin models = getServer().getPluginManager().getPlugin(Requirements.MODELS_PLUGIN);
        if (models != null) {
            installed.put(Requirements.MODELS_PLUGIN, models.getPluginMeta().getVersion());
        }
        for (String message : Requirements.check(installed)) {
            getLogger().warning(message);
        }
    }

    /**
     * BetterModel models (pets, NPC figures, crate and fish models) for Bedrock players: converted with the rest
     * and mirrored at runtime. {@code models.enabled: false} switches it off (config reload with a restart).
     */
    private void startModels() {
        if (!getConfig().getBoolean("models.enabled", true)) {
            getLogger().info("Bedrock models are off (models.enabled: false).");
            return;
        }
        if (getServer().getPluginManager().getPlugin("BetterModel") == null) {
            return;
        }
        if (bedrockPlayers == null) {
            getLogger().warning("Bedrock models need Floodgate or Geyser-Spigot on this server; they are disabled.");
            return;
        }
        try {
            dev.bedrockbundler.paper.model.ModelSource modelSource = (dev.bedrockbundler.paper.model.ModelSource)
                    Class.forName("dev.bedrockbundler.paper.model.bettermodel.BetterModelSource")
                            .getDeclaredConstructor().newInstance();
            models = new dev.bedrockbundler.paper.model.ModelMirror(this, this::isBedrock, modelSource,
                    getConfig().getDouble("models.view-range", 48));
            models.enabled(true);
            conversion.models(models, getDataFolder().toPath().getParent().resolve(getConfig().getString("models.directory", "BetterModel/models")));
            models.start();
            getLogger().info("Showing BetterModel models to Bedrock players");
        } catch (ReflectiveOperationException | LinkageError e) {
            getLogger().warning("This build or Java version cannot read BetterModel models (needs a build on Java 25): " + e);
        }
    }

    private Deployer createDeployer() throws IOException {
        Plugin geyser = getServer().getPluginManager().getPlugin("Geyser-Spigot");
        Settings.SyncType type = settings.syncType();
        if (type == Settings.SyncType.AUTO) {
            type = geyser != null ? Settings.SyncType.LOCAL : Settings.SyncType.OFF;
        }
        return switch (type) {
            case LOCAL -> {
                if (geyser == null) {
                    throw new IllegalStateException("sync.type is LOCAL but Geyser-Spigot is not installed");
                }
                LocalGeyserDeployer local = new LocalGeyserDeployer(geyser.getDataFolder().toPath(), getLogger());
                local.checkGeyserConfig();
                installExtension(local);
                yield local;
            }
            case FOLDER -> {
                if (settings.syncFolder().isBlank()) {
                    throw new IllegalStateException("sync.type is FOLDER but sync.folder is empty");
                }
                yield new FolderDeployer(getServer().getWorldContainer().toPath().resolve(settings.syncFolder()).normalize());
            }
            case HTTP -> new HttpDeployer(settings.httpBind(), settings.httpPort(), settings.httpToken());
            default -> offDeployer();
        };
    }

    /**
     * BedrockBundler was called BedrockAdder. Its config is carried over once, so a server keeps its settings
     * after the rename; the old bundle is regenerated anyway (the converter version changed).
     */
    private void migrateLegacyFolder() {
        Path legacy = getDataFolder().toPath().resolveSibling("BedrockAdder").resolve("config.yml");
        Path config = getDataFolder().toPath().resolve("config.yml");
        if (!Files.isRegularFile(legacy) || Files.exists(config)) {
            return;
        }
        try {
            Files.createDirectories(config.getParent());
            Files.copy(legacy, config);
            reloadConfig();
            getLogger().info("Copied the config of BedrockAdder (the former name of this plugin) from " + legacy
                    + ". The old plugins/BedrockAdder folder and jar can be deleted.");
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Could not copy the old BedrockAdder config from " + legacy, e);
        }
    }

    private void installExtension(LocalGeyserDeployer local) {
        try (InputStream jar = getResource(LocalGeyserDeployer.EXTENSION_JAR)) {
            if (jar == null) {
                getLogger().warning("This build does not contain the Geyser extension; install it manually.");
            } else if (local.installExtension(jar)) {
                getLogger().warning("Installed/updated the BedrockBundler Geyser extension. Restart the server to load it.");
            }
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Could not install the Geyser extension", e);
        }
    }

    private Deployer offDeployer() {
        Path folder = getDataFolder().toPath().resolve("bundle");
        return new Deployer() {
            @Override
            public String describe() {
                return folder + " only (sync is off)";
            }

            @Override
            public void deploy(Path bundleDirectory) {
            }

            @Override
            public boolean reachesGeyser() {
                return false;
            }
        };
    }

    /** Picks the content plugin: {@code source} in the config, or Nexo, then ItemsAdder. */
    private ContentSource detectSource() {
        String wanted = getConfig().getString("source", "AUTO").toUpperCase(java.util.Locale.ROOT);
        boolean nexo = getServer().getPluginManager().getPlugin("Nexo") != null;
        boolean itemsAdder = getServer().getPluginManager().getPlugin("ItemsAdder") != null;
        if (nexo && (wanted.equals("NEXO") || (wanted.equals("AUTO")))) {
            if (itemsAdder) {
                getLogger().warning("Both Nexo and ItemsAdder are installed; converting Nexo. Set 'source: ITEMSADDER' to switch.");
            }
            return new NexoSource();
        }
        if (itemsAdder && !wanted.equals("NEXO")) {
            try {
                // Compiled only when the licensed ItemsAdder jar was present at build time.
                return (ContentSource) Class.forName("dev.bedrockbundler.paper.itemsadder.ItemsAdderSource")
                        .getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException | LinkageError e) {
                getLogger().severe("This BedrockBundler build has no ItemsAdder support: " + e);
            }
        }
        return null;
    }

    /** Converts from the content plugin's generated pack (used by the command, Nexo, and as a startup fallback). */
    public void convertFromDisk(boolean force, CommandSender sender) {
        Map<String, byte[]> files;
        try {
            files = source.packFromDisk();
        } catch (IOException | RuntimeException e) {
            // ItemsAdder's zip protection can make the archive unreadable on purpose.
            reply(sender, "Could not read the " + source.pluginName() + " resource pack (" + e.getMessage() + ").");
            return;
        }
        if (files == null) {
            reply(sender, source.pluginName() + " has not generated a resource pack yet.");
            return;
        }
        convert(files, force, sender);
    }

    /** Snapshots the registry (global thread) and converts in the background. */
    public void convert(Map<String, byte[]> files, boolean force, CommandSender sender) {
        Scheduling.global(this, () -> conversion.convert(source, files, force, sender));
    }

    /** Whether a player joined through Geyser; false when neither Floodgate nor Geyser is on this server. */
    public boolean isBedrock(org.bukkit.entity.Player player) {
        return bedrockPlayers != null && bedrockPlayers.isBedrock(player);
    }

    public boolean autoConvert() {
        return settings.autoConvert();
    }

    /** Plays emotes for Bedrock players through Geyser on this server; one per plugin. */
    public synchronized EmotePlayer emotePlayer() {
        if (emotePlayer == null) {
            emotePlayer = new EmotePlayer(this);
        }
        return emotePlayer;
    }

    ContentSource source() {
        return source;
    }

    /** Mirror stands alive per kind, for {@code /bedrockbundler status}; null when nothing is mirrored. */
    String mirrorStatus() {
        StringBuilder line = new StringBuilder();
        if (furniture != null) {
            line.append(furniture.count()).append(" furniture");
        }
        if (displays != null) {
            line.append(line.isEmpty() ? "" : ", ").append(displays.statusLine());
        }
        return line.isEmpty() ? null : line.toString();
    }

    private void reply(CommandSender sender, String message) {
        getLogger().warning(message);
        if (sender != null && !(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            sender.sendMessage("[BedrockBundler] " + message);
        }
    }

    Settings settings() {
        return settings;
    }

    /** Number of BetterModel models currently mirrored for Bedrock, or -1 when models are off. */
    int modelCount() {
        return models == null ? -1 : models.count();
    }

    ConversionService conversion() {
        return conversion;
    }

    /** Null when update checks are off. */
    UpdateChecker updateChecker() {
        return updateChecker;
    }
}
