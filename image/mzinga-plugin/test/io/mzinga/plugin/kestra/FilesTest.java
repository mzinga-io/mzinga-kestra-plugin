package io.mzinga.plugin.kestra;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Runs during the image build against a small HTTP server, without a test framework. */
public final class FilesTest {
    private static int checks;

    interface Action {
        Object run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        names();
        rows();
        zips();
        texts();
        client();
        System.out.println("Files: " + checks + " checks passed");
    }

    private static void names() {
        equal("folders and characters", "è a_b.txt", FileNames.safe("../x\\y/è a:b.txt", "file"));
        equal("no name", "file file file", FileNames.safe(null, "file") + " " + FileNames.safe("..", "file") + " " + FileNames.safe("a/", "file"));
        equal("a long name keeps its end", 200 + "csv", FileNames.safe("x".repeat(300) + ".csv", "f").length() + FileNames.extension(FileNames.safe("x".repeat(300) + ".csv", "f")));
        equal("type", "text/csv application/octet-stream application/octet-stream", FileNames.typeOf("A.CSV") + " " + FileNames.typeOf("a") + " " + FileNames.typeOf("a.x/y"));
        var taken = FileNames.none();
        equal("same names", "a.txt A (2).txt a (3).txt b/a.txt", String.join(" ", List.of(FileNames.unique("a.txt", taken),
            FileNames.unique("A.txt", taken), FileNames.unique("a.txt", taken), FileNames.unique("b/a.txt", taken))));
        equal("name in UTF-8", "è €.pdf", Answers.fileName("attachment; filename=\"x.pdf\"; filename*=UTF-8''%C3%A8%20%E2%82%AC.pdf", "/a"));
        equal("name as bytes", "è.pdf", Answers.fileName("attachment; filename=\"Ã¨.pdf\"", "/a"));
        equal("name in Latin-1, with a quote", "è\"_.pdf".replace("\"", "_"), Answers.fileName("attachment; filename=\"è\\\"_.pdf\"", "/a"));
        equal("name without quotes", "a.pdf", Answers.fileName("attachment; filename=a.pdf; size=1", "/a"));
        equal("name from the address", "b.csv", Answers.fileName("", "/a/b.csv"));
        equal("a name can't leave its folder", "passwd", Answers.fileName("attachment; filename=\"../../etc/passwd\"", "/a"));
    }

    private static void rows() throws Exception {
        equal("each value under its column", "a,b,c\r\n1,,\"x,\"\"y\"\"\"\r\n2,true,\r\n",
            csv("[{\"a\":1,\"b\":null,\"c\":\"x,\\\"y\\\"\"},{\"b\":true,\"a\":2}]", ','));
        equal("separator, lines, spaces", "a;b\r\n\"x\ny\";\" z\"\r\n1,5;\"1;5\"\r\n", csv("[{\"a\":\"x\\ny\",\"b\":\" z\"},{\"a\":\"1,5\",\"b\":\"1;5\"}]", ';'));
        equal("numbers keep all digits", "n,m,e\r\n12345678901234567890,1.10,10000000000\r\n",
            csv("{\"n\":12345678901234567890,\"m\":1.10,\"e\":1E10}", ','));
        equal("an inner object is JSON", "a\r\n\"{\"\"b\"\":[1,\"\"è\"\"]}\"\r\n", csv("{\"a\":{\"b\":[1,\"è\"]}}", ','));
        equal("one empty value", "a\r\n\"\"\r\n", csv("[{\"a\":null}]", ','));
        equal("nothing", "", csv("[]", ',') + csv("null", ',') + csv(null, ','));
        fails("no records", "list of objects", () -> csv("[1]", ','));
        fails("a text", "list of objects", () -> csv("\"a\"", ','));

        StringWriter out = new StringWriter();
        new Rows("[{\"a\":1,\"n\":1234567890123456789,\"o\":{}},{\"b\":\"x\"}]").forExcel(out);
        equal("Excel: same columns, long numbers as text",
            "{\"a\":1,\"n\":\"1234567890123456789\",\"o\":\"{}\",\"b\":null}\n{\"a\":null,\"n\":null,\"o\":null,\"b\":\"x\"}\n", out.toString());
        fails("Excel: nothing", "no records", () -> { new Rows("[]").forExcel(new StringWriter()); return null; });

        out = new StringWriter();
        new Rows("[{\"è x\":1,\"è_x\":{\"2\":[{\"-a\":\"b\\u0001\\n\"},null]},\"xs:a\":null}]").forXml(out);
        equal("XML: names and characters", "{\"è_x\":1,\"è_x_2\":{\"_2\":[{\"_-a\":\"b\\n\"},null]},\"xs_a\":null}\n", out.toString());

        out = new StringWriter();
        String schema = new Rows("[{\"id\":null,\"è x\":1.5,\"é x\":true,\"mix\":1,\"2\":\"NA\",\"none\":null},"
            + "{\"id\":1766838000000,\"è x\":2,\"é x\":null,\"mix\":\"a\"}]").forParquet(out);
        equal("Parquet: names and types", "id long, __x double, __x_2 boolean, mix string, _2 string, none string", fields(schema));
        equal("Parquet: rows", "{\"id\":null,\"__x\":1.5,\"__x_2\":true,\"mix\":\"1\",\"_2\":\"NA\",\"none\":null}\n"
            + "{\"id\":1766838000000,\"__x\":2,\"__x_2\":null,\"mix\":\"a\",\"_2\":null,\"none\":null}\n", out.toString());
    }

