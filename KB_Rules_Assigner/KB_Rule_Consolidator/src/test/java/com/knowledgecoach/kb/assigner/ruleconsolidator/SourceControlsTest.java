package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceControlsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SourceControls.Ref SELECT = new SourceControls.Ref(1, 2, 2);
    private static final SourceControls.Ref TEXT = new SourceControls.Ref(1, 3, 2);

    private RunDatabase run;
    private KbDatabase kb;

    /** KB document 5 of build b1: a multiple-choice drop-down at T1 R2 C2 and a text input at T1 R3 C2. */
    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        run = RunDatabase.open(dir.resolve("runs.db"));
        Path file = dir.resolve("kb.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, 'h')");
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, original_cms_id TEXT,"
                    + " canonical_id TEXT, parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, sequence_index INTEGER,"
                    + " table_ordinal INTEGER, row_ordinal INTEGER, cell_ordinal INTEGER, displayed_text TEXT, normalized_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER, control_type TEXT, raw_control_json TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_option (build_id TEXT, control_pk INTEGER, option_position INTEGER, option_text TEXT, option_value TEXT)");
            s.executeUpdate("INSERT INTO ref_document_object VALUES (1, 'b1', 5, 'sel', 'C1', NULL, 'table_cell', 'CANONICAL', 1, 1, 2, 2, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_document_object VALUES (2, 'b1', 5, 'sel', 'H1', NULL, 'html:td', 'HTML', 2, NULL, NULL, NULL, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_document_object VALUES (3, 'b1', 5, 'txt', 'C3', NULL, 'table_cell', 'CANONICAL', 3, 1, 3, 2, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_document_object VALUES (4, 'b1', 5, 'txt', 'H3', NULL, 'html:td', 'HTML', 4, NULL, NULL, NULL, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (1, 'b1', 2, 'singleSelect', "
                    + "'{\"attributes\":{\"class\":\"wk-field-select\",\"id\":\"old\",\"data-dynamic-list-id\":\"1\",\"data-multiple\":\"\"}}')");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (2, 'b1', 4, 'text', '{\"attributes\":{\"class\":\"wk-field-input\"}}')");
            s.executeUpdate("INSERT INTO ref_input_option VALUES ('b1', 1, 2, 'No & maybe', 'no')");
            s.executeUpdate("INSERT INTO ref_input_option VALUES ('b1', 1, 1, 'Yes', 'yes')");
        }
        kb = KbDatabase.open(file);
    }

    private static final String EXPECTED = "<select class=\"wk-field-select\" data-dynamic-list-id=\"1\" data-multiple=\"\" id=\"{{ID}}\">"
            + "<option value=\"yes\">Yes</option><option value=\"no\">No &amp; maybe</option></select>";

    private int stored() throws Exception {
        try (Connection c = run.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM run_source_control")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    @Test
    void aDropDownIsReadFromTheKbWithItsOptionsInOrderStoredAndThenServedWithoutTheKb() throws Exception {
        Map<SourceControls.Ref, String> first = SourceControls.fromRunOrKb(run, kb, MAPPER).load("r1", "b1", 5, List.of(SELECT, TEXT));

        assertEquals(Map.of(SELECT, EXPECTED), first, "a text input is not a drop-down and gives nothing");
        assertEquals(1, stored());
        assertEquals(Map.of(SELECT, EXPECTED), SourceControls.fromRunOrKb(run, null, MAPPER).load("r1", "b1", 5, List.of(SELECT)));
    }

    @Test
    void aCellTheCopyLacksAndTheKbCannotGiveIsAbsentAndAnotherBuildIsNotRead() throws Exception {
        assertTrue(SourceControls.fromRunOrKb(run, null, MAPPER).load("r1", "b1", 5, List.of(SELECT)).isEmpty());
        assertTrue(SourceControls.fromRunOrKb(run, kb, MAPPER).load("r1", "b9", 5, List.of(SELECT)).isEmpty());
        assertEquals(0, stored());
        assertTrue(SourceControls.fromRunOrKb(run, kb, MAPPER).load("r1", "b1", 6, List.of(SELECT)).isEmpty(), "another document has no such cell");
    }

    @Test
    void aStoredCopyIsNeverReplacedByACaptureFromTheKb() throws Exception {
        var consolidated = MAPPER.readTree("{\"runId\": \"r1\", \"buildId\": \"b1\", \"parentDocumentId\": 5, \"markup\": {\"controls\": ["
                + "{\"kind\": \"SELECT\", \"cloneFrom\": {\"kbT\": 1, \"kbR\": 2, \"kbC\": 2}, \"applied\": true, \"reason\": null}]}}");
        SourceControls.capture(run, kb, MAPPER, consolidated);
        try (Connection c = run.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE run_source_control SET control_html = 'kept'");
        }

        SourceControls.capture(run, kb, MAPPER, consolidated);

        assertEquals(Map.of(SELECT, "kept"), SourceControls.fromRunOrKb(run, null, MAPPER).load("r1", "b1", 5, List.of(SELECT)));
        assertEquals(1, stored());
    }

    @Test
    void theRefsAreTheUsableSelectEntriesAndCaptureStoresThem() throws Exception {
        var consolidated = MAPPER.readTree("{\"runId\": \"r1\", \"buildId\": \"b1\", \"parentDocumentId\": 5, \"markup\": {\"controls\": ["
                + "{\"kind\": \"SELECT\", \"cloneFrom\": {\"kbT\": 1, \"kbR\": 2, \"kbC\": 2}, \"applied\": true, \"reason\": null},"
                + "{\"kind\": \"SELECT\", \"cloneFrom\": {\"kbT\": 1, \"kbR\": 2, \"kbC\": 2}, \"applied\": false, \"reason\": \"BELOW_POLICY\"},"
                + "{\"kind\": \"SELECT\", \"cloneFrom\": {\"kbT\": 1, \"kbR\": 9, \"kbC\": 9}, \"applied\": false, \"reason\": \"FLAGGED\"},"
                + "{\"kind\": \"TEXT\", \"cloneFrom\": null, \"applied\": true, \"reason\": null}]}}");

        assertEquals(List.of(SELECT), SourceControls.refs(consolidated));
        SourceControls.capture(run, kb, MAPPER, consolidated);
        assertEquals(1, stored());
        assertFalse(SourceControls.refs(MAPPER.readTree("{\"runId\": \"r1\"}")).iterator().hasNext());
    }
}
