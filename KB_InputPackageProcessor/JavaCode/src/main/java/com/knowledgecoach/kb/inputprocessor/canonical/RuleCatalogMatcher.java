package com.knowledgecoach.kb.inputprocessor.canonical;

import com.knowledgecoach.kb.inputprocessor.model.Comment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Matches Word document comment text to rules in the Rule_Catalog.json.
 *
 * Word comments (authored by "Rule", "Diagnostics", etc.) use free-form text
 * that does NOT exactly match the catalog's humanReadableName. This class uses
 * multiple fuzzy-matching strategies:
 *   1. Exact match (case-insensitive)
 *   2. Normalized token overlap (ignoring parenthetical variants)
 *   3. Keyword-based scoring against rule names and descriptions
 *   4. Category-level fallback (e.g., comment author "Diagnostics" → Diagnostics category)
 *
 * If no match can be found with sufficient confidence, the result is marked as UNMATCHED.
 */
public class RuleCatalogMatcher {

    /** Confidence at/above which we trust the catalog mapping. Below this,
     *  the comment is still emitted as a rule instance but typed
     *  "Undetermined" so a human analyst can classify it in Alfresco. */
    public static final double HIGH_CONFIDENCE_THRESHOLD = 0.80;

    /** Sentinel values used when no catalog rule meets the threshold. */
    public static final String UNDETERMINED_RULE_ID = "UNDETERMINED";
    public static final String UNDETERMINED_RULE_NAME = "Undetermined";
    public static final String UNDETERMINED_CATEGORY_ID = "PENDING_REVIEW";
    public static final String UNDETERMINED_CATEGORY_NAME = "Pending Review";
    public static final String UNDETERMINED_DESCRIPTION =
            "Auto-tagged from Word comment; confidence below threshold — needs human classification.";

    /** Legacy minimum (kept for tryTokenOverlapMatch internal pruning). */
    private static final double MIN_CONFIDENCE = 0.35;

    private final List<CatalogRule> rules;
    private final Map<String, String> categoryIdToName;

    public RuleCatalogMatcher(File catalogFile) throws IOException {
        this(new ObjectMapper().readTree(catalogFile));
    }

    public RuleCatalogMatcher(InputStream catalog) throws IOException {
        this(new ObjectMapper().readTree(catalog));
    }

    private RuleCatalogMatcher(JsonNode root) {
        this.categoryIdToName = loadCategories(root);
        this.rules = loadRules(root);
    }

    /** Loads the catalog bundled on the classpath, so no working-directory path is needed. */
    public RuleCatalogMatcher() throws IOException {
        this(bundledCatalog());
    }

    private static InputStream bundledCatalog() throws IOException {
        InputStream resource = RuleCatalogMatcher.class.getResourceAsStream("/reference/Rule_Catalog.json");
        if (resource == null) throw new IOException("Bundled Rule_Catalog.json resource is missing");
        return resource;
    }

    // ===== Data classes =====

    public static class CatalogRule {
        private final String ruleId;
        private final String categoryId;
        private final String humanReadableName;
        private final String descriptionText;
        private final String categoryName;
        // Pre-computed tokens for matching
        private final Set<String> nameTokens;
        private final Set<String> descTokens;

        public CatalogRule(String ruleId, String categoryId, String humanReadableName,
                           String descriptionText, String categoryName) {
            this.ruleId = ruleId;
            this.categoryId = categoryId;
            this.humanReadableName = humanReadableName;
            this.descriptionText = descriptionText;
            this.categoryName = categoryName;
            this.nameTokens = tokenize(humanReadableName);
            this.descTokens = tokenize(descriptionText);
        }

        public String getRuleId() { return ruleId; }
        public String getCategoryId() { return categoryId; }
        public String getHumanReadableName() { return humanReadableName; }
        public String getDescriptionText() { return descriptionText; }
        public String getCategoryName() { return categoryName; }
        public Set<String> getNameTokens() { return nameTokens; }
        public Set<String> getDescTokens() { return descTokens; }
    }

