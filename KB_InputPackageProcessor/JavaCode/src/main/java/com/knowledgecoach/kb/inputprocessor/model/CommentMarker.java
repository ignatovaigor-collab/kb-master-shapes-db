package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Purpose: one entry of the registry of comment authors (markers) found in a document, with its count.
 * Place: stored in CanonicalDocument.commentMarkers so consumers see unknown markers without hardcoded enums.
 * Contract: every marker met is recorded, known or not, with functional_type, is_known and count.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CommentMarker {

    @JsonProperty("author")
    private String author;

    @JsonProperty("functional_type")
    private Comment.FunctionalType functionalType;

    /** True if this marker was in our known list; false if discovered via heuristic */
    @JsonProperty("is_known")
    private boolean known;

    /** How many comments in this document use this marker */
    @JsonProperty("count")
    private int count;

    public CommentMarker() {}

    public CommentMarker(String author, Comment.FunctionalType functionalType, boolean known, int count) {
        this.author = author;
        this.functionalType = functionalType;
        this.known = known;
        this.count = count;
    }

    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }

    public Comment.FunctionalType getFunctionalType() { return functionalType; }
    public void setFunctionalType(Comment.FunctionalType functionalType) { this.functionalType = functionalType; }

    public boolean isKnown() { return known; }
    public void setKnown(boolean known) { this.known = known; }

    public int getCount() { return count; }
    public void setCount(int count) { this.count = count; }
}

