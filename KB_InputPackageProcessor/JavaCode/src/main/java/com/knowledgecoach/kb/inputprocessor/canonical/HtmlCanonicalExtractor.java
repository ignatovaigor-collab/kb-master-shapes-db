package com.knowledgecoach.kb.inputprocessor.canonical;

import com.knowledgecoach.kb.inputprocessor.model.*;
import com.knowledgecoach.kb.inputprocessor.model.HtmlEnrichment.InputControl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;

/**
 * Creates a CanonicalDocument directly from a BA-annotated HTML file,
 * WITHOUT a corresponding Word document.
 *
 * <p>Use this when only the HTML is available (e.g., PRP-100 Tailoring Question Workpaper
 * which exists only as CMS HTML, with no .docx counterpart).
 *
 * <p>Unlike the standard pipeline (DocxExtractor → HtmlCanonicalEnricher), this class
 * extracts BOTH structure (tables, rows, cells, text) AND CMS metadata (UUIDs,
 * input controls, row types, etc.) from the HTML in a single pass.
 *
 * <h3>ID scheme:</h3>
 * Uses the CMS UUIDs directly as object IDs (since there are no Word-derived sequential IDs).
 * Prefixes: tbl_, row_, cell_, p_, sec_
 */
public class HtmlCanonicalExtractor {

    private int objectCounter = 0;

    private String nextId(String prefix) {
        objectCounter++;
        return String.format("%s%04d", prefix, objectCounter);
    }

    /**
     * Extract a full CanonicalDocument from a BA-annotated HTML file.
     *
     * @param htmlFile The HTML file to extract from
     * @return A CanonicalDocument with both structure and CMS metadata
     */
    public CanonicalDocument extract(File htmlFile) throws IOException {
        String htmlContent = Files.readString(htmlFile.toPath(), StandardCharsets.UTF_8);
        Document htmlDoc = Jsoup.parse(htmlContent);

        CanonicalDocument doc = new CanonicalDocument(htmlFile.getName());
        doc.getMetadata().setHtmlSourceFile(htmlFile.getName());
        doc.getMetadata().setHtmlEnrichedAt(Instant.now().toString());

        // Create a root section
        String sectionId = nextId("sec_");
        DocumentObject section = new DocumentObject(sectionId, ObjectType.SECTION, null, 1);
        doc.addObject(section);

        int orderInSection = 0;

        // Process the document body
        Element body = htmlDoc.body();
        Element container = resolveContentContainer(body);

        for (Element child : container.children()) {
            orderInSection++;
            String tagName = child.tagName().toLowerCase();

            if (tagName.equals("table")) {
                extractTable(child, sectionId, orderInSection, doc);
            } else if (tagName.matches("h[1-6]")) {
                extractParagraph(child, sectionId, orderInSection, doc, child.className());
            } else if (tagName.equals("p")) {
                extractParagraph(child, sectionId, orderInSection, doc, child.className());
            } else if (tagName.equals("ol") || tagName.equals("ul")) {
                extractList(child, sectionId, orderInSection, doc);
            }
            // Skip script, style, etc.
        }

        // Extract section annotations
        Element sectionAnnotScript = htmlDoc.selectFirst("script#section-annotation");
        if (sectionAnnotScript != null) {
            try {
                String json = sectionAnnotScript.data().trim();
                ObjectMapper mapper = new ObjectMapper();
                List<List<String>> annotations = mapper.readValue(json, new TypeReference<>() {});
                doc.getMetadata().setSectionAnnotations(annotations);
            } catch (Exception ignored) {}
        }

        doc.setHtmlObjects(extractHtmlObjects(htmlDoc));
        enrichDocumentMetadata(doc, htmlFile);

        return doc;
    }

    /**
     * Finds the element whose direct children are the real content (h1..h6/p/table/ol/ul),
     * robust to two real export variants confirmed 2026-09-18: (a) a {@code div.WordSection1}
     * wrapper (possibly combined with other classes, found anywhere via {@code selectFirst}),
     * and (b) exports with no {@code WordSection1} class anywhere at all, wrapping real content
     * in one or more nested single-child {@code <div>} wrappers instead (e.g.
     * {@code <div class="document"><div>&lt;real content&gt;</div></div>} — confirmed on
     * INPUT_PACKAGE_CommercialTitle_Compilations's own copy of AID-201, which previously
     * extracted to zero objects because the old logic only ever looked one level into
     * {@code body}). Unwraps chains of single-{@code <div>}-child wrappers until it finds one
     * with more than one non-script/style child, or a non-div only child — {@code <script>}/
     * {@code <style>} siblings (e.g. the {@code #section-annotation}/{@code #rules} script tags
     * that sit directly under {@code body} alongside the real content div) are ignored when
     * counting, since their presence otherwise defeats the "exactly one child" unwrap check even
     * though they carry no extractable content of their own.
     */
    private Element resolveContentContainer(Element body) {
        Element wordSection = body.selectFirst("div.WordSection1");
        Element container = (wordSection != null) ? wordSection : body;
        while (true) {
            List<Element> real = new ArrayList<>();
            for (Element c : container.children()) {
                String tag = c.tagName().toLowerCase();
                if (tag.equals("script") || tag.equals("style")) continue;
                real.add(c);
            }
            if (real.size() != 1) break;
            Element only = real.get(0);
            if (!only.tagName().equalsIgnoreCase("div")) break;
            container = only;
        }
        return container;
    }