    public static class MatchResult {
        private final CatalogRule matchedRule;
        private final double confidence;
        private final String matchStrategy;

        public MatchResult(CatalogRule matchedRule, double confidence, String matchStrategy) {
            this.matchedRule = matchedRule;
            this.confidence = confidence;
            this.matchStrategy = matchStrategy;
        }

        public CatalogRule getMatchedRule() { return matchedRule; }
        public double getConfidence() { return confidence; }
        public String getMatchStrategy() { return matchStrategy; }
        public boolean isMatched() { return matchedRule != null; }

        @Override
        public String toString() {
            if (!isMatched()) return "UNMATCHED";
            return String.format("%s (%.0f%% via %s)",
                    matchedRule.getHumanReadableName(), confidence * 100, matchStrategy);
        }
    }

    // ===== Public API =====

    /**
     * Attempts to match a Word comment to a rule in the catalog.
     * Uses the comment's text, author (functional type), and any contextual hints.
     *
     * @param comment the extracted Word comment
     * @return a MatchResult (may be unmatched if confidence is too low)
     */
    public MatchResult match(Comment comment) {
        if (comment == null || comment.getText() == null || comment.getText().isBlank()) {
            return new MatchResult(null, 0, "none");
        }

        String text = comment.getText().trim();
        Comment.FunctionalType ft = comment.getFunctionalType();

        // Strategy 1: Exact name match
        MatchResult exact = tryExactMatch(text);
        if (exact != null) return exact;

        // Strategy 1.5: Pattern-based match (comment text starts with known keyword)
        MatchResult patternMatch = tryPatternMatch(text);
        if (patternMatch != null) return patternMatch;

        // Strategy 2: Match against first line / rule name prefix in comment
        MatchResult prefixMatch = tryPrefixMatch(text);
        if (prefixMatch != null) return prefixMatch;

        // Strategy 3: Token overlap scoring
        MatchResult tokenMatch = tryTokenOverlapMatch(text, ft);
        if (tokenMatch != null) return tokenMatch;

        // Strategy 4: Category-level fallback based on author/functional type
        // (not a specific rule match, but at least we can say what category it belongs to)

        return new MatchResult(null, 0, "none");
    }

    /**
     * Matches all comments in a list, returning a map from comment ID to match result.
     */
    public Map<String, MatchResult> matchAll(List<Comment> comments) {
        Map<String, MatchResult> results = new LinkedHashMap<>();
        for (Comment c : comments) {
            results.put(c.getId(), match(c));
        }
        return results;
    }

    /**
     * Step 2.1: Enriches all comments in the canonical document with matched rule catalog info.
     * Mutates each Comment object in place, setting matchedRuleId/Name/Category/Confidence.
     *
     * @param doc the canonical document whose comments will be enriched
     * @return summary: number matched vs unmatched
     */
    /**
     * Step 2.1: Enriches all comments in the canonical document with matched rule catalog info.
     * Mutates each Comment object in place, setting matchedRuleId/Name/Category/Confidence
     * AND confidenceBand. Comments whose match falls below {@link #HIGH_CONFIDENCE_THRESHOLD}
     * are tagged with the Undetermined sentinel so downstream renderers still emit a rule
     * instance — a human reviewer in Alfresco then classifies it.
     *
     * @param doc the canonical document whose comments will be enriched
     * @return summary: number high-confidence vs undetermined
     */
    public EnrichmentSummary enrichComments(com.knowledgecoach.kb.inputprocessor.model.CanonicalDocument doc) {
        int high = 0, undetermined = 0;
        for (Comment c : doc.getComments()) {
            MatchResult result = match(c);
            double conf = result.getConfidence();
            if (result.isMatched() && conf >= HIGH_CONFIDENCE_THRESHOLD) {
                c.setMatchedRuleId(result.getMatchedRule().getRuleId());
                c.setMatchedRuleName(result.getMatchedRule().getHumanReadableName());
                c.setMatchedRuleCategory(result.getMatchedRule().getCategoryName());
                c.setMatchedRuleDescription(result.getMatchedRule().getDescriptionText());
                c.setMatchConfidence(conf);
                c.setMatchStrategy(result.getMatchStrategy());
                c.setConfidenceBand(Comment.ConfidenceBand.HIGH);
                high++;
            } else {
                // Catalog couldn't pin this comment with sufficient confidence.
                // Emit as Undetermined — humans will reclassify in Alfresco.
                c.setMatchedRuleId(UNDETERMINED_RULE_ID);
                c.setMatchedRuleName(UNDETERMINED_RULE_NAME);
                c.setMatchedRuleCategory(UNDETERMINED_CATEGORY_NAME);
                c.setMatchedRuleDescription(UNDETERMINED_DESCRIPTION);
                c.setMatchConfidence(conf);
                c.setMatchStrategy(result.isMatched() ? "below_threshold:" + result.getMatchStrategy() : "no_match");
                c.setConfidenceBand(Comment.ConfidenceBand.UNDETERMINED);
                undetermined++;
            }
        }
        return new EnrichmentSummary(doc.getComments().size(), high, undetermined);
    }

