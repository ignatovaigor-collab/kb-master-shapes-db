package com.knowledgecoach.kb.studio.instructions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.FileTools;
import com.knowledgecoach.kb.studio.assign.Names;
import com.knowledgecoach.kb.studio.assign.ToolLauncher;
import com.knowledgecoach.kb.studio.assign.ToolRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.zip.ZipFile;
import org.sqlite.SQLiteConfig;

/**
 * Purpose: maintains the prompts and rule cards the model is given (versions, active set, audit, card export/import).
 * Place: prompts start from the assigner's built-in ones; cards live only in studio.db, joined to the catalog by id.
 * Contract: only Tier 3 texts and examples are edited; checks run first; import never activates or changes a version.
 * Verification: InstructionsFlowTest, InstructionSnapshotTest.
 */
public final class InstructionService {

    /** The four prompts: key, what the BA sees, the pass that uses it, the jar resource and the built-in version label. */
    record PromptInfo(String key, String name, String usedBy, String resource, String builtIn) {}

    static final List<PromptInfo> PROMPTS = List.of(
            new PromptInfo("PLACEMENT", "Judge prompt", "Judge (LLM pass 1)", "judgement/system_prompt_kz.md", "kz-6"),
            new PromptInfo("EXTENSION", "Extend prompt", "Extend (LLM pass 2)", "judgement/system_prompt_ext.md", "ext-1"),
            new PromptInfo("SUGGESTION", "Suggest prompt", "Suggest (LLM pass 3)", "judgement/system_prompt_sugg.md", "sugg-2"),
            new PromptInfo("MARKUP", "Markup prompt", "Markup (LLM pass 4)", "judgement/system_prompt_mk.md", "mk-2"));

    static final String EXAMPLES_TEMPLATE = """
            EXAMPLES (from the business; illustrative only, do not copy blindly)
            Example 1
              Situation: <what the table or row looks like>
              Placement: <which cells the parameters point at, and why>
            """;

    private static final String PROMPT = "PROMPT";
    private static final String CARD = "CARD";
    private static final int MAX_PROMPT = 60_000;
    private static final int MAX_IMPORT = 500;
    /** The format name of a rule cards export file. */
    static final String EXPORT_FORMAT = "kc-rule-cards/1";
    /** Marks the parts of a draft card that a person still has to write; such a version cannot be activated. */
    static final String PLACEHOLDER = "[TO WRITE]";

    /** A rule of the catalog: the identity and wording that never come from a card. */
    record CatalogRule(String ruleId, String name, String category, String description) {}

    /** An assembled set of instructions written to a folder: the four prompt files, the cards file and what they came from. */
    public record Snapshot(long id, Path dir, String label, Path placementPrompt, Path extensionPrompt, Path suggestionPrompt, Path markupPrompt,
            Path cards, ObjectNode manifest) {}

    private final StudioConfig config;
    private final InstructionStore store;
    private final ToolLauncher launcher;
    private final ObjectMapper mapper;
    private final Supplier<Path> kbDb;

    public InstructionService(StudioConfig config, InstructionStore store, ToolLauncher launcher, ObjectMapper mapper) {
        this(config, store, launcher, mapper, config::kbDb);
    }

    /** {@code kbDb} gives the KB file whose rule instances are counted for each card. */
    public InstructionService(StudioConfig config, InstructionStore store, ToolLauncher launcher, ObjectMapper mapper, Supplier<Path> kbDb) {
        this.config = config;
        this.store = store;
        this.launcher = launcher;
        this.mapper = mapper;
        this.kbDb = kbDb;
    }

    // ------------------------------------------------------------------ reading

    public ObjectNode status() throws SQLException {
        ObjectNode out = mapper.createObjectNode();
        int prompts = 0;
        for (PromptInfo p : PROMPTS) if (store.active(PROMPT, p.key()) != null) prompts++;
        int cards = 0;
        for (JsonNode item : store.items(CARD)) if (!item.path("activeVersionNo").isNull()) cards++;
        int missing = 0;
        int unknown = 0;
        try {
            missing = missingRules().size();
            unknown = unknownCardKeys().size();
        } catch (IOException | IllegalStateException e) {
            missing = 0;
        }
        out.put("imported", prompts == PROMPTS.size() && cards > 0);
        out.put("missingCards", missing);
        out.put("ignoredCards", unknown);
        out.put("prompts", prompts);
        out.put("cards", cards);
        out.put("examplesTemplate", EXAMPLES_TEMPLATE);
        return out;
    }

