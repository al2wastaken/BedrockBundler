package dev.bedrockbundler.common.version;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;

/** Finds a newer BedrockBundler release in Modrinth's version list ({@code GET /v2/project/{slug}/version}). */
public final class UpdateCheck {

    public static final String PROJECT = "bedrockbundler";
    public static final String VERSIONS_URL = "https://api.modrinth.com/v2/project/" + PROJECT + "/version";
    public static final String PAGE_URL = "https://modrinth.com/plugin/" + PROJECT;

    /** A release newer than the running one. */
    public record Update(String version, String type, String url) {
    }

    private UpdateCheck() {
    }

    /** Modrinth asks API clients for a User-Agent that names the project. */
    public static String userAgent(String currentVersion) {
        return "al2wastaken/BedrockBundler/" + currentVersion + " (github.com/al2wastaken/BedrockBundler)";
    }

    /**
     * The newest listed version in {@code json} that is newer than {@code currentVersion} and made for
     * {@code loader} (e.g. {@code paper}), or null. Alpha versions are skipped unless the running version is an alpha.
     *
     * @throws RuntimeException when the JSON is not a Modrinth version list
     */
    public static Update newest(String json, String currentVersion, String loader) {
        JsonArray versions = JsonParser.parseString(json).getAsJsonArray();
        boolean alphaOk = currentVersion.toLowerCase(Locale.ROOT).contains("alpha");
        Update best = null;
        Versions.Version bestVersion = Versions.parse(currentVersion);
        if (bestVersion == null) {
            return null;
        }
        for (JsonElement element : versions) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject version = element.getAsJsonObject();
            String number = string(version, "version_number");
            String type = string(version, "version_type");
            String status = string(version, "status");
            if (number == null || (status != null && !status.equals("listed"))
                    || ("alpha".equals(type) && !alphaOk) || !hasLoader(version, loader)) {
                continue;
            }
            Versions.Version parsed = Versions.parse(number);
            if (parsed != null && parsed.compareTo(bestVersion) > 0) {
                bestVersion = parsed;
                best = new Update(number, type == null ? "release" : type, PAGE_URL + "/version/" + number);
            }
        }
        return best;
    }

    private static boolean hasLoader(JsonObject version, String loader) {
        if (loader == null || !version.has("loaders") || !version.get("loaders").isJsonArray()) {
            return true;
        }
        for (JsonElement element : version.getAsJsonArray("loaders")) {
            if (element.isJsonPrimitive() && loader.equalsIgnoreCase(element.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : null;
    }
}
