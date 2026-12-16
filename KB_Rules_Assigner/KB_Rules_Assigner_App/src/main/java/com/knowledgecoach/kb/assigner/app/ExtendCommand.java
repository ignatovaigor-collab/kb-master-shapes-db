package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionCandidates;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionConfig;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionInput;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionPacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionPlan;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionValidator;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.AzureChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementRunner;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.LlmSettings;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PassSpec;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PlacementReader;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: LLM pass 2 on the command line: ask the model whether a rule placed on some rows also belongs on the others.
 * Place: reads a finished judge job of a run from the run database alone (no KB, no target file); adds a new job.
 * Contract: the key comes only from the config file or the environment; an empty candidate list makes no model call.
 * Verification: ExtendCommandTest.
 */
final class ExtendCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--run-db", "--run-id", "--job", "--config", "--out-dir", "--package-name",
            "--density", "--min-kb-rows", "--prompt-file", "--prompt-version");
    static final Set<String> FLAG_OPTIONS = Set.of("--packets-only");

    private ExtendCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        return run(options, out, null);
    }

    /** The client is injectable for tests; null means the Azure client built from the settings. */
    static int run(Options options, PrintStream out, ChatClient injected) throws Exception {
        String runId = options.required("--run-id");
        Path runDbFile = Path.of(options.get("--run-db") == null ? JudgeCommand.DEFAULT_RUN_DB : options.get("--run-db"));
        if (!Files.isRegularFile(runDbFile)) throw new IllegalArgumentException("Run database not found: " + runDbFile);
        ExtensionConfig config = ExtensionConfig.DEFAULT;
        if (options.get("--density") != null) config = config.withDensity(Double.parseDouble(options.get("--density")));
        if (options.get("--min-kb-rows") != null) config = config.withMinKbRows(Integer.parseInt(options.get("--min-kb-rows")));

        RunDatabase runDatabase = RunDatabase.open(runDbFile);
        ObjectMapper mapper = new ObjectMapper();
        RunView view;
        try (Connection connection = runDatabase.connect()) {
            view = new PlacementReader(mapper).read(connection, runId);
        }
        JudgementStore store = new JudgementStore(runDatabase, mapper);
        String baseJobId = options.get("--job") == null ? store.latestJobId(runId, PassSpec.PLACEMENT.passKind()) : options.get("--job");
        if (baseJobId == null) throw new IllegalArgumentException("Run " + runId + " has no finished placement job; run judge first");
        JsonNode base = store.job(baseJobId);
        if (base == null) throw new IllegalArgumentException("Unknown job " + baseJobId);
        if (!PassSpec.PLACEMENT.passKind().equals(base.path("passKind").asText())
                || !runId.equals(base.path("documents").path(0).path("runId").asText())) {
            throw new IllegalArgumentException("Job " + baseJobId + " is not a placement job of run " + runId);
        }

        ExtensionPlan plan = ExtensionCandidates.generate(ExtensionInput.load(store, baseJobId, view.targetCode()), config);
        Map<String, Integer> byRule = new TreeMap<>();
        plan.candidates().forEach(c -> byRule.merge(c.path("ruleName").asText(), 1, Integer::sum));
        out.println("Run " + runId + ": target " + view.targetCode() + ", placement job " + baseJobId + " (" + base.path("status").asText() + ")");
        out.println("Extension candidates: " + plan.candidates().size() + " " + byRule);
        Path dir = Path.of(options.get("--out-dir") == null ? JudgeCommand.DEFAULT_OUT_DIR : options.get("--out-dir"))
                .resolve(runId).resolve("extension");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("extension-screening.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(plan.screening()));
        out.println("Screening: " + plan.screening());
        if (plan.isEmpty()) return 0;

        ExtensionPacketSource packets = new ExtensionPacketSource(plan, config);
        if (options.flag("--packets-only")) {
            int chunks = 0;
            for (PacketSource.Chunk chunk : packets.chunks(view.targetCode(), view)) {
                Files.writeString(dir.resolve(chunk.name() + ".json"), chunk.packet().toString());
                chunks++;
            }
            out.println("Packets: " + chunks + " chunk(s) written to " + dir.toAbsolutePath().normalize());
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
        JudgementRunner runner = new JudgementRunner(store, settings, client, PromptOverride.apply(options, PromptCatalog.extension(mapper)), PassSpec.EXTENSION,
                new ExtensionValidator(mapper), 5_000);
        String jobId = runner.run(options.get("--package-name") == null ? view.targetCode() + " extension" : options.get("--package-name"),
                view, packets, baseJobId);

        JsonNode job = store.job(jobId);
        out.println("Job " + jobId + ": " + job.path("status").asText() + ", prompt " + job.path("promptVersion").asText());
        boolean ok = true;
        for (JsonNode d : job.path("documents")) {
            out.println("  " + d.path("documentCode").asText() + ": " + d.path("status").asText() + ", chunks " + d.path("chunksDone").asInt()
                    + "/" + d.path("chunksTotal").asInt() + ", tokens " + d.path("promptTokens").asLong() + " in / "
                    + d.path("completionTokens").asLong() + " out, " + d.path("counts"));
            ok &= "DONE".equals(d.path("status").asText());
        }
        out.println("Run database: " + runDatabase.file());
        return ok ? 0 : 1;
    }
}
