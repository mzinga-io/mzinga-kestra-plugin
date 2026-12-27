package io.mzinga.plugin.kestra;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The name of a file that an API sends. */
final class Answers {
    private static final Pattern ENCODED = Pattern.compile("(?i)filename\\*\\s*=\\s*UTF-8'[^']*'([^;]+)");
    private static final Pattern QUOTED = Pattern.compile("(?i)filename\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern PLAIN = Pattern.compile("(?i)filename\\s*=\\s*([^;\"]+)");

    private Answers() {}

    static String fileName(String disposition, String path) {
        Matcher matcher = ENCODED.matcher(disposition);
        if (matcher.find()) {
            try {
                return FileNames.safe(URLDecoder.decode(matcher.group(1).trim().replace("+", "%2B"), StandardCharsets.UTF_8), "file");
            } catch (IllegalArgumentException e) {
                // The other form, below.
            }
        }
        matcher = QUOTED.matcher(disposition);
        if (matcher.find()) {
            // Browsers and servers send UTF-8, Java reads headers as Latin-1.
            return FileNames.safe(utf8(matcher.group(1).replaceAll("\\\\(.)", "$1")), "file");
        }
        matcher = PLAIN.matcher(disposition);
        return FileNames.safe(matcher.find() ? utf8(matcher.group(1).trim()) : path, "file");
    }

    private static String utf8(String value) {
        String decoded = new String(value.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        return decoded.contains("\uFFFD") || !StandardCharsets.ISO_8859_1.newEncoder().canEncode(value) ? value : decoded;
    }
}
