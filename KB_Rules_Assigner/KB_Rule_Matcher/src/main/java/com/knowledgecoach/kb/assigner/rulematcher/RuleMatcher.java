package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Alignment;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlCheck;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlProposal;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.CorpusCorroboration;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectDecision;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameter;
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
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;

import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Purpose: stage 2a: places the rules of the selected parent on a new document's tables, rows and cells.
 * Place: the direct-parent path of the Studio's InheritanceEngine; reads the KB read-only, writes the run database.
 * Contract: no LLM, no change to the target, and no use of the answer key; every proposal is advisory.
 * Verification: RuleMatcherTest.
 */
public final class RuleMatcher {

    private static final DateTimeFormatter RUN_TIME = DateTimeFormatter
            .ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String SCOPE = "WITHIN_LINEAGE";

    private final LineageResolver lineageResolver = new LineageResolver();
    private final ReferenceFamilyRouter familyRouter = new ReferenceFamilyRouter();
    private final TableCandidateRetriever candidateRetriever = new TableCandidateRetriever();
    private final TableMatcher tableMatcher = new TableMatcher();
    private final DocumentAlignmentPlanner documentAlignmentPlanner = new DocumentAlignmentPlanner();
    private final RowCellControlAligner aligner = new RowCellControlAligner();
    private final RuleTemplateResolver templateResolver = new RuleTemplateResolver();
    private final RuleParameterMapper parameterMapper = new RuleParameterMapper();
    private final DirectLineageRuleResolver directRuleResolver = new DirectLineageRuleResolver();
    private final DirectLineageParameterMapper directParameterMapper = new DirectLineageParameterMapper();
    private final DirectRuleEligibilityEvaluator directEligibilityEvaluator = new DirectRuleEligibilityEvaluator();
    private final ControlCompatibilityEvaluator controlEvaluator = new ControlCompatibilityEvaluator();
    private final InheritanceGateEvaluator gateEvaluator = new InheritanceGateEvaluator();

    public MatchSummary run(MatchRequest request) throws Exception {
        ParentDecision decision = request.parentDecision();
        MatchRequest.requireDecisionFitsBuild(decision, request.build());
        boolean noParent = decision.mode() == ParentDecision.Mode.NO_VALID_PARENT;
        String runId = request.runId() == null ? "match-" + RUN_TIME.format(request.clock().instant()) : request.runId();
        String buildId = request.build().buildId();

        try (Connection kb = request.kb().connect(); Connection run = request.runDatabase().connect()) {
            run.setAutoCommit(false);
            LineageResolution lineage = null;
            String parentTitle = null;
            if (!noParent) {
                lineage = lineageResolver.resolve(kb, buildId, decision.targetCode(), decision.parentDocumentId());
                if (!lineage.confirmed()) {
                    throw new IllegalStateException("The parent in the decision could not be resolved in build "
                            + buildId + ": " + lineage.status());
                }
                parentTitle = (String) lineage.evidence().get("resolvedParentTitle");
            }
            // The Studio loaded the target under the parent's title, which the route and candidate ranking use.
            TargetDocument target = TargetDocumentLoader.load(request.targetFile(), noParent ? "Target package" : parentTitle);
            if (!target.documentCode().equalsIgnoreCase(decision.targetCode())) {
                throw new IllegalArgumentException("The parent decision is for " + decision.targetCode()
                        + " but the target file is " + target.documentCode());
            }

            RunWriter writer = new RunWriter(run, runId, buildId);
            writer.insertRun(request.kb(), request.build(), configuration(request, decision), "[" + request.targetFile() + "]", 1);
            run.commit();

            Counts counts = new Counts();
            String error = null;
            if (noParent) {
                writer.insertDocument(target, "NO_VALID_PARENT", null, null, null);
            } else {
                try {
                    processDocument(kb, writer, request, target, lineage, parentTitle, counts);
                } catch (Exception exception) {
                    run.rollback();
                    counts = new Counts();
                    error = target.documentCode() + ": " + exception.getClass().getName() + ": " + exception.getMessage();
                    writer.insertDocument(target, "FAILED", lineage, parentTitle, exception);
                }
            }
            String status = error == null ? "SUCCEEDED" : "COMPLETED_WITH_ERRORS";
            writer.updateRun(status, Instant.now().toString(), error == null ? 1 : 0, error == null ? 0 : 1,
                    error == null ? List.of() : List.of(error));
            Map<String, Long> outcomes = writer.outcomeCounts();
            run.commit();
            return new MatchSummary(runId, status, target.documentCode(), buildId, request.build().status(),
                    decision.parentDocumentId(), decision.parentFormCode(), decision.mode().name(), counts.tables,
                    counts.proposals, counts.alignments, counts.parameterMappings, counts.controlProposals, outcomes, error);
        }
    }

