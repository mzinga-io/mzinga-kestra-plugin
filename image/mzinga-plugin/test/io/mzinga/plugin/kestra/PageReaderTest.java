package io.mzinga.plugin.kestra;

import io.mzinga.plugin.kestra.PageReader.Answer;
import io.mzinga.plugin.kestra.PageReader.Next;
import io.mzinga.plugin.kestra.PageReader.ParameterIn;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Runs during the image build with prepared answers, without a test framework. */
public final class PageReaderTest {
    private static final String URL = "https://api.example.com/v1/items?size=2";
    private static final List<String> asked = new ArrayList<>();
    private static final List<Long> waited = new ArrayList<>();
    private static int checks;

    /** The settings of one test; the names are those of the task. */
    private static final class Setting {
        String uri = URL;
        String body;
        Next next;
        String items;
        String nextField;
        String nextHeader;
        String parameter;
        ParameterIn in = ParameterIn.QUERY;
        int first = 1;
        String more;
        String last;
        int maxPages = 10;
        long maxSize = 1000;
        List<String> servers = List.of();
        Map.Entry<String, String> secret;

        Setting(Next next) {
            this.next = next;
        }
    }

    public static void main(String[] args) throws Exception {
        link();
        address();
        cursor();
        numbers();
        data();
        limits();
        errors();
        settings();
        System.out.println("PageReader: " + checks + " checks passed");
    }

    private static void link() throws Exception {
        var s = new Setting(Next.LINK_HEADER);
        equal("Link header", "[1,2,3] 2 3", read(s,
            ok("[1,2]", "link", "<https://api.example.com/v1/items?size=2&page=1>; rel=\"prev\", <https://api.example.com/v1/items?size=2&page=2>; rel=\"next\""),
            ok("[3]", "link", "<https://api.example.com/v1/items?size=2&page=1>; rel=\"first\"")));
        equal("addresses", URL + " https://api.example.com/v1/items?size=2&page=2", String.join(" ", asked));
        for (String header : new String[] {"<x>; rel=next", "<x>; title=\"a\"; rel=\"last next\"", "<x>;REL=\"next\"; a=b", "<y>; rel=\"nextish\", <x>; rel=next, <z>; rel=\"last\""}) {
            equal(header, "x", PageReader.nextLink(List.of(header)));
        }
        for (String header : new String[] {"<x>; rel=\"prev\"", "<x>; rel=nextish", "", "x; rel=next"}) {
            equal("no next: " + header, null, PageReader.nextLink(List.of(header)));
        }
    }

    private static void address() throws Exception {
        var s = new Setting(Next.ADDRESS);
        s.items = "value";
        s.nextField = "@odata.nextLink";
        equal("address in a field with a dot", "[1,2] 2 2", read(s,
            ok("{\"value\":[1],\"@odata.nextLink\":\"https://api.example.com/v1/items?skip=1\"}"), ok("{\"value\":[2]}")));
        s.nextField = "paging.next.href";
        equal("relative address in an inner field", "[1,2] 2 2", read(s,
            ok("{\"value\":[1],\"paging\":{\"next\":{\"href\":\"/v2/items?p=2#x\"}}}"), ok("{\"value\":[2],\"paging\":{\"next\":null}}")));
        equal("resolved, without the fragment", "https://api.example.com/v2/items?p=2", asked.get(1));

        s.nextField = "next";
        s.servers = List.of("*.example.org", "files.example.net:8443");
        for (String good : new String[] {"https://a.example.org/x", "https://a.b.example.org:9000/x", "https://files.example.net:8443/x",
            "https://API.example.com:443/x"}) {
            equal("allowed " + good, "[1,2] 2 2", read(s, ok("{\"value\":[1],\"next\":\"" + good + "\"}"), ok("{\"value\":[2]}")));
        }
        for (String bad : new String[] {"http://api.example.com/x", "https://example.org/x", "https://evilexample.org/x", "https://api.example.com.evil.com/x",
            "https://api.example.com@evil.com/x", "https://user@api.example.com/x", "//evil.com/x", "https://api.example.com:8443/x", "https://files.example.net/x",
            "https://evil.com#api.example.com", "https://evil.com\\\\@api.example.com/", "file:///etc/passwd", "https:/x"}) {
            fails("refused " + bad, bad.contains("\\") ? "Not an address" : "may not call", s, ok("{\"value\":[1],\"next\":\"" + bad + "\"}"));
            equal("only the first page was asked", 1, asked.size());
        }
    }

