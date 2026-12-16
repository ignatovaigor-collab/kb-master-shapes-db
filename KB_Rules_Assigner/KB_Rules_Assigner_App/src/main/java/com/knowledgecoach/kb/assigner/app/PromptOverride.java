package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Purpose: lets judge, extend, suggest and markup take their system prompt from a file instead of the built-in one.
 * Place: used by the four model commands; the output schema always stays the built-in one of the pass.
 * Contract: without --prompt-file nothing changes; the file and a version label go together, and the text is checked.
 * Verification: PromptOverrideTest.
 */
final class PromptOverride {

    static final int MAX_CHARS = 60_000;
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private PromptOverride() {}

    static PromptCatalog apply(Options options, PromptCatalog base) throws IOException {
        String file = options.get("--prompt-file");
        String version = options.get("--prompt-version");
        if (file == null) {
            if (version != null) throw new IllegalArgumentException("--prompt-version needs --prompt-file");
            return base;
        }
        if (version == null || !VERSION.matcher(version).matches()) {
            throw new IllegalArgumentException("--prompt-file needs --prompt-version with letters, digits, '.', '_' and '-' (at most 64)");
        }
        Path path = Path.of(file);
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("Prompt file not found: " + path);
        String text = Files.readString(path, StandardCharsets.UTF_8);
        String problem = problem(text);
        if (problem != null) throw new IllegalArgumentException("Prompt file " + path + ": " + problem);
        return base.withSystemPrompt(version, text);
    }

    /** What is wrong with a system prompt text, or null. */
    static String problem(String text) {
        if (text == null || text.isBlank()) return "the prompt is empty";
        if (text.length() > MAX_CHARS) return "the prompt is longer than " + MAX_CHARS + " characters";
        return null;
    }
}