    /** Every attribute of every raw HTML node, verbatim — same exhaustive mirror as
     *  {@code HtmlCanonicalEnricher.extractHtmlObjects} (EXPLAINED.md §2). */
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
            node.attributes().forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue()));
            object.setAttributes(attributes);
            if (node instanceof TextNode textNode && !textNode.getWholeText().isEmpty()) {
                object.setNodeValue(textNode.getWholeText());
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

    /** Reads the {@code .metadata.properties.xml} sidecar (workPaperName/Description, landlord,
     *  form URI) — same logic as {@code HtmlCanonicalEnricher.enrichDocumentMetadata}, including
     *  {@link MetadataSidecarResolver}'s split-folder fallback. */
    private void enrichDocumentMetadata(CanonicalDocument doc, File htmlFile) throws IOException {
        java.nio.file.Path metadataPath = MetadataSidecarResolver.resolve(htmlFile);
        if (!Files.exists(metadataPath)) return;
        java.util.Properties properties = new java.util.Properties();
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
    // TABLE EXTRACTION
    // ========================================================================

    private void extractTable(Element tableElem, String parentId, int orderIndex, CanonicalDocument doc) {
        String tableId = nextId("tbl_");
        DocumentObject table = new DocumentObject(tableId, ObjectType.TABLE, parentId, orderIndex);

        // CMS metadata
        HtmlEnrichment tableEnr = new HtmlEnrichment();
        tableEnr.setCmsId(tableElem.id());
        if (tableElem.hasAttr("data-table-update")) {
            tableEnr.setTableUpdate(true);
        }
        table.setHtmlEnrichment(tableEnr);

        // Count rows and cols for properties
        Elements rows = tableElem.select("tbody > tr");
        if (rows.isEmpty()) rows = tableElem.select("tr");

        int rowCount = rows.size();
        int colCount = 0;
        StringBuilder headerSig = new StringBuilder();

        // Process rows
        int rowOrder = 0;
        for (Element rowElem : rows) {
            rowOrder++;
            String rowId = nextId("row_");
            DocumentObject row = new DocumentObject(rowId, ObjectType.TABLE_ROW, tableId, rowOrder);

            // Row CMS metadata
            HtmlEnrichment rowEnr = new HtmlEnrichment();
            rowEnr.setCmsId(rowElem.id());
            if (rowElem.hasAttr("data-row-type")) {
                rowEnr.setRowType(rowElem.attr("data-row-type"));
            }
            if (rowElem.hasAttr("data-row-parent")) {
                rowEnr.setRowParent(rowElem.attr("data-row-parent"));
            }
            String rowClass = rowElem.className();
            if (rowClass != null) {
                for (String cls : rowClass.split("\\s+")) {
                    if (cls.startsWith("level-")) {
                        try {
                            rowEnr.setRowLevel(Integer.parseInt(cls.substring(6)));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            row.setHtmlEnrichment(rowEnr);

            // Process cells
            Elements cells = rowElem.children();
            int cellCount = 0;
            for (Element cellElem : cells) {
                String cellTag = cellElem.tagName().toLowerCase();
                if (!cellTag.equals("td") && !cellTag.equals("th")) continue;

                cellCount++;
                String cellId = nextId("cell_");
                DocumentObject cell = new DocumentObject(cellId, ObjectType.TABLE_CELL, rowId, cellCount);

                // Cell CMS metadata
                HtmlEnrichment cellEnr = new HtmlEnrichment();
                cellEnr.setCmsId(cellElem.id());

                // Extract input control
                InputControl ctrl = extractInputControl(cellElem);
                if (ctrl != null) {
                    cellEnr.setInputControl(ctrl);
                }
                cell.setHtmlEnrichment(cellEnr);
                doc.addObject(cell);

                // Extract cell text content as a paragraph child
                String cellText = cellElem.text().trim();
                if (!cellText.isEmpty()) {
                    String pId = nextId("p_");
                    DocumentObject para = new DocumentObject(pId, ObjectType.PARAGRAPH, cellId, 1);
                    para.setText(cellText);
                    doc.addObject(para);
                }

                // Build header signature from first row
                if (rowOrder == 1) {
                    if (headerSig.length() > 0) headerSig.append(" | ");
                    headerSig.append(cellText);
                }
            }
            if (cellCount > colCount) colCount = cellCount;

            row.putProperty("cell_count", cellCount);
            doc.addObject(row);
        }

        // Set table properties
        table.putProperty("rows", rowCount);
        table.putProperty("cols", colCount);
        if (headerSig.length() > 0) {
            table.putProperty("header_signature", headerSig.toString());
        }
        doc.addObject(table);
    }

    // ========================================================================
    // PARAGRAPH EXTRACTION
    // ========================================================================

    private void extractParagraph(Element elem, String parentId, int orderIndex, CanonicalDocument doc, String style) {
        String text = elem.text().trim();
        if (text.isEmpty()) return;

        String pId = nextId("p_");
        DocumentObject para = new DocumentObject(pId, ObjectType.PARAGRAPH, parentId, orderIndex);
        para.setText(text);
        if (style != null && !style.isEmpty()) {
            para.setStyle(style);
        }

        // Section part ID
        if (elem.hasAttr("data-section-part-id")) {
            HtmlEnrichment enr = new HtmlEnrichment();
            enr.setSectionPartId(elem.attr("data-section-part-id"));
            para.setHtmlEnrichment(enr);
        }

        doc.addObject(para);
    }

    // ========================================================================
    // LIST EXTRACTION
    // ========================================================================

    private void extractList(Element listElem, String parentId, int orderIndex, CanonicalDocument doc) {
        // Extract list as paragraph objects for each <li>
        int liOrder = 0;
        for (Element li : listElem.select("li")) {
            liOrder++;
            String text = li.text().trim();
            if (text.isEmpty()) continue;

            String pId = nextId("p_");
            DocumentObject para = new DocumentObject(pId, ObjectType.LIST_ITEM, parentId, orderIndex * 100 + liOrder);
            para.setText(text);

            if (listElem.hasAttr("data-section-part-id")) {
                HtmlEnrichment enr = new HtmlEnrichment();
                enr.setSectionPartId(listElem.attr("data-section-part-id"));
                para.setHtmlEnrichment(enr);
            }

            doc.addObject(para);
        }
    }

    // ========================================================================
    // INPUT CONTROL EXTRACTION (same logic as HtmlCanonicalEnricher)
    // ========================================================================

    private InputControl extractInputControl(Element htmlCell) {
        Element input = htmlCell.selectFirst("input");
        if (input != null) {
            InputControl ctrl = new InputControl();
            ctrl.setControlId(input.id());
            ctrl.setCssClass(input.className());

            boolean hasSignoff = input.hasAttr("data-signoff");
            boolean hasTarget = input.hasAttr("data-target");
            boolean hasDrillDown = input.hasAttr("data-drill-down");

            if (hasSignoff) {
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

            Elements options = select.select("option");
            List<String> optionValues = new ArrayList<>();
            for (Element opt : options) {
                String text = opt.text().trim();
                if (!text.isEmpty()) optionValues.add(text);
            }
            if (!optionValues.isEmpty()) ctrl.setOptions(optionValues);

            return ctrl;
        }

        return null;
    }

    // ========================================================================
    // MAIN
    // ========================================================================

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("Usage: HtmlCanonicalExtractor <annotated.html>");
            System.out.println("  Creates a canonical JSON directly from BA-annotated HTML");
            System.out.println("  (for documents that have no corresponding .docx file).");
            System.out.println();
            System.out.println("Output: <name>_canonical.json next to the HTML file.");
            return;
        }

        File htmlFile = new File(args[0]);
        if (!htmlFile.exists()) {
            System.err.println("HTML file not found: " + htmlFile.getAbsolutePath());
            return;
        }

        System.out.println("Extracting canonical model from HTML: " + htmlFile.getName());
        HtmlCanonicalExtractor extractor = new HtmlCanonicalExtractor();
        CanonicalDocument doc = extractor.extract(htmlFile);

        // Write output
        String outName = htmlFile.getName().replace(".html", "_canonical.json");
        File outFile = new File(htmlFile.getParent(), outName);
        CanonicalModelSerializer.writeJson(doc, outFile);

        System.out.println("Done. Output: " + outFile.getAbsolutePath());
        System.out.println("  Objects: " + doc.getObjects().size());

        // Print tables
        long tableCount = doc.getObjects().stream()
                .filter(o -> o.getType() == ObjectType.TABLE).count();
        long rowCount = doc.getObjects().stream()
                .filter(o -> o.getType() == ObjectType.TABLE_ROW).count();
        long cellCount = doc.getObjects().stream()
                .filter(o -> o.getType() == ObjectType.TABLE_CELL).count();
        long withControls = doc.getObjects().stream()
                .filter(o -> o.getHtmlEnrichment() != null && o.getHtmlEnrichment().getInputControl() != null)
                .count();

        System.out.println("  Tables: " + tableCount);
        System.out.println("  Rows:   " + rowCount);
        System.out.println("  Cells:  " + cellCount);
        System.out.println("  Cells with input controls: " + withControls);
    }
}

