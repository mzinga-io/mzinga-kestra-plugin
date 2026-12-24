package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Read a list that an API gives page by page.",
    description = "Calls the API until the last page and returns all items as one JSON list. Each page is repeated on "
        + "network errors and on answers that can succeed later (408, 409, 425, 429 and 5xx), so the task needs no "
        + "retry. It fails instead of returning a part of the list. Kestra's allowed and denied addresses apply to "
        + "every page."
)
@Plugin(examples = @Example(full = true, title = "All open issues of a GitHub repository", code = """
    id: read_issues
    namespace: company.team
    tasks:
      - id: issues
        type: io.mzinga.plugin.kestra.RequestPages
        uri: https://api.github.com/repos/kestra-io/kestra/issues?per_page=100
        next: LINK_HEADER
    """))
public class RequestPages extends Task implements RunnableTask<RequestPages.Output> {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Schema(title = "Address of the first page")
    @NotNull
    private Property<String> uri;

    @Schema(title = "GET or POST")
    @Builder.Default
    private Property<String> method = Property.ofValue("GET");

    @Schema(title = "Headers, as a JSON object")
    @ToString.Exclude
    private Property<String> headers;

    @Schema(title = "Body, the same for each page except for the parameter")
    private Property<String> body;

    @Builder.Default
    private Property<String> contentType = Property.ofValue("application/json");

    @Schema(title = "How the API says where the next page is", description = """
        LINK_HEADER: the Link header, with rel="next". ADDRESS: an address in nextField. CURSOR: a value in nextField \
        or nextHeader, sent back as the parameter. PAGE_NUMBER and OFFSET: the parameter counts the pages or the \
        items, until a page is empty or moreField or lastField says so.""")
    @NotNull
    private Property<PageReader.Next> next;

    @Schema(title = "Field with the list, with dots for inner fields", description = "Empty: the answer is the list.")
    private Property<String> items;

    @Schema(title = "Field with the next address or cursor")
    private Property<String> nextField;

    @Schema(title = "Header with the next cursor")
    private Property<String> nextHeader;

    @Schema(title = "Name of the parameter for the cursor, page number or offset", description = "In a body, with dots for inner fields.")
    private Property<String> parameter;

    @Schema(title = "Where the parameter goes: QUERY or BODY (a JSON object)")
    @Builder.Default
    private Property<PageReader.ParameterIn> parameterIn = Property.ofValue(PageReader.ParameterIn.QUERY);

    @Schema(title = "Number of the first page or item", description = "Default: 1 for PAGE_NUMBER, 0 for OFFSET.")
    private Property<Integer> first;

    @Schema(title = "Field that is true while there are more pages")
    private Property<String> moreField;

    @Schema(title = "Field that is true on the last page")
    private Property<String> lastField;

    @Schema(title = "The task fails when there are more pages")
    @Builder.Default
    private Property<Integer> maxPages = Property.ofValue(100);

