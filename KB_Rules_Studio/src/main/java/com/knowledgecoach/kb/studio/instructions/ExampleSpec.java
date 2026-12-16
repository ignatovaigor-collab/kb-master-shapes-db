package com.knowledgecoach.kb.studio.instructions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Purpose: the structured examples of a rule card: its template, the check of the form, the text for the model.
 * Place: used by InstructionService; stored as JSON, turned into text only when a run's instructions are built.
 * Contract: fixed fields and choices; the only free text is short lines with no line breaks or code fences.
 * Verification: InstructionSnapshotTest.
 */
final class ExampleSpec {

    static final String FORMAT = "examples-v1";
    static final int MAX_EXAMPLES = 5;
    static final int MAX_LINE = 200;
    static final int MAX_NOTE = 120;
    static final List<String> VERDICTS = List.of("ASSIGN", "REJECT");
    static final List<String> CELL_ROLES = List.of("label", "answer", "header", "data", "section", "other");
    static final List<String> SIGNALS = List.of("row text identity", "column role", "author comment", "control type",
            "parallel row order", "table header", "parameter contract");
    static final String HEAD = "EXAMPLES (from the business; illustrative only, do not copy blindly)";

    private static final Pattern CONTROL = Pattern.compile("[a-z0-9:_-]{1,30}");
    private static final Set<String> EXAMPLE_FIELDS = Set.of("verdict", "tableHeader", "rowLabel", "parameters", "signals", "why");
    private static final Set<String> PARAMETER_FIELDS = Set.of("cellRole", "control", "note");

    private ExampleSpec() {}

    /** Whether the stored examples text is the structured JSON form rather than free text. */
    static boolean isStructured(String text) {
        return text != null && text.stripLeading().startsWith("{");
    }

    /** The choices and limits the form offers; the same ones {@link #problem} enforces. */
    static ObjectNode choices(ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.set("verdicts", mapper.valueToTree(VERDICTS));
        out.set("cellRoles", mapper.valueToTree(CELL_ROLES));
        out.set("signals", mapper.valueToTree(SIGNALS));
        out.put("maxExamples", MAX_EXAMPLES);
        out.put("maxLine", MAX_LINE);
        out.put("maxNote", MAX_NOTE);
        out.put("maxSignals", 4);
        return out;
    }

    /** An empty example of the rule: one entry for every parameter of its contract, none of them used yet. */
    static ObjectNode blank(ObjectMapper mapper, JsonNode contract) {
        ObjectNode example = mapper.createObjectNode();
        example.put("verdict", "ASSIGN");
        example.put("tableHeader", "");
        example.put("rowLabel", "");
        ObjectNode parameters = example.putObject("parameters");
        for (JsonNode p : contract.path("parameters")) parameters.putObject(p.path("name").asText()).put("cellRole", "").put("control", "").put("note", "");
        example.putArray("signals");
        example.put("why", "");
        return example;
    }

    /** What is wrong with the examples of a rule, or null. */
    static String problem(JsonNode json, JsonNode contract) {
        if (json == null || !json.isObject()) return "the examples must be an object";
        if (!FORMAT.equals(json.path("format").asText())) return "the format must be \"" + FORMAT + "\"";
        JsonNode list = json.path("examples");
        if (!list.isArray() || list.isEmpty()) return "add at least one example";
        if (list.size() > MAX_EXAMPLES) return "at most " + MAX_EXAMPLES + " examples";
        Set<String> names = new HashSet<>();
        for (JsonNode p : contract.path("parameters")) names.add(p.path("name").asText());
        for (int i = 0; i < list.size(); i++) {
            String bad = exampleProblem(list.get(i), names);
            if (bad != null) return "example " + (i + 1) + ": " + bad;
        }
        return null;
    }

