package com.knowledgecoach.kb.assigner.rulematcher;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Objects;

/**
 * Purpose: everything one matcher run needs: the KB, the build, the run database, the target and the parent decision.
 * Place: built by the command line; {@link RuleMatcher} reads it. The Studio's holdout options are not carried over.
 * Contract: runId may be null (a UTC timestamp then); it holds letters, digits, '.', '_', '-'. siblings may be null.
 * noParentLevel: 1 hides the form's editions, 2 also its code prefix. foreignMinimumScore: bar for resolved cells.
 */
public record MatchRequest(
        KbDatabase kb, KbDatabase.BuildInfo build, RunDatabase runDatabase, Path targetFile,
        ParentDecision parentDecision, String runId, double minimumScore, double minimumMargin,
        int maximumCandidates, Clock clock, int noParentLevel, SiblingIndex siblings, double foreignMinimumScore) {

    public static final double DEFAULT_MINIMUM_SCORE = 0.90;
    public static final double DEFAULT_MINIMUM_MARGIN = 0.08;
    public static final int DEFAULT_MAXIMUM_CANDIDATES = 5;
    public static final double DEFAULT_FOREIGN_MINIMUM_SCORE = 0.85;

    public MatchRequest {
        Objects.requireNonNull(kb, "kb");
        Objects.requireNonNull(build, "build");
        Objects.requireNonNull(runDatabase, "runDatabase");
        Objects.requireNonNull(targetFile, "targetFile");
        Objects.requireNonNull(parentDecision, "parentDecision");
        Objects.requireNonNull(clock, "clock");
        if (minimumScore < 0 || minimumScore > 1 || minimumMargin < 0 || minimumMargin > 1) {
            throw new IllegalArgumentException("Scores and margins must be between 0 and 1");
        }
        if (maximumCandidates < 1) throw new IllegalArgumentException("maximumCandidates must be positive");
        if (noParentLevel < 0 || noParentLevel > 2) throw new IllegalArgumentException("noParentLevel must be 0, 1 or 2");
        if (foreignMinimumScore < 0 || foreignMinimumScore > 1) throw new IllegalArgumentException("foreignMinimumScore must be between 0 and 1");
        if (runId != null && !runId.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Run ID may contain only letters, numbers, '.', '_' and '-'");
        }
    }

    public static MatchRequest withDefaults(KbDatabase kb, KbDatabase.BuildInfo build, RunDatabase runDatabase,
            Path targetFile, ParentDecision parentDecision) {
        return new MatchRequest(kb, build, runDatabase, targetFile, parentDecision, null, DEFAULT_MINIMUM_SCORE,
                DEFAULT_MINIMUM_MARGIN, DEFAULT_MAXIMUM_CANDIDATES, Clock.systemUTC(), 0, null, DEFAULT_FOREIGN_MINIMUM_SCORE);
    }

    public MatchRequest withRunId(String id) {
        return new MatchRequest(kb, build, runDatabase, targetFile, parentDecision, id, minimumScore, minimumMargin,
                maximumCandidates, clock, noParentLevel, siblings, foreignMinimumScore);
    }

    public MatchRequest withSiblings(SiblingIndex index, double minimumCellScore) {
        return new MatchRequest(kb, build, runDatabase, targetFile, parentDecision, runId, minimumScore, minimumMargin,
                maximumCandidates, clock, noParentLevel, index, minimumCellScore);
    }

    public boolean corpusOnly() {
        return noParentLevel > 0;
    }

    /** Refuses a decision made on another build, or on a build whose manifest hash is missing or has changed. */
    public static void requireDecisionFitsBuild(ParentDecision decision, KbDatabase.BuildInfo build) {
        if (!decision.kbBuildId().equals(build.buildId())) {
            throw new IllegalArgumentException("The parent decision was made on KB build " + decision.kbBuildId()
                    + " but the run uses " + build.buildId() + "; select the parent again");
        }
        if (decision.kbManifestSha256() == null || !decision.kbManifestSha256().equals(build.sourceManifestSha256())) {
            throw new IllegalArgumentException("The KB build " + decision.kbBuildId()
                    + " has no manifest hash or changed since the parent decision; select the parent again");
        }
    }
}
