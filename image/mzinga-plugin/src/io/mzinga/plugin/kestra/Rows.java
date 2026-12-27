package io.mzinga.plugin.kestra;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Makes a table of a list of records. Each row gets all columns: Kestra's converters take the columns of the first
 * record, and then put the values of the others under the wrong ones. They also guess types, so this names them.
 */
final class Rows {
    enum Format { CSV, EXCEL, PARQUET, XML }

    /** Longer numbers lose digits in Excel, and in a Parquet double. */
    private static final int MAX_DIGITS = 15;
    static final ObjectMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .nodeFactory(JsonNodeFactory.withExactBigDecimals(true)).build();

    final Set<String> columns = new LinkedHashSet<>();
    private final List<ObjectNode> records = new ArrayList<>();

    Rows(String json) throws IOException {
        JsonNode root = json == null || json.isBlank() ? null : JSON.readTree(json);
        if (root != null && root.isObject()) {
            add(root);
        } else if (root != null && root.isArray()) {
            root.forEach(this::add);
        } else if (root != null && !root.isNull()) {
            throw notRecords();
        }
    }

    private void add(JsonNode record) {
        if (!(record instanceof ObjectNode object)) {
            throw notRecords();
        }
        records.add(object);
        object.fieldNames().forEachRemaining(columns::add);
    }

    private static IllegalArgumentException notRecords() {
        return new IllegalArgumentException("A table needs an object or a list of objects.");
    }

    int size() {
        return records.size();
    }

    void csv(Writer out, char separator) throws IOException {
        if (columns.isEmpty()) {
            return;
        }
        line(out, separator, new ArrayList<>(columns));
        for (ObjectNode record : records) {
            List<String> cells = new ArrayList<>();
            for (String column : columns) {
                cells.add(text(record.get(column)));
            }
            line(out, separator, cells);
        }
    }

    private static void line(Writer out, char separator, List<String> cells) throws IOException {
        for (int i = 0; i < cells.size(); i++) {
            String cell = cells.get(i);
            boolean quoted = cell.indexOf(separator) >= 0 || cell.indexOf('"') >= 0 || cell.indexOf('\n') >= 0
                || cell.indexOf('\r') >= 0 || !cell.equals(cell.strip()) || cells.size() == 1 && cell.isEmpty();
            out.write(i == 0 ? "" : String.valueOf(separator));
            out.write(quoted ? '"' + cell.replace("\"", "\"\"") + '"' : cell);
        }
        out.write("\r\n");
    }

    private static String text(JsonNode value) {
        return isEmpty(value) ? "" : value.isNumber() ? value.decimalValue().toPlainString()
            : value.isValueNode() ? value.asText() : value.toString();
    }

    private static boolean isEmpty(JsonNode value) {
        return value == null || value.isNull();
    }

    /** One JSON object per line, for Kestra's Excel converter. */
    void forExcel(Writer out) throws IOException {
        need();
        for (ObjectNode record : records) {
            ObjectNode row = JSON.createObjectNode();
            for (String column : columns) {
                JsonNode value = record.get(column);
                row.set(column, isEmpty(value) ? null : value.isBoolean() || value.isNumber() && isShort(value)
                    ? value : TextNode.valueOf(text(value)));
            }
            out.write(row.toString());
            out.write('\n');
        }
    }

    private static boolean isShort(JsonNode number) {
        return number.decimalValue().stripTrailingZeros().precision() <= MAX_DIGITS;
    }

    /** One JSON object per line, for Kestra's XML converter, which writes names and characters that XML can't have. */
    void forXml(Writer out) throws IOException {
        for (ObjectNode record : records) {
            out.write(forXml(record).toString());
            out.write('\n');
        }
    }

    private static JsonNode forXml(JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            Set<String> taken = new LinkedHashSet<>();
            for (var field : value.properties()) {
                String base = field.getKey().replaceAll("[^\\p{L}\\p{Nd}_.-]", "_").replaceFirst("^(?![\\p{L}_])", "_");
                String name = base;
                for (int i = 2; !taken.add(name); i++) {
                    name = base + "_" + i;
                }
                result.set(name, forXml(field.getValue()));
            }
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            value.forEach(item -> result.add(forXml(item)));
            return result;
        }
        return value.isTextual() ? TextNode.valueOf(value.asText().replaceAll("[\\p{Cc}&&[^\t\n\r]]|[\uFFFE\uFFFF]", "")) : value;
    }

    /** Writes one JSON object per line, and returns the Avro schema for Kestra's Parquet converter. */
    String forParquet(Writer out) throws IOException {
        need();
        Set<String> taken = new LinkedHashSet<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, String> types = new LinkedHashMap<>();
        ObjectNode schema = JSON.createObjectNode().put("type", "record").put("name", "row");
        ArrayNode fields = schema.putArray("fields");
        for (String column : columns) {
            // Only these are possible in a name.
            String base = column.replaceAll("[^A-Za-z0-9_]", "_").replaceFirst("^(?=[0-9]|$)", "_");
            String name = base;
            for (int i = 2; !taken.add(name); i++) {
                name = base + "_" + i;
            }
            String type = typeOf(column);
            names.put(column, name);
            types.put(column, type);
            ObjectNode field = fields.addObject().put("name", name);
            field.putArray("type").add("null").add(type);
            field.putNull("default");
        }
        for (ObjectNode record : records) {
            ObjectNode row = JSON.createObjectNode();
            for (String column : columns) {
                JsonNode value = record.get(column);
                row.set(names.get(column), isEmpty(value) ? null
                    : types.get(column).equals("string") ? TextNode.valueOf(text(value)) : value);
            }
            out.write(row.toString());
            out.write('\n');
        }
        return schema.toString();
    }

    private String typeOf(String column) {
        boolean isBoolean = true;
        boolean isLong = true;
        boolean isDouble = true;
        boolean isAny = false;
        for (ObjectNode record : records) {
            JsonNode value = record.get(column);
            if (isEmpty(value)) {
                continue;
            }
            isAny = true;
            isBoolean &= value.isBoolean();
            isLong &= value.isIntegralNumber() && value.canConvertToLong();
            isDouble &= value.isNumber() && isShort(value);
        }
        return !isAny ? "string" : isBoolean ? "boolean" : isLong ? "long" : isDouble ? "double" : "string";
    }

    private void need() {
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("There are no records, so the file would have no columns.");
        }
    }
}
