package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceRulesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static KbDatabase kb(Path file, String build) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('" + build + "', '2026-01-01', 'PUBLISHED', 1, 'h')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, landlord_uri TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('" + build + "', 5, 'http://x/taakc/kb')");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, document_id INTEGER, source_rule_instance_id TEXT, raw_rule_json TEXT)");
            s.executeUpdate("INSERT INTO ref_rule_instance VALUES ('" + build + "', 5, 'S1', '{\"ruleId\":\"R1\"}')");
        }
        return KbDatabase.open(file);
    }

    @Test
    void theKbCopyIsStoredAndLaterReadWithoutTheKb(@TempDir Path dir) throws Exception {
        RunDatabase run = RunDatabase.open(dir.resolve("runs.db"));
        KbDatabase kb = kb(dir.resolve("kb.db"), "b1");

        SourceRules.Data first = SourceRules.fromRunOrKb(run, kb, MAPPER).load("r1", "b1", 5, List.of("S1"));
        SourceRules.Data later = SourceRules.fromRunOrKb(run, null, MAPPER).load("r1", "b1", 5, List.of("S1"));

        assertEquals("http://x/taakc/kb", first.landlord());
        assertEquals("R1", later.rules().get("S1").path("ruleId").asText());
        assertEquals("http://x/taakc/kb", later.landlord());
    }

    @Test
    void withNeitherACopyNorTheBuildTheLoadIsRefused(@TempDir Path dir) throws Exception {
        RunDatabase run = RunDatabase.open(dir.resolve("runs.db"));

        assertThrows(IllegalStateException.class, () -> SourceRules.fromRunOrKb(run, null, MAPPER).load("r1", "b1", 5, List.of("S1")));
        KbDatabase other = kb(dir.resolve("other.db"), "b2");
        assertThrows(IllegalStateException.class, () -> SourceRules.fromRunOrKb(run, other, MAPPER).load("r1", "b1", 5, List.of("S1")));
    }

    @Test
    void aStoredCopyIsKeptWhenTheKbGivenLacksTheBuild(@TempDir Path dir) throws Exception {
        RunDatabase run = RunDatabase.open(dir.resolve("runs.db"));
        SourceRules.fromRunOrKb(run, kb(dir.resolve("kb.db"), "b1"), MAPPER).load("r1", "b1", 5, List.of("S1"));
        KbDatabase other = kb(dir.resolve("other.db"), "b2");

        SourceRules.Data data = SourceRules.fromRunOrKb(run, other, MAPPER).load("r1", "b1", 5, List.of("S1", "S2"));

        assertTrue(data.rules().containsKey("S1"));
        assertNull(data.rules().get("S2"));
    }
}
