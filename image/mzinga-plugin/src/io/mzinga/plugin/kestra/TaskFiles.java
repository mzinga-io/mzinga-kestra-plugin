package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.JsonNode;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Files in the storage of a run, for the tasks. */
final class TaskFiles {
    static final long MAX_SIZE = 100_000_000;

    private TaskFiles() {}

    static InputStream open(RunContext runContext, String uri) throws IOException {
        if (uri == null || !uri.startsWith("kestra://")) {
            throw new IllegalArgumentException("Not a file of this run: " + UpsertClient.shorten(String.valueOf(uri)));
        }
        return runContext.storage().getFile(URI.create(uri));
    }

    /** Only the end of the name is kept: every letter of the address is then safe. */
    static URI store(RunContext runContext, Path file, String name) throws IOException {
        String extension = FileNames.extension(name);
        return runContext.storage().putFile(file.toFile(), UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension));
    }

    /** @return the reason, for the output error, unless the task has to fail */
    static String finalError(RuntimeException e, boolean fail) {
        if (fail) {
            throw e;
        }
        return String.valueOf(e.getMessage());
    }

    static String text(RunContext runContext, Property<String> property) throws IllegalVariableEvaluationException {
        return runContext.render(property).as(String.class).filter(s -> !s.isEmpty()).orElse(null);
    }

    static Map<String, List<String>> headers(String json) throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        if (json != null && !json.isBlank()) {
            JsonNode root = Rows.JSON.readTree(json);
            if (!root.isObject()) {
                throw new IllegalArgumentException("headers: a JSON object is needed");
            }
            root.properties().forEach(h -> headers.put(h.getKey(), List.of(h.getValue().asText())));
        }
        return headers;
    }
}
