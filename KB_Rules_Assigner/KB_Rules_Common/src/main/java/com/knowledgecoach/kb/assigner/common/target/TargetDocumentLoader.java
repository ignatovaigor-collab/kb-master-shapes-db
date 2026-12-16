package com.knowledgecoach.kb.assigner.common.target;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Purpose: reads an enriched target JSON (processor output) into tables and objects, dropping any answer key.
 * Place: used by every stage that needs the target; moved unchanged in behavior from the Studio's TargetDocumentLoader.
 * Contract: table ordinals follow visible HTML order, so Word-only support tables never shift T1, T2, ...
 * Verification: TargetDocumentLoaderTest; parity with the Studio's profiles through the parent-ranking parity run.
 */
public final class TargetDocumentLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern SPACE = Pattern.compile("\\s+");

    private TargetDocumentLoader() {}

    /** One profile per visible table, with the label shortened to 150 characters as the Studio does. */
    public static List<TargetTableProfile> tableProfiles(Path source, String sourceTitle) throws Exception {
        return profiles(load(source, sourceTitle));
    }

    public static List<TargetTableProfile> profiles(TargetDocument target) {
        List<TargetTableProfile> result = new ArrayList<>();
        for (TargetTable table : target.tables()) {
            int columns = 0;
            int cells = 0;
            int controls = 0;
            StringBuilder text = new StringBuilder();
            for (TargetRow row : table.rows()) {
                columns = Math.max(columns, row.cells().size());
                cells += row.cells().size();
                for (TargetCell cell : row.cells()) {
                    controls += cell.controls().size();
                    if (cell.text() != null && !cell.text().isBlank()) {
                        if (text.length() > 0) text.append(' ');
                        text.append(cell.text());
                    }
                }
            }
            String label = table.headerSignature();
            if (label == null || label.isBlank()) label = "Table " + table.ordinal();
            result.add(new TargetTableProfile(table.ordinal(), table.id(), summarize(label, "Table " + table.ordinal()),
                    table.rows().size(), columns, cells, controls, normalize(text.toString())));
        }
        return List.copyOf(result);
    }

    public static TargetDocument load(Path source, String sourceTitle) throws Exception {
        Path path = source.toAbsolutePath().normalize();
        JsonNode parsed = MAPPER.readTree(path.toFile());
        if (!(parsed instanceof ObjectNode root)) throw new IllegalArgumentException("Target must be a JSON object: " + path);
        ObjectNode sanitized = root.deepCopy();
        boolean removed = sanitized.remove("ground_truth_rules") != null;
        JsonNode document = root.path("document");
        String storedId = text(document, "id");
        String fileCode = stripSuffix(path.getFileName().toString(), "_enriched.json");
        String code = storedId != null && storedId.matches("[A-Za-z]{2,6}-[A-Za-z0-9.-]+")
                ? storedId : fileCode;
        String title = first(sourceTitle, inferTitle(path));
        String landlord = text(document, "landlord_uri");
        String formUri = text(document, "form_uri");
        List<TargetTable> canonicalTables = new ArrayList<>(canonicalTables(root.path("objects")));
        Map<String, String> canonicalByCms = canonicalTableCmsIds(root.path("objects"));
        HtmlTables htmlTables = htmlTables(root.path("html_objects"), canonicalByCms, canonicalTables.size());
        List<TargetTable> tables = visibleHtmlTables(canonicalTables, htmlTables);
        List<TargetObject> objects = targetObjects(root.path("objects"), root.path("html_objects"));
        return new TargetDocument(code, title, landlord, formUri, path.toString(), sha256(path),
                MAPPER.writeValueAsString(sanitized), List.copyOf(tables), objects, removed);
    }

    private static List<TargetObject> targetObjects(JsonNode canonical, JsonNode html) {
        List<TargetObject> result = new ArrayList<>();
        appendTargetObjects(result, canonical, "CANONICAL", "type", "order_index", "text");
        appendTargetObjects(result, html, "HTML", "tag", "document_order", "node_value");
        return List.copyOf(result);
    }

    private static void appendTargetObjects(
            List<TargetObject> result, JsonNode array, String layer,
            String typeField, String sequenceField, String textField) {
        if (!array.isArray()) return;
        int fallback = 0;
        for (JsonNode node : array) {
            String id = text(node, "id");
            if (id == null) continue;
            String type = text(node, typeField);
            if (type == null) type = "unknown";
            if ("HTML".equals(layer)) type = "html:" + type.toLowerCase(Locale.ROOT);
            Integer table = nullableInteger(node, "table_ordinal");
            Integer row = nullableInteger(node, "row_ordinal");
            Integer cell = nullableInteger(node, "cell_ordinal");
            result.add(new TargetObject(id, type, layer,
                    integer(node, sequenceField, ++fallback), table, row, cell,
                    normalize(first(text(node, textField), text(node, "text")))));
        }
    }

    private static List<TargetTable> canonicalTables(JsonNode array) {
        if (!array.isArray()) return List.of();
        Map<String, Node> nodes = new LinkedHashMap<>();
        Map<String, List<Node>> children = new HashMap<>();
        int sequence = 0;
        for (JsonNode json : array) {
            Node node = new Node();
            node.id = text(json, "id");
            node.type = text(json, "type");
            node.parent = text(json, "parent_id");
            node.order = integer(json, "order_index", ++sequence);
            node.text = text(json, "text");
            node.json = json;
            if (node.id == null) continue;
            nodes.put(node.id, node);
            if (node.parent != null) children.computeIfAbsent(node.parent, ignored -> new ArrayList<>()).add(node);
        }
        children.values().forEach(rows -> rows.sort(Comparator.comparingInt(value -> value.order)));
        List<Node> roots = nodes.values().stream().filter(row -> "table".equals(row.type))
                .sorted(Comparator.comparingInt(row -> row.order)).toList();
        List<TargetTable> result = new ArrayList<>();
        int position = 0;
        for (Node table : roots) {
            List<Node> rows = nodes.values().stream()
                    .filter(row -> isRow(row.type) && table.id.equals(nearest(row, nodes, Set.of("table"))))
                    .sorted(Comparator.comparingInt(row -> row.order)).toList();
            List<TargetRow> targetRows = new ArrayList<>();
            for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                Node row = rows.get(rowIndex);
                List<Node> cells = nodes.values().stream()
                        .filter(cell -> isCell(cell.type) && row.id.equals(nearest(cell, nodes,
                                Set.of("table_row", "tablerow"))))
                        .sorted(Comparator.comparingInt(cell -> cell.order)).toList();
                List<TargetCell> targetCells = new ArrayList<>();
                for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                    Node cell = cells.get(cellIndex);
                    List<TargetControl> controls = canonicalControls(cell.json);
                    String cellText = normalize(first(cell.text, collectText(cell.id, children)));
                    targetCells.add(new TargetCell(cell.id, rowIndex + 1, cellIndex + 1,
                            span(cell.json, "row_span", "rowSpan"),
                            span(cell.json, "column_span", "colSpan"), cellText,
                            cellControlSignature(controls), List.copyOf(controls)));
                }
                targetRows.add(new TargetRow(row.id, rowIndex + 1, "", List.copyOf(targetCells)));
            }
            result.add(buildTable(table.id, ++position, "CANONICAL", depth(table, nodes, "table"), targetRows));
        }
        return result;
    }

    private static HtmlTables htmlTables(JsonNode html, Map<String, String> canonicalByCms, int offset) {
        if (!html.isArray()) return new HtmlTables(List.of(), Map.of());
        Map<String, Node> nodes = new LinkedHashMap<>();
        Map<String, List<Node>> children = new HashMap<>();
        int sequence = 0;
        for (JsonNode json : html) {
            Node node = new Node();
            node.id = text(json, "id");
            String tag = text(json, "tag");
            node.type = tag == null ? text(json, "node_name") : tag.toLowerCase(Locale.ROOT);
            node.parent = text(json, "parent_id");
            node.order = integer(json, "document_order", ++sequence);
            node.text = text(json, "node_value");
            node.json = json;
            if (node.id == null) continue;
            nodes.put(node.id, node);
            if (node.parent != null) children.computeIfAbsent(node.parent, ignored -> new ArrayList<>()).add(node);
        }
        children.values().forEach(rows -> rows.sort(Comparator.comparingInt(value -> value.order)));
        List<Node> tables = nodes.values().stream().filter(row -> "table".equals(row.type))
                .sorted(Comparator.comparingInt(row -> row.order)).toList();
        List<TargetTable> result = new ArrayList<>();
        Map<String, TargetTable> aligned = new LinkedHashMap<>();
        int position = offset;
        for (Node table : tables) {
            List<Node> rows = nodes.values().stream()
                    .filter(row -> "tr".equals(row.type) && table.id.equals(nearest(row, nodes, Set.of("table"))))
                    .sorted(Comparator.comparingInt(row -> row.order)).toList();
            List<TargetRow> targetRows = new ArrayList<>();
            for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                Node row = rows.get(rowIndex);
                List<Node> cells = nodes.values().stream()
                        .filter(cell -> ("td".equals(cell.type) || "th".equals(cell.type))
                                && row.id.equals(nearest(cell, nodes, Set.of("tr"))))
                        .sorted(Comparator.comparingInt(cell -> cell.order)).toList();
                List<TargetCell> targetCells = new ArrayList<>();
                for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                    Node cell = cells.get(cellIndex);
                    List<TargetControl> controls = htmlControls(cell.id, children);
                    targetCells.add(new TargetCell(cell.id, rowIndex + 1, cellIndex + 1,
                            attributeInt(cell.json, "rowspan", 1), attributeInt(cell.json, "colspan", 1),
                            normalize(collectText(cell.id, children)), cellControlSignature(controls),
                            List.copyOf(controls)));
                }
                targetRows.add(new TargetRow(row.id, rowIndex + 1, "", List.copyOf(targetCells)));
            }
            TargetTable built = buildTable(table.id, ++position, "HTML", depth(table, nodes, "table"), targetRows);
            String cms = text(table.json.path("attributes"), "id");
            String canonicalId = cms == null ? null : canonicalByCms.get(cms);
            if (canonicalId == null) result.add(built); else aligned.put(canonicalId, built);
        }
        return new HtmlTables(List.copyOf(result), Map.copyOf(aligned));
    }

    private static TargetTable buildTable(
            String id, int ordinal, String layer, int depth, List<TargetRow> inputRows) {
        String header = "";
        for (TargetRow row : inputRows) {
            List<String> values = row.cells().stream().map(TargetCell::text).filter(value -> !value.isBlank()).toList();
            if (!values.isEmpty()) { header = String.join(" | ", values); break; }
        }
        List<TargetRow> rows = new ArrayList<>();
        for (TargetRow row : inputRows) {
            boolean controls = row.cells().stream().anyMatch(cell -> !cell.controls().isEmpty());
            String role = row.ordinal() == 1 && !header.isBlank() ? "HEADER" : controls ? "INPUT" : "BODY";
            rows.add(new TargetRow(row.id(), row.ordinal(), role, row.cells()));
        }
        StringBuilder structure = new StringBuilder("rows=").append(rows.size()).append(';');
        int maxColumns = 0;
        List<Integer> widths = new ArrayList<>();
        for (TargetRow row : rows) {
            maxColumns = Math.max(maxColumns, row.cells().size());
            widths.add(row.cells().size());
            structure.append('[');
            for (TargetCell cell : row.cells()) structure.append(cell.rowSpan()).append('x')
                    .append(cell.columnSpan()).append(',');
            structure.append(']');
        }
        String schema = "rows=" + rows.size() + ";maxColumns=" + maxColumns + ";rowWidths=" + widths;
        StringBuilder text = new StringBuilder();
        List<String> tableControls = new ArrayList<>();
        List<String> optionSets = new ArrayList<>();
        for (TargetRow row : rows) {
            for (TargetCell cell : row.cells()) {
                text.append(normalize(cell.text())).append('\u001f');
                if (!cell.controls().isEmpty()) {
                    tableControls.add(row.ordinal() + ":" + cell.cellOrdinal() + "=" + cell.controlSignature());
                    for (TargetControl control : cell.controls()) {
                        if (!control.options().isEmpty()) optionSets.add(String.join("|", control.options()));
                    }
                }
            }
            text.append('\u001e');
        }
        String control = tableControls.isEmpty() ? "none"
                : "sha256:" + sha256Text(String.join("|", tableControls));
        String options = optionSets.isEmpty() ? "none"
                : "sha256:" + sha256Text(String.join("\u001e", optionSets));
        String hierarchy = "tableDepth=" + depth + ";rowHierarchy=" + rows.size();
        String normalized = "sha256:" + sha256Text(structure + "\n" + header + "\n" + control + "\n" + hierarchy);
        String rowTypes = rows.stream().map(TargetRow::role).reduce((a, b) -> a + "|" + b).orElse("none");
        return new TargetTable(id, ordinal, layer, depth, normalized, structure.toString(), schema,
                header, "sha256:" + sha256Text(text.toString()), control, null, options, hierarchy,
                rowTypes, List.copyOf(rows), Map.of(), Map.of());
    }

    /**
     * Runtime coordinates follow visible HTML table order. Word-only support tables remain in the
     * canonical object graph for semantic evidence but must not shift T1, T2, ... target IDs.
     */
    private static List<TargetTable> visibleHtmlTables(
            List<TargetTable> canonicalTables, HtmlTables htmlTables) {
        Map<String, TargetTable> canonicalById = new LinkedHashMap<>();
        for (TargetTable table : canonicalTables) canonicalById.put(table.id(), table);
        Map<String, String> canonicalIdByHtmlId = new LinkedHashMap<>();
        for (Map.Entry<String, TargetTable> entry : htmlTables.alignedByCanonicalId.entrySet())
            canonicalIdByHtmlId.put(entry.getValue().id(), entry.getKey());

        List<TargetTable> htmlOrder = new ArrayList<>(htmlTables.unaligned);
        htmlOrder.addAll(htmlTables.alignedByCanonicalId.values());
        htmlOrder.sort(Comparator.comparingInt(TargetTable::ordinal).thenComparing(TargetTable::id));
        if (htmlOrder.isEmpty()) return List.copyOf(canonicalTables);

        List<TargetTable> visible = new ArrayList<>();
        int ordinal = 0;
        for (TargetTable html : htmlOrder) {
            String canonicalId = canonicalIdByHtmlId.get(html.id());
            TargetTable canonical = canonicalId == null ? null : canonicalById.get(canonicalId);
            TargetTable combined = canonical == null ? html : supplement(canonical, html);
            visible.add(withOrdinal(combined, ++ordinal));
        }
        return List.copyOf(visible);
    }

    private static TargetTable withOrdinal(TargetTable table, int ordinal) {
        return new TargetTable(table.id(), ordinal, table.sourceLayer(), table.tableDepth(),
                table.normalizedSignature(), table.structuralSignature(), table.schemaSignature(),
                table.headerSignature(), table.textSignature(), table.controlSignature(),
                table.alternateControlSignature(), table.optionSetSignature(),
                table.hierarchySignature(), table.rowTypeSignature(), table.rows(),
                table.supplementalCells(), table.supplementalRows());
    }

    private static Map<String, String> canonicalTableCmsIds(JsonNode canonical) {
        Map<String, String> result = new LinkedHashMap<>();
        if (!canonical.isArray()) return result;
        for (JsonNode node : canonical) {
            if (!"table".equals(text(node, "type"))) continue;
            String cms = text(node.path("html_enrichment"), "cms_id");
            String id = text(node, "id");
            if (cms != null && id != null) result.put(cms, id);
        }
        return result;
    }

    private static TargetTable supplement(TargetTable canonical, TargetTable html) {
        Map<String, TargetCell> cells = new LinkedHashMap<>();
        Map<Integer, String> rows = new LinkedHashMap<>();
        for (TargetRow row : html.rows()) {
            rows.put(row.ordinal(), row.id());
            for (TargetCell cell : row.cells()) cells.put(row.ordinal() + ":" + cell.cellOrdinal(), cell);
        }
        String control = canonical.controlSignature();
        String alternateControl = html.controlSignature().equals(control)
                ? null : html.controlSignature();
        String options = "none".equals(html.optionSetSignature())
                ? canonical.optionSetSignature() : html.optionSetSignature();
        String normalized = "sha256:" + sha256Text(canonical.structuralSignature() + "\n"
                + canonical.headerSignature() + "\n" + control + "\n"
                + canonical.hierarchySignature());
        return new TargetTable(canonical.id(), canonical.ordinal(), canonical.sourceLayer(),
                canonical.tableDepth(), normalized, canonical.structuralSignature(),
                canonical.schemaSignature(), canonical.headerSignature(), canonical.textSignature(),
                control, alternateControl, options, canonical.hierarchySignature(),
                canonical.rowTypeSignature(), canonical.rows(), Map.copyOf(cells), Map.copyOf(rows));
    }

    private static List<TargetControl> canonicalControls(JsonNode cell) {
        JsonNode input = cell.path("html_enrichment").path("input_control");
        if (!input.isObject()) return List.of();
        String type = first(text(input, "type"), "text");
        List<String> options = new ArrayList<>();
        JsonNode values = input.path("options");
        if (values.isArray()) for (JsonNode value : values) options.add(value.asText());
        String optionSignature = options.isEmpty() ? null : sha256Text(String.join("\u001f", options));
        return List.of(new TargetControl(type, optionSignature, List.copyOf(options)));
    }

    private static List<TargetControl> htmlControls(String root, Map<String, List<Node>> children) {
        List<Node> descendants = new ArrayList<>();
        collectNodes(root, children, descendants);
        List<TargetControl> result = new ArrayList<>();
        for (Node node : descendants) {
            if (!("input".equals(node.type) || "select".equals(node.type))) continue;
            JsonNode attributes = node.json.path("attributes");
            String type = controlType(node.type, attributes);
            List<String> options = new ArrayList<>();
            if ("select".equals(node.type)) {
                List<Node> optionNodes = new ArrayList<>();
                collectNodes(node.id, children, optionNodes);
                for (Node option : optionNodes) if ("option".equals(option.type)) {
                    options.add(first(text(option.json.path("attributes"), "value"),
                            normalize(collectText(option.id, children))));
                }
            }
            String signature = options.isEmpty() ? null : sha256Text(String.join("\u001f", options));
            result.add(new TargetControl(type, signature, List.copyOf(options)));
        }
        return result;
    }

    private static String cellControlSignature(List<TargetControl> controls) {
        if (controls.isEmpty()) return "none";
        return controls.stream().map(control -> control.type() + ":"
                        + (control.optionSignature() == null ? "" : control.optionSignature()))
                .sorted().reduce((a, b) -> a + "|" + b).orElse("none");
    }

    private static String controlType(String tag, JsonNode attributes) {
        if ("select".equals(tag)) {
            return attributes.has("multiple") || "true".equalsIgnoreCase(text(attributes, "data-multiple"))
                    ? "multiSelect" : "singleSelect";
        }
        String type = first(text(attributes, "type"), "text");
        if (attributes.has("data-target")) return "target";
        String css = first(text(attributes, "class"), "").toLowerCase(Locale.ROOT);
        if (attributes.has("data-signoff") || css.contains("sign-off") || css.contains("signoff")) return "signoff";
        return type;
    }

    private static String nearest(Node start, Map<String, Node> nodes, Set<String> types) {
        Node cursor = start;
        Set<String> visited = new LinkedHashSet<>();
        while (cursor != null) {
            if (!visited.add(cursor.id)) throw new IllegalArgumentException("Cycle in target object graph: " + cursor.id);
            if (types.contains(cursor.type)) return cursor.id;
            cursor = cursor.parent == null ? null : nodes.get(cursor.parent);
        }
        return null;
    }

    private static int depth(Node table, Map<String, Node> nodes, String tableType) {
        int result = 0;
        Node cursor = table.parent == null ? null : nodes.get(table.parent);
        Set<String> visited = new HashSet<>();
        while (cursor != null) {
            if (!visited.add(cursor.id)) throw new IllegalArgumentException("Cycle in target hierarchy");
            if (tableType.equals(cursor.type)) result++;
            cursor = cursor.parent == null ? null : nodes.get(cursor.parent);
        }
        return result;
    }

    private static String collectText(String root, Map<String, List<Node>> children) {
        StringBuilder result = new StringBuilder();
        collectText(root, children, result);
        return result.toString();
    }

    private static void collectText(String root, Map<String, List<Node>> children, StringBuilder result) {
        for (Node child : children.getOrDefault(root, List.of())) {
            if (child.text != null && !child.text.isBlank()) {
                if (result.length() > 0) result.append(' ');
                result.append(child.text);
            }
            collectText(child.id, children, result);
        }
    }

    private static void collectNodes(String root, Map<String, List<Node>> children, List<Node> result) {
        for (Node child : children.getOrDefault(root, List.of())) {
            result.add(child);
            collectNodes(child.id, children, result);
        }
    }

    private static boolean isRow(String type) { return "table_row".equals(type) || "tablerow".equals(type); }
    private static boolean isCell(String type) { return "table_cell".equals(type) || "tablecell".equals(type); }

    private static int span(JsonNode node, String direct, String property) {
        int value = integer(node, direct, -1);
        if (value < 1) value = integer(node.path("properties"), property, -1);
        return value < 1 ? 1 : value;
    }

    private static int attributeInt(JsonNode node, String name, int fallback) {
        String value = text(node.path("attributes"), name);
        try { return value == null ? fallback : Integer.parseInt(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static int integer(JsonNode node, String name, int fallback) {
        JsonNode value = node.path(name);
        return value.isNumber() ? value.asInt() : fallback;
    }

    private static Integer nullableInteger(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isNumber() ? value.asInt() : null;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node == null ? null : node.get(name);
        return value == null || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
    }

    private static String inferTitle(Path path) {
        String value = path.toString().toLowerCase(Locale.ROOT);
        if (value.contains("compilation")) return "Compilations";
        if (value.contains("preparation")) return "Preparations";
        if (value.contains("review")) return "Reviews";
        return "Audit";
    }

    private static String stripSuffix(String value, String suffix) {
        return value.endsWith(suffix) ? value.substring(0, value.length() - suffix.length()) : value;
    }

    static String normalize(String value) {
        return value == null ? "" : SPACE.matcher(value).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }

    private static String summarize(String value, String fallback) {
        String text = value == null ? "" : SPACE.matcher(value).replaceAll(" ").trim();
        if (text.isBlank()) return fallback;
        return text.length() <= 150 ? text : text.substring(0, 147) + "...";
    }

    private static String sha256Text(String value) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value));
        return result.toString();
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static final class Node {
        String id;
        String type;
        String parent;
        int order;
        String text;
        JsonNode json;
    }

    private record HtmlTables(List<TargetTable> unaligned,
                              Map<String, TargetTable> alignedByCanonicalId) {}
}
