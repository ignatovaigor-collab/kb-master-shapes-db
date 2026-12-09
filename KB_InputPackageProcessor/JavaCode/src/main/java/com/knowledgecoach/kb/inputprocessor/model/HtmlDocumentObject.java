package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/** Analysis-oriented snapshot of one node in the source HTML DOM. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class HtmlDocumentObject {

    @JsonProperty("id")
    private String id;

    @JsonProperty("tag")
    private String tag;

    @JsonProperty("node_type")
    private String nodeType;

    @JsonProperty("node_name")
    private String nodeName;

    @JsonProperty("parent_id")
    private String parentId;

    @JsonProperty("document_order")
    private int documentOrder;

    @JsonProperty("sibling_index")
    private int siblingIndex;

    @JsonProperty("attributes")
    private Map<String, String> attributes = new LinkedHashMap<>();

    @JsonProperty("node_value")
    private String nodeValue;

    public HtmlDocumentObject() {}

    public HtmlDocumentObject(String id, String nodeType, String nodeName,
                              String tag, String parentId,
                              int documentOrder, int siblingIndex) {
        this.id = id;
        this.nodeType = nodeType;
        this.nodeName = nodeName;
        this.tag = tag;
        this.parentId = parentId;
        this.documentOrder = documentOrder;
        this.siblingIndex = siblingIndex;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTag() { return tag; }
    public void setTag(String tag) { this.tag = tag; }

    public String getNodeType() { return nodeType; }
    public void setNodeType(String nodeType) { this.nodeType = nodeType; }

    public String getNodeName() { return nodeName; }
    public void setNodeName(String nodeName) { this.nodeName = nodeName; }

    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }

    public int getDocumentOrder() { return documentOrder; }
    public void setDocumentOrder(int documentOrder) { this.documentOrder = documentOrder; }

    public int getSiblingIndex() { return siblingIndex; }
    public void setSiblingIndex(int siblingIndex) { this.siblingIndex = siblingIndex; }

    public Map<String, String> getAttributes() { return attributes; }
    public void setAttributes(Map<String, String> attributes) { this.attributes = attributes; }

    public String getNodeValue() { return nodeValue; }
    public void setNodeValue(String nodeValue) { this.nodeValue = nodeValue; }
}