    private static Map<String, Object> configuration(MatchRequest request, ParentDecision decision) {
        return map(
                "shadowMode", true,
                "minimumScore", request.minimumScore(),
                "minimumMargin", request.minimumMargin(),
                "maximumCandidates", request.maximumCandidates(),
                "parentDocumentId", decision.parentDocumentId(),
                "parentFormCode", decision.parentFormCode(),
                "explicitNoParent", decision.mode() == ParentDecision.Mode.NO_VALID_PARENT,
                "parentDecisionMode", decision.mode().name(),
                "parentDecisionAnalyst", decision.analyst(),
                "groundTruthAccessed", false,
                "referenceBuildStatus", request.build().status());
    }

    private void processDocument(Connection kb, RunWriter writer, MatchRequest request, TargetDocument target,
            LineageResolution lineage, String parentTitle, Counts counts) throws Exception {
        String buildId = request.build().buildId();
        double minimumScore = request.minimumScore();
        double minimumMargin = request.minimumMargin();
        int maximumCandidates = request.maximumCandidates();
        long runDocumentId = writer.insertDocument(target, "RUNNING", lineage, parentTitle, null);
        Route route = familyRouter.route(kb, buildId, target);

        List<Candidate> parentCandidates = candidateRetriever.retrieveDirectParent(kb, buildId, target, lineage);
        if (parentCandidates.isEmpty()) {
            throw new IllegalStateException("The selected parent has no table occurrences");
        }
        List<Long> excluded = new ArrayList<>(lineage.parentDocumentIds());
        if (request.corpusOnly()) excluded.addAll(hiddenDocuments(kb, buildId, target.documentCode(), request.noParentLevel()));
        List<Candidate> corpusCandidates = candidateRetriever.retrieveCorpus(kb, buildId, target, route, excluded);
        DocumentAlignmentPlanner.Plan parentPlan = documentAlignmentPlanner.plan(kb, buildId, target,
                parentCandidates, tableMatcher, minimumScore, minimumMargin, maximumCandidates);
        List<DirectTableWork> works = new ArrayList<>();

        for (DocumentAlignmentPlanner.TableAlignment alignment : parentPlan.tables()) {
            TargetTable table = alignment.target();
            counts.tables++;
            MatchResult parentMatch = alignment.match();
            MatchResult corpusMatch = tableMatcher.match(table, corpusCandidates,
                    minimumScore, minimumMargin, maximumCandidates);
            boolean parentUsable = !request.corpusOnly() && parentMatch.best() != null
                    && !"NO_MATCH".equals(parentMatch.decision());
            MatchResult selected = parentUsable ? parentMatch : corpusMatch;
            String method = parentUsable ? "DIRECT_LINEAGE" : "CORPUS_FALLBACK";
            CorpusCorroboration corroboration = corroborate(parentMatch, corpusMatch);
            long matchPk = writer.insertTableMatch(runDocumentId, target, table, route, lineage, selected, method,
                    map("parentMatch", parentMatch.evidence(), "parentDecision", parentMatch.decision(),
                            "corpusMatch", corpusMatch.evidence(), "corpusDecision", corpusMatch.decision(),
                            "corroboration", corroboration,
                            "finalAlignment", finalAlignmentEvidence(alignment)));
            works.add(new DirectTableWork(table, parentMatch, corpusMatch, selected, method, corroboration, matchPk));
        }

        Map<Long, DirectRuleInstance> directRules = new LinkedHashMap<>();
        for (Long parentDocumentId : request.corpusOnly() ? List.<Long>of() : lineage.parentDocumentIds()) {
            for (DirectRuleInstance rule : directRuleResolver.resolve(kb, buildId, parentDocumentId)) {
                directRules.put(rule.ruleInstancePk(), rule);
            }
        }
        Map<Long, DirectTableWork> workByParentTable = new LinkedHashMap<>();
        for (DirectTableWork work : works) {
            if (!"DIRECT_LINEAGE".equals(work.method()) || work.parentMatch().best() == null) continue;
            workByParentTable.put(work.parentMatch().best().candidate().sourceTableObjectPk(), work);
        }
        Map<String, ForeignReferenceResolver.Reference> foreign = new LinkedHashMap<>();

        for (DirectRuleInstance rule : directRules.values()) {
            DirectTableWork work = rule.primaryTableObjectPk() == null
                    ? null : workByParentTable.get(rule.primaryTableObjectPk());
            List<DirectParameterMapping> mappings = directParameterMapper.map(target, rule, parentPlan);
            collectForeign(rule, mappings, foreign);
            boolean complete = directParameterMapper.complete(mappings);
            boolean controlRequired = mappings.stream().anyMatch(mapping ->
                    mapping.evidence().get("expectedControlSignature") != null);
            boolean controlCreationRequired = mappings.stream().anyMatch(mapping ->
                    "MAPPED_CONTROL_CREATION_REQUIRED".equals(mapping.status()));
            String shapeId = work == null || work.parentMatch().best() == null ? null
                    : work.parentMatch().best().candidate().shapeId();
            DirectRuleEligibilityEvaluator.Evidence eligibility = directEligibilityEvaluator.evaluate(
                    kb, buildId, rule, shapeId, rule.parentDocumentId());
            DirectDecision decision = directDecision(work, complete, controlRequired, controlCreationRequired, eligibility);
            long proposalPk = writer.insertDirectProposal(runDocumentId, target, lineage, rule, work, mappings, decision);
            counts.proposals++;
            Map<Long, String> canonicalByParameter = new LinkedHashMap<>();
            for (DirectParameter parameter : rule.parameters()) {
                canonicalByParameter.put(parameter.parameterPk(), parameter.sourceObjectCanonicalId());
            }
            for (DirectParameterMapping mapping : mappings) {
                writer.insertDirectParameterMapping(runDocumentId, proposalPk, mapping,
                        canonicalByParameter.get(mapping.sourceParameterPk()));
                counts.parameterMappings++;
                if ("MAPPED_CONTROL_CREATION_REQUIRED".equals(mapping.status())) {
                    String signature = String.valueOf(mapping.evidence().getOrDefault("expectedControlSignature", "unknown"));
                    String type = signature.contains(":") ? signature.substring(0, signature.indexOf(':')) : signature;
                    writer.insertControlProposal(runDocumentId, proposalPk, new ControlProposal(mapping.targetObjectId(),
                            type, List.of(), "ABSENT_EXPECTED", "HUMAN_REVIEW",
                            "Create the KB-defined control after the target cell mapping is approved.",
                            map("expectedSignature", signature, "sourceParameterPk", mapping.sourceParameterPk())));
                    counts.controlProposals++;
                }
            }
            for (GateResult gate : decision.gates()) {
                writer.insertGate(runDocumentId, work == null ? null : work.matchPk(), proposalPk, gate);
            }
        }

        for (DirectTableWork work : works) {
            if (!"CORPUS_FALLBACK".equals(work.method())) continue;
            processBundleTable(kb, writer, request, target, runDocumentId, lineage, route, work, counts);
        }
        if (!foreign.isEmpty()) {
            ForeignReferenceResolver resolver = new ForeignReferenceResolver(request.siblings(), request.foreignMinimumScore(),
                    minimumScore, minimumMargin, maximumCandidates);
            for (ForeignReferenceResolver.Resolution resolution : resolver.resolve(kb, buildId, target.documentCode(), foreign.values())) {
                writer.insertForeignReference(resolution);
            }
        }
        writer.updateDocumentStatus(runDocumentId, "SUCCEEDED");
    }

