package com.knowledgecoach.kb.assigner.rulematcher;

import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.common.target.TargetRow;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.LineageResolution;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Purpose: finds, for a parameter that points into another KB form, the same cell in this title's edition of it.
 * Place: run by RuleMatcher after the parameter mapping; that edition is the title document whose parent is the form.
 * Contract: only RESOLVED is safe to write; every other status (see Status) keeps the KB reference. Reads the KB only.
 * Verification: ForeignReferenceTest.
 */
final class ForeignReferenceResolver {

    /** How far a reference got; LOW_SCORE and NOT_ALIGNED mean the sibling exists but its cell cannot be trusted. */
    static final class Status {
        static final String RESOLVED = "RESOLVED";
        static final String LOW_SCORE = "LOW_SCORE";
        static final String AMBIGUOUS = "AMBIGUOUS";
        static final String NOT_ALIGNED = "NOT_ALIGNED";
        static final String NO_SIBLING = "NO_SIBLING";
        static final String NOT_IN_KB = "NOT_IN_KB";

        private Status() {}
    }

    /** A reference as the KB rule holds it: the other form's landlord and object id, and where that object sits there. */
    record Reference(String kbLandlord, String kbObjectId, long kbDocumentId, Integer table, Integer row, Integer cell,
            String objectType, Set<String> roles) {}

    record Resolution(Reference reference, String kbFormCode, String status, String siblingCode, String siblingObjectId,
            Integer siblingTable, Integer siblingRow, Integer siblingCell, Double score, String detail) {}

    private final SiblingIndex siblings;
    private final double minimumCellScore;
    private final double tableMinimumScore;
    private final double tableMinimumMargin;
    private final int maximumCandidates;
    private final LineageResolver lineageResolver = new LineageResolver();
    private final TableCandidateRetriever candidateRetriever = new TableCandidateRetriever();
    private final TableMatcher tableMatcher = new TableMatcher();
    private final DocumentAlignmentPlanner planner = new DocumentAlignmentPlanner();
    private final Map<String, Aligned> aligned = new HashMap<>();

    ForeignReferenceResolver(SiblingIndex siblings, double minimumCellScore, double tableMinimumScore,
            double tableMinimumMargin, int maximumCandidates) {
        this.siblings = siblings == null ? SiblingIndex.EMPTY : siblings;
        this.minimumCellScore = minimumCellScore;
        this.tableMinimumScore = tableMinimumScore;
        this.tableMinimumMargin = tableMinimumMargin;
        this.maximumCandidates = maximumCandidates;
    }

    /** The alignment of one sibling with the KB form it descends from, or why there is none. */
    private record Aligned(DocumentAlignmentPlanner.Plan plan, String problem) {}

    List<Resolution> resolve(Connection kb, String buildId, String targetCode, Collection<Reference> references) throws Exception {
        List<Resolution> out = new ArrayList<>();
        for (Reference reference : references) out.add(resolve(kb, buildId, targetCode, reference));
        return out;
    }

    private Resolution resolve(Connection kb, String buildId, String targetCode, Reference ref) throws Exception {
        String[] form = formOf(kb, buildId, ref.kbDocumentId());
        if (form == null) return end(ref, null, Status.NOT_IN_KB, "The referenced KB document " + ref.kbDocumentId() + " is not in the build");
        if (ref.table() == null) return end(ref, form[0], Status.NOT_IN_KB, "The referenced object has no table coordinates in " + form[0]);
        List<SiblingIndex.Sibling> candidates = siblings.ofParent(ref.kbDocumentId()).stream()
                .filter(s -> !s.code().equalsIgnoreCase(targetCode)).toList();
        if (candidates.isEmpty()) return end(ref, form[0], Status.NO_SIBLING, "No document of the title has " + form[0] + " as its parent");
        if (candidates.size() > 1) {
            return end(ref, form[0], Status.AMBIGUOUS, "Several documents have " + form[0] + " as their parent: "
                    + candidates.stream().map(SiblingIndex.Sibling::code).collect(Collectors.joining(", ")));
        }
        SiblingIndex.Sibling sibling = candidates.get(0);
        Aligned alignment = align(kb, buildId, sibling, ref.kbDocumentId(), form[1]);
        if (alignment.plan() == null) return end(ref, form[0], sibling, Status.NOT_ALIGNED, alignment.problem());

        DocumentAlignmentPlanner.TableAlignment table = null;
        for (DocumentAlignmentPlanner.TableAlignment candidate : alignment.plan().tables()) {
            if (candidate.match().best() != null && candidate.match().best().candidate().sourceTableOrdinal() == ref.table()
                    && !"NO_MATCH".equals(candidate.match().decision())) {
                table = candidate;
                break;
            }
        }
        if (table == null) return end(ref, form[0], sibling, Status.NOT_ALIGNED, "No table of " + sibling.code() + " matches table " + ref.table() + " of " + form[0]);
        return cellOf(ref, form[0], sibling, table);
    }