    public static class EnrichmentSummary {
        public final int total, matched, unmatched;
        public EnrichmentSummary(int total, int matched, int unmatched) {
            this.total = total; this.matched = matched; this.unmatched = unmatched;
        }
        @Override public String toString() {
            return String.format("EnrichmentSummary{total=%d, high=%d, undetermined=%d}", total, matched, unmatched);
        }
    }

    // ===== Matching strategies =====

    private MatchResult tryExactMatch(String text) {
        // Check if the comment text exactly matches (case-insensitive) any rule name
        String lower = expandAbbreviations(text.toLowerCase().trim());
        // Also try first line only
        String firstLine = lower.contains("\n") ? lower.substring(0, lower.indexOf('\n')).trim() : lower;

        for (CatalogRule rule : rules) {
            String ruleLower = rule.getHumanReadableName().toLowerCase();
            if (ruleLower.equals(lower) || ruleLower.equals(firstLine)) {
                return new MatchResult(rule, 1.0, "exact_name");
            }
        }
        return null;
    }

    private MatchResult tryPatternMatch(String text) {
        // Extract first line or first few words to match against known patterns
        String firstLine = text.contains("\n") ? text.substring(0, text.indexOf('\n')).trim() : text.trim();
        String lower = firstLine.toLowerCase();

        // Try longest pattern match first (more specific wins)
        String matchedRuleName = null;
        int longestPatternLen = 0;
        for (Map.Entry<String, String> entry : COMMENT_PATTERN_TO_RULE.entrySet()) {
            String pattern = entry.getKey();
            if ((lower.equals(pattern) || lower.startsWith(pattern + " ") || lower.startsWith(pattern + ",")
                    || lower.startsWith(pattern + "\r")) && pattern.length() > longestPatternLen) {
                matchedRuleName = entry.getValue();
                longestPatternLen = pattern.length();
            }
        }

        // Also check for diagnostic patterns like "ID#10 Missing Signoff"
        if (matchedRuleName == null && lower.contains("missing signoff")) {
            matchedRuleName = "Sign Off Missing";
        }

        if (matchedRuleName != null) {
            String targetName = matchedRuleName;
            for (CatalogRule rule : rules) {
                if (rule.getHumanReadableName().equals(targetName)) {
                    return new MatchResult(rule, 0.90, "pattern");
                }
            }
        }
        return null;
    }

