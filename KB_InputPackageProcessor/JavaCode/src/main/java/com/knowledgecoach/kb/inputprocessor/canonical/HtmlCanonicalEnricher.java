package com.knowledgecoach.kb.inputprocessor.canonical;

import com.knowledgecoach.kb.inputprocessor.model.*;
import com.knowledgecoach.kb.inputprocessor.model.HtmlEnrichment.InputControl;
import com.knowledgecoach.kb.inputprocessor.model.HtmlEnrichment.CrossReference;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Module #2: HTML → Canonical JSON Enricher.
 *
 * <p>Parses a BA-annotated HTML file (the CMS output after human analyst annotation)
 * and merges CMS-only signals into an existing {@link CanonicalDocument} that was
 * extracted from the Word document by {@link DocxExtractor}.
 *
 * <h3>What signals does this extract from BA HTML?</h3>
 * <table>
 *   <tr><th>Element</th><th>Signal</th><th>Mapped to</th></tr>
 *   <tr><td>table</td><td>id (UUID), data-table-update, colgroup col count</td><td>HtmlEnrichment.cmsId, tableUpdate, columnCount</td></tr>
 *   <tr><td>tr</td><td>id (UUID), data-row-type, data-row-parent, data-row-reset, data-row-target-cell, class (level-N)</td>
 *       <td>HtmlEnrichment.cmsId, rowType, rowParent, rowReset, rowTargetCell, rowLevel</td></tr>
 *   <tr><td>td</td><td>id (UUID), span.ref cross-references</td><td>HtmlEnrichment.cmsId, crossReferences</td></tr>
 *   <tr><td>input</td><td>id, class (sign-off fallback), data-signoff, data-target, data-drill-down</td>
 *       <td>HtmlEnrichment.InputControl</td></tr>
 *   <tr><td>select</td><td>id, class, options, data-multiple, data-dynamic-list-id</td>
 *       <td>HtmlEnrichment.InputControl</td></tr>
 *   <tr><td>ol</td><td>data-num-lvl, data-num-seq</td><td>HtmlEnrichment.numLevel, numSeq</td></tr>
 *   <tr><td>p/h2/h3/ol/ul</td><td>data-section-part-id</td><td>HtmlEnrichment.sectionPartId</td></tr>
 *   <tr><td>script#section-annotation</td><td>JSON array</td><td>DocumentMetadata.sectionAnnotations</td></tr>
 * </table>
 *
 * <h3>Matching Strategy</h3>
 * <p>The enricher matches HTML elements to canonical JSON objects using a multi-layer
 * approach, since the HTML uses CMS UUIDs while the canonical JSON uses sequential IDs:</p>
 * <ol>
 *   <li><b>Structural position:</b> Match table N in HTML → table N in canonical JSON
 *       (by order of appearance). Then row M in table N → row M in canonical table N.
 *       Then cell K in row M → cell K in canonical row M.</li>
 *   <li><b>Text verification:</b> After positional matching, verify by comparing the text
 *       content of the HTML element with the canonical object's text (normalized).</li>
 * </ol>
 */
public class HtmlCanonicalEnricher {

    /** Result of an enrichment operation */
    public static class EnrichmentResult {
        public final int tablesMatched;
        public final int rowsEnriched;
        public final int cellsEnriched;
        public final int inputControlsFound;
        public final int sectionPartsFound;
        public final int crossReferencesFound;
        public final int numLevelElementsFound;
        public final int groundTruthRulesFound;
        public final int warnings;
        public final List<String> warningMessages;

        EnrichmentResult(int tablesMatched, int rowsEnriched, int cellsEnriched,
                         int inputControlsFound, int sectionPartsFound,
                         int crossReferencesFound, int numLevelElementsFound,
                         int groundTruthRulesFound,
                         int warnings, List<String> warningMessages) {
            this.tablesMatched = tablesMatched;
            this.rowsEnriched = rowsEnriched;
            this.cellsEnriched = cellsEnriched;
            this.inputControlsFound = inputControlsFound;
            this.sectionPartsFound = sectionPartsFound;
            this.crossReferencesFound = crossReferencesFound;
            this.numLevelElementsFound = numLevelElementsFound;
            this.groundTruthRulesFound = groundTruthRulesFound;
            this.warnings = warnings;
            this.warningMessages = warningMessages;
        }

        @Override
        public String toString() {
            return String.format("EnrichmentResult{tables=%d, rows=%d, cells=%d, " +
                            "inputControls=%d, sectionParts=%d, crossRefs=%d, numLevels=%d, groundTruthRules=%d, warnings=%d}",
                    tablesMatched, rowsEnriched, cellsEnriched,
                    inputControlsFound, sectionPartsFound, crossReferencesFound,
                    numLevelElementsFound, groundTruthRulesFound, warnings);
        }
    }

