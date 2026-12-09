package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Explicit relationship between two objects (beyond parent-child).
 * Examples: comment_targets_object, hyperlink_target, footnote_reference
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Relationship {

    @JsonProperty("source_id")
    private String sourceId;

    @JsonProperty("target_id")
    private String targetId;

    @JsonProperty("type")
    private String type;

    public Relationship() {}

    public Relationship(String sourceId, String targetId, String type) {
        this.sourceId = sourceId;
        this.targetId = targetId;
        this.type = type;
    }

    public String getSourceId() { return sourceId; }
    public void setSourceId(String sourceId) { this.sourceId = sourceId; }

    public String getTargetId() { return targetId; }
    public void setTargetId(String targetId) { this.targetId = targetId; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
}

