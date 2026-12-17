package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgecoach.kb.assigner.common.Placeholders;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.parser.Parser;

/**
 * Purpose: writes the applied markup entries into the HTML text of a target: controls in empty cells, parents on rows.
 * Place: used by CmsExporter after the rules script is set; edits are made on the text so the rest stays byte for byte.
 * Contract: a cell with text or a control, or a missing element, is skipped and counted; a placeholder is replaced.
 * Verification: MarkupHtmlTest and CmsExporterTest.
 */
final class MarkupHtml {

    /** What was written and what was left alone, with the reason for each skip. */
    static final class Stats {
        int controlsWritten;
        int rowsMadeChildren;
        final Map<String, Integer> controlsSkipped = new TreeMap<>();
        final Map<String, Integer> rowsSkipped = new TreeMap<>();
    }

    private record Edit(int start, int end, String text) {}

    private static final Pattern INTERACTIVE = Pattern.compile("<(input|select|textarea)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAGS = Pattern.compile("<[^>]*>");
    private static final Pattern CLASS = Pattern.compile("(?<![\\w-])class=(?:([\"'])(.*?)\\1|([^\\s>\"']+))", Pattern.CASE_INSENSITIVE);
    /** Attribute text of a start tag, where a quoted value may hold a '>'. */
    private static final String ATTRIBUTES = "(?:[^>\"']|\"[^\"]*\"|'[^']*')*";

    private MarkupHtml() {}

    /** The text with every applied control and child row of the markup section written in. */
    static String apply(String html, TargetHtmlIds ids, JsonNode markup, String runId, Map<SourceControls.Ref, String> clones, Stats stats) {
        List<Edit> edits = new ArrayList<>();
        for (JsonNode c : markup.path("controls")) {
            if (!c.path("applied").asBoolean()) continue;
            int t = c.path("T").asInt(), r = c.path("R").asInt(), col = c.path("C").asInt();
            String cellId = ids.cell(t, r, col);
            if (cellId == null) {
                skip(stats.controlsSkipped, "CELL_NOT_FOUND");
                continue;
            }
            String control = controlHtml(c, UUID.nameUUIDFromBytes((runId + "|control|" + t + "|" + r + "|" + col).getBytes(StandardCharsets.UTF_8)).toString(), clones);
            if (control == null) {
                skip(stats.controlsSkipped, "SELECT".equals(c.path("kind").asText()) ? "NO_CLONE_SOURCE" : "UNKNOWN_KIND");
                continue;
            }
            Matcher start = startTag(html, "td|th", cellId);
            if (!start.find()) {
                skip(stats.controlsSkipped, "CELL_NOT_FOUND");
                continue;
            }
            Matcher end = Pattern.compile("</" + start.group(1) + "\\s*>", Pattern.CASE_INSENSITIVE).matcher(html);
            if (!end.find(start.end())) {
                skip(stats.controlsSkipped, "CELL_NOT_FOUND");
                continue;
            }
            String inner = html.substring(start.end(), end.start());
            String innerText = Parser.unescapeEntities(TAGS.matcher(inner).replaceAll(""), false).replace('\u00a0', ' ');
            if (INTERACTIVE.matcher(inner).find()) {
                skip(stats.controlsSkipped, "CELL_HAS_CONTROL");
            } else if (inner.toLowerCase().contains("<table") || !innerText.isBlank() && !Placeholders.isPlaceholder(innerText)) {
                skip(stats.controlsSkipped, "CELL_NOT_EMPTY");
            } else if (innerText.isBlank()) {
                edits.add(new Edit(end.start(), end.start(), control));
                stats.controlsWritten++;
            } else {
                edits.add(new Edit(start.end(), end.start(), inner.replaceAll("(?:^|(?<=>))[^<>]+(?=<|$)", "") + control));
                stats.controlsWritten++;
            }
        }
        for (JsonNode h : markup.path("hierarchy")) {
            if (!h.path("applied").asBoolean()) continue;
            int t = h.path("T").asInt();
            String rowId = ids.row(t, h.path("R").asInt());
            String parentId = ids.row(t, h.path("parentR").asInt());
            if (rowId == null || parentId == null) {
                skip(stats.rowsSkipped, "ROW_NOT_FOUND");
                continue;
            }
            Matcher start = startTag(html, "tr", rowId);
            if (!start.find()) {
                skip(stats.rowsSkipped, "ROW_NOT_FOUND");
                continue;
            }
            String tag = start.group();
            if (tag.contains("data-row-parent")) {
                skip(stats.rowsSkipped, "ROW_ALREADY_CHILD");
                continue;
            }
            edits.add(new Edit(start.start(), start.end(), childTag(tag, parentId, h.path("level").asInt())));
            stats.rowsMadeChildren++;
        }
        edits.sort(Comparator.comparingInt(Edit::start).reversed());
        StringBuilder out = new StringBuilder(html);
        for (Edit e : edits) out.replace(e.start(), e.end(), e.text());
        return out.toString();
    }

    private static void skip(Map<String, Integer> counts, String reason) {
        counts.merge(reason, 1, Integer::sum);
    }

    private static Matcher startTag(String html, String tags, String id) {
        return Pattern.compile("<(" + tags + ")\\b" + ATTRIBUTES + "?(?<![\\w-])id=[\"']" + Pattern.quote(id) + "[\"']" + ATTRIBUTES + ">",
                Pattern.CASE_INSENSITIVE).matcher(html);
    }

    /** The start tag of a row with its level class, its parent row and its level; the other attributes stay as they were. */
    private static String childTag(String tag, String parentId, int level) {
        Matcher cls = CLASS.matcher(tag);
        String withClass;
        if (cls.find()) {
            String quote = cls.group(1) != null ? cls.group(1) : "\"";
            StringBuilder kept = new StringBuilder();
            for (String token : (cls.group(2) != null ? cls.group(2) : cls.group(3)).trim().split("\\s+")) {
                if (!token.isEmpty() && !token.matches("level-\\d+")) kept.append(token).append(' ');
            }
            withClass = tag.substring(0, cls.start()) + "class=" + quote + kept + "level-" + level + quote + tag.substring(cls.end());
        } else {
            withClass = tag.replaceFirst("(?i)^<tr", "<tr class=\"level-" + level + "\"");
        }
        return withClass.substring(0, withClass.length() - 1) + " data-row-parent=\"" + parentId + "\" data-row-level=\"" + level + "\">";
    }

    /** The control element for an entry, with its new id; null for an unknown kind or a drop-down with no KB source. */
    private static String controlHtml(JsonNode entry, String id, Map<SourceControls.Ref, String> clones) {
        return switch (entry.path("kind").asText()) {
            case "TEXT" -> "<input class=\"wk-field-input\" type=\"text\" name=\"input_text\" id=\"" + id + "\">";
            case "SIGNOFF" -> "<input class=\"wk-field-input sign-off\" type=\"text\" name=\"input_text\" id=\"" + id + "\" data-signoff=\"\">";
            case "NUMBER" -> "<input class=\"wk-field-input\" type=\"number\" name=\"input_number\" id=\"" + id + "\">";
            case "NUMBER_CURRENCY" -> "<input class=\"wk-field-input\" type=\"number\" name=\"input_number\" id=\"" + id + "\" data-type=\"currency\">";
            case "NUMBER_PERCENTAGE" -> "<input class=\"wk-field-input\" type=\"number\" name=\"input_number\" id=\"" + id + "\" data-type=\"percentage\">";
            case "DATE" -> "<input class=\"wk-field-input\" type=\"date\" id=\"" + id + "\">";
            case "TARGET" -> "<input class=\"wk-field-input\" type=\"text\" id=\"" + id + "\" data-target=\"\">";
            case "TARGET_DRILL" -> "<input class=\"wk-field-input\" type=\"text\" id=\"" + id + "\" data-target=\"\" data-drill-down=\"\">";
            case "SELECT" -> {
                JsonNode clone = entry.path("cloneFrom");
                String template = clone.isObject() ? clones.get(new SourceControls.Ref(clone.path("kbT").asInt(), clone.path("kbR").asInt(), clone.path("kbC").asInt())) : null;
                yield template == null ? null : template.replace(SourceControls.ID_PLACEHOLDER, id);
            }
            default -> null;
        };
    }
}
