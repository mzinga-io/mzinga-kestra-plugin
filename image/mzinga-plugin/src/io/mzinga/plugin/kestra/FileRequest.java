package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.FileEntity;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Send files to an API, or save its answer as a file.",
    description = "For what the HTTP tasks of Kestra don't do: a file as the whole body, a form whose fields can have any letter, and a limit for the size of the answer. The task fails on network errors and on answers that can succeed later (408, 409, 425, 429 and 5xx): add a retry. What a server refuses for good is in code and body. Redirects are not followed."
)
@Plugin(examples = @Example(full = true, title = "Upload a file", code = """
    id: upload
    namespace: company.team
    tasks:
      - id: write
        type: io.kestra.plugin.core.storage.Write
        content: hello
      - id: upload
        type: io.mzinga.plugin.kestra.FileRequest
        uri: https://api.example.com/documents
        method: POST
        form: '{"title": "Hello", "file": {"name": "hello.txt", "uri": "{{ outputs.write.uri }}"}}'
    """))
public class FileRequest extends Task implements RunnableTask<FileRequest.Output> {
    private static final long MAX_TEXT = 20_000_000;
    private static final Set<Integer> TEMPORARY = Set.of(408, 409, 425, 429);

    @NotNull
    private Property<String> uri;

    @Builder.Default
    private Property<String> method = Property.ofValue("GET");

    @Schema(title = "Headers, as a JSON object")
    @ToString.Exclude
    private Property<String> headers;

    @Schema(title = "JSON object: a form with files", description = """
        Each value is a text or a file: an object with uri, name and, if known, type. A list sends the field \
        several times.""")
    private Property<String> form;

    @Schema(title = "JSON object: a file as the whole body", description = "With uri, name and, if known, type.")
    private Property<String> file;

    @Schema(title = "The body as text, when there is no form or file")
    private Property<String> body;

    @Builder.Default
    private Property<String> contentType = Property.ofValue("application/json");

    @Schema(title = "Save the answer as a file")
    @Builder.Default
    private Property<Boolean> saveAnswer = Property.ofValue(false);

    @Schema(title = "Temporary statuses, such as 409, that don't fail the task")
    private Property<List<Integer>> acceptedStatuses;

