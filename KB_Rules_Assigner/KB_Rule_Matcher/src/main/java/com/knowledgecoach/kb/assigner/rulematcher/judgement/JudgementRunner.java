package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Purpose: runs one LLM pass over the packets of a document: send each chunk, validate, retry, split, and store.
 * Place: the execution part of the Studio's JudgementService; the model never writes to the KB, target or HTML.
 * Contract: a failing chunk is retried MAX_TRIES times, then split in two (twice at most); results go to the run DB.
 * Verification: JudgementRunnerTest.
 */
public final class JudgementRunner {
    public static final int MAX_TRIES = 5;

    private final JudgementStore store;
    private final LlmSettings settings;
    private final ChatClient client;
    private final PromptCatalog prompts;
    private final PassSpec spec;
    private final ResponseValidator validator;
    private final long retryPauseMillis;

    public JudgementRunner(JudgementStore store, LlmSettings settings, ChatClient client, PromptCatalog prompts, PassSpec spec,
            ResponseValidator validator, long retryPauseMillis) {
        this.store = store;
        this.settings = settings;
        this.client = client;
        this.prompts = prompts;
        this.spec = spec;
        this.validator = validator;
        this.retryPauseMillis = retryPauseMillis;
    }

    /** Judges the run's placements as one job and returns the job id; blocks until every chunk is done or has failed. */
    public String run(String packageName, RunView run, PacketSource packets) throws Exception {
        return run(packageName, run, packets, null);
    }

