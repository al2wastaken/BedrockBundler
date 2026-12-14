package dev.bedrockbundler.common.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Minimum versions of the plugins BedrockBundler works with, as listed in the README. */
public final class Requirements {

    /**
     * @param plugin  plugin name as the server reports it
     * @param minimum oldest supported version
     * @param tested  newest major.minor line tested, or null; newer lines get a softer notice
     */
    public record Requirement(String plugin, String minimum, String tested) {
    }

    public static final List<Requirement> PLUGINS = List.of(
            new Requirement("Nexo", "1.29", null),
            new Requirement("ItemsAdder", "4.0.0", "4.0"),
            new Requirement("Geyser-Spigot", "2.11.0", null));

    private Requirements() {
    }

    /**
     * Messages for installed plugins older than supported or newer than tested. Plugins that are not installed, and
     * versions that cannot be parsed, give no message.
     *
     * @param installed plugin name to version string, for installed plugins
     */
    public static List<String> check(Map<String, String> installed) {
        List<String> messages = new ArrayList<>();
        for (Requirement requirement : PLUGINS) {
            String version = installed.get(requirement.plugin());
            Versions.Version parsed = Versions.parse(version);
            if (parsed == null) {
                continue;
            }
            if (!Versions.atLeast(version, requirement.minimum())) {
                messages.add(requirement.plugin() + " " + version + " is older than supported (" + requirement.minimum()
                        + " or newer). Update it, or some content may not convert or show on Bedrock.");
            } else if (requirement.tested() != null && newerLine(parsed, requirement.tested())) {
                messages.add(requirement.plugin() + " " + version + " is newer than the tested " + requirement.tested()
                        + ".x. It may work; report problems on GitHub.");
            }
        }
        return messages;
    }

    /** True when {@code version}'s major.minor (with as many parts as {@code line}) is above {@code line}. */
    private static boolean newerLine(Versions.Version version, String line) {
        Versions.Version tested = Versions.parse(line);
        int parts = tested.numbers().size();
        List<Integer> head = version.numbers().subList(0, Math.min(parts, version.numbers().size()));
        return new Versions.Version(head, "").compareTo(tested) > 0;
    }
}