    // Common comment-text patterns that map to specific rules
    // These handle the case where comment text starts with a keyword but
    // the rule catalog uses a longer/different name
    private static final Map<String, String> COMMENT_PATTERN_TO_RULE = new LinkedHashMap<>();
    static {
        COMMENT_PATTERN_TO_RULE.put("show", "Show Content");
        COMMENT_PATTERN_TO_RULE.put("show if", "Show Content");
        COMMENT_PATTERN_TO_RULE.put("hide", "Hide Content");
        COMMENT_PATTERN_TO_RULE.put("hide if", "Hide Content");
        COMMENT_PATTERN_TO_RULE.put("flow", "Flow Data");
        COMMENT_PATTERN_TO_RULE.put("flow from", "Flow Data");
        COMMENT_PATTERN_TO_RULE.put("copy", "Copy Data");
        COMMENT_PATTERN_TO_RULE.put("copy answer", "Copy Answer to Children");
        COMMENT_PATTERN_TO_RULE.put("default answer", "Default Answer");
        COMMENT_PATTERN_TO_RULE.put("default", "Default Answer");
        COMMENT_PATTERN_TO_RULE.put("recommend answer", "Recommend Answer");
        COMMENT_PATTERN_TO_RULE.put("recommend", "Recommend Answer");
        COMMENT_PATTERN_TO_RULE.put("mark children", "Mark Children as N/A");
        COMMENT_PATTERN_TO_RULE.put("mark library item", "Mark Library Item Not Applicable");
        COMMENT_PATTERN_TO_RULE.put("reset all answers", "Default Answer");
        COMMENT_PATTERN_TO_RULE.put("reset on rf", "Default Answer");
        COMMENT_PATTERN_TO_RULE.put("reset on rollforward", "Default Answer");
        COMMENT_PATTERN_TO_RULE.put("missing signoff", "Sign Off Missing");
        COMMENT_PATTERN_TO_RULE.put("question unanswered", "Question Unanswered");
        COMMENT_PATTERN_TO_RULE.put("missing sign off", "Sign Off Missing");
    }

    private MatchResult tryPrefixMatch(String text) {
        // Many comments start with the rule name or a close variant, followed by parameters/details.
        // e.g. "Copy Answer to Children: ..." or "Hide Content – Row 3"
        String normalized = expandAbbreviations(text.split("[:\\-–—\\n]")[0].trim().toLowerCase());

        for (CatalogRule rule : rules) {
            String ruleLower = rule.getHumanReadableName().toLowerCase();
            // Direct prefix match
            if (normalized.equals(ruleLower)) {
                return new MatchResult(rule, 0.95, "prefix_exact");
            }
            // Without parenthetical variant: "Missing Knowledge Coach Form" matches
            // "Missing Knowledge Coach Form (Associated)"
            String ruleBase = ruleLower.contains("(") ?
                    ruleLower.substring(0, ruleLower.indexOf('(')).trim() : ruleLower;
            if (normalized.equals(ruleBase) && !ruleBase.isEmpty()) {
                return new MatchResult(rule, 0.85, "prefix_base");
            }
        }
        return null;
    }

    private MatchResult tryTokenOverlapMatch(String text, Comment.FunctionalType ft) {
        Set<String> inputTokens = tokenize(text);
        if (inputTokens.isEmpty()) return null;

        // Filter rules by category if functional type gives us a hint
        List<CatalogRule> candidates = rules;
        if (ft == Comment.FunctionalType.DIAGNOSTIC) {
            List<CatalogRule> filtered = rules.stream()
                    .filter(r -> "Diagnostics".equals(r.getCategoryName()))
                    .collect(Collectors.toList());
            if (!filtered.isEmpty()) candidates = filtered;
        }

        CatalogRule bestRule = null;
        double bestScore = 0;

        for (CatalogRule rule : candidates) {
            // Score = weighted combination of name-token overlap and desc-token overlap
            double nameScore = jaccardSimilarity(inputTokens, rule.getNameTokens());
            double descScore = jaccardSimilarity(inputTokens, rule.getDescTokens());

            // Name match is weighted much higher since it's the primary identifier
            double combined = (nameScore * 0.7) + (descScore * 0.3);

            // Bonus: if all name tokens appear in the input text
            if (!rule.getNameTokens().isEmpty() && inputTokens.containsAll(rule.getNameTokens())) {
                combined = Math.max(combined, 0.80);
            }

            if (combined > bestScore) {
                bestScore = combined;
                bestRule = rule;
            }
        }

        if (bestRule != null && bestScore >= MIN_CONFIDENCE) {
            return new MatchResult(bestRule, bestScore, "token_overlap");
        }
        return null;
    }

