package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SourceControls;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.AzureChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementRunner;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.LlmSettings;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PassSpec;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import com.knowledgecoach.kb.assigner.rulematcher.markup.MarkupConfig;
import com.knowledgecoach.kb.assigner.rulematcher.markup.MarkupPacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.markup.MarkupValidator;
import com.knowledgecoach.kb.assigner.rulematcher.markup.PlacedRules;
import com.knowledgecoach.kb.assigner.rulematcher.packet.KbTableMarkup;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PlacementReader;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: LLM pass 4 on the command line: ask the model which target cells need a control and which rows are children.
 * Place: reads the run's pass 1 and 2 jobs (merged in memory); after a finished job it stores the KB drop-downs copied.
 * Contract: stores a MARKUP job only; consolidate and export-cms apply its entries; the key is never printed.
 * Verification: MarkupCommandTest.
 */
final class MarkupCommand {

    static final Set<String> VALUE_OPTIONS = withExtra(ConsolidateCommand.VALUE_OPTIONS, "--build", "--config", "--package-name",
            "--prompt-file", "--prompt-version");
    static final Set<String> FLAG_OPTIONS = Set.of("--packets-only");

    private MarkupCommand() {}

    private static Set<String> withExtra(Set<String> base, String... extra) {
        Set<String> all = new HashSet<>(base);
        all.addAll(List.of(extra));
        return Set.copyOf(all);
    }

    static int run(Options options, PrintStream out) throws Exception {
        return run(options, out, null);
    }

    /** The client is injectable for tests; null means the Azure client built from the settings. */
    static int run(Options options, PrintStream out, ChatClient injected) throws Exception {
        String runId = options.required("--run-id");
        Path kbFile = JudgeCommand.existing(options.required("--kb-db"), "KB database");
        Path target = JudgeCommand.existing(options.required("--target"), "Target file");
        Path runDbFile = ConsolidateCommand.runDbFile(options);
        if (!Files.isRegularFile(runDbFile)) throw new IllegalArgumentException("Run database not found: " + runDbFile);

        ObjectMapper mapper = new ObjectMapper();
        KbDatabase kb = KbDatabase.open(kbFile);
        KbDatabase.BuildInfo build = kb.requireBuild(options.get("--build"));
        RunDatabase runDatabase = RunDatabase.open(runDbFile);
        RunView view;
        try (Connection connection = runDatabase.connect()) {
            view = new PlacementReader(mapper).read(connection, runId);
            JudgeCommand.requireSameBuild(connection, view, build);
        }
        String targetCode = TargetDocumentLoader.load(target, "Target package").documentCode();
        if (!targetCode.equalsIgnoreCase(view.targetCode())) {
            throw new IllegalArgumentException("The run is for " + view.targetCode() + " but the target file is " + targetCode);
        }

        ObjectNode consolidated = ConsolidateCommand.consolidate(options, mapper, false);
        String placementJob = consolidated.path("placementJobId").asText();
        JudgementStore store = new JudgementStore(runDatabase, mapper);
        Map<Integer, PlacedRules.ForTable> placed = PlacedRules.byTable(consolidated.path("items"),
                store.chunkPackets(placementJob, view.targetCode()), mapper);
        TargetFacts facts = TargetFacts.load(target, mapper);
        out.println("Run " + runId + ": target " + view.targetCode() + ", parent document " + view.parentDocumentId()
                + ", KB build " + build.buildId() + ", placement job " + placementJob);
        List<Integer> uncovered = new ArrayList<>();
        for (int t = 1; t <= facts.tableCount(); t++) if (!placed.containsKey(t)) uncovered.add(t);
        out.println("Tables with applied placements: " + placed.keySet() + "; without (not sent): " + uncovered);

        try (Connection kbConnection = kb.connect()) {
            KbTableMarkup markup = new KbTableMarkup(kbConnection, view.buildId(), view.parentDocumentId(), mapper);
            MarkupPacketSource packets = new MarkupPacketSource(facts, placed, markup::table, MarkupConfig.DEFAULT);
            if (!packets.skippedTables().isEmpty()) out.println("Placed tables with no row to judge (skipped): " + packets.skippedTables());

            if (options.flag("--packets-only")) {
                List<PacketSource.Chunk> chunks = packets.chunks(view.targetCode(), view);
                Path dir = Path.of(options.get("--out-dir") == null ? JudgeCommand.DEFAULT_OUT_DIR : options.get("--out-dir"))
                        .resolve(runId).resolve("markup");
                Files.createDirectories(dir);
                for (PacketSource.Chunk chunk : chunks) Files.writeString(dir.resolve(chunk.name() + ".json"), chunk.packet().toString());
                out.println("Packets: " + chunks.size() + " window(s) written to " + dir.toAbsolutePath().normalize());
                return 0;
            }

            LlmSettings settings = LlmSettings.load(Path.of(options.get("--config") == null ? LlmSettings.DEFAULT_FILE : options.get("--config")));
            ChatClient client = injected;
            if (client == null) {
                if (!settings.configured()) {
                    throw new IllegalStateException("Azure OpenAI is not configured: set endpoint and apiKey in "
                            + LlmSettings.DEFAULT_FILE + " or the variables AZURE_OPENAI_ENDPOINT and AZURE_OPENAI_API_KEY");
                }
                settings.requireSecureEndpoint();
                client = new AzureChatClient(settings, mapper);
            }
            out.println("Model " + settings.model() + ", reasoning effort " + settings.reasoningEffort() + ", " + settings.workers() + " worker(s)");
            JudgementRunner runner = new JudgementRunner(store, settings, client, PromptOverride.apply(options, PromptCatalog.markup(mapper)),
                    PassSpec.MARKUP, new MarkupValidator(mapper), 5_000);
            String jobId = runner.run(options.get("--package-name") == null ? view.targetCode() + " markup" : options.get("--package-name"),
                    view, packets, placementJob);

            JsonNode job = store.job(jobId);
            out.println("Job " + jobId + ": " + job.path("status").asText() + ", prompt " + job.path("promptVersion").asText());
            boolean ok = true;
            for (JsonNode d : job.path("documents")) {
                out.println("  " + d.path("documentCode").asText() + ": " + d.path("status").asText() + ", windows "
                        + d.path("chunksDone").asInt() + "/" + d.path("chunksTotal").asInt() + ", tokens "
                        + d.path("promptTokens").asLong() + " in / " + d.path("completionTokens").asLong() + " out, " + d.path("counts"));
                ok &= "DONE".equals(d.path("status").asText());
            }
            if (ok) {
                ObjectNode merged = ConsolidateCommand.consolidate(options, mapper, false);
                SourceControls.capture(runDatabase, kb, mapper, merged);
                JsonNode s = merged.path("summary");
                out.println("At the policy " + merged.path("markup").path("policy") + ": controls applied " + s.path("markupControlsApplied").asInt()
                        + ", for review " + s.path("markupControlsForReview").asInt() + "; child rows applied " + s.path("markupRowsApplied").asInt()
                        + ", for review " + s.path("markupRowsForReview").asInt() + " " + s.path("markupNotApplied"));
            }
            out.println("Run database: " + runDatabase.file());
            return ok ? 0 : 1;
        }
    }
}
