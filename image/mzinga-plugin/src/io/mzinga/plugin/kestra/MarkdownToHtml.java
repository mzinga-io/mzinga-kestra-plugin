package io.mzinga.plugin.kestra;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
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
    title = "Convert Markdown to HTML.",
    description = "Knows tables. HTML tags in the text are shown as text, and links that run code are emptied."
)
@Plugin(examples = @Example(full = true, title = "A short text", code = """
    id: markdown
    namespace: company.team
    tasks:
      - id: html
        type: io.mzinga.plugin.kestra.MarkdownToHtml
        text: "# Hello"
    """))
public class MarkdownToHtml extends Task implements RunnableTask<MarkdownToHtml.Output> {
    @Schema(title = "The Markdown text")
    @NotNull
    private Property<String> text;

    @Override
    public Output run(RunContext runContext) throws Exception {
        return Output.builder().html(Markdown.toHtml(runContext.render(text).as(String.class).orElse(""))).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        private final String html;
    }
}