    private static String fields(String schema) throws Exception {
        List<String> names = new ArrayList<>();
        Rows.JSON.readTree(schema).path("fields").forEach(f -> names.add(f.path("name").asText() + " " + f.path("type").path(1).asText()));
        return String.join(", ", names);
    }

    private static String csv(String json, char separator) throws Exception {
        StringWriter out = new StringWriter();
        new Rows(json).csv(out, separator);
        return out.toString();
    }

    private static void zips() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Zips.write(List.of(new Zips.Entry("a.txt", "1"), new Zips.Entry("a.txt", "2"), new Zips.Entry("/../b/è.txt", "3")),
            uri -> new ByteArrayInputStream(("content " + uri).getBytes(StandardCharsets.UTF_8)), out, 100);
        equal("there and back", "a.txt=content 1, a (2).txt=content 2, b/è.txt=content 3", unzip(out.toByteArray(), 100));
        fails("too much inside", "larger than 20 bytes", () -> unzip(out.toByteArray(), 20));
        fails("too much to put in", "larger than", () -> { Zips.write(List.of(new Zips.Entry("a", "1"), new Zips.Entry("b", "1")),
            uri -> new ByteArrayInputStream(new byte[60]), new ByteArrayOutputStream(), 100); return null; });
        fails("no zip file", "isn't a zip file", () -> unzip("hello".getBytes(StandardCharsets.UTF_8), 100));
        fails("no files", "no files", () -> { Zips.write(List.of(), null, new ByteArrayOutputStream(), 1); return null; });
        ByteArrayOutputStream large = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(large)) {
            for (int i = 0; i <= Zips.MAX_FILES; i++) {
                zip.putNextEntry(new ZipEntry("f" + i));
            }
        }
        fails("too many files", "at most 1000", () -> unzip(large.toByteArray(), 100));
    }

    private static String unzip(byte[] zip, long max) throws Exception {
        List<String> found = new ArrayList<>();
        Zips.read(new ByteArrayInputStream(zip), (name, content, left) -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Streams.copy(content, out, left, max, "The content");
            found.add(name + "=" + out.toString(StandardCharsets.UTF_8));
        }, max);
        return String.join(", ", found);
    }

    private static void texts() throws Exception {
        byte[] marked = "\uFEFF{\"n\": 1.10, \"è\": 12345678901234567890}".getBytes(StandardCharsets.UTF_8);
        equal("JSON keeps its numbers", "{\"n\":1.10,\"è\":12345678901234567890}", FileText.read(marked, ReadText.As.JSON, StandardCharsets.UTF_8));
        equal("lines", "[{\"a\":1},{\"a\":2}]", FileText.read("{\"a\":1}\r\n\n{\"a\":2}\n".getBytes(), ReadText.As.JSON_LINES, StandardCharsets.UTF_8));
        equal("no lines, no JSON", "[]null", FileText.read(new byte[0], ReadText.As.JSON_LINES, StandardCharsets.UTF_8) + FileText.read(new byte[0], ReadText.As.JSON, StandardCharsets.UTF_8));
        equal("old encoding", "€", FileText.read(new byte[] {(byte) 0x80}, ReadText.As.TEXT, Charset.forName("windows-1252")));
        equal("base64", "AP8=", FileText.read(new byte[] {0, (byte) 0xFF}, ReadText.As.BASE64, StandardCharsets.UTF_8));
        fails("not JSON", "no valid JSON", () -> FileText.read("{a".getBytes(), ReadText.As.JSON, StandardCharsets.UTF_8));
        fails("two values", "no valid JSON", () -> FileText.read("1 2".getBytes(), ReadText.As.JSON, StandardCharsets.UTF_8));
        equal("charset", "ISO-8859-1 UTF-8 UTF-8", FileText.charsetOf("text/plain; charset=\"iso-8859-1\"") + " " + FileText.charsetOf("text/plain") + " " + FileText.charsetOf("a/b; charset=nope"));

        String html = Markdown.toHtml("# Hi\n\n|a|b|\n|-|-|\n|1|2|\n\n<b onclick=x>è</b> [l](javascript:alert(1)) [m](https://example.com)");
        equal("a table", true, html.contains("<table>") && html.contains("<td>1</td>"));
        equal("no tags or code from the text", true, html.contains("&lt;b onclick=x&gt;è") && !html.contains("javascript") && html.contains("href=\"https://example.com\""));
    }

    private static final List<String> calls = new ArrayList<>();
    private static byte[] received;
    private static int port;

    private static void client() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", FilesTest::answer);
        server.start();
        Path target = Files.createTempFile("test", "");
        try (FileClient mzinga = new FileClient("http://127.0.0.1:" + port + "/", "k1", Duration.ofSeconds(10))) {
            var r = mzinga.read("files", "good", target, 100);
            equal("read", "è 1,2.txt text/plain 5 null hello", r.name() + " " + r.type() + " " + r.size() + " " + r.error() + " " + Files.readString(target));
            equal("the document, then its file", "/api/files/good?depth=0 api-clients API-Key k1 | /uploads/files/%C3%A8%201,2.txt api-clients API-Key k1", String.join(" | ", calls));
            calls.clear();
            r = mzinga.read("files", "signed", target, 100);
            equal("a signed address, without the key", "null signed null", r.error() + " " + Files.readString(target) + " " + calls.get(2).split(" ")[1]);
            fails("too large", "larger than 3 bytes", () -> mzinga.read("files", "good", target, 3));
            equal("not there", "Mzinga refused the document: HTTP 404 no", mzinga.read("files", "none", target, 9).error());
            equal("not allowed", "The file can't be read: HTTP 403 no", mzinga.read("files", "private", target, 9).error());
            equal("no file", "The document nofile of files has no file.", mzinga.read("files", "nofile", target, 9).error());
            fails("busy", "HTTP 503", () -> mzinga.read("files", "busy", target, 9));
            for (String id : new String[] {"../users/1", "", "a?b", null}) {
                fails("ID " + id, "Not the ID", () -> mzinga.read("files", id, target, 9));
            }
            calls.clear();
            r = mzinga.save("files", null, "{\"title\":\"è\"}", "è.txt", "text/plain", new ByteArrayInputStream("ab".getBytes()), target, "p:e", new UpsertClient.Source("pipeline/p", "c1", 2));
            equal("saved", "{\"id\":\"9\"} null", r.document() + " " + r.error());
            equal("request", "/api/files/save-file api-clients API-Key k1 p:e c1 3 pipeline/p", calls.get(0));
            String form = new String(received, StandardCharsets.UTF_8);
            equal("form", true, form.contains("name=\"_payload\"\r\n\r\n{\"data\":{\"title\":\"è\"},\"filename\":\"è.txt\"}\r\n")
                && form.contains("name=\"file\"; filename=\"è.txt\"\r\nContent-Type: text/plain\r\n\r\nab\r\n--"));
            equal("refused", "Mzinga refused the file: HTTP 400 no", save(mzinga, "bad", "{}").error());
            fails("running", "HTTP 409", () -> save(mzinga, "busy", "{}"));
            fails("fields", "must be an object", () -> save(mzinga, "files", "[]"));
        } finally {
            server.stop(0);
            Files.delete(target);
        }
    }

    private static FileClient.Result save(FileClient mzinga, String collection, String data) throws Exception {
        Path form = Files.createTempFile("test", "");
        try {
            return mzinga.save(collection, null, data, "a", "a/b", new ByteArrayInputStream(new byte[0]), form, null, new UpsertClient.Source(null, null, null));
        } finally {
            Files.delete(form);
        }
    }

    private static void answer(HttpExchange x) throws java.io.IOException {
        String path = x.getRequestURI().toString();
        var h = x.getRequestHeaders();
        calls.add(path + " " + h.getFirst("Authorization") + (h.containsKey("Idempotency-Key") ? " " + h.getFirst("Idempotency-Key")
            + " " + h.getFirst("X-Correlation-Id") + " " + h.getFirst("X-Mzinga-Hops") + " " + h.getFirst("X-Mzinga-Origin") : ""));
        received = x.getRequestBody().readAllBytes();
        String document = "{\"filename\":\"%s\",\"mimeType\":\"text/plain\",\"url\":\"%s/uploads/files/%s\"}";
        int status = path.contains("none") || path.contains("private.txt") ? path.contains("none") ? 404 : 403
            : path.contains("busy/save") ? 409 : path.contains("busy") ? 503 : path.contains("bad/") ? 400 : path.contains("signed.txt") ? 302 : 200;
        String answer = switch (path) {
            case "/api/files/good?depth=0" -> document.formatted("è 1,2.txt", "https://public.example.com", "x");
            case "/api/files/signed?depth=0" -> document.formatted("signed.txt", "", "signed.txt");
            case "/api/files/private?depth=0" -> document.formatted("private.txt", "", "private.txt");
            case "/api/files/nofile?depth=0" -> "{\"id\":1}";
            case "/api/files/save-file" -> "{\"id\":\"9\"}";
            case "/cloud?sig=1" -> "signed";
            default -> status == 200 ? "hello" : "{\"errors\":[{\"message\":\"no\"}]}";
        };
        if (status == 302) {
            x.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/cloud?sig=1");
        }
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    private static void fails(String what, String message, Action action) {
        try {
            action.run();
        } catch (Exception e) {
            equal(what + ": " + e.getMessage(), true, String.valueOf(e.getMessage()).contains(message));
            return;
        }
        throw new AssertionError(what + ": no error");
    }

    private static void equal(String what, Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + "\n  expected: " + expected + "\n  but was:  " + actual);
        }
        checks++;
    }
}
