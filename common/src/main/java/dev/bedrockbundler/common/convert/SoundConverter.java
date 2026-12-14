package dev.bedrockbundler.common.convert;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.bedrockbundler.common.java.JavaPack;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Converts custom sound events ({@code assets/<namespace>/sounds.json} and their {@code .ogg} files) into Bedrock's
 * {@code sounds/sound_definitions.json}.
 *
 * <p>Geyser plays a Java sound it has no mapping for by its identifier as Adventure's {@code asMinimalString()}:
 * {@code nexo:boom} stays {@code nexo:boom}, so that is the Bedrock definition name. Events in the {@code minecraft}
 * namespace replace vanilla sounds, which Geyser maps to Bedrock's own sound names; they are left alone.
 */
final class SoundConverter {

    static final String DEFINITIONS = "sounds/sound_definitions.json";
    /** Bedrock sound files referenced by path, so a long one cannot be renamed later by {@code BedrockPack}. */
    static final int MAX_PATH = 80;
    /** Nesting limit for {@code "type": "event"} references, which may form cycles in broken packs. */
    private static final int MAX_EVENT_DEPTH = 8;

    private final ConversionContext ctx;
    private final JavaPack pack;
    /** Java sound file → Bedrock sound path (without extension), so a file shared by events is copied once. */
    private final Map<String, String> copied = new HashMap<>();

    SoundConverter(ConversionContext ctx) {
        this.ctx = ctx;
        this.pack = ctx.javaPack();
    }

    /** @return the number of sound events written */
    int convert() {
        Map<String, JsonObject> events = events();
        if (events.isEmpty()) {
            return 0;
        }
        JsonObject definitions = new JsonObject();
        for (Map.Entry<String, JsonObject> event : events.entrySet()) {
            JsonArray sounds = new JsonArray();
            try {
                collect(event.getKey(), events, sounds, 0);
            } catch (RuntimeException e) {
                ctx.log().warn("Sound event " + event.getKey() + " is malformed (" + e.getMessage() + "); skipped");
                continue;
            }
            if (sounds.isEmpty()) {
                ctx.log().warn("Sound event " + event.getKey() + " has no playable sound files; skipped");
                continue;
            }
            JsonObject definition = new JsonObject();
            definition.addProperty("category", "neutral");
            int attenuation = attenuation(event.getValue());
            if (attenuation > 0) {
                definition.addProperty("max_distance", attenuation);
            }
            definition.add("sounds", sounds);
            definitions.add(event.getKey(), definition);
        }
        if (definitions.isEmpty()) {
            return 0;
        }
        JsonObject root = new JsonObject();
        root.addProperty("format_version", "1.14.0");
        root.add("sound_definitions", definitions);
        ctx.bedrockPack().json(DEFINITIONS, root);
        return definitions.size();
    }

