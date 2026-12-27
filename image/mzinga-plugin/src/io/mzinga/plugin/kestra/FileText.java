package io.mzinga.plugin.kestra;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The content of a file as text. */
final class FileText {
    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*\"?([^\\s;\"]+)");

    private FileText() {}

    static String read(byte[] bytes, ReadText.As as, Charset charset) throws IOException {
        if (as == ReadText.As.BASE64) {
            return Base64.getEncoder().encodeToString(bytes);
        }
        String text = new String(bytes, charset);
        // The mark that some programs put at the start.
        text = text.startsWith("\uFEFF") ? text.substring(1) : text;
        return switch (as) {
            case JSON -> json(text);
            case JSON_LINES -> {
                StringBuilder list = new StringBuilder("[");
                for (String line : text.split("\\R")) {
                    if (!line.isBlank()) {
                        list.append(list.length() == 1 ? "" : ",").append(json(line));
                    }
                }
                yield list.append("]").toString();
            }
            default -> text;
        };
    }

    private static String json(String text) throws IOException {
        try {
            var value = Rows.JSON.readTree(text);
            return value.isMissingNode() ? "null" : value.toString();
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalStateException("The file has no valid JSON: " + e.getOriginalMessage());
        }
    }

    static Charset charsetOf(String contentType) {
        Matcher matcher = CHARSET.matcher(contentType);
        try {
            return matcher.find() ? Charset.forName(matcher.group(1)) : StandardCharsets.UTF_8;
        } catch (IllegalArgumentException e) {
            return StandardCharsets.UTF_8;
        }
    }
}
