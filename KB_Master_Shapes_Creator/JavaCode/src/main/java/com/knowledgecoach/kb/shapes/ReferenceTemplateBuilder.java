package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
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
import java.util.TreeMap;
import java.util.TreeSet;

/** SQL-backed Step 11.7 table-shape, anchor, template, denominator and compatibility compiler. */
public final class ReferenceTemplateBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final int BATCH_SIZE = 1_000;

    private ReferenceTemplateBuilder() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceTemplateBuilder [--db <path>] [--build <id>] "
                    + "[--legacy-master-shapes <path>]");
            return;
        }
        Path databasePath = config.database.toAbsolutePath().normalize();
        TemplateResult result;
        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            String buildId = config.buildId == null ? onlyBuildId(databasePath) : config.buildId;
            database.requireMutableBuild(buildId);
            result = database.inTransaction(connection -> buildTemplates(connection, buildId));
            database.checkpointWal();
        }

        Path corpusRoot = databasePath.getParent();
        require(corpusRoot != null, "Database must have a parent directory");
        Path buildRoot = corpusRoot.resolve("staging").resolve(result.buildId);
        Path exportRoot = buildRoot.resolve("exports").resolve("MASTER_SHAPES");
        Path validationRoot = buildRoot.resolve("validation");
        Files.createDirectories(validationRoot);
        exportCompatibility(result, exportRoot, config.legacyMasterShapes != null
                ? config.legacyMasterShapes.toAbsolutePath().normalize()
                : buildRoot.resolve("legacy_master_shapes_not_provided"));

        TemplateManifest manifest = TemplateManifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.status = "REFERENCE_TEMPLATES_COMPLETE";
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        manifest.exportRoot = exportRoot.toString();
        Path manifestPath = validationRoot.resolve("reference_template_manifest.json");
        Path reportPath = validationRoot.resolve("reference_template_report.md");
        MAPPER.writeValue(manifestPath.toFile(), manifest);
        Files.writeString(reportPath, renderReport(manifest), StandardCharsets.UTF_8);

        System.out.println("Reference templates " + manifest.status);
        System.out.println("  build:                 " + result.buildId);
        System.out.println("  table occurrences:     " + result.occurrences.size());
        System.out.println("    canonical:           " + result.canonicalOccurrences);
        System.out.println("    HTML-only:           " + result.htmlOnlyOccurrences);
        System.out.println("  deduplicated shapes:   " + result.shapes.size());
        System.out.println("  anchors:               " + result.anchors.size());
        System.out.println("  shape-rule recipes:    " + result.shapeRules.size());
        System.out.println("  anchor-rule recipes:   " + result.anchorRules.size());
        System.out.println("  table rule parameters: " + result.mappedParameters + " / " + result.tableScopedParameters);
        System.out.println("  validations:           " + result.validations.size() + " passed");
        System.out.println("  export:                " + exportRoot);
        System.out.println("  report:                " + reportPath);
    }

    private static TemplateResult buildTemplates(Connection connection, String buildId) throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Templates can only be rebuilt while the reference build is STAGING");
        TemplateResult result = new TemplateResult();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        Map<Long, DocumentInfo> documents = loadDocuments(connection, buildId);
        int expectedDocuments = BuildManifestExpectations.load(connection, buildId).documents;
        require(documents.size() == expectedDocuments, "Expected " + expectedDocuments
                + " manifest documents; found " + documents.size());
        Map<Long, List<ControlInfo>> controls = loadControls(connection, buildId);
        Map<Long, Long> canonicalToHtml = loadCanonicalToHtmlAlignment(connection, buildId);
        Set<Long> alignedHtmlTables = alignedHtmlTables(connection, buildId);

        for (DocumentInfo document : documents.values()) {
            processDocument(connection, buildId, document, controls,
                    canonicalToHtml, alignedHtmlTables, result);
        }
        groupShapes(result);
        loadRuleParameters(connection, buildId, documents, result);
        calculateRecipes(result);
        clearTemplates(connection, buildId);
        insertTemplates(connection, buildId, result);
        validate(connection, result);
        return result;
    }

    private static Map<Long, DocumentInfo> loadDocuments(Connection connection, String buildId)
            throws Exception {
        Map<Long, DocumentInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT d.document_id, d.source_title, d.form_code, d.landlord_uri, d.form_uri,
                       d.source_path, r.family, d.rule_count
                FROM ref_document d
                JOIN ref_family_route r ON r.build_id=d.build_id
                  AND r.source_title=d.source_title AND r.form_code=d.form_code
                  AND r.route_type IN ('NATIVE_FORM','SHARED_KBCR_FORM','TITLE_SCOPED_AID_FORM')
                WHERE d.build_id=? ORDER BY d.document_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentInfo row = new DocumentInfo();
                    row.documentId = rows.getLong(1);
                    row.sourceTitle = rows.getString(2);
                    row.formCode = rows.getString(3);
                    row.landlordUri = rows.getString(4);
                    row.formUri = rows.getString(5);
                    row.sourcePath = rows.getString(6);
                    row.family = rows.getString(7);
                    row.ruleCount = rows.getLong(8);
                    require(result.put(row.documentId, row) == null,
                            "Duplicate routed document " + row.documentId);
                }
            }
        }
        return result;
    }

    private static Map<Long, List<ControlInfo>> loadControls(Connection connection, String buildId)
            throws Exception {
        Map<Long, ControlInfo> byControl = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT control_pk, object_pk, control_type, original_control_id,
                       option_signature, input_name, input_value_json
                FROM ref_input_control WHERE build_id=? ORDER BY control_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ControlInfo row = new ControlInfo();
                    row.controlPk = rows.getLong(1);
                    row.objectPk = rows.getLong(2);
                    row.controlType = rows.getString(3);
                    row.originalControlId = rows.getString(4);
                    row.optionSignature = rows.getString(5);
                    row.inputName = rows.getString(6);
                    row.inputValueJson = rows.getString(7);
                    byControl.put(row.controlPk, row);
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT control_pk, option_position, option_text, option_value
                FROM ref_input_option WHERE build_id=? ORDER BY control_pk, option_position""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ControlInfo control = byControl.get(rows.getLong(1));
                    if (control != null) control.options.add(new OptionInfo(
                            rows.getInt(2), rows.getString(3), rows.getString(4)));
                }
            }
        }
        Map<Long, List<ControlInfo>> result = new HashMap<>();
        for (ControlInfo control : byControl.values()) {
            result.computeIfAbsent(control.objectPk, ignored -> new ArrayList<>()).add(control);
        }
        return result;
    }

    private static Map<Long, Long> loadCanonicalToHtmlAlignment(Connection connection, String buildId)
            throws SQLException {
        Map<Long, Long> result = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT source_object_pk, target_object_pk
                FROM ref_object_relationship
                WHERE build_id=? AND relationship_type='CANONICAL_HTML_ALIGNMENT'
                  AND source_object_pk IS NOT NULL AND target_object_pk IS NOT NULL
                ORDER BY relationship_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.putIfAbsent(rows.getLong(1), rows.getLong(2));
            }
        }
        return result;
    }

    private static Set<Long> alignedHtmlTables(Connection connection, String buildId) throws SQLException {
        Set<Long> result = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT DISTINCT r.target_object_pk
                FROM ref_object_relationship r
                JOIN ref_document_object c ON c.build_id=r.build_id AND c.object_pk=r.source_object_pk
                JOIN ref_document_object h ON h.build_id=r.build_id AND h.object_pk=r.target_object_pk
                WHERE r.build_id=? AND r.relationship_type='CANONICAL_HTML_ALIGNMENT'
                  AND c.object_type='table' AND h.object_type='html:table'""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.add(rows.getLong(1));
            }
        }
        return result;
    }

    private static void processDocument(
            Connection connection, String buildId, DocumentInfo document,
            Map<Long, List<ControlInfo>> controls, Map<Long, Long> canonicalToHtml,
            Set<Long> alignedHtmlTables, TemplateResult result) throws Exception {
        List<NodeInfo> ordered = new ArrayList<>();
        Map<Long, NodeInfo> byPk = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT object_pk, parent_object_pk, original_cms_id, canonical_id, object_type,
                       source_layer, sequence_index, table_ordinal, row_ordinal, cell_ordinal,
                       row_span, column_span, displayed_text, normalized_text, raw_object_json
                FROM ref_document_object
                WHERE build_id=? AND document_id=?
                ORDER BY source_layer, sequence_index, object_pk""")) {
            statement.setString(1, buildId);
            statement.setLong(2, document.documentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    NodeInfo node = new NodeInfo();
                    node.objectPk = rows.getLong(1);
                    node.parentPk = nullableLong(rows, 2);
                    node.originalCmsId = rows.getString(3);
                    node.canonicalId = rows.getString(4);
                    node.type = rows.getString(5);
                    node.sourceLayer = rows.getString(6);
                    node.sequence = rows.getInt(7);
                    node.tableOrdinal = nullableInt(rows, 8);
                    node.rowOrdinal = nullableInt(rows, 9);
                    node.cellOrdinal = nullableInt(rows, 10);
                    node.rowSpan = nullableInt(rows, 11);
                    node.columnSpan = nullableInt(rows, 12);
                    node.displayedText = rows.getString(13);
                    node.normalizedText = rows.getString(14);
                    node.rawJson = rows.getString(15);
                    ordered.add(node);
                    byPk.put(node.objectPk, node);
                }
            }
        }
        Map<Long, List<NodeInfo>> children = new HashMap<>();
        for (NodeInfo node : ordered) {
            if (node.parentPk != null) children.computeIfAbsent(node.parentPk, ignored -> new ArrayList<>()).add(node);
        }

        Map<Long, Long> htmlToCanonicalTable = new HashMap<>();
        Map<Long, Long> htmlToCanonicalObject = new HashMap<>();
        for (Map.Entry<Long, Long> alignment : canonicalToHtml.entrySet()) {
            NodeInfo canonical = byPk.get(alignment.getKey());
            NodeInfo html = byPk.get(alignment.getValue());
            if (canonical != null && html != null) {
                htmlToCanonicalObject.putIfAbsent(html.objectPk, canonical.objectPk);
                if ("table".equals(canonical.type) && "html:table".equals(html.type)) {
                    htmlToCanonicalTable.putIfAbsent(html.objectPk, canonical.objectPk);
                }
            }
        }

        List<NodeInfo> allTableRoots = new ArrayList<>();
        List<NodeInfo> includedRoots = new ArrayList<>();
        for (NodeInfo node : ordered) {
            if ("table".equals(node.type) || "html:table".equals(node.type)) {
                allTableRoots.add(node);
                if ("table".equals(node.type) || !alignedHtmlTables.contains(node.objectPk)) includedRoots.add(node);
            }
        }

        Map<Long, Long> nearestTable = new HashMap<>();
        Map<Long, Long> nearestRow = new HashMap<>();
        Map<Long, Long> nearestCell = new HashMap<>();
        for (NodeInfo node : ordered) {
            nearestTable.put(node.objectPk, ancestor(node, byPk, Set.of("table", "html:table"), true));
            nearestRow.put(node.objectPk, ancestor(node, byPk, Set.of("table_row", "tablerow", "html:tr"), true));
            nearestCell.put(node.objectPk, ancestor(node, byPk,
                    Set.of("table_cell", "tablecell", "html:td", "html:th"), true));
        }

        Map<Long, List<NodeInfo>> rowsByTable = new HashMap<>();
        Map<Long, List<NodeInfo>> cellsByRow = new HashMap<>();
        Map<Long, Integer> rowPosition = new HashMap<>();
        Map<Long, Integer> cellPosition = new HashMap<>();
        for (NodeInfo node : ordered) {
            if (isRow(node.type)) {
                Long table = nearestTable.get(node.objectPk);
                if (table != null) rowsByTable.computeIfAbsent(table, ignored -> new ArrayList<>()).add(node);
            }
            if (isCell(node.type)) {
                Long row = nearestRow.get(node.objectPk);
                if (row != null) cellsByRow.computeIfAbsent(row, ignored -> new ArrayList<>()).add(node);
            }
        }
        for (List<NodeInfo> rows : rowsByTable.values()) {
            for (int i = 0; i < rows.size(); i++) rowPosition.put(rows.get(i).objectPk, i + 1);
        }
        for (List<NodeInfo> cells : cellsByRow.values()) {
            for (int i = 0; i < cells.size(); i++) cellPosition.put(cells.get(i).objectPk, i + 1);
        }

        Map<Long, TableOccurrence> occurrenceByRoot = new HashMap<>();
        int position = 0;
        for (NodeInfo root : includedRoots) {
            TableOccurrence occurrence = buildOccurrence(document, root, ++position,
                    rowsByTable, cellsByRow, children, byPk, controls, canonicalToHtml);
            result.occurrences.add(occurrence);
            occurrenceByRoot.put(root.objectPk, occurrence);
            if ("CANONICAL".equals(root.sourceLayer)) result.canonicalOccurrences++;
            else result.htmlOnlyOccurrences++;
        }

        for (NodeInfo node : ordered) {
            Long sourceRoot = nearestTable.get(node.objectPk);
            if (sourceRoot == null) continue;
            Long occurrenceRoot = htmlToCanonicalTable.getOrDefault(sourceRoot, sourceRoot);
            TableOccurrence occurrence = occurrenceByRoot.get(occurrenceRoot);
            if (occurrence == null) continue;
            Long rowPk = nearestRow.get(node.objectPk);
            Long cellPk = nearestCell.get(node.objectPk);
            Integer row = rowPk == null ? null : rowPosition.get(rowPk);
            Integer cell = cellPk == null ? null : cellPosition.get(cellPk);
            String level = cell != null ? "CELL" : row != null ? "ROW" : "TABLE";
            result.objectLocations.put(node.objectPk,
                    new ObjectLocation(occurrence, level, row, cell, node.type, node.originalCmsId));
        }
        // Explicit object alignment is more reliable than independently derived HTML coordinates.
        // Override aligned HTML table/row/cell locations with their canonical object's anchor.
        for (Map.Entry<Long, Long> alignment : htmlToCanonicalObject.entrySet()) {
            ObjectLocation canonical = result.objectLocations.get(alignment.getValue());
            if (canonical != null) result.objectLocations.put(alignment.getKey(), canonical);
        }
    }

    private static TableOccurrence buildOccurrence(
            DocumentInfo document, NodeInfo table, int position,
            Map<Long, List<NodeInfo>> rowsByTable, Map<Long, List<NodeInfo>> cellsByRow,
            Map<Long, List<NodeInfo>> children, Map<Long, NodeInfo> byPk,
            Map<Long, List<ControlInfo>> controls,
            Map<Long, Long> canonicalToHtml) throws Exception {
        TableOccurrence occurrence = new TableOccurrence();
        occurrence.key = document.documentId + ":" + table.objectPk;
        occurrence.document = document;
        occurrence.tableObjectPk = table.objectPk;
        occurrence.position = table.tableOrdinal == null ? position : table.tableOrdinal;
        occurrence.sourceLayer = table.sourceLayer;
        occurrence.originalCmsId = table.originalCmsId;
        occurrence.tableDepth = tableDepth(table, byPk);
        List<NodeInfo> rows = rowsByTable.getOrDefault(table.objectPk, List.of());
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            NodeInfo rowNode = rows.get(rowIndex);
            RowInfo row = new RowInfo();
            row.ordinal = rowIndex + 1;
            row.objectPk = rowNode.objectPk;
            List<NodeInfo> cells = cellsByRow.getOrDefault(rowNode.objectPk, List.of());
            for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                NodeInfo cellNode = cells.get(cellIndex);
                CellInfo cell = new CellInfo();
                cell.ordinal = cellIndex + 1;
                cell.objectPk = cellNode.objectPk;
                cell.originalCmsId = cellNode.originalCmsId;
                cell.rowSpan = cellNode.rowSpan == null ? 1 : cellNode.rowSpan;
                cell.columnSpan = cellNode.columnSpan == null ? 1 : cellNode.columnSpan;
                cell.text = cellText(cellNode, children);
                long controlAnchor = cellNode.objectPk;
                if ("CANONICAL".equals(cellNode.sourceLayer)) {
                    controlAnchor = canonicalToHtml.getOrDefault(cellNode.objectPk, cellNode.objectPk);
                }
                cell.controls.addAll(controls.getOrDefault(controlAnchor, List.of()));
                row.cells.add(cell);
            }
            occurrence.rows.add(row);
        }
        occurrence.headerSignature = headerSignature(occurrence);
        occurrence.structuralSignature = structuralSignature(occurrence);
        occurrence.schemaSignature = schemaSignature(occurrence);
        occurrence.textSignature = textSignature(occurrence);
        occurrence.controlSignature = controlSignature(occurrence);
        occurrence.optionSetSignature = optionSetSignature(occurrence);
        occurrence.hierarchySignature = "tableDepth=" + occurrence.tableDepth
                + ";rowHierarchy=" + occurrence.rows.size();
        String normalized = occurrence.structuralSignature + "\n" + occurrence.headerSignature
                + "\n" + occurrence.controlSignature + "\n" + occurrence.hierarchySignature;
        occurrence.normalizedSignature = "sha256:" + sha256Text(normalized);
        assignSemanticRoles(occurrence);
        occurrence.rowTypeSignature = occurrence.rows.stream()
                .map(row -> row.role).reduce((a, b) -> a + "|" + b).orElse("none");
        return occurrence;
    }

    private static Long ancestor(
            NodeInfo start, Map<Long, NodeInfo> byPk, Set<String> types, boolean includeSelf) {
        NodeInfo cursor = includeSelf ? start : (start.parentPk == null ? null : byPk.get(start.parentPk));
        Set<Long> visited = new HashSet<>();
        while (cursor != null) {
            require(visited.add(cursor.objectPk), "Cycle in object graph at " + cursor.objectPk);
            if (types.contains(cursor.type)) return cursor.objectPk;
            cursor = cursor.parentPk == null ? null : byPk.get(cursor.parentPk);
        }
        return null;
    }

    private static boolean isRow(String type) {
        return "table_row".equals(type) || "tablerow".equals(type) || "html:tr".equals(type);
    }

    private static boolean isCell(String type) {
        return "table_cell".equals(type) || "tablecell".equals(type)
                || "html:td".equals(type) || "html:th".equals(type);
    }

    private static int tableDepth(NodeInfo table, Map<Long, NodeInfo> byPk) {
        int depth = 0;
        NodeInfo cursor = table.parentPk == null ? null : byPk.get(table.parentPk);
        Set<Long> visited = new HashSet<>();
        while (cursor != null) {
            require(visited.add(cursor.objectPk), "Cycle while deriving table hierarchy");
            if ("table".equals(cursor.type) || "html:table".equals(cursor.type)) depth++;
            cursor = cursor.parentPk == null ? null : byPk.get(cursor.parentPk);
        }
        return depth;
    }

    private static String cellText(NodeInfo cell, Map<Long, List<NodeInfo>> children) {
        if (cell.normalizedText != null && !cell.normalizedText.isBlank()) return normalize(cell.normalizedText);
        StringBuilder text = new StringBuilder();
        collectText(cell.objectPk, children, text);
        return normalize(text.toString());
    }

    private static void collectText(
            long parentPk, Map<Long, List<NodeInfo>> children, StringBuilder target) {
        for (NodeInfo child : children.getOrDefault(parentPk, List.of())) {
            if (child.normalizedText != null && !child.normalizedText.isBlank()) {
                if (target.length() > 0) target.append(' ');
                target.append(child.normalizedText);
            } else if (child.displayedText != null && !child.displayedText.isBlank()) {
                if (target.length() > 0) target.append(' ');
                target.append(child.displayedText);
            }
            collectText(child.objectPk, children, target);
        }
    }

    private static String headerSignature(TableOccurrence occurrence) {
        for (RowInfo row : occurrence.rows) {
            List<String> values = row.cells.stream().map(cell -> normalize(cell.text))
                    .filter(value -> value != null && !value.isBlank()).toList();
            if (!values.isEmpty()) return String.join(" | ", values);
        }
        return "";
    }

    private static String structuralSignature(TableOccurrence occurrence) {
        StringBuilder result = new StringBuilder("rows=").append(occurrence.rows.size()).append(';');
        for (RowInfo row : occurrence.rows) {
            result.append('[');
            for (CellInfo cell : row.cells) {
                result.append(cell.rowSpan).append('x').append(cell.columnSpan).append(',');
            }
            result.append(']');
        }
        return result.toString();
    }

    private static String schemaSignature(TableOccurrence occurrence) {
        int max = occurrence.rows.stream().mapToInt(row -> row.cells.size()).max().orElse(0);
        return "rows=" + occurrence.rows.size() + ";maxColumns=" + max
                + ";rowWidths=" + occurrence.rows.stream().map(row -> row.cells.size()).toList();
    }

    private static String textSignature(TableOccurrence occurrence) throws Exception {
        StringBuilder result = new StringBuilder();
        for (RowInfo row : occurrence.rows) {
            for (CellInfo cell : row.cells) result.append(normalize(cell.text)).append('\u001f');
            result.append('\u001e');
        }
        return "sha256:" + sha256Text(result.toString());
    }

    private static String controlSignature(TableOccurrence occurrence) throws Exception {
        List<String> values = new ArrayList<>();
        for (RowInfo row : occurrence.rows) {
            for (CellInfo cell : row.cells) {
                if (cell.controls.isEmpty()) continue;
                List<String> controls = cell.controls.stream()
                        .map(control -> control.controlType + ":" + nullToEmpty(control.optionSignature))
                        .sorted().toList();
                values.add(row.ordinal + ":" + cell.ordinal + "=" + String.join(",", controls));
            }
        }
        return values.isEmpty() ? "none" : "sha256:" + sha256Text(String.join("|", values));
    }

    private static String optionSetSignature(TableOccurrence occurrence) throws Exception {
        List<String> values = new ArrayList<>();
        for (RowInfo row : occurrence.rows) {
            for (CellInfo cell : row.cells) {
                for (ControlInfo control : cell.controls) {
                    if (!control.options.isEmpty()) values.add(control.options.stream()
                            .map(option -> first(option.text, option.value, ""))
                            .reduce((a, b) -> a + "|" + b).orElse(""));
                }
            }
        }
        return values.isEmpty() ? "none" : "sha256:" + sha256Text(String.join("\u001e", values));
    }

    private static void assignSemanticRoles(TableOccurrence occurrence) {
        List<String> columns = new ArrayList<>();
        if (!occurrence.rows.isEmpty()) {
            for (CellInfo cell : occurrence.rows.get(0).cells) {
                String header = normalize(cell.text);
                columns.add(header == null || header.isBlank()
                        ? "COLUMN_" + cell.ordinal : "HEADER:" + truncate(header, 120));
            }
        }
        for (RowInfo row : occurrence.rows) {
            boolean controls = row.cells.stream().anyMatch(cell -> !cell.controls.isEmpty());
            row.role = row.ordinal == 1 && !occurrence.headerSignature.isBlank()
                    ? "HEADER" : controls ? "INPUT" : "BODY";
            for (CellInfo cell : row.cells) {
                cell.columnRole = cell.ordinal <= columns.size()
                        ? columns.get(cell.ordinal - 1) : "COLUMN_" + cell.ordinal;
                cell.neighborhoodSignature = neighborhoodSignature(row, cell);
                cell.hierarchySignature = "depth=" + occurrence.tableDepth + ";rowRole=" + row.role;
            }
        }
    }

    private static String neighborhoodSignature(RowInfo row, CellInfo target) {
        String previous = target.ordinal > 1 ? normalize(row.cells.get(target.ordinal - 2).text) : "";
        String next = target.ordinal < row.cells.size() ? normalize(row.cells.get(target.ordinal).text) : "";
        return "prev=" + truncate(nullToEmpty(previous), 80)
                + ";self=" + truncate(nullToEmpty(normalize(target.text)), 80)
                + ";next=" + truncate(nullToEmpty(next), 80);
    }

    private static void groupShapes(TemplateResult result) throws Exception {
        Map<String, ShapeInfo> byKey = new LinkedHashMap<>();
        for (TableOccurrence occurrence : result.occurrences) {
            String key = occurrence.document.family + "\u001f" + occurrence.normalizedSignature;
            ShapeInfo shape = byKey.get(key);
            if (shape == null) {
                shape = new ShapeInfo();
                shape.family = occurrence.document.family;
                shape.sourceTitle = "Shared/KBCR".equals(shape.family)
                        ? null : occurrence.document.sourceTitle;
                shape.normalizedSignature = occurrence.normalizedSignature;
                shape.structuralSignature = occurrence.structuralSignature;
                shape.headerSignature = occurrence.headerSignature;
                shape.controlSignature = occurrence.controlSignature;
                shape.hierarchySignature = occurrence.hierarchySignature;
                shape.shapeId = "shape_" + sha256Text(key).substring(0, 24);
                byKey.put(key, shape);
            }
            occurrence.shape = shape;
            shape.occurrences.add(occurrence);
        }
        result.shapes.addAll(byKey.values());

        for (ShapeInfo shape : result.shapes) {
            Map<String, AnchorInfo> anchors = new LinkedHashMap<>();
            for (TableOccurrence occurrence : shape.occurrences) {
                addAnchor(anchors, occurrence, "TABLE", null, null, null, null);
                for (RowInfo row : occurrence.rows) {
                    addAnchor(anchors, occurrence, "ROW", row.ordinal, null, row.role, null);
                    for (CellInfo cell : row.cells) {
                        addAnchor(anchors, occurrence, "CELL", row.ordinal, cell.ordinal,
                                row.role, cell);
                    }
                }
            }
            for (AnchorInfo anchor : anchors.values()) {
                anchor.shape = shape;
                anchor.anchorId = "anchor_" + sha256Text(shape.shapeId + "|" + anchor.key).substring(0, 24);
                result.anchors.add(anchor);
                shape.anchors.put(anchor.key, anchor);
            }
        }
    }

    private static void addAnchor(
            Map<String, AnchorInfo> anchors, TableOccurrence occurrence,
            String level, Integer row, Integer cell, String rowRole, CellInfo cellInfo) {
        String key = level + ":" + nullToEmpty(row) + ":" + nullToEmpty(cell);
        AnchorInfo anchor = anchors.computeIfAbsent(key, ignored -> {
            AnchorInfo value = new AnchorInfo();
            value.key = key;
            value.level = level;
            value.rowOrdinal = row;
            value.cellOrdinal = cell;
            value.rowRole = rowRole;
            value.columnRole = cellInfo == null ? null : cellInfo.columnRole;
            return value;
        });
        anchor.occurrenceKeys.add(occurrence.key);
        anchor.documentIds.add(occurrence.document.documentId);
        if (cellInfo != null) {
            anchor.textValues.add(nullToEmpty(normalize(cellInfo.text)));
            anchor.controlValues.add(cellControlSignature(cellInfo));
            anchor.neighborhoodValues.add(cellInfo.neighborhoodSignature);
            anchor.hierarchyValues.add(cellInfo.hierarchySignature);
            if (cellInfo.originalCmsId != null) anchor.sampleCmsIds.add(cellInfo.originalCmsId);
        } else if (row != null) {
            anchor.hierarchyValues.add("rowRole=" + rowRole);
        } else {
            anchor.hierarchyValues.add(occurrence.hierarchySignature);
        }
    }

    private static String cellControlSignature(CellInfo cell) {
        if (cell.controls.isEmpty()) return "none";
        return cell.controls.stream()
                .map(control -> control.controlType + ":" + nullToEmpty(control.optionSignature))
                .sorted().reduce((a, b) -> a + "|" + b).orElse("none");
    }

    private static void loadRuleParameters(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents,
            TemplateResult result) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT r.rule_instance_pk, r.document_id, r.rule_id, r.source_rule_instance_id,
                       p.parameter_pk, p.parameter_role, p.parameter_name,
                       p.referenced_object_pk, p.resolution_status,
                       p.raw_parameter_json, r.raw_rule_json
                FROM ref_rule_instance r
                JOIN ref_rule_parameter_group g
                  ON g.build_id=r.build_id AND g.rule_instance_pk=r.rule_instance_pk
                JOIN ref_rule_parameter p ON p.build_id=g.build_id AND p.group_pk=g.group_pk
                WHERE r.build_id=? AND p.referenced_object_pk IS NOT NULL
                ORDER BY r.rule_instance_pk, g.group_position, p.parameter_position""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long objectPk = rows.getLong(8);
                    ObjectLocation location = result.objectLocations.get(objectPk);
                    if (location == null) {
                        result.nonTableReferenceParameters++;
                        continue;
                    }
                    result.tableScopedParameters++;
                    RuleBinding binding = new RuleBinding();
                    binding.ruleInstancePk = rows.getLong(1);
                    binding.document = documents.get(rows.getLong(2));
                    binding.ruleId = rows.getString(3);
                    binding.sourceRuleInstanceId = rows.getString(4);
                    binding.parameterPk = rows.getLong(5);
                    binding.parameterRole = first(rows.getString(6), rows.getString(7), "unspecified");
                    binding.resolutionStatus = rows.getString(9);
                    binding.rawParameterJson = rows.getString(10);
                    binding.rawRuleJson = rows.getString(11);
                    binding.occurrence = location.occurrence();
                    binding.anchorKey = location.level() + ":" + nullToEmpty(location.rowOrdinal())
                            + ":" + nullToEmpty(location.cellOrdinal());
                    ensureSourceAnchor(result, binding.occurrence, location, binding.anchorKey);
                    result.bindings.add(binding);
                    result.mappedParameters++;
                }
            }
        }
    }

    private static void ensureSourceAnchor(
            TemplateResult result, TableOccurrence occurrence, ObjectLocation location,
            String anchorKey) throws Exception {
        ShapeInfo shape = occurrence.shape;
        AnchorInfo anchor = shape.anchors.get(anchorKey);
        if (anchor == null) {
            anchor = new AnchorInfo();
            anchor.key = anchorKey;
            anchor.level = location.level();
            anchor.rowOrdinal = location.rowOrdinal();
            anchor.cellOrdinal = location.cellOrdinal();
            anchor.rowRole = "SOURCE_HTML";
            anchor.columnRole = location.cellOrdinal() == null
                    ? null : "SOURCE_COLUMN_" + location.cellOrdinal();
            anchor.shape = shape;
            anchor.anchorId = "anchor_" + sha256Text(shape.shapeId + "|" + anchorKey).substring(0, 24);
            shape.anchors.put(anchorKey, anchor);
            result.anchors.add(anchor);
            result.sourceOnlyAnchors++;
        }
        anchor.occurrenceKeys.add(occurrence.key);
        anchor.documentIds.add(occurrence.document.documentId);
        anchor.hierarchyValues.add("sourceObjectType=" + location.objectType());
        if (location.originalCmsId() != null) anchor.sampleCmsIds.add(location.originalCmsId());
    }

    private static void calculateRecipes(TemplateResult result) {
        Map<String, ShapeRuleRecipe> shapeRecipes = new LinkedHashMap<>();
        Map<String, AnchorRuleRecipe> anchorRecipes = new LinkedHashMap<>();
        for (RuleBinding binding : result.bindings) {
            ShapeInfo shape = binding.occurrence.shape;
            String shapeKey = shape.shapeId + "\u001f" + binding.ruleId;
            ShapeRuleRecipe shapeRecipe = shapeRecipes.computeIfAbsent(shapeKey, ignored -> {
                ShapeRuleRecipe value = new ShapeRuleRecipe();
                value.shape = shape;
                value.ruleId = binding.ruleId;
                return value;
            });
            shapeRecipe.occurrenceKeys.add(binding.occurrence.key);
            shapeRecipe.ruleInstances.add(binding.ruleInstancePk);
            shapeRecipe.parameterPks.add(binding.parameterPk);
            shapeRecipe.documentIds.add(binding.document.documentId);
            shapeRecipe.forms.add(binding.document.formCode);
            shapeRecipe.titles.add(binding.document.sourceTitle);

            AnchorInfo anchor = shape.anchors.get(binding.anchorKey);
            String anchorKey = anchor.anchorId + "\u001f" + binding.ruleId
                    + "\u001f" + binding.parameterRole;
            AnchorRuleRecipe anchorRecipe = anchorRecipes.computeIfAbsent(anchorKey, ignored -> {
                AnchorRuleRecipe value = new AnchorRuleRecipe();
                value.anchor = anchor;
                value.ruleId = binding.ruleId;
                value.parameterRole = binding.parameterRole;
                return value;
            });
            anchorRecipe.occurrenceKeys.add(binding.occurrence.key);
            anchorRecipe.ruleInstances.add(binding.ruleInstancePk);
            anchorRecipe.parameterPks.add(binding.parameterPk);
            anchorRecipe.documentIds.add(binding.document.documentId);
            anchorRecipe.forms.add(binding.document.formCode);
            anchorRecipe.titles.add(binding.document.sourceTitle);
        }
        result.shapeRules.addAll(shapeRecipes.values());
        result.anchorRules.addAll(anchorRecipes.values());
    }

    private static void clearTemplates(Connection connection, String buildId) throws SQLException {
        for (String table : List.of("ref_cell_anchor_rule", "ref_table_shape_rule",
                "ref_cell_anchor", "ref_table_shape_source", "ref_table_shape")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE build_id=?")) {
                statement.setString(1, buildId);
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'template_%'")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
    }

    private static void insertTemplates(Connection connection, String buildId, TemplateResult result)
            throws Exception {
        insertShapes(connection, buildId, result.shapes);
        insertSources(connection, buildId, result.occurrences);
        insertAnchors(connection, buildId, result.anchors);
        insertShapeRules(connection, buildId, result.shapeRules);
        insertAnchorRules(connection, buildId, result.anchorRules);
    }

    private static void insertShapes(Connection connection, String buildId, List<ShapeInfo> shapes)
            throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_table_shape
                (shape_id,build_id,family,source_title,normalized_signature,structural_signature,
                 header_signature,control_signature,hierarchy_signature,occurrence_count,raw_shape_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)""")) {
            int count = 0;
            for (ShapeInfo shape : shapes) {
                statement.setString(1, shape.shapeId);
                statement.setString(2, buildId);
                statement.setString(3, shape.family);
                setString(statement, 4, shape.sourceTitle);
                statement.setString(5, shape.normalizedSignature);
                statement.setString(6, shape.structuralSignature);
                setString(statement, 7, shape.headerSignature);
                setString(statement, 8, shape.controlSignature);
                setString(statement, 9, shape.hierarchySignature);
                statement.setInt(10, shape.occurrences.size());
                statement.setString(11, shapeJson(shape));
                statement.addBatch();
                if (++count % BATCH_SIZE == 0) statement.executeBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertSources(
            Connection connection, String buildId, List<TableOccurrence> occurrences) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_table_shape_source
                (build_id,shape_id,document_id,table_object_pk,occurrence_position,source_score,raw_source_json)
                VALUES (?,?,?,?,?,?,?)""")) {
            int count = 0;
            for (TableOccurrence occurrence : occurrences) {
                statement.setString(1, buildId);
                statement.setString(2, occurrence.shape.shapeId);
                statement.setLong(3, occurrence.document.documentId);
                statement.setLong(4, occurrence.tableObjectPk);
                statement.setInt(5, occurrence.position);
                statement.setDouble(6, 1.0);
                statement.setString(7, sourceJson(occurrence));
                statement.addBatch();
                if (++count % BATCH_SIZE == 0) statement.executeBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertAnchors(Connection connection, String buildId, List<AnchorInfo> anchors)
            throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_cell_anchor
                (anchor_id,build_id,shape_id,row_role,column_role,table_row_ordinal,
                 table_cell_ordinal,text_signature,control_signature,neighborhood_signature,
                 hierarchy_signature,raw_anchor_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            int count = 0;
            for (AnchorInfo anchor : anchors) {
                statement.setString(1, anchor.anchorId);
                statement.setString(2, buildId);
                statement.setString(3, anchor.shape.shapeId);
                setString(statement, 4, anchor.rowRole);
                setString(statement, 5, anchor.columnRole);
                setInteger(statement, 6, anchor.rowOrdinal);
                setInteger(statement, 7, anchor.cellOrdinal);
                setString(statement, 8, aggregateSignature(anchor.textValues));
                setString(statement, 9, aggregateSignature(anchor.controlValues));
                setString(statement, 10, aggregateSignature(anchor.neighborhoodValues));
                setString(statement, 11, aggregateSignature(anchor.hierarchyValues));
                statement.setString(12, anchorJson(anchor));
                statement.addBatch();
                if (++count % BATCH_SIZE == 0) statement.executeBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertShapeRules(
            Connection connection, String buildId, List<ShapeRuleRecipe> recipes) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_table_shape_rule
                (build_id,shape_id,rule_id,assignment_count,eligible_occurrence_count,
                 assignment_rate,distinct_document_count,distinct_form_count,evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?)""")) {
            int count = 0;
            for (ShapeRuleRecipe recipe : recipes) {
                int assigned = recipe.occurrenceKeys.size();
                int eligible = recipe.shape.occurrences.size();
                statement.setString(1, buildId);
                statement.setString(2, recipe.shape.shapeId);
                statement.setString(3, recipe.ruleId);
                statement.setInt(4, assigned);
                statement.setInt(5, eligible);
                statement.setDouble(6, rate(assigned, eligible));
                statement.setInt(7, recipe.documentIds.size());
                statement.setInt(8, recipe.forms.size());
                statement.setString(9, shapeRuleJson(recipe));
                statement.addBatch();
                if (++count % BATCH_SIZE == 0) statement.executeBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertAnchorRules(
            Connection connection, String buildId, List<AnchorRuleRecipe> recipes) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_cell_anchor_rule
                (build_id,anchor_id,rule_id,parameter_role,assignment_count,
                 eligible_occurrence_count,assignment_rate,distinct_document_count,raw_evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?)""")) {
            int count = 0;
            for (AnchorRuleRecipe recipe : recipes) {
                int assigned = recipe.occurrenceKeys.size();
                int eligible = recipe.anchor.occurrenceKeys.size();
                statement.setString(1, buildId);
                statement.setString(2, recipe.anchor.anchorId);
                statement.setString(3, recipe.ruleId);
                statement.setString(4, recipe.parameterRole);
                statement.setInt(5, assigned);
                statement.setInt(6, eligible);
                statement.setDouble(7, rate(assigned, eligible));
                statement.setInt(8, recipe.documentIds.size());
                statement.setString(9, anchorRuleJson(recipe));
                statement.addBatch();
                if (++count % BATCH_SIZE == 0) statement.executeBatch();
            }
            statement.executeBatch();
        }
    }

    private static String shapeJson(ShapeInfo shape) throws Exception {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schemaVersion", 1);
        json.put("family", shape.family);
        json.put("sourceTitle", shape.sourceTitle);
        json.put("occurrenceCount", shape.occurrences.size());
        json.put("distinctDocuments", shape.occurrences.stream()
                .map(o -> o.document.documentId).collect(java.util.stream.Collectors.toSet()).size());
        json.put("schemaSignatures", shape.occurrences.stream().map(o -> o.schemaSignature).distinct().toList());
        json.put("textSignatures", shape.occurrences.stream().map(o -> o.textSignature).distinct().toList());
        json.put("rowTypeSignatures", shape.occurrences.stream().map(o -> o.rowTypeSignature).distinct().toList());
        json.put("optionSetSignatures", shape.occurrences.stream().map(o -> o.optionSetSignature).distinct().toList());
        json.put("occurrenceKeys", shape.occurrences.stream().map(o -> o.key).toList());
        return MAPPER.writeValueAsString(json);
    }

    private static String sourceJson(TableOccurrence occurrence) throws Exception {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("sourceLayer", occurrence.sourceLayer);
        json.put("sourceTitle", occurrence.document.sourceTitle);
        json.put("formCode", occurrence.document.formCode);
        json.put("family", occurrence.document.family);
        json.put("originalCmsId", occurrence.originalCmsId);
        json.put("schemaSignature", occurrence.schemaSignature);
        json.put("textSignature", occurrence.textSignature);
        json.put("optionSetSignature", occurrence.optionSetSignature);
        json.put("rowTypeSignature", occurrence.rowTypeSignature);
        json.put("tableDepth", occurrence.tableDepth);
        return MAPPER.writeValueAsString(json);
    }

    private static String anchorJson(AnchorInfo anchor) throws Exception {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("anchorLevel", anchor.level);
        json.put("eligibleOccurrenceCount", anchor.occurrenceKeys.size());
        json.put("eligibleOccurrenceKeys", anchor.occurrenceKeys);
        json.put("distinctDocumentCount", anchor.documentIds.size());
        json.put("sampleCmsIds", anchor.sampleCmsIds.stream().limit(10).toList());
        json.put("textVariants", samples(anchor.textValues));
        json.put("controlVariants", samples(anchor.controlValues));
        json.put("neighborhoodVariants", samples(anchor.neighborhoodValues));
        json.put("hierarchyVariants", samples(anchor.hierarchyValues));
        return MAPPER.writeValueAsString(json);
    }

    private static String shapeRuleJson(ShapeRuleRecipe recipe) throws Exception {
        int eligible = recipe.shape.occurrences.size();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("denominatorDefinition", "all occurrences of this exact routed shape");
        json.put("eligibleOccurrences", eligible);
        json.put("assignedOccurrences", recipe.occurrenceKeys.size());
        json.put("negativeOccurrences", eligible - recipe.occurrenceKeys.size());
        json.put("rawRuleInstanceCount", recipe.ruleInstances.size());
        json.put("rawParameterCount", recipe.parameterPks.size());
        json.put("ruleInstancePks", recipe.ruleInstances);
        json.put("parameterPks", recipe.parameterPks);
        json.put("distinctForms", recipe.forms.size());
        json.put("distinctTitles", recipe.titles.size());
        json.put("assignedOccurrenceKeys", recipe.occurrenceKeys);
        return MAPPER.writeValueAsString(json);
    }

    private static String anchorRuleJson(AnchorRuleRecipe recipe) throws Exception {
        int eligible = recipe.anchor.occurrenceKeys.size();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("denominatorDefinition", "occurrences containing this shape-relative anchor");
        json.put("eligibleOccurrences", eligible);
        json.put("assignedOccurrences", recipe.occurrenceKeys.size());
        json.put("negativeOccurrences", eligible - recipe.occurrenceKeys.size());
        json.put("rawRuleInstanceCount", recipe.ruleInstances.size());
        json.put("rawParameterCount", recipe.parameterPks.size());
        json.put("ruleInstancePks", recipe.ruleInstances);
        json.put("parameterPks", recipe.parameterPks);
        json.put("distinctForms", recipe.forms.size());
        json.put("distinctTitles", recipe.titles.size());
        json.put("assignedOccurrenceKeys", recipe.occurrenceKeys);
        return MAPPER.writeValueAsString(json);
    }

    private static void validate(Connection connection, TemplateResult result) throws Exception {
        String buildId = result.buildId;
        long canonicalExpected = scalar(connection, """
                SELECT COUNT(*) FROM ref_document_object
                WHERE build_id=? AND object_type='table' AND source_layer='CANONICAL'""", buildId);
        long htmlExpected = scalar(connection, """
                SELECT COUNT(*) FROM ref_document_object o
                WHERE o.build_id=? AND o.object_type='html:table'
                  AND NOT EXISTS (
                    SELECT 1 FROM ref_object_relationship r
                    JOIN ref_document_object c ON c.build_id=r.build_id
                      AND c.object_pk=r.source_object_pk AND c.object_type='table'
                    WHERE r.build_id=o.build_id
                      AND r.relationship_type='CANONICAL_HTML_ALIGNMENT'
                      AND r.target_object_pk=o.object_pk)""", buildId);
        addValidation(result, "template_canonical_table_census", canonicalExpected,
                result.canonicalOccurrences);
        addValidation(result, "template_unaligned_html_table_census", htmlExpected,
                result.htmlOnlyOccurrences);
        addValidation(result, "template_total_occurrence_census", canonicalExpected + htmlExpected,
                result.occurrences.size());
        addValidation(result, "template_shape_source_census", result.occurrences.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_table_shape_source WHERE build_id=?", buildId));
        addValidation(result, "template_shape_occurrence_denominator", result.occurrences.size(),
                scalar(connection, "SELECT COALESCE(SUM(occurrence_count),0) FROM ref_table_shape WHERE build_id=?", buildId));
        addValidation(result, "template_shape_row_census", result.shapes.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_table_shape WHERE build_id=?", buildId));
        addValidation(result, "template_anchor_row_census", result.anchors.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_cell_anchor WHERE build_id=?", buildId));
        addValidation(result, "template_shape_rule_census", result.shapeRules.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_table_shape_rule WHERE build_id=?", buildId));
        addValidation(result, "template_anchor_rule_census", result.anchorRules.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_cell_anchor_rule WHERE build_id=?", buildId));
        addValidation(result, "template_table_parameter_mapping", result.tableScopedParameters,
                result.mappedParameters);
        addValidation(result, "template_shape_recipe_bounds", 0,
                scalar(connection, """
                    SELECT COUNT(*) FROM ref_table_shape_rule
                    WHERE build_id=? AND (assignment_count>eligible_occurrence_count
                      OR assignment_rate<0 OR assignment_rate>1)""", buildId));
        addValidation(result, "template_anchor_recipe_bounds", 0,
                scalar(connection, """
                    SELECT COUNT(*) FROM ref_cell_anchor_rule
                    WHERE build_id=? AND (assignment_count>eligible_occurrence_count
                      OR assignment_rate<0 OR assignment_rate>1)""", buildId));
        addValidation(result, "template_orphan_sources", 0,
                scalar(connection, """
                    SELECT COUNT(*) FROM ref_table_shape_source s
                    LEFT JOIN ref_table_shape h ON h.build_id=s.build_id AND h.shape_id=s.shape_id
                    WHERE s.build_id=? AND h.shape_id IS NULL""", buildId));
        addValidation(result, "template_foreign_key_check", 0, foreignKeyViolations(connection));

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?, 'PASSED', ?, ?, ?)
                ON CONFLICT(build_id,validation_name) DO UPDATE SET
                  status=excluded.status, expected_count=excluded.expected_count,
                  actual_count=excluded.actual_count, detail_text=excluded.detail_text,
                  validated_at=CURRENT_TIMESTAMP""")) {
            for (ValidationRow validation : result.validations) {
                statement.setString(1, buildId);
                statement.setString(2, validation.name());
                statement.setLong(3, validation.expected());
                statement.setLong(4, validation.actual());
                statement.setString(5, "Step 11.7 transactional reference-template gate");
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void addValidation(
            TemplateResult result, String name, long expected, long actual) {
        require(expected == actual, name + " expected " + expected + " but found " + actual);
        result.validations.add(new ValidationRow(name, expected, actual));
    }

    private static long foreignKeyViolations(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            long count = 0;
            while (rows.next()) count++;
            return count;
        }
    }

    private static void exportCompatibility(
            TemplateResult result, Path exportRoot, Path legacyRoot) throws Exception {
        Path parent = exportRoot.getParent();
        require(parent != null, "Export root must have a parent");
        Path building = parent.resolve(exportRoot.getFileName() + ".templates.building");
        Path previous = parent.resolve(exportRoot.getFileName() + ".templates.previous");

        // Recover a routing export left in the backup location when a prior Windows
        // directory rename was interrupted between the two publication moves.
        if (!Files.exists(exportRoot) && Files.exists(previous)) move(previous, exportRoot);
        deleteTree(building);
        Files.createDirectories(building);
        if (Files.exists(exportRoot)) copyTree(exportRoot, building);

        Map<String, List<TableOccurrence>> collections = new TreeMap<>();
        for (TableOccurrence occurrence : result.occurrences) {
            collections.computeIfAbsent(exportCollection(occurrence), ignored -> new ArrayList<>())
                    .add(occurrence);
        }
        Map<String, Map<String, Set<Long>>> rules = occurrenceRuleInstances(result.bindings);
        List<Map<String, Object>> comparisons = new ArrayList<>();
        for (Map.Entry<String, List<TableOccurrence>> entry : collections.entrySet()) {
            String collection = entry.getKey();
            List<TableOccurrence> occurrences = entry.getValue();
            Path formPath = compatibilityPath(building, collection, "Form");
            Path tablePath = compatibilityPath(building, collection, "Table");
            Path optionPath = compatibilityPath(building, collection, "Option");
            ArrayNode forms = buildFormCompatibility(occurrences, rules);
            ArrayNode tables = buildTableCompatibility(occurrences, rules);
            ArrayNode options = buildOptionCompatibility(occurrences, rules);
            writeJson(formPath, forms);
            writeJson(tablePath, tables);
            writeJson(optionPath, options);
            comparisons.add(comparison(collection, "Form", forms.size(),
                    legacyCompatibilityPath(legacyRoot, collection, "Form")));
            comparisons.add(comparison(collection, "Table", tables.size(),
                    legacyCompatibilityPath(legacyRoot, collection, "Table")));
            comparisons.add(comparison(collection, "Option", options.size(),
                    legacyCompatibilityPath(legacyRoot, collection, "Option")));
        }
        writeJson(building.resolve("Shared").resolve("AID_FormGroups.json"),
                buildAidFormGroups(result.occurrences));

        Path index = building.resolve("_index");
        Files.createDirectories(index);
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("schemaVersion", 1);
        manifest.put("buildId", result.buildId);
        manifest.put("generatedAt", Instant.now().toString());
        manifest.put("source", "SQL relational reference corpus");
        manifest.put("tableOccurrences", result.occurrences.size());
        manifest.put("tableShapes", result.shapes.size());
        manifest.put("cellAnchors", result.anchors.size());
        manifest.put("shapeRuleRecipes", result.shapeRules.size());
        manifest.put("anchorRuleRecipes", result.anchorRules.size());
        manifest.put("mappedRuleParameters", result.mappedParameters);
        manifest.putPOJO("collections", collections.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                        value -> value.getValue().size(), (a, b) -> a, LinkedHashMap::new)));
        writeJson(index.resolve("ReferenceTemplateManifest.json"), manifest);
        writeJson(index.resolve("TemplateCompatibilityComparison.json"), comparisons);

        deleteTree(previous);
        if (Files.exists(exportRoot)) move(exportRoot, previous);
        move(building, exportRoot);
        deleteTree(previous);
    }

    private static String exportCollection(TableOccurrence occurrence) {
        String family = occurrence.document.family;
        if (family.startsWith("Shared/AID_entries")) {
            return "Shared/AID_entries/" + occurrence.document.sourceTitle;
        }
        return family;
    }

    private static Path compatibilityPath(Path root, String collection, String kind) {
        if ("Shared/KBCR".equals(collection)) {
            return root.resolve("Shared").resolve("KBCR_" + compatibilityFile(kind));
        }
        if (collection.startsWith("Shared/AID_entries/")) {
            String title = collection.substring(collection.lastIndexOf('/') + 1);
            return root.resolve("Shared").resolve("AID_entries")
                    .resolve(title + "_" + shortKind(kind) + ".json");
        }
        return root.resolve(collection).resolve(compatibilityFile(kind));
    }

    private static Path legacyCompatibilityPath(Path root, String collection, String kind) {
        return compatibilityPath(root, collection, kind);
    }

    private static String compatibilityFile(String kind) {
        return switch (kind) {
            case "Form" -> "FormRuleMap.json";
            case "Table" -> "TableFingerprintLibrary.json";
            case "Option" -> "OptionSetFingerprintLibrary.json";
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private static String shortKind(String kind) {
        return switch (kind) {
            case "Form" -> "Form";
            case "Table" -> "Table";
            case "Option" -> "Option";
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private static Map<String, Map<String, Set<Long>>> occurrenceRuleInstances(
            List<RuleBinding> bindings) {
        Map<String, Map<String, Set<Long>>> result = new HashMap<>();
        for (RuleBinding binding : bindings) {
            result.computeIfAbsent(binding.occurrence.key, ignored -> new TreeMap<>())
                    .computeIfAbsent(binding.ruleId, ignored -> new LinkedHashSet<>())
                    .add(binding.ruleInstancePk);
        }
        return result;
    }

    private static ArrayNode buildFormCompatibility(
            List<TableOccurrence> occurrences, Map<String, Map<String, Set<Long>>> rules) {
        ArrayNode array = MAPPER.createArrayNode();
        occurrences.stream().sorted(Comparator
                .comparing((TableOccurrence o) -> o.document.formCode)
                .thenComparingInt(o -> o.position).thenComparingLong(o -> o.tableObjectPk))
                .forEach(occurrence -> {
                    ObjectNode row = array.addObject();
                    row.put("formCode", occurrence.document.formCode);
                    row.put("sourceDoc", sourceDoc(occurrence.document));
                    row.put("tableId", first(occurrence.originalCmsId,
                            "object_pk_" + occurrence.tableObjectPk));
                    row.put("position", Math.max(0, occurrence.position - 1));
                    row.put("headerSignature", occurrence.headerSignature);
                    row.putPOJO("tokens", tokens(occurrence.headerSignature));
                    row.putPOJO("ruleIdCounts", ruleCounts(rules.get(occurrence.key)));
                    row.put("shapeId", occurrence.shape.shapeId);
                    row.put("sourceLayer", occurrence.sourceLayer);
                });
        return array;
    }

    private static ArrayNode buildTableCompatibility(
            List<TableOccurrence> occurrences, Map<String, Map<String, Set<Long>>> rules) {
        Map<String, List<TableOccurrence>> groups = new TreeMap<>();
        for (TableOccurrence occurrence : occurrences) {
            groups.computeIfAbsent(occurrence.shape.shapeId, ignored -> new ArrayList<>()).add(occurrence);
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (List<TableOccurrence> group : groups.values()) {
            TableOccurrence sample = group.get(0);
            ObjectNode row = array.addObject();
            row.put("headerSignature", sample.headerSignature);
            row.putPOJO("tokens", tokens(sample.headerSignature));
            row.putPOJO("sourceDocs", group.stream().map(o -> sourceDoc(o.document)).distinct().sorted().toList());
            Map<String, Integer> counts = new TreeMap<>();
            for (TableOccurrence occurrence : group) mergeCounts(counts, ruleCounts(rules.get(occurrence.key)));
            row.putPOJO("ruleIdCounts", counts);
            row.put("shapeId", sample.shape.shapeId);
            row.put("occurrenceCount", group.size());
            row.put("normalizedSignature", sample.normalizedSignature);
        }
        return array;
    }

    private static ArrayNode buildOptionCompatibility(
            List<TableOccurrence> occurrences, Map<String, Map<String, Set<Long>>> rules) {
        Map<String, OptionCompatibility> groups = new TreeMap<>();
        for (TableOccurrence occurrence : occurrences) {
            for (RowInfo row : occurrence.rows) {
                for (CellInfo cell : row.cells) {
                    for (ControlInfo control : cell.controls) {
                        if (control.options.isEmpty()) continue;
                        List<String> options = control.options.stream()
                                .map(option -> first(option.text, option.value, "")).toList();
                        String key = String.join("|", options);
                        OptionCompatibility group = groups.computeIfAbsent(key, ignored ->
                                new OptionCompatibility(key, options, shapeDescriptor(options)));
                        group.sourceDocs.add(sourceDoc(occurrence.document));
                        mergeCounts(group.ruleCounts, ruleCounts(rules.get(occurrence.key)));
                    }
                }
            }
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (OptionCompatibility group : groups.values()) {
            ObjectNode row = array.addObject();
            row.put("optionKey", group.optionKey);
            row.putPOJO("options", group.options);
            row.put("shapeDescriptor", group.shapeDescriptor);
            row.putPOJO("sourceDocs", group.sourceDocs);
            row.putPOJO("ruleIdCounts", group.ruleCounts);
        }
        return array;
    }

    private static ArrayNode buildAidFormGroups(List<TableOccurrence> occurrences) {
        Map<String, Map<String, Integer>> counts = new TreeMap<>();
        for (TableOccurrence occurrence : occurrences) {
            if (!occurrence.document.family.startsWith("Shared/AID_entries")) continue;
            counts.computeIfAbsent(occurrence.document.formCode, ignored -> new TreeMap<>())
                    .merge(occurrence.document.sourceTitle, 1, Integer::sum);
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (Map.Entry<String, Map<String, Integer>> entry : counts.entrySet()) {
            ObjectNode row = array.addObject();
            row.put("formCode", entry.getKey());
            row.putPOJO("tableCountByTitle", entry.getValue());
            row.putNull("avgPairwiseJaccard");
            row.put("verifiedSimilar", false);
            row.put("note", "Informational grouping only; AID remains title scoped by Step 11.6 routing.");
        }
        return array;
    }

    private static Map<String, Object> comparison(
            String collection, String kind, int generatedCount, Path legacyPath) throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("collection", collection);
        result.put("artifact", kind);
        result.put("generatedCount", generatedCount);
        result.put("legacyPath", legacyPath.toString());
        int legacyCount = -1;
        if (Files.isRegularFile(legacyPath)) {
            JsonNode node = MAPPER.readTree(legacyPath.toFile());
            if (node.isArray()) legacyCount = node.size();
        }
        result.put("legacyCount", legacyCount < 0 ? null : legacyCount);
        result.put("countDelta", legacyCount < 0 ? null : generatedCount - legacyCount);
        result.put("comparisonPurpose", "migration diagnostic; equality is not required");
        return result;
    }

    private static String shapeDescriptor(List<String> options) {
        String prefix = null;
        for (String option : options) {
            int close = option.indexOf(')');
            String candidate = option.startsWith("(") && close > 1 ? option.substring(0, close + 1) : "-";
            if (prefix == null) prefix = candidate;
            else if (!prefix.equals(candidate)) { prefix = "-"; break; }
        }
        return (options.size() >= 15 ? "15+" : options.size()) + "|" + nullToEmpty(prefix);
    }

    private static Map<String, Integer> ruleCounts(Map<String, Set<Long>> rules) {
        Map<String, Integer> result = new TreeMap<>();
        if (rules != null) for (Map.Entry<String, Set<Long>> row : rules.entrySet()) {
            result.put(row.getKey(), row.getValue().size());
        }
        return result;
    }

    private static void mergeCounts(Map<String, Integer> target, Map<String, Integer> source) {
        for (Map.Entry<String, Integer> row : source.entrySet()) target.merge(row.getKey(), row.getValue(), Integer::sum);
    }

    private static List<String> tokens(String value) {
        if (value == null || value.isBlank()) return List.of();
        return java.util.Arrays.stream(value.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
                .filter(token -> !token.isBlank()).distinct().sorted().toList();
    }

    private static String sourceDoc(DocumentInfo document) {
        if (document.sourcePath == null) return document.formCode;
        String name = Path.of(document.sourcePath).getFileName().toString();
        return name.replaceFirst("(?i)_enriched\\.json$", "")
                .replaceFirst("(?i)\\.json$", "");
    }

    private static String aggregateSignature(Set<String> values) throws Exception {
        List<String> normalized = values.stream().filter(value -> value != null && !value.isBlank())
                .distinct().sorted().toList();
        if (normalized.isEmpty()) return null;
        if (normalized.size() == 1) return truncate(normalized.get(0), 500);
        return "sha256:" + sha256Text(String.join("\u001e", normalized));
    }

    private static List<String> samples(Set<String> values) {
        return values.stream().filter(value -> value != null && !value.isBlank())
                .sorted().limit(10).map(value -> truncate(value, 500)).toList();
    }

    private static double rate(int numerator, int denominator) {
        return denominator == 0 ? 0.0 : (double) numerator / denominator;
    }

    private static void writeJson(Path path, Object value) throws Exception {
        Files.createDirectories(path.getParent());
        MAPPER.writeValue(path.toFile(), value);
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (var walk = Files.walk(source)) {
            for (Path path : walk.toList()) {
                Path destination = target.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    private static void move(Path source, Path target) throws Exception {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException atomicFailure) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.IOException ordinaryMoveFailure) {
                // Windows can deny a directory rename briefly even on the same
                // volume. The export is versioned staging data, so a copy/delete
                // fallback preserves the completed build and remains recoverable.
                deleteTree(target);
                copyTree(source, target);
                deleteTree(source);
            }
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) deleteWithRetry(path);
        }
    }

    // Windows scanners can hold a freshly written file open for a moment.
    private static void deleteWithRetry(Path path) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.delete(path);
                return;
            } catch (java.io.IOException e) {
                if (attempt == 8) throw e;
                Thread.sleep(150L * attempt);
            }
        }
    }

    private static String renderReport(TemplateManifest row) {
        return """
                # Step 11.7 reference-template build

                - **Build:** `%s`
                - **Status:** `%s`
                - **Completed:** `%s`
                - **Database:** `%s`
                - **Database SHA-256:** `%s`
                - **Compatibility export:** `%s`

                | Measure | Count |
                |---|---:|
                | Documents | %,d |
                | Table occurrences | %,d |
                | Canonical occurrences | %,d |
                | Unaligned HTML-only occurrences | %,d |
                | Deduplicated routed shapes | %,d |
                | Shape-relative anchors | %,d |
                | Source-only HTML anchors preserved | %,d |
                | Shape-rule recipes | %,d |
                | Anchor-rule-parameter recipes | %,d |
                | Table-scoped parameters mapped | %,d / %,d |
                | Non-table referenced parameters retained outside templates | %,d |
                | Validation gates passed | %,d |

                Every physical table occurrence is retained in `ref_table_shape_source` before
                deduplication. Exact routed shapes are stored in `ref_table_shape`; table, row, and
                cell anchors are stored in `ref_cell_anchor`. Rule recipes include explicit eligible,
                assigned, negative, document, form, and title support in SQL and evidence JSON.

                The compatibility JSON files were regenerated from this relational corpus. They are
                migration adapters; SQL is the authoritative source. Step 11.8 will evaluate invariance
                and transfer eligibility. This step does not approve automatic inheritance.
                """.formatted(row.buildId, row.status, row.completedAt, row.databasePath,
                row.databaseSha256, row.exportRoot, row.documents, row.tableOccurrences,
                row.canonicalOccurrences, row.htmlOnlyOccurrences, row.tableShapes,
                row.cellAnchors, row.sourceOnlyAnchors, row.shapeRuleRecipes, row.anchorRuleRecipes,
                row.mappedParameters, row.tableScopedParameters,
                row.nonTableReferenceParameters, row.validationsPassed);
    }

    private static String onlyBuildId(Path database) throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + database.toString().replace('\\', '/') + "?mode=ro");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT build_id FROM ref_build ORDER BY created_at")) {
            require(rows.next(), "No reference build exists");
            String buildId = rows.getString(1);
            require(!rows.next(), "Multiple builds exist; pass --build explicitly");
            return buildId;
        }
    }

    private static String buildStatus(Connection connection, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM ref_build WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Unknown build: " + buildId);
                return rows.getString(1);
            }
        }
    }

    private static long scalar(Connection connection, String sql, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
        }
    }

    private static Integer nullableInt(ResultSet rows, int column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rows, int column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }

    private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.INTEGER);
        else statement.setInt(index, value);
    }

    private static void setString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
    }

    private static String normalize(String value) {
        return value == null ? null : value.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static String truncate(String value, int maximum) {
        if (value == null || value.length() <= maximum) return value;
        return value.substring(0, maximum);
    }

    private static String nullToEmpty(Object value) { return value == null ? "" : value.toString(); }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static String sha256Text(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte b : value) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record ObjectLocation(TableOccurrence occurrence, String level,
                                  Integer rowOrdinal, Integer cellOrdinal,
                                  String objectType, String originalCmsId) {}
    private record OptionInfo(int position, String text, String value) {}
    private record ValidationRow(String name, long expected, long actual) {}

    private static final class DocumentInfo {
        long documentId;
        String sourceTitle;
        String formCode;
        String landlordUri;
        String formUri;
        String sourcePath;
        String family;
        long ruleCount;
    }

    private static final class NodeInfo {
        long objectPk;
        Long parentPk;
        String originalCmsId;
        String canonicalId;
        String type;
        String sourceLayer;
        int sequence;
        Integer tableOrdinal;
        Integer rowOrdinal;
        Integer cellOrdinal;
        Integer rowSpan;
        Integer columnSpan;
        String displayedText;
        String normalizedText;
        String rawJson;
    }

    private static final class ControlInfo {
        long controlPk;
        long objectPk;
        String controlType;
        String originalControlId;
        String optionSignature;
        String inputName;
        String inputValueJson;
        List<OptionInfo> options = new ArrayList<>();
    }

    private static final class RowInfo {
        int ordinal;
        long objectPk;
        String role;
        List<CellInfo> cells = new ArrayList<>();
    }

    private static final class CellInfo {
        int ordinal;
        long objectPk;
        String originalCmsId;
        int rowSpan;
        int columnSpan;
        String text;
        String columnRole;
        String neighborhoodSignature;
        String hierarchySignature;
        List<ControlInfo> controls = new ArrayList<>();
    }

    private static final class TableOccurrence {
        String key;
        DocumentInfo document;
        long tableObjectPk;
        int position;
        String sourceLayer;
        String originalCmsId;
        int tableDepth;
        String headerSignature;
        String structuralSignature;
        String schemaSignature;
        String textSignature;
        String controlSignature;
        String optionSetSignature;
        String rowTypeSignature;
        String hierarchySignature;
        String normalizedSignature;
        ShapeInfo shape;
        List<RowInfo> rows = new ArrayList<>();
    }

    private static final class ShapeInfo {
        String shapeId;
        String family;
        String sourceTitle;
        String normalizedSignature;
        String structuralSignature;
        String headerSignature;
        String controlSignature;
        String hierarchySignature;
        List<TableOccurrence> occurrences = new ArrayList<>();
        Map<String, AnchorInfo> anchors = new LinkedHashMap<>();
    }

    private static final class AnchorInfo {
        String anchorId;
        String key;
        String level;
        ShapeInfo shape;
        String rowRole;
        String columnRole;
        Integer rowOrdinal;
        Integer cellOrdinal;
        Set<String> occurrenceKeys = new LinkedHashSet<>();
        Set<Long> documentIds = new LinkedHashSet<>();
        Set<String> textValues = new LinkedHashSet<>();
        Set<String> controlValues = new LinkedHashSet<>();
        Set<String> neighborhoodValues = new LinkedHashSet<>();
        Set<String> hierarchyValues = new LinkedHashSet<>();
        Set<String> sampleCmsIds = new LinkedHashSet<>();
    }

    private static final class RuleBinding {
        long ruleInstancePk;
        DocumentInfo document;
        String ruleId;
        String sourceRuleInstanceId;
        long parameterPk;
        String parameterRole;
        String resolutionStatus;
        String rawParameterJson;
        String rawRuleJson;
        TableOccurrence occurrence;
        String anchorKey;
    }

    private static final class ShapeRuleRecipe {
        ShapeInfo shape;
        String ruleId;
        Set<String> occurrenceKeys = new LinkedHashSet<>();
        Set<Long> ruleInstances = new LinkedHashSet<>();
        Set<Long> parameterPks = new LinkedHashSet<>();
        Set<Long> documentIds = new LinkedHashSet<>();
        Set<String> forms = new LinkedHashSet<>();
        Set<String> titles = new LinkedHashSet<>();
    }

    private static final class AnchorRuleRecipe {
        AnchorInfo anchor;
        String ruleId;
        String parameterRole;
        Set<String> occurrenceKeys = new LinkedHashSet<>();
        Set<Long> ruleInstances = new LinkedHashSet<>();
        Set<Long> parameterPks = new LinkedHashSet<>();
        Set<Long> documentIds = new LinkedHashSet<>();
        Set<String> forms = new LinkedHashSet<>();
        Set<String> titles = new LinkedHashSet<>();
    }

    private static final class OptionCompatibility {
        final String optionKey;
        final List<String> options;
        final String shapeDescriptor;
        final Set<String> sourceDocs = new TreeSet<>();
        final Map<String, Integer> ruleCounts = new TreeMap<>();

        OptionCompatibility(String optionKey, List<String> options, String shapeDescriptor) {
            this.optionKey = optionKey;
            this.options = options;
            this.shapeDescriptor = shapeDescriptor;
        }
    }

    private static final class TemplateResult {
        String buildId;
        String startedAt;
        long canonicalOccurrences;
        long htmlOnlyOccurrences;
        long tableScopedParameters;
        long mappedParameters;
        long nonTableReferenceParameters;
        long sourceOnlyAnchors;
        List<TableOccurrence> occurrences = new ArrayList<>();
        List<ShapeInfo> shapes = new ArrayList<>();
        List<AnchorInfo> anchors = new ArrayList<>();
        List<RuleBinding> bindings = new ArrayList<>();
        List<ShapeRuleRecipe> shapeRules = new ArrayList<>();
        List<AnchorRuleRecipe> anchorRules = new ArrayList<>();
        Map<Long, ObjectLocation> objectLocations = new HashMap<>();
        List<ValidationRow> validations = new ArrayList<>();
    }

    public static final class TemplateManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public String exportRoot;
        public long documents;
        public long tableOccurrences;
        public long canonicalOccurrences;
        public long htmlOnlyOccurrences;
        public long tableShapes;
        public long cellAnchors;
        public long sourceOnlyAnchors;
        public long shapeRuleRecipes;
        public long anchorRuleRecipes;
        public long tableScopedParameters;
        public long mappedParameters;
        public long nonTableReferenceParameters;
        public long validationsPassed;

        static TemplateManifest from(TemplateResult result) {
            TemplateManifest row = new TemplateManifest();
            row.buildId = result.buildId;
            row.startedAt = result.startedAt;
            row.documents = result.occurrences.stream().map(o -> o.document.documentId).distinct().count();
            row.tableOccurrences = result.occurrences.size();
            row.canonicalOccurrences = result.canonicalOccurrences;
            row.htmlOnlyOccurrences = result.htmlOnlyOccurrences;
            row.tableShapes = result.shapes.size();
            row.cellAnchors = result.anchors.size();
            row.sourceOnlyAnchors = result.sourceOnlyAnchors;
            row.shapeRuleRecipes = result.shapeRules.size();
            row.anchorRuleRecipes = result.anchorRules.size();
            row.tableScopedParameters = result.tableScopedParameters;
            row.mappedParameters = result.mappedParameters;
            row.nonTableReferenceParameters = result.nonTableReferenceParameters;
            row.validationsPassed = result.validations.size();
            return row;
        }
    }

    private static final class Config {
        Path database;
        String buildId;
        Path legacyMasterShapes;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--db" -> result.database = Path.of(required(args, ++i, "--db"));
                    case "--build" -> result.buildId = required(args, ++i, "--build");
                    case "--legacy-master-shapes" -> result.legacyMasterShapes =
                            Path.of(required(args, ++i, "--legacy-master-shapes"));
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            return result;
        }

        private static String required(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
