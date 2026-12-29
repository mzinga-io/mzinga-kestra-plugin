package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.io.InputStream;
import java.time.Duration;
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
    title = "Save a file as a document of a Mzinga collection.",
    description = "Creates a document, or replaces the file of one. With an idempotency key it is safe to repeat: the same key gives the first document again. The task fails on network errors and on answers that can succeed later: add a retry."
)
@Plugin(examples = @Example(full = true, title = "Save a report", code = """
    id: save_file
    namespace: company.team
    tasks:
      - id: write
        type: io.kestra.plugin.core.storage.Write
        content: hello
      - id: save
        type: io.mzinga.plugin.kestra.SaveFile
        url: https://mzinga.example.com
        apiKey: "{{ secret('MZINGA_API_KEY') }}"
        collection: files
        from: "{{ outputs.write.uri }}"
        name: hello.txt
        data: '{"title": "Hello"}'
        idempotencyKey: "{{ execution.id }}"
        retry: {type: exponential, interval: PT1S, maxInterval: PT30S, maxAttempts: 25}
    """))
public class SaveFile extends Task implements RunnableTask<SaveFile.Output> {
    @Schema(title = "Address of Mzinga, without /api")
    @NotNull
    private Property<String> url;

    @Schema(title = "Key of a Mzinga API client")
    @NotNull
    @ToString.Exclude
    private Property<String> apiKey;

    @Schema(title = "Slug of a collection with files")
    @NotNull
    private Property<String> collection;

    @Schema(title = "The file, in the storage of the run")
    @NotNull
    private Property<String> from;

    @Schema(title = "Name of the file")
    @NotNull
    private Property<String> name;

    @Schema(title = "Its type", description = "Default: the usual one for the end of the name.")
    private Property<String> contentType;

    @Schema(title = "JSON: the other fields of the document")
    private Property<String> data;

    @Schema(title = "ID of a document that gets this file instead of its own")
    private Property<String> documentId;

    @Schema(title = "The same key saves only once", description = "1 to 120 letters, digits and . _ : -")
    private Property<String> idempotencyKey;

    @Schema(title = "What writes, e.g. pipeline/ID", description = "Mzinga doesn't start a pipeline for its own changes.")
    private Property<String> origin;

    @Schema(title = "Correlation ID of the event that started the run")
    private Property<String> correlationId;

    @Schema(title = "Hops of the event that started the run", description = "Mzinga stops loops with it.")
    private Property<Integer> hops;

    @Schema(title = "Fail when a later attempt can't succeed either", description = "When false, see the output error.")
    @Builder.Default
    private Property<Boolean> failOnRefusal = Property.ofValue(true);

    @Schema(title = "Longest time for one call")
    @Builder.Default
    private Property<Duration> requestTimeout = Property.ofValue(Duration.ofMinutes(5));

    @Override
    public Output run(RunContext runContext) throws Exception {
        String fileName = FileNames.safe(runContext.render(name).as(String.class).orElse(null), "file");
        FileClient.Result result;
        boolean fail = runContext.render(failOnRefusal).as(Boolean.class).orElse(true);
        try (FileClient mzinga = new FileClient(runContext.render(url).as(String.class).orElseThrow(),
                runContext.render(apiKey).as(String.class).orElseThrow(),
                runContext.render(requestTimeout).as(Duration.class).orElseThrow());
             InputStream content = TaskFiles.open(runContext, runContext.render(from).as(String.class).orElse(null))) {
            result = mzinga.save(runContext.render(collection).as(String.class).orElseThrow(),
                runContext.render(documentId).as(String.class).orElse(null),
                runContext.render(data).as(String.class).orElse(null), fileName,
                runContext.render(contentType).as(String.class).filter(t -> !t.isBlank()).orElse(FileNames.typeOf(fileName)),
                content, runContext.workingDir().createTempFile(),
                runContext.render(idempotencyKey).as(String.class).orElse(null),
                new UpsertClient.Source(runContext.render(origin).as(String.class).orElse(null),
                    runContext.render(correlationId).as(String.class).orElse(null),
                    runContext.render(hops).as(Integer.class).orElse(null)));
        } catch (IllegalStateException | IllegalArgumentException e) {
            result = FileClient.Result.refused(TaskFiles.finalError(e, fail));
        }
        if (result.error() != null && fail) {
            throw new IllegalStateException(result.error());
        }
        return Output.builder().document(result.error() == null ? result.document().toString() : null)
            .error(result.error()).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "ID and file of the document, as JSON")
        private final String document;
        @Schema(title = "Why it can't succeed")
        private final String error;
    }
}