    private Resolution cellOf(Reference ref, String formCode, SiblingIndex.Sibling sibling, DocumentAlignmentPlanner.TableAlignment table) {
        TargetTable target = table.target();
        DocumentAlignmentPlanner.ObjectMap objects = table.objects();
        String objectId;
        Integer row = null, cell = null;
        if (ref.cell() != null && ref.row() != null) {
            TargetCell found = objects.cells().get(ref.row() + ":" + ref.cell());
            objectId = found == null ? null : found.id();
            if (found != null) {
                row = found.rowOrdinal();
                cell = found.cellOrdinal();
            }
        } else if (ref.row() != null) {
            TargetRow found = objects.rows().get(ref.row());
            objectId = found == null ? null : found.id();
            if (found != null) row = found.ordinal();
        } else {
            objectId = target.id();
        }
        if (objectId == null) {
            return end(ref, formCode, sibling, Status.NOT_ALIGNED, "No object of " + sibling.code() + " corresponds to the referenced "
                    + (ref.cell() != null ? "cell" : "row") + " of " + formCode);
        }
        double score = objects.score(ref.row(), ref.cell());
        String status = score >= minimumCellScore ? Status.RESOLVED : Status.LOW_SCORE;
        return new Resolution(ref, formCode, status, sibling.code(), objectId, target.ordinal(), row, cell, score,
                status.equals(Status.RESOLVED) ? null : "The match score " + String.format(java.util.Locale.ROOT, "%.2f", score)
                        + " is below " + String.format(java.util.Locale.ROOT, "%.2f", minimumCellScore));
    }

    private Aligned align(Connection kb, String buildId, SiblingIndex.Sibling sibling, long kbDocumentId, String kbTitle) throws Exception {
        String key = sibling.code() + "|" + kbDocumentId;
        Aligned cached = aligned.get(key);
        if (cached != null) return cached;
        Aligned result;
        if (sibling.target() == null || !Files.isRegularFile(Path.of(sibling.target()))) {
            result = new Aligned(null, "The target file of " + sibling.code() + " is not available");
        } else {
            try {
                TargetDocument document = TargetDocumentLoader.load(Path.of(sibling.target()), kbTitle);
                LineageResolution lineage = lineageResolver.resolve(kb, buildId, sibling.code(), kbDocumentId);
                List<MatchSupport.Candidate> candidates = candidateRetriever.retrieveDirectParent(kb, buildId, document, lineage);
                result = candidates.isEmpty()
                        ? new Aligned(null, "The KB form has no table occurrences to align " + sibling.code() + " with")
                        : new Aligned(planner.plan(kb, buildId, document, candidates, tableMatcher, tableMinimumScore,
                                tableMinimumMargin, maximumCandidates), null);
            } catch (Exception e) {
                result = new Aligned(null, "The target of " + sibling.code() + " could not be aligned: " + e.getMessage());
            }
        }
        aligned.put(key, result);
        return result;
    }

    private static String[] formOf(Connection kb, String buildId, long documentId) throws Exception {
        try (PreparedStatement statement = kb.prepareStatement(
                "SELECT form_code, source_title FROM ref_document WHERE build_id=? AND document_id=?")) {
            statement.setString(1, buildId);
            statement.setLong(2, documentId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? new String[] {rows.getString(1), rows.getString(2)} : null;
            }
        }
    }

    private static Resolution end(Reference ref, String formCode, String status, String detail) {
        return new Resolution(ref, formCode, status, null, null, null, null, null, null, detail);
    }

    private static Resolution end(Reference ref, String formCode, SiblingIndex.Sibling sibling, String status, String detail) {
        return new Resolution(ref, formCode, status, sibling.code(), null, null, null, null, null, detail);
    }
}
