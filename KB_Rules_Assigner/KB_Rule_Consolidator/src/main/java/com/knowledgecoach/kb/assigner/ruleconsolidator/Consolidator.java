package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Purpose: merges pass 1 and 2 into placements; adds the pass 4 markup entries, pass 3 suggestions and needed controls.
 * Place: stage 3; pass 1 is applied when usable (as the Studio exported it), pass 2 only at the policy confidence.
 * Contract: run database only; a duplicate needs the same rule, cells, values and other-form sources (best stays).
 * Verification: ConsolidatorTest.
 */
public final class Consolidator {

    public static final String SCHEMA = "consolidated/1";

    /** The accept policy: the confidence an extension placement and a markup control need before they are applied. */
    public record Policy(String extensionConfidence, String markupControlsConfidence) {
        public static final Policy DEFAULT = new Policy("HIGH", "HIGH");

        public Policy {
            if (!"HIGH".equals(markupControlsConfidence) && !"MEDIUM".equals(markupControlsConfidence)) {
                throw new IllegalArgumentException("The markup controls confidence must be HIGH or MEDIUM: " + markupControlsConfidence);
            }
        }

        public Policy(String extensionConfidence) {
            this(extensionConfidence, "HIGH");
        }
    }

    private final DecisionReader reader;
    private final ObjectMapper mapper;
    private final RuleNameMapping mapping;
    private final Policy policy;
    private Map<String, ? extends JsonNode> engine;
    private Map<String, String> fingerprints = Map.of();

    public Consolidator(DecisionReader reader, ObjectMapper mapper, RuleNameMapping mapping, Policy policy) {
        this.reader = reader;
        this.mapper = mapper;
        this.mapping = mapping;
        this.policy = policy;
    }

    /** The engine's placements by item id; with them every pass 1 item gets an agreement, which is a signal only. */
    public Consolidator withEngine(Map<String, ? extends JsonNode> placements) {
        this.engine = placements;
        return this;
    }

    /** Null job ids mean the latest finished placement job of the run and the latest extension and suggestion jobs after it. */
    public ObjectNode consolidate(String runId, String placementJobId, String extensionJobId) throws Exception {
        return consolidate(runId, placementJobId, extensionJobId, null);
    }

