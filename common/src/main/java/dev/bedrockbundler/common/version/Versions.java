package dev.bedrockbundler.common.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compares plugin version strings such as {@code 0.2.1}, {@code 0.2.1-beta}, {@code 2.12.0-SNAPSHOT} or
 * {@code 4.0.18}: numeric parts first (missing parts count as 0), then a version without a suffix is newer than
 * the same numbers with one ({@code 0.2.1} &gt; {@code 0.2.1-beta}), as in semantic versioning.
 */
public final class Versions {

    private static final Pattern VERSION = Pattern.compile("(\\d+(?:\\.\\d+)*)(.*)");

    private Versions() {
    }

    /** A parsed version; {@code suffix} is lower case without a leading {@code -}, {@code +} or {@code .}. */
    public record Version(List<Integer> numbers, String suffix) implements Comparable<Version> {

        @Override
        public int compareTo(Version other) {
            int length = Math.max(numbers.size(), other.numbers.size());
            for (int i = 0; i < length; i++) {
                int a = i < numbers.size() ? numbers.get(i) : 0;
                int b = i < other.numbers.size() ? other.numbers.get(i) : 0;
                if (a != b) {
                    return Integer.compare(a, b);
                }
            }
            if (suffix.isEmpty() || other.suffix.isEmpty()) {
                return Boolean.compare(suffix.isEmpty(), other.suffix.isEmpty());
            }
            return suffix.compareTo(other.suffix);
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < numbers.size(); i++) {
                out.append(i == 0 ? "" : ".").append(numbers.get(i));
            }
            return suffix.isEmpty() ? out.toString() : out + "-" + suffix;
        }
    }

    /**
     * Parses the version at the start of {@code text} (a leading {@code v} is allowed), or returns null when it
     * does not start with a number.
     */
    public static Version parse(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        Matcher matcher = VERSION.matcher(trimmed);
        if (!matcher.matches()) {
            return null;
        }
        List<Integer> numbers = new ArrayList<>();
        for (String part : matcher.group(1).split("\\.")) {
            try {
                numbers.add(Integer.parseInt(part));
            } catch (NumberFormatException e) {
                return null; // absurdly long number
            }
        }
        String suffix = matcher.group(2).replaceFirst("^[-+.\\s]+", "").toLowerCase(Locale.ROOT);
        return new Version(List.copyOf(numbers), suffix);
    }

    /** True when {@code version} is at least {@code minimum}; false when either cannot be parsed. */
    public static boolean atLeast(String version, String minimum) {
        Version v = parse(version);
        Version min = parse(minimum);
        return v != null && min != null && v.compareTo(min) >= 0;
    }

    /** True when {@code candidate} is newer than {@code current}; false when either cannot be parsed. */
    public static boolean newer(String candidate, String current) {
        Version a = parse(candidate);
        Version b = parse(current);
        return a != null && b != null && a.compareTo(b) > 0;
    }

    /** True when both parse to the same version, ignoring the suffix ({@code 0.2.1} and {@code 0.2.1-beta}). */
    public static boolean sameRelease(String a, String b) {
        Version x = parse(a);
        Version y = parse(b);
        return x != null && y != null && new Version(x.numbers(), "").compareTo(new Version(y.numbers(), "")) == 0;
    }
}
