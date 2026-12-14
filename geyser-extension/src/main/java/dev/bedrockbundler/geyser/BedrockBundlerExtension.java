package dev.bedrockbundler.geyser;

import dev.bedrockbundler.common.convert.Converter;
import dev.bedrockbundler.common.spec.BlockSpec;
import dev.bedrockbundler.common.spec.Bundle;
import dev.bedrockbundler.common.spec.ItemSpec;
import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.block.custom.CustomBlockData;
import org.geysermc.geyser.api.block.custom.component.CustomBlockComponents;
import org.geysermc.geyser.api.block.custom.component.GeometryComponent;
import org.geysermc.geyser.api.block.custom.component.MaterialInstance;
import org.geysermc.geyser.api.block.custom.component.TransformationComponent;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomBlocksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomItemsEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineResourcePacksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostInitializeEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostReloadEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPreInitializeEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserShutdownEvent;
import org.geysermc.geyser.api.extension.Extension;
import org.geysermc.geyser.api.item.custom.v2.CustomItemBedrockOptions;
import org.geysermc.geyser.api.item.custom.v2.CustomItemDefinition;
import org.geysermc.geyser.api.item.custom.v2.component.java.JavaConsumable;
import org.geysermc.geyser.api.item.custom.v2.component.java.JavaEquippable;
import org.geysermc.geyser.api.item.custom.v2.component.java.JavaFoodProperties;
import org.geysermc.geyser.api.item.custom.v2.component.java.JavaItemDataComponents;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.predicate.item.ItemRangeDispatchPredicate;
import org.geysermc.geyser.api.util.CreativeCategory;
import org.geysermc.geyser.api.util.Identifier;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Registers the Nexo or ItemsAdder content converted by the BedrockBundler Paper plugin: custom items, custom blocks
 * and the Bedrock resource pack. Geyser only builds its item and block registries at startup, so new or changed
 * items and blocks need a Geyser restart. A new bundle that changes only the resource pack is picked up while Geyser
 * runs (see {@link #checkForUpdate()}) and sent to Bedrock players from their next join.
 */
public final class BedrockBundlerExtension implements Extension {

    private static final String FULL_BLOCK_GEOMETRY = "minecraft:geometry.full_block";

    /** The bundle Geyser registered its items and blocks from at startup. */
    private volatile Bundle bundle;
    private volatile ExtensionConfig config;

    /** A resource pack that arrived while Geyser runs, with the bundle it came from. */
    private record LivePack(Bundle bundle, ResourcePack pack, Path file) {
    }

    /** The newest pack swapped in without a restart; sessions get it instead of the startup pack. Null until then. */
    private volatile LivePack live;
    /** UUID of the pack registered at startup, which each session drops in favour of {@link #live}. */
    private volatile UUID startupPackUuid;
    /** Hash of the newest bundle already handled (swapped in, or reported as needing a restart). */
    private volatile String handledHash;
    /** Plugin version already warned about, so a mismatch is logged once per version. */
    private volatile String warnedPluginVersion;
    /** Last hot-reload error, so a sync target that stays down is logged once, not every poll. */
    private volatile String lastError;
    /** Bundle hash whose pack each Bedrock session received, to reconnect only those with an older one. */
    private final Map<GeyserConnection, String> sessionPacks = Collections.synchronizedMap(new WeakHashMap<>());
    /** Swapped-in packs no longer served, with the time they were replaced; deleted once no join can still fetch them. */
    private final Map<Path, Instant> retiredPacks = new ConcurrentHashMap<>();
    /** How long a replaced pack stays for players who joined just before the swap and are still downloading it. */
    private static final Duration RETIRED_PACK_GRACE = Duration.ofMinutes(10);
    private ScheduledExecutorService poller;
    /** Shared by every download and hash check; a new client per poll would leave a selector thread behind each time. */
    private HttpClient http;
    private int httpTimeoutSeconds;

    /** Where the plugin (or a sync) delivers new bundles; may change while Geyser runs. */
    private Path bundleFolder() {
        return dataFolder().resolve("bundle");
    }

    /**
     * Snapshot of the bundle taken at startup. Geyser serves the pack from here: it hashes the pack file once,
     * so the file must not change underneath it when the plugin delivers a new conversion.
     */
    private Path activeFolder() {
        return dataFolder().resolve("active");
    }

    /**
     * Packs swapped in while Geyser runs, one file per bundle hash. Geyser hashes a pack file once, so a file it serves
     * is never overwritten: every new pack gets a file of its own.
     */
    private Path liveFolder() {
        return dataFolder().resolve("live");
    }

    @Subscribe
    public void onPreInitialize(GeyserPreInitializeEvent event) {
        try {
            ExtensionConfig config = ExtensionConfig.load(dataFolder());
            this.config = config;
            sync(config);
            // active/ now holds the newest bundle, so packs swapped in during the last run are obsolete.
            deleteLivePacks(null, null);
            checkPluginVersion();
            if (Files.isRegularFile(bundleFolder().resolve(Bundle.SPEC_FILE))) {
                Bundle.copy(bundleFolder(), activeFolder());
            }
            bundle = Bundle.read(activeFolder());
        } catch (IOException | RuntimeException e) {
            logger().error("Could not load the BedrockBundler bundle", e);
        }
        // Rejected bundles count as handled too: the poller must not report the same bundle again.
        Bundle loaded = bundle;
        if (bundle == null) {
            logger().warning("No BedrockBundler bundle found in " + bundleFolder()
                    + ". Run /bedrockbundler reload on the Nexo or ItemsAdder server, then restart Geyser.");
        } else if (bundle.formatVersion() != Bundle.FORMAT_VERSION) {
            logger().error("Bundle format " + bundle.formatVersion() + " does not match this extension ("
                    + Bundle.FORMAT_VERSION + "). Update the BedrockBundler plugin and extension together.");
            bundle = null;
        } else if (bundle.converterVersion() != Converter.CONVERTER_VERSION) {
            logger().warning("The BedrockBundler bundle was made by a different converter version ("
                    + bundle.converterVersion() + ", expected " + Converter.CONVERTER_VERSION
                    + ") and is ignored. It is regenerated when the content plugin loads; restart Geyser afterwards.");
            bundle = null;
        } else {
            logger().info("Loaded BedrockBundler bundle " + bundle.hash().substring(0, 12) + ": "
                    + bundle.items().size() + " items, " + bundle.blocks().size() + " blocks, "
                    + bundle.models().size() + " entity models");
            startModels();
        }
        handledHash = loaded == null ? null : loaded.hash();
    }

    /** Entity models need the public custom entity API of Geyser 2.12+; older Geysers just skip them. */
    private void startModels() {
        if (bundle.models().isEmpty()) {
            return;
        }
        try {
            Class.forName("org.geysermc.geyser.api.event.lifecycle.GeyserDefineEntitiesEvent");
            ModelSupport support = new ModelSupport(logger(), bundle);
            eventBus().register(support);
        } catch (ClassNotFoundException | LinkageError e) {
            logger().warning("This Geyser has no custom entity API (needs 2.12 or newer): "
                    + bundle.models().size() + " entity models are not registered.");
        }
    }

    private void sync(ExtensionConfig config) {
        try {
            switch (config.source()) {
                case LOCAL -> {
                }
                case FOLDER -> {
                    Path folder = Path.of(config.folder());
                    if (Files.isRegularFile(folder.resolve(Bundle.SPEC_FILE))) {
                        Bundle.copy(folder, bundleFolder());
                    } else {
                        logger().warning("No bundle in shared folder " + folder + "; using the last copy");
                    }
                }
                case HTTP -> download(config);
            }
        } catch (IOException | RuntimeException e) {
            logger().warning("Bundle sync (" + config.source() + ") failed, using the last copy: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void download(ExtensionConfig config) throws IOException, InterruptedException {
        if (config.url().isEmpty()) {
            throw new IOException("'url' is not set in config.properties");
        }
        HttpClient client = httpClient(config);
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.url()))
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Authorization", "Bearer " + config.token())
                .GET()
                .build();
        HttpResponse<java.io.InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (java.io.InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode() + " from " + config.url());
            }
            Bundle.unzip(body, bundleFolder());
        }
        logger().info("Downloaded BedrockBundler bundle from " + config.url());
    }

    // ------------------------------------------------------------------ items

    @Subscribe
    public void onDefineCustomItems(GeyserDefineCustomItemsEvent event) {
        if (bundle == null) {
            return;
        }
        int registered = 0;
        boolean dyeable = dyeableSupported();
        boolean warned = false;
        for (ItemSpec spec : bundle.items()) {
            if (spec.dyedIcon() != null && !dyeable && !warned) {
                warned = true;
                logger().warning("This Geyser is older than 2.12 and cannot make custom items dyeable: dyed items keep their "
                        + "undyed look. Update Geyser to dye them.");
            }
            try {
                event.register(Identifier.of(spec.javaItem()), definition(spec, dyeable));
                registered++;
            } catch (RuntimeException | LinkageError e) {
                logger().warning("Could not register item " + spec.bedrockId() + ": " + e);
            }
        }
        logger().info("Registered " + registered + " custom items");
    }

    /** Dyeable custom items and their dyed icons came with Geyser 2.12; older API jars lack the methods. */
    private static boolean dyeableSupported() {
        try {
            CustomItemBedrockOptions.Builder.class.getMethod("dyeable", int.class);
            Class.forName("org.geysermc.geyser.api.item.custom.v2.CustomItemIcons");
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }

    /** Only loaded when the Geyser API has dyeable items, so older Geysers never resolve its classes. */
    private static final class Dyeable {

        static void apply(CustomItemBedrockOptions.Builder options, ItemSpec spec) {
            options.dyeable(spec.dyeColor() == null ? 0xFFFFFF : spec.dyeColor());
            options.icons(org.geysermc.geyser.api.item.custom.v2.CustomItemIcons.builder()
                    .defaultIcon(spec.icon()).dyedIcon(spec.dyedIcon()).build());
        }
    }

    private static CustomItemDefinition definition(ItemSpec spec, boolean dyeable) {
        CustomItemBedrockOptions.Builder options = CustomItemBedrockOptions.builder()
                .icon(spec.icon())
                .allowOffhand(true)
                .displayHandheld(spec.handheld())
                .creativeCategory(category(spec.creativeCategory()));
        if (spec.protection() > 0) {
            options.protectionValue(spec.protection());
        }
        if (dyeable && spec.dyedIcon() != null) {
            // Marks the item dyeable on Bedrock, with the undyed colour of the Java model; Geyser sends the Java
            // dyed_color as the item's customColor, and the client tints the dyed (grayscale) icon with it.
            Dyeable.apply(options, spec);
        }
        if (spec.tags() != null) {
            for (String tag : spec.tags()) {
                options.tag(Identifier.of(tag));
            }
        }

        CustomItemDefinition.Builder builder = CustomItemDefinition.builder(Identifier.of(spec.bedrockId()), Identifier.of(spec.model()))
                .bedrockOptions(options);
        if (spec.displayName() != null) {
            builder.displayName(spec.displayName());
        }
        if (spec.customModelData() != null) {
            // ItemsAdder hands out sequential CustomModelData; the highest matching threshold wins.
            builder.predicate(ItemRangeDispatchPredicate.legacyCustomModelData(spec.customModelData()));
        }
        if (spec.maxStackSize() != null) {
            builder.component(JavaItemDataComponents.MAX_STACK_SIZE, spec.maxStackSize());
        }
        if (spec.maxDamage() != null) {
            builder.component(JavaItemDataComponents.MAX_DAMAGE, spec.maxDamage());
        }
        JavaEquippable.EquipmentSlot slot = slot(spec.equipSlot());
        if (slot != null) {
            builder.component(JavaItemDataComponents.EQUIPPABLE, JavaEquippable.of(slot));
        }
        if (spec.food() != null) {
            builder.component(JavaItemDataComponents.FOOD,
                    JavaFoodProperties.of(spec.food().nutrition(), spec.food().saturation(), spec.food().canAlwaysEat()));
            builder.component(JavaItemDataComponents.CONSUMABLE, JavaConsumable.of(1.6f, JavaConsumable.Animation.EAT));
        }
        return builder.build();
    }

    private static CreativeCategory category(String name) {
        return switch (name) {
            case "construction" -> CreativeCategory.CONSTRUCTION;
            case "nature" -> CreativeCategory.NATURE;
            case "equipment" -> CreativeCategory.EQUIPMENT;
            default -> CreativeCategory.ITEMS;
        };
    }

    private static JavaEquippable.EquipmentSlot slot(String name) {
        if (name == null) {
            return null;
        }
        return switch (name) {
            case "head" -> JavaEquippable.EquipmentSlot.HEAD;
            case "chest" -> JavaEquippable.EquipmentSlot.CHEST;
            case "legs" -> JavaEquippable.EquipmentSlot.LEGS;
            case "feet" -> JavaEquippable.EquipmentSlot.FEET;
            case "body" -> JavaEquippable.EquipmentSlot.BODY;
            default -> null;
        };
    }

    // ------------------------------------------------------------------ blocks

    @Subscribe
    public void onDefineCustomBlocks(GeyserDefineCustomBlocksEvent event) {
        if (bundle == null) {
            return;
        }
        int registered = 0;
        for (BlockSpec spec : bundle.blocks()) {
            try {
                CustomBlockData block = block(spec);
                event.register(block);
                event.registerOverride(spec.javaState(), block.defaultBlockState());
                registered++;
            } catch (RuntimeException e) {
                logger().warning("Could not register block " + spec.name() + " (" + spec.javaState() + "): " + e.getMessage());
            }
        }
        logger().info("Registered " + registered + " custom blocks");
    }

    private static CustomBlockData block(BlockSpec spec) {
        CustomBlockComponents.Builder components = CustomBlockComponents.builder()
                .geometry(GeometryComponent.builder()
                        .identifier(spec.geometry() != null ? spec.geometry() : FULL_BLOCK_GEOMETRY)
                        .build())
                .destructibleByMining(spec.destroyTime())
                .lightEmission(spec.lightEmission());
        if (spec.displayName() != null) {
            components.displayName(spec.displayName());
        }
        if (spec.rotationX() != 0 || spec.rotationY() != 0) {
            // Java blockstate rotations are clockwise seen from above; Bedrock's Y rotation is the other way.
            components.transformation(new TransformationComponent(spec.rotationX(), -spec.rotationY(), 0));
        }
        for (Map.Entry<String, BlockSpec.Material> entry : spec.materials().entrySet()) {
            BlockSpec.Material material = entry.getValue();
            components.materialInstance(entry.getKey(), MaterialInstance.builder()
                    .texture(material.texture())
                    .renderMethod(material.renderMethod())
                    .faceDimming(true)
                    .ambientOcclusion(true)
                    .build());
        }
        return CustomBlockData.builder()
                .name(spec.name())
                .includedInCreativeInventory(false)
                .components(components.build())
                .build();
    }

    // ------------------------------------------------------------------ resource pack

    @Subscribe
    public void onDefineResourcePacks(GeyserDefineResourcePacksEvent event) {
        Path pack = activeFolder().resolve(Bundle.PACK_FILE);
        if (bundle == null || !Files.isRegularFile(pack)) {
            return;
        }
        try {
            ResourcePack resourcePack = ResourcePack.create(PackCodec.path(pack));
            startupPackUuid = resourcePack.uuid();
            event.register(resourcePack);
            logger().info("Registered resource pack " + pack.getFileName());
        } catch (RuntimeException e) {
            logger().error("Could not register the BedrockBundler resource pack", e);
        }
    }

    // ------------------------------------------------------------------ resource pack updates without a restart

    /** Sends the newest pack to each joining Bedrock player in place of the one registered at startup. */
    @Subscribe
    public void onSessionLoadResourcePacks(SessionLoadResourcePacksEvent event) {
        LivePack current = live;
        if (current != null) {
            PackUpdates.swapIn(event, startupPackUuid, current.pack());
        }
        Bundle served = current != null ? current.bundle() : bundle;
        if (served != null) {
            sessionPacks.put(event.connection(), served.hash());
        }
    }

    @Subscribe
    public void onPostInitialize(GeyserPostInitializeEvent event) {
        startPoller();
    }

    /** {@code /geyser reload}: reads config.properties again, so poll and reconnect settings apply without a restart. */
    @Subscribe
    public void onPostReload(GeyserPostReloadEvent event) {
        try {
            config = ExtensionConfig.load(dataFolder());
        } catch (IOException | RuntimeException e) {
            logger().warning("Could not reload config.properties, keeping the previous settings: " + e.getMessage());
        }
        stopPoller();
        startPoller();
    }

    @Subscribe
    public void onShutdown(GeyserShutdownEvent event) {
        stopPoller();
        closeHttpClient();
    }

    private synchronized void startPoller() {
        ExtensionConfig config = this.config;
        if (config == null || config.hotReloadSeconds() <= 0 || (poller != null && !poller.isShutdown())) {
            return;
        }
        poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BedrockBundler-PackUpdates");
            thread.setDaemon(true);
            return thread;
        });
        int seconds = config.hotReloadSeconds();
        poller.scheduleWithFixedDelay(this::checkForUpdate, seconds, seconds, TimeUnit.SECONDS);
    }

    private synchronized void stopPoller() {
        if (poller != null) {
            poller.shutdownNow();
            poller = null;
        }
    }

    /**
     * Looks for a newer bundle (pulling it first for FOLDER and HTTP sync). If its items and blocks match what Geyser
     * registered at startup, its pack is swapped in for players who join from now on; otherwise a restart is needed.
     */
    void checkForUpdate() {
        ExtensionConfig config = this.config;
        try {
            pull(config);
            checkPluginVersion();
            Bundle next = Bundle.read(bundleFolder());
            lastError = null;
            PackUpdates.Action action = PackUpdates.decide(bundle, next, handledHash);
            if (action == PackUpdates.Action.NONE) {
                LivePack current = live;
                if (current != null && !retiredPacks.isEmpty()) {
                    deleteRetiredPacks(current.file()); // packs whose grace time ran out since the last swap
                }
                return;
            }
            String id = next.hash().substring(0, 12);
            if (action == PackUpdates.Action.INCOMPATIBLE) {
                handledHash = next.hash();
                logger().warning("New BedrockBundler bundle " + id + " was made by a different BedrockBundler version. "
                        + "Update the plugin and this extension together, then restart Geyser.");
                return;
            }
            if (action == PackUpdates.Action.RESTART) {
                handledHash = next.hash();
                logger().warning("New BedrockBundler bundle " + id + " adds, removes or changes items, blocks or models; "
                        + "restart Geyser to load it. Bedrock players keep the current content until then.");
                return;
            }
            Path file = PackUpdates.copyPack(bundleFolder(), liveFolder(), next);
            if (file == null) {
                return; // a newer bundle arrived while copying; take that one on the next poll
            }
            ResourcePack pack = ResourcePack.create(PackCodec.path(file));
            LivePack previous = live;
            live = new LivePack(next, pack, file);
            handledHash = next.hash();
            if (previous != null && !previous.file().equals(file)) {
                retiredPacks.put(previous.file(), Instant.now());
            }
            retiredPacks.remove(file);
            deleteRetiredPacks(file);
            logger().info("Swapped in the resource pack of BedrockBundler bundle " + id + " without a restart. "
                    + "Bedrock players get it when they join"
                    + (config.reconnectPlayers() ? "; online players are reconnected." : " or rejoin."));
            if (config.reconnectPlayers()) {
                reconnectOutdated(next.hash(), config.reconnectDelaySeconds());
            }
        } catch (IOException | RuntimeException e) {
            String message = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (!message.equals(lastError)) {
                lastError = message;
                logger().warning("Could not check for a new BedrockBundler bundle (" + config.source() + "): " + message);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Warns once per plugin version when the plugin delivering bundles is another release than this extension. */
    private void checkPluginVersion() {
        String pluginVersion;
        try {
            pluginVersion = Bundle.readPluginVersion(bundleFolder());
        } catch (IOException e) {
            logger().debug("Could not read the plugin version of the bundle: " + e.getMessage());
            return; // informational only; never let it stop the bundle from loading
        }
        if (pluginVersion == null || pluginVersion.equals(warnedPluginVersion)) {
            return;
        }
        String warning = PackUpdates.versionWarning(pluginVersion, description().version());
        if (warning != null) {
            warnedPluginVersion = pluginVersion;
            logger().warning(warning);
        }
    }

    /** Brings bundle/ up to date with the sync source, downloading or copying only when its hash changed. */
    private void pull(ExtensionConfig config) throws IOException, InterruptedException {
        switch (config.source()) {
            case LOCAL -> {
                // The plugin on this server writes bundle/ itself.
            }
            case FOLDER -> {
                Path folder = Path.of(config.folder());
                Bundle shared = Bundle.read(folder);
                if (shared != null && !shared.hash().equals(localHash())) {
                    Bundle.copy(folder, bundleFolder());
                }
            }
            case HTTP -> {
                String remote = remoteHash(config);
                if (!remote.isEmpty() && !remote.equals(localHash())) {
                    download(config);
                }
            }
        }
    }

    private synchronized HttpClient httpClient(ExtensionConfig config) {
        if (http == null || httpTimeoutSeconds != config.timeoutSeconds()) {
            closeHttpClient();
            httpTimeoutSeconds = config.timeoutSeconds();
            http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(httpTimeoutSeconds)).build();
        }
        return http;
    }

    private synchronized void closeHttpClient() {
        if (http != null) {
            http.close();
            http = null;
        }
    }

    private String localHash() throws IOException {
        Bundle local = Bundle.read(bundleFolder());
        return local == null ? null : local.hash();
    }

    private String remoteHash(ExtensionConfig config) throws IOException, InterruptedException {
        if (config.url().isEmpty()) {
            throw new IOException("'url' is not set in config.properties");
        }
        HttpClient client = httpClient(config);
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.hashUrl()))
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Authorization", "Bearer " + config.token())
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " from " + config.hashUrl());
        }
        return response.body().trim();
    }

    /** Deletes replaced packs whose grace time is over; failures are only logged. */
    private void deleteRetiredPacks(Path keep) {
        try {
            for (Path file : PackUpdates.deleteLivePacks(liveFolder(), keep, retiredPacks, Instant.now(), RETIRED_PACK_GRACE)) {
                logger().debug("Could not delete old pack " + file);
            }
        } catch (IOException e) {
            logger().debug("Could not clean " + liveFolder() + ": " + e.getMessage());
        }
    }

    /** Deletes swapped-in packs other than {@code keep} and {@code previous}; failures are only logged. */
    private void deleteLivePacks(Path keep, Path previous) {
        try {
            for (Path file : PackUpdates.deleteLivePacks(liveFolder(), keep, previous)) {
                logger().debug("Could not delete old pack " + file);
            }
        } catch (IOException e) {
            logger().debug("Could not clean " + liveFolder() + ": " + e.getMessage());
        }
    }

    /**
     * Bedrock clients take packs only when they join: reconnect online players who got an older pack, to the address
     * they joined with, after telling them in chat.
     */
    private void reconnectOutdated(String hash, int delaySeconds) {
        List<GeyserConnection> outdated = PackUpdates.<GeyserConnection>outdated(
                GeyserApi.api().onlineConnections(), sessionPacks::get, hash);
        outdated.removeIf(connection -> connection.joinAddress() == null);
        if (outdated.isEmpty()) {
            return;
        }
        for (GeyserConnection connection : outdated) {
            connection.sendMessage("\u00a7e[BedrockBundler] New content textures are ready. Reconnecting you in "
                    + delaySeconds + " seconds...");
        }
        logger().info("Reconnecting " + outdated.size() + " Bedrock player(s) for the new resource pack in "
                + delaySeconds + " s");
        ScheduledExecutorService scheduler = poller;
        Runnable transfer = () -> {
            for (GeyserConnection connection : outdated) {
                try {
                    connection.transfer(connection.joinAddress(), connection.joinPort());
                } catch (RuntimeException e) {
                    logger().warning("Could not reconnect " + connection.bedrockUsername() + ": " + e.getMessage());
                }
            }
        };
        if (scheduler != null) {
            scheduler.schedule(transfer, delaySeconds, TimeUnit.SECONDS);
        } else {
            transfer.run();
        }
    }
}
