package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Represents any structural object in the document:
 * section, paragraph, run, table, table_row, table_cell, list_item, image, etc.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DocumentObject {

    @JsonProperty("id")
    private String id;

    @JsonProperty("type")
    private ObjectType type;

    @JsonProperty("parent_id")
    private String parentId;

    @JsonProperty("order_index")
    private int orderIndex;

    @JsonProperty("text")
    private String text;

    @JsonProperty("style")
    private String style;

    @JsonProperty("properties")
    private Map<String, Object> properties;

    /** CMS/HTML-derived signals — populated by HtmlCanonicalEnricher (module #2) */
    @JsonProperty("html_enrichment")
    private HtmlEnrichment htmlEnrichment;

    public DocumentObject() {}

    public DocumentObject(String id, ObjectType type, String parentId, int orderIndex) {
        this.id = id;
        this.type = type;
        this.parentId = parentId;
        this.orderIndex = orderIndex;
    }

    // --- Getters / Setters ---

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public ObjectType getType() { return type; }
    public void setType(ObjectType type) { this.type = type; }

    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }

    public int getOrderIndex() { return orderIndex; }
    public void setOrderIndex(int orderIndex) { this.orderIndex = orderIndex; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }

    public String getStyle() { return style; }
    public void setStyle(String style) { this.style = style; }

    public Map<String, Object> getProperties() { return properties; }
    public void setProperties(Map<String, Object> properties) { this.properties = properties; }

    public void putProperty(String key, Object value) {
        if (this.properties == null) this.properties = new LinkedHashMap<>();
        this.properties.put(key, value);
    }

    public HtmlEnrichment getHtmlEnrichment() { return htmlEnrichment; }
    public void setHtmlEnrichment(HtmlEnrichment htmlEnrichment) { this.htmlEnrichment = htmlEnrichment; }

    /** Convenience: get or create the enrichment object */
    public HtmlEnrichment ensureHtmlEnrichment() {
        if (this.htmlEnrichment == null) this.htmlEnrichment = new HtmlEnrichment();
        return this.htmlEnrichment;
    }
}

