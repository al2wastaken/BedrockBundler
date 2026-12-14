package dev.bedrockbundler.common.convert;

import dev.bedrockbundler.common.ConversionLog;
import dev.bedrockbundler.common.Json;
import dev.bedrockbundler.common.bedrock.BedrockPack;
import dev.bedrockbundler.common.bedrock.Textures;
import dev.bedrockbundler.common.input.ConversionInput;
import dev.bedrockbundler.common.input.IaBlock;
import dev.bedrockbundler.common.input.IaItem;
import dev.bedrockbundler.common.java.JavaPack;
import dev.bedrockbundler.common.java.ModelResolver;
import dev.bedrockbundler.common.java.VanillaAssets;
import dev.bedrockbundler.common.model.ModelConverter;
import dev.bedrockbundler.common.model.ModelInput;
import dev.bedrockbundler.common.model.ModelSpec;
import dev.bedrockbundler.common.spec.BlockSpec;
import dev.bedrockbundler.common.spec.Bundle;
import dev.bedrockbundler.common.spec.ItemSpec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Converts a custom content resource pack plus registry snapshot into a {@link Bundle} and Bedrock pack. */
public final class Converter {

    /** Bump whenever converter output changes, so servers regenerate bundles made by older versions. */
    public static final int CONVERTER_VERSION = 42;

    public record Result(Bundle bundle, byte[] mcpack, byte[] mappings, byte[] blockMappings, List<String> warnings) {
    }

    private Converter() {
    }

    /** Hash identifying the conversion input; equal hashes produce identical output. */
    public static String hash(ConversionInput input, ConversionContext.Options options) {
        return hash(input, options, VanillaAssets.NONE);
    }

    /** As {@link #hash(ConversionInput, ConversionContext.Options)}; the vanilla assets' version changes the output. */
    public static String hash(ConversionInput input, ConversionContext.Options options, VanillaAssets vanilla) {
        String extra = CONVERTER_VERSION + "|" + vanilla.version() + "|" + options + "|" + Json.GSON.toJson(input.items()) + "|" + Json.GSON.toJson(input.blocks())
                + (input.paintings().isEmpty() ? "" : "|" + Json.GSON.toJson(input.paintings()))
                + (input.emotes().isEmpty() ? "" : "|" + Json.GSON.toJson(input.emotes()))
                + "|" + modelsDigest(input);
        return JavaPack.hash(input.javaPack(), extra);
    }