    public ObjectNode consolidate(String runId, String placementJobId, String extensionJobId, String suggestionJobId) throws Exception {
        String placementJob = placementJobId != null ? placementJobId : reader.latestJobId(runId, "PLACEMENT", null);
        if (placementJob == null) throw new IllegalArgumentException("Run " + runId + " has no finished placement job; run judge first");
        DecisionReader.Judged judged = reader.judged(placementJob);
        if (!runId.equals(judged.runId())) throw new IllegalArgumentException("Job " + placementJob + " did not judge run " + runId);
        String extensionJob = extensionJobId != null ? extensionJobId : reader.latestJobId(runId, "EXTENSION", placementJob);
        String suggestionJob = suggestionJobId != null ? suggestionJobId : reader.latestJobId(runId, "SUGGESTION", placementJob);
        String code = judged.documentCode();

        List<ObjectNode> placement = reader.decisions(placementJob, code);
        Map<String, String> sources = reader.itemSources(placementJob, code);
        fingerprints = reader.valueFingerprints(runId);
        Map<String, List<ObjectNode>> applied = new LinkedHashMap<>();
        ArrayNode items = mapper.createArrayNode();
        for (ObjectNode d : placement) items.add(placementItem(d, sources.get(d.path("itemId").asText()), applied));
        if (extensionJob != null) {
            Map<String, JsonNode> candidates = reader.extensionCandidates(extensionJob, code);
            for (ObjectNode d : reader.decisions(extensionJob, code)) {
                items.add(extensionItem(d, candidates.get(d.path("itemId").asText()), placement, sources, applied));
            }
        }
        resolveDuplicates(applied);

        ObjectNode out = mapper.createObjectNode();
        out.put("schema", SCHEMA);
        out.put("documentCode", code);
        out.put("runId", runId);
        out.put("buildId", judged.buildId());
        if (judged.parentDocumentId() == null) out.putNull("parentDocumentId"); else out.put("parentDocumentId", judged.parentDocumentId());
        out.put("placementJobId", placementJob);
        if (extensionJob == null) out.putNull("extensionJobId"); else out.put("extensionJobId", extensionJob);
        if (suggestionJob == null) out.putNull("suggestionJobId"); else out.put("suggestionJobId", suggestionJob);
        out.putObject("policy").put("extensionConfidence", policy.extensionConfidence())
                .put("markupControlsConfidence", policy.markupControlsConfidence());
        out.set("items", items);
        ArrayNode suggestions = suggestionJob == null ? mapper.createArrayNode() : suggestions(reader.decisions(suggestionJob, code));
        out.set("suggestions", suggestions);
        List<ObjectNode> suggestionDecisions = suggestionJob == null ? List.of() : reader.decisions(suggestionJob, code);
        ArrayNode leftOut = leftOut(suggestionDecisions);
        out.set("suggestionsLeftOut", leftOut);
        out.set("suggestionFilters", filtersOf(suggestionDecisions));
        ObjectNode summary = summary(items);
        summary.put("suggestions", suggestions.size());
        ArrayNode controls = new ControlReconciler(mapper).reconcile(items, reader.placementParameters(placementJob, code));
        out.set("controls", controls);
        summary.put("controlsRequired", controls.size());
        int conflicts = 0;
        for (JsonNode c : controls) if ("CONFLICT".equals(c.path("status").asText())) conflicts++;
        summary.put("controlConflicts", conflicts);
        ObjectNode byReason = summary.putObject("suggestionsLeftOut");
        for (JsonNode s : leftOut) byReason.put(s.path("reason").asText(), byReason.path(s.path("reason").asText()).asInt() + 1);
        out.set("summary", summary);
        ArrayNode foreign = mapper.createArrayNode();
        reader.foreignReferences(runId).forEach(foreign::add);
        out.set("foreignReferences", foreign);
        summary.put("foreignReferences", foreign.size());
        ObjectNode foreignByStatus = summary.putObject("foreignReferencesByStatus");
        for (JsonNode f : foreign) foreignByStatus.put(f.path("status").asText(), foreignByStatus.path(f.path("status").asText()).asInt() + 1);
        String markupJob = reader.latestJobId(runId, "MARKUP", placementJob);
        if (markupJob != null) {
            MarkupMerger merger = new MarkupMerger(mapper);
            ObjectNode markup = merger.merge(markupJob, reader.decisions(markupJob, code), policy.markupControlsConfidence());
            out.set("markup", markup);
            merger.summarize(markup, summary);
            ArrayNode uncovered = Coverage.inputCellsWithoutRule(mapper, items, markup);
            out.set("inputCellsWithoutRule", uncovered);
            summary.put("inputCellsWithoutRule", uncovered.size());
        }
        return out;
    }

    /** The suggestions pass 3 dropped, with the reason and the placed rule that covers them, for the reviewer only. */
    private ArrayNode leftOut(List<ObjectNode> decisions) {
        List<ObjectNode> flat = new ArrayList<>();
        for (ObjectNode d : decisions) {
            for (JsonNode s : d.path("suppressed")) {
                RuleNameMapping.Entry entry = mapping.entry(s.path("ruleId").asText(null));
                if (entry != null && entry.action() == RuleNameMapping.Action.SKIP) continue;
                ObjectNode o = mapper.createObjectNode();
                o.put("table", d.path("T").asInt());
                o.set("ruleId", s.path("ruleId"));
                o.set("ruleName", s.path("ruleName"));
                o.set("reason", s.path("reason"));
                o.set("coveredBy", s.path("coveredBy"));
                o.set("confidence", s.path("confidence"));
                o.set("evidence", s.path("evidence"));
                o.set("rationale", s.path("rationale"));
                flat.add(o);
            }
        }
        flat.sort(java.util.Comparator.<ObjectNode>comparingInt(o -> o.path("table").asInt()).thenComparing(o -> o.path("ruleName").asText()));
        ArrayNode out = mapper.createArrayNode();
        flat.forEach(out::add);
        return out;
    }

