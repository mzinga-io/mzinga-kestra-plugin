package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads a list that an API gives page by page. Knows nothing about Kestra. */
final class PageReader {
    /** How the API says where the next page is. */
    enum Next { LINK_HEADER, ADDRESS, CURSOR, PAGE_NUMBER, OFFSET }

    enum ParameterIn { QUERY, BODY }

    /**
     * @param servers host patterns ("api.example.com", "*.example.com", with or without port) besides the server of uri
     * @param secretQuery name and value added to each address; never part of a message
     */
    record Request(URI uri, String body, Next next, String items, String nextField, String nextHeader,
                   String parameter, ParameterIn parameterIn, int first, String moreField, String lastField,
                   int maxPages, long maxSize, List<String> servers, Map.Entry<String, String> secretQuery) {}

    /** Header names are in lower case. */
    record Answer(int status, Map<String, List<String>> headers, byte[] body) {}

    /** All items as one JSON list, or the answer as it came when the first page was refused. */
    record Result(int status, Map<String, List<String>> headers, String body, int pages, int items) {}

    interface Sender {
        /** @param maxSize a larger answer must fail */
        Answer send(URI uri, String body, long maxSize) throws IOException, InterruptedException;
    }

    interface Pause {
        void seconds(long seconds) throws InterruptedException;
    }

