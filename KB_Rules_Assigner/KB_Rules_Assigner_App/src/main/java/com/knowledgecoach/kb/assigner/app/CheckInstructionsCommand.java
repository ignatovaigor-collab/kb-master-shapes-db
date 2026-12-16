package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RuleIndex;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Purpose: checks a set of maintained instructions (generated rule cards and system prompt files) without a model call.
 * Place: the cards go through the parser the packets and the suggestion index use; a prompt is checked as judge does.
 * Contract: prints one RESULT json line (ok, errors, cards, prompt sizes and hashes); exit 1 on any error.
 * Verification: CheckInstructionsCommandTest.
 */
final class CheckInstructionsCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--rule-catalog", "--rule-cards", "--prompt-placement", "--prompt-extension",
            "--prompt-suggestion", "--prompt-markup");

    private CheckInstructionsCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode result = mapper.createObjectNode();
        ArrayNode errors = result.putArray("errors");
        checkCards(options, mapper, result, errors);
        ObjectNode prompts = result.putObject("prompts");
        checkPrompt(prompts, "PLACEMENT", options.get("--prompt-placement"), PromptCatalog.placement(mapper), errors);
        checkPrompt(prompts, "EXTENSION", options.get("--prompt-extension"), PromptCatalog.extension(mapper), errors);
        checkPrompt(prompts, "SUGGESTION", options.get("--prompt-suggestion"), PromptCatalog.suggestion(mapper), errors);
        checkPrompt(prompts, "MARKUP", options.get("--prompt-markup"), PromptCatalog.markup(mapper), errors);
        result.put("ok", errors.isEmpty());
        out.println(errors.isEmpty() ? "Instructions are usable" : "Instructions have " + errors.size() + " problem(s)");
        for (var error : errors) out.println("  " + error.asText());
        out.println("RESULT " + mapper.writeValueAsString(result));
        return errors.isEmpty() ? 0 : 1;
    }

    private static void checkCards(Options options, ObjectMapper mapper, ObjectNode result, ArrayNode errors) {
        Path catalog = Path.of(options.get("--rule-catalog") == null ? JudgeCommand.DEFAULT_CATALOG : options.get("--rule-catalog"));
        if (options.get("--rule-cards") == null) {
            errors.add("--rule-cards is required");
            return;
        }
        Path cards = Path.of(options.get("--rule-cards"));
        if (!Files.isRegularFile(catalog)) {
            errors.add("Rule catalog not found: " + catalog);
            return;
        }
        if (!Files.isRegularFile(cards)) {
            errors.add("Rule cards not found: " + cards);
            return;
        }
        try {
            RuleIndex index = RuleIndex.load(mapper, catalog, cards);
            result.put("cards", index.entries().size());
            result.put("cardsSha256", index.sourceSha256());
        } catch (IOException e) {
            errors.add("Rule cards: " + e.getMessage());
        }
    }

    private static void checkPrompt(ObjectNode prompts, String pass, String file, PromptCatalog builtIn, ArrayNode errors) throws IOException {
        ObjectNode one = prompts.putObject(pass);
        one.put("builtInHash", builtIn.hash());
        if (file == null) {
            one.put("checked", false);
            return;
        }
        Path path = Path.of(file);
        if (!Files.isRegularFile(path)) {
            errors.add("Prompt file not found: " + path);
            return;
        }
        String text = Files.readString(path, StandardCharsets.UTF_8);
        String problem = PromptOverride.problem(text);
        one.put("checked", true);
        one.put("chars", text.length());
        if (problem != null) {
            errors.add(pass + " prompt: " + problem);
            return;
        }
        PromptCatalog candidate = builtIn.withSystemPrompt("check", text);
        one.put("hash", candidate.hash());
        one.put("sameAsBuiltIn", candidate.hash().equals(builtIn.hash()));
    }
}