    /** Which family list and which comment rule pass 3 used; empty for a run made before they existed. */
    private ObjectNode filtersOf(List<ObjectNode> decisions) {
        for (ObjectNode d : decisions) if (d.path("filters").isObject()) return (ObjectNode) d.path("filters").deepCopy();
        return mapper.createObjectNode();
    }

    private static final List<String> CONFIDENCE_ORDER = List.of("HIGH", "MEDIUM", "LOW");

    /** One entry per suggested rule and table, strongest first; a rule the mapping skips is left out, as it is for items. */
    private ArrayNode suggestions(List<ObjectNode> decisions) {
        List<ObjectNode> flat = new ArrayList<>();
        for (ObjectNode d : decisions) {
            for (JsonNode s : d.path("suggestions")) {
                RuleNameMapping.Entry entry = mapping.entry(s.path("ruleId").asText(null));
                if (entry != null && entry.action() == RuleNameMapping.Action.SKIP) continue;
                ObjectNode o = mapper.createObjectNode();
                o.put("table", d.path("T").asInt());
                o.set("ruleId", s.path("ruleId"));
                o.set("ruleName", s.path("ruleName"));
                o.set("confidence", s.path("confidence"));
                o.set("evidence", s.path("evidence"));
                o.set("rationale", s.path("rationale"));
                ArrayNode flags = o.putArray("flags");
                flags(d).forEach(flags::add);
                if (entry != null) flags.add("RULE_MAPPING_" + entry.action());
                flat.add(o);
            }
        }
        flat.sort(java.util.Comparator.<ObjectNode>comparingInt(o -> CONFIDENCE_ORDER.indexOf(o.path("confidence").asText()))
                .thenComparingInt(o -> o.path("table").asInt()).thenComparing(o -> o.path("ruleName").asText()));
        ArrayNode out = mapper.createArrayNode();
        flat.forEach(out::add);
        return out;
    }

    private ObjectNode placementItem(ObjectNode d, String source, Map<String, List<ObjectNode>> applied) {
        String verdict = d.path("verdict").asText();
        boolean usable = d.path("usable").asBoolean();
        List<String> flags = flags(d);
        String lane = LaneClassifier.placement(verdict, d.path("confidence").asText(), usable, flags);
        String reason = null;
        if (!"ASSIGN".equals(verdict)) reason = verdict;
        else if (!usable) reason = "UNUSABLE";
        else if (source == null) reason = "NO_SOURCE_RULE";
        ObjectNode item = baseItem(d, "PLACEMENT", placements(d.path("placements")), source);
        if (engine != null) {
            JsonNode proposed = engine.get(d.path("itemId").asText());
            if (proposed == null) proposed = mapper.createArrayNode();
            item.set("engine", proposed);
            item.put("agreement", Agreement.of(verdict, item.path("placements"), proposed));
        }
        return finish(item, lane, reason, flags, applied);
    }

    private ObjectNode extensionItem(ObjectNode d, JsonNode candidate, List<ObjectNode> placement,
            Map<String, String> sources, Map<String, List<ObjectNode>> applied) {
        String verdict = d.path("verdict").asText();
        List<String> flags = flags(d);
        String exampleId = null;
        ArrayNode placements = mapper.createArrayNode();
        ObjectNode base = candidate == null ? null : findExample(candidate, placement, sources);
        if (base != null) {
            exampleId = base.path("itemId").asText();
            for (JsonNode p : base.path("placements")) {
                ObjectNode copy = placements.addObject();
                copy.set("key", p.path("key"));
                copy.set("T", d.path("T"));
                copy.set("R", d.path("R"));
                copy.set("C", p.path("C"));
            }
        }
        String lane;
        String reason = null;
        if (!"ASSIGN".equals(verdict)) {
            lane = "EXTENSION_NOT_APPLIED";
            reason = verdict;
        } else if (!policy.extensionConfidence().equals(d.path("confidence").asText()) || !flags.isEmpty()) {
            lane = "REVIEW_EXTENSION";
            reason = "BELOW_POLICY";
        } else if (exampleId == null) {
            lane = "REVIEW_EXTENSION";
            reason = "NO_EXAMPLE_SOURCE";
        } else {
            lane = "ACCEPT_EXTENSION";
        }
        ObjectNode item = baseItem(d, "EXTENSION", placements, exampleId == null ? null : sources.get(exampleId));
        if (exampleId != null) item.put("exampleItemId", exampleId);
        return finish(item, lane, reason, flags, applied);
    }

