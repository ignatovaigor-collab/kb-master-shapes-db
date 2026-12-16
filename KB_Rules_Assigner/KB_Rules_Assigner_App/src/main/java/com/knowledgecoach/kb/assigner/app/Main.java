package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Set;

/**
 * Purpose: command line of KB_Rules_Assigner: KB and run DB checks, the three stages and the CMS export.
 * Place: the shaded jar's main class; the commands assign and chain will call the stages in one go.
 * Contract: run() returns 0 on success, 1 on a failed check or invalid argument, 2 for a missing or unknown command.
 * Verification: MainTest.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0])) {
            usage(args.length == 0 ? err : out);
            return args.length == 0 ? 2 : 0;
        }
        try {
            return switch (args[0]) {
                case "check-kb" -> checkKb(Options.parse(args, Set.of("--kb-db", "--build"), Set.of()), out);
                case "init-run-db" -> initRunDb(Options.parse(args, Set.of("--run-db"), Set.of()), out);
                case "select-parent" -> SelectParentCommand.run(
                        Options.parse(args, SelectParentCommand.VALUE_OPTIONS, SelectParentCommand.FLAG_OPTIONS), out);
                case "select-parents" -> SelectParentsCommand.run(
                        Options.parse(args, SelectParentsCommand.VALUE_OPTIONS, SelectParentsCommand.FLAG_OPTIONS), out);
                case "match-rules" -> MatchRulesCommand.run(
                        Options.parse(args, MatchRulesCommand.VALUE_OPTIONS, Set.of()), out);
                case "judge" -> JudgeCommand.run(
                        Options.parse(args, JudgeCommand.VALUE_OPTIONS, JudgeCommand.FLAG_OPTIONS), out);
                case "extend" -> ExtendCommand.run(
                        Options.parse(args, ExtendCommand.VALUE_OPTIONS, ExtendCommand.FLAG_OPTIONS), out);
                case "suggest" -> SuggestCommand.run(
                        Options.parse(args, SuggestCommand.VALUE_OPTIONS, SuggestCommand.FLAG_OPTIONS), out);
                case "consolidate" -> ConsolidateCommand.run(
                        Options.parse(args, ConsolidateCommand.VALUE_OPTIONS, Set.of()), out);
                case "markup" -> MarkupCommand.run(
                        Options.parse(args, MarkupCommand.VALUE_OPTIONS, MarkupCommand.FLAG_OPTIONS), out);
                case "export-cms" -> ExportCmsCommand.run(
                        Options.parse(args, ExportCmsCommand.VALUE_OPTIONS, Set.of()), out);
                case "purge-runs" -> PurgeRunsCommand.run(
                        Options.parse(args, PurgeRunsCommand.VALUE_OPTIONS, PurgeRunsCommand.FLAG_OPTIONS), out);
                case "check-instructions" -> CheckInstructionsCommand.run(
                        Options.parse(args, CheckInstructionsCommand.VALUE_OPTIONS, Set.of()), out);
                default -> {
                    err.println("Unknown command: " + args[0]);
                    usage(err);
                    yield 2;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            err.println("Failed: " + e);
            return 1;
        }
    }

    private static int checkKb(Options options, PrintStream out) throws Exception {
        KbDatabase kb = KbDatabase.open(Path.of(options.required("--kb-db")));
        out.println("KB database: " + kb.file());
        out.println("Schema version: " + kb.schemaVersion() + " (supported "
                + KbDatabase.MIN_SCHEMA_VERSION + ".." + KbDatabase.MAX_SCHEMA_VERSION + ")");
        for (KbDatabase.BuildInfo build : kb.builds()) {
            out.println("Build " + build.buildId() + "  status " + build.status() + "  active " + build.active());
        }
        KbDatabase.BuildInfo chosen = kb.requireBuild(options.get("--build"));
        out.println("Selected build: " + chosen.buildId() + (chosen.shadowOnly() ? " (shadow runs only)" : ""));
        return 0;
    }

    private static int initRunDb(Options options, PrintStream out) throws Exception {
        RunDatabase run = RunDatabase.open(Path.of(options.required("--run-db")));
        RunDatabase.Verification v = run.verify();
        out.println("Run database: " + run.file());
        out.println("Schema version: " + v.schemaVersion() + " of " + v.expectedSchemaVersion());
        out.println("Integrity: " + v.integrity());
        if (!v.missingTables().isEmpty()) out.println("Missing tables: " + v.missingTables());
        if (!v.missingIndexes().isEmpty()) out.println("Missing indexes: " + v.missingIndexes());
        if (!v.migrationProblems().isEmpty()) out.println("Migration problems: " + v.migrationProblems());
        if (!v.crossFileReferences().isEmpty()) out.println("References outside this file: " + v.crossFileReferences());
        if (!v.foreignKeyErrors().isEmpty()) out.println("Foreign key errors: " + v.foreignKeyErrors());
        out.println(v.valid() ? "OK" : "NOT VALID");
        return v.valid() ? 0 : 1;
    }

    private static void usage(PrintStream out) {
        out.println("""
                Usage: java -jar kb-rules-assigner.jar <command> [options]
                  check-kb       --kb-db <file> [--build <id>]   open the KB read-only and check schema version and build
                  init-run-db    --run-db <file>                 create or migrate the run database and verify it
                  select-parent  --kb-db <file> --target <X_enriched.json> [--build <id>] [--config <file>] [--top <n>]
                                 [--out-dir <dir>] [--confirm <doc id|form code> | --confirm-top | --no-valid-parent]
                                 [--analyst <name> --rationale <text>]
                                 rank KB parents for a target and write its parent decision
                                 (RECOMMENDED unless an analyst confirms or declares no valid parent)
                  select-parents --kb-db <file> --targets <json file> [--build <id>] [--config <file>]
                                 [--confirm-top --analyst <name> --rationale <text>]
                                 select-parent for many targets with one KB load: the JSON file is an array of
                                 {"target": "<X_enriched.json>", "outDir": "<dir>"}; one RESULT line is printed per target
                  match-rules    --kb-db <file> --target <X_enriched.json> --parent-decision <file> [--build <id>]
                                 [--run-db <file>] [--run-id <id>] [--min-score <0..1>] [--min-margin <0..1>]
                                 [--max-candidates <n>] [--siblings <file>] [--foreign-min-score <0..1>]
                                 place the parent's rules on the target (no LLM) and record the run in the run database;
                                 with --siblings (the title's documents with their confirmed KB parent) a reference into
                                 another KB form is looked up in the title's new edition of that form
                  judge          --kb-db <file> --run-db <file> --run-id <id> --target <X_enriched.json> [--build <id>]
                                 [--packets-only] [--out-dir <dir>] [--rule-catalog <file>] --rule-cards <file>
                                 [--config <file>] [--package-name <text>] [--prompt-file <file> --prompt-version <label>]
                                 LLM pass 1: build the packets of a run and let the model judge each placement
                                 (--packets-only writes the packets and makes no model call; --prompt-file replaces the
                                 built-in system prompt text, the output schema stays the built-in one)
                  extend         --run-db <file> --run-id <id> [--job <placement job>] [--packets-only] [--out-dir <dir>]
                                 [--config <file>] [--density <0..1>] [--min-kb-rows <n>] [--package-name <text>]
                                 [--prompt-file <file> --prompt-version <label>]
                                 LLM pass 2: ask whether a rule placed on some rows of a table also belongs on its other rows
                  suggest        --run-db <file> --run-id <id> --target <X_enriched.json> [--job <placement job>] [--packets-only]
                                 [--out-dir <dir>] [--rule-catalog <file>] --rule-cards <file> [--config <file>]
                                 [--min-confidence <HIGH|MEDIUM|LOW>] [--package-name <text>]
                                 [--rule-families <file>] [--offer-gated]
                                 [--prompt-file <file> --prompt-version <label>]
                                 LLM pass 3: suggest rule types the parent path did not use, table by table (advisory only;
                                 --rule-families skips rules a placed partner covers; --offer-gated also offers the LOW and
                                 NONE cards, each only with a quoted author comment)
                  consolidate    --run-db <file> --run-id <id> [--placement-job <id>] [--extension-job <id>] [--suggestion-job <id>]
                                 [--rule-mapping <file>] [--extension-confidence <HIGH|MEDIUM|LOW>] [--out-dir <dir>]
                                 [--markup-controls-confidence <HIGH|MEDIUM>]
                                 [--kb-db <file>] [--target <X_enriched.json>]
                                 merge pass 1 and pass 2 into one result with review lanes (pass 2 applied at HIGH only);
                                 with --kb-db the KB source rules of the applied items are stored in the run database;
                                 with --target each pass 1 item also shows whether the model and the engine agree
                  markup         --run-db <file> --run-id <id> --kb-db <file> --target <X_enriched.json> [--build <id>]
                                 [same merge options as consolidate] [--packets-only] [--out-dir <dir>] [--config <file>]
                                 [--package-name <text>] [--prompt-file <file> --prompt-version <label>]
                                 LLM pass 4: which target cells need an input control and which rows are child rows
                                 (stored as a job; consolidate and export-cms apply the entries at the policy and the
                                 KB drop-downs they copy are stored in the run database)
                  export-cms     --run-db <file> --run-id <id> --html <clean target .html> [--metadata <.xml>] [--kb-db <file>]
                                 [--siblings <file>] [same options as consolidate]
                                 write the KC CMS import file: the target HTML with the applied rules in its rules script,
                                 and the applied markup (controls in empty cells, parents on rows) when the run has a markup job;
                                 the source rules come from the run's stored copy, else from --kb-db (which stores them)
                  purge-runs     --run-db <file> (--run-id <id> | --run-prefix <text>) [--dry-run] [--vacuum]
                                 delete whole runs with their model jobs, decisions and stored source rules
                                 (a prefix takes every run whose id starts with it; a blank id or prefix is refused)
                  check-instructions --rule-cards <file> [--rule-catalog <file>] [--prompt-placement <file>]
                                 [--prompt-extension <file>] [--prompt-suggestion <file>] [--prompt-markup <file>]
                                 check maintained rule cards and prompt texts without a model call; prints a RESULT line
                """);
    }
}
