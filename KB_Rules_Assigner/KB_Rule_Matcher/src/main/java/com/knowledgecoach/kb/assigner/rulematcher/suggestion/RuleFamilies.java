package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: rule types that do the same job, so pass 3 does not suggest one where its partner is already placed.
 * Place: read from KB_Config/rule_families.json by the suggest command; only the suggestion pass uses it.
 * Contract: pairs are by rule id and work both ways; a pair with enabled false is listed but never applied.
 * Verification: RuleFamiliesTest.
 */
public final class RuleFamilies {

    private final Map<String, Set<String>> partners;
    private final int pairs;
    private final String fingerprint;

    private RuleFamilies(Map<String, Set<String>> partners, int pairs, String fingerprint) {
        this.partners = partners;
        this.pairs = pairs;
        this.fingerprint = fingerprint;
    }

    /** No families: every rule stands alone. */
    public static RuleFamilies none() {
        return new RuleFamilies(Map.of(), 0, "none");
    }

    /** Reads the file; a pair naming a rule outside knownRuleIds is an error, so a typo cannot silently do nothing. */
    public static RuleFamilies load(ObjectMapper mapper, Path file, Set<String> knownRuleIds) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        JsonNode root = mapper.readTree(text);
        if (!root.path("pairs").isArray()) throw new IOException("Rule families " + file + " must hold a \"pairs\" list");
        Map<String, Set<String>> partners = new HashMap<>();
        int enabled = 0;
        int n = 0;
        for (JsonNode pair : root.path("pairs")) {
            n++;
            String a = pair.path("a").asText("");
            String b = pair.path("b").asText("");
            if (a.isEmpty() || b.isEmpty() || a.equals(b)) throw new IOException("Rule family pair " + n + " needs two different rule ids");
            for (String id : new String[] {a, b}) {
                if (!knownRuleIds.contains(id)) throw new IOException("Rule family pair " + n + " names rule " + id + ", which is not in the catalog");
            }
            if (!pair.path("enabled").isBoolean()) throw new IOException("Rule family pair " + n + " needs enabled true or false");
            if (!pair.path("enabled").asBoolean()) continue;
            enabled++;
            partners.computeIfAbsent(a, k -> new HashSet<>()).add(b);
            partners.computeIfAbsent(b, k -> new HashSet<>()).add(a);
        }
        return new RuleFamilies(partners, enabled, PromptCatalog.sha256(text).substring(0, 12));
    }

    /** The rules that do the same job as this one; empty when it has none. */
    public Set<String> partnersOf(String ruleId) {
        return partners.getOrDefault(ruleId, Set.of());
    }

    public int enabledPairs() {
        return pairs;
    }

    /** Short checksum of the file, or "none", so a stored result can say which list it used. */
    public String fingerprint() {
        return fingerprint;
    }
}
