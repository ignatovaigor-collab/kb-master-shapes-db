package com.knowledgecoach.kb.shapes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Numbered, append-only migrations for the reference database. Applied SQL text is checksummed: never edit it. */
final class InheritanceMigrations {

    private InheritanceMigrations() {}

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
        return List.of(coreReferenceGraph(), templatesAndRouting(), runtimeAndEvaluation(), indexes(),
                commentsMetadataAndDocumentReferences(), scopedEligibilityAndCatalogReconciliation(),
                explicitDocumentLineage(), recipeLevelEligibility(), completeTransferBundles(),
                controlledPublication(), externalLineageAndAlignmentSafety());
    }

    static int latestVersion() {
        return all().get(all().size() - 1).version();
    }

    static Set<String> expectedTables() {
        return new LinkedHashSet<>(List.of(
                "schema_version",
                "ref_build", "ref_source_artifact", "ref_document", "ref_document_alias",
                "ref_document_object", "ref_object_attribute", "ref_input_control",
                "ref_input_option", "ref_object_relationship", "ref_form_association",
                "ref_rule_catalog_snapshot", "ref_rule_instance", "ref_rule_parameter_group",
                "ref_rule_parameter", "ref_family_route", "ref_shared_membership",
                "ref_metadata_entry", "ref_comment", "ref_comment_anchor",
                "ref_table_shape", "ref_table_shape_source", "ref_table_shape_rule",
                "ref_cell_anchor", "ref_cell_anchor_rule", "ref_rule_invariance",
                "ref_rule_transfer_eligibility", "ref_rule_scope_eligibility",
                "ref_rule_catalog_reconciliation", "ref_build_validation",
                "ref_document_lineage_edge",
                "ref_rule_recipe", "ref_rule_recipe_scope_eligibility",
                "ref_rule_transfer_bundle", "ref_rule_transfer_bundle_component",
                "ref_rule_transfer_bundle_scope_eligibility",
                "ref_build_review_signoff", "ref_build_publication_event",
                "ref_external_lineage_edge",
                "run_inheritance", "run_document", "run_table_match", "run_object_alignment",
                "run_rule_proposal", "run_parameter_mapping", "run_gate_result",
                "run_control_proposal", "run_evaluation_metric", "run_evaluation_example"));
    }

    private static Migration coreReferenceGraph() {
        List<String> sql = new ArrayList<>();
        sql.add("""
                CREATE TABLE ref_build (
                    build_id TEXT PRIMARY KEY,
                    created_at TEXT NOT NULL,
                    source_description TEXT,
                    extractor_version TEXT NOT NULL,
                    status TEXT NOT NULL CHECK (status IN
                        ('STAGING','VALIDATING','PUBLISHED','FAILED','SUPERSEDED')),
                    active_flag INTEGER NOT NULL DEFAULT 0 CHECK (active_flag IN (0,1)),
                    artifact_root TEXT NOT NULL,
                    source_manifest_sha256 TEXT NOT NULL CHECK (length(source_manifest_sha256) = 64),
                    enrichment_manifest_sha256 TEXT,
                    completeness_manifest_sha256 TEXT,
                    published_at TEXT,
                    created_by TEXT,
                    notes TEXT
                )""");
        sql.add("""
                CREATE TABLE ref_source_artifact (
                    artifact_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    source_title TEXT NOT NULL,
                    artifact_type TEXT NOT NULL,
                    document_code TEXT,
                    source_path TEXT NOT NULL,
                    snapshot_path TEXT,
                    sha256 TEXT NOT NULL CHECK (length(sha256) = 64),
                    size_bytes INTEGER NOT NULL CHECK (size_bytes >= 0),
                    modified_at TEXT,
                    raw_metadata_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, source_path),
                    UNIQUE (build_id, artifact_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_document (
                    document_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    source_title TEXT NOT NULL,
                    family TEXT NOT NULL,
                    form_code TEXT NOT NULL,
                    landlord_uri TEXT,
                    form_uri TEXT,
                    source_path TEXT NOT NULL,
                    source_hash TEXT NOT NULL CHECK (length(source_hash) = 64),
                    extraction_mode TEXT NOT NULL,
                    object_count INTEGER,
                    control_count INTEGER,
                    rule_count INTEGER,
                    raw_document_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, source_title, form_code),
                    UNIQUE (build_id, landlord_uri),
                    UNIQUE (build_id, form_uri),
                    UNIQUE (build_id, document_id)
                )""");
        sql.add("""
                CREATE TABLE ref_document_alias (
                    alias_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    alias_type TEXT NOT NULL,
                    alias_value TEXT NOT NULL,
                    source TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    UNIQUE (build_id, alias_type, alias_value)
                )""");
        sql.add("""
                CREATE TABLE ref_document_object (
                    object_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    original_cms_id TEXT,
                    canonical_id TEXT NOT NULL,
                    parent_object_pk INTEGER,
                    object_type TEXT NOT NULL,
                    source_layer TEXT NOT NULL,
                    sequence_index INTEGER NOT NULL,
                    table_ordinal INTEGER,
                    row_ordinal INTEGER,
                    cell_ordinal INTEGER,
                    row_span INTEGER,
                    column_span INTEGER,
                    displayed_text TEXT,
                    normalized_text TEXT,
                    raw_object_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, parent_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk) DEFERRABLE INITIALLY DEFERRED,
                    UNIQUE (build_id, document_id, canonical_id),
                    UNIQUE (build_id, object_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_object_attribute (
                    attribute_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    object_pk INTEGER NOT NULL,
                    attribute_name TEXT NOT NULL,
                    attribute_value TEXT,
                    source_layer TEXT NOT NULL,
                    sequence_index INTEGER NOT NULL DEFAULT 0,
                    raw_attribute_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, object_pk)
                        REFERENCES ref_document_object(build_id, object_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, object_pk, source_layer, attribute_name, sequence_index)
                )""");
        sql.add("""
                CREATE TABLE ref_input_control (
                    control_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    object_pk INTEGER NOT NULL,
                    original_control_id TEXT,
                    control_type TEXT NOT NULL,
                    accepts_input INTEGER,
                    input_name TEXT,
                    input_value_json TEXT,
                    friendly_id TEXT,
                    option_signature TEXT,
                    raw_control_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, object_pk)
                        REFERENCES ref_document_object(build_id, object_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, control_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_input_option (
                    option_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    control_pk INTEGER NOT NULL,
                    option_position INTEGER NOT NULL,
                    option_text TEXT,
                    option_value TEXT,
                    raw_option_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, control_pk)
                        REFERENCES ref_input_control(build_id, control_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, control_pk, option_position)
                )""");
        sql.add("""
                CREATE TABLE ref_object_relationship (
                    relationship_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    source_object_pk INTEGER,
                    target_object_pk INTEGER,
                    relationship_type TEXT NOT NULL,
                    target_landlord_uri TEXT,
                    target_original_object_id TEXT,
                    resolution_status TEXT NOT NULL,
                    resolution_reason TEXT,
                    sequence_index INTEGER NOT NULL DEFAULT 0,
                    raw_relationship_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, source_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    FOREIGN KEY (build_id, target_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_form_association (
                    association_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    source_document_id INTEGER NOT NULL,
                    target_document_id INTEGER,
                    association_type TEXT NOT NULL,
                    source_landlord_uri TEXT,
                    target_landlord_uri TEXT,
                    source_object_id TEXT,
                    target_object_id TEXT,
                    resolution_status TEXT NOT NULL,
                    evidence_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, source_document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, target_document_id)
                        REFERENCES ref_document(build_id, document_id)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_catalog_snapshot (
                    catalog_rule_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    category_id TEXT,
                    rule_name TEXT NOT NULL,
                    description_text TEXT,
                    detector_status TEXT,
                    raw_rule_catalog_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, rule_id),
                    UNIQUE (build_id, catalog_rule_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_instance (
                    rule_instance_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    rule_id TEXT NOT NULL,
                    category_id TEXT,
                    rule_name TEXT,
                    description_text TEXT,
                    source_rule_instance_id TEXT NOT NULL,
                    provenance TEXT NOT NULL,
                    source_confidence REAL,
                    source_comment_id TEXT,
                    source_word_comment_id TEXT,
                    raw_rule_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    UNIQUE (build_id, document_id, source_rule_instance_id),
                    UNIQUE (build_id, rule_instance_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_parameter_group (
                    group_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_instance_pk INTEGER NOT NULL,
                    group_position INTEGER NOT NULL,
                    group_name TEXT,
                    type_hint TEXT,
                    can_repeat INTEGER,
                    min_occurrences INTEGER,
                    raw_group_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, rule_instance_pk)
                        REFERENCES ref_rule_instance(build_id, rule_instance_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, rule_instance_pk, group_position),
                    UNIQUE (build_id, group_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_parameter (
                    parameter_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    group_pk INTEGER NOT NULL,
                    parameter_position INTEGER NOT NULL,
                    repetition_index INTEGER,
                    parameter_name TEXT,
                    type_hint TEXT,
                    parameter_type_json TEXT,
                    parameter_role TEXT,
                    can_be_null INTEGER,
                    accepts_input INTEGER,
                    input_type TEXT,
                    input_value_json TEXT,
                    referenced_landlord_uri TEXT,
                    referenced_original_object_id TEXT,
                    referenced_object_pk INTEGER,
                    resolution_status TEXT NOT NULL,
                    resolution_reason TEXT,
                    raw_parameter_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, group_pk)
                        REFERENCES ref_rule_parameter_group(build_id, group_pk) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, referenced_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    UNIQUE (build_id, group_pk, parameter_position),
                    UNIQUE (build_id, parameter_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_build_validation (
                    validation_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE CASCADE,
                    validation_name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    expected_count INTEGER,
                    actual_count INTEGER,
                    detail_text TEXT,
                    evidence_path TEXT,
                    evidence_sha256 TEXT,
                    validated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, validation_name)
                )""");
        return new Migration(1, "core reference build, document, object and rule graph", sql);
    }

    private static Migration templatesAndRouting() {
        List<String> sql = new ArrayList<>();
        sql.add("""
                CREATE TABLE ref_family_route (
                    route_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    source_title TEXT,
                    form_prefix TEXT NOT NULL,
                    form_code TEXT,
                    family TEXT NOT NULL,
                    route_type TEXT NOT NULL,
                    priority INTEGER NOT NULL DEFAULT 0,
                    evidence_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, source_title, form_prefix, form_code, route_type)
                )""");
        sql.add("""
                CREATE TABLE ref_shared_membership (
                    membership_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    collection_name TEXT NOT NULL,
                    source_title TEXT NOT NULL,
                    form_code TEXT NOT NULL,
                    document_id INTEGER NOT NULL,
                    membership_status TEXT NOT NULL,
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    UNIQUE (build_id, collection_name, source_title, document_id)
                )""");
        sql.add("""
                CREATE TABLE ref_table_shape (
                    shape_id TEXT NOT NULL,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    family TEXT NOT NULL,
                    source_title TEXT,
                    normalized_signature TEXT NOT NULL,
                    structural_signature TEXT NOT NULL,
                    header_signature TEXT,
                    control_signature TEXT,
                    hierarchy_signature TEXT,
                    occurrence_count INTEGER NOT NULL DEFAULT 0,
                    raw_shape_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (build_id, shape_id)
                ) WITHOUT ROWID""");
        sql.add("""
                CREATE TABLE ref_table_shape_source (
                    shape_source_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    shape_id TEXT NOT NULL,
                    document_id INTEGER NOT NULL,
                    table_object_pk INTEGER NOT NULL,
                    occurrence_position INTEGER,
                    source_score REAL,
                    raw_source_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, table_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    UNIQUE (build_id, shape_id, document_id, table_object_pk)
                )""");
        sql.add("""
                CREATE TABLE ref_table_shape_rule (
                    shape_rule_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    shape_id TEXT NOT NULL,
                    rule_id TEXT NOT NULL,
                    assignment_count INTEGER NOT NULL,
                    eligible_occurrence_count INTEGER NOT NULL,
                    assignment_rate REAL NOT NULL,
                    distinct_document_count INTEGER NOT NULL,
                    distinct_form_count INTEGER NOT NULL,
                    evidence_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id) ON DELETE CASCADE,
                    UNIQUE (build_id, shape_id, rule_id)
                )""");
        sql.add("""
                CREATE TABLE ref_cell_anchor (
                    anchor_id TEXT NOT NULL,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    shape_id TEXT NOT NULL,
                    row_role TEXT,
                    column_role TEXT,
                    table_row_ordinal INTEGER,
                    table_cell_ordinal INTEGER,
                    text_signature TEXT,
                    control_signature TEXT,
                    neighborhood_signature TEXT,
                    hierarchy_signature TEXT,
                    raw_anchor_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (build_id, anchor_id),
                    FOREIGN KEY (build_id, shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id) ON DELETE CASCADE
                ) WITHOUT ROWID""");
        sql.add("""
                CREATE TABLE ref_cell_anchor_rule (
                    anchor_rule_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    anchor_id TEXT NOT NULL,
                    rule_id TEXT NOT NULL,
                    parameter_role TEXT NOT NULL,
                    assignment_count INTEGER NOT NULL,
                    eligible_occurrence_count INTEGER NOT NULL,
                    assignment_rate REAL NOT NULL,
                    distinct_document_count INTEGER NOT NULL,
                    raw_evidence_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, anchor_id)
                        REFERENCES ref_cell_anchor(build_id, anchor_id) ON DELETE CASCADE,
                    UNIQUE (build_id, anchor_id, rule_id, parameter_role)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_invariance (
                    invariance_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    placement_method TEXT NOT NULL,
                    scope_type TEXT NOT NULL,
                    scope_value TEXT,
                    support_count INTEGER NOT NULL,
                    eligible_count INTEGER NOT NULL,
                    invariant_count INTEGER NOT NULL,
                    invariance_rate REAL,
                    distinct_document_count INTEGER NOT NULL,
                    distinct_form_count INTEGER NOT NULL,
                    distinct_title_count INTEGER NOT NULL,
                    mismatch_causes_json TEXT,
                    evaluated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, rule_id, placement_method, scope_type, scope_value)
                )""");
        sql.add("""
                CREATE TABLE ref_rule_transfer_eligibility (
                    eligibility_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    placement_method TEXT NOT NULL,
                    eligibility_class TEXT NOT NULL CHECK (eligibility_class IN
                        ('TRANSFER_ELIGIBLE','REVIEW_ONLY','INSUFFICIENT_EVIDENCE',
                         'NOT_STRUCTURALLY_TRANSFERABLE')),
                    confidence REAL,
                    minimum_support INTEGER,
                    rationale TEXT NOT NULL,
                    gate_evidence_json TEXT NOT NULL,
                    approved_by TEXT,
                    approved_at TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, rule_id, placement_method)
                )""");
        return new Migration(2, "family routing, shared membership, shapes, anchors and eligibility", sql);
    }

    private static Migration runtimeAndEvaluation() {
        List<String> sql = new ArrayList<>();
        sql.add("""
                CREATE TABLE run_inheritance (
                    inheritance_run_id TEXT PRIMARY KEY,
                    reference_build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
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
                CREATE TABLE run_document (
                    run_document_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inheritance_run_id TEXT NOT NULL,
                    reference_build_id TEXT NOT NULL,
                    document_code TEXT NOT NULL,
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
                    source_table_object_pk INTEGER,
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
                    FOREIGN KEY (reference_build_id, candidate_shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id),
                    FOREIGN KEY (reference_build_id, source_document_id)
                        REFERENCES ref_document(build_id, document_id),
                    FOREIGN KEY (reference_build_id, source_table_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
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
                    FOREIGN KEY (reference_build_id, source_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    FOREIGN KEY (reference_build_id, source_anchor_id)
                        REFERENCES ref_cell_anchor(build_id, anchor_id),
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
                    FOREIGN KEY (reference_build_id, source_rule_instance_pk)
                        REFERENCES ref_rule_instance(build_id, rule_instance_pk),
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
                    FOREIGN KEY (reference_build_id, source_parameter_pk)
                        REFERENCES ref_rule_parameter(build_id, parameter_pk),
                    FOREIGN KEY (reference_build_id, source_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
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
        return new Migration(3, "target inheritance runs, proposals, gates and evaluation", sql);
    }

    private static Migration indexes() {
        return new Migration(4, "query and integrity indexes", List.of(
                "CREATE UNIQUE INDEX ux_ref_build_one_active ON ref_build(active_flag) WHERE active_flag = 1",
                "CREATE INDEX ix_ref_source_artifact_build_type ON ref_source_artifact(build_id, artifact_type)",
                "CREATE INDEX ix_ref_document_build_form ON ref_document(build_id, form_code, source_title)",
                "CREATE INDEX ix_ref_document_landlord ON ref_document(build_id, landlord_uri)",
                "CREATE INDEX ix_ref_object_doc_type ON ref_document_object(build_id, document_id, object_type)",
                "CREATE INDEX ix_ref_object_cms ON ref_document_object(build_id, original_cms_id)",
                "CREATE INDEX ix_ref_attribute_name ON ref_object_attribute(build_id, attribute_name, attribute_value)",
                "CREATE INDEX ix_ref_control_type ON ref_input_control(build_id, control_type)",
                "CREATE INDEX ix_ref_relationship_target ON ref_object_relationship(build_id, target_landlord_uri, target_original_object_id)",
                "CREATE INDEX ix_ref_rule_instance_rule ON ref_rule_instance(build_id, rule_id, document_id)",
                "CREATE INDEX ix_ref_parameter_reference ON ref_rule_parameter(build_id, referenced_landlord_uri, referenced_original_object_id)",
                "CREATE INDEX ix_ref_route_lookup ON ref_family_route(build_id, source_title, form_prefix, form_code)",
                "CREATE INDEX ix_ref_shared_lookup ON ref_shared_membership(build_id, collection_name, form_code)",
                "CREATE INDEX ix_ref_shape_signature ON ref_table_shape(build_id, family, normalized_signature)",
                "CREATE INDEX ix_ref_shape_source_doc ON ref_table_shape_source(build_id, document_id)",
                "CREATE INDEX ix_ref_shape_rule_rule ON ref_table_shape_rule(build_id, rule_id)",
                "CREATE INDEX ix_ref_anchor_shape ON ref_cell_anchor(build_id, shape_id)",
                "CREATE INDEX ix_ref_anchor_rule_rule ON ref_cell_anchor_rule(build_id, rule_id)",
                "CREATE INDEX ix_ref_eligibility_rule ON ref_rule_transfer_eligibility(build_id, rule_id, eligibility_class)",
                "CREATE INDEX ix_run_document_status ON run_document(inheritance_run_id, status)",
                "CREATE INDEX ix_run_table_match_target ON run_table_match(inheritance_run_id, run_document_id, target_table_id)",
                "CREATE INDEX ix_run_alignment_target ON run_object_alignment(inheritance_run_id, run_document_id, target_object_id)",
                "CREATE INDEX ix_run_proposal_rule ON run_rule_proposal(inheritance_run_id, rule_id, decision)",
                "CREATE INDEX ix_run_gate_status ON run_gate_result(inheritance_run_id, gate_name, status)",
                "CREATE INDEX ix_run_eval_metric ON run_evaluation_metric(inheritance_run_id, evaluation_key, metric_name)"
        ));
    }

    private static Migration commentsMetadataAndDocumentReferences() {
        return new Migration(5, "comments, metadata entries and form-level parameter references", List.of(
                """
                CREATE TABLE ref_metadata_entry (
                    metadata_entry_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    metadata_key TEXT NOT NULL,
                    metadata_value TEXT,
                    source_artifact_pk INTEGER,
                    raw_entry_json TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, source_artifact_pk)
                        REFERENCES ref_source_artifact(build_id, artifact_pk),
                    UNIQUE (build_id, document_id, metadata_key)
                )""",
                """
                CREATE TABLE ref_comment (
                    comment_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    document_id INTEGER NOT NULL,
                    canonical_comment_id TEXT NOT NULL,
                    word_comment_id TEXT,
                    author TEXT,
                    functional_type TEXT,
                    comment_date TEXT,
                    comment_text TEXT,
                    matched_rule_id TEXT,
                    matched_rule_name TEXT,
                    match_confidence REAL,
                    match_strategy TEXT,
                    confidence_band TEXT,
                    raw_comment_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    UNIQUE (build_id, document_id, canonical_comment_id),
                    UNIQUE (build_id, comment_pk)
                )""",
                """
                CREATE TABLE ref_comment_anchor (
                    comment_anchor_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    comment_pk INTEGER NOT NULL,
                    anchor_position INTEGER NOT NULL,
                    anchor_type TEXT,
                    anchor_source TEXT,
                    container_object_pk INTEGER,
                    start_object_pk INTEGER,
                    end_object_pk INTEGER,
                    most_specific_object_pk INTEGER,
                    selected_text TEXT,
                    raw_anchor_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, comment_pk)
                        REFERENCES ref_comment(build_id, comment_pk) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, container_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    FOREIGN KEY (build_id, start_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    FOREIGN KEY (build_id, end_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    FOREIGN KEY (build_id, most_specific_object_pk)
                        REFERENCES ref_document_object(build_id, object_pk),
                    UNIQUE (build_id, comment_pk, anchor_position)
                )""",
                "ALTER TABLE ref_rule_parameter ADD COLUMN referenced_document_id INTEGER REFERENCES ref_document(document_id)",
                "ALTER TABLE ref_rule_parameter ADD COLUMN referenced_form_uri TEXT",
                "CREATE INDEX ix_ref_metadata_key ON ref_metadata_entry(build_id, metadata_key, metadata_value)",
                "CREATE INDEX ix_ref_comment_document ON ref_comment(build_id, document_id)",
                "CREATE INDEX ix_ref_comment_anchor_object ON ref_comment_anchor(build_id, most_specific_object_pk)",
                "CREATE INDEX ix_ref_parameter_document ON ref_rule_parameter(build_id, referenced_document_id)"
        ));
    }

    private static Migration scopedEligibilityAndCatalogReconciliation() {
        return new Migration(6, "scope-aware eligibility and catalog reconciliation", List.of(
                """
                CREATE TABLE ref_rule_scope_eligibility (
                    scope_eligibility_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    placement_method TEXT NOT NULL,
                    transfer_scope TEXT NOT NULL CHECK (transfer_scope IN
                        ('WITHIN_LINEAGE','WITHIN_TITLE','WITHIN_FAMILY','CROSS_TITLE')),
                    eligibility_class TEXT NOT NULL CHECK (eligibility_class IN
                        ('TRANSFER_ELIGIBLE','REVIEW_ONLY','INSUFFICIENT_EVIDENCE',
                         'NOT_STRUCTURALLY_TRANSFERABLE')),
                    confidence REAL,
                    support_count INTEGER NOT NULL DEFAULT 0,
                    precision_value REAL,
                    recall_value REAL,
                    f1_value REAL,
                    coverage_value REAL,
                    rationale TEXT NOT NULL,
                    gate_evidence_json TEXT NOT NULL,
                    approved_by TEXT,
                    approved_at TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, rule_id, placement_method, transfer_scope)
                )""",
                """
                CREATE TABLE ref_rule_catalog_reconciliation (
                    reconciliation_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    subject_rule_id TEXT NOT NULL,
                    catalog_rule_id TEXT,
                    issue_type TEXT NOT NULL CHECK (issue_type IN
                        ('HISTORICAL_NOT_IN_CATALOG','CATALOG_WITHOUT_HISTORY')),
                    decision TEXT NOT NULL CHECK (decision IN
                        ('CATALOG_ADDITION_CANDIDATE','NO_HISTORICAL_EVIDENCE',
                         'ALIAS_CONFIRMED','UNRESOLVED')),
                    confidence REAL,
                    recommended_action TEXT NOT NULL,
                    evidence_json TEXT NOT NULL,
                    reviewed_by TEXT,
                    reviewed_at TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, subject_rule_id, issue_type)
                )""",
                "CREATE INDEX ix_ref_scope_eligibility_rule ON ref_rule_scope_eligibility(build_id, rule_id, transfer_scope, eligibility_class)",
                "CREATE INDEX ix_ref_catalog_reconciliation_issue ON ref_rule_catalog_reconciliation(build_id, issue_type, decision)"
        ));
    }

    private static Migration explicitDocumentLineage() {
        return new Migration(7, "explicit version lineage evidence", List.of(
                """
                CREATE TABLE ref_document_lineage_edge (
                    lineage_edge_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    lineage_id TEXT NOT NULL,
                    parent_document_id INTEGER NOT NULL,
                    child_document_id INTEGER NOT NULL,
                    relationship_type TEXT NOT NULL CHECK (relationship_type IN
                        ('PRIOR_VERSION','PARENT_VERSION','ROLL_FORWARD')),
                    parent_version_label TEXT,
                    child_version_label TEXT,
                    evidence_source TEXT NOT NULL,
                    confidence REAL NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
                    resolution_status TEXT NOT NULL CHECK (resolution_status IN
                        ('CONFIRMED','PROVISIONAL','REJECTED')),
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, parent_document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, child_document_id)
                        REFERENCES ref_document(build_id, document_id) ON DELETE CASCADE,
                    CHECK (parent_document_id <> child_document_id),
                    UNIQUE (build_id, parent_document_id, child_document_id, relationship_type)
                )""",
                "CREATE INDEX ix_ref_lineage_id ON ref_document_lineage_edge(build_id, lineage_id, resolution_status)",
                "CREATE INDEX ix_ref_lineage_parent ON ref_document_lineage_edge(build_id, parent_document_id)",
                "CREATE INDEX ix_ref_lineage_child ON ref_document_lineage_edge(build_id, child_document_id)"
        ));
    }

    private static Migration recipeLevelEligibility() {
        return new Migration(8, "recipe-level transfer eligibility", List.of(
                """
                CREATE TABLE ref_rule_recipe (
                    recipe_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    recipe_type TEXT NOT NULL CHECK (recipe_type IN
                        ('TABLE_SHAPE','CELL_PARAMETER','CONTROL_PARAMETER','COMPLETE_PARAMETER_SET')),
                    recipe_key TEXT NOT NULL,
                    source_shape_id TEXT,
                    source_anchor_id TEXT,
                    parameter_role TEXT,
                    control_signature TEXT,
                    parameter_template_signature TEXT,
                    support_count INTEGER NOT NULL,
                    eligible_count INTEGER NOT NULL,
                    distinct_document_count INTEGER NOT NULL,
                    distinct_form_count INTEGER NOT NULL,
                    distinct_title_count INTEGER NOT NULL,
                    parameter_complete_rate REAL NOT NULL CHECK
                        (parameter_complete_rate >= 0 AND parameter_complete_rate <= 1),
                    global_precision REAL,
                    global_recall REAL NOT NULL,
                    global_f1 REAL NOT NULL,
                    global_coverage REAL NOT NULL,
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, source_shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id),
                    FOREIGN KEY (build_id, source_anchor_id)
                        REFERENCES ref_cell_anchor(build_id, anchor_id),
                    UNIQUE (build_id, recipe_type, recipe_key),
                    UNIQUE (build_id, recipe_pk)
                )""",
                """
                CREATE TABLE ref_rule_recipe_scope_eligibility (
                    recipe_scope_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    recipe_pk INTEGER NOT NULL,
                    transfer_scope TEXT NOT NULL CHECK (transfer_scope IN
                        ('WITHIN_LINEAGE','WITHIN_TITLE','WITHIN_FAMILY','CROSS_TITLE')),
                    eligibility_class TEXT NOT NULL CHECK (eligibility_class IN
                        ('TRANSFER_ELIGIBLE','REVIEW_ONLY','INSUFFICIENT_EVIDENCE',
                         'NOT_STRUCTURALLY_TRANSFERABLE')),
                    confidence REAL NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
                    true_positive_count INTEGER NOT NULL,
                    false_positive_count INTEGER NOT NULL,
                    predicted_count INTEGER NOT NULL,
                    precision_value REAL,
                    recall_value REAL NOT NULL,
                    f1_value REAL NOT NULL,
                    coverage_value REAL NOT NULL,
                    automatic_gate_pass INTEGER NOT NULL DEFAULT 0 CHECK
                        (automatic_gate_pass IN (0,1)),
                    rationale TEXT NOT NULL,
                    gate_evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, recipe_pk)
                        REFERENCES ref_rule_recipe(build_id, recipe_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, recipe_pk, transfer_scope)
                )""",
                "CREATE INDEX ix_ref_rule_recipe_rule ON ref_rule_recipe(build_id, rule_id, recipe_type)",
                "CREATE INDEX ix_ref_recipe_scope_class ON ref_rule_recipe_scope_eligibility(build_id, transfer_scope, eligibility_class)",
                "CREATE INDEX ix_ref_recipe_shape ON ref_rule_recipe(build_id, source_shape_id)",
                "CREATE INDEX ix_ref_recipe_anchor ON ref_rule_recipe(build_id, source_anchor_id)"
        ));
    }

    private static Migration completeTransferBundles() {
        return new Migration(9, "complete rule-transfer bundle eligibility", List.of(
                """
                CREATE TABLE ref_rule_transfer_bundle (
                    bundle_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    rule_id TEXT NOT NULL,
                    rule_name TEXT NOT NULL,
                    source_shape_id TEXT NOT NULL,
                    parameter_recipe_pk INTEGER NOT NULL,
                    bundle_key TEXT NOT NULL,
                    support_count INTEGER NOT NULL CHECK (support_count >= 0),
                    distinct_document_count INTEGER NOT NULL CHECK (distinct_document_count >= 0),
                    distinct_form_count INTEGER NOT NULL CHECK (distinct_form_count >= 0),
                    distinct_title_count INTEGER NOT NULL CHECK (distinct_title_count >= 0),
                    required_parameter_count INTEGER NOT NULL CHECK (required_parameter_count >= 0),
                    mapped_parameter_count INTEGER NOT NULL CHECK (mapped_parameter_count >= 0),
                    required_control_count INTEGER NOT NULL CHECK (required_control_count >= 0),
                    mapped_control_count INTEGER NOT NULL CHECK (mapped_control_count >= 0),
                    component_count INTEGER NOT NULL CHECK (component_count >= 2),
                    parameter_mapping_complete INTEGER NOT NULL CHECK
                        (parameter_mapping_complete IN (0,1)),
                    conflict_count INTEGER NOT NULL CHECK (conflict_count >= 0),
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, source_shape_id)
                        REFERENCES ref_table_shape(build_id, shape_id),
                    FOREIGN KEY (build_id, parameter_recipe_pk)
                        REFERENCES ref_rule_recipe(build_id, recipe_pk),
                    UNIQUE (build_id, bundle_key),
                    UNIQUE (build_id, bundle_pk)
                )""",
                """
                CREATE TABLE ref_rule_transfer_bundle_component (
                    bundle_component_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    bundle_pk INTEGER NOT NULL,
                    recipe_pk INTEGER NOT NULL,
                    component_type TEXT NOT NULL CHECK (component_type IN
                        ('TABLE_SHAPE','CELL_PARAMETER','CONTROL_PARAMETER','COMPLETE_PARAMETER_SET')),
                    parameter_descriptor TEXT,
                    component_position INTEGER NOT NULL,
                    required_flag INTEGER NOT NULL DEFAULT 1 CHECK (required_flag IN (0,1)),
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, bundle_pk)
                        REFERENCES ref_rule_transfer_bundle(build_id, bundle_pk) ON DELETE CASCADE,
                    FOREIGN KEY (build_id, recipe_pk)
                        REFERENCES ref_rule_recipe(build_id, recipe_pk),
                    UNIQUE (build_id, bundle_pk, recipe_pk, component_position)
                )""",
                """
                CREATE TABLE ref_rule_transfer_bundle_scope_eligibility (
                    bundle_scope_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    bundle_pk INTEGER NOT NULL,
                    transfer_scope TEXT NOT NULL CHECK (transfer_scope IN
                        ('WITHIN_LINEAGE','WITHIN_TITLE','WITHIN_FAMILY','CROSS_TITLE')),
                    eligibility_class TEXT NOT NULL CHECK (eligibility_class IN
                        ('COMPLETE_TRANSFER_ELIGIBLE','REVIEW_ONLY','INCOMPLETE_COMPONENTS',
                         'CONFLICTING_COMPONENTS','NOT_TRANSFERABLE')),
                    confidence REAL NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
                    automatic_gate_pass INTEGER NOT NULL DEFAULT 0 CHECK
                        (automatic_gate_pass IN (0,1)),
                    missing_components_json TEXT NOT NULL,
                    conflicting_components_json TEXT NOT NULL,
                    rationale TEXT NOT NULL,
                    gate_evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id, bundle_pk)
                        REFERENCES ref_rule_transfer_bundle(build_id, bundle_pk) ON DELETE CASCADE,
                    UNIQUE (build_id, bundle_pk, transfer_scope)
                )""",
                "CREATE INDEX ix_ref_transfer_bundle_rule ON ref_rule_transfer_bundle(build_id, rule_id, source_shape_id)",
                "CREATE INDEX ix_ref_transfer_bundle_component ON ref_rule_transfer_bundle_component(build_id, bundle_pk, component_type)",
                "CREATE INDEX ix_ref_transfer_bundle_scope ON ref_rule_transfer_bundle_scope_eligibility(build_id, transfer_scope, eligibility_class)"
        ));
    }

    private static Migration controlledPublication() {
        return new Migration(10, "controlled reference-build publication", List.of(
                """
                CREATE TABLE ref_build_review_signoff (
                    signoff_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    reviewer TEXT NOT NULL,
                    decision TEXT NOT NULL CHECK (decision IN ('APPROVED','REJECTED')),
                    reviewed_at TEXT NOT NULL,
                    publication_manifest_path TEXT NOT NULL,
                    publication_manifest_sha256 TEXT NOT NULL CHECK
                        (length(publication_manifest_sha256)=64),
                    validated_database_sha256 TEXT NOT NULL CHECK
                        (length(validated_database_sha256)=64),
                    approval_artifact_path TEXT NOT NULL,
                    approval_artifact_sha256 TEXT NOT NULL CHECK
                        (length(approval_artifact_sha256)=64),
                    approved_bundle_keys_json TEXT NOT NULL,
                    review_only_disposition TEXT NOT NULL,
                    conflict_sample_disposition TEXT NOT NULL,
                    notes TEXT,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE (build_id, approval_artifact_sha256)
                )""",
                """
                CREATE TABLE ref_build_publication_event (
                    publication_event_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    event_type TEXT NOT NULL CHECK (event_type IN
                        ('PUBLISHED','SUPERSEDED','PUBLICATION_REJECTED')),
                    actor TEXT NOT NULL,
                    previous_active_build_id TEXT,
                    signoff_pk INTEGER,
                    evidence_json TEXT NOT NULL,
                    occurred_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (signoff_pk) REFERENCES ref_build_review_signoff(signoff_pk)
                )""",
                "CREATE INDEX ix_ref_build_signoff ON ref_build_review_signoff(build_id, decision, reviewed_at)",
                "CREATE INDEX ix_ref_publication_event ON ref_build_publication_event(build_id, event_type, occurred_at)"
        ));
    }

    private static Migration externalLineageAndAlignmentSafety() {
        return new Migration(11, "external descendant lineage and alignment safety", List.of(
                """
                CREATE TABLE ref_external_lineage_edge (
                    external_lineage_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                    build_id TEXT NOT NULL REFERENCES ref_build(build_id) ON DELETE RESTRICT,
                    lineage_id TEXT NOT NULL,
                    target_namespace TEXT NOT NULL,
                    target_document_code TEXT NOT NULL,
                    parent_document_id INTEGER NOT NULL,
                    relationship_type TEXT NOT NULL CHECK (relationship_type IN
                        ('BUSINESS_DESCENDANT','BUSINESS_EQUIVALENT','VERSION_SUCCESSOR')),
                    evidence_source TEXT NOT NULL,
                    confidence REAL NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
                    resolution_status TEXT NOT NULL CHECK (resolution_status IN
                        ('CONFIRMED','PROVISIONAL','REJECTED')),
                    reviewed_by TEXT,
                    reviewed_at TEXT,
                    evidence_json TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (build_id,parent_document_id)
                        REFERENCES ref_document(build_id,document_id) ON DELETE CASCADE,
                    UNIQUE (build_id,target_namespace,target_document_code,parent_document_id,
                            relationship_type)
                )""",
                "CREATE INDEX ix_ref_external_lineage_target ON ref_external_lineage_edge(build_id,target_namespace,target_document_code,resolution_status)"
        ));
    }
}