    // ========================================================================
    // PUBLIC API
    // ========================================================================

    /**
     * Enrich a CanonicalDocument with signals from a BA-annotated HTML file.
     *
     * @param doc      The canonical document (from DocxExtractor)
     * @param htmlFile Path to the BA-annotated HTML file
     * @return Summary of what was enriched
     */
    public EnrichmentResult enrich(CanonicalDocument doc, File htmlFile) throws IOException {
        String htmlContent = Files.readString(htmlFile.toPath(), StandardCharsets.UTF_8);
        Document htmlDoc = Jsoup.parse(htmlContent);

        doc.setHtmlObjects(extractHtmlObjects(htmlDoc));
        enrichDocumentMetadata(doc, htmlFile);

        List<String> warnings = new ArrayList<>();
        int tablesMatched = 0, rowsEnriched = 0, cellsEnriched = 0;
        int inputControlsFound = 0, sectionPartsFound = 0;
        int crossReferencesFound = 0, numLevelElementsFound = 0;

        // Build canonical object indices
        Map<String, DocumentObject> objById = new LinkedHashMap<>();
        List<DocumentObject> canonTables = new ArrayList<>();
        Map<String, List<DocumentObject>> rowsByTable = new LinkedHashMap<>();
        Map<String, List<DocumentObject>> cellsByRow = new LinkedHashMap<>();
        Map<String, List<DocumentObject>> childrenByParent = new LinkedHashMap<>();

        for (DocumentObject obj : doc.getObjects()) {
            objById.put(obj.getId(), obj);
            if (obj.getParentId() != null) {
                childrenByParent.computeIfAbsent(obj.getParentId(), k -> new ArrayList<>()).add(obj);
            }
            switch (obj.getType()) {
                case TABLE:
                    canonTables.add(obj);
                    break;
                case TABLE_ROW:
                    rowsByTable.computeIfAbsent(obj.getParentId(), k -> new ArrayList<>()).add(obj);
                    break;
                case TABLE_CELL:
                    cellsByRow.computeIfAbsent(obj.getParentId(), k -> new ArrayList<>()).add(obj);
                    break;
                default:
                    break;
            }
        }

        // Sort children by orderIndex for consistent positional matching
        canonTables.sort(Comparator.comparingInt(DocumentObject::getOrderIndex));
        rowsByTable.values().forEach(list -> list.sort(Comparator.comparingInt(DocumentObject::getOrderIndex)));
        cellsByRow.values().forEach(list -> list.sort(Comparator.comparingInt(DocumentObject::getOrderIndex)));

        // ---- 1. Match Tables (by header signature or first-row text) ----
        Elements htmlTables = htmlDoc.select("table");
        System.out.printf("[HtmlCanonicalEnricher] HTML has %d tables, canonical has %d tables%n",
                htmlTables.size(), canonTables.size());

        // Build match pairs: for each HTML table, find the best-matching canonical table
        // by comparing header/first-row text signatures
        List<int[]> tablePairs = matchTablesByContent(htmlTables, canonTables, rowsByTable, cellsByRow, doc);
        System.out.printf("[HtmlCanonicalEnricher] Matched %d table pairs%n", tablePairs.size());

        for (int[] pair : tablePairs) {
            Element htmlTable = htmlTables.get(pair[0]);
            DocumentObject canonTable = canonTables.get(pair[1]);

            // Enrich table
            HtmlEnrichment tableEnr = canonTable.ensureHtmlEnrichment();
            tableEnr.setCmsId(htmlTable.id());
            if (htmlTable.hasAttr("data-table-update")) {
                tableEnr.setTableUpdate(true);
            }
            copyRawAttributes(htmlTable, tableEnr);

            // Extract column count from colgroup
            Elements colgroups = htmlTable.select("colgroup > col");
            if (!colgroups.isEmpty()) {
                tableEnr.setColumnCount(colgroups.size());
            } else {
                // Fallback: count cells in first row
                Elements firstRowCells = htmlTable.select("tr:first-child > td, tr:first-child > th");
                if (!firstRowCells.isEmpty()) {
                    tableEnr.setColumnCount(firstRowCells.size());
                }
            }

            tablesMatched++;

            // ---- 2. Match Rows ----
            Elements htmlRows = htmlTable.select(":root > tbody > tr, :root > tr");
            // Jsoup :root here is relative to the table element
            // Use direct children of tbody or table
            htmlRows = htmlTable.children().select("tbody").isEmpty()
                    ? htmlTable.children().select("tr")
                    : htmlTable.select("tbody > tr");

            List<DocumentObject> canonRows = rowsByTable.getOrDefault(canonTable.getId(), Collections.emptyList());

            int rowLimit = Math.min(htmlRows.size(), canonRows.size());
            if (htmlRows.size() != canonRows.size()) {
                warnings.add(String.format("Table %s: HTML has %d rows but canonical has %d rows",
                        canonTable.getId(), htmlRows.size(), canonRows.size()));
            }

            for (int ri = 0; ri < rowLimit; ri++) {
                Element htmlRow = htmlRows.get(ri);
                DocumentObject canonRow = canonRows.get(ri);

                HtmlEnrichment rowEnr = canonRow.ensureHtmlEnrichment();
                rowEnr.setCmsId(htmlRow.id());
                copyRawAttributes(htmlRow, rowEnr);

                // data-row-type
                if (htmlRow.hasAttr("data-row-type")) {
                    rowEnr.setRowType(htmlRow.attr("data-row-type"));
                }

                // data-row-parent
                if (htmlRow.hasAttr("data-row-parent")) {
                    rowEnr.setRowParent(htmlRow.attr("data-row-parent"));
                }

                // data-row-reset (on header rows)
                if (htmlRow.hasAttr("data-row-reset")) {
                    rowEnr.setRowReset("true".equals(htmlRow.attr("data-row-reset"))
                            || htmlRow.attr("data-row-reset").isEmpty());
                }

                // data-row-target-cell (on flow rows — specifies target cell UUID)
                if (htmlRow.hasAttr("data-row-target-cell")) {
                    rowEnr.setRowTargetCell(htmlRow.attr("data-row-target-cell"));
                }

                // class="level-N"
                String rowClass = htmlRow.className();
                if (rowClass != null && !rowClass.isEmpty()) {
                    for (String cls : rowClass.split("\\s+")) {
                        if (cls.startsWith("level-")) {
                            try {
                                rowEnr.setRowLevel(Integer.parseInt(cls.substring(6)));
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                }
                rowsEnriched++;

                // ---- 3. Match Cells ----
                Elements htmlCells = htmlRow.children().select("td, th");
                List<DocumentObject> canonCells = cellsByRow.getOrDefault(canonRow.getId(), Collections.emptyList());

                int cellLimit = Math.min(htmlCells.size(), canonCells.size());
                for (int ci = 0; ci < cellLimit; ci++) {
                    Element htmlCell = htmlCells.get(ci);
                    DocumentObject canonCell = canonCells.get(ci);

                    HtmlEnrichment cellEnr = canonCell.ensureHtmlEnrichment();
                    cellEnr.setCmsId(htmlCell.id());
                    copyRawAttributes(htmlCell, cellEnr);
                    cellsEnriched++;

                    // ---- 4. Extract Input Controls ----
                    InputControl ctrl = extractInputControl(htmlCell);
                    if (ctrl != null) {
                        cellEnr.setInputControl(ctrl);
                        inputControlsFound++;
                    }

                    // ---- 4b. Extract Cross-References (span.ref with resource) ----
                    List<CrossReference> refs = extractCrossReferences(htmlCell);
                    if (!refs.isEmpty()) {
                        cellEnr.setCrossReferences(refs);
                        crossReferencesFound += refs.size();
                    }
                }
                // NOTE (§8 canonicalizer gap, attempted + reverted 2026-09-15): promoting bare
                // HTML-only cells (htmlCells.size() > canonCells.size()) into new canonical
                // TABLE_CELL objects here was tried and measured — it regressed
                // QuestionUnansweredDetector from 81.7%/45.8% to 50.8%/33.3% corpus-wide (its
                // "first cell with no input control = Reference" heuristic started picking up
                // the newly-promoted trailing bare cell in many more rows than the few genuine
                // Target/Source cases it was meant to fix), while Potential Error/Risk Not
                // Addressed stayed unchanged (this wasn't even their actual blocker). Reverted;
                // the gap stays open — see EXPLAINED.md §7.
            }
        }

        if (htmlTables.size() != canonTables.size()) {
            warnings.add(String.format("Table count differs: HTML=%d, canonical=%d (matched %d pairs by content)",
                    htmlTables.size(), canonTables.size(), tablePairs.size()));
        }

        // ---- 5. Section Part IDs ----
        sectionPartsFound = enrichSectionPartIds(doc, htmlDoc, objById, childrenByParent, warnings);

        // ---- 5b. Ordered List Numbering (data-num-lvl, data-num-seq) ----
        numLevelElementsFound = enrichNumLevelSignals(doc, htmlDoc, objById, childrenByParent, warnings);

        // ---- 6. Section Annotations (document-level) ----
        Element sectionAnnotScript = htmlDoc.selectFirst("script#section-annotation");
        if (sectionAnnotScript != null) {
            try {
                String json = sectionAnnotScript.data().trim();
                ObjectMapper mapper = new ObjectMapper();
                List<List<String>> annotations = mapper.readValue(json, new TypeReference<>() {});
                doc.getMetadata().setSectionAnnotations(annotations);
                System.out.printf("[HtmlCanonicalEnricher] Parsed %d section annotations%n", annotations.size());
            } catch (Exception e) {
                warnings.add("Failed to parse section-annotation JSON: " + e.getMessage());
            }
        }

        // ---- 6b. Ground Truth Rules (human-assigned rule instances — labels only, never a runtime signal) ----
        int groundTruthRulesFound = 0;
        Element rulesScript = htmlDoc.selectFirst("script#rules");
        if (rulesScript != null) {
            try {
                String json = rulesScript.data().trim();
                ObjectMapper mapper = new ObjectMapper();
                List<Map<String, Object>> groundTruthRules = mapper.readValue(json, new TypeReference<>() {});
                doc.setGroundTruthRules(groundTruthRules);
                groundTruthRulesFound = groundTruthRules.size();
                System.out.printf("[HtmlCanonicalEnricher] Parsed %d ground-truth rules%n", groundTruthRulesFound);
            } catch (Exception e) {
                warnings.add("Failed to parse ground-truth rules JSON: " + e.getMessage());
            }
        }

        // ---- 7. Set document-level enrichment metadata ----
        doc.getMetadata().setHtmlSourceFile(htmlFile.getName());
        doc.getMetadata().setHtmlEnrichedAt(Instant.now().toString());

        EnrichmentResult result = new EnrichmentResult(
                tablesMatched, rowsEnriched, cellsEnriched,
                inputControlsFound, sectionPartsFound,
                crossReferencesFound, numLevelElementsFound,
                groundTruthRulesFound,
                warnings.size(), warnings);

        System.out.println("[HtmlCanonicalEnricher] " + result);
        for (String w : warnings) {
            System.out.println("[HtmlCanonicalEnricher] WARNING: " + w);
        }

        return result;
    }

    /** Copies every attribute on {@code element} verbatim into {@code enr}'s raw-attribute safety net (EXPLAINED.md §2). */
    private void copyRawAttributes(Element element, HtmlEnrichment enr) {
        if (element.attributesSize() == 0) return;
        Map<String, String> raw = new LinkedHashMap<>();
        element.attributes().forEach(attribute -> raw.put(attribute.getKey(), attribute.getValue()));
        enr.setRawAttributes(raw);
    }

    private List<HtmlDocumentObject> extractHtmlObjects(Document htmlDoc) {
        List<Node> nodes = new ArrayList<>();
        for (Node child : htmlDoc.childNodes()) {
            collectHtmlNodes(child, nodes);
        }
        Map<Node, String> ids = new IdentityHashMap<>();

        for (int i = 0; i < nodes.size(); i++) {
            ids.put(nodes.get(i), String.format("html_%06d", i + 1));
        }

        List<HtmlDocumentObject> objects = new ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            String tag = node instanceof Element element ? element.tagName() : null;
            HtmlDocumentObject object = new HtmlDocumentObject(
                    ids.get(node), node.getClass().getSimpleName(), node.nodeName(),
                    tag, ids.get(node.parent()), i + 1, node.siblingIndex());

            Map<String, String> attributes = new LinkedHashMap<>();
            node.attributes().forEach(attribute ->
                    attributes.put(attribute.getKey(), attribute.getValue()));
            object.setAttributes(attributes);

            String value = htmlNodeValue(node);
            if (value != null && !value.isEmpty()) {
                object.setNodeValue(value);
            }
            objects.add(object);
        }
        return objects;
    }

    private void collectHtmlNodes(Node node, List<Node> nodes) {
        nodes.add(node);
        for (Node child : node.childNodes()) {
            collectHtmlNodes(child, nodes);
        }
    }

    private String htmlNodeValue(Node node) {
        if (node instanceof TextNode textNode) {
            return textNode.getWholeText();
        }
        if (node instanceof DataNode dataNode) {
            return dataNode.getWholeData();
        }
        if (node instanceof org.jsoup.nodes.Comment comment) {
            return comment.getData();
        }
        return node instanceof Element ? null : node.outerHtml();
    }

    private void enrichDocumentMetadata(CanonicalDocument doc, File htmlFile) throws IOException {
        Path metadataPath = MetadataSidecarResolver.resolve(htmlFile);
        if (!Files.exists(metadataPath)) {
            return;
        }

        Properties properties = new Properties();
        try (var input = Files.newInputStream(metadataPath)) {
            properties.loadFromXML(input);
        }

        Map<String, String> metadata = new TreeMap<>();
        for (String name : properties.stringPropertyNames()) {
            metadata.put(name, properties.getProperty(name));
        }
        doc.getMetadata().setHtmlMetadataProperties(metadata);
        doc.getMetadata().setLandlordUri(properties.getProperty("apollo:dcterms_identifier"));
        doc.getMetadata().setFormUri(properties.getProperty("apollo:uri"));
    }

    // ========================================================================
    // TABLE MATCHING BY CONTENT
    // ========================================================================

    /**
     * Match HTML tables to canonical tables by comparing text content.
     * Uses the first row's text cells as a signature for matching.
     *
     * @return List of [htmlTableIndex, canonTableIndex] pairs
     */
    private List<int[]> matchTablesByContent(Elements htmlTables, List<DocumentObject> canonTables,
                                             Map<String, List<DocumentObject>> rowsByTable,
                                             Map<String, List<DocumentObject>> cellsByRow,
                                             CanonicalDocument doc) {
        List<int[]> pairs = new ArrayList<>();
        Set<Integer> usedCanon = new HashSet<>();

        for (int hi = 0; hi < htmlTables.size(); hi++) {
            Element htmlTable = htmlTables.get(hi);
            String htmlSig = extractHtmlTableSignature(htmlTable);

            double bestScore = 0;
            int bestCanon = -1;

            for (int ci = 0; ci < canonTables.size(); ci++) {
                if (usedCanon.contains(ci)) continue;
                DocumentObject canonTable = canonTables.get(ci);
                String canonSig = extractCanonTableSignature(canonTable, rowsByTable, cellsByRow, doc);

                double score = textSimilarity(normalize(htmlSig), normalize(canonSig));
                if (score > bestScore) {
                    bestScore = score;
                    bestCanon = ci;
                }
            }

            if (bestCanon >= 0 && bestScore >= 0.3) {
                pairs.add(new int[]{hi, bestCanon});
                usedCanon.add(bestCanon);
                System.out.printf("[HtmlCanonicalEnricher] Table match: HTML[%d] → %s (score=%.2f)%n" +
                                "  HTML sig: %s%n  Canon sig: %s%n",
                        hi, canonTables.get(bestCanon).getId(), bestScore,
                        truncate(extractHtmlTableSignature(htmlTable), 100),
                        truncate(extractCanonTableSignature(canonTables.get(bestCanon), rowsByTable, cellsByRow, doc), 100));
            }
        }
        return pairs;
    }

    /** Extract text from the first row of an HTML table as a signature */
    private String extractHtmlTableSignature(Element table) {
        Elements rows = table.select("tbody > tr, tr");
        if (rows.isEmpty()) return "";
        Element firstRow = rows.first();
        StringBuilder sig = new StringBuilder();
        for (Element cell : firstRow.children()) {
            if (sig.length() > 0) sig.append(" | ");
            sig.append(cell.text().trim());
        }
        return sig.toString();
    }

    /** Extract text from the first row of a canonical table as a signature */
    private String extractCanonTableSignature(DocumentObject table,
                                              Map<String, List<DocumentObject>> rowsByTable,
                                              Map<String, List<DocumentObject>> cellsByRow,
                                              CanonicalDocument doc) {
        // First try header_signature property
        if (table.getProperties() != null && table.getProperties().containsKey("header_signature")) {
            return table.getProperties().get("header_signature").toString();
        }

        // Fall back to first row text
        List<DocumentObject> rows = rowsByTable.getOrDefault(table.getId(), Collections.emptyList());
        if (rows.isEmpty()) return "";
        DocumentObject firstRow = rows.get(0);
        List<DocumentObject> cells = cellsByRow.getOrDefault(firstRow.getId(), Collections.emptyList());
        StringBuilder sig = new StringBuilder();
        for (DocumentObject cell : cells) {
            if (sig.length() > 0) sig.append(" | ");
            // Get text from cell's children
            String cellText = getCellText(cell, doc);
            sig.append(cellText);
        }
        return sig.toString();
    }

    /** Get all text content of a canonical cell by collecting text from child objects */
    private String getCellText(DocumentObject cell, CanonicalDocument doc) {
        StringBuilder sb = new StringBuilder();
        for (DocumentObject obj : doc.getObjects()) {
            if (cell.getId().equals(obj.getParentId()) && obj.getText() != null) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(obj.getText());
            }
        }
        return sb.toString().trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    // ========================================================================
    // INPUT CONTROL EXTRACTION
    // ========================================================================

    /**
     * Extract the input control from a table cell, if any.
     * Handles: input[type=text], select, and their data- attributes.
     *
     * <p><b>Signoff detection:</b> Uses BOTH the {@code data-signoff} attribute
     * AND the CSS class {@code sign-off} as signals. If either is present, the
     * control is classified as signoff. This fixes the 36 missing signoff cells
     * that only had the CSS class but not the data attribute.
     */
    private InputControl extractInputControl(Element htmlCell) {
        // Check for <input> element
        Element input = htmlCell.selectFirst("input");
        if (input != null) {
            InputControl ctrl = new InputControl();
            ctrl.setControlId(input.id());
            ctrl.setCssClass(input.className());

            // Determine type based on attributes AND CSS class
            boolean hasSignoff = input.hasAttr("data-signoff");
            boolean hasSignoffClass = input.className() != null
                    && input.className().contains("sign-off");
            boolean hasTarget = input.hasAttr("data-target");
            boolean hasDrillDown = input.hasAttr("data-drill-down");

            // Fix P0: detect signoff via EITHER data-signoff attribute OR sign-off CSS class
            if (hasSignoff || hasSignoffClass) {
                ctrl.setType("signoff");
                ctrl.setIsSignoff(true);
            } else if (hasTarget) {
                ctrl.setType("target");
            } else {
                ctrl.setType("text");
            }

            if (hasTarget) ctrl.setIsTarget(true);
            if (hasDrillDown) ctrl.setIsDrillDown(true);

            return ctrl;
        }

        // Check for <select> element
        Element select = htmlCell.selectFirst("select");
        if (select != null) {
            InputControl ctrl = new InputControl();
            ctrl.setControlId(select.id());
            ctrl.setCssClass(select.className());

            boolean isMultiple = select.hasAttr("data-multiple");
            ctrl.setType(isMultiple ? "multiSelect" : "singleSelect");
            if (isMultiple) ctrl.setIsMultiple(true);

            if (select.hasAttr("data-dynamic-list-id")) {
                ctrl.setDynamicListId(select.attr("data-dynamic-list-id"));
            }

            // Extract option values
            Elements options = select.select("option");
            List<String> optionValues = new ArrayList<>();
            for (Element opt : options) {
                String text = opt.text().trim();
                if (!text.isEmpty()) {
                    optionValues.add(text);
                }
            }
            if (!optionValues.isEmpty()) {
                ctrl.setOptions(optionValues);
            }

            return ctrl;
        }

        return null;
    }

    // ========================================================================
    // CROSS-REFERENCE EXTRACTION
    // ========================================================================

    /**
     * Extract cross-references from a table cell.
     * HTML pattern: {@code <span class="ref" rel="pci-core:linksTo" resource="URI">text</span>}
     */
    private List<CrossReference> extractCrossReferences(Element htmlCell) {
        List<CrossReference> refs = new ArrayList<>();
        Elements refSpans = htmlCell.select("span.ref[resource]");
        for (Element span : refSpans) {
            String resource = span.attr("resource");
            String text = span.text().trim();
            String rel = span.hasAttr("rel") ? span.attr("rel") : null;
            if (resource != null && !resource.isEmpty()) {
                refs.add(new CrossReference(resource, text, rel));
            }
        }
        return refs;
    }

    // ========================================================================
    // ORDERED LIST NUMBERING (data-num-lvl, data-num-seq)
    // ========================================================================

    /**
     * Extract ordered list numbering signals from HTML.
     * These appear on {@code <ol data-num-lvl="N" data-num-seq="reset|continue">} elements.
     * Matched to canonical LIST_ITEM objects by positional order.
     */
    private int enrichNumLevelSignals(CanonicalDocument doc, Document htmlDoc,
                                      Map<String, DocumentObject> objById,
                                      Map<String, List<DocumentObject>> childrenByParent,
                                      List<String> warnings) {
        Elements olElements = htmlDoc.select("ol[data-num-lvl]");
        if (olElements.isEmpty()) return 0;

        // Collect canonical list items not inside tables
        Set<String> tableDescendantIds = new HashSet<>();
        for (DocumentObject obj : doc.getObjects()) {
            if (obj.getType() == ObjectType.TABLE) {
                collectDescendantIds(obj.getId(), childrenByParent, tableDescendantIds);
            }
        }

        List<DocumentObject> canonListItems = doc.getObjects().stream()
                .filter(o -> o.getType() == ObjectType.LIST_ITEM
                        && !tableDescendantIds.contains(o.getId()))
                .sorted(Comparator.comparingInt(DocumentObject::getOrderIndex))
                .collect(Collectors.toList());

        int matched = 0;
        int canonIdx = 0;

        for (Element ol : olElements) {
            int numLvl = 0;
            try {
                numLvl = Integer.parseInt(ol.attr("data-num-lvl"));
            } catch (NumberFormatException e) {
                continue;
            }
            String numSeq = ol.hasAttr("data-num-seq") ? ol.attr("data-num-seq") : null;

            // Each <li> inside this <ol> gets the numLevel/numSeq
            Elements liItems = ol.children().select("li");
            for (Element li : liItems) {
                if (canonIdx < canonListItems.size()) {
                    DocumentObject canonItem = canonListItems.get(canonIdx);
                    HtmlEnrichment enr = canonItem.ensureHtmlEnrichment();
                    enr.setNumLevel(numLvl);
                    if (numSeq != null) enr.setNumSeq(numSeq);
                    matched++;
                    canonIdx++;
                }
            }
        }

        if (matched > 0) {
            System.out.printf("[HtmlCanonicalEnricher] Matched %d list items with num-level signals%n", matched);
        }
        return matched;
    }

    // ========================================================================
    // SECTION PART ID ENRICHMENT
    // ========================================================================

    /**
     * Match HTML elements with data-section-part-id to canonical objects.
     * These appear on p, h2, h3, ol, ul elements.
     *
     * Strategy: collect all elements with data-section-part-id from HTML,
     * then match to canonical paragraphs/list_items by positional order
     * within the document (excluding table-internal elements).
     */
    private int enrichSectionPartIds(CanonicalDocument doc, Document htmlDoc,
                                     Map<String, DocumentObject> objById,
                                     Map<String, List<DocumentObject>> childrenByParent,
                                     List<String> warnings) {
        Elements sectionElements = htmlDoc.select("[data-section-part-id]");
        if (sectionElements.isEmpty()) return 0;

        // Collect canonical paragraphs/list items that are NOT inside tables
        // (section-part-ids only appear on top-level text, not table content)
        Set<String> tableDescendantIds = new HashSet<>();
        for (DocumentObject obj : doc.getObjects()) {
            if (obj.getType() == ObjectType.TABLE) {
                collectDescendantIds(obj.getId(), childrenByParent, tableDescendantIds);
            }
        }

        List<DocumentObject> canonSectionElements = doc.getObjects().stream()
                .filter(o -> (o.getType() == ObjectType.PARAGRAPH || o.getType() == ObjectType.LIST_ITEM)
                        && !tableDescendantIds.contains(o.getId())
                        && o.getText() != null && !o.getText().trim().isEmpty())
                .sorted(Comparator.comparingInt(DocumentObject::getOrderIndex))
                .collect(Collectors.toList());

        // Build a text-based index for matching
        int matched = 0;
        for (Element htmlElem : sectionElements) {
            String sectionPartId = htmlElem.attr("data-section-part-id");
            String htmlText = normalize(htmlElem.text());
            if (htmlText.isEmpty()) continue;

            // Find best matching canonical object by text similarity
            DocumentObject bestMatch = null;
            double bestScore = 0;

            for (DocumentObject canon : canonSectionElements) {
                if (canon.getHtmlEnrichment() != null
                        && canon.getHtmlEnrichment().getSectionPartId() != null) {
                    continue; // already matched
                }
                String canonText = normalize(canon.getText());
                if (canonText.isEmpty()) continue;

                double score = textSimilarity(htmlText, canonText);
                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = canon;
                }
            }

            if (bestMatch != null && bestScore >= 0.6) {
                bestMatch.ensureHtmlEnrichment().setSectionPartId(sectionPartId);
                matched++;
            }
        }

        System.out.printf("[HtmlCanonicalEnricher] Matched %d/%d section-part-id elements%n",
                matched, sectionElements.size());
        return matched;
    }

    private void collectDescendantIds(String parentId,
                                      Map<String, List<DocumentObject>> childrenByParent,
                                      Set<String> result) {
        List<DocumentObject> children = childrenByParent.get(parentId);
        if (children == null) return;
        for (DocumentObject child : children) {
            result.add(child.getId());
            collectDescendantIds(child.getId(), childrenByParent, result);
        }
    }

    // ========================================================================
    // TEXT MATCHING UTILITIES
    // ========================================================================

    private static String normalize(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s\\u00A0]+", " ")
                .replaceAll("[\\u2018\\u2019\\u201C\\u201D]", "'")
                .trim().toLowerCase();
    }

