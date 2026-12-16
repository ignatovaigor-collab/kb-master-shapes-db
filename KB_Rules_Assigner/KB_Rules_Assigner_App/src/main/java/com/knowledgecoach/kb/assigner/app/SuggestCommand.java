package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.AzureChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementRunner;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.LlmSettings;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PassSpec;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PlacementReader;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RuleIndex;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import com.knowledgecoach.kb.assigner.rulematcher.suggestion.RuleFamilies;
import com.knowledgecoach.kb.assigner.rulematcher.suggestion.SuggestionConfig;
import com.knowledgecoach.kb.assigner.rulematcher.suggestion.SuggestionInput;
import com.knowledgecoach.kb.assigner.rulematcher.suggestion.SuggestionPacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.suggestion.SuggestionValidator;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Purpose: LLM pass 3 on the command line: suggest rule types that a table lacks, table by table.
 * Place: reads a run with a finished judge job and the target file; adds a SUGGESTION job, advisory only.
 * Contract: the key comes only from the config file or the environment; no offered rule or table makes no model call.
 * Verification: SuggestCommandTest.
 */
final class SuggestCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--run-db", "--run-id", "--job", "--target", "--rule-catalog", "--rule-cards",
            "--config", "--out-dir", "--package-name", "--min-confidence", "--prompt-file", "--prompt-version", "--rule-families");
    static final Set<String> FLAG_OPTIONS = Set.of("--packets-only", "--offer-gated");

    private SuggestCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        return run(options, out, null);
    }

    /** The client is injectable for tests; null means the Azure client built from the settings. */
    static int run(Options options, PrintStream out, ChatClient injected) throws Exception {
        String runId = options.required("--run-id");
        Path runDbFile = Path.of(options.get("--run-db") == null ? JudgeCommand.DEFAULT_RUN_DB : options.get("--run-db"));
        if (!Files.isRegularFile(runDbFile)) throw new IllegalArgumentException("Run database not found: " + runDbFile);
        Path target = existing(options.required("--target"), "Target file");
        Path catalog = existing(options.get("--rule-catalog") == null ? JudgeCommand.DEFAULT_CATALOG : options.get("--rule-catalog"),
                "Rule catalog");
        Path cards = existing(options.required("--rule-cards"), "Rule cards");
        SuggestionConfig minimum = options.get("--min-confidence") == null ? SuggestionConfig.DEFAULT
                : SuggestionConfig.DEFAULT.withMinimum(options.get("--min-confidence"));
        boolean offerGated = options.flag("--offer-gated");
        SuggestionConfig config = offerGated ? minimum.withGated() : minimum;

        RunDatabase runDatabase = RunDatabase.open(runDbFile);
        ObjectMapper mapper = new ObjectMapper();
        RunView view;
        try (Connection connection = runDatabase.connect()) {
            view = new PlacementReader(mapper).read(connection, runId);
        }
        String targetCode = TargetDocumentLoader.load(target, "Target package").documentCode();
        if (!targetCode.equalsIgnoreCase(view.targetCode())) {
            throw new IllegalArgumentException("The run is for " + view.targetCode() + " but the target file is " + targetCode);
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
        String extensionJobId = store.latestJobId(runId, PassSpec.EXTENSION.passKind());
        if (extensionJobId != null && !baseJobId.equals(store.job(extensionJobId).path("baseJobId").asText())) extensionJobId = null;

        RuleIndex index = RuleIndex.load(mapper, catalog, cards);
        SuggestionInput input = SuggestionInput.load(store, baseJobId, extensionJobId, view.targetCode());
        List<RuleIndex.Entry> offered = index.offered(config.offeredObserved(), Set.of());
        Set<String> gatedIds = offered.stream().filter(e -> config.gatedObserved().contains(e.observed())).map(RuleIndex.Entry::ruleId)
                .collect(Collectors.toSet());
        RuleFamilies families = options.get("--rule-families") == null ? RuleFamilies.none()
                : RuleFamilies.load(mapper, existing(options.get("--rule-families"), "Rule families"),
                        index.entries().stream().map(RuleIndex.Entry::ruleId).collect(Collectors.toSet()));
        TargetFacts facts = TargetFacts.load(target, mapper);
        SuggestionPacketSource packets = new SuggestionPacketSource(facts, offered, input, config, mapper, families);
        out.println("Run " + runId + ": target " + view.targetCode() + ", placement job " + baseJobId + " (" + base.path("status").asText() + ")");
        out.println("Rules offered: " + offered.size() + " of " + index.entries().size() + " (" + gatedIds.size()
                + " need a quoted comment); rule families: " + families.enabledPairs() + " pairs (" + families.fingerprint() + "); tables: " + facts.tableCount());
        List<PacketSource.Chunk> chunks = packets.chunks(view.targetCode(), view);
        if (chunks.isEmpty()) return 0;

        if (options.flag("--packets-only")) {
            Path dir = Path.of(options.get("--out-dir") == null ? JudgeCommand.DEFAULT_OUT_DIR : options.get("--out-dir"))
                    .resolve(runId).resolve("suggestion");
            Files.createDirectories(dir);
            for (PacketSource.Chunk chunk : chunks) Files.writeString(dir.resolve(chunk.name() + ".json"), chunk.packet().toString());
            out.println("Packets: " + chunks.size() + " chunk(s) written to " + dir.toAbsolutePath().normalize());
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
        ObjectNode filters = mapper.createObjectNode().put("families", families.fingerprint()).put("familyPairs", families.enabledPairs())
                .put("commentGate", offerGated);
        JudgementRunner runner = new JudgementRunner(store, settings, client, PromptOverride.apply(options, PromptCatalog.suggestion(mapper)), PassSpec.SUGGESTION,
                new SuggestionValidator(mapper, gatedIds, filters), 5_000);
        String jobId = runner.run(options.get("--package-name") == null ? view.targetCode() + " suggestions" : options.get("--package-name"),
                view, packets, baseJobId);

        JsonNode job = store.job(jobId);
        out.println("Job " + jobId + ": " + job.path("status").asText() + ", prompt " + job.path("promptVersion").asText());
        boolean ok = true;
        for (JsonNode d : job.path("documents")) {
            out.println("  " + d.path("documentCode").asText() + ": " + d.path("status").asText() + ", chunks " + d.path("chunksDone").asInt()
                    + "/" + d.path("chunksTotal").asInt() + ", tokens " + d.path("promptTokens").asLong() + " in / "
                    + d.path("completionTokens").asLong() + " out");
            ok &= "DONE".equals(d.path("status").asText());
        }
        coverage(store, jobId, view.targetCode(), facts.tableCount(), out);
        out.println("Run database: " + runDatabase.file());
        return ok ? 0 : 1;
    }

    /** Tables decided of tables seen, and the suggestions by confidence, so a skipped table shows up as a gap. */
    private static void coverage(JudgementStore store, String jobId, String code, int tables, PrintStream out) throws Exception {
        List<ObjectNode> decisions = store.decisions(jobId, code);
        TreeMap<String, Integer> byConfidence = new TreeMap<>();
        TreeMap<String, Integer> leftOut = new TreeMap<>();
        int withSuggestions = 0;
        for (JsonNode d : decisions) {
            for (JsonNode s : d.path("suggestions")) byConfidence.merge(s.path("confidence").asText(), 1, Integer::sum);
            for (JsonNode s : d.path("suppressed")) leftOut.merge(s.path("reason").asText(), 1, Integer::sum);
            if (d.path("suggestions").size() > 0) withSuggestions++;
        }
        out.println("Coverage: " + decisions.size() + " of " + tables + " tables decided, " + withSuggestions
                + " with suggestions " + byConfidence + "; left out " + leftOut);
    }

    private static Path existing(String name, String what) {
        Path path = Path.of(name);
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException(what + " not found: " + path);
        return path;
    }
}
