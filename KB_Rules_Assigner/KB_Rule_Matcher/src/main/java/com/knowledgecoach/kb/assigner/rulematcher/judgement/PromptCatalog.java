package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Purpose: the versioned system prompt and output schema of one LLM pass; every result records the version and hash.
 * Place: from the Studio's PromptCatalog; pass 1 (blind placement judgement, kz-4) loads its files from the resources.
 * Verification: PromptCatalogTest.
 */
public final class PromptCatalog {
    public static final String PLACEMENT_VERSION = "kz-4";
    public static final String PLACEMENT_SCHEMA_NAME = "final_judgement";
    public static final String EXTENSION_VERSION = "ext-1";
    public static final String EXTENSION_SCHEMA_NAME = "ext_check";
    public static final String SUGGESTION_VERSION = "sugg-2";
    public static final String SUGGESTION_SCHEMA_NAME = "suggestion_check";
    public static final String MARKUP_VERSION = "mk-2";
    public static final String MARKUP_SCHEMA_NAME = "markup_check";

    private final String version;
    private final String schemaName;
    private final String systemPrompt;
    private final JsonNode schema;
    private final String hash;

    public PromptCatalog(String version, String schemaName, String systemPrompt, JsonNode schema) {
        this.version = version;
        this.schemaName = schemaName;
        this.systemPrompt = systemPrompt;
        this.schema = schema;
        this.hash = sha256(systemPrompt + schema.toString());
    }

    /** Pass 1: the system prompt and decision schema of the Studio's configuration kz. */
    public static PromptCatalog placement(ObjectMapper mapper) throws IOException {
        return new PromptCatalog(PLACEMENT_VERSION, PLACEMENT_SCHEMA_NAME, read("/judgement/system_prompt_kz.md"),
                mapper.readTree(read("/judgement/decision_schema.json")));
    }

    /** Pass 2: the system prompt and decision schema of the extension check. */
    public static PromptCatalog extension(ObjectMapper mapper) throws IOException {
        return new PromptCatalog(EXTENSION_VERSION, EXTENSION_SCHEMA_NAME, read("/judgement/system_prompt_ext.md"),
                mapper.readTree(read("/judgement/ext_schema.json")));
    }

    /** Pass 3: the system prompt and decision schema of the advisory rule suggestion. */
    public static PromptCatalog suggestion(ObjectMapper mapper) throws IOException {
        return new PromptCatalog(SUGGESTION_VERSION, SUGGESTION_SCHEMA_NAME, read("/judgement/system_prompt_sugg.md"),
                mapper.readTree(read("/judgement/sugg_schema.json")));
    }

    /** Pass 4: the system prompt and schema of the markup judgement (controls and row hierarchy). */
    public static PromptCatalog markup(ObjectMapper mapper) throws IOException {
        return new PromptCatalog(MARKUP_VERSION, MARKUP_SCHEMA_NAME, read("/judgement/system_prompt_mk.md"),
                mapper.readTree(read("/judgement/mk_schema.json")));
    }

    /** The same schema with another system prompt text (a maintained version); the version label and the hash follow it. */
    public PromptCatalog withSystemPrompt(String newVersion, String newPrompt) {
        return new PromptCatalog(newVersion, schemaName, newPrompt, schema);
    }

    public String systemPrompt() { return systemPrompt; }
    public JsonNode schema() { return schema; }
    public String schemaName() { return schemaName; }
    public String version() { return version; }
    public String hash() { return hash; }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = PromptCatalog.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Missing resource " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