    /** The parameters the engine kept as references into another KB form, once per referenced object, with their roles. */
    private static void collectForeign(DirectRuleInstance rule, List<DirectParameterMapping> mappings,
            Map<String, ForeignReferenceResolver.Reference> out) {
        Map<Long, DirectParameter> byPk = new LinkedHashMap<>();
        for (DirectParameter parameter : rule.parameters()) byPk.put(parameter.parameterPk(), parameter);
        for (DirectParameterMapping mapping : mappings) {
            DirectParameter parameter = byPk.get(mapping.sourceParameterPk());
            if (parameter == null || !"PRESERVE_EXTERNAL_REFERENCE".equals(mapping.method()) || mapping.targetObjectId() == null
                    || mapping.targetLandlordUri() == null || parameter.sourceObjectDocumentId() == null) continue;
            String key = mapping.targetLandlordUri() + "|" + mapping.targetObjectId();
            ForeignReferenceResolver.Reference known = out.get(key);
            if (known != null) {
                known.roles().add(String.valueOf(mapping.parameterRole()));
                continue;
            }
            out.put(key, new ForeignReferenceResolver.Reference(mapping.targetLandlordUri(), mapping.targetObjectId(),
                    parameter.sourceObjectDocumentId(), parameter.sourceTableOrdinal(), parameter.sourceRowOrdinal(),
                    parameter.sourceCellOrdinal(), parameter.sourceObjectType(),
                    new LinkedHashSet<>(List.of(String.valueOf(mapping.parameterRole())))));
        }
    }