    /**
     * The packet's examples carry the target row only, so the pass 1 item is found again: same rule, all placements on the
     * candidate's table and the example's row, an applicable verdict and a known source; the same cells win over others.
     */
    private static ObjectNode findExample(JsonNode candidate, List<ObjectNode> placement, Map<String, String> sources) {
        String ruleId = candidate.path("ruleId").asText();
        int table = candidate.path("T").asInt();
        java.util.Set<Integer> cells = new java.util.HashSet<>();
        candidate.path("cells").forEach(c -> cells.add(c.path("C").asInt()));
        for (JsonNode example : candidate.path("examples")) {
            ObjectNode fallback = null;
            for (ObjectNode d : placement) {
                if (!ruleId.equals(d.path("ruleId").asText()) || !"ASSIGN".equals(d.path("verdict").asText())
                        || !d.path("usable").asBoolean() || !sources.containsKey(d.path("itemId").asText())
                        || d.path("placements").isEmpty()) continue;
                boolean onRow = true;
                java.util.Set<Integer> placedCells = new java.util.HashSet<>();
                for (JsonNode p : d.path("placements")) {
                    onRow &= p.path("T").asInt(-1) == table && p.path("R").asInt(-1) == example.path("R").asInt(-2);
                    placedCells.add(p.path("C").asInt());
                }
                if (!onRow) continue;
                if (placedCells.equals(cells)) return d;
                if (fallback == null) fallback = d;
            }
            if (fallback != null) return fallback;
        }
        return null;
    }

    private ObjectNode baseItem(ObjectNode d, String pass, ArrayNode placements, String source) {
        ObjectNode item = mapper.createObjectNode();
        item.put("itemId", d.path("itemId").asText());
        item.put("pass", pass);
        item.set("ruleId", d.path("ruleId"));
        item.set("ruleName", d.path("ruleName"));
        item.put("verdict", d.path("verdict").asText());
        item.put("confidence", d.path("confidence").asText());
        item.put("usable", d.path("usable").asBoolean());
        item.set("rationale", d.path("rationale"));
        item.set("placements", placements);
        if (source == null) item.putNull("sourceRuleInstanceId"); else item.put("sourceRuleInstanceId", source);
        return item;
    }

    /** Applies the rule mapping and the duplicate check, then writes lane, reason and the applied flag. */
    private ObjectNode finish(ObjectNode item, String lane, String reason, List<String> flags, Map<String, List<ObjectNode>> applied) {
        String ruleId = item.path("ruleId").asText(null);
        RuleNameMapping.Entry entry = mapping.entry(ruleId);
        List<String> allFlags = new ArrayList<>(flags);
        boolean canApply = reason == null && !"REVIEW_EXTENSION".equals(lane) && !"EXTENSION_NOT_APPLIED".equals(lane);
        if (entry != null) {
            allFlags.add("RULE_MAPPING_" + entry.action());
            if (entry.action() == RuleNameMapping.Action.SKIP && reason == null) {
                reason = "MAPPING_SKIP";
                canApply = false;
            } else if (entry.action() == RuleNameMapping.Action.FLAG) {
                lane = "FLAGGED";
            }
        }
        if (canApply && reason == null) {
            if ("LOW".equals(item.path("confidence").asText())) allFlags.add("LOW_CONFIDENCE");
            String source = item.path("sourceRuleInstanceId").isNull() ? null : item.path("sourceRuleInstanceId").asText(null);
            String key = duplicateKey(ruleId, item.path("placements"), source == null ? null : fingerprints.get(source));
            if (key != null) applied.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
        }
        item.put("lane", lane);
        if (reason == null) item.putNull("reason"); else item.put("reason", reason);
        item.put("applied", canApply);
        ArrayNode flagNodes = item.putArray("flags");
        allFlags.forEach(flagNodes::add);
        return item;
    }