    // ===== Utilities =====

    // Common abbreviations used in Word comments that map to catalog terminology
    private static final Map<String, String> ABBREVIATIONS = Map.of(
            "kc", "knowledge coach",
            "n/a", "not applicable",
            "na", "not applicable",
            "diag", "diagnostic",
            "lib", "library",
            "calc", "calculation"
    );

    private static String expandAbbreviations(String text) {
        String result = text;
        for (Map.Entry<String, String> entry : ABBREVIATIONS.entrySet()) {
            // Word-boundary replacement
            result = result.replaceAll("\\b" + entry.getKey() + "\\b", entry.getValue());
        }
        return result;
    }

    private static Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) return Collections.emptySet();
        // Remove parenthetical content for base comparison, lowercase, split on non-alpha
        String cleaned = text.toLowerCase()
                .replaceAll("\\(.*?\\)", "")   // remove parentheticals
                .replaceAll("[^a-z0-9]+", " ") // non-alphanumeric → space
                .trim();
        Set<String> tokens = new LinkedHashSet<>(Arrays.asList(cleaned.split("\\s+")));
        // Remove common stop words that don't help matching
        tokens.removeAll(Set.of("a", "an", "the", "to", "of", "is", "in", "for", "on",
                "by", "be", "it", "if", "or", "and", "when", "that", "this", "with"));
        tokens.remove("");
        return tokens;
    }

    private static double jaccardSimilarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> intersection = new HashSet<>(a);
        intersection.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (double) intersection.size() / union.size();
    }

    private Map<String, String> loadCategories(JsonNode root) {
        Map<String, String> map = new LinkedHashMap<>();
        JsonNode cats = root.get("ruleCategories");
        if (cats != null && cats.isArray()) {
            for (JsonNode cat : cats) {
                map.put(cat.get("categoryId").asText(), cat.get("humanReadableName").asText());
            }
        }
        return map;
    }

    private List<CatalogRule> loadRules(JsonNode root) {
        List<CatalogRule> list = new ArrayList<>();
        JsonNode rulesNode = root.get("rules");
        if (rulesNode != null && rulesNode.isArray()) {
            for (JsonNode r : rulesNode) {
                String ruleId = r.get("ruleId").asText();
                String categoryId = r.get("categoryId").asText();
                String name = r.get("humanReadableName").asText();
                String desc = r.has("descriptionText") ? r.get("descriptionText").asText() : "";
                String catName = categoryIdToName.getOrDefault(categoryId, "");
                list.add(new CatalogRule(ruleId, categoryId, name, desc, catName));
            }
        }
        return list;
    }

    public List<CatalogRule> getRules() { return Collections.unmodifiableList(rules); }
    public Map<String, String> getCategoryIdToName() { return Collections.unmodifiableMap(categoryIdToName); }

    // ===== Main for testing =====

    public static void main(String[] args) throws Exception {
        RuleCatalogMatcher matcher = new RuleCatalogMatcher();
        System.out.println("Loaded " + matcher.getRules().size() + " rules from catalog.");
        System.out.println("Categories: " + matcher.getCategoryIdToName().values());

        // Test with some typical comment texts
        String[] testTexts = {
            "Hide Content",
            "Copy Answer to Children",
            "Show Content (by Entity)",
            "Missing KC Form",
            "Flow Data: copy from AUD-100",
            "Default Answer",
            "Potential Error (Source not Checked)",
            "Mark Library Item Not Applicable",
            "something completely unrelated to any rule",
            "Risk Not Addressed",
            "ID#10 Missing Signoff\n\nWhen any step is not signed off",
            "ID #1 Question unanswered\n\nWhen there is at least one piece",
            "Reset on RF",
            "Show\nIf, \"Are the financial statements\" is No"
        };

        for (String text : testTexts) {
            Comment c = new Comment("test", "0", "Rule", null, text);
            MatchResult result = matcher.match(c);
            System.out.printf("  %-50s → %s%n", text, result);
        }
    }
}

