package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.AzureChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementRunner;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.LlmSettings;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PassSpec;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PlacementReader;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Set;

/**
 * Purpose: LLM pass 1 on the command line: build the packets of a matcher run and have the model judge each placement.
 * Place: reads a run made by match-rules; --packets-only writes the packets and stops before any model call.
 * Contract: the key comes only from the config file or the environment and is never printed; results go to the run DB.
 * Verification: JudgeCommandTest.
 */
final class JudgeCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--kb-db", "--build", "--run-db", "--run-id", "--target", "--rule-catalog",
            "--rule-cards", "--config", "--out-dir", "--package-name", "--prompt-file", "--prompt-version");
    static final Set<String> FLAG_OPTIONS = Set.of("--packets-only");
    static final String DEFAULT_RUN_DB = "KB_Rules_Work/runs.db";
    static final String DEFAULT_CATALOG = "KB_Config/catalogs/Rule_Catalog.json";
    static final String DEFAULT_OUT_DIR = "KB_Rules_Work/packets";

    private JudgeCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        return run(options, out, null);
    }

    /** The client is injectable for tests; null means the Azure client built from the settings. */
    static int run(Options options, PrintStream out, ChatClient injected) throws Exception {
        String runId = options.required("--run-id");
        String kbFile = options.required("--kb-db");
        Path runDbFile = Path.of(options.get("--run-db") == null ? DEFAULT_RUN_DB : options.get("--run-db"));
        if (!Files.isRegularFile(runDbFile)) throw new IllegalArgumentException("Run database not found: " + runDbFile);
        Path target = existing(options.required("--target"), "Target file");
        Path catalog = existing(options.get("--rule-catalog") == null ? DEFAULT_CATALOG : options.get("--rule-catalog"), "Rule catalog");
        Path cards = existing(options.required("--rule-cards"), "Rule cards");

        KbDatabase kb = KbDatabase.open(Path.of(kbFile));
        KbDatabase.BuildInfo build = kb.requireBuild(options.get("--build"));
        RunDatabase runDatabase = RunDatabase.open(runDbFile);
        ObjectMapper mapper = new ObjectMapper();

        RunView view;
        try (Connection connection = runDatabase.connect()) {
            view = new PlacementReader(mapper).read(connection, runId);
            requireSameBuild(connection, view, build);
        }
        String targetCode = TargetDocumentLoader.load(target, "Target package").documentCode();
        if (!targetCode.equalsIgnoreCase(view.targetCode())) {
            throw new IllegalArgumentException("The run is for " + view.targetCode() + " but the target file is " + targetCode);
        }
        PacketBuilder packets = new PacketBuilder(kb, target, catalog, cards, mapper);
        out.println("Run " + runId + ": target " + view.targetCode() + ", parent document " + view.parentDocumentId()
                + " (" + view.sourceMode() + "), KB build " + build.buildId());

        if (options.flag("--packets-only")) {
            List<PacketSource.Chunk> chunks = packets.chunks(view.targetCode(), view);
            Path dir = Path.of(options.get("--out-dir") == null ? DEFAULT_OUT_DIR : options.get("--out-dir")).resolve(runId);
            Files.createDirectories(dir);
            int items = 0;
            for (PacketSource.Chunk chunk : chunks) {
                Files.writeString(dir.resolve(chunk.name() + ".json"), chunk.packet().toString());
                items += chunk.itemIds().size();
            }
            out.println("Packets: " + chunks.size() + " chunk(s), " + items + " item(s) written to " + dir.toAbsolutePath().normalize());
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
        JudgementStore store = new JudgementStore(runDatabase, mapper);
        PromptCatalog prompts = PromptOverride.apply(options, PromptCatalog.placement(mapper));
        JudgementRunner runner = new JudgementRunner(store, settings, client, prompts, PassSpec.PLACEMENT,
                new JudgementValidator(mapper), 5_000);
        String jobId = runner.run(options.get("--package-name") == null ? view.targetCode() + " only" : options.get("--package-name"),
                view, packets);

        JsonNode job = store.job(jobId);
        out.println("Job " + jobId + ": " + job.path("status").asText() + ", prompt " + job.path("promptVersion").asText());
        boolean ok = true;
        for (JsonNode d : job.path("documents")) {
            out.println("  " + d.path("documentCode").asText() + ": " + d.path("status").asText() + ", chunks "
                    + d.path("chunksDone").asInt() + "/" + d.path("chunksTotal").asInt() + ", tokens "
                    + d.path("promptTokens").asLong() + " in / " + d.path("completionTokens").asLong() + " out, " + d.path("counts"));
            ok &= "DONE".equals(d.path("status").asText());
        }
        out.println("Run database: " + runDatabase.file());
        return ok ? 0 : 1;
    }

    static Path existing(String name, String what) {
        Path path = Path.of(name);
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException(what + " not found: " + path);
        return path;
    }

    static void requireSameBuild(Connection connection, RunView view, KbDatabase.BuildInfo build) throws Exception {
        if (!view.buildId().equals(build.buildId())) {
            throw new IllegalArgumentException("The run was made on KB build " + view.buildId() + " but the KB build in use is "
                    + build.buildId());
        }
        try (var statement = connection.prepareStatement(
                "SELECT kb_source_manifest_sha256 FROM run_kb_reference WHERE inheritance_run_id=?")) {
            statement.setString(1, view.runId());
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !rows.getString(1).equals(build.sourceManifestSha256())) {
                    throw new IllegalArgumentException("The KB build changed since the run (manifest hash differs)");
                }
            }
        }
    }
}
