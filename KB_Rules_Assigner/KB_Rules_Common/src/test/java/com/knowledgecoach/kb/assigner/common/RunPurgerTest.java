package com.knowledgecoach.kb.assigner.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunPurgerTest {

    private RunDatabase database;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        database = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            seed(s, "studio-t1-X-1-20261201", "X-1", "jp1", "je1");
            seed(s, "studio-t1-X-1-20261202", "X-1", "jp2", "je2");
            seed(s, "studio-t1-X-10-20261203", "X-10", "jp3", "je3");
            seed(s, "cli-run", "X-1", "jp4", "je4");
        }
    }

    /** One run with every kind of row: a table match with an alignment, a proposal with a mapping, two jobs with decisions. */
    private static void seed(Statement s, String run, String code, String placementJob, String extensionJob) throws SQLException {
        s.execute("INSERT INTO run_inheritance(inheritance_run_id, reference_build_id, status, configuration_json, started_at)"
                + " VALUES('" + run + "','b1','DONE','{}','2026-12-01')");
        s.execute("INSERT INTO run_document(inheritance_run_id, reference_build_id, document_code, status) VALUES('" + run + "','b1','" + code + "','DONE')");
        String doc = "(SELECT run_document_id FROM run_document WHERE inheritance_run_id='" + run + "')";
        s.execute("INSERT INTO run_table_match(inheritance_run_id, reference_build_id, run_document_id, target_table_id, match_method, decision, evidence_json)"
                + " VALUES('" + run + "','b1'," + doc + ",'T1','m','MATCH','{}')");
        String match = "(SELECT table_match_pk FROM run_table_match WHERE inheritance_run_id='" + run + "')";
        s.execute("INSERT INTO run_object_alignment(inheritance_run_id, reference_build_id, run_document_id, table_match_pk, target_object_id,"
                + " target_object_type, alignment_method, status, evidence_json) VALUES('" + run + "','b1'," + doc + "," + match + ",'o1','cell','a','OK','{}')");
        s.execute("INSERT INTO run_rule_proposal(inheritance_run_id, reference_build_id, run_document_id, table_match_pk, rule_id, placement_method,"
                + " decision, provenance_json, raw_proposal_json) VALUES('" + run + "','b1'," + doc + "," + match + ",'R1','p','HUMAN_REVIEW','{}','{}')");
        String proposal = "(SELECT proposal_pk FROM run_rule_proposal WHERE inheritance_run_id='" + run + "')";
        s.execute("INSERT INTO run_parameter_mapping(inheritance_run_id, reference_build_id, run_document_id, proposal_pk, group_position,"
                + " parameter_position, mapping_method, status) VALUES('" + run + "','b1'," + doc + "," + proposal + ",1,0,'m','OK')");
        s.execute("INSERT INTO run_source_document(inheritance_run_id, reference_build_id, parent_document_id, captured_at) VALUES('" + run + "','b1',1,'2026-12-01')");
        s.execute("INSERT INTO run_source_rule(inheritance_run_id, source_rule_instance_id, raw_rule_json) VALUES('" + run + "','s1','{}')");
        s.execute("INSERT INTO run_source_control(inheritance_run_id, kb_table, kb_row, kb_cell, control_html, captured_at) VALUES('" + run + "',1,2,3,'<select></select>','2026-12-01')");
        s.execute("INSERT INTO run_foreign_reference(inheritance_run_id, kb_landlord_uri, kb_object_id, roles, status, resolved_at)"
                + " VALUES('" + run + "','http://x/taakc/other','o1','Answer','RESOLVED','2026-12-01')");
        for (String job : new String[] {placementJob, extensionJob}) {
            boolean extension = job.equals(extensionJob);
            s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind, base_job_id) VALUES('" + job + "','DONE','2026-12-01','"
                    + (extension ? "EXTENSION" : "PLACEMENT") + "'," + (extension ? "'" + placementJob + "'" : "NULL") + ")");
            s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status) VALUES('" + job + "','" + code + "',1,'" + run + "','DONE')");
            s.execute("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status) VALUES('" + job + "','" + code + "',1,'c1','DONE')");
            s.execute("INSERT INTO judgement_decision(job_id, document_code, attempt, item_id, usable, decision_json) VALUES('" + job + "','" + code + "',1,'i1',1,'{}')");
            s.execute("INSERT INTO judgement_item_source(job_id, document_code, attempt, item_id, source_rule_instance_id) VALUES('" + job + "','" + code + "',1,'i1','s1')");
            s.execute("INSERT INTO judgement_job_request(job_id, system_prompt, user_message_prefix, schema_name, schema_json, params_json, captured_at) VALUES('" + job + "','s','u','n','{}','{}','2026-12-01')");
            s.execute("INSERT INTO judgement_attempt(job_id, document_code, attempt, chunk_name, try_no, started_at, outcome) VALUES('" + job + "','" + code + "',1,'c1',1,'2026-12-01','OK')");
        }
    }

    private int count(String sql) throws SQLException {
        try (Connection c = database.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    private int foreignKeyErrors() throws SQLException {
        try (Connection c = database.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA foreign_key_check")) {
            int n = 0;
            while (r.next()) n++;
            return n;
        }
    }

    @Test
    void aPurgeWaitsForAnotherWriterInsteadOfFailingOnAStaleSnapshot() throws Exception {
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> {
            try (Connection c = database.connect(); Statement s = c.createStatement()) {
                s.execute("BEGIN IMMEDIATE");
                s.execute("INSERT INTO run_inheritance(inheritance_run_id, reference_build_id, status, configuration_json, started_at)"
                        + " VALUES('other-writer','b1','DONE','{}','2026-12-01')");
                locked.countDown();
                Thread.sleep(700);
                s.execute("COMMIT");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        writer.start();
        locked.await();

        RunPurger.Result result = RunPurger.purge(database, null, "studio-t1-X-1-", false, false);
        writer.join();

        assertEquals(2, result.runs());
        assertEquals(1, count("SELECT COUNT(*) FROM run_inheritance WHERE inheritance_run_id = 'other-writer'"));
    }

    @Test
    void aRunIsRemovedWithItsJobsDecisionsAndStoredRulesAndNothingElse() throws Exception {
        RunPurger.Result result = RunPurger.purge(database, "studio-t1-X-1-20261201", null, false, false);

        assertEquals(1, result.runs());
        assertEquals(2, result.jobs());
        assertEquals(1, result.proposals());
        assertEquals(2, result.decisions());
        assertEquals(0, count("SELECT COUNT(*) FROM run_inheritance WHERE inheritance_run_id = 'studio-t1-X-1-20261201'"));
        assertEquals(0, count("SELECT COUNT(*) FROM judgement_job WHERE job_id IN ('jp1','je1')"));
        assertEquals(0, count("SELECT COUNT(*) FROM run_source_rule WHERE inheritance_run_id = 'studio-t1-X-1-20261201'"));
        assertEquals(0, count("SELECT COUNT(*) FROM run_source_control WHERE inheritance_run_id = 'studio-t1-X-1-20261201'"));
        assertEquals(3, count("SELECT COUNT(*) FROM run_inheritance"), "the other runs stay");
        assertEquals(3, count("SELECT COUNT(*) FROM run_source_control"), "the controls of the other runs stay");
        assertEquals(0, count("SELECT COUNT(*) FROM run_foreign_reference WHERE inheritance_run_id = 'studio-t1-X-1-20261201'"));
        assertEquals(3, count("SELECT COUNT(*) FROM run_foreign_reference"), "the resolved references of the other runs stay");
        assertEquals(6, count("SELECT COUNT(*) FROM judgement_job"));
        assertEquals(6, count("SELECT COUNT(*) FROM judgement_decision"));
        assertEquals(6, count("SELECT COUNT(*) FROM judgement_attempt"));
        assertEquals(6, count("SELECT COUNT(*) FROM judgement_job_request"));
        assertEquals(3, count("SELECT COUNT(*) FROM run_object_alignment"));
        assertEquals(0, foreignKeyErrors());
    }

    @Test
    void aPrefixTakesEveryRunOfThatDocumentButNotAnotherDocumentWithTheSameStart() throws Exception {
        RunPurger.Result result = RunPurger.purge(database, null, "studio-t1-X-1-", false, true);

        assertEquals(2, result.runs());
        assertEquals(2, count("SELECT COUNT(*) FROM run_inheritance"), "X-10 and the command line run stay");
        assertEquals(1, count("SELECT COUNT(*) FROM run_inheritance WHERE inheritance_run_id = 'studio-t1-X-10-20261203'"));
        assertEquals(0, foreignKeyErrors());
    }

    @Test
    void aWholeFamilyOfStudioRunsGoesAndOtherRunsStay() throws Exception {
        RunPurger.purge(database, null, "studio-", false, false);

        assertEquals(1, count("SELECT COUNT(*) FROM run_inheritance"));
        assertEquals(1, count("SELECT COUNT(*) FROM run_inheritance WHERE inheritance_run_id = 'cli-run'"));
        assertEquals(2, count("SELECT COUNT(*) FROM judgement_job"));
        assertEquals(0, foreignKeyErrors());
    }

    @Test
    void aDryRunCountsAndChangesNothing() throws Exception {
        RunPurger.Result result = RunPurger.purge(database, null, "studio-", true, true);

        assertTrue(result.dryRun());
        assertEquals(3, result.runs());
        assertEquals(4, count("SELECT COUNT(*) FROM run_inheritance"));
        assertEquals(8, count("SELECT COUNT(*) FROM judgement_job"));
    }

    @Test
    void blankAmbiguousOrUnknownSelectionsAreHandled() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> RunPurger.purge(database, " ", null, false, false));
        assertThrows(IllegalArgumentException.class, () -> RunPurger.purge(database, null, "", false, false));
        assertThrows(IllegalArgumentException.class, () -> RunPurger.purge(database, null, null, false, false));
        assertThrows(IllegalArgumentException.class, () -> RunPurger.purge(database, "a", "b", false, false));
        assertEquals(0, RunPurger.purge(database, "no-such-run", null, false, false).runs());
        assertEquals(4, count("SELECT COUNT(*) FROM run_inheritance"));
    }
}
