package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;

/** A finished placement job of run r1 (document X-1, KB parent 5, build b1) with one assigned, sourced item. */
final class ConsolidationFixture {

    private ConsolidationFixture() {}

    static Path runDb(Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase database = RunDatabase.open(file);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
            s.executeUpdate("INSERT INTO judgement_job(job_id,package_name,status,created_at,pass_kind) VALUES ('fj-1','p','DONE','2026-01-01T10:00','PLACEMENT')");
            s.executeUpdate("INSERT INTO judgement_document(job_id,document_code,attempt,run_id,parent_document_id,status) VALUES ('fj-1','X-1',1,'r1',5,'DONE')");
            try (PreparedStatement p = c.prepareStatement("INSERT INTO judgement_decision(job_id,document_code,attempt,chunk_name,item_id,rule_id,rule_name,"
                    + "verdict,confidence,usable,flags_json,decision_json) VALUES ('fj-1','X-1',1,'c1','X-1-001','R1','Rule',"
                    + "'ASSIGN','HIGH',1,'[]',?)")) {
                p.setString(1, "{\"itemId\":\"X-1-001\",\"ruleId\":\"R1\",\"ruleName\":\"Rule\",\"verdict\":\"ASSIGN\",\"confidence\":\"HIGH\","
                        + "\"rationale\":\"why\",\"placements\":[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":1}]}");
                p.executeUpdate();
            }
            s.executeUpdate("INSERT INTO judgement_item_source(job_id,document_code,attempt,item_id,source_rule_instance_id) VALUES ('fj-1','X-1',1,'X-1-001','S1')");
        }
        return file;
    }
}