    private static void cursor() throws Exception {
        var s = new Setting(Next.CURSOR);
        s.items = "issues";
        s.nextField = "nextPageToken";
        s.parameter = "nextPageToken";
        s.last = "isLast";
        equal("Jira", "[1,2,3] 3 3", read(s, ok("{\"issues\":[1],\"nextPageToken\":\"a+/=\",\"isLast\":false}"),
            ok("{\"issues\":[2],\"nextPageToken\":\"b\",\"isLast\":false}"), ok("{\"issues\":[3],\"nextPageToken\":\"c\",\"isLast\":true}")));
        equal("no cursor first, then encoded, then replaced", URL + " " + URL + "&nextPageToken=a%2B%2F%3D " + URL + "&nextPageToken=b", String.join(" ", asked));

        s.in = ParameterIn.BODY;
        s.parameter = "variables.after";
        s.body = "{\"query\":\"q\",\"variables\":{\"n\":2}}";
        s.last = null;
        read(s, ok("{\"issues\":[1],\"nextPageToken\":\"a\"}"), ok("{\"issues\":[2],\"nextPageToken\":\"\"}"));
        equal("cursor in a body", URL + " {\"query\":\"q\",\"variables\":{\"n\":2}} " + URL + " {\"query\":\"q\",\"variables\":{\"n\":2,\"after\":\"a\"}}", String.join(" ", asked));

        s = new Setting(Next.CURSOR);
        s.items = "value";
        s.nextHeader = "X-MS-ContinuationToken";
        s.parameter = "continuationToken";
        equal("Azure DevOps", "[1,2] 2 2", read(s, ok("{\"value\":[1]}", "x-ms-continuationtoken", "7"), ok("{\"value\":[2]}")));
        fails("the same cursor again", "already read", s, ok("{\"value\":[1]}", "x-ms-continuationtoken", "7"), ok("{\"value\":[2]}", "x-ms-continuationtoken", "7"));
    }

    private static void numbers() throws Exception {
        var s = new Setting(Next.PAGE_NUMBER);
        s.items = "docs";
        s.parameter = "page";
        s.more = "hasNextPage";
        equal("Mzinga", "[1,2,3] 2 3", read(s, ok("{\"docs\":[1,2],\"hasNextPage\":true}"), ok("{\"docs\":[3],\"hasNextPage\":false}")));
        equal("page numbers", URL + "&page=1 " + URL + "&page=2", String.join(" ", asked));
        s.more = null;
        equal("until a page is empty", "[1,2] 3 2", read(s, ok("{\"docs\":[1]}"), ok("{\"docs\":[2]}"), ok("{\"docs\":[]}")));
        fails("the parameter does nothing", "doesn't seem to know the parameter page", s, ok("{\"docs\":[1]}"), ok("{\"docs\":[1]}"), ok("{}"));

        s = new Setting(Next.OFFSET);
        s.items = "issues";
        s.parameter = "startAt";
        s.first = 0;
        equal("offset", "[1,2,3] 3 3", read(s, ok("{\"issues\":[1,2]}"), ok("{\"issues\":[3]}"), ok("{\"issues\":[]}")));
        equal("offsets", URL + "&startAt=0 " + URL + "&startAt=2 " + URL + "&startAt=3", String.join(" ", asked));
    }

    private static void data() throws Exception {
        var s = new Setting(Next.LINK_HEADER);
        equal("nothing gets lost", "[{\"a\":null,\"n\":12345678901234567890,\"d\":0.10,\"e\":[],\"t\":\"{{ secret('X') }} \\\"è\"}] 1 1",
            read(s, ok("[{\"a\":null,\"n\":12345678901234567890,\"d\":0.10,\"e\":[],\"t\":\"{{ secret('X') }} \\\"è\"}]")));
        equal("no list", "[] 1 0", read(s, ok("")));
        s.items = "docs";
        equal("null instead of a list", "[] 1 0", read(s, ok("{\"docs\":null}")));
        fails("wrong field", "no list in docs. Its fields: items, total", s, ok("{\"items\":[1],\"total\":1}"));
        fails("not a list", "no list in docs", s, ok("{\"docs\":{\"a\":1}}"));
        fails("not JSON", "Page 1 is not JSON", s, ok("<html>"));
    }

