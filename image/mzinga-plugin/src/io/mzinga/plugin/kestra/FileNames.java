package io.mzinga.plugin.kestra;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Names and types of files that come from other systems. */
final class FileNames {
    static final String UNKNOWN_TYPE = "application/octet-stream";
    private static final int MAX_LENGTH = 200;
    private static final Map<String, String> TYPES = Map.ofEntries(
        Map.entry("csv", "text/csv"), Map.entry("txt", "text/plain"), Map.entry("md", "text/markdown"),
        Map.entry("html", "text/html"), Map.entry("json", "application/json"), Map.entry("xml", "application/xml"),
        Map.entry("pdf", "application/pdf"), Map.entry("zip", "application/zip"),
        Map.entry("parquet", "application/vnd.apache.parquet"),
        Map.entry("xls", "application/vnd.ms-excel"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        Map.entry("doc", "application/msword"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("ppt", "application/vnd.ms-powerpoint"),
        Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
        Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
        Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("svg", "image/svg+xml"),
        Map.entry("mp4", "video/mp4"), Map.entry("mp3", "audio/mpeg"));

    private FileNames() {}

    static String typeOf(String name) {
        return TYPES.getOrDefault(extension(name), UNKNOWN_TYPE);
    }

    /** In lower case, without the dot; empty when there is none. */
    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return extension.matches("[a-z0-9]{1,10}") ? extension : "";
    }

    /** A name without folders, line breaks or characters that a file system refuses. */
    static String safe(String name, String otherwise) {
        String last = name == null ? "" : name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        last = last.replaceAll("[\\p{Cc}:*?\"<>|]", "_").trim();
        if (last.isEmpty() || last.matches("\\.+")) {
            return otherwise;
        }
        if (last.length() <= MAX_LENGTH) {
            return last;
        }
        String extension = extension(last);
        return last.substring(0, MAX_LENGTH - extension.length() - 1) + (extension.isEmpty() ? "" : "." + extension);
    }

    /** "a.txt", then "a (2).txt": two files of an archive can't have the same name. */
    static String unique(String name, Set<String> taken) {
        int dot = name.lastIndexOf('.') > name.lastIndexOf('/') + 1 ? name.lastIndexOf('.') : name.length();
        String result = name;
        for (int i = 2; !taken.add(result.toLowerCase(Locale.ROOT)); i++) {
            result = name.substring(0, dot) + " (" + i + ")" + name.substring(dot);
        }
        return result;
    }

    static Set<String> none() {
        return new HashSet<>();
    }
}