    /** Models are big byte arrays: hash them instead of serialising them into the hash input. */
    private static String modelsDigest(ConversionInput input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            for (ModelInput model : input.models().stream().sorted(Comparator.comparing(ModelInput::id)).toList()) {
                digest.update(model.id().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(model.bbmodel());
                digest.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Furniture that changes its model by swapping the item_model of the displayed item, like Nexo's connectable
     * furniture ({@code nexo:connectable/connectable} becomes {@code ..._left}, {@code _inner} and so on next to a
     * neighbour). Every item definition named {@code <model>_<variant>} next to a furniture item's model becomes an
     * item of its own, so Geyser knows those models too.
     */
    static List<IaItem> modelVariants(List<IaItem> items, JavaPack pack) {
        Set<String> known = new HashSet<>();
        for (IaItem item : items) {
            if (item.itemModel() != null) {
                known.add(item.itemModel());
            }
        }
        List<IaItem> variants = new ArrayList<>();
        for (IaItem item : items) {
            if (!item.furniture() || item.itemModel() == null) {
                continue;
            }
            dev.bedrockbundler.common.ResourceId model = dev.bedrockbundler.common.ResourceId.parse(item.itemModel());
            String prefix = "assets/" + model.namespace() + "/items/" + model.path() + "_";
            for (String path : pack.paths().stream().sorted().toList()) {
                if (!path.startsWith(prefix) || !path.endsWith(".json")) {
                    continue;
                }
                String suffix = path.substring(prefix.length(), path.length() - 5);
                String variantModel = model.namespace() + ":" + model.path() + "_" + suffix;
                if (suffix.contains("/") || !known.add(variantModel)) {
                    continue;
                }
                variants.add(new IaItem(item.id() + "_" + suffix, item.material(), variantModel, null,
                        item.displayName(), item.maxStackSize(), item.maxDamage(), item.equipSlot(), item.armorAsset(),
                        item.protection(), item.food(), item.block(), true).withEntityDisplay(item.entityDisplay()));
            }
        }
        return variants;
    }

    public static Result convert(ConversionInput input, ConversionContext.Options options, String packName) {
        return convert(input, options, packName, VanillaAssets.NONE);
    }

    /**
     * @param vanilla vanilla client files; {@code minecraft:} textures that models use but the pack does not carry
     *                are copied from here into the Bedrock pack
     */
    public static Result convert(ConversionInput input, ConversionContext.Options options, String packName,
                                 VanillaAssets vanilla) {
        ConversionLog log = new ConversionLog();
        Map<String, byte[]> files = input.javaPack();
        List<IaItem> paintings = List.of();
        Map<String, ItemConverter.ExternalTexture> external = new java.util.HashMap<>();
        if (!input.paintings().isEmpty()) {
            files = new java.util.HashMap<>(files);
            paintings = PaintingConverter.items(input.paintings(), files, log, external);
        }
        JavaPack javaPack = new JavaPack(files);
        BedrockPack bedrockPack = new BedrockPack();
        ConversionContext ctx = new ConversionContext(javaPack, new ModelResolver(javaPack, log),
                new Textures(javaPack, vanilla, log), bedrockPack, log, options);

        List<IaItem> sortedItems = new ArrayList<>(input.items());
        sortedItems.addAll(modelVariants(input.items(), javaPack));
        sortedItems.addAll(paintings);
        sortedItems.sort(Comparator.comparing(IaItem::id));
        ItemConverter itemConverter = new ItemConverter(ctx, external);
        List<ItemSpec> items = new ArrayList<>();
        Set<String> bedrockIds = new HashSet<>();
        for (IaItem item : sortedItems) {
            try {
                ItemSpec spec = itemConverter.convert(item);
                if (spec != null && bedrockIds.add(spec.bedrockId())) {
                    items.add(spec);
                } else if (spec != null) {
                    log.warn("Item " + item.id() + " collides with another item as " + spec.bedrockId() + "; skipped");
                }
            } catch (RuntimeException e) {
                log.warn("Item " + item.id() + " failed: " + e);
            }
        }

        List<IaBlock> sortedBlocks = new ArrayList<>(input.blocks());
        sortedBlocks.sort(Comparator.comparing(IaBlock::id));
        BlockConverter blockConverter = new BlockConverter(ctx);
        List<BlockSpec> blocks = new ArrayList<>();
        Set<String> javaStates = new HashSet<>();
        for (IaBlock block : sortedBlocks) {
            try {
                BlockSpec spec = blockConverter.convert(block);
                if (spec != null && javaStates.add(spec.javaState())) {
                    blocks.add(spec);
                } else if (spec != null) {
                    log.warn("Block " + block.id() + " uses " + spec.javaState() + " like another block; skipped");
                }
            } catch (RuntimeException e) {
                log.warn("Block " + block.id() + " failed: " + e);
            }
        }

        try {
            EmoteConverter.convert(input.emotes(), ctx);
        } catch (RuntimeException e) {
            log.warn("Emote conversion failed: " + e);
        }

        if (options.fonts()) {
            try {
                new FontConverter(ctx).convert();
            } catch (RuntimeException e) {
                log.warn("Font conversion failed: " + e);
            }
        }

        try {
            new SoundConverter(ctx).convert();
        } catch (RuntimeException e) {
            log.warn("Sound conversion failed: " + e);
        }

        List<ModelSpec> models = List.of();
        if (!input.models().isEmpty()) {
            try {
                models = ModelConverter.convert(input.models(), bedrockPack, log);
                for (ModelSpec spec : models) {
                    // A model that needs more than 32 entity properties (Bedrock's limit) cannot be driven.
                    if (spec.properties().size() > 32) {
                        log.warn("model " + spec.id() + " needs " + spec.properties().size() + " entity properties; Bedrock allows 32");
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Model conversion failed: " + e);
            }
        }

        String hash = hash(input, options);
        // Keep version components small (0-999); any content change still changes the version. The pack UUID is
        // derived from the pack name and stays the same, so this version is what makes Bedrock clients download a
        // pack that was swapped in without a Geyser restart instead of using their cached copy.
        int[] version = {1, Integer.parseInt(hash.substring(0, 4), 16) % 1000, Integer.parseInt(hash.substring(4, 8), 16) % 1000};
        byte[] mcpack = bedrockPack.build(packName, "Custom content for Bedrock players, generated by BedrockBundler", version);
        Bundle bundle = new Bundle(Bundle.FORMAT_VERSION, CONVERTER_VERSION, hash, items, blocks, models,
                Bundle.registryHash(CONVERTER_VERSION, items, blocks, models));
        return new Result(bundle, mcpack, MappingWriter.bytes(items), BlockMappingWriter.bytes(blocks), log.warnings());
    }
}
