package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.instructions.InstructionService;
import com.knowledgecoach.kb.studio.instructions.InstructionStore;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The rule instance and document counts shown with each card come from the active build of the selected KB. */
class InstructionKbUsageTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private InstructionService service(Path temp, Path kb) throws Exception {
        StudioDatabase database = StudioDatabase.open(temp.resolve("work").resolve("studio.db"));
        return new InstructionService(InstructionSnapshotTest.config(temp), new InstructionStore(database, MAPPER), new FakeLauncher(), MAPPER, () -> kb);
    }

    @Test
    void countsInstancesAndDocumentsOfTheActiveBuildOnly(@TempDir Path temp) throws Exception {
        Path kb = temp.resolve("kc.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE ref_build(build_id TEXT, created_at TEXT, status TEXT, active_flag INTEGER)");
            sql.execute("CREATE TABLE ref_rule_instance(build_id TEXT, document_id TEXT, rule_id TEXT)");
            sql.execute("INSERT INTO ref_build VALUES ('old','2026-01-01','PUBLISHED',0),('new','2026-02-01','PUBLISHED',1)");
            sql.execute("INSERT INTO ref_rule_instance VALUES ('new','d1','R1'),('new','d1','R1'),('new','d2','R1'),('new','d2','R2'),('old','d9','R1')");
        }
        InstructionService service = service(temp, kb);

        ObjectNode r1 = service.kbUsage("R1");
        assertTrue(r1.path("available").asBoolean());
        assertEquals("new", r1.path("buildId").asText());
        assertEquals(3, r1.path("instances").asInt());
        assertEquals(2, r1.path("documents").asInt());

        ObjectNode none = service.kbUsage("R3");
        assertTrue(none.path("available").asBoolean());
        assertEquals(0, none.path("instances").asInt());
        assertEquals(0, none.path("documents").asInt());
    }

    @Test
    void aMissingKbFileIsReportedAsUnavailableInsteadOfFailing(@TempDir Path temp) throws Exception {
        ObjectNode usage = service(temp, temp.resolve("none.db")).kbUsage("R1");

        assertFalse(usage.path("available").asBoolean(true));
    }
}
