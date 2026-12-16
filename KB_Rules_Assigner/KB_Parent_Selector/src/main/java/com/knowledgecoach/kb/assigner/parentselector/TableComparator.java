package com.knowledgecoach.kb.assigner.parentselector;

import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: scores how well the tables of a target match the tables of one KB document (text, structure, controls).
 * Place: used by {@link ParentRanker}; the arithmetic is the Studio's ReferenceRepository.compareProfiles, kept equal.
 * Contract: tables are paired one to one, best pair first; a pair under 0.45 is not a plausible match.
 * Verification: TableComparatorTest and the parent-ranking parity run.
 */
final class TableComparator {

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "are", "was", "were", "have",
            "has", "had", "not", "but", "you", "your", "our", "their", "into", "its", "any",
            "all", "can", "may", "will", "shall", "of", "to", "in", "on", "or", "a", "an", "is", "be");

    private TableComparator() {}

    /** The overall score is 0.85 x the average pair score + 0.15 x the share of plausible pairs; all values 0..1. */
    record Comparison(double overallScore, int matchedTables, int unmatchedTargetTables, int unmatchedParentTables) {}

    private record Score(double overall, double text, double structure, Double controls) {}

    private record Pair(int targetIndex, int parentIndex, Score score) {}

    static Comparison compare(List<TargetTableProfile> targets, List<KbTableProfile> parents) {
        if (targets.isEmpty() || parents.isEmpty()) return new Comparison(0, 0, targets.size(), parents.size());

        List<Pair> pairs = new ArrayList<>();
        for (int targetIndex = 0; targetIndex < targets.size(); targetIndex++) {
            for (int parentIndex = 0; parentIndex < parents.size(); parentIndex++) {
                pairs.add(new Pair(targetIndex, parentIndex, score(targets.get(targetIndex), parents.get(parentIndex))));
            }
        }
        pairs.sort(Comparator.comparingDouble((Pair pair) -> pair.score.overall).reversed());

        Map<Integer, Pair> selected = new HashMap<>();
        Set<Integer> usedParents = new HashSet<>();
        for (Pair pair : pairs) {
            if (!selected.containsKey(pair.targetIndex) && !usedParents.contains(pair.parentIndex)) {
                selected.put(pair.targetIndex, pair);
                usedParents.add(pair.parentIndex);
            }
        }

        int matched = 0;
        double sum = 0;
        Set<Integer> plausibleParents = new HashSet<>();
        for (int targetIndex = 0; targetIndex < targets.size(); targetIndex++) {
            Pair pair = selected.get(targetIndex);
            if (pair == null) continue;
            if (pair.score.overall >= 0.45) {
                matched++;
                plausibleParents.add(pair.parentIndex);
            }
            sum += pair.score.overall;
        }
        double average = sum / targets.size();
        double coverage = (double) matched / Math.max(targets.size(), parents.size());
        double overall = 0.85 * average + 0.15 * coverage;
        return new Comparison(clamp(overall), matched, targets.size() - matched, parents.size() - plausibleParents.size());
    }

    private static Score score(TargetTableProfile target, KbTableProfile parent) {
        double text = jaccard(tokens(target.normalizedText()), tokens(parent.normalizedText()));
        double structure = (ratio(target.rows(), parent.rows())
                + ratio(target.columns(), parent.columns())
                + ratio(target.cells(), parent.cells())) / 3.0;
        Double controls = null;
        double overall;
        if (target.controls() == 0) {
            overall = (0.58 * text + 0.32 * structure) / 0.90;
        } else {
            controls = ratio(target.controls(), parent.controls());
            overall = 0.58 * text + 0.32 * structure + 0.10 * controls;
        }
        return new Score(clamp(overall), text, structure, controls);
    }

    private static Set<String> tokens(String text) {
        Set<String> result = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return result;
        for (String token : text.split(" ")) {
            if (token.length() >= 3 && !STOP_WORDS.contains(token)) result.add(token);
        }
        return result;
    }

    private static double jaccard(Set<String> left, Set<String> right) {
        if (left.isEmpty() && right.isEmpty()) return 1;
        if (left.isEmpty() || right.isEmpty()) return 0;
        Set<String> intersection = new HashSet<>(left);
        intersection.retainAll(right);
        Set<String> union = new HashSet<>(left);
        union.addAll(right);
        return (double) intersection.size() / union.size();
    }

    private static double ratio(int left, int right) {
        if (left == 0 && right == 0) return 1;
        if (left == 0 || right == 0) return 0;
        return (double) Math.min(left, right) / Math.max(left, right);
    }

    static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }
}
