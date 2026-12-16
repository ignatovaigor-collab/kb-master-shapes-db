package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SiblingHtmlTest {

    private static final String HTML = "<html><body><table id=\"t1\"><tr id=\"r1\"><td id=\"c11\">A</td><td id=\"c12\">B</td></tr>"
            + "<tr id=\"r2\"><td id=\"c21\">x</td><td id=\"c22\"></td></tr></table></body></html>";
    private static final String METADATA = "<entry key=\"apollo:dcterms_identifier\">http://wolterskluwer.com/taakc/new-form</entry>";

    private SiblingHtml of(Path dir, String html, String metadata) throws Exception {
        Path h = html == null ? null : Files.writeString(dir.resolve("CMP-100.html"), html);
        Path m = metadata == null ? null : Files.writeString(dir.resolve("CMP-100.xml"), metadata);
        return new SiblingHtml(new SiblingIndex(List.of(new SiblingIndex.Sibling("CMP-100", 95, null, h == null ? null : h.toString(),
                m == null ? null : m.toString()))));
    }

    @Test
    void anIdThatExistsInTheSiblingHtmlIsUsedElseThePositionDecidesAndTheLandlordComesFromTheSidecar(@TempDir Path dir) throws Exception {
        SiblingHtml targets = of(dir, HTML, METADATA);
        CmsRuleBuilder.Place place = new CmsRuleBuilder.Place(1, 2, 2);

        assertEquals("c12", targets.objectId("CMP-100", "tableCell", place, "c12"), "the preferred id exists in the HTML");
        assertEquals("c22", targets.objectId("CMP-100", "tableCell", place, "gone"), "else the position decides");
        assertEquals("c22", targets.objectId("cmp-100", "tableCell", place, null));
        assertEquals("r2", targets.objectId("CMP-100", "tableRow", place, null));
        assertEquals("t1", targets.objectId("CMP-100", "table", place, null));
        assertEquals("http://wolterskluwer.com/taakc/new-form", targets.landlord("CMP-100"));
    }

    @Test
    void aMissingFileOrASidecarWithoutAnIdentifierGivesNothingToWrite(@TempDir Path dir) throws Exception {
        assertNull(of(dir, null, METADATA).objectId("CMP-100", "tableCell", new CmsRuleBuilder.Place(1, 2, 2), "c22"));
        assertNull(of(dir, HTML, "<entry key=\"other\">x</entry>").landlord("CMP-100"), "the nil landlord is not a landlord");
        assertNull(of(dir, HTML, null).landlord("CMP-100"));
        assertNull(of(dir, HTML, METADATA).landlord("NOPE"));
        assertNull(of(dir, HTML, METADATA).objectId("NOPE", "tableCell", new CmsRuleBuilder.Place(1, 2, 2), null));
    }
}
