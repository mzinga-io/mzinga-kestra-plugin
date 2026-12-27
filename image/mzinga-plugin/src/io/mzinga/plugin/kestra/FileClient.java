package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** Reads and saves the files of Mzinga's collections. Knows nothing about Kestra. */
final class FileClient implements AutoCloseable {
    private static final int MAX_ANSWER = 5_000_000;

    /** What Mzinga did. {@code error} is set when it refused for good. */
    record Result(JsonNode document, String name, String type, long size, String error) {
        static Result refused(String error) {
            return new Result(null, null, null, 0, error);
        }
    }

    private final String url;
    private final String apiKey;
    private final Duration timeout;
    // Redirects are followed by hand: they must not carry the key to another server.
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();

    FileClient(String url, String apiKey, Duration timeout) {
        this.url = url.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.timeout = timeout;
    }

    @Override
    public void close() {
        http.close();
    }

    /** Writes the file of a document to {@code target}. */
    Result read(String collection, String id, Path target, long maxSize) throws IOException, InterruptedException {
        UpsertClient.checkCollection(collection);
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Not the ID of a document: " + UpsertClient.shorten(String.valueOf(id)));
        }
        JsonNode document;
        HttpResponse<InputStream> answer = get(url + "/api/" + collection + "/" + id + "?depth=0", true);
        try (InputStream body = answer.body()) {
            byte[] bytes = body.readNBytes(MAX_ANSWER);
            if (answer.statusCode() != 200) {
                return refusedOrLater("Mzinga refused the document: ", answer.statusCode(), bytes);
            }
            document = Rows.JSON.readTree(bytes);
        }
        String name = document.path("filename").asText("");
        // The public address of Mzinga, or only the path; Kestra calls Mzinga at another address.
        String address = document.path("url").asText("").replaceFirst("^https?://[^/]+", "");
        if (name.isEmpty() || !address.startsWith("/") || address.contains("/../")) {
            return Result.refused("The document " + id + " of " + collection + " has no file.");
        }
        answer = get(url + address.substring(0, address.lastIndexOf('/') + 1) + encoded(name), true);
        if (answer.statusCode() >= 301 && answer.statusCode() <= 308) {
            // A signed address of the cloud storage.
            String location = answer.headers().firstValue("location").orElse("");
            answer.body().close();
            if (!location.matches("https?://.+")) {
                return Result.refused("Mzinga sent the file to an address that can't be used.");
            }
            answer = get(location, false);
        }
        try (InputStream body = answer.body()) {
            if (answer.statusCode() != 200) {
                return refusedOrLater("The file can't be read: ", answer.statusCode(), body.readNBytes(MAX_ANSWER));
            }
            try (OutputStream out = Files.newOutputStream(target)) {
                long size = Streams.copy(body, out, maxSize, "The file " + name);
                return new Result(document, name, document.path("mimeType").asText(FileNames.typeOf(name)), size, null);
            }
        }
    }

    /** @param form a file for the request, deleted by the caller */
    Result save(String collection, String id, String data, String name, String type, InputStream content, Path form,
                String idempotencyKey, String correlationId, Integer hops) throws IOException, InterruptedException {
        UpsertClient.checkCollection(collection);
        UpsertClient.checkIdempotencyKey(idempotencyKey);
        JsonNode fields = data == null || data.isBlank() ? Rows.JSON.createObjectNode() : Rows.JSON.readTree(data);
        if (!fields.isObject()) {
            throw new IllegalArgumentException("The fields of the document must be an object.");
        }
        ObjectNode payload = Rows.JSON.createObjectNode();
        payload.set("data", fields);
        payload.put("filename", name);
        if (id != null && !id.isBlank()) {
            payload.put("id", id);
        }
        String formType;
        try (OutputStream out = Files.newOutputStream(form)) {
            Multipart multipart = new Multipart(out);
            formType = multipart.contentType();
            multipart.field("_payload", payload.toString());
            multipart.file("file", name, type, content);
            multipart.end();
        }
        HttpRequest.Builder request = request(url + "/api/" + collection + "/save-file", true)
            .header("Content-Type", formType).POST(HttpRequest.BodyPublishers.ofFile(form));
        UpsertClient.addContext(request, idempotencyKey, correlationId, hops);
        HttpResponse<InputStream> answer = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = answer.body()) {
            byte[] bytes = body.readNBytes(MAX_ANSWER);
            return answer.statusCode() == 200 ? new Result(Rows.JSON.readTree(bytes), name, type, 0, null)
                : refusedOrLater("Mzinga refused the file: ", answer.statusCode(), bytes);
        }
    }

    private HttpRequest.Builder request(String address, boolean withKey) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address)).timeout(timeout);
        return withKey ? request.header("Authorization", "api-clients API-Key " + apiKey) : request;
    }

    private HttpResponse<InputStream> get(String address, boolean withKey) throws IOException, InterruptedException {
        try {
            return http.send(request(address, withKey).build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IllegalArgumentException e) {
            // Its message has the address, and a signed one is a secret.
            throw new IllegalStateException("The address of the file isn't valid.");
        }
    }

    private static Result refusedOrLater(String what, int status, byte[] body) throws IOException {
        String message = what + UpsertClient.message(status, body);
        if (UpsertClient.isFinal(status)) {
            return Result.refused(message);
        }
        throw new IOException(message);
    }

    /** As JavaScript's encodeURI does it: Mzinga compares the name after decodeURI. */
    static String encoded(String name) {
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        for (String c : new String[] {";", ",", ":", "@", "&", "=", "+", "$", "!", "~", "'", "(", ")"}) {
            encoded = encoded.replace(URLEncoder.encode(c, StandardCharsets.UTF_8), c);
        }
        return encoded;
    }
}
