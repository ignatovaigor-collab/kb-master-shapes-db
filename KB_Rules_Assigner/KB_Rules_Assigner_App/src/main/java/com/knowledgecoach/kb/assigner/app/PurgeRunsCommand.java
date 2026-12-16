package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.RunPurger;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Purpose: deletes whole runs, by id or by id prefix, from the run database, with their jobs and stored source rules.
 * Place: used by the Studio before a rerun and for its clean-up; it touches no file outside the run database.
 * Contract: a blank id or prefix is refused; --dry-run only counts; --vacuum shrinks the file afterwards.
 * Verification: PurgeRunsCommandTest, RunPurgerTest.
 */
final class PurgeRunsCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--run-db", "--run-id", "--run-prefix");
    static final Set<String> FLAG_OPTIONS = Set.of("--dry-run", "--vacuum");

    private PurgeRunsCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        Path file = Path.of(options.get("--run-db") == null ? JudgeCommand.DEFAULT_RUN_DB : options.get("--run-db"));
        if (!Files.isRegularFile(file)) {
            out.println("No run database at " + file + ": nothing to remove");
            return 0;
        }
        RunPurger.Result result = RunPurger.purge(RunDatabase.open(file), options.get("--run-id"), options.get("--run-prefix"),
                options.flag("--dry-run"), options.flag("--vacuum"));
        out.println((result.dryRun() ? "Would remove " : "Removed ") + result.runs() + " run(s): " + result.jobs() + " model job(s), "
                + result.proposals() + " proposal(s), " + result.decisions() + " decision(s)");
        return 0;
    }
}