    /** Every custom sound event by full identifier ({@code namespace:event}), sorted for stable output. */
    private Map<String, JsonObject> events() {
        Map<String, JsonObject> events = new TreeMap<>();
        int vanilla = 0;
        for (String path : pack.paths()) {
            String[] parts = path.split("/");
            if (parts.length != 3 || !parts[0].equals("assets") || !parts[2].equals("sounds.json")) {
                continue;
            }
            JsonObject json = pack.json(path);
            if (json == null) {
                ctx.log().warn("Could not read " + path + "; its sounds are skipped");
                continue;
            }
            String namespace = parts[1];
            for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                if (!entry.getValue().isJsonObject()) {
                    continue;
                }
                if (namespace.equals("minecraft")) {
                    vanilla++;
                } else {
                    events.put(namespace + ":" + entry.getKey(), entry.getValue().getAsJsonObject());
                }
            }
        }
        if (vanilla > 0) {
            ctx.log().warn(vanilla + " sound event(s) in the minecraft namespace replace vanilla sounds; not converted "
                    + "(Geyser plays Bedrock's own sound for them)");
        }
        return events;
    }

    /** Adds the Bedrock sound entries of {@code eventId}, following {@code "type": "event"} references. */
    private void collect(String eventId, Map<String, JsonObject> events, JsonArray out, int depth) {
        JsonObject event = events.get(eventId);
        if (event == null || depth > MAX_EVENT_DEPTH || !event.has("sounds") || !event.get("sounds").isJsonArray()) {
            return;
        }
        for (JsonElement element : event.getAsJsonArray("sounds")) {
            String name;
            JsonObject options;
            if (element.isJsonPrimitive()) {
                name = element.getAsString();
                options = new JsonObject();
            } else if (element.isJsonObject() && element.getAsJsonObject().has("name")) {
                options = element.getAsJsonObject();
                name = options.get("name").getAsString();
            } else {
                continue;
            }
            if ("event".equals(string(options, "type"))) {
                collect(id(name), events, out, depth + 1);
                continue;
            }
            String bedrockPath = soundFile(name, eventId);
            if (bedrockPath == null) {
                continue;
            }
            JsonObject sound = new JsonObject();
            sound.addProperty("name", bedrockPath);
            copyNumber(options, sound, "volume", 1);
            copyNumber(options, sound, "pitch", 1);
            copyNumber(options, sound, "weight", 1);
            if (options.has("stream") && options.get("stream").getAsBoolean()) {
                sound.addProperty("stream", true);
            }
            out.add(sound);
        }
    }

    /** Copies the {@code .ogg} of a Java sound name into the pack; returns its Bedrock path, or null if missing. */
    private String soundFile(String name, String eventId) {
        String id = id(name);
        int colon = id.indexOf(':');
        String javaFile = "assets/" + id.substring(0, colon) + "/sounds/" + id.substring(colon + 1) + ".ogg";
        String known = copied.get(javaFile);
        if (known != null) {
            return known;
        }
        byte[] bytes = pack.bytes(javaFile);
        if (bytes == null) {
            ctx.log().warn("Sound " + name + " of event " + eventId + " is missing (" + javaFile + ")");
            return null;
        }
        String bedrockPath = bedrockPath(id);
        ctx.bedrockPack().file(bedrockPath + ".ogg", bytes);
        copied.put(javaFile, bedrockPath);
        return bedrockPath;
    }

    /** {@code sounds/<namespace>/<path>}, or a hashed name when the file path would be too long for Bedrock. */
    static String bedrockPath(String id) {
        int colon = id.indexOf(':');
        String path = "sounds/" + id.substring(0, colon) + "/" + id.substring(colon + 1);
        if ((path + ".ogg").length() < MAX_PATH) {
            return path;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(id.getBytes(StandardCharsets.UTF_8));
            return "sounds/" + ConversionContext.NAMESPACE + "/" + HexFormat.of().formatHex(digest, 0, 10);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A Java resource location with its namespace ({@code minecraft} when none is given). */
    static String id(String name) {
        return name.indexOf(':') < 0 ? "minecraft:" + name : name;
    }

    /** Java's attenuation distance in blocks, the largest of the event's sounds; 0 when none sets it. */
    private static int attenuation(JsonObject event) {
        int max = 0;
        if (event.has("sounds") && event.get("sounds").isJsonArray()) {
            for (JsonElement element : event.getAsJsonArray("sounds")) {
                if (element.isJsonObject() && element.getAsJsonObject().has("attenuation_distance")) {
                    max = Math.max(max, element.getAsJsonObject().get("attenuation_distance").getAsInt());
                }
            }
        }
        return max;
    }

    private static void copyNumber(JsonObject from, JsonObject to, String key, double fallback) {
        if (from.has(key) && from.get(key).isJsonPrimitive()) {
            double value = from.get(key).getAsDouble();
            if (value != fallback) {
                to.addProperty(key, value);
            }
        }
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : null;
    }
}
