package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.nio.file.Path;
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
    title = "Read the file of a Mzinga document.",
    description = "Copies the file to the storage of the run, with the rights of the API client. The task fails on network errors and on answers that can succeed later: add a retry."
)
@Plugin(examples = @Example(full = true, title = "Read one file", code = """
    id: read_file
    namespace: company.team
    tasks:
      - id: read
        type: io.mzinga.plugin.kestra.ReadFile
        url: https://mzinga.example.com
        apiKey: "{{ secret('MZINGA_API_KEY') }}"
        collection: files
        documentId: 64f0c0ffee0000000000abcd
        retry: {type: exponential, interval: PT1S, maxInterval: PT30S, maxAttempts: 25}
    """))
public class ReadFile extends Task implements RunnableTask<ReadFile.Output> {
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

    @Schema(title = "ID of the document")
    @NotNull
    private Property<String> documentId;

    @Schema(title = "Fail when a later attempt can't succeed either", description = "When false, see the output error.")
    @Builder.Default
    private Property<Boolean> failOnRefusal = Property.ofValue(true);

    @Schema(title = "Longest time for one call")
    @Builder.Default
    private Property<Duration> requestTimeout = Property.ofValue(Duration.ofMinutes(5));

    @Schema(title = "The task fails when the file is larger", description = "In bytes.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(TaskFiles.MAX_SIZE);

    @Override
    public Output run(RunContext runContext) throws Exception {
        Path target = runContext.workingDir().createTempFile();
        FileClient.Result result;
        boolean fail = runContext.render(failOnRefusal).as(Boolean.class).orElse(true);
        try (FileClient mzinga = new FileClient(runContext.render(url).as(String.class).orElseThrow(),
            runContext.render(apiKey).as(String.class).orElseThrow(),
            runContext.render(requestTimeout).as(Duration.class).orElseThrow())) {
            result = mzinga.read(runContext.render(collection).as(String.class).orElseThrow(),
                runContext.render(documentId).as(String.class).orElse(null), target,
                runContext.render(maxSize).as(Long.class).orElseThrow());
        } catch (IllegalStateException | IllegalArgumentException e) {
            result = FileClient.Result.refused(TaskFiles.finalError(e, fail));
        }
        if (result.error() != null) {
            if (fail) {
                throw new IllegalStateException(result.error());
            }
            return Output.builder().error(result.error()).build();
        }
        runContext.logger().info("{}, {} bytes", result.name(), result.size());
        return Output.builder().uri(TaskFiles.store(runContext, target, result.name())).name(result.name())
            .contentType(result.type()).size(result.size()).document(result.document().toString()).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final URI uri;
        private final String name;
        private final String contentType;
        private final Long size;
        @Schema(title = "The document, as JSON")
        private final String document;
        @Schema(title = "Why it can't succeed")
        private final String error;
    }
}
