package com.knowledgecoach.kb.inputprocessor.canonical;

import com.knowledgecoach.kb.inputprocessor.model.*;
import org.apache.poi.xwpf.usermodel.*;
import org.apache.xmlbeans.XmlCursor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.*;

import java.io.File;
import java.io.FileInputStream;
import java.util.*;

/**
 * Extracts a .docx file into a CanonicalDocument model.
 * Walks the OOXML structure and builds objects, comments, tracked changes,
 * and comment anchors with full table ancestry.
 */
public class DocxExtractor {

    private int objectCounter = 0;
    private final Map<String, String> commentRangeStartToObjectId = new LinkedHashMap<>();
    private final Map<String, String> commentRangeEndToObjectId = new LinkedHashMap<>();
    private final Map<String, String> commentRangeStartContainer = new LinkedHashMap<>();
    private final Map<String, String> commentRangeStartRunId = new LinkedHashMap<>();
    private final Map<String, String> commentRangeEndRunId = new LinkedHashMap<>();
    // NEW: position of the w:commentReference balloon marker (used as a
    // proximity anchor when a comment has no rangeStart/rangeEnd selection).
    private final Map<String, String> commentReferenceParaId = new LinkedHashMap<>();
    private final Map<String, String> commentReferenceRunId = new LinkedHashMap<>();
    private final Map<String, String> commentReferenceContainerId = new LinkedHashMap<>();

    public CanonicalDocument extract(File docxFile) throws Exception {
        CanonicalDocument canon = new CanonicalDocument(docxFile.getName());

        try (FileInputStream fis = new FileInputStream(docxFile);
             XWPFDocument doc = new XWPFDocument(fis)) {

            // --- Extract structure ---
            String sectionId = newId("sec");
            canon.addObject(new DocumentObject(sectionId, ObjectType.SECTION, null, 1));

            int bodyOrder = 0;
            for (IBodyElement elem : doc.getBodyElements()) {
                bodyOrder++;
                if (elem instanceof XWPFParagraph) {
                    extractParagraph((XWPFParagraph) elem, sectionId, bodyOrder, canon, null, null, null);
                } else if (elem instanceof XWPFTable) {
                    extractTable((XWPFTable) elem, sectionId, bodyOrder, canon);
                }
            }

            // --- Extract comments ---
            extractComments(doc, canon);

            // --- Build comment markers registry ---
            buildMarkerRegistry(canon);

            // --- Extract tracked changes (summary level) ---
            extractTrackedChanges(doc, canon);
        }

        return canon;
    }

    // ========== PARAGRAPHS ==========

