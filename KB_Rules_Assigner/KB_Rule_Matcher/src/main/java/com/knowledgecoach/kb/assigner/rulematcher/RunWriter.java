package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Alignment;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlCheck;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlProposal;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.CorpusCorroboration;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectDecision;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameterMapping;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectRuleInstance;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectTableWork;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.GateDecision;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.GateResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.LineageResolution;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Outcome;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ParameterMapping;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Route;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.RuleBundle;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ScoredCandidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.json;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.normalize;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Purpose: writes the matcher's results into the run database, with the stable keys next to each KB integer key.
 * Place: the insert code of the Studio's InheritanceEngine, moved here; it never touches the KB database.
 * Contract: one writer per run on one open run connection; the caller owns the transactions.
 */
final class RunWriter {

    private final Connection run;
    private final String runId;
    private final String buildId;

    RunWriter(Connection run, String runId, String buildId) {
        this.run = run;
        this.runId = runId;
        this.buildId = buildId;
    }

    void insertRun(KbDatabase kb, KbDatabase.BuildInfo build, Map<String, Object> configuration,
            String targetPaths, int documents) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_inheritance(
                    inheritance_run_id,reference_build_id,target_root_path,status,
                    configuration_json,started_at,documents_total,documents_completed)
                VALUES(?,?,?,?,?,?,?,0)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setString(3, targetPaths);
            statement.setString(4, "RUNNING");
            statement.setString(5, json(configuration));
            statement.setString(6, Instant.now().toString());
            statement.setInt(7, documents);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_kb_reference(
                    inheritance_run_id,reference_build_id,kb_database_path,kb_schema_version,
                    kb_build_status,kb_source_manifest_sha256,recorded_at)
                VALUES(?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setString(3, kb.file().toString());
            statement.setInt(4, kb.schemaVersion());
            statement.setString(5, build.status());
            statement.setString(6, build.sourceManifestSha256());
            statement.setString(7, Instant.now().toString());
            statement.executeUpdate();
        }
    }

    long insertDocument(TargetDocument target, String status, LineageResolution lineage, String parentTitle,
            Exception error) throws Exception {
        boolean parent = lineage != null && lineage.confirmed();
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_document(
                    inheritance_run_id,reference_build_id,document_code,parent_document_id,
                    parent_source_title,parent_form_code,source_path,landlord_uri,form_uri,status,
                    raw_target_json,error_type,error_message)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setString(3, target.documentCode());
            setLong(statement, 4, parent ? lineage.parentDocumentIds().get(0) : null);
            setString(statement, 5, parent ? parentTitle : null);
            setString(statement, 6, parent ? lineage.parentFormCodes().get(0) : null);
            statement.setString(7, target.sourcePath());
            statement.setString(8, target.landlordUri());
            statement.setString(9, target.formUri());
            statement.setString(10, status);
            statement.setString(11, target.sanitizedJson());
            setString(statement, 12, error == null ? null : error.getClass().getName());
            setString(statement, 13, error == null ? null : error.getMessage());
            statement.executeUpdate();
            return generatedKey(statement, "run_document");
        }
    }

    void updateDocumentStatus(long runDocumentId, String status) throws Exception {
        try (PreparedStatement statement = run.prepareStatement(
                "UPDATE run_document SET status=? WHERE run_document_id=?")) {
            statement.setString(1, status);
            statement.setLong(2, runDocumentId);
            statement.executeUpdate();
        }
    }

    long insertTableMatch(long runDocumentId, TargetDocument document, TargetTable table, Route route,
            LineageResolution lineage, MatchResult match, String matchMethod,
            Map<String, Object> supplementalEvidence) throws Exception {
        ScoredCandidate best = match.best();
        String decision = match.matched() ? "MATCHED" : "AMBIGUOUS".equals(match.decision())
                ? Outcome.HUMAN_REVIEW.name() : Outcome.FALLBACK_TO_EXISTING_TIERS.name();
        Candidate source = best == null ? null : best.candidate();
        Map<String, Object> evidence = map(
                "target", map("documentCode", document.documentCode(), "tableId", table.id(),
                        "sourceLayer", table.sourceLayer(), "normalizedSignature", table.normalizedSignature(),
                        "structuralSignature", table.structuralSignature(), "headerSignature", table.headerSignature(),
                        "controlSignature", table.controlSignature(), "hierarchySignature", table.hierarchySignature()),
                "selectedCandidate", best == null ? map("status", "NOT_AVAILABLE")
                        : map("shapeId", source.shapeId(),
                                "sourceDocumentId", source.sourceDocumentId(),
                                "sourceTableOrdinal", source.sourceTableOrdinal(),
                                "components", best.components()),
                "route", route, "lineage", lineage, "match", match.evidence(),
                "matchStage", matchMethod, "stagedEvidence", supplementalEvidence);
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_table_match(
                    inheritance_run_id,reference_build_id,run_document_id,target_table_id,
                    target_table_ordinal,candidate_shape_id,source_document_id,source_title,
                    source_form_code,source_table_object_pk,source_table_canonical_id,
                    match_method,best_score,second_best_score,score_margin,decision,evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            int index = 1;
            statement.setString(index++, runId);
            statement.setString(index++, buildId);
            statement.setLong(index++, runDocumentId);
            statement.setString(index++, table.id());
            statement.setInt(index++, table.ordinal());
            setString(statement, index++, source == null ? null : source.shapeId());
            setLong(statement, index++, source == null ? null : source.sourceDocumentId());
            setString(statement, index++, source == null ? null : source.sourceDocumentTitle());
            setString(statement, index++, source == null ? null : source.sourceFormCode());
            setLong(statement, index++, source == null ? null : source.sourceTableObjectPk());
            setString(statement, index++, source == null ? null : source.sourceTableCanonicalId());
            statement.setString(index++, matchMethod);
            setDouble(statement, index++, best == null ? null : best.score());
            setDouble(statement, index++, match.second() == null ? null : match.second().score());
            statement.setDouble(index++, match.margin());
            statement.setString(index++, decision);
            statement.setString(index, json(evidence));
            statement.executeUpdate();
            return generatedKey(statement, "run_table_match");
        }
    }

    void insertAlignment(long runDocumentId, long matchPk, Alignment alignment) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_object_alignment(
                    inheritance_run_id,reference_build_id,run_document_id,table_match_pk,
                    target_object_id,target_object_type,source_anchor_id,alignment_method,
                    alignment_score,status,evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setLong(3, runDocumentId);
            statement.setLong(4, matchPk);
            statement.setString(5, alignment.targetObjectId() == null
                    ? "__missing__:" + matchPk + ":" + alignment.sourceAnchorId()
                    : alignment.targetObjectId());
            statement.setString(6, alignment.targetObjectType());
            statement.setString(7, alignment.sourceAnchorId());
            statement.setString(8, alignment.method());
            statement.setDouble(9, alignment.score());
            statement.setString(10, alignment.status());
            statement.setString(11, json(alignment.evidence()));
            statement.executeUpdate();
        }
    }

    long insertProposal(long runDocumentId, long matchPk, TargetTable table, Route route,
            LineageResolution lineage, MatchResult match, RuleBundle bundle, List<ParameterMapping> mappings,
            ControlCheck controls, GateDecision decision) throws Exception {
        String targetObject = mappings.stream().filter(row -> "Target".equalsIgnoreCase(row.parameterRole()))
                .map(ParameterMapping::targetObjectId).filter(value -> value != null).findFirst()
                .orElseGet(() -> mappings.stream().map(ParameterMapping::targetObjectId)
                        .filter(value -> value != null).findFirst().orElse(table.id()));
        Map<String, Object> provenance = map(
                "referenceBuildId", buildId, "bundleKey", bundle.bundleKey(),
                "shapeId", bundle.sourceShapeId(), "sourceDocumentId",
                match.best().candidate().sourceDocumentId(), "sourceTableObjectPk",
                match.best().candidate().sourceTableObjectPk(), "route", route,
                "lineage", lineage, "matchScore", match.best().score(), "matchMargin", match.margin(),
                "groundTruthAccessed", false, "targetMutated", false);
        Map<String, Object> raw = map(
                "decision", decision.outcome().name(), "ruleId", bundle.ruleId(),
                "ruleName", bundle.ruleName(), "confidence", decision.confidence(),
                "parameterMappings", mappings, "controlCompatibility", controls,
                "gates", decision.gates());
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_rule_proposal(
                    inheritance_run_id,reference_build_id,run_document_id,table_match_pk,
                    rule_id,placement_method,eligibility_class,decision,confidence,target_object_id,
                    bundle_key,complete_parameter_mapping,rationale,provenance_json,raw_proposal_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            int index = 1;
            statement.setString(index++, runId);
            statement.setString(index++, buildId);
            statement.setLong(index++, runDocumentId);
            statement.setLong(index++, matchPk);
            statement.setString(index++, bundle.ruleId());
            statement.setString(index++, "REFERENCE_BUNDLE");
            statement.setString(index++, bundle.eligibilityClass());
            statement.setString(index++, decision.outcome().name());
            statement.setDouble(index++, decision.confidence());
            statement.setString(index++, targetObject);
            statement.setString(index++, bundle.bundleKey());
            statement.setInt(index++, decision.completeParameterMapping() ? 1 : 0);
            statement.setString(index++, decision.rationale());
            statement.setString(index++, json(provenance));
            statement.setString(index, json(raw));
            statement.executeUpdate();
            return generatedKey(statement, "run_rule_proposal");
        }
    }

    long insertDirectProposal(long runDocumentId, TargetDocument target, LineageResolution lineage,
            DirectRuleInstance rule, DirectTableWork work, List<DirectParameterMapping> mappings,
            DirectDecision decision) throws Exception {
        String targetObject = mappings.stream()
                .filter(row -> normalize(row.parameterRole()).contains("target"))
                .map(DirectParameterMapping::targetObjectId).filter(value -> value != null)
                .findFirst().orElseGet(() -> mappings.stream()
                        .map(DirectParameterMapping::targetObjectId).filter(value -> value != null)
                        .findFirst().orElse("__document__:" + target.documentCode()));
        Candidate parent = work == null || work.parentMatch().best() == null ? null
                : work.parentMatch().best().candidate();
        CorpusCorroboration corroboration = work == null
                ? new CorpusCorroboration("ABSENT", null, null, null, null, Map.of())
                : work.corroboration();
        Map<String, Object> provenance = map(
                "placement_method", "DIRECT_LINEAGE",
                "referenceBuildId", buildId,
                "parent_document", lineage.parentFormCodes().isEmpty()
                        ? String.valueOf(rule.parentDocumentId()) : lineage.parentFormCodes().get(0),
                "parentDocumentId", rule.parentDocumentId(),
                "parent_table", parent == null ? null : parent.sourceTableCanonicalId(),
                "parentTableObjectPk", parent == null ? null : parent.sourceTableObjectPk(),
                "parentTableOrdinal", parent == null ? null : parent.sourceTableOrdinal(),
                "source_rule_instance", rule.sourceRuleInstanceId(),
                "sourceRuleInstancePk", rule.ruleInstancePk(),
                "target_table", work == null ? null : work.target().id(),
                "parameter_mapping", decision.complete() ? "COMPLETE" : "INCOMPLETE",
                "corpus_corroboration", corroboration.status(),
                "rule_eligibility", decision.eligibility().status(),
                "corpusEvidence", corroboration,
                "groundTruthAccessed", false,
                "targetMutated", false);
        Map<String, Object> raw = map(
                "decision", decision.outcome().name(), "ruleId", rule.ruleId(),
                "ruleName", rule.ruleName(), "categoryId", rule.categoryId(),
                "sourceRuleInstanceId", rule.sourceRuleInstanceId(),
                "sourceParameterGroups", rule.parameterGroups(),
                "parameterMappings", mappings, "gates", decision.gates(),
                "corroboration", corroboration, "ruleEligibility", decision.eligibility());
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_rule_proposal(
                    inheritance_run_id,reference_build_id,run_document_id,table_match_pk,
                    rule_id,placement_method,eligibility_class,decision,confidence,target_object_id,
                    source_rule_instance_pk,source_rule_instance_id,complete_parameter_mapping,rationale,
                    provenance_json,raw_proposal_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            int index = 1;
            statement.setString(index++, runId);
            statement.setString(index++, buildId);
            statement.setLong(index++, runDocumentId);
            setLong(statement, index++, work == null ? null : work.matchPk());
            statement.setString(index++, rule.ruleId());
            statement.setString(index++, "DIRECT_LINEAGE");
            statement.setString(index++, decision.complete()
                    ? decision.eligibility().automaticSupport()
                        ? "DIRECT_LINEAGE_RULE_ELIGIBLE" : "DIRECT_LINEAGE_REVIEW_ONLY"
                    : "DIRECT_LINEAGE_INCOMPLETE");
            statement.setString(index++, decision.outcome().name());
            statement.setDouble(index++, decision.confidence());
            statement.setString(index++, targetObject);
            statement.setLong(index++, rule.ruleInstancePk());
            setString(statement, index++, rule.sourceRuleInstanceId());
            statement.setInt(index++, decision.complete() ? 1 : 0);
            statement.setString(index++, decision.rationale());
            statement.setString(index++, json(provenance));
            statement.setString(index, json(raw));
            statement.executeUpdate();
            return generatedKey(statement, "run_rule_proposal");
        }
    }

    void insertDirectParameterMapping(long runDocumentId, long proposalPk, DirectParameterMapping mapping,
            String sourceCanonicalId) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_parameter_mapping(
                    inheritance_run_id,reference_build_id,run_document_id,proposal_pk,
                    group_position,parameter_position,parameter_role,source_parameter_pk,
                    source_object_pk,source_canonical_id,target_object_id,target_landlord_uri,
                    target_value_json,mapping_method,mapping_score,status,failure_reason,evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setLong(3, runDocumentId);
            statement.setLong(4, proposalPk);
            statement.setInt(5, mapping.groupPosition());
            statement.setInt(6, mapping.parameterPosition());
            statement.setString(7, mapping.parameterRole());
            statement.setLong(8, mapping.sourceParameterPk());
            setLong(statement, 9, mapping.sourceObjectPk());
            setString(statement, 10, sourceCanonicalId);
            setString(statement, 11, mapping.targetObjectId());
            setString(statement, 12, mapping.targetLandlordUri());
            setString(statement, 13, mapping.targetValueJson());
            statement.setString(14, mapping.method());
            statement.setDouble(15, mapping.score());
            statement.setString(16, mapping.status());
            setString(statement, 17, mapping.failureReason());
            statement.setString(18, json(map("sourceGroupPk", mapping.sourceGroupPk(),
                    "repetitionIndex", mapping.repetitionIndex(),
                    "details", mapping.evidence())));
            statement.executeUpdate();
        }
    }

    /** One row per referenced object of another form, whatever number of rules and parameters point at it. */
    void insertForeignReference(ForeignReferenceResolver.Resolution resolution) throws Exception {
        ForeignReferenceResolver.Reference ref = resolution.reference();
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT OR REPLACE INTO run_foreign_reference(
                    inheritance_run_id,kb_landlord_uri,kb_object_id,kb_document_id,kb_form_code,object_type,
                    kb_table,kb_row,kb_cell,roles,sibling_code,sibling_object_id,sibling_table,sibling_row,
                    sibling_cell,score,status,detail,resolved_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, ref.kbLandlord());
            statement.setString(3, ref.kbObjectId());
            statement.setLong(4, ref.kbDocumentId());
            setString(statement, 5, resolution.kbFormCode());
            setString(statement, 6, ref.objectType());
            setInt(statement, 7, ref.table());
            setInt(statement, 8, ref.row());
            setInt(statement, 9, ref.cell());
            statement.setString(10, String.join(",", new java.util.TreeSet<>(ref.roles())));
            setString(statement, 11, resolution.siblingCode());
            setString(statement, 12, resolution.siblingObjectId());
            setInt(statement, 13, resolution.siblingTable());
            setInt(statement, 14, resolution.siblingRow());
            setInt(statement, 15, resolution.siblingCell());
            if (resolution.score() == null) statement.setNull(16, Types.REAL); else statement.setDouble(16, resolution.score());
            statement.setString(17, resolution.status());
            setString(statement, 18, resolution.detail());
            statement.setString(19, Instant.now().toString());
            statement.executeUpdate();
        }
    }

    private static void setInt(PreparedStatement statement, int index, Integer value) throws Exception {
        if (value == null) statement.setNull(index, Types.INTEGER); else statement.setInt(index, value);
    }

    void insertParameterMapping(long runDocumentId, long proposalPk, ParameterMapping mapping) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_parameter_mapping(
                    inheritance_run_id,reference_build_id,run_document_id,proposal_pk,
                    group_position,parameter_position,parameter_role,target_object_id,
                    target_value_json,mapping_method,mapping_score,status,failure_reason,evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setLong(3, runDocumentId);
            statement.setLong(4, proposalPk);
            statement.setInt(5, mapping.groupPosition());
            statement.setInt(6, mapping.parameterPosition());
            statement.setString(7, mapping.parameterRole());
            setString(statement, 8, mapping.targetObjectId());
            statement.setString(9, json(map("targetObjectId", mapping.targetObjectId(),
                    "recipePk", mapping.recipePk(), "sourceAnchorId", mapping.sourceAnchorId())));
            statement.setString(10, mapping.method());
            statement.setDouble(11, mapping.score());
            statement.setString(12, mapping.status());
            setString(statement, 13, mapping.failureReason());
            statement.setString(14, json(mapping.evidence()));
            statement.executeUpdate();
        }
    }

    void insertControlProposal(long runDocumentId, long proposalPk, ControlProposal proposal) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_control_proposal(
                    inheritance_run_id,reference_build_id,run_document_id,proposal_pk,
                    target_object_id,proposed_control_type,option_values_json,
                    compatibility_status,decision,rationale,raw_control_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setLong(3, runDocumentId);
            statement.setLong(4, proposalPk);
            statement.setString(5, proposal.targetObjectId());
            statement.setString(6, proposal.proposedControlType());
            statement.setString(7, json(proposal.options()));
            statement.setString(8, proposal.compatibilityStatus());
            statement.setString(9, proposal.decision());
            statement.setString(10, proposal.rationale());
            statement.setString(11, json(proposal.evidence()));
            statement.executeUpdate();
        }
    }

    void insertGate(long runDocumentId, Long matchPk, Long proposalPk, GateResult gate) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                INSERT INTO run_gate_result(
                    inheritance_run_id,reference_build_id,run_document_id,table_match_pk,
                    proposal_pk,gate_name,status,severity,detail_text,evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?)""")) {
            statement.setString(1, runId);
            statement.setString(2, buildId);
            statement.setLong(3, runDocumentId);
            setLong(statement, 4, matchPk);
            setLong(statement, 5, proposalPk);
            statement.setString(6, gate.name());
            statement.setString(7, gate.status());
            statement.setString(8, gate.severity());
            statement.setString(9, gate.detail());
            statement.setString(10, json(gate.evidence()));
            statement.executeUpdate();
        }
    }

    void insertTableGate(long runDocumentId, long matchPk, String name, String status, String severity,
            String detail, Map<String, Object> evidence) throws Exception {
        insertGate(runDocumentId, matchPk, null, new GateResult(name, status, severity, detail, evidence));
    }

    void updateRun(String status, String completedAt, int documentsCompleted, int documentsFailed,
            List<String> errors) throws Exception {
        try (PreparedStatement statement = run.prepareStatement("""
                UPDATE run_inheritance
                SET status=?,completed_at=?,documents_completed=?,error_type=?,error_message=?
                WHERE inheritance_run_id=?""")) {
            statement.setString(1, status);
            statement.setString(2, completedAt);
            statement.setInt(3, documentsCompleted);
            setString(statement, 4, documentsFailed == 0 ? null : "DOCUMENT_FAILURES");
            setString(statement, 5, errors.isEmpty() ? null : String.join(" | ", errors));
            statement.setString(6, runId);
            statement.executeUpdate();
        }
    }

    Map<String, Long> outcomeCounts() throws Exception {
        Map<String, Long> result = new java.util.LinkedHashMap<>();
        try (PreparedStatement statement = run.prepareStatement("""
                SELECT decision,COUNT(*) FROM run_rule_proposal
                WHERE inheritance_run_id=? GROUP BY decision ORDER BY decision""")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1), rows.getLong(2));
            }
        }
        return result;
    }

    private static long generatedKey(PreparedStatement statement, String table) throws Exception {
        try (ResultSet keys = statement.getGeneratedKeys()) {
            if (!keys.next()) throw new IllegalStateException("No " + table + " key returned");
            return keys.getLong(1);
        }
    }

    private static void setString(PreparedStatement statement, int index, String value) throws Exception {
        if (value == null) statement.setNull(index, Types.VARCHAR); else statement.setString(index, value);
    }

    private static void setLong(PreparedStatement statement, int index, Long value) throws Exception {
        if (value == null) statement.setNull(index, Types.BIGINT); else statement.setLong(index, value);
    }

    private static void setDouble(PreparedStatement statement, int index, Double value) throws Exception {
        if (value == null) statement.setNull(index, Types.DOUBLE); else statement.setDouble(index, value);
    }
}