    private static String exampleProblem(JsonNode e, Set<String> names) {
        if (!e.isObject()) return "must be an object";
        for (Iterator<String> it = e.fieldNames(); it.hasNext();) {
            String field = it.next();
            if (!EXAMPLE_FIELDS.contains(field)) return "unknown field \"" + field + "\"";
        }
        String verdict = e.path("verdict").asText();
        if (!VERDICTS.contains(verdict)) return "the verdict must be ASSIGN or REJECT";
        String header = e.path("tableHeader").asText("").strip();
        String row = e.path("rowLabel").asText("").strip();
        String bad = line("the table header", e.path("tableHeader"), MAX_LINE);
        if (bad == null) bad = line("the row", e.path("rowLabel"), MAX_LINE);
        if (bad == null) bad = line("the reason", e.path("why"), MAX_LINE);
        if (bad != null) return bad;
        if (header.isEmpty() && row.isEmpty()) return "say what the table header or the row looks like";
        if (e.path("why").asText("").isBlank()) return "give the reason in one sentence";
        JsonNode parameters = e.path("parameters");
        int used = 0;
        if (!parameters.isMissingNode() && !parameters.isObject()) return "the parameters must be an object";
        for (Iterator<String> it = parameters.fieldNames(); it.hasNext();) {
            String name = it.next();
            if (!names.contains(name)) return "\"" + name + "\" is not a parameter of this rule";
            JsonNode p = parameters.get(name);
            if (!p.isObject()) return name + " must be an object";
            for (Iterator<String> f = p.fieldNames(); f.hasNext();) {
                String field = f.next();
                if (!PARAMETER_FIELDS.contains(field)) return name + ": unknown field \"" + field + "\"";
            }
            String role = p.path("cellRole").asText("");
            if (role.isEmpty()) continue;
            used++;
            if (!CELL_ROLES.contains(role)) return name + ": the cell role must be one of " + String.join(", ", CELL_ROLES);
            String control = p.path("control").asText("");
            if (!control.isEmpty() && !CONTROL.matcher(control).matches()) return name + ": the control is a short lower-case name such as date or text";
            bad = line(name + " note", p.path("note"), MAX_NOTE);
            if (bad != null) return bad;
        }
        if ("ASSIGN".equals(verdict) && used == 0) return "an ASSIGN example needs at least one parameter with a cell role";
        JsonNode signals = e.path("signals");
        if (!signals.isMissingNode() && !signals.isArray()) return "the signals must be a list";
        Set<String> seen = new HashSet<>();
        for (JsonNode s : signals) {
            if (!SIGNALS.contains(s.asText()) || !seen.add(s.asText())) return "the signals must be different choices from the list";
        }
        if (seen.size() > 4) return "at most 4 signals";
        return null;
    }

    private static String line(String what, JsonNode value, int max) {
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual()) return what + " must be text";
        String text = value.asText();
        if (text.length() > max) return what + " is longer than " + max + " characters";
        if (text.chars().anyMatch(Character::isISOControl)) return what + " must be one line without control characters";
        if (text.contains("```")) return what + " must not contain a code fence";
        return null;
    }

    /** The text the model gets for valid examples. */
    static String render(JsonNode json) {
        StringBuilder out = new StringBuilder(HEAD);
        int n = 0;
        for (JsonNode e : json.path("examples")) {
            out.append("\nExample ").append(++n).append(" (").append(e.path("verdict").asText()).append(")");
            List<String> situation = new ArrayList<>();
            String header = e.path("tableHeader").asText("").strip();
            String row = e.path("rowLabel").asText("").strip();
            if (!header.isEmpty()) situation.add("table header \"" + header + "\"");
            if (!row.isEmpty()) situation.add("row \"" + row + "\"");
            out.append("\n  Situation: ").append(String.join("; ", situation));
            List<String> placed = new ArrayList<>();
            JsonNode parameters = e.path("parameters");
            for (Iterator<String> it = parameters.fieldNames(); it.hasNext();) {
                String name = it.next();
                JsonNode p = parameters.get(name);
                String role = p.path("cellRole").asText("");
                if (role.isEmpty()) continue;
                String control = p.path("control").asText("");
                String note = p.path("note").asText("").strip();
                placed.add(name + " = " + role + " cell" + (control.isEmpty() ? "" : " (" + control + " control)") + (note.isEmpty() ? "" : ", " + note));
            }
            if (!placed.isEmpty()) out.append("\n  Placement: ").append(String.join("; ", placed));
            JsonNode signals = e.path("signals");
            if (!signals.isEmpty()) {
                List<String> names = new ArrayList<>();
                signals.forEach(s -> names.add(s.asText()));
                out.append("\n  Signals: ").append(String.join("; ", names));
            }
            out.append("\n  Why: ").append(e.path("why").asText().strip());
        }
        return out.toString();
    }

    /** The text of stored examples for the model: structured examples are rendered, free text goes as it is. */
    static String forModel(String stored, ObjectMapper mapper) {
        if (!isStructured(stored)) return stored;
        try {
            return render(mapper.readTree(stored));
        } catch (Exception e) {
            throw new IllegalStateException("The stored examples are not valid JSON", e);
        }
    }
}
