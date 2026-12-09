package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Records a unique comment author/marker found in the document.
 * Stored in CanonicalDocument.commentMarkers as a self-documenting registry.
 *
 * This ensures that every marker encountered — known or unknown — is captured
 * in the model output, so downstream consumers can see exactly what's in the doc
 * without relying on hardcoded enum knowledge.
 *
 * Example JSON output:
 * {
 *   "author": "Rule",
 *   "functional_type": "rule",
 *   "is_known": true,
 *   "count": 18
 * }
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

