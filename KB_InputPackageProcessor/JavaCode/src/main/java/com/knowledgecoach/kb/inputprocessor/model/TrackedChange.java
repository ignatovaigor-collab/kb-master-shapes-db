package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Represents a tracked change (insertion or deletion) within a run or paragraph.
 * In OOXML these are w:ins and w:del elements wrapping runs.
 *
 * In CORE-19: 559 insertions, 470 deletions detected.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TrackedChange {

    public enum ChangeType { INSERTION, DELETION, FORMAT_CHANGE, MOVE_FROM, MOVE_TO }

    @JsonProperty("id")
    private String id;

    @JsonProperty("type")
    private ChangeType type;

    @JsonProperty("author")
    private String author;

    @JsonProperty("date")
    private String date;

    /** The run or paragraph this change wraps */
    @JsonProperty("target_object_id")
    private String targetObjectId;

    /** The revision ID from Word (w:id attribute) */
    @JsonProperty("revision_id")
    private String revisionId;

    /** The text content of the change */
    @JsonProperty("text")
    private String text;

    public TrackedChange() {}

    public TrackedChange(String id, ChangeType type, String revisionId, String author, String date) {
        this.id = id;
        this.type = type;
        this.revisionId = revisionId;
        this.author = author;
        this.date = date;
    }

    // --- Getters / Setters ---
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public ChangeType getType() { return type; }
    public void setType(ChangeType type) { this.type = type; }

    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }

    public String getDate() { return date; }
    public void setDate(String date) { this.date = date; }

    public String getTargetObjectId() { return targetObjectId; }
    public void setTargetObjectId(String targetObjectId) { this.targetObjectId = targetObjectId; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }
}

