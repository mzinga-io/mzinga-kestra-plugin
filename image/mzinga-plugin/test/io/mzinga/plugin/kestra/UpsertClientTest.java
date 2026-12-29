package io.mzinga.plugin.kestra;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Runs during the image build against a small HTTP server, without a test framework. */
public final class UpsertClientTest {
    record Call(String path, String auth, String key, String hops, String correlation, String origin, String body) {}

    private static final List<Call> calls = new ArrayList<>();
    private static int status;
    private static String answer;
    private static int port;
    private static int checks;

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", x -> {
            var h = x.getRequestHeaders();
            calls.add(new Call(x.getRequestURI().toString(), h.getFirst("Authorization"), h.getFirst("Idempotency-Key"),
                h.getFirst("X-Mzinga-Hops"), h.getFirst("X-Correlation-Id"), h.getFirst("X-Mzinga-Origin"),
                new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            if (status == 302) {
                x.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/elsewhere");
            }
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        try {
            tests();
        } finally {
            server.stop(0);
        }
        System.out.println("UpsertClient: " + checks + " checks passed");
    }

    private static String translation() throws Exception {
        var a = UpsertClient.post("http://127.0.0.1:" + port + "/", "stories", "translation/texts", "k1", "{\"id\":\"1\"}",
            new UpsertClient.Source("pipeline/p", "c-1", 2), Duration.ofSeconds(5));
        return a.body() + " " + a.error();
    }

    private static void tests() throws Exception {
        reply(200, "{\"created\":1,\"updated\":2,\"deleted\":3,\"notFound\":4,\"failed\":0}");
        var r = send("{\"code\":\"a\"}", "p:e");
        equal("counts", "1 2 3 4 0 null", r.created + " " + r.updated + " " + r.deleted + " " + r.notFound + " " + r.failed + " " + r.error);
        equal("request", new Call("/api/contacts/upsert", "api-clients API-Key k1", "p:e", "3", "c-1", "pipeline/p", "{\"docs\":[{\"code\":\"a\"}]}"), calls.get(0));

        reply(200, "{\"updated\":1}");
        equal("by Mzinga ID", 1, change("pt-BR", "draft", "pipeline/p").updated);
        equal("change", "/api/contacts/change?locale=pt-BR {\"docs\":[{\"id\":\"1\"}],\"saveAs\":\"draft\"}", calls.get(0).path() + " " + calls.get(0).body());
        change("a&b=c", "keep", null);
        equal("a language can't add parameters", "/api/contacts/change?locale=a%26b%3Dc null", calls.get(1).path() + " " + calls.get(1).origin());
        try {
            change(null, "keep", "a b");
            throw new AssertionError("origin with a space: no error");
        } catch (IllegalArgumentException e) {
            equal("origin that Mzinga would drop", true, e.getMessage().startsWith("origin"));
        }

        reply(200, "{\"units\":[]}");
        equal("translation", "{\"units\":[]} null", translation());
        equal("its request", new Call("/api/stories/translation/texts", "api-clients API-Key k1", null, "3", "c-1", "pipeline/p", "{\"id\":\"1\"}"), calls.get(0));
        reply(422, "{\"errors\":[{\"message\":\"title: mark 1 is missing\"}]}");
        equal("translation refused", "null Mzinga refused: HTTP 422 title: mark 1 is missing", translation());
        reply(409, "{}");
        try {
            translation();
            throw new AssertionError("409: no error");
        } catch (java.io.IOException e) {
            equal("translation again later", true, e.getMessage().contains("HTTP 409"));
        }

        reply(200, "{\"created\":1}");
        send("[" + "{},".repeat(1200) + "{}]", "p:e");
        equal("three calls for 1201 records, each with its own key", "p:e p:e:500 p:e:1000",
            String.join(" ", calls.stream().map(Call::key).toList()));

        reply(200, "{}");
        send("null", "p:e");
        send("[]", "p:e");
        equal("nothing to write, no call", 0, calls.size());

        reply(200, "{\"failed\":1,\"results\":[{\"index\":0,\"status\":\"failed\",\"error\":\"title is required\"}]}");
        equal("refused record", "Mzinga refused 1 records: record 0: title is required", send("{}", "k").error);

        for (int s : new int[] {400, 401, 403, 404, 413}) {
            reply(s, "{\"errors\":[{\"message\":\"no\"}]}");
            equal("final " + s, "Mzinga refused the records: HTTP " + s + " no", send("{}", "k").error);
        }
        reply(422, "{}");
        equal("already written", "1 null", send("{}", "k").repeated + " " + send("{}", "k").error);
        equal("422 without a key", true, send("{}", null).error != null);
        for (int s : new int[] {302, 408, 409, 425, 429, 500, 503}) {
            reply(s, "busy");
            fails("temporary " + s, "HTTP " + s, "{}", "contacts", "k");
        }
        equal("a redirect is not followed", 0L, calls.stream().filter(c -> c.path().equals("/elsewhere")).count());
        reply(200, "{}");
        fails("text instead of a record", "object", "\"x\"", "contacts", "k");
        fails("collection", "collection name", "{}", "../users", "k");
        fails("key", "idempotencyKey", "{}", "contacts", "a b");
        equal("refused before any call", 0, calls.size());
    }

    private static void reply(int s, String a) {
        status = s;
        answer = a;
        calls.clear();
    }

    private static UpsertClient.Result send(String records, String key) throws Exception {
        return send(records, "contacts", key);
    }

    private static UpsertClient.Result send(String records, String collection, String key) throws Exception {
        return UpsertClient.send(new UpsertClient.Request("http://127.0.0.1:" + port + "/", collection, "k1", records,
            null, null, key, new UpsertClient.Source("pipeline/p", "c-1", 2), Duration.ofSeconds(5)));
    }

    private static UpsertClient.Result change(String locale, String saveAs, String origin) throws Exception {
        return UpsertClient.send(new UpsertClient.Request("http://127.0.0.1:" + port, "contacts", "k1", "{\"id\":\"1\"}",
            locale, saveAs, null, new UpsertClient.Source(origin, null, null), Duration.ofSeconds(5)));
    }

    private static void fails(String what, String message, String records, String collection, String key) {
        try {
            send(records, collection, key);
        } catch (Exception e) {
            equal(what, true, String.valueOf(e.getMessage()).contains(message));
            return;
        }
        throw new AssertionError(what + ": no error");
    }

    private static void equal(String what, Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }
}
