package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purpose: the definition and the human-reasoning card of each rule the packet mentions.
 * Place: the rule-context part of the Studio's JudgementPacketBuilder; catalog and cards are client business data.
 * Contract: only the Tier 3 block is sent, no labels; other card text fails the run, except an Authoring source link.
 * Verification: PacketBuilderTest, RuleContextTest.
 */
final class RuleContext {

    private static final String SEGMENTS = "## Per-rule context segments";
    private static final Set<String> UNSENT_SECTIONS = Set.of("Section inclusion decision");
    private static final String PROVENANCE = "Authoring source:";
    private static final Pattern RULE_ID = Pattern.compile("Rule ID:\\*\\* `([^`]+)`");
    private static final Pattern TIER3 = Pattern.compile(
            "^### (?:Tier 3 additional context|Rule Card Instructions)\\s*```text\\n(.*?)\\n```[ \\t]*$", Pattern.DOTALL | Pattern.MULTILINE);
    private static final Pattern SECTION = Pattern.compile("^### (.+?)\\s*$", Pattern.MULTILINE);
    private static final Pattern OBSERVED = Pattern.compile("\\*\\*Observed-pattern confidence:\\*\\*[^\\n]*?\\*\\*(\\w+)\\*\\*");

    /** One card for the rule index: the observed confidence is read from the header and is never sent to the model. */
    record Card(String ruleId, String name, String observed, String tier3) {}

    private final ObjectMapper mapper;
    private final Path catalogFile;
    private final Path cardsFile;
    private JsonNode catalog;
    private Map<String, ObjectNode> cards;
    private Map<String, String> observed;
    private String cardsSha256;

    RuleContext(ObjectMapper mapper, Path catalogFile, Path cardsFile) {
        this.mapper = mapper;
        this.catalogFile = catalogFile;
        this.cardsFile = cardsFile;
    }

    private void load() throws IOException {
        if (catalog == null) catalog = mapper.readTree(catalogFile.toFile());
        if (cards == null) {
            String text = Files.readString(cardsFile, StandardCharsets.UTF_8).replace("\r\n", "\n");
            cards = parseCards(text);
            cardsSha256 = sha256(text);
        }
    }

    private static String sha256(String text) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** Every card of the file in file order, with the catalog name of its rule. */
    synchronized List<Card> allCards() throws IOException {
        load();
        Map<String, JsonNode> byId = catalogById();
        List<Card> out = new ArrayList<>();
        for (Map.Entry<String, ObjectNode> e : cards.entrySet()) {
            JsonNode rule = byId.get(e.getKey());
            if (rule == null) throw new IOException("Rule " + e.getKey() + " is not in the catalog");
            out.add(new Card(e.getKey(), rule.path("humanReadableName").asText(), observed.get(e.getKey()),
                    e.getValue().path("tier3").asText()));
        }
        return out;
    }

    /** SHA-256 of the cards file text with Unix line ends; the same cards always give the same index. */
    synchronized String cardsSha256() throws IOException {
        load();
        return cardsSha256;
    }

    private Map<String, JsonNode> catalogById() {
        Map<String, JsonNode> byId = new HashMap<>();
        for (JsonNode r : catalog.path("rules")) byId.put(r.path("ruleId").asText(), r);
        return byId;
    }

    synchronized Map<String, ObjectNode> forRules(Set<String> ruleIds) throws IOException {
        load();
        Map<String, JsonNode> byId = catalogById();
        Map<String, ObjectNode> out = new LinkedHashMap<>();
        for (String id : ruleIds) {
            JsonNode r = byId.get(id);
            if (r == null) throw new IOException("Rule " + id + " is not in the catalog");
            ObjectNode o = mapper.createObjectNode();
            o.put("name", r.path("humanReadableName").asText());
            o.put("description", r.path("descriptionText").asText());
            ArrayNode params = o.putArray("parameters");
            for (JsonNode g : r.path("parameterGroups")) {
                for (JsonNode p : g.path("parameters")) {
                    ObjectNode po = params.addObject();
                    String gn = g.path("name").asText("");
                    po.put("group", gn.isEmpty() ? "Main" : gn);
                    po.set("repeatable", orNull(g.path("canRepeat")));
                    JsonNode min = g.path("minOccurrences");
                    po.put("groupRequired", min.isMissingNode() || min.asInt() > 0);
                    po.set("name", orNull(p.path("parameterName")));
                    po.set("types", orNull(p.path("parameterType")));
                    po.set("nullable", orNull(p.path("canBeNull")));
                    po.set("instruction", orNull(p.path("instruction")));
                }
            }
            ObjectNode card = cards.get(id);
            if (card != null) card.fields().forEachRemaining(e -> o.set(e.getKey(), e.getValue()));
            out.put(id, o);
        }
        return out;
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value;
    }

    private Map<String, ObjectNode> parseCards(String markdown) throws IOException {
        int at = markdown.indexOf(SEGMENTS);
        if (at < 0) throw new IOException("The rule cards have no \"" + SEGMENTS + "\" heading");
        String[] segments = markdown.substring(at + SEGMENTS.length()).split("\\n(?=## \\d+\\. )");
        if (!segments[0].isBlank()) throw new IOException("Text before the first rule card would never reach the model");
        if (segments.length == 1) throw new IOException("The rule cards hold no card after \"" + SEGMENTS + "\"");
        Map<String, ObjectNode> out = new LinkedHashMap<>();
        observed = new HashMap<>();
        for (int i = 1; i < segments.length; i++) {
            String segment = segments[i];
            String title = segment.lines().findFirst().orElse("").trim();
            Matcher id = RULE_ID.matcher(segment);
            if (!id.find()) throw problem(title, "has no Rule ID");
            if (out.put(id.group(1), card(segment, title)) != null) throw problem(title, "repeats rule " + id.group(1));
            Matcher confidence = OBSERVED.matcher(segment);
            observed.put(id.group(1), confidence.find() ? confidence.group(1) : null);
        }
        return out;
    }

    private ObjectNode card(String segment, String title) throws IOException {
        Matcher tier3 = TIER3.matcher(segment);
        if (!tier3.find()) throw problem(title, "has no ```text block under \"### Rule Card Instructions\"");
        if (segment.split("```", -1).length != 3) throw problem(title, "must hold exactly one code fence");
        for (String line : segment.substring(tier3.end()).split("\n")) {
            if (!line.isBlank() && !line.startsWith(PROVENANCE)) throw problem(title, "has text after its Tier 3 block");
        }
        Matcher section = SECTION.matcher(segment.substring(0, tier3.start()));
        while (section.find()) {
            if (!UNSENT_SECTIONS.contains(section.group(1))) throw problem(title, "has section \"" + section.group(1) + "\" that is never sent");
        }
        ObjectNode card = mapper.createObjectNode();
        card.put("tier3", tier3.group(1).strip());
        return card;
    }

    private static IOException problem(String title, String what) {
        return new IOException("Rule card \"" + title + "\" " + what);
    }
}
