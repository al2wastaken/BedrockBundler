package dev.bedrockbundler.common.spec;

import dev.bedrockbundler.common.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The unit that moves from the Paper plugin to the Geyser extension: registry specs plus the Bedrock pack.
 *
 * <pre>
 * bundle/
 *   bundle.json            this record
 *   BedrockBundler.mcpack    Bedrock resource pack
 *   geyser_mappings.json   the same items as Geyser v2 JSON mappings (for servers without the extension)
 *   geyser_block_mappings.json  the same blocks as Geyser format 1 JSON block mappings
 *   plugin-version.txt     version of the BedrockBundler plugin that delivered it, checked by the extension
 * </pre>
 */
public record Bundle(int formatVersion, int converterVersion, String hash, List<ItemSpec> items, List<BlockSpec> blocks,
                     List<dev.bedrockbundler.common.model.ModelSpec> models, String registryHash) {

    public static final int FORMAT_VERSION = 2;

    public Bundle(int formatVersion, int converterVersion, String hash, List<ItemSpec> items, List<BlockSpec> blocks) {
        this(formatVersion, converterVersion, hash, items, blocks, List.of(), null);
    }

    public Bundle(int formatVersion, int converterVersion, String hash, List<ItemSpec> items, List<BlockSpec> blocks,
                  String registryHash) {
        this(formatVersion, converterVersion, hash, items, blocks, List.of(), registryHash);
    }

    /** Never null: bundles written before entity models existed have no list. */
    @Override
    public List<dev.bedrockbundler.common.model.ModelSpec> models() {
        return models == null ? List.of() : models;
    }
    public static final String SPEC_FILE = "bundle.json";
    public static final String PACK_FILE = "BedrockBundler.mcpack";
    public static final String MAPPINGS_FILE = "geyser_mappings.json";
    public static final String BLOCK_MAPPINGS_FILE = "geyser_block_mappings.json";
    /**
     * Written on every delivery, not only on conversion: an updated plugin may deliver an unchanged bundle, and the
     * extension should still see the plugin's new version.
     */
    public static final String PLUGIN_VERSION_FILE = "plugin-version.txt";
    private static final List<String> FILES = List.of(PACK_FILE, MAPPINGS_FILE, BLOCK_MAPPINGS_FILE, PLUGIN_VERSION_FILE,
            SPEC_FILE);

    public static String registryHash(int converterVersion, List<ItemSpec> items, List<BlockSpec> blocks) {
        return registryHash(converterVersion, items, blocks, List.of());
    }

    /**
     * Hash of what Geyser keeps in its registries: the item, block and entity model definitions. Geyser builds those
     * only at startup, so a new bundle with the same registry hash differs in its resource pack alone and can be served
     * without a restart. Bundles written before this field existed have none and always need a restart.
     */
    public static String registryHash(int converterVersion, List<ItemSpec> items, List<BlockSpec> blocks,
                                      List<dev.bedrockbundler.common.model.ModelSpec> models) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String text = converterVersion + "|" + Json.GSON.toJson(items) + "|" + Json.GSON.toJson(blocks);
            if (models != null && !models.isEmpty()) {
                text += "|" + Json.GSON.toJson(models);
            }
            digest.update(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Short key that tells whether a model assignment from the plugin fits the models Geyser registered: the registry
     * hash, which only changes with the item, block and model definitions. A bundle that changed only its pack (swapped
     * in without a restart) keeps the key, so its models still show. Bundles without a registry hash use their hash.
     */
    public String modelKey() {
        String key = registryHash != null ? registryHash : hash;
        return key == null ? "" : key.substring(0, Math.min(12, key.length()));
    }

    /** True when {@code other} changes only the resource pack relative to this bundle (no Geyser restart needed). */
    public boolean sameRegistry(Bundle other) {
        return other != null && registryHash != null && registryHash.equals(other.registryHash());
    }

    /** Records which plugin version delivers the bundle in {@code directory}. */
    public static void writePluginVersion(Path directory, String version) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve(PLUGIN_VERSION_FILE);
        if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).trim().equals(version)) {
            return;
        }
        Path tmp = directory.resolve(PLUGIN_VERSION_FILE + ".tmp");
        Files.writeString(tmp, version, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** The plugin version that delivered the bundle in {@code directory}, or null for older plugins. */
    public static String readPluginVersion(Path directory) throws IOException {
        Path file = directory.resolve(PLUGIN_VERSION_FILE);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String version = Files.readString(file, StandardCharsets.UTF_8).trim();
        return version.isEmpty() ? null : version;
    }

    public static Bundle read(Path directory) throws IOException {
        Path spec = directory.resolve(SPEC_FILE);
        if (!Files.isRegularFile(spec)) {
            return null;
        }
        return Json.GSON.fromJson(Files.readString(spec, StandardCharsets.UTF_8), Bundle.class);
    }

    /** Writes the bundle atomically enough that a reader never sees a spec without its pack. */
    public void write(Path directory, byte[] mcpack, byte[] mappings) throws IOException {
        write(directory, mcpack, mappings, null);
    }

    /** Writes the bundle atomically enough that a reader never sees a spec without its pack. */
    public void write(Path directory, byte[] mcpack, byte[] mappings, byte[] blockMappings) throws IOException {
        Files.createDirectories(directory);
        Files.write(directory.resolve(PACK_FILE), mcpack);
        Files.write(directory.resolve(MAPPINGS_FILE), mappings);
        if (blockMappings != null) {
            Files.write(directory.resolve(BLOCK_MAPPINGS_FILE), blockMappings);
        } else {
            Files.deleteIfExists(directory.resolve(BLOCK_MAPPINGS_FILE));
        }
        Path tmp = directory.resolve(SPEC_FILE + ".tmp");
        Files.writeString(tmp, Json.PRETTY.toJson(this), StandardCharsets.UTF_8);
        Files.move(tmp, directory.resolve(SPEC_FILE), StandardCopyOption.REPLACE_EXISTING);
    }

    public static byte[] zip(Path directory) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String name : FILES) {
                Path file = directory.resolve(name);
                if (Files.isRegularFile(file)) {
                    zip.putNextEntry(new ZipEntry(name));
                    zip.write(Files.readAllBytes(file));
                    zip.closeEntry();
                }
            }
        }
        return out.toByteArray();
    }

    public static void unzip(InputStream in, Path directory) throws IOException {
        Files.createDirectories(directory);
        try (ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                // Only the known flat files; never trust paths from the network.
                if (!FILES.contains(name)) {
                    continue;
                }
                Path target = directory.resolve(name + ".tmp");
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        // A stream cut off between two entries ends without an error. The spec comes last in the zip, so without it the
        // download is incomplete: keep the previous bundle whole instead of mixing new files with its spec.
        if (!Files.isRegularFile(directory.resolve(SPEC_FILE + ".tmp"))) {
            for (String name : FILES) {
                Files.deleteIfExists(directory.resolve(name + ".tmp"));
            }
            throw new IOException("Incomplete bundle download: no " + SPEC_FILE);
        }
        // Move the spec last so a half-written bundle is never picked up.
        for (String name : FILES) {
            Path tmp = directory.resolve(name + ".tmp");
            if (Files.exists(tmp)) {
                Files.move(tmp, directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Copies a bundle directory (used by folder sync). */
    public static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        for (String name : FILES) {
            Path source = from.resolve(name);
            if (Files.isRegularFile(source)) {
                Files.copy(source, to.resolve(name + ".tmp"), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        for (String name : FILES) {
            Path tmp = to.resolve(name + ".tmp");
            if (Files.exists(tmp)) {
                Files.move(tmp, to.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