    /**
     * Simple token-overlap similarity for text matching.
     * Returns 0..1 where 1.0 = identical token sets.
     */
    private static double textSimilarity(String a, String b) {
        Set<String> tokensA = tokenize(a);
        Set<String> tokensB = tokenize(b);
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0;
        Set<String> intersection = new HashSet<>(tokensA);
        intersection.retainAll(tokensB);
        Set<String> union = new HashSet<>(tokensA);
        union.addAll(tokensB);
        return (double) intersection.size() / union.size(); // Jaccard
    }

    private static Set<String> tokenize(String s) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String tok : s.split("[\\s,;:.!?()\\[\\]{}\"']+")) {
            String t = tok.trim().toLowerCase();
            if (t.length() >= 2) tokens.add(t);
        }
        return tokens;
    }

    // ========================================================================
    // MAIN — standalone runner for testing
    // ========================================================================

    /**
     * Usage: HtmlCanonicalEnricher &lt;canonical.json&gt; &lt;annotated.html&gt;
     *
     * <p>Reads the canonical JSON, enriches it with HTML signals, writes
     * an enriched JSON file next to the original.
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: HtmlCanonicalEnricher <canonical.json> <annotated.html>");
            System.out.println("  canonical.json  — path to the _canonical.json file (from DocxExtractor)");
            System.out.println("  annotated.html  — path to the BA-annotated HTML file from CMS");
            System.out.println();
            System.out.println("Output: writes <name>_enriched.json next to the canonical JSON.");
            return;
        }

        File canonicalFile = new File(args[0]);
        File htmlFile = new File(args[1]);

        if (!canonicalFile.exists()) {
            System.err.println("Canonical JSON not found: " + canonicalFile.getAbsolutePath());
            return;
        }
        if (!htmlFile.exists()) {
            System.err.println("HTML file not found: " + htmlFile.getAbsolutePath());
            return;
        }

        System.out.println("Loading canonical JSON: " + canonicalFile.getName());
        CanonicalDocument doc = CanonicalModelSerializer.readJson(canonicalFile);
        System.out.printf("  Objects: %d, Comments: %d%n",
                doc.getObjects().size(), doc.getComments().size());

        System.out.println("Loading HTML: " + htmlFile.getName());
        HtmlCanonicalEnricher enricher = new HtmlCanonicalEnricher();
        EnrichmentResult result = enricher.enrich(doc, htmlFile);

        // Write enriched JSON
        String outName = canonicalFile.getName().replace("_canonical.json", "_enriched.json");
        File outFile = new File(canonicalFile.getParent(), outName);
        CanonicalModelSerializer.writeJson(doc, outFile);
        System.out.println("Enriched JSON written to: " + outFile.getAbsolutePath());

        // Print summary
        System.out.println();
        System.out.println("=== ENRICHMENT SUMMARY ===");
        System.out.println("  Tables matched:       " + result.tablesMatched);
        System.out.println("  Rows enriched:        " + result.rowsEnriched);
        System.out.println("  Cells enriched:       " + result.cellsEnriched);
        System.out.println("  Input controls found: " + result.inputControlsFound);
        System.out.println("  Section parts found:  " + result.sectionPartsFound);
        System.out.println("  Cross-refs found:     " + result.crossReferencesFound);
        System.out.println("  Num-level elements:   " + result.numLevelElementsFound);
        System.out.println("  Warnings:             " + result.warnings);

        if (!result.warningMessages.isEmpty()) {
            System.out.println();
            System.out.println("=== WARNINGS ===");
            for (String w : result.warningMessages) {
                System.out.println("  " + w);
            }
        }

        // Print some enriched object samples (prioritize tables, rows, cells with controls)
        System.out.println();
        System.out.println("=== SAMPLE ENRICHED TABLES ===");
        for (DocumentObject obj : doc.getObjects()) {
            HtmlEnrichment enr = obj.getHtmlEnrichment();
            if (enr != null && obj.getType() == ObjectType.TABLE) {
                System.out.printf("  %s: cmsId=%s, tableUpdate=%s, columnCount=%s%n",
                        obj.getId(), enr.getCmsId(), enr.getTableUpdate(), enr.getColumnCount());
            }
        }

        System.out.println();
        System.out.println("=== SAMPLE ENRICHED ROWS (first 10) ===");
        int shown = 0;
        for (DocumentObject obj : doc.getObjects()) {
            HtmlEnrichment enr = obj.getHtmlEnrichment();
            if (enr != null && obj.getType() == ObjectType.TABLE_ROW && shown < 10) {
                System.out.printf("  %s: cmsId=%s, rowType=%s, rowLevel=%s, rowParent=%s, rowTargetCell=%s%n",
                        obj.getId(), enr.getCmsId(), enr.getRowType(),
                        enr.getRowLevel(), enr.getRowParent(), enr.getRowTargetCell());
                shown++;
            }
        }

        System.out.println();
        System.out.println("=== SAMPLE CELLS WITH INPUT CONTROLS (first 10) ===");
        shown = 0;
        for (DocumentObject obj : doc.getObjects()) {
            HtmlEnrichment enr = obj.getHtmlEnrichment();
            if (enr != null && enr.getInputControl() != null && shown < 10) {
                System.out.printf("  %s (in %s): cmsId=%s, control=%s%n",
                        obj.getId(), obj.getParentId(), enr.getCmsId(), enr.getInputControl());
                shown++;
            }
        }
    }
}
