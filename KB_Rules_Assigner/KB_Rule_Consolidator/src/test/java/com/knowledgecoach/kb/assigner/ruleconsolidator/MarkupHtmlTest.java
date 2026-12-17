package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;

class MarkupHtmlTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HTML = "<html><body><table id=\"t\">"
            + "<tr id=\"r1\" data-row-type=\"header\"><td id=\"c11\">Question</td><td id=\"c12\">Answer</td></tr>"
            + "<tr id=\"r2\" class=\"\"><td id=\"c21\">Q1</td><td id=\"c22\"></td></tr>"
            + "<tr id=\"r3\" class=\"x level-3\"><td id=\"c31\">Q2</td><td id=\"c32\"><p></p></td></tr>"
            + "<tr id=\"r4\"><td id=\"c41\">Q3</td><td id=\"c42\">typed</td></tr>"
            + "<tr id=\"r5\" data-row-parent=\"r1\" data-row-level=\"1\"><td id=\"c51\">Q4</td><td id=\"c52\"><input type=\"text\" id=\"old\"></td></tr>"
            + "<tr id=\"r6\"><td id=\"c61\">Q5</td><td id=\"c62\"></td></tr>"
            + "</table></body></html>";

    private static JsonNode markup(String controls, String hierarchy) throws Exception {
        return MAPPER.readTree("{\"controls\": [" + controls + "], \"hierarchy\": [" + hierarchy + "]}");
    }

    private static String control(int r, int c, String kind, String clone, boolean applied) {
        return "{\"T\": 1, \"R\": " + r + ", \"C\": " + c + ", \"kind\": \"" + kind + "\", \"cloneFrom\": " + clone + ", \"applied\": " + applied + "}";
    }

    private static String child(int r, int parent, int level) {
        return "{\"T\": 1, \"R\": " + r + ", \"parentR\": " + parent + ", \"level\": " + level + ", \"applied\": true}";
    }

    private static String apply(JsonNode markup, MarkupHtml.Stats stats, Map<SourceControls.Ref, String> clones) {
        return MarkupHtml.apply(HTML, TargetHtmlIds.from(Jsoup.parse(HTML)), markup, "r1", clones, stats);
    }

    @Test
    void aContentControlPlaceholderIsReplacedByTheControlAndItsParagraphStays() throws Exception {
        String html = "<table id=\"t\"><tr id=\"r1\"><td id=\"a\">Q</td><td id=\"b\"><p id=\"p1\">Choose an item</p></td></tr>"
                + "<tr id=\"r2\"><td id=\"c\">Q</td><td id=\"d\"><p id=\"p2\">Choose an item or type</p></td></tr></table>";
        MarkupHtml.Stats stats = new MarkupHtml.Stats();
        String out = MarkupHtml.apply(html, TargetHtmlIds.from(Jsoup.parse(html)),
                markup(control(1, 2, "TEXT", "null", true) + "," + control(2, 2, "TEXT", "null", true), ""), "r1", Map.of(), stats);

        Document doc = Jsoup.parse(out);
        assertEquals("", doc.getElementById("b").text());
        assertEquals(1, doc.getElementById("b").select("input").size());
        assertEquals(1, doc.getElementById("b").select("p#p1").size());
        assertEquals("Choose an item or type", doc.getElementById("d").text());
        assertEquals(1, stats.controlsWritten);
        assertEquals(Map.of("CELL_NOT_EMPTY", 1), stats.controlsSkipped);
    }

    @Test
    void aPlaceholderWrittenWithEntitiesItalicsOrDirectlyInTheCellIsReplacedToo() throws Exception {
        String html = "<table id=\"t\"><tr id=\"r1\"><td id=\"a\"><p id=\"p1\">&lt;<i>Type to add new item.</i>&gt;</p></td></tr>"
                + "<tr id=\"r2\"><td id=\"b\">Choose an item</td></tr><tr id=\"r3\"><td id=\"c\"><p>Choose&nbsp;all that apply</p></td></tr></table>";
        MarkupHtml.Stats stats = new MarkupHtml.Stats();
        String out = MarkupHtml.apply(html, TargetHtmlIds.from(Jsoup.parse(html)), markup(String.join(",",
                control(1, 1, "TEXT", "null", true), control(2, 1, "TEXT", "null", true), control(3, 1, "TEXT", "null", true)), ""),
                "r1", Map.of(), stats);

        Document doc = Jsoup.parse(out);
        for (String id : new String[] {"a", "b", "c"}) {
            assertEquals("", doc.getElementById(id).text(), id);
            assertEquals(1, doc.getElementById(id).select("input").size(), id);
        }
        assertEquals(3, stats.controlsWritten);
    }

    @Test
    void controlsGoOnlyIntoEmptyCellsAndEveryOtherCaseIsSkippedAndCounted() throws Exception {
        MarkupHtml.Stats stats = new MarkupHtml.Stats();
        String select = "<select class=\"wk-field-select\" id=\"" + SourceControls.ID_PLACEHOLDER + "\"><option value=\"y\">Y</option></select>";
        String out = apply(markup(String.join(",",
                control(2, 2, "NUMBER_CURRENCY", "null", true),
                control(3, 2, "SIGNOFF", "null", true),
                control(4, 2, "TEXT", "null", true),
                control(5, 2, "TEXT", "null", true),
                control(9, 1, "TEXT", "null", true),
                control(2, 1, "SELECT", "{\"kbT\": 1, \"kbR\": 9, \"kbC\": 9}", true),
                control(3, 1, "CHECKBOX", "null", true),
                control(6, 2, "SELECT", "{\"kbT\": 1, \"kbR\": 2, \"kbC\": 2}", true),
                control(6, 1, "TEXT", "null", false)), ""), stats, Map.of(new SourceControls.Ref(1, 2, 2), select));

        Document doc = Jsoup.parse(out);
        String written = doc.getElementById("c22").select("input").first().outerHtml();
        assertTrue(written.matches("<input class=\"wk-field-input\" type=\"number\" name=\"input_number\" id=\"[0-9a-f-]{36}\" data-type=\"currency\">"), written);
        assertTrue(doc.getElementById("c32").html().contains("data-signoff"), "a signoff goes after the empty paragraph");
        assertEquals("typed", doc.getElementById("c42").text());
        assertEquals(1, doc.getElementById("c52").select("input").size(), "the existing control stays alone");
        assertEquals("Y", doc.getElementById("c62").select("select > option").text());
        assertFalse(doc.getElementById("c62").html().contains("{{ID}}"));
        assertEquals("", doc.getElementById("c61").select("input,select").text());
        assertEquals(3, stats.controlsWritten);
        assertEquals(Map.of("CELL_HAS_CONTROL", 1, "CELL_NOT_EMPTY", 1, "CELL_NOT_FOUND", 1, "NO_CLONE_SOURCE", 1, "UNKNOWN_KIND", 1), stats.controlsSkipped);
    }

    @Test
    void aChildRowGetsItsLevelClassItsParentAndItsLevelAndKeepsItsOtherAttributes() throws Exception {
        MarkupHtml.Stats stats = new MarkupHtml.Stats();

        String out = apply(markup("", String.join(",", child(2, 1, 1), child(3, 2, 2), child(4, 3, 3), child(5, 1, 1), child(9, 1, 1))), stats, Map.of());

        assertTrue(out.contains("<tr id=\"r2\" class=\"level-1\" data-row-parent=\"r1\" data-row-level=\"1\">"), out);
        assertTrue(out.contains("<tr id=\"r3\" class=\"x level-2\" data-row-parent=\"r2\" data-row-level=\"2\">"), out);
        assertTrue(out.contains("<tr class=\"level-3\" id=\"r4\" data-row-parent=\"r3\" data-row-level=\"3\">"), out);
        assertTrue(out.contains("<tr id=\"r5\" data-row-parent=\"r1\" data-row-level=\"1\">"), "an existing parent is not changed");
        assertTrue(out.contains("<tr id=\"r1\" data-row-type=\"header\">"));
        assertEquals(3, stats.rowsMadeChildren);
        assertEquals(Map.of("ROW_ALREADY_CHILD", 1, "ROW_NOT_FOUND", 1), stats.rowsSkipped);
    }

    @Test
    void entriesNotAppliedAndAMarkupWithNothingToDoLeaveTheTextByteForByte() throws Exception {
        MarkupHtml.Stats stats = new MarkupHtml.Stats();

        assertEquals(HTML, apply(markup(control(2, 2, "TEXT", "null", false), "{\"T\": 1, \"R\": 3, \"parentR\": 2, \"level\": 1, \"applied\": false}"), stats, Map.of()));
        assertEquals(HTML, apply(markup("", ""), stats, Map.of()));
        assertEquals(0, stats.controlsWritten + stats.rowsMadeChildren);
    }

    @Test
    void upperCaseTagsSingleQuotedIdsAGreaterThanInAnAttributeAndNonBreakingSpacesAreHandled() throws Exception {
        String html = "<TABLE><TR ID='ra'><TH id='h1'>Head</TH><TD id='h2' title=\"a>b\"></TD></TR>"
                + "<TR id='rb' CLASS=lvl><TD id='x1'>&nbsp;</TD><TD id='x2'><table><tr><td id='n1'></td></tr></table></TD></TR></TABLE>";
        MarkupHtml.Stats stats = new MarkupHtml.Stats();

        String out = MarkupHtml.apply(html, TargetHtmlIds.from(Jsoup.parse(html)), markup(String.join(",",
                control(1, 2, "TEXT", "null", true), control(2, 1, "TEXT", "null", true), control(2, 2, "TEXT", "null", true),
                control(1, 1, "TEXT", "null", true)), child(2, 1, 1)), "r1", Map.of(), stats);

        assertTrue(out.contains("<TD id='h2' title=\"a>b\"><input class=\"wk-field-input\" type=\"text\""), out);
        assertTrue(out.contains("<TD id='x1'>&nbsp;<input class=\"wk-field-input\""), out);
        assertTrue(out.contains("<TR id='rb' class=\"lvl level-1\" data-row-parent=\"ra\" data-row-level=\"1\">"), out);
        assertEquals(2, stats.controlsWritten);
        assertEquals(Map.of("CELL_NOT_EMPTY", 2), stats.controlsSkipped, "a nested table and a header text are not empty");
        assertEquals(1, stats.rowsMadeChildren);
    }

    @Test
    void theControlIdIsTheSameOnEveryRunOfTheSameRunAndCell() throws Exception {
        String first = apply(markup(control(2, 2, "TEXT", "null", true), ""), new MarkupHtml.Stats(), Map.of());
        String second = apply(markup(control(2, 2, "TEXT", "null", true), ""), new MarkupHtml.Stats(), Map.of());

        assertEquals(first, second);
    }
}
