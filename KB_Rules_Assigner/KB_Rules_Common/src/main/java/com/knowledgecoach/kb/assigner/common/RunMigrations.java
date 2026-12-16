package com.knowledgecoach.kb.assigner.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: numbered, append-only migrations of the run database; applied SQL is checksummed, so never edit it.
 * Place: used by RunDatabase. V1 run, V2 judgement, V3 indexes, V4 pass, V5 rules, V6 calls, V7 controls, V8 refs.
 * Contract: no table may reference a ref_* table, because SQLite cannot enforce a foreign key across files.
 * Verification: RunDatabaseTest.
 */
final class RunMigrations {

    private RunMigrations() {}

    record Migration(int version, String description, List<String> statements) {
        String checksum() {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update((version + "\n" + description + "\n").getBytes(StandardCharsets.UTF_8));
                for (String statement : statements) {
                    digest.update(statement.strip().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '\n');
                }
                StringBuilder hex = new StringBuilder(64);
                for (byte b : digest.digest()) hex.append(String.format("%02x", b));
                return hex.toString();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static List<Migration> all() {
        return List.of(runTables(), judgementTables(), indexes(), judgementPass(), sourceRules(), llmCalls(), sourceControls(), foreignReferences());
    }

    static int latestVersion() {
        return all().get(all().size() - 1).version();
    }

    static Set<String> expectedTables() {
        return new LinkedHashSet<>(List.of(
                "assigner_schema_version",
                "run_inheritance", "run_kb_reference", "run_document", "run_table_match", "run_object_alignment",
                "run_rule_proposal", "run_parameter_mapping", "run_gate_result", "run_control_proposal",
                "run_evaluation_metric", "run_evaluation_example",
                "judgement_job", "judgement_document", "judgement_chunk", "judgement_decision", "judgement_item_source",
                "judgement_job_request", "judgement_attempt",
                "run_source_document", "run_source_rule", "run_source_control", "run_foreign_reference"));
    }

    /** Index name to table name for the indexes the migrations create, read from their CREATE INDEX statements. */
    static Map<String, String> expectedIndexes() {
        Map<String, String> indexes = new LinkedHashMap<>();
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("CREATE (?:UNIQUE )?INDEX (\\w+) ON (\\w+)");
        for (Migration migration : all()) {
            for (String statement : migration.statements()) {
                java.util.regex.Matcher matcher = pattern.matcher(statement);
                if (matcher.find()) indexes.put(matcher.group(1), matcher.group(2));
            }
        }
        return indexes;
    }

    /**
     * The tables of the Studio's run_* schema without the foreign keys to ref_* tables. The columns that held a KB
     * integer key keep it and get a nullable column for a stable key (form code, canonical id, rule instance id, bundle
     * key); the stages fill it, the database does not enforce it. Canonical and rule instance ids belong to one KB
     * document: run_document.parent_* and run_table_match.source_title/source_form_code say which.
     */
    private static Migration runTables() {
        List<String> sql = new ArrayList<>();
        sql.add("""
                CREATE TABLE run_inheritance (
                    inheritance_run_id TEXT PRIMARY KEY,
                    reference_build_id TEXT NOT NULL,
                    external_package_id TEXT,
                    external_pipeline_run_id TEXT,
                    target_root_path TEXT,
                    status TEXT NOT NULL,
                    configuration_json TEXT NOT NULL,
                    started_at TEXT NOT NULL,
                    completed_at TEXT,
                    documents_total INTEGER,
                    documents_completed INTEGER,
                    error_type TEXT,
                    error_message TEXT,
                    UNIQUE (inheritance_run_id, reference_build_id)
                )""");
        sql.add("""
                CREATE TABLE run_kb_reference (
                    inheritance_run_id TEXT PRIMARY KEY,
                    reference_build_id TEXT NOT NULL,
                    kb_database_path TEXT NOT NULL,
                    kb_schema_version INTEGER NOT NULL,
                    kb_build_status TEXT NOT NULL,
                    kb_source_manifest_sha256 TEXT NOT NULL CHECK (length(kb_source_manifest_sha256) = 64),
                    recorded_at TEXT NOT NULL,
                    FOREIGN KEY (inheritance_run_id, reference_build_id)
                        REFERENCES run_inheritance(inheritance_run_id, reference_build_id) ON DELETE CASCADE
                )""");
        sql.add("""
                CREATE TABLE run_document (
                    run_document_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
                    parent_document_id INTEGER,
                    parent_source_title TEXT,
                    parent_form_code TEXT,
                    source_path TEXT,
                    landlord_uri TEXT,
                    form_uri TEXT,
                    status TEXT NOT NULL,
                    raw_target_json TEXT,
                    error_type TEXT,
                    error_message TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id)
                        REFERENCES run_inheritance(inheritance_run_id, reference_build_id) ON DELETE CASCADE,
                    UNIQUE (inheritance_run_id, document_code),
                    UNIQUE (inheritance_run_id, reference_build_id, run_document_id)
                )""");
        sql.add("""
                CREATE TABLE run_table_match (
                    table_match_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    target_table_id TEXT NOT NULL,
                    target_table_ordinal INTEGER,
                    candidate_shape_id TEXT,
                    source_document_id INTEGER,
                    source_title TEXT,
                    source_form_code TEXT,
                    source_table_object_pk INTEGER,
                    source_table_canonical_id TEXT,
                    match_method TEXT NOT NULL,
                    best_score REAL,
                    second_best_score REAL,
                    score_margin REAL,
                    decision TEXT NOT NULL,
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    UNIQUE (inheritance_run_id, run_document_id, target_table_id, match_method),
                    UNIQUE (inheritance_run_id, reference_build_id, table_match_pk)
                )""");
        sql.add("""
                CREATE TABLE run_object_alignment (
                    alignment_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    table_match_pk INTEGER,
                    target_object_id TEXT NOT NULL,
                    target_object_type TEXT NOT NULL,
                    source_object_pk INTEGER,
                    source_canonical_id TEXT,
                    source_anchor_id TEXT,
                    alignment_method TEXT NOT NULL,
                    alignment_score REAL,
                    status TEXT NOT NULL,
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, table_match_pk)
                        REFERENCES run_table_match(inheritance_run_id, reference_build_id, table_match_pk),
                    UNIQUE (inheritance_run_id, run_document_id, target_object_id, alignment_method),
                    UNIQUE (inheritance_run_id, reference_build_id, alignment_pk)
                )""");
        sql.add("""
                CREATE TABLE run_rule_proposal (
                    proposal_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    table_match_pk INTEGER,
                    rule_id TEXT NOT NULL,
                    placement_method TEXT NOT NULL,
                    eligibility_class TEXT,
                    decision TEXT NOT NULL,
                    confidence REAL,
                    target_object_id TEXT,
                    source_rule_instance_pk INTEGER,
                    source_rule_instance_id TEXT,
                    bundle_key TEXT,
                    complete_parameter_mapping INTEGER NOT NULL DEFAULT 0,
                    rationale TEXT,
                    provenance_json TEXT NOT NULL,
                    raw_proposal_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, table_match_pk)
                        REFERENCES run_table_match(inheritance_run_id, reference_build_id, table_match_pk),
                    UNIQUE (inheritance_run_id, reference_build_id, proposal_pk)
                )""");
        sql.add("""
                CREATE TABLE run_parameter_mapping (
                    mapping_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    proposal_pk INTEGER NOT NULL,
                    group_position INTEGER NOT NULL,
                    parameter_position INTEGER NOT NULL,
                    parameter_role TEXT,
                    source_parameter_pk INTEGER,
                    source_object_pk INTEGER,
                    source_canonical_id TEXT,
                    target_object_id TEXT,
                    target_landlord_uri TEXT,
                    target_value_json TEXT,
                    mapping_method TEXT NOT NULL,
                    mapping_score REAL,
                    status TEXT NOT NULL,
                    failure_reason TEXT,
                    evidence_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, proposal_pk)
                        REFERENCES run_rule_proposal(inheritance_run_id, reference_build_id, proposal_pk)
                        ON DELETE CASCADE,
                    UNIQUE (inheritance_run_id, proposal_pk, group_position, parameter_position)
                )""");
        sql.add("""
                CREATE TABLE run_gate_result (
                    gate_result_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    table_match_pk INTEGER,
                    proposal_pk INTEGER,
                    gate_name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    severity TEXT NOT NULL,
                    detail_text TEXT,
                    evidence_json TEXT,
                    evaluated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, table_match_pk)
                        REFERENCES run_table_match(inheritance_run_id, reference_build_id, table_match_pk),
                    FOREIGN KEY (inheritance_run_id, reference_build_id, proposal_pk)
                        REFERENCES run_rule_proposal(inheritance_run_id, reference_build_id, proposal_pk)
                        ON DELETE CASCADE
                )""");
        sql.add("""
                CREATE TABLE run_control_proposal (
                    control_proposal_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    run_document_id INTEGER NOT NULL,
                    proposal_pk INTEGER,
                    target_object_id TEXT NOT NULL,
                    proposed_control_type TEXT NOT NULL,
                    option_values_json TEXT,
                    compatibility_status TEXT NOT NULL,
                    decision TEXT NOT NULL,
                    rationale TEXT,
                    raw_control_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, proposal_pk)
                        REFERENCES run_rule_proposal(inheritance_run_id, reference_build_id, proposal_pk)
                )""");
        sql.add("""
                CREATE TABLE run_evaluation_metric (
                    evaluation_metric_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    evaluation_key TEXT NOT NULL,
                    scope_type TEXT NOT NULL,
                    scope_value TEXT,
                    metric_name TEXT NOT NULL,
                    numerator REAL,
                    denominator REAL,
                    metric_value REAL,
                    detail_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id)
                        REFERENCES run_inheritance(inheritance_run_id, reference_build_id) ON DELETE CASCADE,
                    UNIQUE (inheritance_run_id, evaluation_key, scope_type, scope_value, metric_name)
                )""");
        sql.add("""
                CREATE TABLE run_evaluation_example (
                    evaluation_example_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    evaluation_key TEXT NOT NULL,
                    run_document_id INTEGER,
                    rule_id TEXT,
                    granularity TEXT NOT NULL,
                    expected_json TEXT,
                    actual_json TEXT,
                    outcome TEXT NOT NULL,
                    explanation TEXT,
                    evidence_path TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (inheritance_run_id, reference_build_id)
                        REFERENCES run_inheritance(inheritance_run_id, reference_build_id) ON DELETE CASCADE,
                    FOREIGN KEY (inheritance_run_id, reference_build_id, run_document_id)
                        REFERENCES run_document(inheritance_run_id, reference_build_id, run_document_id)
                        ON DELETE CASCADE
                )""");
        return new Migration(1, "run tables without foreign keys into the KB database", sql);
    }

    /** The Studio's Final Judgement store, now linked by foreign keys to each other and to the run. */
    private static Migration judgementTables() {
        List<String> sql = new ArrayList<>();
        sql.add("""
                CREATE TABLE judgement_job (
                    job_id TEXT PRIMARY KEY,
                    package_name TEXT,
                    status TEXT NOT NULL,
                    prompt_version TEXT,
                    prompt_hash TEXT,
                    model TEXT,
                    effort TEXT,
                    created_at TEXT NOT NULL,
                    finished_at TEXT
                )""");
        sql.add("""
                CREATE TABLE judgement_document (
                    job_id TEXT NOT NULL REFERENCES judgement_job(job_id) ON DELETE CASCADE,
                    document_code TEXT NOT NULL,
                    attempt INTEGER NOT NULL,
                    run_id TEXT REFERENCES run_inheritance(inheritance_run_id),
                    parent_document_id INTEGER,
                    source_mode TEXT,
                    status TEXT NOT NULL,
                    items INTEGER DEFAULT 0,
                    chunks_total INTEGER DEFAULT 0,
                    chunks_done INTEGER DEFAULT 0,
                    message TEXT,
                    started_at TEXT,
                    finished_at TEXT,
                    PRIMARY KEY (job_id, document_code, attempt)
                )""");
        sql.add("""
                CREATE TABLE judgement_chunk (
                    job_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
                    attempt INTEGER NOT NULL,
                    chunk_name TEXT NOT NULL,
                    packet_hash TEXT,
                    items INTEGER,
                    status TEXT NOT NULL,
                    tries INTEGER DEFAULT 0,
                    finish_reason TEXT,
                    prompt_tokens INTEGER,
                    completion_tokens INTEGER,
                    reasoning_tokens INTEGER,
                    latency_ms INTEGER,
                    http_status INTEGER,
                    request_id TEXT,
                    error TEXT,
                    packet_json TEXT,
                    response_json TEXT,
                    finished_at TEXT,
                    PRIMARY KEY (job_id, document_code, attempt, chunk_name),
                    FOREIGN KEY (job_id, document_code, attempt)
                        REFERENCES judgement_document(job_id, document_code, attempt) ON DELETE CASCADE
                )""");
        sql.add("""
                CREATE TABLE judgement_decision (
                    job_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
                    attempt INTEGER NOT NULL,
                    chunk_name TEXT,
                    item_id TEXT NOT NULL,
                    rule_id TEXT,
                    rule_name TEXT,
                    verdict TEXT,
                    strength TEXT,
                    confidence TEXT,
                    usable INTEGER NOT NULL,
                    flags_json TEXT,
                    decision_json TEXT NOT NULL,
                    PRIMARY KEY (job_id, document_code, attempt, item_id),
                    FOREIGN KEY (job_id, document_code, attempt)
                        REFERENCES judgement_document(job_id, document_code, attempt) ON DELETE CASCADE
                )""");
        sql.add("""
                CREATE TABLE judgement_item_source (
                    job_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
                    attempt INTEGER NOT NULL,
                    item_id TEXT NOT NULL,
                    source_rule_instance_id TEXT NOT NULL,
                    PRIMARY KEY (job_id, document_code, attempt, item_id),
                    FOREIGN KEY (job_id, document_code, attempt)
                        REFERENCES judgement_document(job_id, document_code, attempt) ON DELETE CASCADE
                )""");
        return new Migration(2, "Final Judgement job, document, chunk, decision and item source tables", sql);
    }

    /** Which LLM pass a job belongs to; an extension job names the placement job whose decisions it extends. */
    private static Migration judgementPass() {
        return new Migration(4, "judgement job pass kind and base job", List.of(
                "ALTER TABLE judgement_job ADD COLUMN pass_kind TEXT NOT NULL DEFAULT 'PLACEMENT'",
                "ALTER TABLE judgement_job ADD COLUMN base_job_id TEXT REFERENCES judgement_job(job_id)"
        ));
    }
/** A copy of the KB source rules a run used, so its CMS export does not need that KB database again. */
    private static Migration sourceRules() {
        return new Migration(5, "stored KB source rules of a run", List.of(
                """
                CREATE TABLE run_source_document (
                    inheritance_run_id TEXT PRIMARY KEY,
                    reference_build_id TEXT NOT NULL,
                    parent_document_id INTEGER NOT NULL,
                    landlord_uri TEXT,
                    captured_at TEXT NOT NULL
                )""",
                """
                CREATE TABLE run_source_rule (
                    inheritance_run_id TEXT NOT NULL REFERENCES run_source_document(inheritance_run_id) ON DELETE CASCADE,
                    source_rule_instance_id TEXT NOT NULL,
                    raw_rule_json TEXT NOT NULL,
                    PRIMARY KEY (inheritance_run_id, source_rule_instance_id)
                )"""));
    }

    /** What was sent to the model: the job's fixed request parts, and one row per call attempt with its raw answer. */
    private static Migration llmCalls() {
        return new Migration(6, "LLM request parts per job and one row per call attempt", List.of(
                """
                CREATE TABLE judgement_job_request (
                    job_id TEXT PRIMARY KEY REFERENCES judgement_job(job_id) ON DELETE CASCADE,
                    system_prompt TEXT NOT NULL,
                    user_message_prefix TEXT NOT NULL,
                    schema_name TEXT NOT NULL,
                    schema_json TEXT NOT NULL,
                    params_json TEXT NOT NULL,
                    captured_at TEXT NOT NULL
                )""",
                """
                CREATE TABLE judgement_attempt (
                    job_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
                    attempt INTEGER NOT NULL,
                    chunk_name TEXT NOT NULL,
                    try_no INTEGER NOT NULL,
                    started_at TEXT NOT NULL,
                    latency_ms INTEGER,
                    http_status INTEGER,
                    request_id TEXT,
                    finish_reason TEXT,
                    prompt_tokens INTEGER,
                    completion_tokens INTEGER,
                    reasoning_tokens INTEGER,
                    outcome TEXT NOT NULL,
                    error TEXT,
                    validation_errors_json TEXT,
                    response_json TEXT,
                    PRIMARY KEY (job_id, document_code, attempt, chunk_name, try_no),
                    FOREIGN KEY (job_id, document_code, attempt)
                        REFERENCES judgement_document(job_id, document_code, attempt) ON DELETE CASCADE
                )"""));
    }

    /** A copy of the KB drop-down controls a run's markup copies (HTML with an id placeholder), so an export needs no KB. */
    private static Migration sourceControls() {
        return new Migration(7, "stored KB drop-down controls of a run", List.of(
                """
                CREATE TABLE run_source_control (
                    inheritance_run_id TEXT NOT NULL,
                    kb_table INTEGER NOT NULL,
                    kb_row INTEGER NOT NULL,
                    kb_cell INTEGER NOT NULL,
                    control_html TEXT NOT NULL,
                    captured_at TEXT NOT NULL,
                    PRIMARY KEY (inheritance_run_id, kb_table, kb_row, kb_cell)
                )"""));
    }

    /** Where each reference into another KB form was resolved in the title's new edition of that form (B3). */
    private static Migration foreignReferences() {
        return new Migration(8, "resolution of references into other forms", List.of(
                """
                CREATE TABLE run_foreign_reference (
                    inheritance_run_id TEXT NOT NULL,
                    kb_landlord_uri TEXT NOT NULL,
                    kb_object_id TEXT NOT NULL,
                    kb_document_id INTEGER,
                    kb_form_code TEXT,
                    object_type TEXT,
                    kb_table INTEGER,
                    kb_row INTEGER,
                    kb_cell INTEGER,
                    roles TEXT NOT NULL,
                    sibling_code TEXT,
                    sibling_object_id TEXT,
                    sibling_table INTEGER,
                    sibling_row INTEGER,
                    sibling_cell INTEGER,
                    score REAL,
                    status TEXT NOT NULL,
                    detail TEXT,
                    resolved_at TEXT NOT NULL,
                    PRIMARY KEY (inheritance_run_id, kb_landlord_uri, kb_object_id)
                )"""));
    }

    
    private static Migration indexes() {
        return new Migration(3, "query indexes", List.of(
                "CREATE INDEX ix_run_document_status ON run_document(inheritance_run_id, status)",
                "CREATE INDEX ix_run_table_match_target ON run_table_match(inheritance_run_id, run_document_id, target_table_id)",
                "CREATE INDEX ix_run_alignment_target ON run_object_alignment(inheritance_run_id, run_document_id, target_object_id)",
                "CREATE INDEX ix_run_proposal_rule ON run_rule_proposal(inheritance_run_id, rule_id, decision)",
                "CREATE INDEX ix_run_gate_status ON run_gate_result(inheritance_run_id, gate_name, status)",
                "CREATE INDEX ix_run_eval_metric ON run_evaluation_metric(inheritance_run_id, evaluation_key, metric_name)",
                "CREATE INDEX ix_judgement_decision_rule ON judgement_decision(job_id, document_code, rule_id)"
        ));
    }
}