    /** As above; an extension job names the placement job it extends in baseJobId. */
    public String run(String packageName, RunView run, PacketSource packets, String baseJobId) throws Exception {
        String code = run.targetCode();
        String jobId = "fj-" + UUID.randomUUID().toString().substring(0, 12);
        int attempt = 1;
        store.createJob(jobId, packageName, prompts.version(), prompts.hash(), settings.model(), settings.reasoningEffort(),
                spec.passKind(), baseJobId);
        try {
            store.saveJobRequest(jobId, prompts, spec.userMessage(code, ""), settings);
        } catch (Exception e) {
            // the call log is only a view; the pass goes on without it
        }
        store.putDocument(jobId, code, attempt, run.runId(), null, null, "PENDING", 0, 0, null);
        ExecutorService workers = Executors.newFixedThreadPool(settings.workers(), r -> {
            Thread t = new Thread(r, "judgement-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            List<PacketSource.Chunk> chunks = new ArrayList<>(packets.chunks(code, run));
            chunks.sort(Comparator.comparingInt((PacketSource.Chunk c) -> c.packet().toString().length()).reversed());
            int items = chunks.stream().mapToInt(c -> c.itemIds().size()).sum();
            if (spec == PassSpec.PLACEMENT) store.saveItemSources(jobId, code, attempt, run.itemSources());
            store.putDocument(jobId, code, attempt, run.runId(), run.parentDocumentId(), run.sourceMode(), "RUNNING", items,
                    chunks.size(), null);
            List<Future<?>> all = new ArrayList<>();
            for (PacketSource.Chunk chunk : chunks) all.add(workers.submit(() -> runChunk(jobId, code, attempt, chunk, 0)));
            for (Future<?> f : all) {
                try {
                    f.get();
                } catch (Exception ignored) {
                    // a failed chunk is recorded by runChunk itself
                }
            }
            store.chunkDone(jobId, code, attempt);
            JsonNode row = store.job(jobId).path("documents").path(0);
            int done = row.path("chunksDone").asInt();
            int total = row.path("chunksTotal").asInt();
            boolean complete = done == total;
            if (complete) store.setDocumentStatus(jobId, code, attempt, "DONE", null);
            else store.setDocumentStatus(jobId, code, attempt, "FAILED", (total - done) + " of " + total + " chunks did not complete");
            store.finishJob(jobId, complete ? "DONE" : "COMPLETED_WITH_ERRORS");
        } catch (Exception e) {
            store.setDocumentStatus(jobId, code, attempt, "SKIPPED", abbreviate(e.getMessage()));
            store.finishJob(jobId, "FAILED");
            throw e;
        } finally {
            workers.shutdown();
        }
        return jobId;
    }

    private void runChunk(String jobId, String code, int attempt, PacketSource.Chunk chunk, int depth) {
        String packetJson = chunk.packet().toString();
        String hash = PromptCatalog.sha256(packetJson);
        try {
            if (store.isChunkDone(jobId, code, attempt, chunk.name())) return;
            String user = spec.userMessage(code, packetJson);
            ChatClient.Completion last = null;
            JudgementValidator.Outcome outcome = null;
            String error = null;
            int tries = 0;
            while (tries < MAX_TRIES) {
                tries++;
                String startedAt = Instant.now().toString();
                long began = System.nanoTime();
                ChatClient.Completion call;
                try {
                    call = client.complete(prompts.systemPrompt(), user, prompts.schemaName(), prompts.schema());
                    last = call;
                } catch (Exception e) {
                    error = e.getClass().getSimpleName() + ": " + abbreviate(e.getMessage());
                    logAttempt(jobId, code, attempt, chunk.name(), tries, startedAt, began, null, "EXCEPTION", error, List.of());
                    pause(tries);
                    continue;
                }
                if (!call.usable()) {
                    error = call.httpStatus() == 200 ? "Empty content (finish=" + call.finishReason() + ")"
                            : "HTTP " + call.httpStatus() + ": " + abbreviate(call.error());
                    logAttempt(jobId, code, attempt, chunk.name(), tries, startedAt, began, call, call.httpStatus() == 200 ? "EMPTY" : "HTTP_ERROR", error, List.of());
                    pause(tries);
                    continue;
                }
                JudgementValidator.Outcome candidate = validator.validate(chunk.packet(), call.content());
                if (candidate.ok()) {
                    outcome = candidate;
                    error = null;
                    logAttempt(jobId, code, attempt, chunk.name(), tries, startedAt, began, call, "OK", null, List.of());
                    break;
                }
                error = "Invalid response: " + abbreviate(String.join("; ", candidate.errors()));
                logAttempt(jobId, code, attempt, chunk.name(), tries, startedAt, began, call, "INVALID", error, candidate.errors());
            }
            ChatClient.Completion l = last;
            boolean split = outcome == null && depth < 2 && chunk.itemIds().size() > 1;
            store.saveChunk(new JudgementStore.ChunkRecord(jobId, code, attempt, chunk.name(), hash, chunk.itemIds().size(),
                    outcome != null ? "DONE" : split ? "SPLIT" : "FAILED", tries, l == null ? null : l.finishReason(),
                    l == null ? 0 : l.promptTokens(), l == null ? 0 : l.completionTokens(), l == null ? 0 : l.reasoningTokens(),
                    l == null ? 0 : l.latencyMs(), l == null ? 0 : l.httpStatus(), l == null ? null : l.requestId(), error, packetJson,
                    l == null ? null : l.responseJson()), outcome == null ? null : outcome.decisions());
            if (split) {
                store.addChunksTotal(jobId, code, attempt, 1);
                for (PacketSource.Chunk half : halves(chunk)) runChunk(jobId, code, attempt, half, depth + 1);
            }
            store.chunkDone(jobId, code, attempt);
        } catch (Exception e) {
            try {
                store.saveChunk(new JudgementStore.ChunkRecord(jobId, code, attempt, chunk.name(), hash, chunk.itemIds().size(),
                        "FAILED", 0, null, 0, 0, 0, 0, 0, null, "Store error: " + abbreviate(e.getMessage()), packetJson, null), null);
            } catch (Exception ignored) {
                // nothing more can be recorded
            }
        }
    }

    /** A chunk that keeps failing is retried as two smaller chunks (long reasoning on big chunks was the usual cause). */
    private List<PacketSource.Chunk> halves(PacketSource.Chunk chunk) {
        JsonNode items = chunk.packet().path(spec.unitsField());
        int mid = items.size() / 2;
        List<PacketSource.Chunk> out = new ArrayList<>();
        for (int part = 0; part < 2; part++) {
            ObjectNode copy = chunk.packet().deepCopy();
            ArrayNode subset = copy.putArray(spec.unitsField());
            for (int i = part == 0 ? 0 : mid; i < (part == 0 ? mid : items.size()); i++) subset.add(items.get(i).deepCopy());
            out.add(new PacketSource.Chunk(chunk.name() + (part == 0 ? "a" : "b"), copy));
        }
        return out;
    }

    /** Writes one attempt to the call log; a failure to write must not fail the chunk. */
    private void logAttempt(String jobId, String code, int attempt, String chunk, int tryNo, String startedAt, long began,
            ChatClient.Completion call, String outcome, String error, List<String> validationErrors) {
        try {
            long latency = call != null ? call.latencyMs() : (System.nanoTime() - began) / 1_000_000;
            store.saveAttempt(new JudgementStore.AttemptRecord(jobId, code, attempt, chunk, tryNo, startedAt, latency,
                    call == null ? 0 : call.httpStatus(), call == null ? null : call.requestId(), call == null ? null : call.finishReason(),
                    call == null ? 0 : call.promptTokens(), call == null ? 0 : call.completionTokens(), call == null ? 0 : call.reasoningTokens(),
                    outcome, error, validationErrors, call == null ? null : call.responseJson()));
        } catch (Exception ignored) {
            // the call log is only a view
        }
    }

    private void pause(int tries) {
        try {
            Thread.sleep(retryPauseMillis * tries);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String abbreviate(String text) {
        if (text == null) return "";
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }
}
