package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Calls POST /api/&lt;collection&gt;/upsert, or /change, of Mzinga. Knows nothing about Kestra. */
final class UpsertClient {
    /** Mzinga accepts at most this many records per call. */
    static final int MAX_RECORDS = 500;
    /** These can succeed later; every other 4xx answer is final. */
    private static final Set<Integer> TEMPORARY = Set.of(408, 409, 425, 429);
    private static final Pattern COLLECTION = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,120}");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The same letters that Mzinga accepts; anything else would be dropped there without a word. */
    private static final Pattern ORIGIN = Pattern.compile("[A-Za-z0-9._:/@-]{1,128}");

    /** Where a write comes from: Mzinga uses it to stop loops. */
    record Source(String origin, String correlationId, Integer hops) {}

    /** @param saveAs null: by external ID. Otherwise by Mzinga ID, saved as keep, draft or publish. */
    record Request(String url, String collection, String apiKey, String records, String locale, String saveAs,
                   String idempotencyKey, Source source, Duration timeout) {}

    /** What Mzinga did. {@code error} is set when it refused the records for good. */
    static final class Result {
        int created;
        int updated;
        int deleted;
        int notFound;
        int failed;
        /** Calls that Mzinga had already handled with the same idempotency key. */
        int repeated;
        String error;
    }

    private UpsertClient() {}

    static Result send(Request r) throws IOException, InterruptedException {
        checkCollection(r.collection());
        checkIdempotencyKey(r.idempotencyKey());
        URI uri = URI.create(r.url().replaceAll("/+$", "") + "/api/" + r.collection()
            + (r.saveAs() == null ? "/upsert" : "/change")
            + (r.locale() == null || r.locale().isBlank() ? "" : "?locale=" + URLEncoder.encode(r.locale(), StandardCharsets.UTF_8)));
        List<JsonNode> records = records(r.records());
        Result result = new Result();
        try (HttpClient http = client()) {
            for (int from = 0; from < records.size() && result.error == null; from += MAX_RECORDS) {
                call(http, uri, r, records.subList(from, Math.min(from + MAX_RECORDS, records.size())), from, result);
            }
        }
        return result;
    }

    /** Redirects are not followed: they would carry the key to another server. */
    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** {@code error} is set, and {@code body} not, when Mzinga refused for good. */
    record Answer(String body, String error) {}

    /** One call to an endpoint of a collection. */
    static Answer post(String url, String collection, String path, String apiKey, String body, Source source,
                       Duration timeout) throws IOException, InterruptedException {
        checkCollection(collection);
        HttpRequest.Builder request = HttpRequest
            .newBuilder(URI.create(url.replaceAll("/+$", "") + "/api/" + collection + "/" + path)).timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Authorization", "api-clients API-Key " + apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        addContext(request, null, source);
        try (HttpClient http = client()) {
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status == 200) {
                return new Answer(new String(response.body(), StandardCharsets.UTF_8), null);
            }
            if (isFinal(status)) {
                return new Answer(null, "Mzinga refused: " + message(status, response.body()));
            }
            throw new IOException("Mzinga can't do it now: " + message(status, response.body()));
        }
    }

    static void checkCollection(String collection) {
        if (!COLLECTION.matcher(collection).matches()) {
            throw new IllegalArgumentException("Not a collection name: " + collection);
        }
    }

    static void checkIdempotencyKey(String key) {
        if (key != null && !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("idempotencyKey: use 1 to 120 letters, digits and . _ : -");
        }
    }

    /** A later attempt can't succeed. */
    static boolean isFinal(int status) {
        return status >= 400 && status < 500 && !TEMPORARY.contains(status);
    }

    static void addContext(HttpRequest.Builder request, String idempotencyKey, Source source) {
        String origin = source.origin();
        if (origin != null && !origin.isBlank()) {
            if (!ORIGIN.matcher(origin).matches()) {
                throw new IllegalArgumentException("origin: use 1 to 128 letters, digits and . _ : / @ -");
            }
            request.header("X-Mzinga-Origin", origin);
        }
        String correlationId = source.correlationId();
        Integer hops = source.hops();
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        if (correlationId != null && !correlationId.isBlank()) {
            request.header("X-Correlation-Id", correlationId);
        }
        if (hops != null) {
            request.header("X-Mzinga-Hops", String.valueOf(hops + 1));
        }
    }

    private static List<JsonNode> records(String json) throws IOException {
        JsonNode root = json == null || json.isBlank() ? null : JSON.readTree(json);
        List<JsonNode> records = new ArrayList<>();
        if (root != null && root.isArray()) {
            root.forEach(records::add);
        } else if (root != null && !root.isNull()) {
            records.add(root);
        }
        for (JsonNode record : records) {
            if (!record.isObject()) {
                throw new IllegalArgumentException("records: an object or a list of objects is needed");
            }
        }
        return records;
    }

    private static void call(HttpClient http, URI uri, Request r, List<JsonNode> records, int from, Result result)
        throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode docs = body.putArray("docs");
        records.forEach(docs::add);
        if (r.saveAs() != null) {
            body.put("saveAs", r.saveAs());
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(r.timeout())
            .header("Content-Type", "application/json")
            .header("Authorization", "api-clients API-Key " + r.apiKey())
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        addContext(request, r.idempotencyKey() == null || from == 0 ? r.idempotencyKey() : r.idempotencyKey() + ":" + from,
            r.source());
        HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        int status = response.statusCode();
        if (status == 200) {
            count(JSON.readTree(response.body()), from, result);
        } else if (status == 422 && r.idempotencyKey() != null) {
            // The event was already written, by an earlier version of the pipeline.
            result.repeated++;
        } else if (isFinal(status)) {
            result.error = "Mzinga refused the records: " + message(status, response.body());
        } else {
            throw new IOException("Mzinga can't take the records now: " + message(status, response.body()));
        }
    }

    private static void count(JsonNode answer, int from, Result result) {
        result.created += answer.path("created").asInt();
        result.updated += answer.path("updated").asInt();
        result.deleted += answer.path("deleted").asInt();
        result.notFound += answer.path("notFound").asInt();
        int failed = answer.path("failed").asInt();
        result.failed += failed;
        if (failed > 0) {
            List<String> errors = new ArrayList<>();
            for (JsonNode item : answer.path("results")) {
                if ("failed".equals(item.path("status").asText()) && errors.size() < 5) {
                    errors.add("record " + (from + item.path("index").asInt()) + ": " + item.path("error").asText());
                }
            }
            result.error = "Mzinga refused " + failed + " records: " + shorten(String.join("; ", errors));
        }
    }

    static String message(int status, byte[] body) {
        String text = new String(body, StandardCharsets.UTF_8);
        try {
            JsonNode message = JSON.readTree(text).path("errors").path(0).path("message");
            text = message.isTextual() ? message.asText() : text;
        } catch (IOException notJson) {
            // The text as it is.
        }
        return "HTTP " + status + " " + shorten(text);
    }

    static String shorten(String text) {
        return text.length() > 1000 ? text.substring(0, 1000) + "..." : text;
    }
}
