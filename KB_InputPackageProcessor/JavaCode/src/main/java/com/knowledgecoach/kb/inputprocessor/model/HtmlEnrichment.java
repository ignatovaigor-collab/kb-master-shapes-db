package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Holds CMS/HTML-derived signals that enrich a canonical {@link DocumentObject}.
 * These signals do NOT exist in the Word document — they are added by the BA
 * (Business Analyst) in the CMS (Alfresco) annotation workflow and are only
 * present in the BA-annotated HTML output.
 *
 * <p>Attached to DocumentObject via the {@code html_enrichment} property.
 *
 * <h3>Signal Sources</h3>
 * <ul>
 *   <li><b>table:</b> id (UUID), data-table-update, colgroup column count</li>
 *   <li><b>tr:</b> id (UUID), data-row-type, data-row-parent, data-row-reset, data-row-target-cell, class (level-N)</li>
 *   <li><b>td:</b> id (UUID)</li>
 *   <li><b>input:</b> id (UUID), class, data-signoff, data-target, data-drill-down</li>
 *   <li><b>select:</b> id (UUID), class, options, data-multiple, data-dynamic-list-id</li>
 *   <li><b>ol:</b> data-num-lvl, data-num-seq</li>
 *   <li><b>p/h2/h3/ol/ul:</b> data-section-part-id</li>
 *   <li><b>span.ref:</b> resource attribute (cross-references)</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class HtmlEnrichment {

    // ---- Element identity from CMS ----

    /** CMS UUID for this element (table, tr, td). GUID format: "f4c2e967-681a-42ed-a633-4e4384d20c26" */
    @JsonProperty("cms_id")
    private String cmsId;

    // ---- Table-level signals ----

    /** True if the table has the data-table-update attribute (CMS allows row add/remove) */
    @JsonProperty("table_update")
    private Boolean tableUpdate;

    /** Number of columns from colgroup/col structure (2 = tailoring, 3 = procedure table) */
    @JsonProperty("column_count")
    private Integer columnCount;

    // ---- Row-level signals ----

    /** Row type from data-row-type: "header", "answer", "flow", or null (plain data row) */
    @JsonProperty("row_type")
    private String rowType;

    /** Parent row UUID from data-row-parent, for parent-child row hierarchies */
    @JsonProperty("row_parent")
    private String rowParent;

    /** Row nesting level from class="level-N" (1 = top-level, 2 = child, etc.) */
    @JsonProperty("row_level")
    private Integer rowLevel;

    /** data-row-reset attribute on header rows (whether numbering resets after this header) */
    @JsonProperty("row_reset")
    private Boolean rowReset;

    /** data-row-target-cell UUID — specifies which cell in a flow row receives the value */
    @JsonProperty("row_target_cell")
    private String rowTargetCell;

    // ---- List numbering signals ----

    /** data-num-lvl on <ol> — ordered list numbering level (1, 2, 3, 4) */
    @JsonProperty("num_level")
    private Integer numLevel;

    /** data-num-seq on <ol> — "reset" or "continue" */
    @JsonProperty("num_seq")
    private String numSeq;

    // ---- Cell-level signals (input control inside the cell) ----

    /** Input control descriptor for the control inside this cell, if any */
    @JsonProperty("input_control")
    private InputControl inputControl;

    /** Cross-references found in this cell (span.ref with resource attribute) */
    @JsonProperty("cross_references")
    private List<CrossReference> crossReferences;

    // ---- Section-level signals ----

    /** Section part ID from data-section-part-id (for paragraphs, headings, lists) */
    @JsonProperty("section_part_id")
    private String sectionPartId;

    // ---- Raw passthrough (safety net) ----

    /**
     * Every attribute present on this element's own HTML tag (table/tr/td), copied verbatim,
     * regardless of whether it's one of the named signals above. Guarantees any
     * {@code deterministicLogic}-referenced attribute is reachable from the canonical object
     * even before someone adds a dedicated named field for it (see EXPLAINED.md §2).
     */
    @JsonProperty("raw_attributes")
    private java.util.Map<String, String> rawAttributes;

    // ---- Constructors ----

    public HtmlEnrichment() {}

    // ---- Getters / Setters ----

    public String getCmsId() { return cmsId; }
    public void setCmsId(String cmsId) { this.cmsId = cmsId; }

    public Boolean getTableUpdate() { return tableUpdate; }
    public void setTableUpdate(Boolean tableUpdate) { this.tableUpdate = tableUpdate; }

    public Integer getColumnCount() { return columnCount; }
    public void setColumnCount(Integer columnCount) { this.columnCount = columnCount; }

    public String getRowType() { return rowType; }
    public void setRowType(String rowType) { this.rowType = rowType; }

    public String getRowParent() { return rowParent; }
    public void setRowParent(String rowParent) { this.rowParent = rowParent; }

    public Integer getRowLevel() { return rowLevel; }
    public void setRowLevel(Integer rowLevel) { this.rowLevel = rowLevel; }

    public Boolean getRowReset() { return rowReset; }
    public void setRowReset(Boolean rowReset) { this.rowReset = rowReset; }

    public String getRowTargetCell() { return rowTargetCell; }
    public void setRowTargetCell(String rowTargetCell) { this.rowTargetCell = rowTargetCell; }

    public Integer getNumLevel() { return numLevel; }
    public void setNumLevel(Integer numLevel) { this.numLevel = numLevel; }

    public String getNumSeq() { return numSeq; }
    public void setNumSeq(String numSeq) { this.numSeq = numSeq; }

    public InputControl getInputControl() { return inputControl; }
    public void setInputControl(InputControl inputControl) { this.inputControl = inputControl; }

    public List<CrossReference> getCrossReferences() { return crossReferences; }
    public void setCrossReferences(List<CrossReference> crossReferences) { this.crossReferences = crossReferences; }

    public String getSectionPartId() { return sectionPartId; }
    public void setSectionPartId(String sectionPartId) { this.sectionPartId = sectionPartId; }

    public java.util.Map<String, String> getRawAttributes() { return rawAttributes; }
    public void setRawAttributes(java.util.Map<String, String> rawAttributes) { this.rawAttributes = rawAttributes; }

    // =====================================================================
    // CROSS REFERENCE — describes a span.ref link inside a cell
    // =====================================================================

    /**
     * Describes a cross-reference link found in a cell.
     * HTML pattern: {@code <span class="ref" rel="pci-core:linksTo" resource="http://wolterskluwer.com/taakc/UUID">Document Name</span>}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CrossReference {

        @JsonProperty("resource_uri")
        private String resourceUri;

        @JsonProperty("display_text")
        private String displayText;

        @JsonProperty("rel")
        private String rel;

        public CrossReference() {}

        public CrossReference(String resourceUri, String displayText, String rel) {
            this.resourceUri = resourceUri;
            this.displayText = displayText;
            this.rel = rel;
        }

        public String getResourceUri() { return resourceUri; }
        public void setResourceUri(String resourceUri) { this.resourceUri = resourceUri; }

        public String getDisplayText() { return displayText; }
        public void setDisplayText(String displayText) { this.displayText = displayText; }

        public String getRel() { return rel; }
        public void setRel(String rel) { this.rel = rel; }

        @Override
        public String toString() {
            return "CrossReference{uri=" + resourceUri + ", text=" + displayText + "}";
        }
    }

    // =====================================================================
    // INPUT CONTROL — describes the interactive element inside a table cell
    // =====================================================================

    /**
     * Describes an input control (text field, sign-off, select dropdown) embedded
     * in a table cell by the CMS.
     *
     * <h3>Control types observed in BA HTML</h3>
     * <ul>
     *   <li><b>text:</b> {@code <input type="text" class="wk-field-input">} — free text</li>
     *   <li><b>signoff:</b> {@code <input type="text" class="wk-field-input sign-off" data-signoff="">} — sign-off initials</li>
     *   <li><b>target:</b> {@code <input type="text" data-target="" data-drill-down="">} — target/drill-down cell</li>
     *   <li><b>singleSelect:</b> {@code <select class="wk-field-select">} — dropdown (yes/no, etc.)</li>
     *   <li><b>multiSelect:</b> {@code <select class="wk-field-select" data-multiple="">} — multi-select</li>
     * </ul>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class InputControl {

        /** Control type: "text", "signoff", "singleSelect", "multiSelect" */
        @JsonProperty("type")
        private String type;

        /** CMS UUID of the input/select element itself */
        @JsonProperty("control_id")
        private String controlId;

        /** CSS class(es) on the control element (e.g., "wk-field-input", "wk-field-input sign-off") */
        @JsonProperty("css_class")
        private String cssClass;

        /** True if data-signoff attribute is present */
        @JsonProperty("is_signoff")
        private Boolean isSignoff;

        /** True if data-target attribute is present (cell can be a rule target) */
        @JsonProperty("is_target")
        private Boolean isTarget;

        /** True if data-drill-down attribute is present */
        @JsonProperty("is_drill_down")
        private Boolean isDrillDown;

        /** For select controls: the list of option values */
        @JsonProperty("options")
        private List<String> options;

        /** True if data-multiple is present on select (multi-select mode) */
        @JsonProperty("is_multiple")
        private Boolean isMultiple;

        /** Dynamic list ID from data-dynamic-list-id, if present */
        @JsonProperty("dynamic_list_id")
        private String dynamicListId;

        public InputControl() {}

        // --- Getters / Setters ---

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }

        public String getControlId() { return controlId; }
        public void setControlId(String controlId) { this.controlId = controlId; }

        public String getCssClass() { return cssClass; }
        public void setCssClass(String cssClass) { this.cssClass = cssClass; }

        public Boolean getIsSignoff() { return isSignoff; }
        public void setIsSignoff(Boolean isSignoff) { this.isSignoff = isSignoff; }

        public Boolean getIsTarget() { return isTarget; }
        public void setIsTarget(Boolean isTarget) { this.isTarget = isTarget; }

        public Boolean getIsDrillDown() { return isDrillDown; }
        public void setIsDrillDown(Boolean isDrillDown) { this.isDrillDown = isDrillDown; }

        public List<String> getOptions() { return options; }
        public void setOptions(List<String> options) { this.options = options; }

        public Boolean getIsMultiple() { return isMultiple; }
        public void setIsMultiple(Boolean isMultiple) { this.isMultiple = isMultiple; }

        public String getDynamicListId() { return dynamicListId; }
        public void setDynamicListId(String dynamicListId) { this.dynamicListId = dynamicListId; }

        @Override
        public String toString() {
            return "InputControl{type=" + type + ", signoff=" + isSignoff +
                   ", target=" + isTarget + ", drillDown=" + isDrillDown +
                   ", options=" + options + "}";
        }
    }

    @Override
    public String toString() {
        return "HtmlEnrichment{cmsId=" + cmsId + ", rowType=" + rowType +
               ", rowLevel=" + rowLevel + ", numLevel=" + numLevel +
               ", inputControl=" + inputControl + "}";
    }
}