    @Schema(title = "The task fails when all items together, or one answer, are larger", description = "In characters.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(20_000_000L);

    @Schema(title = "Servers that the next address may be on, besides the one in uri",
        description = "Host names, *.example.com for all below, with a port if only that one is allowed.")
    private Property<List<String>> servers;

    @Schema(title = "Name of a secret query parameter, added to each address")
    private Property<String> secretQueryName;

    @ToString.Exclude
    private Property<String> secretQueryValue;

    @Schema(title = "Options of the HTTP client, such as the authentication", description = "Redirects are not followed.")
    @ToString.Exclude
    private HttpConfiguration options;

    @Override
    public Output run(RunContext runContext) throws Exception {
        PageReader.Next how = runContext.render(next).as(PageReader.Next.class).orElseThrow();
        String verb = runContext.render(method).as(String.class).orElse("GET").toUpperCase(Locale.ROOT);
        if (!verb.equals("GET") && !verb.equals("POST")) {
            throw new IllegalArgumentException("method: use GET or POST");
        }
        String queryName = text(runContext, secretQueryName);
        PageReader.Request request = new PageReader.Request(
            URI.create(runContext.render(uri).as(String.class).orElseThrow()),
            text(runContext, body), how, text(runContext, items), text(runContext, nextField), text(runContext, nextHeader),
            text(runContext, parameter),
            runContext.render(parameterIn).as(PageReader.ParameterIn.class).orElse(PageReader.ParameterIn.QUERY),
            runContext.render(first).as(Integer.class).orElse(how == PageReader.Next.OFFSET ? 0 : 1),
            text(runContext, moreField), text(runContext, lastField),
            runContext.render(maxPages).as(Integer.class).orElse(100),
            runContext.render(maxSize).as(Long.class).orElse(20_000_000L),
            runContext.render(servers).asList(String.class),
            queryName == null ? null : Map.entry(queryName, runContext.render(secretQueryValue).as(String.class).orElse("")));
        Map<String, List<String>> sent = headers(text(runContext, headers));
        String type = runContext.render(contentType).as(String.class).orElse("application/json");
        HttpConfiguration configuration = (options == null ? HttpConfiguration.builder() : options.toBuilder())
            .allowFailed(Property.ofValue(true)).followRedirects(Property.ofValue(false)).build();

        PageReader.Result result;
        try (HttpClient http = new HttpClient(runContext, configuration)) {
            result = PageReader.read(request, (address, content, maxSize) -> {
                HttpRequest.RequestBody requestBody = content == null || verb.equals("GET") ? null
                    : HttpRequest.StringRequestBody.builder().content(content).contentType(type)
                        .charset(StandardCharsets.UTF_8).build();
                return send(http, HttpRequest.of(address, verb, requestBody, sent), maxSize);
            }, TimeUnit.SECONDS::sleep);
        }
        runContext.logger().info("{} items on {} pages, HTTP {}", result.items(), result.pages(), result.status());
        return Output.builder().code(result.status()).headers(result.headers()).body(result.body())
            .pages(result.pages()).items(result.items()).build();
    }

    private static PageReader.Answer send(HttpClient http, HttpRequest request, long maxSize) throws IOException {
        AtomicReference<PageReader.Answer> answer = new AtomicReference<>();
        try {
            http.request(request, response -> {
                Map<String, List<String>> received = new HashMap<>();
                response.getHeaders().map().forEach((name, values) -> received.put(name.toLowerCase(Locale.ROOT), values));
                answer.set(new PageReader.Answer(response.getStatus().getCode(), received, read(response.getBody(), maxSize)));
            });
        } catch (HttpClientException e) {
            throw new IOException(e.getMessage());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } catch (IllegalVariableEvaluationException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        return answer.get();
    }

    private static byte[] read(InputStream body, long maxSize) {
        if (body == null) {
            return new byte[0];
        }
        try {
            byte[] bytes = body.readNBytes((int) Math.min(maxSize + 1, Integer.MAX_VALUE - 8));
            if (bytes.length > maxSize) {
                throw new IllegalStateException("A page has more than " + maxSize + " bytes.");
            }
            return bytes;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, List<String>> headers(String json) throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        if (json != null && !json.isBlank()) {
            JsonNode root = JSON.readTree(json);
            if (!root.isObject()) {
                throw new IllegalArgumentException("headers: a JSON object is needed");
            }
            root.fields().forEachRemaining(h -> headers.put(h.getKey(), List.of(h.getValue().asText())));
        }
        return headers;
    }

    private static String text(RunContext runContext, Property<String> property) throws IllegalVariableEvaluationException {
        return runContext.render(property).as(String.class).filter(s -> !s.isEmpty()).orElse(null);
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Status of the last page", description = "When the first page is refused: its status, and the answer in body.")
        private final int code;
        @Schema(title = "Headers of the last page, names in lower case")
        private final Map<String, List<String>> headers;
        @Schema(title = "All items, as the text of a JSON list")
        private final String body;
        private final int pages;
        private final int items;
    }
}
