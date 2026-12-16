package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ScoredCandidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.jaccard;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.sha256Text;

import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purpose: scores candidate shapes for a target table and applies the score threshold and ambiguity margin.
 * Place: copied from the Studio's TableMatcher; the pair scorer is also used by the document alignment.
 * Verification: TableMatcherTest.
 */
final class TableMatcher {

    private static final Pattern ROW_COUNT = Pattern.compile("rows=(\\d+)");

    MatchResult match(TargetTable target, List<Candidate> candidates,
            double minimumScore, double minimumMargin, int maximumCandidates) {
        List<ScoredCandidate> scored = new ArrayList<>();
        for (Candidate candidate : candidates) scored.add(scoreCandidate(target, candidate));
        scored.sort(Comparator.comparingDouble(ScoredCandidate::score).reversed()
                .thenComparingInt(row -> row.candidate().sourceTableOrdinal() == target.ordinal() ? 0 : 1)
                .thenComparingInt(row -> Math.abs(row.candidate().sourceTableOrdinal() - target.ordinal()))
                .thenComparing(row -> row.candidate().shapeId())
                .thenComparingLong(row -> row.candidate().sourceTableObjectPk()));
        ScoredCandidate best = scored.isEmpty() ? null : scored.get(0);
        ScoredCandidate second = scored.size() < 2 ? null : scored.get(1);
        double margin = best == null ? 0.0 : second == null ? best.score() : best.score() - second.score();
        boolean exact = best != null && (target.normalizedSignature().equals(
                best.candidate().normalizedSignature())
                || alternateNormalizedSignature(target).equals(best.candidate().normalizedSignature()));
        String decision;
        if (best == null || best.score() < Math.min(0.70, minimumScore)) decision = "NO_MATCH";
        else if (best.score() >= minimumScore && (margin >= minimumMargin || exact)) decision = "MATCHED";
        else decision = "AMBIGUOUS";
        List<ScoredCandidate> top = scored.stream().limit(Math.max(1, maximumCandidates)).toList();
        Map<String, Object> evidence = map(
                "minimumScore", minimumScore,
                "minimumMargin", minimumMargin,
                "exactNormalizedSignature", exact,
                "candidateCount", scored.size(),
                "topCandidates", top.stream().map(TableMatcher::candidateEvidence).toList());
        return new MatchResult(decision, best, second, margin, top, evidence);
    }

    /** The deterministic pair score, so the document-level alignment uses the exact runtime scorer. */
    ScoredCandidate scoreCandidate(TargetTable target, Candidate candidate) {
        boolean exact = target.normalizedSignature().equals(candidate.normalizedSignature())
                || alternateNormalizedSignature(target).equals(candidate.normalizedSignature());
        double structure = structuralSimilarity(target.structuralSignature(), candidate.structuralSignature());
        double header = jaccard(target.headerSignature(), candidate.headerSignature());
        boolean targetControlFree = "none".equals(target.controlSignature());
        double control = target.controlSignature().equals(candidate.controlSignature())
                || candidate.controlSignature().equals(target.alternateControlSignature()) ? 1.0
                : targetControlFree && "none".equals(candidate.controlSignature()) ? 1.0 : 0.0;
        double hierarchy = target.hierarchySignature().equals(candidate.hierarchySignature()) ? 1.0 : 0.0;
        double text = candidate.textSignature() != null
                && candidate.textSignature().equals(target.textSignature()) ? 1.0 : 0.0;
        double score;
        if (exact) score = 1.0;
        else if (targetControlFree) {
            // Clean targets omit controls on purpose; their absence is reconstruction work, not table dissimilarity.
            score = (0.40 * structure + 0.25 * header + 0.10 * hierarchy + 0.10 * text) / 0.85;
        } else {
            score = 0.40 * structure + 0.25 * header + 0.15 * control
                    + 0.10 * hierarchy + 0.10 * text;
        }
        Map<String, Double> components = new LinkedHashMap<>();
        components.put("structure", structure);
        components.put("header", header);
        components.put("controls", targetControlFree ? -1.0 : control);
        components.put("hierarchy", hierarchy);
        components.put("exactText", text);
        components.put("exactShape", exact ? 1.0 : 0.0);
        return new ScoredCandidate(candidate, Math.min(1.0, score), components);
    }

    private static String alternateNormalizedSignature(TargetTable target) {
        if (target.alternateControlSignature() == null) return "";
        return "sha256:" + sha256Text(target.structuralSignature() + "\n"
                + target.headerSignature() + "\n" + target.alternateControlSignature() + "\n"
                + target.hierarchySignature());
    }

    private static double structuralSimilarity(String left, String right) {
        if (left.equals(right)) return 1.0;
        int a = rows(left);
        int b = rows(right);
        if (a == 0 || b == 0) return 0.0;
        double rowRatio = (double) Math.min(a, b) / Math.max(a, b);
        String leftCells = left.replaceFirst("^rows=\\d+;", "");
        String rightCells = right.replaceFirst("^rows=\\d+;", "");
        return 0.60 * rowRatio + 0.40 * jaccard(leftCells, rightCells);
    }

    private static int rows(String signature) {
        Matcher matcher = ROW_COUNT.matcher(signature == null ? "" : signature);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    private static Map<String, Object> candidateEvidence(ScoredCandidate row) {
        return map("shapeId", row.candidate().shapeId(), "score", row.score(),
                "sourceForm", row.candidate().sourceFormCode(),
                "sourceTitle", row.candidate().sourceDocumentTitle(),
                "sourceDocumentId", row.candidate().sourceDocumentId(),
                "sourceTable", row.candidate().sourceTableCanonicalId(),
                "sourceTableOrdinal", row.candidate().sourceTableOrdinal(),
                "components", row.components());
    }
}