    private static void limits() throws Exception {
        var s = new Setting(Next.PAGE_NUMBER);
        s.parameter = "page";
        s.maxPages = 2;
        equal("as many pages as allowed", "[1] 2 1", read(s, ok("[1]"), ok("[]")));
        fails("too many pages", "more than 2 pages", s, ok("[1]"), ok("[2]"), ok("[]"));
        s.maxSize = 10;
        fails("too large together", "more than 10 characters", s, ok("[111111]"), ok("[222222]"));
    }

    private static void errors() throws Exception {
        var s = new Setting(Next.PAGE_NUMBER);
        s.parameter = "page";
        equal("busy, away, then well", "[1,2] 3 2", read(s, ok("[1]"), new Answer(429, Map.of("retry-after", List.of("7")), new byte[0]),
            new Answer(503, Map.of("retry-after", List.of("99999")), new byte[0]), null, ok("[2]"), ok("[]")));
        equal("waits as asked, up to 5 minutes, and repeats only that page", "[7, 300, 4] 6", waited + " " + asked.size());

        PageReader.Result refused = PageReader.read(request(s), (u, b, m) -> answer(404, "gone"), x -> {});
        equal("first page refused: the answer as it is", "404 gone", refused.status() + " " + refused.body());
        equal("a redirect is an answer too", 302, PageReader.read(request(s), (u, b, m) -> answer(302, ""), x -> {}).status());
        fails("later page refused", "Page 2: the server answered HTTP 403: no", s, ok("[1]"), answer(403, "no"));

        s.secret = Map.entry("key", "s3 cr+t");
        read(s, ok("[1]"), ok("[]"));
        equal("secret on every page", URL + "&page=1&key=s3%20cr%2Bt " + URL + "&page=2&key=s3%20cr%2Bt", String.join(" ", asked));
        waited.clear();
        for (boolean denied : new boolean[] {false, true}) {
            try {
                PageReader.read(request(s), (u, b, m) -> {
                    if (denied) {
                        throw new IllegalArgumentException("The URI " + u + " is in the configured denied list");
                    }
                    throw new IOException("can't reach " + u);
                }, waited::add);
                throw new AssertionError("no error");
            } catch (IOException | IllegalStateException e) {
                equal("no secret in the message", true, e.getMessage().contains("key=***") && !e.getMessage().contains("s3"));
                equal("a denied address is not repeated", 24, waited.size());
            }
        }
    }

    private static void settings() throws Exception {
        fails("no parameter", "parameter is missing", new Setting(Next.OFFSET));
        fails("no field for the address", "next address is missing", new Setting(Next.ADDRESS));
        var s = new Setting(Next.CURSOR);
        s.parameter = "c";
        fails("no field for the cursor", "set one of them", s);
        s.nextField = "n";
        s.in = ParameterIn.BODY;
        s.body = "[]";
        fails("body is no object", "must be a JSON object", s);
        equal("refused before any call", 0, asked.size());
    }

    private static PageReader.Request request(Setting s) {
        return new PageReader.Request(URI.create(s.uri), s.body, s.next, s.items, s.nextField, s.nextHeader, s.parameter, s.in,
            s.first, s.more, s.last, s.maxPages, s.maxSize, s.servers, s.secret);
    }

    /** "items pages count"; an answer of null is a network error. */
    private static String read(Setting s, Answer... answers) throws Exception {
        asked.clear();
        waited.clear();
        Deque<Integer> left = new ArrayDeque<>();
        for (int i = 0; i < answers.length; i++) {
            left.add(i);
        }
        var r = PageReader.read(request(s), (uri, body, maxSize) -> {
            asked.add(uri + (body == null ? "" : " " + body));
            Answer answer = answers[left.remove()];
            if (answer == null) {
                throw new IOException("connection reset");
            }
            return answer;
        }, waited::add);
        equal("all answers used", 0, left.size());
        return r.body() + " " + r.pages() + " " + r.items();
    }

    private static Answer ok(String body, String... header) {
        return new Answer(200, header.length == 0 ? Map.of() : Map.of(header[0], Arrays.asList(header[1])), body.getBytes(StandardCharsets.UTF_8));
    }

    private static Answer answer(int status, String body) {
        return new Answer(status, Map.of(), body.getBytes(StandardCharsets.UTF_8));
    }

    private static void fails(String what, String message, Setting s, Answer... answers) throws Exception {
        asked.clear();
        try {
            read(s, answers);
        } catch (IllegalStateException | IllegalArgumentException e) {
            if (!String.valueOf(e.getMessage()).contains(message)) {
                throw new AssertionError(what + ": " + e.getMessage());
            }
            checks++;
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
