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
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    title = "Take the files out of a zip file.",
    description = "Fails when there are more than 1000 files, or when they are too large."
)
@Plugin(examples = @Example(full = true, title = "All files", code = """
    id: unzip
    namespace: company.team
    inputs: [{id: archive, type: FILE}]
    tasks:
      - id: unzip
        type: io.mzinga.plugin.kestra.Unzip
        from: "{{ inputs.archive }}"
    """))
public class Unzip extends Task implements RunnableTask<Unzip.Output> {
    @Schema(title = "The zip file, in the storage of the run")
    @NotNull
    private Property<String> from;

    @Schema(title = "The task fails when all files together are larger", description = "In bytes.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(TaskFiles.MAX_SIZE);

    @Override
    public Output run(RunContext runContext) throws Exception {
        List<Map<String, Object>> files = new ArrayList<>();
        long max = runContext.render(maxSize).as(Long.class).orElseThrow();
        try (InputStream in = TaskFiles.open(runContext, runContext.render(from).as(String.class).orElse(null))) {
            Zips.read(in, (name, content, left) -> {
                Path target = runContext.workingDir().createTempFile();
                long size;
                try (OutputStream out = Files.newOutputStream(target)) {
                    size = Streams.copy(content, out, left, max, "The content of the zip file");
                }
                files.add(Map.of("name", name, "uri", TaskFiles.store(runContext, target, name).toString(),
                    "type", FileNames.typeOf(name), "size", size));
            }, max);
        }
        return Output.builder().files(Rows.JSON.writeValueAsString(files)).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "JSON: a list of files, each with name, uri, type and size")
        private final String files;
    }
}