    public ArrayNode promptItems() throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        ArrayNode stored = store.items(PROMPT);
        for (PromptInfo p : PROMPTS) {
            ObjectNode o = out.addObject();
            o.put("key", p.key());
            o.put("name", p.name());
            o.put("usedBy", p.usedBy());
            o.put("builtInVersion", p.builtIn());
            o.put("versions", 0);
            o.putNull("activeVersionNo");
            for (JsonNode s : stored) {
                if (s.path("key").asText().equals(p.key())) {
                    o.put("versions", s.path("versions").asInt());
                    o.set("activeVersionNo", s.path("activeVersionNo"));
                    o.set("lastEditAt", s.path("lastEditAt"));
                }
            }
        }
        return out;
    }

    /** The rule cards that have versions, in catalog order. */
    public ArrayNode cardItems() throws SQLException, IOException {
        ArrayNode out = mapper.createArrayNode();
        Map<String, JsonNode> stored = new LinkedHashMap<>();
        for (JsonNode s : store.items(CARD)) stored.put(s.path("key").asText(), s);
        for (CatalogRule rule : catalogRules()) {
            JsonNode s = stored.get(rule.ruleId());
            if (s != null) out.add(cardRow(rule.ruleId(), rule.name(), s, true));
        }
        return out;
    }

    private ObjectNode cardRow(String key, String name, JsonNode s, boolean inCatalog) {
        ObjectNode o = mapper.createObjectNode();
        o.put("key", key);
        o.put("name", name);
        o.put("inCatalog", inCatalog);
        o.put("versions", s == null ? 0 : s.path("versions").asInt());
        if (s == null) o.putNull("activeVersionNo"); else o.set("activeVersionNo", s.path("activeVersionNo"));
        o.put("hasExamples", s != null && s.path("hasExamples").asBoolean());
        o.put("edited", s != null && s.path("versions").asInt() > 1);
        if (s != null) o.set("lastEditAt", s.path("lastEditAt"));
        return o;
    }

    /** One prompt or card: what it is, its active version with the text, its versions, and for a card its generated header. */
    public ObjectNode item(String kind, String key) throws SQLException, IOException {
        String type = kindOf(kind);
        ObjectNode out = mapper.createObjectNode();
        out.put("kind", type);
        out.put("key", key);
        if (PROMPT.equals(type)) {
            PromptInfo info = prompt(key);
            out.put("name", info.name());
            out.put("usedBy", info.usedBy());
            out.put("builtInVersion", info.builtIn());
        } else {
            CatalogRule rule = card(key);
            ObjectNode kb = kbUsage(key);
            String observed = kb.path("available").asBoolean() ? observedOf(kb.path("instances").asInt(), kb.path("documents").asInt()) : null;
            out.put("name", rule.name());
            out.put("header", CardsFile.header(new CardsFile.Entry(rule.ruleId(), rule.name(), rule.category(), observed, "")));
            out.set("kb", kb);
        }
        ObjectNode active = store.active(type, key);
        if (active == null) out.putNull("active"); else out.set("active", active);
        if (PROMPT.equals(type)) out.set("activeIsBuiltIn", sameAsBuiltIn(prompt(key), active));
        out.set("versions", store.versions(type, key));
        return out;
    }

    /** True when the active text equals the program's current prompt; null when it cannot be told (no jar, nothing active). */
    private JsonNode sameAsBuiltIn(PromptInfo info, ObjectNode active) {
        if (active == null) return mapper.nullNode();
        try {
            return mapper.getNodeFactory().booleanNode(plain(active.path("body").asText()).equals(plain(builtInPrompt(info))));
        } catch (IOException | IllegalStateException e) {
            return mapper.nullNode();
        }
    }

    private static String plain(String text) {
        return text.replace("\r\n", "\n").strip();
    }

    /** The program's current text of a prompt, to load into the editor; nothing is saved. */
    public ObjectNode builtIn(String key) throws IOException {
        PromptInfo info = prompt(key);
        ObjectNode out = mapper.createObjectNode();
        out.put("key", key);
        out.put("version", info.builtIn());
        out.put("text", builtInPrompt(info));
        return out;
    }

    /** How many rule instances of this rule the selected KB holds, and in how many documents; available is false when the KB cannot be read. */
    public ObjectNode kbUsage(String ruleId) {
        ObjectNode out = mapper.createObjectNode();
        Path file = kbDb.get();
        if (file == null || !Files.isRegularFile(file)) return out.put("available", false);
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setReadOnly(true);
        sqlite.setBusyTimeout(3000);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file, sqlite.toProperties())) {
            String build = currentBuild(connection);
            if (build == null) return out.put("available", false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*), COUNT(DISTINCT document_id) FROM ref_rule_instance WHERE build_id = ? AND rule_id = ?")) {
                statement.setString(1, build);
                statement.setString(2, ruleId);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    out.put("available", true).put("buildId", build).put("instances", rows.getInt(1)).put("documents", rows.getInt(2));
                    return out;
                }
            }
        } catch (SQLException e) {
            return out.put("available", false);
        }
    }

    public ObjectNode version(long versionId) throws SQLException {
        ObjectNode v = store.version(versionId);
        if (v == null) throw new NoSuchElementException("Unknown version " + versionId);
        return v;
    }

    public ArrayNode audit(String kind, String key, int limit) throws SQLException {
        return store.audit(kind == null ? null : kindOf(kind), kind == null ? null : key, limit);
    }

    public int clearAudit() throws SQLException {
        return store.clearAudit();
    }

    // ------------------------------------------------------------------ importing the built-in prompts

    /** Makes version 1 of every prompt that has none yet, from the assigner's built-in prompts; cards are never imported. */
    public synchronized ObjectNode importPrompts(String author) throws SQLException, IOException {
        int prompts = 0;
        for (PromptInfo p : PROMPTS) {
            if (!store.versions(PROMPT, p.key()).isEmpty()) continue;
            String text = builtInPrompt(p);
            long id = store.addVersion(PROMPT, p.key(), text, null, sha(text, null), author, "Copied from the program's original prompt");
            store.setActive(PROMPT, p.key(), id, author);
            prompts++;
        }
        if (prompts > 0) store.audit(author, "IMPORT", null, null, null, "Imported " + prompts + " prompt(s) from the built-in prompts");
        ObjectNode out = status();
        out.put("importedPrompts", prompts);
        return out;
    }

    // ------------------------------------------------------------------ editing

    /** Saves a new version of a prompt or a card; with {@code activate} it also becomes the active one (after the check). */
    public synchronized ObjectNode createVersion(String kind, String key, JsonNode body) throws SQLException, IOException {
        String type = kindOf(kind);
        String author = Names.text(body, "author", 100);
        String reason = Names.text(body, "reason", 500);
        String text = textOf(body, "body");
        String examples = body.path("examples").isTextual() && !body.path("examples").asText().isBlank() ? CardsFile.normalize(body.path("examples").asText()).strip() : null;
        if (PROMPT.equals(type)) {
            prompt(key);
            if (examples != null) throw new IllegalArgumentException("A prompt has no examples");
            if (text.isBlank() || text.length() > MAX_PROMPT) throw new IllegalArgumentException("The prompt must have 1 to " + MAX_PROMPT + " characters");
        } else {
            card(key);
            text = text.strip();
            if (body.path("activate").asBoolean(false) && text.contains(PLACEHOLDER)) {
                throw new IllegalStateException("This card still has " + PLACEHOLDER + " placeholders: write its guidance and binding first");
            }
            examples = checkedCard(key, text, examples);
        }
        ObjectNode active = store.active(type, key);
        if (active != null && active.path("body").asText().equals(text) && java.util.Objects.equals(emptyToNull(active.path("examples").asText(null)), examples)) {
            throw new IllegalArgumentException("Nothing changed compared with the active version");
        }
        long id = store.addVersion(type, key, text, examples, sha(text, examples), author, reason);
        store.audit(author, "CREATE", type, key, id, reason);
        if (body.path("activate").asBoolean(false)) return activate(id, body);
        return store.version(id);
    }

    /** Checks a card text and its examples; returns the examples as they are stored. Throws IllegalArgumentException with the reason. */
    private String checkedCard(String key, String text, String examples) throws IOException {
        String problem = CardsFile.problem(text, true);
        if (problem != null) throw new IllegalArgumentException("Rule card text: " + problem);
        if (examples == null) return null;
        if (ExampleSpec.isStructured(examples)) return structuredExamples(key, examples);
        String bad = CardsFile.problem(examples, false);
        if (bad != null) throw new IllegalArgumentException("Examples: " + bad);
        return examples;
    }

    // ------------------------------------------------------------------ export and import of the cards

    /** The active card of every catalog rule that has one, in catalog order, as a file body; texts only, never headers or labels. */
    public ObjectNode exportCards() throws SQLException, IOException {
        ObjectNode out = mapper.createObjectNode();
        out.put("format", EXPORT_FORMAT);
        out.put("exportedAt", java.time.Instant.now().toString());
        out.put("catalogSha256", catalogSha());
        ArrayNode cards = out.putArray("cards");
        for (CatalogRule rule : catalogRules()) {
            ObjectNode active = store.active(CARD, rule.ruleId());
            if (active == null) continue;
            ObjectNode c = cards.addObject();
            c.put("ruleId", rule.ruleId());
            c.put("name", rule.name());
            c.put("versionNo", active.path("versionNo").asInt());
            c.put("body", active.path("body").asText());
            if (!active.path("examples").isNull() && !active.path("examples").asText().isBlank()) c.put("examples", active.path("examples").asText());
            c.put("author", active.path("author").asText());
            c.put("reason", active.path("reason").asText());
            c.put("createdAt", active.path("createdAt").asText());
        }
        out.put("count", cards.size());
        return out;
    }

    private String catalogSha() throws IOException {
        return HexFormat.of().formatHex(sha256(Files.readAllBytes(config.ruleCatalog())));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Reads a card export file. Body: {author, apply, activateNew, file}. Without {@code apply} nothing is written and the answer says what
     * would happen to each card: NEW (the rule has no version yet), CHANGED (differs from every stored version), SAME (a stored version has
     * this text) or REJECTED (with the reason). With {@code apply: true} every NEW and CHANGED card is saved as a new version that is NOT
     * activated; the same checks as a normal save apply. With {@code activateNew: true} the NEW cards without placeholders are also made
     * active, all at once, after one whole-set check; if it fails they are left inactive. A card that already has versions is never
     * activated. Each card is saved on its own, so a database error part-way leaves the cards before it saved (they show as SAME).
     */
    public synchronized ObjectNode importCards(JsonNode body) throws SQLException, IOException {
        String author = Names.text(body, "author", 100);
        boolean apply = body.path("apply").asBoolean(false);
        boolean activateNew = body.path("activateNew").asBoolean(false);
        List<String> pendingKeys = new ArrayList<>();
        List<Long> pendingIds = new ArrayList<>();
        List<ObjectNode> pendingItems = new ArrayList<>();
        int willActivate = 0;
        JsonNode file = body.path("file");
        if (!EXPORT_FORMAT.equals(file.path("format").asText()) || !file.path("cards").isArray()) {
            throw new IllegalArgumentException("This is not a rule cards export file (format " + EXPORT_FORMAT + ")");
        }
        if (file.path("cards").size() > MAX_IMPORT) throw new IllegalArgumentException("A file may hold at most " + MAX_IMPORT + " cards");
        Set<String> inCatalog = new java.util.HashSet<>();
        for (CatalogRule rule : catalogRules()) inCatalog.add(rule.ruleId());
        ObjectNode out = mapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        ArrayNode warnings = out.putArray("warnings");
        if (file.has("catalogSha256") && !file.path("catalogSha256").asText().equals(catalogSha())) {
            warnings.add("The file was exported against another rule catalog; check the rejected rules");
        }
        String exportedAt = file.path("exportedAt").asText("").replaceAll("[^0-9A-Za-z:.+\\-]", "");
        if (exportedAt.length() > 40) exportedAt = exportedAt.substring(0, 40);
        Set<String> seen = new java.util.HashSet<>();
        int created = 0;
        int[] counts = new int[4];
        for (JsonNode entry : file.path("cards")) {
            String key = entry.path("ruleId").asText("");
            ObjectNode item = items.addObject();
            item.put("ruleId", key);
            item.put("name", entry.path("name").asText(""));
            String status;
            String detail = "";
            if (!Names.safe(key) || !inCatalog.contains(key)) {
                status = "REJECTED";
                detail = "The rule is not in the rule catalog";
            } else if (!seen.add(key)) {
                status = "REJECTED";
                detail = "The rule is listed twice in the file";
            } else {
                try {
                    if (!entry.path("body").isTextual()) throw new IllegalArgumentException("Missing body");
                    String text = CardsFile.normalize(entry.path("body").asText()).strip();
                    String raw = entry.path("examples").isTextual() && !entry.path("examples").asText().isBlank()
                            ? CardsFile.normalize(entry.path("examples").asText()).strip() : null;
                    String examples = checkedCard(key, text, raw);
                    String hash = sha(text, examples);
                    JsonNode stored = null;
                    ArrayNode versions = store.versions(CARD, key);
                    for (JsonNode v : versions) {
                        if (hash.equals(v.path("sha256").asText())) {
                            stored = v;
                            break;
                        }
                    }
                    ObjectNode active = store.active(CARD, key);
                    if (active != null && hash.equals(active.path("sha256").asText())) stored = active;
                    if (stored != null) {
                        status = "SAME";
                        detail = active != null && active.path("versionId").asLong() == stored.path("versionId").asLong()
                                ? "It is the active version " + stored.path("versionNo").asInt()
                                : "It is already stored as version " + stored.path("versionNo").asInt() + ", which is not active";
                    } else {
                        status = versions.isEmpty() ? "NEW" : "CHANGED";
                        detail = text.contains(PLACEHOLDER) ? "It still has " + PLACEHOLDER + " placeholders, so it cannot be activated until they are written" : "";
                        boolean activatable = "NEW".equals(status) && !text.contains(PLACEHOLDER);
                        if (activateNew && activatable) {
                            item.put("activate", true);
                            willActivate++;
                            if (!apply) detail = "Would be saved as version 1 and made active";
                        }
                        if (apply) {
                            String reason = "Imported from a file" + (exportedAt.isEmpty() ? "" : " exported " + exportedAt) + " (version " + entry.path("versionNo").asInt() + " there)";
                            long id = store.addVersion(CARD, key, text, examples, hash, author, reason);
                            store.audit(author, "IMPORT", CARD, key, id, reason);
                            item.put("versionNo", store.version(id).path("versionNo").asInt());
                            created++;
                            if (activateNew && activatable) {
                                pendingKeys.add(key);
                                pendingIds.add(id);
                                pendingItems.add(item);
                            }
                        }
                    }
                } catch (IllegalArgumentException e) {
                    status = "REJECTED";
                    detail = e.getMessage();
                }
            }
            item.put("status", status);
            item.put("detail", detail);
            counts[List.of("NEW", "CHANGED", "SAME", "REJECTED").indexOf(status)]++;
        }
        out.put("applied", apply);
        out.put("created", created);
        out.put("willActivate", willActivate);
        int activated = 0;
        if (!pendingKeys.isEmpty()) {
            String problem = null;
            try {
                for (int i = 0; i < pendingKeys.size(); i++) store.setActive(CARD, pendingKeys.get(i), pendingIds.get(i), author);
                ObjectNode result = check();
                if (!result.path("ok").asBoolean()) problem = result.path("errors").toString();
            } catch (Exception e) {
                problem = String.valueOf(e.getMessage());
            }
            if (problem != null) {
                for (String key : pendingKeys) store.clearActive(CARD, key);
                out.put("activationError", "The imported cards were saved but not activated, because the whole set did not pass the check: " + problem);
            } else {
                for (int i = 0; i < pendingKeys.size(); i++) {
                    store.audit(author, "ACTIVATE", CARD, pendingKeys.get(i), pendingIds.get(i), "Made active by the import: the rule had no card");
                    pendingItems.get(i).put("activated", true);
                }
                activated = pendingKeys.size();
            }
        }
        out.put("activated", activated);
        out.put("new", counts[0]);
        out.put("changed", counts[1]);
        out.put("same", counts[2]);
        out.put("rejected", counts[3]);
        return out;
    }

    /** Makes a version the active one of its item, once the whole set passes the check; recorded with who and why. */
    public synchronized ObjectNode activate(long versionId, JsonNode body) throws SQLException, IOException {
        String author = Names.text(body, "author", 100);
        String reason = Names.text(body, "reason", 500);
        ObjectNode v = version(versionId);
        if (CARD.equals(v.path("kind").asText()) && v.path("body").asText().contains(PLACEHOLDER)) {
            throw new IllegalStateException("This card still has " + PLACEHOLDER + " placeholders: write its guidance and binding, save a new version, then activate that");
        }
        ObjectNode result = checkSet(v, Set.of());
        if (!result.path("ok").asBoolean()) {
            throw new IllegalStateException("The instructions do not pass the check, so this version was not activated: " + result.path("errors"));
        }
        store.setActive(v.path("kind").asText(), v.path("key").asText(), versionId, author);
        store.audit(author, "ACTIVATE", v.path("kind").asText(), v.path("key").asText(), versionId, reason);
        return item(v.path("kind").asText().equals(PROMPT) ? "prompts" : "cards", v.path("key").asText());
    }

    // ------------------------------------------------------------------ structured examples

    /** The parameters of a rule as the catalog defines them: group, name, types, nullable, repeatable, group required, instruction. */
    ObjectNode ruleContract(String ruleId) throws IOException {
        Path file = config.ruleCatalog();
        if (!Files.isRegularFile(file)) throw new IllegalStateException("The rule catalog is missing: " + file);
        for (JsonNode rule : mapper.readTree(file.toFile()).path("rules")) {
            if (!rule.path("ruleId").asText().equals(ruleId)) continue;
            ObjectNode out = mapper.createObjectNode();
            out.put("ruleId", ruleId);
            out.put("name", rule.path("humanReadableName").asText());
            ArrayNode parameters = out.putArray("parameters");
            for (JsonNode group : rule.path("parameterGroups")) {
                String name = group.path("name").asText("");
                for (JsonNode p : group.path("parameters")) {
                    ObjectNode o = parameters.addObject();
                    o.put("group", name.isEmpty() ? "Main" : name);
                    o.put("name", p.path("parameterName").asText());
                    o.set("types", p.path("parameterType"));
                    o.put("nullable", p.path("canBeNull").asBoolean(false));
                    o.put("repeatable", group.path("canRepeat").asBoolean(false));
                    o.put("groupRequired", group.path("minOccurrences").isMissingNode() || group.path("minOccurrences").asInt() > 0);
                    o.put("instruction", p.path("instruction").asText(""));
                }
            }
            return out;
        }
        throw new NoSuchElementException("Unknown rule " + ruleId);
    }

    /** What the example form of a rule offers: its parameters, the choices, a blank example and hints from the card text. */
    public ObjectNode exampleTemplate(String ruleId) throws SQLException, IOException {
        CatalogRule rule = card(ruleId);
        ObjectNode contract = ruleContract(ruleId);
        ObjectNode out = mapper.createObjectNode();
        out.put("ruleId", ruleId);
        out.put("name", rule.name());
        out.set("parameters", contract.path("parameters"));
        out.set("choices", ExampleSpec.choices(mapper));
        out.set("blank", ExampleSpec.blank(mapper, contract));
        ObjectNode active = store.active(CARD, ruleId);
        String text = active == null ? "Purpose: " + rule.description() : active.path("body").asText();
        ArrayNode hints = out.putArray("hints");
        java.util.regex.Matcher purpose = java.util.regex.Pattern.compile("(?m)^Purpose: (.+)$").matcher(text);
        if (purpose.find()) hints.add(purpose.group(1).strip());
        java.util.regex.Matcher guidance = java.util.regex.Pattern.compile("(?s)RULE GUIDANCE\\n(.*?)(?:\\n\\n|$)").matcher(text);
        if (guidance.find()) {
            for (String line : guidance.group(1).split("\n")) if (line.startsWith("- ") && hints.size() < 4) hints.add(line.substring(2).strip());
        }
        return out;
    }

    /** Checks structured examples of a rule and shows the text the model would get; never saves anything. */
    public ObjectNode previewExamples(String ruleId, JsonNode body) throws IOException {
        card(ruleId);
        ObjectNode out = mapper.createObjectNode();
        String problem = ExampleSpec.problem(body.path("examples"), ruleContract(ruleId));
        if (problem == null) {
            String text = ExampleSpec.render(body.path("examples"));
            problem = CardsFile.problem(text, false);
            if (problem == null) out.put("text", text);
        }
        out.put("ok", problem == null);
        out.put("problem", problem);
        return out;
    }

    /** The examples checked and written in a steady layout, so a version compares line by line. */
    private String structuredExamples(String ruleId, String text) throws IOException {
        JsonNode json;
        try {
            json = mapper.readTree(text);
        } catch (IOException e) {
            throw new IllegalArgumentException("Examples: the structured examples are not valid JSON");
        }
        String bad = ExampleSpec.problem(json, ruleContract(ruleId));
        if (bad == null) bad = CardsFile.problem(ExampleSpec.render(json), false);
        if (bad != null) throw new IllegalArgumentException("Examples: " + bad);
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(json).replace("\r\n", "\n");
    }

    // ------------------------------------------------------------------ checking and assembling

    /** Checks the active instructions as a whole, without any model call. */
    public ObjectNode check() throws SQLException, IOException {
        return checkSet(null, Set.of());
    }

    private ObjectNode checkSet(ObjectNode override, Set<String> examples) throws SQLException, IOException {
        Assembled set = assemble(override, examples, false);
        Path dir = config.workDir().resolve("instructions").resolve("check").resolve(UUID.randomUUID().toString());
        try {
            write(set, dir);
            List<String> lines = new ArrayList<>();
            int exit = launcher.run(ToolRunner.command(config.assignerJar(), "check-instructions", "--rule-catalog", config.ruleCatalog().toString(),
                    "--rule-cards", dir.resolve("rule_cards.md").toString(), "--prompt-placement", dir.resolve("prompt_placement.md").toString(),
                    "--prompt-extension", dir.resolve("prompt_extension.md").toString(), "--prompt-suggestion", dir.resolve("prompt_suggestion.md").toString(),
                    "--prompt-markup", dir.resolve("prompt_markup.md").toString()),
                    config.workDir(), lines::add, () -> false);
            String line = lines.stream().filter(l -> l.startsWith("RESULT ")).reduce((a, b) -> b).orElse(null);
            if (line == null) {
                ObjectNode failed = mapper.createObjectNode().put("ok", false);
                failed.putArray("errors").add("The check did not report (exit code " + exit + ")");
                return failed;
            }
            ObjectNode result = (ObjectNode) mapper.readTree(line.substring("RESULT ".length()));
            ArrayNode warnings = result.putArray("warnings");
            for (CatalogRule rule : set.missing()) warnings.add("Rule " + rule.name() + " has no active card; it is not offered in Suggest and reaches Judge with its catalog definition only");
            for (String key : set.ignored()) warnings.add("Card " + key + " is not in the rule catalog and is left out");
            return result;
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("The check could not run: " + e.getMessage(), e);
        } finally {
            FileTools.deleteInside(config.workDir(), dir);
        }
    }

    /**
     * Freezes the active instructions (and the examples of the chosen cards) into a folder a run can use: the same set
     * always gives the same snapshot. Needs the prompts to be imported, the selected KB to be readable and a card to be active.
     */
    public synchronized Snapshot snapshot(Set<String> exampleRuleIds) throws SQLException, IOException {
        Assembled set = assemble(null, exampleRuleIds, true);
        if (set.cardCount() == 0) throw new IllegalStateException("No rule card is active: create the rule cards in Manage Instructions first");
        String hash = sha(String.join("\u0000", set.prompts().get("PLACEMENT"), set.prompts().get("EXTENSION"), set.prompts().get("SUGGESTION"),
                set.prompts().get("MARKUP")), set.cardsText());
        long id = store.snapshotByHash(hash);
        boolean created = false;
        if (id < 0) {
            id = store.addSnapshot(hash, set.manifest());
            created = true;
        }
        Path dir = config.workDir().resolve("instructions").resolve("snapshots").resolve("s" + id);
        if (created || !Files.isRegularFile(dir.resolve("rule_cards.md"))) {
            try {
                write(set, dir);
                Files.writeString(dir.resolve("manifest.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(set.manifest()), StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException e) {
                if (created) store.deleteSnapshot(id);
                throw e;
            }
        }
        ObjectNode manifest = store.snapshot(id);
        return new Snapshot(id, dir, "dyn-" + id, dir.resolve("prompt_placement.md"), dir.resolve("prompt_extension.md"), dir.resolve("prompt_suggestion.md"),
                dir.resolve("prompt_markup.md"), dir.resolve("rule_cards.md"), manifest);
    }

    /** The cards that have examples in their active version, for the choice at run time. */
    public ArrayNode cardsWithExamples() throws SQLException, IOException {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode item : cardItems()) if (item.path("hasExamples").asBoolean()) out.add(item);
        return out;
    }

    /** The manifest of a snapshot a run used, or null. */
    public ObjectNode snapshotManifest(long id) throws SQLException {
        return store.snapshot(id);
    }

    private record Assembled(Map<String, String> prompts, String cardsText, ObjectNode manifest, int cardCount, List<CatalogRule> missing,
            List<String> ignored) {}

    /**
     * The prompts and the generated cards file: each catalog rule with an active card (or the override version) in catalog order.
     * With {@code rated} the KB must be readable, since each card's observed confidence comes from it.
     */
    private Assembled assemble(ObjectNode override, Set<String> exampleRuleIds, boolean rated) throws SQLException, IOException {
        Map<String, String> prompts = new LinkedHashMap<>();
        ObjectNode manifest = mapper.createObjectNode();
        ObjectNode promptVersions = manifest.putObject("prompts");
        for (PromptInfo p : PROMPTS) {
            ObjectNode v = chosen(PROMPT, p.key(), override);
            prompts.put(p.key(), v.path("body").asText());
            promptVersions.putObject(p.key()).put("versionId", v.path("versionId").asLong()).put("versionNo", v.path("versionNo").asInt())
                    .put("sha256", v.path("sha256").asText());
        }
        Map<String, int[]> usage = usageByRule();
        if (rated && usage == null) throw new IllegalStateException("The selected KB cannot be read, so the rule cards cannot be rated: choose a KB first");
        List<CardsFile.Entry> entries = new ArrayList<>();
        List<CatalogRule> missing = new ArrayList<>();
        ObjectNode cardVersions = manifest.putObject("cards");
        ArrayNode included = manifest.putArray("examplesIncluded");
        List<CatalogRule> catalog = catalogRules();
        for (CatalogRule rule : catalog) {
            ObjectNode v = chosenCard(rule.ruleId(), override);
            if (v == null) {
                missing.add(rule);
                continue;
            }
            String body = v.path("body").asText();
            String examples = v.path("examples").isTextual() ? v.path("examples").asText() : "";
            if (exampleRuleIds.contains(rule.ruleId()) && !examples.isBlank()) {
                body = body + "\n\n" + ExampleSpec.forModel(examples.strip(), mapper);
                included.add(rule.ruleId());
            }
            int[] counts = usage == null ? null : usage.getOrDefault(rule.ruleId(), new int[2]);
            entries.add(new CardsFile.Entry(rule.ruleId(), rule.name(), rule.category(), counts == null ? null : observedOf(counts[0], counts[1]), body));
            cardVersions.putObject(rule.ruleId()).put("versionId", v.path("versionId").asLong()).put("versionNo", v.path("versionNo").asInt());
        }
        String cardsText = CardsFile.render(entries);
        manifest.put("cardsSha256", sha(cardsText, null));
        return new Assembled(prompts, cardsText, manifest, entries.size(), missing, unknownCardKeys(catalog));
    }

    /** The active version of an item, or {@code override} when that is a version of the same item. */
    private ObjectNode chosen(String kind, String key, ObjectNode override) throws SQLException {
        if (override != null && override.path("kind").asText().equals(kind) && override.path("key").asText().equals(key)) return override;
        ObjectNode active = store.active(kind, key);
        if (active == null) throw new IllegalStateException("The instructions are not imported yet: " + kind.toLowerCase() + " " + key + " has no version");
        return active;
    }

    /** The active version of a card, {@code override} when that is a version of the same card, or null when the rule has no active card. */
    private ObjectNode chosenCard(String ruleId, ObjectNode override) throws SQLException {
        if (override != null && CARD.equals(override.path("kind").asText()) && override.path("key").asText().equals(ruleId)) return override;
        return store.active(CARD, ruleId);
    }

    private void write(Assembled set, Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("prompt_placement.md"), set.prompts().get("PLACEMENT"), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("prompt_extension.md"), set.prompts().get("EXTENSION"), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("prompt_suggestion.md"), set.prompts().get("SUGGESTION"), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("prompt_markup.md"), set.prompts().get("MARKUP"), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("rule_cards.md"), set.cardsText(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ the rule catalog

    /** The rules of the catalog in file order: the one source of rule identity, names and parameter contracts. */
    List<CatalogRule> catalogRules() throws IOException {
        Path file = config.ruleCatalog();
        if (!Files.isRegularFile(file)) throw new IllegalStateException("The rule catalog is missing: " + file);
        JsonNode root = mapper.readTree(file.toFile());
        Map<String, String> categories = new LinkedHashMap<>();
        for (JsonNode c : root.path("ruleCategories")) categories.put(c.path("categoryId").asText(), c.path("humanReadableName").asText());
        List<CatalogRule> out = new ArrayList<>();
        for (JsonNode r : root.path("rules")) {
            out.add(new CatalogRule(r.path("ruleId").asText(), r.path("humanReadableName").asText(),
                    categories.getOrDefault(r.path("categoryId").asText(), ""), r.path("descriptionText").asText("")));
        }
        return out;
    }

    private CatalogRule card(String key) throws IOException {
        return catalogRules().stream().filter(c -> c.ruleId().equals(key)).findFirst().orElseThrow(() -> new NoSuchElementException("Unknown rule card " + key));
    }

    /** The catalog rules that have no active card. */
    private List<CatalogRule> missingRules() throws SQLException, IOException {
        List<CatalogRule> out = new ArrayList<>();
        for (CatalogRule rule : catalogRules()) if (store.active(CARD, rule.ruleId()) == null) out.add(rule);
        return out;
    }

    /** Stored cards whose rule is not in the catalog: they are never sent and cannot be edited. */
    private List<String> unknownCardKeys() throws SQLException, IOException {
        return unknownCardKeys(catalogRules());
    }

    private List<String> unknownCardKeys(List<CatalogRule> catalog) throws SQLException {
        Set<String> ids = new java.util.HashSet<>();
        for (CatalogRule rule : catalog) ids.add(rule.ruleId());
        List<String> out = new ArrayList<>();
        for (JsonNode item : store.items(CARD)) if (!ids.contains(item.path("key").asText())) out.add(item.path("key").asText());
        return out;
    }

    /** The catalog rules without an active card, each with whether a draft already waits for its text. */
    public ArrayNode missingCards() throws SQLException, IOException {
        ArrayNode out = mapper.createArrayNode();
        for (CatalogRule rule : missingRules()) {
            out.addObject().put("key", rule.ruleId()).put("name", rule.name()).put("category", rule.category())
                    .put("hasDraft", !store.versions(CARD, rule.ruleId()).isEmpty());
        }
        return out;
    }

    /**
     * Saves a skeleton from the catalog as version 1 of a rule that has no card yet; it is never activated. A person writes the
     * guidance and binding, saves a new version and activates that one.
     */
    public synchronized ObjectNode createDraft(String ruleId, JsonNode body) throws SQLException, IOException {
        String author = Names.text(body, "author", 100);
        CatalogRule rule = card(ruleId);
        if (!store.versions(CARD, ruleId).isEmpty()) throw new IllegalArgumentException("Rule " + rule.name() + " already has a card");
        String purpose = rule.description().replaceAll("\\s+", " ").strip();
        String text = "RULE CONTEXT \u2014 " + rule.name() + " (" + ruleId + ")\nCategory: " + rule.category() + "\nPurpose: " + (purpose.isEmpty() ? rule.name() : purpose)
                + "\n\nPARAMETER CONSTRAINTS (names, types, nullability, repeatability and group status are in the rule definition)\n"
                + "- All referenced objects must resolve in the current document/package, and the proposed instance must not duplicate an existing instance.\n\n"
                + "RULE GUIDANCE\n- " + PLACEHOLDER + " When to use this rule and what to confirm first.\n\n"
                + "BINDING (which table objects each parameter group uses)\n- " + PLACEHOLDER + " Which table objects each parameter group uses.";
        String problem = CardsFile.problem(text, true);
        if (problem != null) throw new IllegalStateException("The draft is not valid: " + problem);
        long id = store.addVersion(CARD, ruleId, text, null, sha(text, null), author, "Draft made from the rule catalog");
        store.audit(author, "CREATE", CARD, ruleId, id, "Draft made from the rule catalog");
        return store.version(id);
    }

    /** HIGH: 20 or more instances in 3 or more documents; MEDIUM: 5 in 2; LOW: some instance; NONE: no instance in the KB. */
    public static String observedOf(int instances, int documents) {
        if (instances <= 0) return "NONE";
        if (instances >= 20 && documents >= 3) return "HIGH";
        if (instances >= 5 && documents >= 2) return "MEDIUM";
        return "LOW";
    }

    /** Instances and documents per rule id in the selected KB's current build; null when the KB cannot be read. */
    private Map<String, int[]> usageByRule() {
        Path file = kbDb.get();
        if (file == null || !Files.isRegularFile(file)) return null;
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setReadOnly(true);
        sqlite.setBusyTimeout(3000);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file, sqlite.toProperties())) {
            String build = currentBuild(connection);
            if (build == null) return null;
            Map<String, int[]> out = new java.util.HashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT rule_id, COUNT(*), COUNT(DISTINCT document_id) FROM ref_rule_instance WHERE build_id = ? GROUP BY rule_id")) {
                statement.setString(1, build);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) out.put(rows.getString(1), new int[] {rows.getInt(2), rows.getInt(3)});
                }
            }
            return out;
        } catch (SQLException e) {
            return null;
        }
    }

    private static String currentBuild(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT build_id FROM ref_build ORDER BY (active_flag = 1 AND status = 'PUBLISHED') DESC, created_at DESC LIMIT 1");
             ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static PromptInfo prompt(String key) {
        return PROMPTS.stream().filter(p -> p.key().equals(key)).findFirst().orElseThrow(() -> new NoSuchElementException("Unknown prompt " + key));
    }

    /**
     * The system prompt a run from before the call log was given: the snapshot file for "dyn-N", the built-in text when the
     * version is the current built-in one. Null when it cannot be told; kind is PLACEMENT, EXTENSION, SUGGESTION or MARKUP.
     */
    public String promptOfVersion(String kind, String promptVersion) throws IOException {
        PromptInfo info = prompt(kind);
        if (promptVersion == null) return null;
        if (promptVersion.matches("dyn-\\d{1,12}")) {
            String file = switch (kind) {
                case "PLACEMENT" -> "prompt_placement.md";
                case "EXTENSION" -> "prompt_extension.md";
                case "MARKUP" -> "prompt_markup.md";
                default -> "prompt_suggestion.md";
            };
            Path path = config.workDir().resolve("instructions").resolve("snapshots").resolve("s" + promptVersion.substring(4)).resolve(file);
            return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        }
        return promptVersion.equals(info.builtIn()) ? builtInPrompt(info) : null;
    }

    private String builtInPrompt(PromptInfo info) throws IOException {
        Path jar = config.assignerJar();
        if (!Files.isRegularFile(jar)) throw new IllegalStateException("The assigner jar is missing: " + jar + " (build KB_Rules_Assigner)");
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry(info.resource());
            if (entry == null) throw new IllegalStateException("The assigner jar has no " + info.resource());
            try (var in = zip.getInputStream(entry)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static String kindOf(String kind) {
        return switch (kind == null ? "" : kind) {
            case "prompts", "PROMPT" -> PROMPT;
            case "cards", "CARD" -> CARD;
            default -> throw new NoSuchElementException("Unknown kind " + kind);
        };
    }

    private static String textOf(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isTextual()) throw new IllegalArgumentException("Missing " + field);
        return CardsFile.normalize(node.asText());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String sha(String text, String more) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(text.getBytes(StandardCharsets.UTF_8));
            if (more != null) digest.update(("\u0000" + more).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
