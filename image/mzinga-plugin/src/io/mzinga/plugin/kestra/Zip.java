package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    title = "Put files in a zip file.",
    description = "A name that is there twice gets a number."
)
@Plugin(examples = @Example(full = true, title = "Two files", code = """
    id: zip
    namespace: company.team
    tasks:
      - id: write
        type: io.kestra.plugin.core.storage.Write
        content: hello
      - id: zip
        type: io.mzinga.plugin.kestra.Zip
        files: '[{"name": "a.txt", "uri": "{{ outputs.write.uri }}"}]'
    """))
public class Zip extends Task implements RunnableTask<Zip.Output> {
    @Schema(title = "JSON: a list of files, each with name and uri")
    @NotNull
    private Property<String> files;

    @Schema(title = "The task fails when all files together are larger", description = "In bytes.")
    @Builder.Default
    private Property<Long> maxSize = Property.ofValue(TaskFiles.MAX_SIZE);

    @Override
    public Output run(RunContext runContext) throws Exception {
        List<Zips.Entry> entries = new ArrayList<>();
        for (JsonNode file : Rows.JSON.readTree(runContext.render(files).as(String.class).orElse("[]"))) {
            entries.add(new Zips.Entry(file.path("name").asText("file"), file.path("uri").asText("")));
        }
        Path target = runContext.workingDir().createTempFile();
        try (OutputStream out = Files.newOutputStream(target)) {
            Zips.write(entries, uri -> TaskFiles.open(runContext, uri), out,
                runContext.render(maxSize).as(Long.class).orElseThrow());
        }
        long size = Files.size(target);
        return Output.builder().uri(TaskFiles.store(runContext, target, "files.zip")).size(size).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final URI uri;
        private final Long size;
    }
}
