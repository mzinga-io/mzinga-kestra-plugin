package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.io.Writer;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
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
    title = "Write a list of records as a table.",
    description = "CSV: writes the file. EXCEL and PARQUET: writes the records with the same columns in each, one JSON object per line, for JsonToIon and then IonToExcel or IonToParquet; an object or list inside a record becomes JSON text. XML: the same for IonToXml, with names that XML allows."
)
@Plugin(examples = @Example(full = true, title = "Records as CSV", code = """
    id: write_rows
    namespace: company.team
    tasks:
      - id: rows
        type: io.mzinga.plugin.kestra.WriteRows
        records: '[{"code": 1, "name": "Ann"}, {"name": "Bob", "city": "Rome"}]'
        format: CSV
    """))
public class WriteRows extends Task implements RunnableTask<WriteRows.Output> {
    @Schema(title = "JSON: a list of objects, or one")
    @NotNull
    private Property<String> records;

    @NotNull
    private Property<Rows.Format> format;

    @Schema(title = "Between two values of a CSV file", description = "One character.")
    @Builder.Default
    private Property<String> separator = Property.ofValue(",");

    @Override
    public Output run(RunContext runContext) throws Exception {
        Rows rows = new Rows(runContext.render(records).as(String.class).orElse(null));
        Rows.Format how = runContext.render(format).as(Rows.Format.class).orElseThrow();
        String between = runContext.render(separator).as(String.class).orElse(",");
        if (between.length() != 1) {
            throw new IllegalArgumentException("separator: one character is needed");
        }
        Path target = runContext.workingDir().createTempFile();
        String schema = null;
        try (Writer out = Files.newBufferedWriter(target)) {
            switch (how) {
                case CSV -> rows.csv(out, between.charAt(0));
                case EXCEL -> rows.forExcel(out);
                case XML -> rows.forXml(out);
                case PARQUET -> schema = rows.forParquet(out);
            }
        }
        long size = Files.size(target);
        return Output.builder().uri(TaskFiles.store(runContext, target, how == Rows.Format.CSV ? "rows.csv" : "rows.json"))
            .rows(rows.size()).size(size).schema(schema).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final URI uri;
        private final Integer rows;
        private final Long size;
        @Schema(title = "PARQUET: the Avro schema for IonToParquet")
        private final String schema;
    }
}
