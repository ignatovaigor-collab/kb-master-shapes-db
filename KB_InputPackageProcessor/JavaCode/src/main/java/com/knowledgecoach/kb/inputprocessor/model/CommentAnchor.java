package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * Defines how a comment is anchored to the document structure.
 * Two types:
 *   OBJECT  — comment applies to a whole object (cell, row, paragraph)
 *   TEXT_RANGE — comment applies to a span of runs within a paragraph
 *
 * NEW (pivot): captures the FULL ancestor chain of the anchored object
 * (paragraph -> cell -> row -> table -> section) plus run/bookmark indices
 * and any structured tokens parsed from the comment text. This lets the
 * downstream renderer always have a meaningful HTML target id even if the
 * primary anchor is at run-level, and lets human reviewers in Alfresco see
 * exactly where each rule was attached in the original Word document.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CommentAnchor {

    public enum AnchorType { OBJECT, TEXT_RANGE }

    /**
     * How this anchor was derived from the Word XML:
     *   RANGE     — comment had {@code w:commentRangeStart}/{@code w:commentRangeEnd}
     *               (author selected actual text). Position is exact.
     *   REFERENCE — comment had only a {@code w:commentReference} balloon marker
     *               (author clicked, didn't select). Position is a proximity
     *               anchor: the run/paragraph where the marker sits in the body.
     *               These render in Word's right margin balloon next to that point.
     */
    public enum AnchorSource { RANGE, REFERENCE }

    @JsonProperty("anchor_type")
    private AnchorType anchorType;

    @JsonProperty("anchor_source")
    private AnchorSource anchorSource;

    @JsonProperty("target_object_id")
    private String targetObjectId;

    /** For TEXT_RANGE: the paragraph or cell containing the range */
    @JsonProperty("container_object_id")
    private String containerObjectId;

    @JsonProperty("start_run_id")
    private String startRunId;

    @JsonProperty("end_run_id")
    private String endRunId;

    /** Numeric run offsets within the containing paragraph (1-based, inclusive). */
    @JsonProperty("start_run_index")
    private Integer startRunIndex;

    @JsonProperty("end_run_index")
    private Integer endRunIndex;

    @JsonProperty("selected_text")
    private String selectedText;

    /** Bookmark IDs that delimit the anchor range (if present in the .docx). */
    @JsonProperty("start_bookmark_id")
    private String startBookmarkId;

    @JsonProperty("end_bookmark_id")
    private String endBookmarkId;

    /** Full ancestor chain (most-specific to least-specific). */
    @JsonProperty("paragraph_id")
    private String paragraphId;

    @JsonProperty("table_id")
    private String tableId;

    @JsonProperty("row_id")
    private String rowId;

    @JsonProperty("cell_id")
    private String cellId;

    @JsonProperty("section_id")
    private String sectionId;

    /**
     * Pre-computed: the most specific (deepest) ancestor object id we resolved
     * for this anchor. Render targets prefer this. Order: cell > paragraph >
     * row > table > section > targetObjectId.
     */
    @JsonProperty("most_specific_object_id")
    private String mostSpecificObjectId;

    /**
     * Object type of the most-specific resolved target (e.g. "tableCell",
     * "paragraph", "tableRow"). Used by the Alfresco renderer to populate
     * parameterType in <script id="rules">.
     */
    @JsonProperty("most_specific_object_type")
    private String mostSpecificObjectType;

    /**
     * Structured tokens parsed from the comment text near this anchor
     * (e.g. ["ID#7", "(Clear If)", "Yes"]). Helps the matcher and humans.
     */
    @JsonProperty("structured_tokens")
    private List<String> structuredTokens;

    public CommentAnchor() {}

    /** Factory: object-level anchor */
    public static CommentAnchor objectAnchor(String targetObjectId) {
        CommentAnchor a = new CommentAnchor();
        a.anchorType = AnchorType.OBJECT;
        a.anchorSource = AnchorSource.RANGE;
        a.targetObjectId = targetObjectId;
        return a;
    }

    /** Factory: text-range anchor */
    public static CommentAnchor textRangeAnchor(String containerObjectId, String startRunId, String endRunId, String selectedText) {
        CommentAnchor a = new CommentAnchor();
        a.anchorType = AnchorType.TEXT_RANGE;
        a.anchorSource = AnchorSource.RANGE;
        a.containerObjectId = containerObjectId;
        a.startRunId = startRunId;
        a.endRunId = endRunId;
        a.selectedText = selectedText;
        return a;
    }

    /**
     * Factory: proximity anchor derived from a {@code w:commentReference}
     * marker (the balloon point — no selected text). The renderer should
     * treat these as "best-effort positional" anchors so analysts know the
     * comment was attached near a point, not over a span.
     */
    public static CommentAnchor referenceAnchor(String paragraphId, String runId) {
        CommentAnchor a = new CommentAnchor();
        a.anchorType = AnchorType.OBJECT;          // structurally object-level
        a.anchorSource = AnchorSource.REFERENCE;   // but derived from a point marker
        a.paragraphId = paragraphId;
        a.targetObjectId = paragraphId;
        if (runId != null) {
            a.startRunId = runId;
            a.endRunId = runId;
        }
        return a;
    }

    /**
     * Computes (and caches) the most-specific object id from the ancestry
     * chain. Order of preference: cell > paragraph > row > table > section >
     * targetObjectId > containerObjectId.
     */
    @JsonIgnore
    public String resolveMostSpecificObjectId() {
        if (mostSpecificObjectId != null) return mostSpecificObjectId;
        if (cellId != null)        { mostSpecificObjectId = cellId;        mostSpecificObjectType = "tableCell"; }
        else if (paragraphId != null) { mostSpecificObjectId = paragraphId; mostSpecificObjectType = "paragraph"; }
        else if (rowId != null)    { mostSpecificObjectId = rowId;         mostSpecificObjectType = "tableRow"; }
        else if (tableId != null)  { mostSpecificObjectId = tableId;       mostSpecificObjectType = "table"; }
        else if (sectionId != null){ mostSpecificObjectId = sectionId;     mostSpecificObjectType = "section"; }
        else if (targetObjectId != null) { mostSpecificObjectId = targetObjectId; }
        else if (containerObjectId != null) { mostSpecificObjectId = containerObjectId; }
        return mostSpecificObjectId;
    }

    /** Add a structured token (e.g. "ID#7"); creates the list lazily. */
    public void addStructuredToken(String tok) {
        if (tok == null || tok.isEmpty()) return;
        if (structuredTokens == null) structuredTokens = new ArrayList<>();
        if (!structuredTokens.contains(tok)) structuredTokens.add(tok);
    }

    // --- Getters / Setters ---

    public AnchorType getAnchorType() { return anchorType; }
    public void setAnchorType(AnchorType anchorType) { this.anchorType = anchorType; }

    public AnchorSource getAnchorSource() { return anchorSource; }
    public void setAnchorSource(AnchorSource anchorSource) { this.anchorSource = anchorSource; }

    public String getTargetObjectId() { return targetObjectId; }
    public void setTargetObjectId(String targetObjectId) { this.targetObjectId = targetObjectId; }

    public String getContainerObjectId() { return containerObjectId; }
    public void setContainerObjectId(String containerObjectId) { this.containerObjectId = containerObjectId; }

    public String getStartRunId() { return startRunId; }
    public void setStartRunId(String startRunId) { this.startRunId = startRunId; }

    public String getEndRunId() { return endRunId; }
    public void setEndRunId(String endRunId) { this.endRunId = endRunId; }

    public Integer getStartRunIndex() { return startRunIndex; }
    public void setStartRunIndex(Integer startRunIndex) { this.startRunIndex = startRunIndex; }

    public Integer getEndRunIndex() { return endRunIndex; }
    public void setEndRunIndex(Integer endRunIndex) { this.endRunIndex = endRunIndex; }

    public String getSelectedText() { return selectedText; }
    public void setSelectedText(String selectedText) { this.selectedText = selectedText; }

    public String getStartBookmarkId() { return startBookmarkId; }
    public void setStartBookmarkId(String startBookmarkId) { this.startBookmarkId = startBookmarkId; }

    public String getEndBookmarkId() { return endBookmarkId; }
    public void setEndBookmarkId(String endBookmarkId) { this.endBookmarkId = endBookmarkId; }

    public String getParagraphId() { return paragraphId; }
    public void setParagraphId(String paragraphId) { this.paragraphId = paragraphId; mostSpecificObjectId = null; }

    public String getTableId() { return tableId; }
    public void setTableId(String tableId) { this.tableId = tableId; mostSpecificObjectId = null; }

    public String getRowId() { return rowId; }
    public void setRowId(String rowId) { this.rowId = rowId; mostSpecificObjectId = null; }

    public String getCellId() { return cellId; }
    public void setCellId(String cellId) { this.cellId = cellId; mostSpecificObjectId = null; }

    public String getSectionId() { return sectionId; }
    public void setSectionId(String sectionId) { this.sectionId = sectionId; mostSpecificObjectId = null; }

    public String getMostSpecificObjectId() { return mostSpecificObjectId != null ? mostSpecificObjectId : resolveMostSpecificObjectId(); }
    public void setMostSpecificObjectId(String mostSpecificObjectId) { this.mostSpecificObjectId = mostSpecificObjectId; }

    public String getMostSpecificObjectType() {
        if (mostSpecificObjectType == null) resolveMostSpecificObjectId();
        return mostSpecificObjectType;
    }
    public void setMostSpecificObjectType(String mostSpecificObjectType) { this.mostSpecificObjectType = mostSpecificObjectType; }

    public List<String> getStructuredTokens() { return structuredTokens; }
    public void setStructuredTokens(List<String> structuredTokens) { this.structuredTokens = structuredTokens; }
}
