package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Represents a Word comment with its anchor(s).
 * A comment can be anchored to:
 *   - A whole object (cell, row, paragraph)
 *   - A text range within a paragraph (start_run to end_run)
 *
 * IMPORTANT: In KC documents, the "author" field is often NOT a real person.
 * Authors like "Rule", "Diagnostics", "List", "Tip", "Rollforward", "Diag"
 * are functional metadata markers indicating the comment's purpose in the
 * Knowledge Coach system. The {@link #functionalType} field classifies this.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Comment {

    /**
     * Classifies a comment by its functional purpose.
     * HUMAN = real person's note/review comment.
     * All others = KC system metadata encoded as Word comments.
     */
    public enum FunctionalType {
        HUMAN("human"),              // Real person's comment
        RULE("rule"),                // Business/flow rule (author="Rule" or "Rules")
        DIAGNOSTIC("diagnostic"),    // Validation diagnostic (author="Diagnostics", "Diagnostic", "Diag")
        LIST("list"),                // Static/dynamic list definition (author="List")
        TIP("tip"),                  // Practice point / guidance (author="Tip")
        ROLLFORWARD("rollforward"),  // Rollforward instruction (author="Rollforward")
        TEAMMATE("teammate"),        // TeamMate audit platform integration note
        UNKNOWN_SYSTEM("unknown_system"); // Unrecognized but looks like a system marker — needs review

        private final String value;
        FunctionalType(String value) { this.value = value; }

        @JsonValue
        public String getValue() { return value; }
    }

    // Known non-human author names (case-insensitive lookup)
    private static final Map<String, FunctionalType> KNOWN_MARKERS = Map.ofEntries(
        Map.entry("rule", FunctionalType.RULE),
        Map.entry("rules", FunctionalType.RULE),
        Map.entry("diagnostic", FunctionalType.DIAGNOSTIC),
        Map.entry("diagnostics", FunctionalType.DIAGNOSTIC),
        Map.entry("diag", FunctionalType.DIAGNOSTIC),
        Map.entry("list", FunctionalType.LIST),
        Map.entry("tip", FunctionalType.TIP),
        Map.entry("rollforward", FunctionalType.ROLLFORWARD),
        Map.entry("teammate", FunctionalType.TEAMMATE)
    );

    @JsonProperty("id")
    private String id;

    @JsonProperty("word_comment_id")
    private String wordCommentId;

    @JsonProperty("author")
    private String author;

    /** Functional classification derived from author field */
    @JsonProperty("functional_type")
    private FunctionalType functionalType;

    @JsonProperty("date")
    private String date;

    @JsonProperty("text")
    private String text;

    @JsonProperty("anchors")
    private List<CommentAnchor> anchors = new ArrayList<>();

    /** Matched rule catalog fields — populated by RuleCatalogMatcher (Step 2.1) */
    @JsonProperty("matched_rule_id")
    private String matchedRuleId;

    @JsonProperty("matched_rule_name")
    private String matchedRuleName;

    @JsonProperty("matched_rule_category")
    private String matchedRuleCategory;

    @JsonProperty("matched_rule_description")
    private String matchedRuleDescription;

    @JsonProperty("match_confidence")
    private Double matchConfidence;

    @JsonProperty("match_strategy")
    private String matchStrategy;

    /**
     * Confidence band derived from matchConfidence and the catalog matcher's
     * threshold. HIGH = catalog-mapped rule is trustworthy. UNDETERMINED =
     * low confidence; the rule is still emitted but typed "Undetermined" so a
     * human reviewer in Alfresco can classify it.
     */
    public enum ConfidenceBand { HIGH, UNDETERMINED }

    @JsonProperty("confidence_band")
    private ConfidenceBand confidenceBand;

    /**
     * Tokens extracted from the comment text via regex (e.g. ["ID#7",
     * "(Clear If)"]). Used for matching hints and human display.
     */
    @JsonProperty("extracted_tokens")
    private java.util.List<String> extractedTokens;

    public Comment() {}

    public Comment(String id, String wordCommentId, String author, String date, String text) {
        this.id = id;
        this.wordCommentId = wordCommentId;
        this.author = author;
        this.date = date;
        this.text = text;
        this.functionalType = classifyAuthor(author);
    }

    // Authors that look like system markers: single word, no spaces, starts uppercase
    // If we see one not in KNOWN_MARKERS, flag it as UNKNOWN_SYSTEM for review
    private static final java.util.Set<String> flaggedUnknownAuthors = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Determines functional type from the author string.
     * If author matches a known KC metadata marker, returns that type.
     * If author looks like a system marker (single capitalized word) but isn't recognized,
     * returns UNKNOWN_SYSTEM and logs it for review.
     * Otherwise returns HUMAN.
     */
    public static FunctionalType classifyAuthor(String author) {
        if (author == null) return FunctionalType.HUMAN;
        String key = author.trim().toLowerCase();
        FunctionalType known = KNOWN_MARKERS.get(key);
        if (known != null) return known;

        // Heuristic: single word, starts with uppercase, no spaces = likely a system marker
        String trimmed = author.trim();
        if (!trimmed.isEmpty() && !trimmed.contains(" ") && Character.isUpperCase(trimmed.charAt(0))) {
            if (flaggedUnknownAuthors.add(trimmed)) {
                System.out.println("[Comment] WARNING: Unrecognized potential system author: \"" + trimmed + "\" — classified as UNKNOWN_SYSTEM. Consider adding to KNOWN_MARKERS.");
            }
            return FunctionalType.UNKNOWN_SYSTEM;
        }
        return FunctionalType.HUMAN;
    }

    /** Returns all author names flagged as potential unknown system markers during processing */
    public static java.util.Set<String> getFlaggedUnknownAuthors() {
        return java.util.Collections.unmodifiableSet(flaggedUnknownAuthors);
    }

    /** Returns true if this is a KC system metadata comment, not a real person's note */
    @JsonIgnore
    public boolean isSystemMetadata() {
        return functionalType != null && functionalType != FunctionalType.HUMAN;
    }

    // --- Getters / Setters ---

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getWordCommentId() { return wordCommentId; }
    public void setWordCommentId(String wordCommentId) { this.wordCommentId = wordCommentId; }

    public String getAuthor() { return author; }
    public void setAuthor(String author) {
        this.author = author;
        this.functionalType = classifyAuthor(author);
    }

    public FunctionalType getFunctionalType() { return functionalType; }
    public void setFunctionalType(FunctionalType functionalType) { this.functionalType = functionalType; }

    public String getDate() { return date; }
    public void setDate(String date) { this.date = date; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }

    public List<CommentAnchor> getAnchors() { return anchors; }
    public void setAnchors(List<CommentAnchor> anchors) { this.anchors = anchors; }

    public void addAnchor(CommentAnchor anchor) { this.anchors.add(anchor); }

    // --- Rule catalog match getters/setters ---

    public String getMatchedRuleId() { return matchedRuleId; }
    public void setMatchedRuleId(String matchedRuleId) { this.matchedRuleId = matchedRuleId; }

    public String getMatchedRuleName() { return matchedRuleName; }
    public void setMatchedRuleName(String matchedRuleName) { this.matchedRuleName = matchedRuleName; }

    public String getMatchedRuleCategory() { return matchedRuleCategory; }
    public void setMatchedRuleCategory(String matchedRuleCategory) { this.matchedRuleCategory = matchedRuleCategory; }

    public String getMatchedRuleDescription() { return matchedRuleDescription; }
    public void setMatchedRuleDescription(String matchedRuleDescription) { this.matchedRuleDescription = matchedRuleDescription; }

    public Double getMatchConfidence() { return matchConfidence; }
    public void setMatchConfidence(Double matchConfidence) { this.matchConfidence = matchConfidence; }

    public String getMatchStrategy() { return matchStrategy; }
    public void setMatchStrategy(String matchStrategy) { this.matchStrategy = matchStrategy; }

    public ConfidenceBand getConfidenceBand() { return confidenceBand; }
    public void setConfidenceBand(ConfidenceBand confidenceBand) { this.confidenceBand = confidenceBand; }

    public java.util.List<String> getExtractedTokens() { return extractedTokens; }
    public void setExtractedTokens(java.util.List<String> extractedTokens) { this.extractedTokens = extractedTokens; }
}
