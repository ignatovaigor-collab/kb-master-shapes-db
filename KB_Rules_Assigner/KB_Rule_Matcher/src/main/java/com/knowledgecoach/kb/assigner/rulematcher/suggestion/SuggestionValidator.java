package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ResponseValidator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purpose: checks a suggestion response against its packet: every table decided once, only rules the index offered.
 * Place: pass 3 of the matcher; a valid response gives one decision per table, with the rule names added.
 * Contract: a rule already placed or covered is dropped, as is a gated rule without a quoted comment; drops are kept.
 * Verification: SuggestionValidatorTest.
 */
public final class SuggestionValidator implements ResponseValidator {
    public static final int MAX_PER_TABLE = 3;
    public static final String FAMILY_COVERED = "FAMILY_COVERED";
    public static final String ALREADY_PLACED = "ALREADY_PLACED";
    public static final String NO_COMMENT_EVIDENCE = "NO_COMMENT_EVIDENCE";

    private static final Pattern QUOTED = Pattern.compile("[\"\u201c]([^\"\u201d]{8,})[\"\u201d]");
    private static final int MIN_FRAGMENT = 12;

    private final ObjectMapper mapper;
    private final Set<String> gated;
    private final ObjectNode filters;

    public SuggestionValidator(ObjectMapper mapper) {
        this(mapper, Set.of(), null);
    }

    /** gatedRuleIds need a quoted author comment as evidence; filters, when given, is stored with every table decision. */
    public SuggestionValidator(ObjectMapper mapper, Set<String> gatedRuleIds, ObjectNode filters) {
        this.mapper = mapper;
        this.gated = Set.copyOf(gatedRuleIds);
        this.filters = filters;
    }

    @Override
    public JudgementValidator.Outcome validate(JsonNode packet, String responseContent) {
        JsonNode response;
        try {
            response = mapper.readTree(responseContent);
        } catch (Exception e) {
            return new JudgementValidator.Outcome(List.of("Response is not valid JSON"), List.of(), List.of());
        }
        Map<String, JsonNode> tables = new HashMap<>();
        for (JsonNode c : packet.path("candidates")) tables.put(c.path("candId").asText(), c);
        Map<String, String> offered = new HashMap<>();
        for (JsonNode r : packet.path("ruleIndex")) offered.put(r.path("ruleId").asText(), r.path("name").asText());
        Map<Integer, Set<String>> placed = new HashMap<>();
        Map<Integer, Map<String, String>> covered = new HashMap<>();
        for (JsonNode entry : packet.path("alreadyPlaced")) {
            int t = entry.path("T").asInt();
            for (JsonNode rule : entry.path("rules")) {
                String id = rule.path("ruleId").asText();
                if (rule.hasNonNull("coveredBy")) covered.computeIfAbsent(t, k -> new HashMap<>()).put(id, rule.path("coveredBy").asText());
                else placed.computeIfAbsent(t, k -> new HashSet<>()).add(id);
            }
        }
        List<String> comments = new ArrayList<>();
        for (JsonNode c : packet.path("targetDocumentComments")) comments.add(normalize(c.path("text").asText("")));
        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<JudgementValidator.Checked> checked = new ArrayList<>();
        for (JsonNode decision : response.path("decisions")) {
            String id = decision.path("candId").asText();
            JsonNode table = tables.get(id);
            if (table == null) {
                errors.add("Unknown table " + id);
                continue;
            }
            if (!seen.add(id)) {
                errors.add("Table decided more than once: " + id);
                continue;
            }
            int t = table.path("T").asInt();
            Set<String> flags = new LinkedHashSet<>();
            Set<String> rules = new HashSet<>();
            ArrayNode kept = mapper.createArrayNode();
            ArrayNode suppressed = mapper.createArrayNode();
            for (JsonNode suggestion : decision.path("suggestions")) {
                String ruleId = suggestion.path("ruleId").asText();
                if (!offered.containsKey(ruleId)) {
                    errors.add("Table " + id + " suggests rule " + ruleId + ", which is not in the rule index");
                    continue;
                }
                String coveredBy = covered.getOrDefault(t, Map.of()).get(ruleId);
                if (coveredBy != null) {
                    suppressed.add(left(suggestion, offered.get(ruleId), FAMILY_COVERED, coveredBy));
                    continue;
                }
                if (placed.getOrDefault(t, Set.of()).contains(ruleId)) {
                    flags.add("ALREADY_PLACED_ON_TABLE");
                    suppressed.add(left(suggestion, offered.get(ruleId), ALREADY_PLACED, offered.get(ruleId)));
                    continue;
                }
                if (gated.contains(ruleId) && !quotesAComment(suggestion, comments)) {
                    suppressed.add(left(suggestion, offered.get(ruleId), NO_COMMENT_EVIDENCE, null));
                    continue;
                }
                if (!rules.add(ruleId)) {
                    flags.add("DUPLICATE_RULE_ON_TABLE");
                    continue;
                }
                if (suggestion.path("evidence").isEmpty()) flags.add("SUGGESTION_WITHOUT_EVIDENCE");
                ObjectNode copy = suggestion.deepCopy();
                copy.put("ruleName", offered.get(ruleId));
                kept.add(copy);
            }
            if (kept.size() > MAX_PER_TABLE) flags.add("TOO_MANY_SUGGESTIONS");
            ObjectNode out = mapper.createObjectNode();
            out.put("itemId", id);
            out.set("T", table.path("T"));
            out.put("verdict", kept.isEmpty() ? "NONE" : "SUGGEST");
            out.put("confidence", strongest(kept));
            out.set("suggestions", kept);
            if (!suppressed.isEmpty()) out.set("suppressed", suppressed);
            if (filters != null) out.set("filters", filters.deepCopy());
            checked.add(new JudgementValidator.Checked(out, new ArrayList<>(flags), true));
        }
        Set<String> missing = new LinkedHashSet<>(tables.keySet());
        missing.removeAll(seen);
        if (!missing.isEmpty()) errors.add("Tables without a decision: " + String.join(", ", missing));
        return new JudgementValidator.Outcome(errors, checked, List.of());
    }

