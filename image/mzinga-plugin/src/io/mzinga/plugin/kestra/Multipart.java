package io.mzinga.plugin.kestra;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Writes a form with files. Kestra's own replaces every letter outside of Latin-1 with "?". */
final class Multipart {
    private final OutputStream out;
    private final String boundary = "mzinga-" + UUID.randomUUID();

    Multipart(OutputStream out) {
        this.out = out;
    }

    String contentType() {
        return "multipart/form-data; boundary=" + boundary;
    }

    void field(String name, String value) throws IOException {
        text("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + quoted(name) + "\"\r\n\r\n" + value + "\r\n");
    }

    void file(String name, String fileName, String type, InputStream content) throws IOException {
        text("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + quoted(name) + "\"; filename=\""
            + quoted(fileName) + "\"\r\nContent-Type: " + type.replaceAll("[\\p{Cc}]", "") + "\r\n\r\n");
        content.transferTo(out);
        text("\r\n");
    }

    void end() throws IOException {
        text("--" + boundary + "--\r\n");
    }

    private void text(String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
    }

    /** As browsers do it. */
    private static String quoted(String value) {
        return value.replace("\r", "%0D").replace("\n", "%0A").replace("\"", "%22");
    }
}
