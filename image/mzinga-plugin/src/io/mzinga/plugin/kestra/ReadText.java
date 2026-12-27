package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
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
    title = "Read a file as text.",
    description = "For the content of a file in the next task. The task fails when the content is too large."
)
@Plugin(examples = @Example(full = true, title = "Read a JSON file", code = """
    id: read_text
    namespace: company.team
    tasks:
      - id: write
        type: io.kestra.plugin.core.storage.Write
        content: '{"a": 1}'
      - id: read
        type: io.mzinga.plugin.kestra.ReadText
        from: "{{ outputs.write.uri }}"
        as: JSON
    """))
public class ReadText extends Task implements RunnableTask<ReadText.Output> {
    enum As { TEXT, JSON, JSON_LINES, BASE64 }

    @Schema(title = "The file, in the storage of the run")
    @NotNull
    private Property<String> from;

    @Schema(title = "What the output is", description = """
        TEXT: the text. JSON: the same, after a check. JSON_LINES: a list, from a file with one value per line. \
        BASE64: any file, encoded.""")
    @Builder.Default
    private Property<As> as = Property.ofValue(As.TEXT);

    @Builder.Default
    private Property<String> charset = Property.ofValue("UTF-8");

    @Schema(title = "The task fails when the file is larger", description = "In bytes.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(5_000_000L);

    @Override
    public Output run(RunContext runContext) throws Exception {
        long max = runContext.render(maxSize).as(Long.class).orElseThrow();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = TaskFiles.open(runContext, runContext.render(from).as(String.class).orElse(null))) {
            Streams.copy(in, bytes, max, "The content of the file");
        }
        return Output.builder().text(FileText.read(bytes.toByteArray(), runContext.render(as).as(As.class).orElseThrow(),
            Charset.forName(runContext.render(charset).as(String.class).orElse("UTF-8")))).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final String text;
    }
}