    /**
     * Extracts a paragraph and all its runs in a SINGLE PASS over the XML children.
     * This allows us to determine exactly which run a commentRangeStart/End falls
     * before/after, giving us run-level anchor precision.
     *
     * XML child order example:
     *   <w:commentRangeStart w:id="3"/>
     *   <w:r>...</w:r>          ← run 1 (start_run for comment 3)
     *   <w:r>...</w:r>          ← run 2
     *   <w:commentRangeEnd w:id="3"/>
     *   <w:r>...</w:r>          ← run 3 (end_run is run 2 — the last run before rangeEnd)
     */
    private String extractParagraph(XWPFParagraph para, String parentId, int order,
                                    CanonicalDocument canon,
                                    String tableId, String rowId, String cellId) {
        String paraId = newId("p");
        DocumentObject obj = new DocumentObject(paraId, ObjectType.PARAGRAPH, parentId, order);
        obj.setText(para.getText());
        if (para.getStyle() != null) obj.setStyle(para.getStyle());

        // Store w:paraId if present (via XML attribute)
        CTP ctp = para.getCTP();
        String wParaId = ctp.getDomNode().getAttributes().getNamedItemNS(
                "http://schemas.microsoft.com/office/word/2010/wordml", "paraId") != null ?
                ctp.getDomNode().getAttributes().getNamedItemNS(
                        "http://schemas.microsoft.com/office/word/2010/wordml", "paraId").getNodeValue() : null;
        if (wParaId != null) {
            obj.putProperty("w_para_id", wParaId);
        }

        canon.addObject(obj);

        // Single-pass: walk XML children to extract runs AND resolve comment markers to run level
        // pendingStarts: comment IDs whose rangeStart appeared but no run has been seen yet after it
        Set<String> pendingStarts = new LinkedHashSet<>();
        String lastRunId = null;
        int runOrder = 0;
        int runIdx = 0; // index into para.getRuns()
        List<XWPFRun> runs = para.getRuns();

        javax.xml.namespace.QName W_ID = new javax.xml.namespace.QName(
                "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "id");

        XmlCursor cursor = ctp.newCursor();
        try {
            if (cursor.toFirstChild()) {
                do {
                    String localName = cursor.getName() != null ? cursor.getName().getLocalPart() : "";

                    if ("r".equals(localName)) {
                        // This is a w:r element — extract the run
                        if (runIdx < runs.size()) {
                            runOrder++;
                            String runId = extractRunFromPara(runs.get(runIdx), paraId, runOrder, canon);
                            runIdx++;

                            // Any pending commentRangeStarts get this as their start_run
                            for (String cmtWordId : pendingStarts) {
                                commentRangeStartRunId.put(cmtWordId, runId);
                            }
                            pendingStarts.clear();

                            // NEW: scan this run for w:commentReference (balloon)
                            // markers — these anchor "point" comments (no range).
                            scanCommentReferences(cursor, W_ID, paraId, runId, cellId);

                            lastRunId = runId;
                        }
                    } else if ("del".equals(localName)) {
                        // Tracked deletion — skip these runs entirely
                        // Count how many w:r children are inside w:del so we can advance runIdx
                        XmlCursor delCursor = cursor.newCursor();
                        try {
                            if (delCursor.toFirstChild()) {
                                do {
                                    String delChild = delCursor.getName() != null ? delCursor.getName().getLocalPart() : "";
                                    if ("r".equals(delChild)) {
                                        // This deleted run may or may not be in para.getRuns() depending on POI version
                                        // POI typically does NOT include deleted runs in getRuns(), so don't advance
                                    }
                                } while (delCursor.toNextSibling());
                            }
                        } finally {
                            delCursor.dispose();
                        }
                    } else if ("ins".equals(localName)) {
                        // Tracked insertion — extract the runs inside (they ARE current content)
                        XmlCursor insCursor = cursor.newCursor();
                        try {
                            if (insCursor.toFirstChild()) {
                                do {
                                    String insChild = insCursor.getName() != null ? insCursor.getName().getLocalPart() : "";
                                    if ("r".equals(insChild) && runIdx < runs.size()) {
                                        runOrder++;
                                        String runId = extractRunFromPara(runs.get(runIdx), paraId, runOrder, canon);
                                        runIdx++;
                                        for (String cmtWordId : pendingStarts) {
                                            commentRangeStartRunId.put(cmtWordId, runId);
                                        }
                                        pendingStarts.clear();
                                        // NEW: capture balloon markers inside tracked-insert runs
                                        scanCommentReferences(insCursor, W_ID, paraId, runId, cellId);
                                        lastRunId = runId;
                                    }
                                } while (insCursor.toNextSibling());
                            }
                        } finally {
                            insCursor.dispose();
                        }
                    } else if ("commentRangeStart".equals(localName)) {
                        String cmtWordId = cursor.getAttributeText(W_ID);
                        if (cmtWordId != null) {
                            commentRangeStartToObjectId.put(cmtWordId, paraId);
                            if (cellId != null) commentRangeStartContainer.put(cmtWordId, cellId);
                            pendingStarts.add(cmtWordId);
                        }
                    } else if ("commentRangeEnd".equals(localName)) {
                        String cmtWordId = cursor.getAttributeText(W_ID);
                        if (cmtWordId != null) {
                            commentRangeEndToObjectId.put(cmtWordId, paraId);
                            // The end_run is the last run we saw before this marker
                            if (lastRunId != null) {
                                commentRangeEndRunId.put(cmtWordId, lastRunId);
                            }
                        }
                    } else if ("commentReference".equals(localName)) {
                        // Paragraph-level reference (rare). Treat as proximity
                        // anchor at this paragraph; the last run we saw becomes
                        // the run anchor if available.
                        String cmtWordId = cursor.getAttributeText(W_ID);
                        if (cmtWordId != null) {
                            commentReferenceParaId.putIfAbsent(cmtWordId, paraId);
                            if (lastRunId != null) commentReferenceRunId.putIfAbsent(cmtWordId, lastRunId);
                            if (cellId != null) commentReferenceContainerId.putIfAbsent(cmtWordId, cellId);
                        }
                    }
                } while (cursor.toNextSibling());
            }
        } finally {
            cursor.dispose();
        }

        // Extract any remaining runs not reached by cursor (shouldn't happen, but safety)
        while (runIdx < runs.size()) {
            runOrder++;
            extractRunFromPara(runs.get(runIdx), paraId, runOrder, canon);
            runIdx++;
        }

        return paraId;
    }

    // ========== RUNS ==========

    private String extractRunFromPara(XWPFRun run, String paraId, int order, CanonicalDocument canon) {
        String runId = newId("r");
        DocumentObject obj = new DocumentObject(runId, ObjectType.RUN, paraId, order);
        obj.setText(run.text());

        Map<String, Object> props = new LinkedHashMap<>();
        if (run.isBold()) props.put("bold", true);
        if (run.isItalic()) props.put("italic", true);
        if (run.getUnderline() != UnderlinePatterns.NONE) props.put("underline", run.getUnderline().name());
        if (run.isStrikeThrough()) props.put("strikethrough", true);
        if (run.getFontSizeAsDouble() != null) props.put("font_size", run.getFontSizeAsDouble());
        if (run.getFontFamily() != null) props.put("font_family", run.getFontFamily());
        if (!props.isEmpty()) obj.setProperties(props);

        canon.addObject(obj);
        return runId;
    }

    // ========== TABLES ==========

    private void extractTable(XWPFTable table, String parentId, int order, CanonicalDocument canon) {
        String tableId = newId("tbl");
        DocumentObject tblObj = new DocumentObject(tableId, ObjectType.TABLE, parentId, order);

        // Capture table dimensions as properties
        tblObj.putProperty("rows", table.getNumberOfRows());
        if (table.getNumberOfRows() > 0) {
            tblObj.putProperty("cols", table.getRow(0).getTableCells().size());
        }

        // First-row text signature for matching
        String sig = getTableSignature(table);
        if (sig != null && !sig.isEmpty()) {
            tblObj.putProperty("header_signature", sig);
        }

        canon.addObject(tblObj);

        int rowOrder = 0;
        for (XWPFTableRow row : table.getRows()) {
            rowOrder++;
            extractRow(row, tableId, rowOrder, canon);
        }
    }

    private void extractRow(XWPFTableRow row, String tableId, int order, CanonicalDocument canon) {
        // Skip rows that are tracked deletions (w:trPr/w:del) — checked structurally via the
        // CTTrPr API rather than substring-matching the row's raw XML, which could false-positive
        // if a cell's own text/comment happened to contain the literal string "<w:del ".
        if (isRowDeleted(row.getCtRow())) {
            return; // This row was deleted — skip it
        }

        String rowId = newId("row");
        DocumentObject rowObj = new DocumentObject(rowId, ObjectType.TABLE_ROW, tableId, order);
        rowObj.putProperty("cell_count", row.getTableCells().size());
        canon.addObject(rowObj);

        int cellOrder = 0;
        for (XWPFTableCell cell : row.getTableCells()) {
            cellOrder++;
            extractCell(cell, tableId, rowId, cellOrder, canon);
        }
    }

    private boolean isRowDeleted(CTRow ctRow) {
        return ctRow.isSetTrPr() && ctRow.getTrPr().isSetDel();
    }

    private void extractCell(XWPFTableCell cell, String tableId, String rowId, int order, CanonicalDocument canon) {
        String cellId = newId("cell");
        DocumentObject cellObj = new DocumentObject(cellId, ObjectType.TABLE_CELL, rowId, order);

        // Capture merge info
        CTTc ctTc = cell.getCTTc();
        if (ctTc.getTcPr() != null) {
            CTTcPr tcPr = ctTc.getTcPr();
            if (tcPr.getGridSpan() != null) {
                cellObj.putProperty("colspan", tcPr.getGridSpan().getVal().intValue());
            }
            if (tcPr.getVMerge() != null) {
                String mergeVal = tcPr.getVMerge().getVal() != null ?
                        tcPr.getVMerge().getVal().toString() : "continue";
                cellObj.putProperty("vmerge", mergeVal);
            }
        }

        canon.addObject(cellObj);

        // Extract paragraphs inside cell
        int paraOrder = 0;
        for (XWPFParagraph para : cell.getParagraphs()) {
            paraOrder++;
            extractParagraph(para, cellId, paraOrder, canon, tableId, rowId, cellId);
        }

        // Extract nested tables inside cell
        for (XWPFTable nested : cell.getTables()) {
            paraOrder++;
            extractTable(nested, cellId, paraOrder, canon);
        }
    }

    // ========== COMMENT RANGE MARKERS ==========

    /**
     * Extracts the text content between startRunId and endRunId within the given paragraph.
     * Walks the objects list to collect run text in order.
     */
    private String extractSelectedText(CanonicalDocument canon, String startRunId, String endRunId, String paraId) {
        if (startRunId == null && endRunId == null) return null;

        List<DocumentObject> objects = canon.getObjects();
        StringBuilder sb = new StringBuilder();
        boolean collecting = (startRunId == null); // if no startRun, start from beginning

        for (DocumentObject obj : objects) {
            if (obj.getType() != ObjectType.RUN) continue;
            if (!paraId.equals(obj.getParentId())) continue;

            if (obj.getId().equals(startRunId)) collecting = true;
            if (collecting && obj.getText() != null) sb.append(obj.getText());
            if (obj.getId().equals(endRunId)) break;
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    // ========== COMMENTS ==========

    /** Regex patterns that pull structured tokens out of comment text. */
    private static final java.util.regex.Pattern[] TOKEN_PATTERNS = new java.util.regex.Pattern[] {
            java.util.regex.Pattern.compile("\\bID\\s*#\\s*\\d+", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\(Clear If\\)", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\(Associated\\)", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\bReset on RF\\b", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\bReset on Rollforward\\b", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\b(Yes|No|N/A)\\b"),
    };

    private static java.util.List<String> extractStructuredTokens(String text) {
        if (text == null || text.isEmpty()) return java.util.Collections.emptyList();
        java.util.LinkedHashSet<String> tokens = new java.util.LinkedHashSet<>();
        for (java.util.regex.Pattern p : TOKEN_PATTERNS) {
            java.util.regex.Matcher m = p.matcher(text);
            while (m.find()) tokens.add(m.group().trim());
        }
        return new java.util.ArrayList<>(tokens);
    }

    /**
     * Walks UP the canonical object tree from a starting id to populate the
     * full ancestry (paragraph/cell/row/table/section) onto the supplied
     * anchor. Idempotent — only sets fields that aren't already filled.
     */
    private static void populateAnchorAncestry(CommentAnchor anchor, String startId, CanonicalDocument canon) {
        if (startId == null) return;
        java.util.Map<String, DocumentObject> idx = new java.util.HashMap<>();
        for (DocumentObject o : canon.getObjects()) idx.put(o.getId(), o);

        String cur = startId;
        int depth = 0;
        while (cur != null && depth < 32) {
            DocumentObject obj = idx.get(cur);
            if (obj == null) break;
            switch (obj.getType()) {
                case PARAGRAPH:
                    if (anchor.getParagraphId() == null) anchor.setParagraphId(obj.getId());
                    break;
                case TABLE_CELL:
                    if (anchor.getCellId() == null) anchor.setCellId(obj.getId());
                    break;
                case TABLE_ROW:
                    if (anchor.getRowId() == null) anchor.setRowId(obj.getId());
                    break;
                case TABLE:
                    if (anchor.getTableId() == null) anchor.setTableId(obj.getId());
                    break;
                case SECTION:
                    if (anchor.getSectionId() == null) anchor.setSectionId(obj.getId());
                    break;
                default:
                    break;
            }
            cur = obj.getParentId();
            depth++;
        }
        // Materialize the most-specific resolution so downstream code (and
        // serialized JSON) always carry it.
        anchor.resolveMostSpecificObjectId();
    }

    /**
     * Scan the current cursor element (a {@code w:r}) for nested
     * {@code w:commentReference} children and record their position.
     * These are the balloon markers MS Word renders in the right margin
     * for comments that have no selected text range.
     *
     * The cursor is restored before return.
     */
    private void scanCommentReferences(XmlCursor outerCursor,
                                       javax.xml.namespace.QName wIdQName,
                                       String paraId,
                                       String runId,
                                       String cellId) {
        XmlCursor sub = outerCursor.newCursor();
        try {
            if (sub.toFirstChild()) {
                do {
                    String childLocal = sub.getName() != null ? sub.getName().getLocalPart() : "";
                    if ("commentReference".equals(childLocal)) {
                        String cmtWordId = sub.getAttributeText(wIdQName);
                        if (cmtWordId != null) {
                            // putIfAbsent — keep the first sighting (some authors
                            // wrap the same comment in multiple runs).
                            commentReferenceParaId.putIfAbsent(cmtWordId, paraId);
                            commentReferenceRunId.putIfAbsent(cmtWordId, runId);
                            if (cellId != null) {
                                commentReferenceContainerId.putIfAbsent(cmtWordId, cellId);
                            }
                        }
                    }
                } while (sub.toNextSibling());
            }
        } finally {
            sub.dispose();
        }
    }

    private void extractComments(XWPFDocument doc, CanonicalDocument canon) {
        XWPFComments comments = doc.getDocComments();
        if (comments == null) return;

        for (XWPFComment wc : comments.getComments()) {
            String cmtId = "cmt_" + wc.getId();
            Comment comment = new Comment(
                    cmtId,
                    wc.getId(),
                    wc.getAuthor(),
                    wc.getDate() != null ? wc.getDate().toString() : null,
                    wc.getText()
            );

            // Extract structured tokens from the full comment text (for
            // matcher hints and human review). Tokens land on both the
            // comment and each of its anchors.
            java.util.List<String> tokens = extractStructuredTokens(wc.getText());
            if (!tokens.isEmpty()) comment.setExtractedTokens(tokens);

            // Resolve anchor
            String wordId = wc.getId();
            String startParaId = commentRangeStartToObjectId.get(wordId);
            String endParaId = commentRangeEndToObjectId.get(wordId);
            String containerId = commentRangeStartContainer.get(wordId);

            if (startParaId != null) {
                String startRunId = commentRangeStartRunId.get(wordId);
                String endRunId = commentRangeEndRunId.get(wordId);
                CommentAnchor anchor;

                if (startParaId.equals(endParaId) || endParaId == null) {
                    if (startRunId != null || endRunId != null) {
                        // Text range within a single paragraph — run-level precision
                        String selectedText = extractSelectedText(canon, startRunId, endRunId, startParaId);
                        anchor = CommentAnchor.textRangeAnchor(startParaId, startRunId, endRunId, selectedText);
                    } else {
                        // Whole paragraph — object-level anchor
                        anchor = CommentAnchor.objectAnchor(startParaId);
                    }
                } else {
                    // Spans multiple paragraphs — text range
                    String selectedText = extractSelectedText(canon, startRunId, endRunId, startParaId);
                    anchor = CommentAnchor.textRangeAnchor(startParaId, startRunId, endRunId, selectedText);
                    anchor.setTargetObjectId(endParaId);
                }
                if (containerId != null) {
                    anchor.setCellId(containerId);
                }

                // NEW: populate full ancestor chain by climbing the canonical
                // tree from the start paragraph. This guarantees the renderer
                // always has a stable, structural target (cell > paragraph >
                // row > table > section) for each rule, even when the Word
                // anchor itself is at run-level.
                populateAnchorAncestry(anchor, startParaId, canon);
                // Re-climb from cell/end ids in case the anchor crosses cells
                // — this keeps any non-null ancestry but fills missing pieces.
                if (containerId != null) populateAnchorAncestry(anchor, containerId, canon);
                if (endParaId != null && !endParaId.equals(startParaId)) {
                    populateAnchorAncestry(anchor, endParaId, canon);
                }

                // Propagate structured tokens onto the anchor too.
                for (String t : tokens) anchor.addStructuredToken(t);

                comment.addAnchor(anchor);
            } else {
                // ===== Fallback: no commentRangeStart/End — try the balloon
                // reference position. This handles "point" comments where the
                // author clicked without selecting text. We still build a real
                // anchor and populate full ancestry; the anchor is tagged
                // anchorSource=REFERENCE so the renderer/UI can show it as a
                // proximity anchor (e.g. dotted outline, "near this paragraph"
                // label) rather than a precise text-range highlight.
                String refParaId = commentReferenceParaId.get(wordId);
                String refRunId  = commentReferenceRunId.get(wordId);
                String refCellId = commentReferenceContainerId.get(wordId);

                if (refParaId != null) {
                    CommentAnchor anchor = CommentAnchor.referenceAnchor(refParaId, refRunId);
                    if (refCellId != null) anchor.setCellId(refCellId);
                    populateAnchorAncestry(anchor, refParaId, canon);
                    if (refCellId != null) populateAnchorAncestry(anchor, refCellId, canon);
                    for (String t : tokens) anchor.addStructuredToken(t);
                    comment.addAnchor(anchor);
                }
                // If even the reference marker is missing (extremely rare —
                // would mean the comment is orphaned in the .docx), the
                // comment is still recorded with zero anchors so a human can
                // see it in Alfresco's "unanchored comments" tray.
            }

            canon.addComment(comment);
        }
    }

    // ========== TRACKED CHANGES ==========

    private void extractTrackedChanges(XWPFDocument doc, CanonicalDocument canon) {
        CTDocument1 ctDoc = doc.getDocument();
        String xml = ctDoc.toString();

        // Extract insertions
        extractChangesByTag(xml, "w:ins", TrackedChange.ChangeType.INSERTION, canon);
        // Extract deletions
        extractChangesByTag(xml, "w:del", TrackedChange.ChangeType.DELETION, canon);
    }

    private void extractChangesByTag(String xml, String tag, TrackedChange.ChangeType type, CanonicalDocument canon) {
        String openTag = "<" + tag + " ";
        int idx = 0;
        int seq = 0;
        while ((idx = xml.indexOf(openTag, idx)) != -1) {
            seq++;
            String id = newId(type == TrackedChange.ChangeType.INSERTION ? "ins" : "del");

            // Extract w:id attribute
            String revId = extractAttr(xml, idx, "w:id");
            String author = extractAttr(xml, idx, "w:author");
            String date = extractAttr(xml, idx, "w:date");

            TrackedChange tc = new TrackedChange(id, type, revId, author, date);
            canon.addTrackedChange(tc);

            idx += openTag.length();
        }
    }

    private String extractAttr(String xml, int startIdx, String attrName) {
        // Bound the search to this element's own opening tag (up to its closing '>'), not a
        // fixed byte window — attribute order/count is unbounded, so any fixed window can miss
        // attributes that legitimately sit further into a long tag.
        int tagEnd = xml.indexOf('>', startIdx);
        int searchEnd = tagEnd >= 0 ? tagEnd : xml.length();
        String region = xml.substring(startIdx, searchEnd);
        String key = attrName + "=\"";
        int attrIdx = region.indexOf(key);
        if (attrIdx < 0) return null;
        int valStart = attrIdx + key.length();
        int valEnd = region.indexOf('"', valStart);
        if (valEnd < 0) return null;
        return region.substring(valStart, valEnd);
    }

    // ========== MARKER REGISTRY ==========

    private void buildMarkerRegistry(CanonicalDocument canon) {
        Map<String, Integer> authorCounts = new LinkedHashMap<>();
        for (Comment c : canon.getComments()) {
            authorCounts.merge(c.getAuthor(), 1, Integer::sum);
        }
        for (Map.Entry<String, Integer> entry : authorCounts.entrySet()) {
            String author = entry.getKey();
            Comment.FunctionalType ft = Comment.classifyAuthor(author);
            boolean isKnown = (ft != Comment.FunctionalType.UNKNOWN_SYSTEM && ft != Comment.FunctionalType.HUMAN)
                    || ft == Comment.FunctionalType.HUMAN && (author == null || author.contains(" "));
            // If classified as a known system type, it's known
            isKnown = (ft != Comment.FunctionalType.UNKNOWN_SYSTEM && ft != Comment.FunctionalType.HUMAN);
            canon.addCommentMarker(new CommentMarker(author, ft, isKnown, entry.getValue()));
        }
    }

    // ========== UTILITIES ==========

    private String newId(String prefix) {
        objectCounter++;
        return prefix + "_" + String.format("%04d", objectCounter);
    }

    private String getTableSignature(XWPFTable table) {
        if (table.getNumberOfRows() == 0) return "";
        XWPFTableRow firstRow = table.getRow(0);
        StringBuilder sb = new StringBuilder();
        for (XWPFTableCell cell : firstRow.getTableCells()) {
            if (sb.length() > 0) sb.append(" | ");
            String t = cell.getText().replace("\n", " ").trim();
            if (t.length() > 50) t = t.substring(0, 50) + "...";
            sb.append(t);
        }
        return sb.toString();
    }

    // ========== MAIN ==========

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("Usage: DocxExtractor <path-to-input.docx>");
            System.out.println("  Writes <input>_canonical.json next to the input file.");
            return;
        }
        File file = new File(args[0]);
        if (!file.exists()) {
            System.out.println("File not found: " + file.getAbsolutePath());
            return;
        }

        System.out.println("Extracting: " + file.getName());
        DocxExtractor extractor = new DocxExtractor();
        CanonicalDocument canon = extractor.extract(file);

        // Write JSON
        File output = new File(file.getParent(), file.getName().replace(".docx", "_canonical.json"));
        CanonicalModelSerializer.writeJson(canon, output);

        System.out.println("Done. Output: " + output.getAbsolutePath());
        System.out.println("  Objects:         " + canon.getObjects().size());
        System.out.println("  Comments:        " + canon.getComments().size());
        System.out.println("  Tracked changes: " + canon.getTrackedChanges().size());
        System.out.println("  Markers:         " + canon.getCommentMarkers().size());

        // Print marker registry
        System.out.println("\n  Comment markers:");
        for (CommentMarker m : canon.getCommentMarkers()) {
            System.out.printf("    %-15s -> %-15s known=%s count=%d%n",
                    m.getAuthor(), m.getFunctionalType().getValue(), m.isKnown(), m.getCount());
        }
    }
}

