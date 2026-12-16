package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportCmsCommandTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private static Path kb(Path dir) throws Exception {
        Path file = dir.resolve("kb.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, 'h')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, landlord_uri TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 5, 'http://x/taakc/kb')");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, document_id INTEGER, source_rule_instance_id TEXT, raw_rule_json TEXT)");
            s.executeUpdate("INSERT INTO ref_rule_instance VALUES ('b1', 5, 'S1', '{\"ruleId\":\"R1\",\"parameterGroups\":[{\"parameters\":["
                    + "{\"parameterName\":\"Target\",\"providedValue\":{\"objectType\":\"tableCell\",\"objectId\":\"old\",\"landlord\":\"http://x/taakc/kb\"}}]}]}')");
        }
        return file;
    }

    @Test
    void writesTheHtmlWithTheRuleAndTheSummary(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, "<html><body><table><tr id=\"r1\"><td id=\"a\">1</td></tr><tr id=\"r2\"><td id=\"b\">2</td></tr></table></body></html>");
        Path metadata = dir.resolve("X-1 form.html.metadata.properties.xml");
        Files.writeString(metadata, "<entry key=\"apollo:dcterms_identifier\">http://x/taakc/target</entry>");

        int code = run("export-cms", "--kb-db", kb(dir).toString(), "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1",
                "--html", html.toString(), "--metadata", metadata.toString(), "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        Path out = dir.resolve("out").resolve("r1");
        String exported = Files.readString(out.resolve("X-1 form.html"));
        assertTrue(exported.contains("<script id=\"rules\" type=\"application/json\">"));
        assertTrue(exported.contains("\"objectId\":\"b\""));
        assertTrue(exported.contains("http://x/taakc/target"));
        assertEquals(1, new ObjectMapper().readTree(Files.readString(out.resolve("X-1.export-summary.json"))).path("rulesExported").asInt());
        assertTrue(Files.readString(html).contains("<tr id=\"r1\"><td id=\"a\">1</td></tr>") && !Files.readString(html).contains("script"));
    }

    @Test
    void aMarkupJobIsWrittenIntoTheHtmlAndReportedAndTheConfidenceOptionIsChecked(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, "<html><body><table><tr id=\"r1\"><td id=\"a\">1</td><td id=\"a2\"></td></tr>"
                + "<tr id=\"r2\"><td id=\"b\">2</td><td id=\"b2\"></td></tr></table></body></html>");
        Path runDb = ConsolidationFixture.runDb(dir);
        Path kbFile = kb(dir);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + runDb); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO judgement_job(job_id,package_name,status,created_at,pass_kind,base_job_id) VALUES ('fj-mk','p','DONE','2026-01-01T11:00','MARKUP','fj-1')");
            s.executeUpdate("INSERT INTO judgement_document(job_id,document_code,attempt,run_id,parent_document_id,status) VALUES ('fj-mk','X-1',1,'r1',5,'DONE')");
            String insert = "INSERT INTO judgement_decision(job_id,document_code,attempt,chunk_name,item_id,rule_id,rule_name,verdict,confidence,usable,flags_json,decision_json)"
                    + " VALUES ('fj-mk','X-1',1,'c1','";
            s.executeUpdate(insert + "X-1-T01-W1.c2.2','','','CONTROL','HIGH',1,'[]','{\"itemId\":\"X-1-T01-W1.c2.2\",\"verdict\":\"CONTROL\","
                    + "\"confidence\":\"HIGH\",\"T\":1,\"R\":2,\"C\":2,\"kind\":\"TEXT\",\"cloneFrom\":null,\"evidence\":[\"KB\"]}')");
            s.executeUpdate(insert + "X-1-T01-W1.h2','','','HIERARCHY','HIGH',1,'[]','{\"itemId\":\"X-1-T01-W1.h2\",\"verdict\":\"HIERARCHY\","
                    + "\"confidence\":\"HIGH\",\"T\":1,\"R\":2,\"parentR\":1,\"level\":1,\"evidence\":[\"KB\"]}')");
        }

        int code = run("export-cms", "--kb-db", kbFile.toString(), "--run-db", runDb.toString(), "--run-id", "r1",
                "--html", html.toString(), "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        String exported = Files.readString(dir.resolve("out/r1/X-1 form.html"));
        assertTrue(exported.contains("<td id=\"b2\"><input class=\"wk-field-input\" type=\"text\" name=\"input_text\" id=\""), exported);
        assertTrue(exported.contains("<tr class=\"level-1\" id=\"r2\" data-row-parent=\"r1\" data-row-level=\"1\">"), exported);
        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("Markup: 1 control(s) and 1 child row(s) written"), outBytes.toString(StandardCharsets.UTF_8));

        assertEquals(1, run("export-cms", "--kb-db", kbFile.toString(), "--run-db", runDb.toString(), "--run-id", "r1", "--html", html.toString(),
                "--markup-controls-confidence", "LOW", "--out-dir", dir.resolve("out2").toString()));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("HIGH or MEDIUM"));
    }

    @Test
    void theMetadataSidecarIsFoundBesideTheHtmlFolder(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("pkg/Html/100 Folder/X-1 form.html");
        Files.createDirectories(html.getParent());
        Files.writeString(html, "<html><body><table><tr id=\"r1\"><td id=\"a\">1</td></tr><tr id=\"r2\"><td id=\"b\">2</td></tr></table></body></html>");
        Path sidecar = dir.resolve("pkg/Metadata/100 Folder/X-1 form.html.metadata.properties.xml");
        Files.createDirectories(sidecar.getParent());
        Files.writeString(sidecar, "<entry key=\"apollo:dcterms_identifier\">http://x/taakc/found</entry>");

        int code = run("export-cms", "--kb-db", kb(dir).toString(), "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1",
                "--html", html.toString(), "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(Files.readString(dir.resolve("out/r1/X-1 form.html")).contains("http://x/taakc/found"));
        assertTrue(!outBytes.toString(StandardCharsets.UTF_8).contains("no Metadata sidecar"));
    }

    @Test
    void aFileNameWithoutTheFormCodeIsOnlyAWarning(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("other.html");
        Files.writeString(html, "<html><body><table><tr id=\"r1\"><td id=\"a\">1</td></tr><tr id=\"r2\"><td id=\"b\">2</td></tr></table></body></html>");

        int code = run("export-cms", "--kb-db", kb(dir).toString(), "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1",
                "--html", html.toString(), "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("does not contain the form code X-1"));
    }

    private static final String PAGE = "<html><body><table><tr id=\"r1\"><td id=\"a\">1</td></tr><tr id=\"r2\"><td id=\"b\">2</td></tr></table></body></html>";

    @Test
    void anExportStoresTheSourceRulesSoTheNextOneNeedsNoKb(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, PAGE);
        Path runDb = ConsolidationFixture.runDb(dir);
        assertEquals(0, run("export-cms", "--kb-db", kb(dir).toString(), "--run-db", runDb.toString(), "--run-id", "r1",
                "--html", html.toString(), "--out-dir", dir.resolve("first").toString()), errBytes.toString(StandardCharsets.UTF_8));
        Files.delete(dir.resolve("kb.db"));

        int code = run("export-cms", "--run-db", runDb.toString(), "--run-id", "r1", "--html", html.toString(), "--out-dir", dir.resolve("second").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        assertEquals(Files.readString(dir.resolve("first/r1/X-1 form.html")), Files.readString(dir.resolve("second/r1/X-1 form.html")));
    }

    @Test
    void consolidateWithAKbStoresTheCopyAndAnExportNeedsNoKb(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, PAGE);
        Path runDb = ConsolidationFixture.runDb(dir);
        assertEquals(0, run("consolidate", "--kb-db", kb(dir).toString(), "--run-db", runDb.toString(), "--run-id", "r1", "--out-dir", dir.resolve("c").toString()),
                errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("Stored the KB source rules"));

        int code = run("export-cms", "--run-db", runDb.toString(), "--run-id", "r1", "--html", html.toString(), "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(Files.readString(dir.resolve("out/r1/X-1 form.html")).contains("\"objectId\":\"b\""));
    }

    @Test
    void withoutAStoredCopyOrAKbTheExportIsRefusedWithTheReason(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, PAGE);

        int code = run("export-cms", "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1", "--html", html.toString());

        assertEquals(1, code);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("no stored copy of its KB source rules"));
    }

    @Test
    void aKbWithoutTheRunsBuildIsNotUsed(@TempDir Path dir) throws Exception {
        Path html = dir.resolve("X-1 form.html");
        Files.writeString(html, PAGE);
        Path kb = kb(dir);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE ref_build SET build_id = 'other'");
        }

        int code = run("export-cms", "--kb-db", kb.toString(), "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1", "--html", html.toString());

        assertEquals(1, code);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("does not hold build b1"));
    }

    @Test
    void aMissingHtmlFileIsAnError(@TempDir Path dir) throws Exception {
        assertEquals(1, run("export-cms", "--kb-db", kb(dir).toString(), "--run-db", ConsolidationFixture.runDb(dir).toString(), "--run-id", "r1",
                "--html", dir.resolve("none.html").toString()));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("Target HTML not found"));
    }
}