    @Schema(title = "The task fails when the answer is larger", description = "In bytes.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(TaskFiles.MAX_SIZE);

    @Schema(title = "Fail when a later attempt can't succeed either", description = "When false, see the output error.")
    @Builder.Default
    private Property<Boolean> failOnRefusal = Property.ofValue(true);

    @Schema(title = "Options of the HTTP client, such as the authentication")
    @ToString.Exclude
    private HttpConfiguration options;

    @Override
    public Output run(RunContext runContext) throws Exception {
        try {
            return send(runContext);
        } catch (RuntimeException e) {
            return Output.builder().error(TaskFiles.finalError(e, runContext.render(failOnRefusal).as(Boolean.class).orElse(true))).build();
        }
    }

    private Output send(RunContext runContext) throws Exception {
        URI address = URI.create(runContext.render(uri).as(String.class).orElseThrow());
        String verb = runContext.render(method).as(String.class).orElse("GET").toUpperCase(Locale.ROOT);
        boolean asFile = runContext.render(saveAnswer).as(Boolean.class).orElse(false);
        long max = asFile ? runContext.render(maxSize).as(Long.class).orElseThrow() : MAX_TEXT;
        List<Integer> accepted = runContext.render(acceptedStatuses).asList(Integer.class);
        HttpConfiguration configuration = (options == null ? HttpConfiguration.builder() : options.toBuilder())
            .allowFailed(Property.ofValue(true)).followRedirects(Property.ofValue(false)).build();
        Path target = runContext.workingDir().createTempFile();
        AtomicReference<Output.OutputBuilder> answer = new AtomicReference<>();
        try (HttpClient http = new HttpClient(runContext, configuration)) {
            http.request(HttpRequest.of(address, verb, content(runContext, verb), TaskFiles.headers(TaskFiles.text(runContext, headers))), response -> {
                try {
                    answer.set(read(runContext, address, response, asFile, max, target));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (HttpClientException e) {
            throw new IOException(e.getMessage());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        Output output = answer.get().build();
        if (output.code >= 500 || TEMPORARY.contains(output.code) && !accepted.contains(output.code)) {
            throw new IOException("The server can't answer now: " + UpsertClient.message(output.code,
                String.valueOf(output.body == null ? "" : output.body).getBytes(StandardCharsets.UTF_8)));
        }
        return output;
    }

    private Output.OutputBuilder read(RunContext runContext, URI address, HttpResponse<InputStream> response, boolean asFile,
                                      long max, Path target) throws IOException {
        int code = response.getStatus().getCode();
        Map<String, List<String>> received = new HashMap<>();
        response.getHeaders().map().forEach((name, values) -> received.put(name.toLowerCase(Locale.ROOT), values));
        Output.OutputBuilder output = Output.builder().code(code).headers(received);
        InputStream content = response.getBody() == null ? InputStream.nullInputStream() : response.getBody();
        if (!asFile || code >= 300) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            Streams.copy(content, bytes, max, "The answer");
            String type = received.getOrDefault("content-type", List.of("")).get(0);
            return output.body(new String(bytes.toByteArray(), FileText.charsetOf(type)));
        }
        long size;
        try (OutputStream out = Files.newOutputStream(target)) {
            size = Streams.copy(content, out, max, "The answer");
        }
        String fileName = Answers.fileName(received.getOrDefault("content-disposition", List.of("")).get(0), address.getPath());
        String type = received.getOrDefault("content-type", List.of("")).get(0).replaceFirst(";.*", "").trim();
        return output.uri(TaskFiles.store(runContext, target, fileName)).name(fileName).size(size)
            .contentType(type.isEmpty() ? FileNames.typeOf(fileName) : type);
    }

    private HttpRequest.RequestBody content(RunContext runContext, String verb) throws Exception {
        String fields = TaskFiles.text(runContext, form);
        String whole = TaskFiles.text(runContext, file);
        String text = TaskFiles.text(runContext, body);
        if (fields == null && whole == null) {
            return text == null || verb.equals("GET") ? null : HttpRequest.StringRequestBody.builder().content(text)
                .contentType(runContext.render(contentType).as(String.class).orElse("application/json"))
                .charset(StandardCharsets.UTF_8).build();
        }
        Path content = runContext.workingDir().createTempFile();
        try (OutputStream out = Files.newOutputStream(content)) {
            if (whole != null) {
                JsonNode one = Rows.JSON.readTree(whole);
                copy(runContext, one, out);
                return new FileBody(content, type(one));
            }
            JsonNode root = Rows.JSON.readTree(fields);
            if (!root.isObject()) {
                throw new IllegalArgumentException("form: a JSON object is needed");
            }
            Multipart multipart = new Multipart(out);
            for (var field : root.properties()) {
                for (JsonNode value : field.getValue().isArray() ? field.getValue() : List.of(field.getValue())) {
                    if (isFile(value)) {
                        try (InputStream in = TaskFiles.open(runContext, value.path("uri").asText())) {
                            multipart.file(field.getKey(), name(value), type(value), in);
                        }
                    } else if (!value.isNull()) {
                        multipart.field(field.getKey(), value.isValueNode() ? value.asText() : value.toString());
                    }
                }
            }
            multipart.end();
            return new FileBody(content, multipart.contentType());
        }
    }

    private static void copy(RunContext runContext, JsonNode file, OutputStream out) throws IOException {
        try (InputStream in = TaskFiles.open(runContext, file.path("uri").asText())) {
            in.transferTo(out);
        }
    }

    private static boolean isFile(JsonNode value) {
        return value.path("uri").asText("").startsWith("kestra://");
    }

    private static String name(JsonNode file) {
        return FileNames.safe(file.path("name").asText(null), "file");
    }

    private static String type(JsonNode file) {
        return file.path("type").asText("").isBlank() ? FileNames.typeOf(name(file)) : file.path("type").asText();
    }

    /** Has a length, which servers such as S3 need, and can be sent again. */
    static final class FileBody extends HttpRequest.RequestBody {
        private final Path path;
        private final String type;

        FileBody(Path path, String type) {
            this.path = path;
            this.type = type;
        }

        @Override
        public HttpEntity to() {
            return new FileEntity(path.toFile(), ContentType.parse(type));
        }

        @Override
        public Object getContent() {
            return path;
        }

        @Override
        public Charset getCharset() {
            return null;
        }

        @Override
        public String getContentType() {
            return type;
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final int code;
        @Schema(title = "Names in lower case")
        private final Map<String, List<String>> headers;
        @Schema(title = "The answer as text, when it isn't saved as a file")
        private final String body;
        @Schema(title = "The answer as a file")
        private final URI uri;
        private final String name;
        private final String contentType;
        private final Long size;
        @Schema(title = "Why it can't succeed")
        private final String error;
    }
}
