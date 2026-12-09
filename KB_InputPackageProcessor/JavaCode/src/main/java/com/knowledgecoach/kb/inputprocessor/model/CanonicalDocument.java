package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Root of the Canonical Document Object Model.
 * Represents a complete .docx file as a structured, serializable JSON model.
 *
 * Design principles:
 * - Every object has a unique ID
 * - Parent-child relationships via parentId
 * - Order preserved via explicit orderIndex
 * - Comments are first-class objects with explicit anchors
 * - Text ranges preserved at run level
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CanonicalDocument {

    @JsonProperty("document")
    private DocumentMetadata metadata;

    @JsonProperty("objects")
    private List<DocumentObject> objects = new ArrayList<>();

    @JsonProperty("comments")
    private List<Comment> comments = new ArrayList<>();

    @JsonProperty("tracked_changes")
    private List<TrackedChange> trackedChanges = new ArrayList<>();

    /** Registry of all unique comment author markers found in this document, with their classification */
    @JsonProperty("comment_markers")
    private List<CommentMarker> commentMarkers = new ArrayList<>();

    @JsonProperty("relationships")
    private List<Relationship> relationships = new ArrayList<>();

    @JsonProperty("html_objects")
    private List<HtmlDocumentObject> htmlObjects = new ArrayList<>();

    /**
     * Human-assigned rule instances parsed from the BA HTML's {@code <script id="rules">} block.
     * This is GROUND TRUTH / LABELS ONLY — never a runtime detection input (see PLAN.md Phase 0).
     */
    @JsonProperty("ground_truth_rules")
    private List<Map<String, Object>> groundTruthRules = new ArrayList<>();

    public CanonicalDocument() {}

    public CanonicalDocument(String sourceFile) {
        this.metadata = new DocumentMetadata(sourceFile);
    }

    // --- Getters / Setters ---

    public DocumentMetadata getMetadata() { return metadata; }
    public void setMetadata(DocumentMetadata metadata) { this.metadata = metadata; }

    public List<DocumentObject> getObjects() { return objects; }
    public void setObjects(List<DocumentObject> objects) { this.objects = objects; }

    public List<Comment> getComments() { return comments; }
    public void setComments(List<Comment> comments) { this.comments = comments; }

    public List<TrackedChange> getTrackedChanges() { return trackedChanges; }
    public void setTrackedChanges(List<TrackedChange> trackedChanges) { this.trackedChanges = trackedChanges; }

    public List<CommentMarker> getCommentMarkers() { return commentMarkers; }
    public void setCommentMarkers(List<CommentMarker> commentMarkers) { this.commentMarkers = commentMarkers; }

    public List<Relationship> getRelationships() { return relationships; }
    public void setRelationships(List<Relationship> relationships) { this.relationships = relationships; }

    public List<HtmlDocumentObject> getHtmlObjects() { return htmlObjects; }
    public void setHtmlObjects(List<HtmlDocumentObject> htmlObjects) { this.htmlObjects = htmlObjects; }

    public List<Map<String, Object>> getGroundTruthRules() { return groundTruthRules; }
    public void setGroundTruthRules(List<Map<String, Object>> groundTruthRules) { this.groundTruthRules = groundTruthRules; }

    // --- Convenience ---

    public void addObject(DocumentObject obj) { this.objects.add(obj); }
    public void addComment(Comment cmt) { this.comments.add(cmt); }
    public void addTrackedChange(TrackedChange tc) { this.trackedChanges.add(tc); }
    public void addCommentMarker(CommentMarker marker) { this.commentMarkers.add(marker); }
    public void addRelationship(Relationship rel) { this.relationships.add(rel); }
}
