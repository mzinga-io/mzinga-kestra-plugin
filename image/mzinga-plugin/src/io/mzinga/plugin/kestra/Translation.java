package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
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
    title = "Take the texts of a Mzinga document that need a translation, or save the translated ones.",
    description = "TEXTS gives the texts in batches; SAVE takes them back with the units of the first answer. "
        + "Safe to repeat. Needs Mzinga 2.5. The task fails on network errors and on answers that can succeed later "
        + "(408, 409, 425, 429 and 5xx): add a retry."
)
@Plugin(examples = @Example(full = true, title = "The texts to translate into Italian", code = """
    id: texts
    namespace: company.team
    tasks:
      - id: texts
        type: io.mzinga.plugin.kestra.Translation
        operation: TEXTS
        url: https://mzinga.example.com
        apiKey: "{{ secret('MZINGA_API_KEY') }}"
        collection: stories
        request: '{"id": "1", "from": "en", "to": "it"}'
    """))
public class Translation extends Task implements RunnableTask<Translation.Output> {
    @Schema(title = "Address of Mzinga, without /api")
    @NotNull
    private Property<String> url;

    @Schema(title = "Slug of the collection")
    @NotNull
    private Property<String> collection;

    @Schema(title = "Key of a Mzinga API client")
    @NotNull
    @ToString.Exclude
    private Property<String> apiKey;

    @NotNull
    private Property<Operation> operation;

    @Schema(title = "JSON: the document, the languages and, to save, the translated texts")
    @NotNull
    private Property<String> request;

    @Schema(title = "What writes, e.g. pipeline/ID", description = "Mzinga doesn't start a pipeline for its own changes.")
    private Property<String> origin;

    @Schema(title = "Correlation ID of the event that started the run")
    private Property<String> correlationId;

    @Schema(title = "Hops of the event that started the run", description = "Mzinga stops loops with it.")
    private Property<Integer> hops;

    @Schema(title = "Fail when Mzinga refuses for good", description = "When false, see the output error.")
    @Builder.Default
    private Property<Boolean> failOnRefusal = Property.ofValue(true);

    @Schema(title = "Longest time for the call")
    @Builder.Default
    private Property<Duration> requestTimeout = Property.ofValue(Duration.ofSeconds(60));

    @Override
    public Output run(RunContext runContext) throws Exception {
        UpsertClient.Answer answer = UpsertClient.post(
            runContext.render(url).as(String.class).orElseThrow(),
            runContext.render(collection).as(String.class).orElseThrow(),
            runContext.render(operation).as(Operation.class).orElseThrow() == Operation.TEXTS
                ? "translation/texts" : "translation",
            runContext.render(apiKey).as(String.class).orElseThrow(),
            runContext.render(request).as(String.class).orElseThrow(),
            new UpsertClient.Source(runContext.render(origin).as(String.class).orElse(null),
                runContext.render(correlationId).as(String.class).orElse(null),
                runContext.render(hops).as(Integer.class).orElse(null)),
            runContext.render(requestTimeout).as(Duration.class).orElseThrow());
        if (answer.error() != null && runContext.render(failOnRefusal).as(Boolean.class).orElse(true)) {
            throw new IllegalStateException(answer.error());
        }
        return Output.builder().answer(answer.body()).error(answer.error()).build();
    }

    public enum Operation { TEXTS, SAVE }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "What Mzinga answered, as JSON text")
        private final String answer;
        @Schema(title = "Why Mzinga refused, if it did")
        private final String error;
    }
}