    /** A suggestion the pass left out, with the reason and what the model said, so a reviewer can disagree. */
    private ObjectNode left(JsonNode suggestion, String ruleName, String reason, String coveredBy) {
        ObjectNode o = mapper.createObjectNode();
        o.set("ruleId", suggestion.path("ruleId"));
        o.put("ruleName", ruleName);
        o.put("reason", reason);
        if (coveredBy != null) o.put("coveredBy", coveredBy);
        o.set("confidence", suggestion.path("confidence"));
        o.set("evidence", suggestion.path("evidence"));
        o.set("rationale", suggestion.path("rationale"));
        return o;
    }

    /** True when a quoted piece of the evidence (split at "...") is found in the text of one of the document's comments. */
    private static boolean quotesAComment(JsonNode suggestion, List<String> comments) {
        for (JsonNode evidence : suggestion.path("evidence")) {
            Matcher quoted = QUOTED.matcher(evidence.asText(""));
            while (quoted.find()) {
                for (String piece : quoted.group(1).split("\\.\\.\\.|\u2026")) {
                    String needle = normalize(piece);
                    if (needle.length() < MIN_FRAGMENT) continue;
                    for (String comment : comments) if (comment.contains(needle)) return true;
                }
            }
        }
        return false;
    }

    /** Letters and digits only, lower case, so spacing and punctuation differences between a quote and the comment do not matter. */
    private static String normalize(String text) {
        return text.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** The highest confidence among the suggestions, or NONE for a table without any. */
    private static String strongest(ArrayNode suggestions) {
        String best = "NONE";
        for (JsonNode s : suggestions) {
            String c = s.path("confidence").asText();
            if ("HIGH".equals(c)) return "HIGH";
            if ("MEDIUM".equals(c)) best = "MEDIUM";
            else if ("LOW".equals(c) && "NONE".equals(best)) best = "LOW";
        }
        return best;
    }
}