    /** Same rule, same input values and other-form sources, same cells under the same keys; null when nothing is to compare. */
    private static String duplicateKey(String ruleId, JsonNode placements, String values) {
        List<String> parts = new ArrayList<>();
        for (JsonNode p : placements) {
            parts.add(p.path("key").asText() + ":" + p.path("T").asText("-") + "." + p.path("R").asText("-") + "." + p.path("C").asText("-"));
        }
        if (parts.isEmpty()) return null;
        parts.sort(null);
        return ruleId + "|" + String.join(",", parts) + (values == null ? "" : "|" + values);
    }

    /** Of items that repeat one another the highest confidence stays applied, the earliest on a tie; the rest point at it. */
    private static void resolveDuplicates(Map<String, List<ObjectNode>> groups) {
        for (List<ObjectNode> same : groups.values()) {
            if (same.size() < 2) continue;
            ObjectNode winner = same.get(0);
            for (ObjectNode candidate : same) if (rank(candidate) < rank(winner)) winner = candidate;
            for (ObjectNode candidate : same) {
                if (candidate == winner) continue;
                candidate.put("reason", "DUPLICATE_PLACEMENT");
                candidate.put("duplicateOf", winner.path("itemId").asText());
                candidate.put("applied", false);
                ArrayNode flags = (ArrayNode) candidate.path("flags");
                for (int i = flags.size() - 1; i >= 0; i--) if ("LOW_CONFIDENCE".equals(flags.get(i).asText())) flags.remove(i);
            }
        }
    }

    private static int rank(JsonNode item) {
        int index = CONFIDENCE_ORDER.indexOf(item.path("confidence").asText());
        return index < 0 ? CONFIDENCE_ORDER.size() : index;
    }

    private ArrayNode placements(JsonNode source) {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode p : source) {
            ObjectNode copy = out.addObject();
            copy.set("key", p.path("key"));
            copy.set("T", p.path("T"));
            copy.set("R", p.path("R"));
            copy.set("C", p.path("C"));
        }
        return out;
    }

    private static List<String> flags(JsonNode decision) {
        List<String> out = new ArrayList<>();
        decision.path("flags").forEach(f -> out.add(f.asText()));
        return out;
    }

    private ObjectNode summary(ArrayNode items) {
        Map<String, Integer> lanes = new TreeMap<>();
        Map<String, Integer> agreements = new TreeMap<>();
        Map<String, Integer> notApplied = new TreeMap<>();
        Map<String, Integer> appliedByPass = new LinkedHashMap<>();
        appliedByPass.put("PLACEMENT", 0);
        appliedByPass.put("EXTENSION", 0);
        int applied = 0;
        int lowApplied = 0;
        for (JsonNode item : items) {
            lanes.merge(item.path("lane").asText(), 1, Integer::sum);
            if (item.has("agreement")) agreements.merge(item.path("agreement").asText(), 1, Integer::sum);
            if (item.path("applied").asBoolean()) {
                applied++;
                if ("LOW".equals(item.path("confidence").asText())) lowApplied++;
                appliedByPass.merge(item.path("pass").asText(), 1, Integer::sum);
            } else {
                notApplied.merge(item.path("pass").asText() + ":" + item.path("reason").asText("NONE"), 1, Integer::sum);
            }
        }
        ObjectNode summary = mapper.createObjectNode();
        summary.put("items", items.size());
        summary.put("applied", applied);
        summary.put("lowConfidenceApplied", lowApplied);
        ObjectNode byPass = summary.putObject("appliedByPass");
        appliedByPass.forEach(byPass::put);
        ObjectNode byLane = summary.putObject("byLane");
        lanes.forEach(byLane::put);
        if (engine != null) agreements.forEach(summary.putObject("byAgreement")::put);
        ObjectNode reasons = summary.putObject("notApplied");
        notApplied.forEach(reasons::put);
        return summary;
    }
}
