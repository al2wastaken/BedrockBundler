package dev.bedrockbundler.common.convert;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.bedrockbundler.common.Json;
import dev.bedrockbundler.common.input.ConversionInput;
import dev.bedrockbundler.common.java.JavaPack;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SoundConverterTest {

    private static final byte[] OGG = {'O', 'g', 'g', 'S', 1, 2, 3};

    private record Output(Map<String, byte[]> mcpack, List<String> warnings) {
        JsonObject definitions() {
            byte[] bytes = mcpack.get(SoundConverter.DEFINITIONS);
            return bytes == null ? null : Json.parse(bytes).getAsJsonObject().getAsJsonObject("sound_definitions");
        }
    }

    private static Output convert(Map<String, byte[]> pack) throws IOException {
        Converter.Result result = Converter.convert(new ConversionInput(pack, List.of(), List.of()),
                ConversionContext.Options.DEFAULT, "Test");
        return new Output(JavaPack.readZip(new ByteArrayInputStream(result.mcpack())), result.warnings());
    }

    private static void put(Map<String, byte[]> pack, String path, String text) {
        pack.put(path, text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void customEventsBecomeBedrockDefinitionsNamedLikeGeyserPlaysThem() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/nexo/sounds.json", """
                {
                  "furniture.chair.sit": {"sounds": ["nexo:furniture/chair_sit"], "subtitle": "x"},
                  "boom": {"sounds": [
                    {"name": "nexo:weapons/boom_1", "volume": 0.5, "pitch": 1.2, "weight": 3, "attenuation_distance": 32},
                    {"name": "nexo:weapons/boom_2", "stream": true}
                  ]}
                }
                """);
        pack.put("assets/nexo/sounds/furniture/chair_sit.ogg", OGG);
        pack.put("assets/nexo/sounds/weapons/boom_1.ogg", OGG);
        pack.put("assets/nexo/sounds/weapons/boom_2.ogg", OGG);

        Output out = convert(pack);
        JsonObject definitions = out.definitions();
        assertNotNull(definitions);
        // Geyser sends Key.asMinimalString(): the namespace stays for non-minecraft sounds.
        assertEquals(java.util.Set.of("nexo:furniture.chair.sit", "nexo:boom"), definitions.keySet());

        JsonObject sit = definitions.getAsJsonObject("nexo:furniture.chair.sit");
        assertEquals("neutral", sit.get("category").getAsString());
        assertFalse(sit.has("max_distance"));
        assertEquals("sounds/nexo/furniture/chair_sit",
                sit.getAsJsonArray("sounds").get(0).getAsJsonObject().get("name").getAsString());
        assertArrayEquals(OGG, out.mcpack().get("sounds/nexo/furniture/chair_sit.ogg"));

        JsonObject boom = definitions.getAsJsonObject("nexo:boom");
        assertEquals(32, boom.get("max_distance").getAsInt());
        JsonArray sounds = boom.getAsJsonArray("sounds");
        JsonObject first = sounds.get(0).getAsJsonObject();
        assertEquals(0.5, first.get("volume").getAsDouble());
        assertEquals(1.2, first.get("pitch").getAsDouble(), 1e-9);
        assertEquals(3, first.get("weight").getAsInt());
        JsonObject second = sounds.get(1).getAsJsonObject();
        assertTrue(second.get("stream").getAsBoolean());
        assertFalse(second.has("volume"), "defaults are left out");
        assertTrue(out.warnings().isEmpty(), out.warnings().toString());
    }

    @Test
    void eventReferencesAreFollowed() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/shop/sounds.json", """
                {
                  "base": {"sounds": ["shop:coin"]},
                  "alias": {"sounds": [{"name": "shop:base", "type": "event"}]},
                  "loop_a": {"sounds": [{"name": "shop:loop_b", "type": "event"}]},
                  "loop_b": {"sounds": [{"name": "shop:loop_a", "type": "event"}]}
                }
                """);
        pack.put("assets/shop/sounds/coin.ogg", OGG);

        Output out = convert(pack);
        JsonObject definitions = out.definitions();
        assertEquals("sounds/shop/coin", definitions.getAsJsonObject("shop:alias").getAsJsonArray("sounds")
                .get(0).getAsJsonObject().get("name").getAsString());
        assertFalse(definitions.has("shop:loop_a"), "a reference cycle ends without sounds");
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("shop:loop_a")));
    }

    @Test
    void soundFilesWithoutNamespaceComeFromMinecraft() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/shop/sounds.json", "{\"bell\": {\"sounds\": [\"custom/bell\"]}}");
        pack.put("assets/minecraft/sounds/custom/bell.ogg", OGG);

        JsonObject bell = convert(pack).definitions().getAsJsonObject("shop:bell");
        assertEquals("sounds/minecraft/custom/bell", bell.getAsJsonArray("sounds").get(0).getAsJsonObject()
                .get("name").getAsString());
    }

    @Test
    void vanillaReplacementsAreLeftToGeyser() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/minecraft/sounds.json", "{\"block.note_block.bell\": {\"sounds\": [\"custom/bell\"]}}");
        pack.put("assets/minecraft/sounds/custom/bell.ogg", OGG);

        Output out = convert(pack);
        assertNull(out.definitions());
        assertFalse(out.mcpack().containsKey("sounds/minecraft/custom/bell.ogg"));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("minecraft namespace")));
    }

    @Test
    void missingFilesAreReportedAndSkipped() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/shop/sounds.json", "{\"gone\": {\"sounds\": [\"shop:nowhere\"]}, \"ok\": {\"sounds\": [\"shop:here\"]}}");
        pack.put("assets/shop/sounds/here.ogg", OGG);

        Output out = convert(pack);
        assertEquals(java.util.Set.of("shop:ok"), out.definitions().keySet());
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("shop:nowhere") && w.contains("assets/shop/sounds/nowhere.ogg")));
    }

    @Test
    void aFileSharedByEventsIsCopiedOnce() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/shop/sounds.json", "{\"a\": {\"sounds\": [\"shop:coin\"]}, \"b\": {\"sounds\": [\"shop:coin\"]}}");
        pack.put("assets/shop/sounds/coin.ogg", OGG);

        Output out = convert(pack);
        assertEquals(1, out.mcpack().keySet().stream().filter(p -> p.endsWith(".ogg")).count());
        assertEquals(2, out.definitions().size());
    }

    @Test
    void longPathsAreShortenedBecauseBedrockSkipsThem() {
        String shortId = "shop:coin";
        assertEquals("sounds/shop/coin", SoundConverter.bedrockPath(shortId));
        String longId = "itemsadder_additions:" + "very_long_folder_name/".repeat(4) + "sound";
        String path = SoundConverter.bedrockPath(longId);
        assertTrue((path + ".ogg").length() < SoundConverter.MAX_PATH, path);
        assertTrue(path.startsWith("sounds/bedrockbundler/"));
        assertEquals(path, SoundConverter.bedrockPath(longId), "stable between runs");
    }

    @Test
    void aMalformedEventDoesNotDropTheOthers() throws IOException {
        Map<String, byte[]> pack = new HashMap<>();
        put(pack, "assets/shop/sounds.json", """
                {
                  "broken": {"sounds": [{"name": {"not": "a string"}}]},
                  "fine": {"sounds": ["shop:coin"]}
                }
                """);
        pack.put("assets/shop/sounds/coin.ogg", OGG);

        Output out = convert(pack);
        assertEquals(java.util.Set.of("shop:fine"), out.definitions().keySet());
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("shop:broken") && w.contains("malformed")));
    }

    @Test
    void packsWithoutSoundsGetNoDefinitionsFile() throws IOException {
        assertNull(convert(new HashMap<>()).definitions());
    }
}
