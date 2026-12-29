package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.Locale;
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
    title = "Write records to a Mzinga collection.",
    description = "Creates, updates or deletes records by external ID, so it is safe to repeat. The collection needs "
        + "custom.externalIdField in its definition. With byId it changes records by their Mzinga ID, and never creates "
        + "one. The task fails on network errors and on answers that can succeed "
        + "later (408, 409, 425, 429 and 5xx): add a retry. Set failOnRefusal to false to tell those apart from "
        + "records that Mzinga refuses for good."
)
@Plugin(examples = @Example(full = true, title = "Write one contact", code = """
    id: write_contact
    namespace: company.team
    tasks:
      - id: write
        type: io.mzinga.plugin.kestra.Upsert
        url: https://mzinga.example.com
        apiKey: "{{ secret('MZINGA_API_KEY') }}"
        collection: contacts
        records: '{"code": "C-1", "name": "Ann"}'
        idempotencyKey: "{{ execution.id }}"
        retry: {type: exponential, interval: PT1S, maxInterval: PT30S, maxAttempts: 25}
    """))
public class Upsert extends Task implements RunnableTask<Upsert.Output> {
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

    @Schema(title = "JSON: one record or a list", description = "Add \"op\": \"delete\" to a record to delete it.")
    @NotNull
    private Property<String> records;

    @Schema(title = "Language to write", description = "Default: the default language of Mzinga.")
    private Property<String> locale;

    @Schema(title = "Find records by their Mzinga ID, in the field id", description = "Then they are only changed. Needs Mzinga 2.5.")
    @Builder.Default
    private Property<Boolean> byId = Property.ofValue(false);

    @Schema(title = "With byId, in collections with drafts",
        description = "KEEP: published stays published, a draft a draft. DRAFT. PUBLISH: with everything the draft has.")
    @Builder.Default
    private Property<SaveAs> saveAs = Property.ofValue(SaveAs.KEEP);

    @Schema(title = "Same key, same records: written only once", description = "1 to 120 letters, digits and . _ : -")
    private Property<String> idempotencyKey;

    @Schema(title = "What writes, e.g. pipeline/ID", description = "Mzinga doesn't start a pipeline for its own changes.")
    private Property<String> origin;

    @Schema(title = "Correlation ID of the event that started the run")
    private Property<String> correlationId;

    @Schema(title = "Hops of the event that started the run", description = "Mzinga stops loops with it.")
    private Property<Integer> hops;

    @Schema(title = "Fail when Mzinga refuses records for good", description = "When false, see the output error.")
    @Builder.Default
    private Property<Boolean> failOnRefusal = Property.ofValue(true);

    @Schema(title = "Longest time for one call")
    @Builder.Default
    private Property<Duration> requestTimeout = Property.ofValue(Duration.ofSeconds(60));

    @Override
    public Output run(RunContext runContext) throws Exception {
        UpsertClient.Result result = UpsertClient.send(new UpsertClient.Request(
            runContext.render(url).as(String.class).orElseThrow(),
            runContext.render(collection).as(String.class).orElseThrow(),
            runContext.render(apiKey).as(String.class).orElseThrow(),
            runContext.render(records).as(String.class).orElse(null),
            runContext.render(locale).as(String.class).orElse(null),
            runContext.render(byId).as(Boolean.class).orElse(false)
                ? runContext.render(saveAs).as(SaveAs.class).orElse(SaveAs.KEEP).name().toLowerCase(Locale.ROOT) : null,
            runContext.render(idempotencyKey).as(String.class).orElse(null),
            new UpsertClient.Source(runContext.render(origin).as(String.class).orElse(null),
                runContext.render(correlationId).as(String.class).orElse(null),
                runContext.render(hops).as(Integer.class).orElse(null)),
            runContext.render(requestTimeout).as(Duration.class).orElseThrow()));
        runContext.logger().info("created {}, updated {}, deleted {}, not found {}, refused {}, already done {}",
            result.created, result.updated, result.deleted, result.notFound, result.failed, result.repeated);
        if (result.error != null && runContext.render(failOnRefusal).as(Boolean.class).orElse(true)) {
            throw new IllegalStateException(result.error);
        }
        return Output.builder().created(result.created).updated(result.updated).deleted(result.deleted)
            .notFound(result.notFound).failed(result.failed).error(result.error).build();
    }

    public enum SaveAs { KEEP, DRAFT, PUBLISH }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final int created;
        private final int updated;
        private final int deleted;
        private final int notFound;
        private final int failed;
        @Schema(title = "Why Mzinga refused records, if it did")
        private final String error;
    }
}