    // A form with no usable parent has no earlier edition or lettered variant in the KB; level 2 also drops its code prefix.
    private static List<Long> hiddenDocuments(Connection kb, String buildId, String formCode, int level) throws Exception {
        String base = formCode.toUpperCase().replaceAll("[A-Z]$", "");
        String prefix = formCode.toUpperCase().replaceAll("-.*", "-");
        List<Long> ids = new ArrayList<>();
        try (var statement = kb.prepareStatement("SELECT document_id, form_code FROM ref_document WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    String other = rows.getString(2).toUpperCase();
                    boolean sameForm = other.replaceAll("[A-Z]$", "").equals(base);
                    if (sameForm || (level >= 2 && other.startsWith(prefix))) ids.add(rows.getLong(1));
                }
            }
        }
        return ids;
    }

    private void processBundleTable(Connection kb, RunWriter writer, MatchRequest request, TargetDocument target,
            long runDocumentId, LineageResolution lineage, Route route, DirectTableWork work, Counts counts)
            throws Exception {
        String buildId = request.build().buildId();
        TargetTable table = work.target();
        MatchResult match = work.selected();
        long matchPk = work.matchPk();
        List<Alignment> alignments = aligner.align(kb, buildId, table, match);
        for (Alignment alignment : alignments) {
            writer.insertAlignment(runDocumentId, matchPk, alignment);
            counts.alignments++;
        }
        if (match.best() == null) {
            writer.insertTableGate(runDocumentId, matchPk, "NO_REFERENCE_CANDIDATE", "FAIL", "BLOCKING",
                    "No routed reference table candidate was available", match.evidence());
            return;
        }
        List<RuleBundle> bundles = templateResolver.resolve(kb, buildId, match.best().candidate().shapeId(), SCOPE);
        if (bundles.isEmpty()) {
            writer.insertTableGate(runDocumentId, matchPk, "NO_RULE_TEMPLATE", "FAIL", "INFO",
                    "The matched shape has no bundle for scope " + SCOPE,
                    map("shapeId", match.best().candidate().shapeId(), "scope", SCOPE));
            return;
        }
        for (RuleBundle bundle : bundles) {
            List<ParameterMapping> mappings = parameterMapper.map(bundle, alignments);
            boolean complete = parameterMapper.complete(bundle, mappings);
            ControlCheck controls = controlEvaluator.evaluate(table, bundle, alignments);
            GateDecision decision = gateEvaluator.evaluate(request.build().status(), true, route, lineage, match,
                    bundle, complete, controls);
            long proposalPk = writer.insertProposal(runDocumentId, matchPk, table, route, lineage, match, bundle,
                    mappings, controls, decision);
            counts.proposals++;
            for (ParameterMapping mapping : mappings) {
                writer.insertParameterMapping(runDocumentId, proposalPk, mapping);
                counts.parameterMappings++;
            }
            for (ControlProposal proposal : controls.proposals()) {
                writer.insertControlProposal(runDocumentId, proposalPk, proposal);
                counts.controlProposals++;
            }
            for (GateResult gate : decision.gates()) {
                writer.insertGate(runDocumentId, matchPk, proposalPk, gate);
            }
        }
    }

    private static CorpusCorroboration corroborate(MatchResult parentMatch, MatchResult corpusMatch) {
        String parentShape = parentMatch.best() == null ? null : parentMatch.best().candidate().shapeId();
        String corpusShape = corpusMatch.best() == null ? null : corpusMatch.best().candidate().shapeId();
        String status;
        if (parentShape != null && corpusMatch.matched() && parentShape.equals(corpusShape)) {
            status = "CONFIRMED";
        } else if (corpusMatch.best() != null && corpusMatch.best().score() >= 0.70) {
            status = "CONFLICTING";
        } else {
            status = "ABSENT";
        }
        return new CorpusCorroboration(status, parentShape, corpusShape,
                corpusMatch.best() == null ? null : corpusMatch.best().score(),
                corpusMatch.best() == null ? null : corpusMatch.margin(),
                map("independentParentExcluded", true,
                        "parentDecision", parentMatch.decision(),
                        "corpusDecision", corpusMatch.decision()));
    }

    private static DirectDecision directDecision(DirectTableWork work, boolean complete, boolean controlRequired,
            boolean controlCreationRequired, DirectRuleEligibilityEvaluator.Evidence eligibility) {
        List<GateResult> gates = new ArrayList<>();
        gates.add(new GateResult("EXPLICIT_PARENT", "PASS", "INFO",
                "A human-selected parent document was resolved", map("passed", true)));
        boolean tableMapped = work == null || work.parentMatch().matched();
        gates.add(new GateResult("PARENT_TABLE_MATCH", tableMapped ? "PASS" : "FAIL",
                tableMapped ? "INFO" : "BLOCKING",
                work == null ? "Document-level rule has no primary table"
                        : tableMapped ? "Target table matched inside the selected parent"
                        : "Selected-parent table match is ambiguous or below threshold",
                map("passed", tableMapped)));
        gates.add(new GateResult("COMPLETE_PARAMETER_MAPPING", complete ? "PASS" : "FAIL",
                complete ? "INFO" : "BLOCKING",
                complete ? "Every ordered parent parameter was mapped or preserved"
                        : "At least one parent parameter could not be mapped",
                map("passed", complete)));
        gates.add(new GateResult("CONTROL_RECONSTRUCTION",
                !controlRequired ? "NOT_REQUIRED" : controlCreationRequired ? "REVIEW" : "PASS",
                controlCreationRequired ? "REVIEW" : "INFO",
                !controlRequired
                        ? "This rule has no control-bearing parameter; reconstruction does not apply"
                        : controlCreationRequired
                        ? "The clean target has no control; recreate it only after cell mapping is reviewed"
                        : "Every control required by this rule is already compatible",
                map("controlRequired", controlRequired,
                        "controlCreationRequired", controlCreationRequired)));
        String corroboration = work == null ? "ABSENT" : work.corroboration().status();
        gates.add(new GateResult("CORPUS_CORROBORATION",
                "CONFIRMED".equals(corroboration) ? "PASS" : "FAIL",
                "CONFLICTING".equals(corroboration) ? "BLOCKING" : "INFO",
                "KB corpus corroboration is " + corroboration,
                map("status", corroboration)));
        gates.add(new GateResult("RULE_ELIGIBILITY",
                eligibility.publishedEligible() ? "PASS" : "FAIL",
                eligibility.publishedEligible() ? "INFO" : "REVIEW",
                eligibility.eligibilityClass() == null ? "No published rule eligibility exists"
                        : "Published rule eligibility is " + eligibility.eligibilityClass(),
                eligibility.details()));
        gates.add(new GateResult("SAME_RULE_CORROBORATION",
                eligibility.sameRuleCorroborated() ? "PASS" : "FAIL",
                eligibility.sameRuleCorroborated() ? "INFO" : "REVIEW",
                eligibility.sameRuleCorroborated()
                        ? "The same rule and complete recipe occur on this shape in other eligible KB documents"
                        : "Too few other KB documents contain this exact rule on the same table shape with a complete, consistent parameter recipe",
                eligibility.details()));
        Outcome outcome;
        if (!complete) outcome = Outcome.ABSTAIN;
        else if ("CONFLICTING".equals(eligibility.status())) outcome = Outcome.ABSTAIN;
        else if (controlCreationRequired || !tableMapped || !"CONFIRMED".equals(corroboration)
                || !eligibility.automaticSupport())
            outcome = Outcome.HUMAN_REVIEW;
        else outcome = Outcome.VALIDATED_TRANSFER;
        double confidence = work == null || work.parentMatch().best() == null ? 0.5
                : work.parentMatch().best().score();
        String rationale = switch (outcome) {
            case VALIDATED_TRANSFER -> "Direct source mapping is complete and corroborated by the Knowledge Base.";
            case HUMAN_REVIEW -> "Direct source evidence is usable but table ambiguity or KB support requires review.";
            case ABSTAIN -> "At least one required parent parameter is unresolved.";
            case FALLBACK_TO_EXISTING_TIERS -> "No usable direct-parent rule mapping exists.";
        };
        return new DirectDecision(outcome, confidence, complete, List.copyOf(gates), rationale, eligibility);
    }

    private static Map<String, Object> finalAlignmentEvidence(DocumentAlignmentPlanner.TableAlignment alignment) {
        DocumentAlignmentPlanner.ObjectMap objects = alignment.objects();
        TargetTable target = alignment.target();
        ScoredCandidate selected = alignment.match().best();
        List<Map<String, Object>> rowMap = new ArrayList<>();
        objects.rows().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                rowMap.add(map("sourceRow", entry.getKey(), "targetRowId", entry.getValue().id(),
                        "score", objects.scores().getOrDefault("R" + entry.getKey(), 0.0))));
        return map("method", "GLOBAL_MONOTONE_ONE_TO_ONE",
                "targetTableOrdinal", target.ordinal(),
                "historicalTableOrdinal", selected == null ? null : selected.candidate().sourceTableOrdinal(),
                "targetRows", target.rows().size(),
                "historicalRows", objects.sourceRowCount(),
                "alignedRows", objects.rows().size(),
                "targetCells", target.rows().stream().mapToInt(row -> row.cells().size()).sum(),
                "historicalCells", objects.sourceCellCount(),
                "alignedCells", objects.cells().size(),
                "rowMap", rowMap);
    }

    private static final class Counts {
        long tables;
        long proposals;
        long alignments;
        long parameterMappings;
        long controlProposals;
    }
}