    private static final int MAX_ATTEMPTS = 25;
    private static final int MAX_WAIT = 30;
    /** The longest wait that a server can ask for with Retry-After. */
    private static final int MAX_ASKED_WAIT = 300;
    private static final Set<Integer> TEMPORARY = Set.of(408, 409, 425, 429);
    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]*)>([^<]*)");
    private static final Pattern REL_NEXT = Pattern.compile(";\\s*rel\\s*=\\s*(\"([^\"]*\\s)?next(\\s[^\"]*)?\"|next\\s*(;|,|$))", Pattern.CASE_INSENSITIVE);

    /** Keeps every digit of a number. */
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .nodeFactory(JsonNodeFactory.withExactBigDecimals(true)).build();

    private final Request r;
    private final Sender sender;
    private final Pause pause;
    private final StringBuilder all = new StringBuilder("[");
    private int count;

    private PageReader(Request r, Sender sender, Pause pause) {
        this.r = r;
        this.sender = sender;
        this.pause = pause;
    }

    static Result read(Request r, Sender sender, Pause pause) throws IOException, InterruptedException {
        return new PageReader(r, sender, pause).read();
    }

    private Result read() throws IOException, InterruptedException {
        boolean hasParameter = r.next() == Next.CURSOR || r.next() == Next.PAGE_NUMBER || r.next() == Next.OFFSET;
        need(r.maxPages() > 0, "maxPages must be 1 or more.");
        need(!hasParameter || isSet(r.parameter()), "The name of the parameter is missing.");
        need(r.next() != Next.ADDRESS || isSet(r.nextField()), "The field with the next address is missing.");
        need(r.next() != Next.CURSOR || isSet(r.nextField()) != isSet(r.nextHeader()),
            "A cursor comes from a field or from a header: set one of them.");
        ObjectNode body = null;
        if (hasParameter && r.parameterIn() == ParameterIn.BODY) {
            JsonNode given = isSet(r.body()) ? JSON.readTree(r.body()) : JSON.createObjectNode();
            need(given instanceof ObjectNode, "The body must be a JSON object to take the parameter.");
            body = (ObjectNode) given;
        }

        URI uri = r.uri();
        JsonNode value = switch (r.next()) {
            case PAGE_NUMBER, OFFSET -> JSON.getNodeFactory().numberNode(r.first());
            default -> null;
        };
        Set<String> asked = new HashSet<>();
        String before = null;
        for (int page = 1; ; page++) {
            if (value != null) {
                if (body != null) {
                    set(body, r.parameter(), value);
                } else {
                    uri = withQuery(uri, r.parameter(), value.isValueNode() ? value.asText() : value.toString());
                }
            }
            String text = body != null ? body.toString() : r.body();
            if (!asked.add(uri + "\n" + (body != null ? text : ""))) {
                throw new IllegalStateException("Page " + page + " would be one that was already read.");
            }
            Answer answer = send(uri, text, page);
            if (answer.status() >= 300) {
                String said = new String(answer.body(), StandardCharsets.UTF_8);
                if (page == 1) {
                    return new Result(answer.status(), answer.headers(), said, 1, 0);
                }
                throw new IllegalStateException("Page " + page + ": the server answered HTTP " + answer.status()
                    + (said.isBlank() ? "" : ": " + shorten(said)));
            }
            JsonNode root = parse(answer.body(), page);
            int found = add(root, page);
            JsonNode next = next(root, answer, value, found);
            if (next == null) {
                return new Result(answer.status(), answer.headers(), all.append(']').toString(), page, count);
            }
            if (page >= r.maxPages()) {
                throw new IllegalStateException("There are more than " + r.maxPages() + " pages.");
            }
            if (value != null && found > 0 && r.next() != Next.CURSOR) {
                String items = items(root).toString();
                need(!items.equals(before), "Two pages are the same: the server doesn't seem to know the parameter "
                    + r.parameter() + ".");
                before = items;
            }
            if (r.next() == Next.LINK_HEADER || r.next() == Next.ADDRESS) {
                uri = address(uri, next.asText());
            } else {
                value = next;
            }
        }
    }

    /** What the next request needs, or null after the last page. */
    private JsonNode next(JsonNode root, Answer answer, JsonNode value, int found) {
        if (isSet(r.lastField()) && isTrue(at(root, r.lastField()))) {
            return null;
        }
        boolean saysMore = isSet(r.moreField());
        if (saysMore && !isTrue(at(root, r.moreField()))) {
            return null;
        }
        switch (r.next()) {
            case PAGE_NUMBER:
                // Without a field that says so, an empty page is the end.
                return found == 0 && !saysMore ? null : JSON.getNodeFactory().numberNode(value.asInt() + 1);
            case OFFSET:
                return found == 0 ? null : JSON.getNodeFactory().numberNode(value.asInt() + found);
            case LINK_HEADER:
                return text(nextLink(answer.headers().getOrDefault("link", List.of())));
            case CURSOR:
                if (isSet(r.nextHeader())) {
                    List<String> values = answer.headers().getOrDefault(r.nextHeader().toLowerCase(Locale.ROOT), List.of());
                    return text(values.isEmpty() ? null : values.get(0));
                }
                // falls through
            default:
                JsonNode field = at(root, r.nextField());
                return field == null || field.isNull() || field.isTextual() && field.asText().isBlank()
                    || field.isBoolean() && !field.asBoolean() ? null : field;
        }
    }

    private static JsonNode text(String value) {
        return isSet(value) ? JSON.getNodeFactory().textNode(value) : null;
    }

    static String nextLink(List<String> headers) {
        for (String header : headers) {
            Matcher link = NEXT_LINK.matcher(header);
            while (link.find()) {
                if (REL_NEXT.matcher(link.group(2)).find()) {
                    return link.group(1).trim();
                }
            }
        }
        return null;
    }

    private int add(JsonNode root, int page) {
        JsonNode items = items(root);
        if (root.isMissingNode() || items != null && items.isNull()) {
            return 0;
        }
        if (items == null || !items.isArray()) {
            List<String> names = new ArrayList<>();
            root.fieldNames().forEachRemaining(names::add);
            throw new IllegalStateException("Page " + page + " has no list "
                + (isSet(r.items()) ? "in " + r.items() : "as its answer")
                + (names.isEmpty() ? "." : ". Its fields: " + shorten(String.join(", ", names))) + reason(root));
        }
        for (JsonNode item : items) {
            all.append(count++ == 0 ? "" : ",").append(item);
        }
        need(all.length() <= r.maxSize(), "The pages have more than " + r.maxSize() + " characters.");
        return items.size();
    }

    private JsonNode items(JsonNode root) {
        return isSet(r.items()) ? at(root, r.items()) : root;
    }

    private static JsonNode parse(byte[] body, int page) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("Page " + page + " is not JSON.");
        }
    }

    /** A field, with dots for the ones inside. The name itself can have dots too, as in "@odata.nextLink". */
    static JsonNode at(JsonNode node, String path) {
        if (node == null || !node.isObject()) {
            return null;
        }
        if (node.has(path)) {
            return node.get(path);
        }
        for (int dot = path.indexOf('.'); dot > 0; dot = path.indexOf('.', dot + 1)) {
            JsonNode found = at(node.get(path.substring(0, dot)), path.substring(dot + 1));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void set(ObjectNode body, String path, JsonNode value) {
        String[] names = path.split("\\.");
        ObjectNode node = body;
        for (int i = 0; i < names.length - 1; i++) {
            JsonNode child = node.get(names[i]);
            node = child instanceof ObjectNode object ? object : node.putObject(names[i]);
        }
        node.set(names[names.length - 1], value);
    }

    private static boolean isTrue(JsonNode value) {
        return value != null && (value.isBoolean() ? value.asBoolean() : value.isTextual() && "true".equalsIgnoreCase(value.asText()));
    }

    /** The next address can be relative. It keeps to the servers that may get the credential. */
    private URI address(URI current, String next) {
        URI uri;
        try {
            uri = current.resolve(next.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Not an address for the next page: " + shorten(next));
        }
        if (!isAllowed(uri)) {
            throw new IllegalStateException("This step may not call the server of the next page: " + uri.getScheme() + "://" + uri.getRawAuthority());
        }
        return uri.getRawFragment() == null ? uri : URI.create(uri.toString().split("#", 2)[0]);
    }

    private boolean isAllowed(URI uri) {
        if (uri.getHost() == null || uri.getRawUserInfo() != null || !r.uri().getScheme().equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equalsIgnoreCase(r.uri().getHost()) && port(uri) == port(r.uri())) {
            return true;
        }
        for (String server : r.servers()) {
            Matcher parts = Pattern.compile("(.*?)(?::(\\d+))?").matcher(server.toLowerCase(Locale.ROOT));
            if (parts.matches() && (parts.group(2) == null || Integer.parseInt(parts.group(2)) == port(uri))
                && (parts.group(1).startsWith("*.") ? host.endsWith(parts.group(1).substring(1)) && host.length() >= parts.group(1).length()
                    : host.equals(parts.group(1)))) {
                return true;
            }
        }
        return false;
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** Sets a parameter; one with the same name is replaced. */
    static URI withQuery(URI uri, String name, String value) {
        StringBuilder query = new StringBuilder();
        if (uri.getRawQuery() != null) {
            for (String part : uri.getRawQuery().split("&")) {
                if (!part.isEmpty() && !name.equals(decode(part.split("=", 2)[0]))) {
                    query.append(part).append('&');
                }
            }
        }
        query.append(encode(name)).append('=').append(encode(value));
        return URI.create(uri.toString().split("[?#]", 2)[0] + "?" + query);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /** Repeats only this page when the server is busy or away. */
    private Answer send(URI uri, String body, int page) throws IOException, InterruptedException {
        URI full = r.secretQuery() == null ? uri : withQuery(uri, r.secretQuery().getKey(), r.secretQuery().getValue());
        for (int attempt = 1; ; attempt++) {
            long wait = Math.min(1L << Math.min(attempt - 1, 10), MAX_WAIT);
            String problem;
            try {
                Answer answer = sender.send(full, body, r.maxSize());
                if (answer.status() < 500 && !TEMPORARY.contains(answer.status())) {
                    return answer;
                }
                problem = "HTTP " + answer.status() + " " + shorten(new String(answer.body(), StandardCharsets.UTF_8));
                wait = Math.max(wait, askedWait(answer));
            } catch (IOException e) {
                problem = withoutSecret(String.valueOf(e.getMessage()));
            } catch (RuntimeException e) {
                // Such as a denied address: the message can have the whole address.
                throw new IllegalStateException(withoutSecret(String.valueOf(e.getMessage())));
            }
            if (attempt >= MAX_ATTEMPTS) {
                throw new IOException("Page " + page + " can't be read now: " + problem.trim());
            }
            pause.seconds(wait);
        }
    }

    private static long askedWait(Answer answer) {
        List<String> values = answer.headers().getOrDefault("retry-after", List.of());
        return !values.isEmpty() && values.get(0).trim().matches("\\d{1,9}")
            ? Math.min(Long.parseLong(values.get(0).trim()), MAX_ASKED_WAIT) : 0;
    }

    private String withoutSecret(String message) {
        return r.secretQuery() == null ? message
            : message.replace(encode(r.secretQuery().getValue()), "***").replace(r.secretQuery().getValue(), "***");
    }

    /** Some systems, such as Slack, answer 200 and say in a field what went wrong. */
    private static String reason(JsonNode root) {
        for (String name : List.of("error", "message")) {
            if (root.path(name).isTextual()) {
                return ". The " + name + ": " + shorten(root.path(name).asText());
            }
        }
        return "";
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private static void need(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String shorten(String text) {
        return text.length() > 500 ? text.substring(0, 500) + "..." : text;
    }
}
