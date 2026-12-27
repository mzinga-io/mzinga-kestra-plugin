package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Calls POST /api/&lt;collection&gt;/upsert of Mzinga. Knows nothing about Kestra. */
final class UpsertClient {
    /** Mzinga accepts at most this many records per call. */
    static final int MAX_RECORDS = 500;
    /** These can succeed later; every other 4xx answer is final. */
    private static final Set<Integer> TEMPORARY = Set.of(408, 409, 425, 429);
    private static final Pattern COLLECTION = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,120}");
    private static final ObjectMapper JSON = new ObjectMapper();

    record Request(String url, String collection, String apiKey, String records,
                   String idempotencyKey, String correlationId, Integer hops, Duration timeout) {}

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
        URI uri = URI.create(r.url().replaceAll("/+$", "") + "/api/" + r.collection() + "/upsert");
        List<JsonNode> records = records(r.records());
        Result result = new Result();
        // Redirects are not followed: they would carry the key to another server.
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).build()) {
            for (int from = 0; from < records.size() && result.error == null; from += MAX_RECORDS) {
                call(http, uri, r, records.subList(from, Math.min(from + MAX_RECORDS, records.size())), from, result);
            }
        }
        return result;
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

    static void addContext(HttpRequest.Builder request, String idempotencyKey, String correlationId, Integer hops) {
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
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(r.timeout())
            .header("Content-Type", "application/json")
            .header("Authorization", "api-clients API-Key " + r.apiKey())
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        addContext(request, r.idempotencyKey() == null || from == 0 ? r.idempotencyKey() : r.idempotencyKey() + ":" + from,
            r.correlationId(), r.hops());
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
