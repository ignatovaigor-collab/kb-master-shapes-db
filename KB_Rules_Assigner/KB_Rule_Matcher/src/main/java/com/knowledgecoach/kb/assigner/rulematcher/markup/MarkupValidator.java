package com.knowledgecoach.kb.assigner.rulematcher.markup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.Placeholders;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ResponseValidator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: checks a markup response against its packet: one entry for the table, entries only inside the judged rows.
 * Place: pass 4; a response unusable as a whole fails the chunk, a wrong single entry is kept with a flag.
 * Contract: usable only without flags: no header/text cell (placeholders are empty), KB drop-down and kind, level+1.
 * Verification: MarkupValidatorTest.
 */
public final class MarkupValidator implements ResponseValidator {

    private static final Set<String> KINDS = Set.of("TEXT", "NUMBER", "NUMBER_CURRENCY", "NUMBER_PERCENTAGE", "DATE", "SIGNOFF",
            "TARGET", "TARGET_DRILL", "SELECT");
    private static final Set<String> CONFIDENCES = Set.of("HIGH", "MEDIUM", "LOW");

    private final ObjectMapper mapper;

    public MarkupValidator(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public JudgementValidator.Outcome validate(JsonNode packet, String responseContent) {
        JsonNode response;
        try {
            response = mapper.readTree(responseContent);
        } catch (Exception e) {
            return failed("Response is not valid JSON");
        }
        JsonNode document = packet.path("document");
        int t = document.path("T").asInt();
        JsonNode tables = response.path("tables");
        if (!tables.isArray() || tables.size() != 1 || tables.get(0).path("T").asInt(-1) != t) {
            return failed("The response must hold exactly one entry in tables, for table " + t);
        }
        JsonNode entry = tables.get(0);
        int from = document.path("judgeFromR").asInt(), to = document.path("judgeToR").asInt();
        String windowId = document.path("windowId").asText();

        Map<Integer, JsonNode> rows = new HashMap<>();
        for (JsonNode row : packet.path("target").path("rows")) rows.put(row.path("R").asInt(), row.path("cells"));
        Set<Integer> headers = new HashSet<>();
        for (JsonNode markup : packet.path("target").path("rowMarkup")) {
            if ("header".equals(markup.path("type").asText())) headers.add(markup.path("R").asInt());
        }
        Map<String, Set<String>> ruleKinds = new HashMap<>();
        for (JsonNode rule : packet.path("placedRules")) {
            for (JsonNode p : rule.path("parameters")) {
                if (p.path("R").isInt() && p.path("C").isInt() && p.path("kbKind").isTextual()) {
                    ruleKinds.computeIfAbsent(p.path("R").asInt() + ":" + p.path("C").asInt(), k -> new LinkedHashSet<>())
                            .add(p.path("kbKind").asText());
                }
            }
        }
        Set<String> clonable = new HashSet<>();
        for (JsonNode kbTable : packet.path("kbTables")) {
            for (JsonNode row : kbTable.path("rows")) {
                for (JsonNode cell : row.path("cells")) {
                    if ("SELECT".equals(cell.path("control").path("kind").asText())) {
                        clonable.add(kbTable.path("kbT").asInt() + ":" + row.path("R").asInt() + ":" + cell.path("C").asInt());
                    }
                }
            }
        }

        List<JudgementValidator.Checked> checked = new ArrayList<>();
        Map<String, Integer> ids = new HashMap<>();
        Set<String> seenCells = new HashSet<>();
        for (JsonNode control : entry.path("controls")) {
            int r = control.path("R").asInt(), c = control.path("C").asInt();
            String kind = control.path("kind").asText();
            List<String> flags = new ArrayList<>();
            if (r < from || r > to) flags.add("OUT_OF_WINDOW");
            else if (headers.contains(r)) flags.add("HEADER_ROW");
            JsonNode cells = rows.get(r);
            if (cells == null || c < 1 || c > cells.size()) flags.add("INVALID_CELL");
            else if (!cells.get(c - 1).asText("").isBlank() && !Placeholders.isPlaceholder(cells.get(c - 1).asText(""))) flags.add("CELL_HAS_TEXT");
            if (!KINDS.contains(kind)) flags.add("UNKNOWN_KIND");
            JsonNode clone = control.path("cloneFrom");
            if ("SELECT".equals(kind)) {
                String key = clone.path("kbT").asInt() + ":" + clone.path("kbR").asInt() + ":" + clone.path("kbC").asInt();
                if (!clone.isObject() || !clonable.contains(key)) flags.add("BAD_CLONE_FROM");
            } else if (clone.isObject()) {
                flags.add("CLONE_FROM_NOT_ALLOWED");
            }
            if (!seenCells.add(r + ":" + c)) flags.add("DUPLICATE_CELL");
            Set<String> ruleKind = ruleKinds.get(r + ":" + c);
            if (ruleKind != null && ruleKind.stream().noneMatch(k -> sameKind(k, kind))) {
                flags.add("KIND_DIFFERS_FROM_KB " + String.join("/", ruleKind));
            }
            if (!CONFIDENCES.contains(control.path("confidence").asText())) flags.add("BAD_CONFIDENCE");

            ObjectNode decision = mapper.createObjectNode();
            decision.put("itemId", windowId + ".c" + r + "." + c + repeat(ids, "c" + r + "." + c));
            decision.put("verdict", "CONTROL");
            decision.put("confidence", control.path("confidence").asText());
            decision.put("T", t);
            decision.put("R", r);
            decision.put("C", c);
            decision.put("kind", kind);
            decision.set("cloneFrom", clone.isObject() ? clone : mapper.nullNode());
            decision.set("evidence", control.path("evidence").isArray() ? control.path("evidence") : mapper.createArrayNode());
            checked.add(new JudgementValidator.Checked(decision, flags, flags.isEmpty()));
        }

        Map<Integer, Integer> declaredLevel = new HashMap<>();
        for (JsonNode child : entry.path("hierarchy")) declaredLevel.putIfAbsent(child.path("R").asInt(), child.path("level").asInt());
        Set<Integer> seenRows = new HashSet<>();
        for (JsonNode child : entry.path("hierarchy")) {
            int r = child.path("R").asInt(), parent = child.path("parentR").asInt(), level = child.path("level").asInt();
            List<String> flags = new ArrayList<>();
            if (r < from || r > to) flags.add("OUT_OF_WINDOW");
            else if (headers.contains(r)) flags.add("HEADER_ROW");
            if (!seenRows.add(r)) flags.add("DUPLICATE_ROW");
            if (parent < 1 || parent >= r) flags.add("BAD_PARENT");
            else {
                if (headers.contains(parent)) flags.add("PARENT_IS_HEADER");
                Integer parentLevel = declaredLevel.get(parent);
                if (parentLevel == null && parent >= from) parentLevel = 0;
                if (parentLevel != null ? level != parentLevel + 1 : level < 1) flags.add("LEVEL_MISMATCH");
            }
            if (!CONFIDENCES.contains(child.path("confidence").asText())) flags.add("BAD_CONFIDENCE");

            ObjectNode decision = mapper.createObjectNode();
            decision.put("itemId", windowId + ".h" + r + repeat(ids, "h" + r));
            decision.put("verdict", "HIERARCHY");
            decision.put("confidence", child.path("confidence").asText());
            decision.put("T", t);
            decision.put("R", r);
            decision.put("parentR", parent);
            decision.put("level", level);
            decision.set("evidence", child.path("evidence").isArray() ? child.path("evidence") : mapper.createArrayNode());
            checked.add(new JudgementValidator.Checked(decision, flags, flags.isEmpty()));
        }
        return new JudgementValidator.Outcome(List.of(), checked, List.of());
    }

    /** A rule's KB kind NUMBER or TARGET may be a refinement (an amount, a drill-down) when it came from a rule signature. */
    private static boolean sameKind(String kb, String kind) {
        return kb.equals(kind) || ("NUMBER".equals(kb) && kind.startsWith("NUMBER_")) || ("TARGET".equals(kb) && "TARGET_DRILL".equals(kind));
    }

    /** A repeated id gets a suffix, so a duplicate entry is stored beside the first one instead of replacing it. */
    private static String repeat(Map<String, Integer> ids, String id) {
        int n = ids.merge(id, 1, Integer::sum);
        return n == 1 ? "" : "~" + n;
    }

    private static JudgementValidator.Outcome failed(String error) {
        return new JudgementValidator.Outcome(List.of(error), List.of(), List.of());
    }
}
