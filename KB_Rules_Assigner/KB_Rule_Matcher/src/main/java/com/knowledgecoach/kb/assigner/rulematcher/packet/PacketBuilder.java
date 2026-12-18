package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: builds the judgement packets of one target: its tables, the parent's source tables, rules and items.
 * Place: copied from the Studio's JudgementPacketBuilder (configuration kz); it reads no engine proposal signal.
 * Contract: KB coordinates of each parameter, never the engine's target cells; an external reference has only its form.
 * Verification: PacketBuilderTest.
 */
public final class PacketBuilder implements PacketSource {
    static final int CELL_CAP = 400;
    static final int MAX_ITEMS_PER_CHUNK = 40;
    static final int MAX_CHUNK_CHARS = 120_000;

    private final KbDatabase kb;
    private final Path preparedTarget;
    private final RuleContext rules;
    private final ObjectMapper mapper;

    public PacketBuilder(KbDatabase kb, Path preparedTarget, Path ruleCatalog, Path ruleCards, ObjectMapper mapper) {
        this.kb = kb;
        this.preparedTarget = preparedTarget;
        this.rules = new RuleContext(mapper, ruleCatalog, ruleCards);
        this.mapper = mapper;
    }

    @Override
    public List<Chunk> chunks(String targetCode, RunView run) throws IOException {
        try (Connection connection = kb.connect()) {
            return build(targetCode, run, connection);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Cannot build packets for " + targetCode + ": " + e.getMessage(), e);
        }
    }

    private List<Chunk> build(String code, RunView run, Connection connection) throws Exception {
        TargetView target = TargetView.load(preparedTarget, mapper);
        KbSource source = new KbSource(connection, run.buildId(), run.parentDocumentId(), mapper);
        List<JsonNode> placements = new ArrayList<>();
        run.json().path("placements").forEach(placements::add);

        Set<Integer> wanted = new LinkedHashSet<>();
        for (JsonNode pl : placements) {
            for (JsonNode p : pl.path("parameters")) {
                if (isExternal(p)) continue;
                Integer t = sourceOrdinal(p, "sourceTableOrdinal");
                if (t != null) wanted.add(t);
            }
        }
        Map<Integer, List<List<String>>> kbTables = source.tables(wanted);

        List<ObjectNode> items = new ArrayList<>();
        Map<Integer, List<ObjectNode>> groups = new TreeMap<>();
        for (int i = 1; i <= placements.size(); i++) {
            JsonNode pl = placements.get(i - 1);
            if (isRecipe(pl)) continue;
            ObjectNode item = mapper.createObjectNode();
            item.put("itemId", code + "-" + String.format("%03d", i));
            item.put("ruleId", pl.path("ruleId").asText());
            item.put("ruleName", pl.path("ruleName").asText());
            ArrayNode locs = item.putArray("locationParameters");
            ArrayNode preserved = item.putArray("preservedParameters");
            Integer firstKbTable = null;
            for (JsonNode p : pl.path("parameters")) {
                Integer kt = sourceOrdinal(p, "sourceTableOrdinal"), kr = sourceOrdinal(p, "sourceRowOrdinal"),
                        kc = sourceOrdinal(p, "sourceCellOrdinal");
                String key = "g" + p.path("groupPosition").asInt() + ".p" + p.path("parameterPosition").asInt()
                        + ".r" + p.path("repetitionIndex").asInt();
                JsonNode evidence = p.path("alignmentEvidence");
                String sourceId = sourceObjectId(p);
                if (isExternal(p)) {
                    ObjectNode loc = locs.addObject();
                    loc.put("key", key);
                    loc.put("role", p.path("role").asText());
                    putText(loc, "roleKind", p.path("roleKind"));
                    loc.putNull("kbAt");
                    loc.putNull("kbCellText");
                    loc.putNull("kbRowCells");
                    loc.putNull("kbControl");
                    putText(loc, "kbSourceKind", evidence.path("sourceObjectType"));
                    loc.put("kbSourceOutsideDocument", true);
                    String form = p.path("sourceObjectPk").canConvertToLong() ? source.formCodeOfObject(p.path("sourceObjectPk").asLong()) : null;
                    if (form == null) loc.putNull("kbSourceForm"); else loc.put("kbSourceForm", form);
                    continue;
                }
                if (kt == null) {
                    if (!evidence.path("sourceObjectType").asText("").isEmpty()) {
                        ObjectNode loc = locs.addObject();
                        loc.put("key", key);
                        loc.put("role", p.path("role").asText());
                        putText(loc, "roleKind", p.path("roleKind"));
                        loc.putNull("kbAt");
                        putText(loc, "kbCellText", evidence.path("sourceSemanticContext"));
                        loc.putNull("kbRowCells");
                        putText(loc, "kbExpectedControl", evidence.path("expectedControlSignature"));
                        putText(loc, "kbSourceKind", evidence.path("sourceObjectType"));
                        enrich(loc, source, sourceId, null, true);
                    } else {
                        ObjectNode o = preserved.addObject();
                        o.put("key", key);
                        o.put("role", p.path("role").asText());
                    }
                    continue;
                }
                List<List<String>> table = kbTables.getOrDefault(kt, List.of());
                List<String> row = kr != null && kr > 0 && kr <= table.size() ? table.get(kr - 1) : null;
                ObjectNode loc = locs.addObject();
                loc.put("key", key);
                loc.put("role", p.path("role").asText());
                putText(loc, "roleKind", p.path("roleKind"));
                ObjectNode at = loc.putObject("kbAt");
                at.put("T", kt);
                putInt(at, "R", kr);
                putInt(at, "C", kc);
                if (row != null && kc != null && kc > 0 && kc <= row.size()) loc.put("kbCellText", row.get(kc - 1));
                else loc.putNull("kbCellText");
                if (row != null) {
                    ArrayNode cells = loc.putArray("kbRowCells");
                    row.forEach(cells::add);
                } else loc.putNull("kbRowCells");
                enrich(loc, source, sourceId, new int[] {kt, kr == null ? 0 : kr, kc == null ? 0 : kc}, false);
                if (firstKbTable == null) firstKbTable = kt;
            }
            items.add(item);
            groups.computeIfAbsent(firstKbTable == null ? 0 : firstKbTable, k -> new ArrayList<>()).add(item);
        }

        ArrayNode overview = mapper.createArrayNode();
        for (int t = 1; t <= target.grids.size(); t++) {
            List<List<String>> rows = target.grids.get(t - 1);
            ObjectNode o = overview.addObject();
            o.put("T", t);
            o.put("rows", rows.size());
            o.put("cols", rows.stream().mapToInt(List::size).max().orElse(0));
            ArrayNode header = o.putArray("headerRow");
            if (!rows.isEmpty()) rows.get(0).forEach(header::add);
        }
        Set<String> ruleIds = new LinkedHashSet<>();
        for (ObjectNode it : items) ruleIds.add(it.path("ruleId").asText());
        Map<String, ObjectNode> ruleDefinitions = rules.forRules(ruleIds);

        List<Chunk> chunks = new ArrayList<>();
        for (List<ObjectNode> group : groups.values()) {
            for (List<ObjectNode> part : split(group, target, kbTables, code, overview, ruleDefinitions, target.comments)) {
                ObjectNode packet = packet(code, overview, target, kbTables, target.comments, ruleDefinitions, part);
                chunks.add(new Chunk(code + "_kz_chunk" + String.format("%02d", chunks.size() + 1), packet));
            }
        }
        return chunks;
    }

    private List<List<ObjectNode>> split(List<ObjectNode> group, TargetView target, Map<Integer, List<List<String>>> kbTables,
            String code, ArrayNode overview, Map<String, ObjectNode> ruleDefinitions, ArrayNode comments) {
        List<List<ObjectNode>> out = new ArrayList<>();
        for (int n = 0; n < group.size(); n += MAX_ITEMS_PER_CHUNK) {
            out.addAll(shrink(group.subList(n, Math.min(group.size(), n + MAX_ITEMS_PER_CHUNK)), target, kbTables, code, overview,
                    ruleDefinitions, comments));
        }
        return out;
    }

    private List<List<ObjectNode>> shrink(List<ObjectNode> part, TargetView target, Map<Integer, List<List<String>>> kbTables,
            String code, ArrayNode overview, Map<String, ObjectNode> ruleDefinitions, ArrayNode comments) {
        if (part.size() > 1 && packet(code, overview, target, kbTables, comments, ruleDefinitions, part).toString().length() > MAX_CHUNK_CHARS) {
            int half = part.size() / 2;
            List<List<ObjectNode>> out = new ArrayList<>();
            out.addAll(shrink(part.subList(0, half), target, kbTables, code, overview, ruleDefinitions, comments));
            out.addAll(shrink(part.subList(half, part.size()), target, kbTables, code, overview, ruleDefinitions, comments));
            return out;
        }
        return List.of(new ArrayList<>(part));
    }

    private ObjectNode packet(String code, ArrayNode overview, TargetView target, Map<Integer, List<List<String>>> kbTables,
            ArrayNode comments, Map<String, ObjectNode> ruleDefinitions, List<ObjectNode> part) {
        ObjectNode packet = mapper.createObjectNode();
        ObjectNode document = packet.putObject("document");
        document.put("code", code);
        document.set("targetTablesOverview", overview);
        ArrayNode tables = packet.putArray("targetTables");
        for (int t = 1; t <= target.grids.size(); t++) {
            ObjectNode o = tables.addObject();
            o.put("T", t);
            ArrayNode rows = o.putArray("rows");
            for (List<String> r : target.grids.get(t - 1)) {
                ArrayNode cells = rows.addArray();
                r.forEach(cells::add);
            }
        }
        TreeMap<Integer, Boolean> kts = new TreeMap<>();
        for (ObjectNode it : part) {
            for (JsonNode l : it.path("locationParameters")) {
                if (l.path("kbAt").isObject()) kts.put(l.path("kbAt").path("T").asInt(), true);
            }
        }
        ArrayNode kbSource = packet.putArray("kbSourceTables");
        for (Integer t : kts.keySet()) {
            ObjectNode o = kbSource.addObject();
            o.put("kbT", t);
            ArrayNode rows = o.putArray("rows");
            for (List<String> r : kbTables.getOrDefault(t, List.of())) {
                ArrayNode cells = rows.addArray();
                r.forEach(cells::add);
            }
        }
        packet.set("targetDocumentComments", comments);
        ObjectNode defs = packet.putObject("ruleDefinitions");
        Set<String> ids = new LinkedHashSet<>();
        for (ObjectNode it : part) ids.add(it.path("ruleId").asText());
        for (String id : ids) defs.set(id, ruleDefinitions.get(id));
        ArrayNode packetItems = packet.putArray("items");
        for (ObjectNode it : part) packetItems.add(shareRepeatedRows(it.deepCopy()));
        return packet;
    }

    /** A KB row or column view shown for several parameters of one item is written once; the others say which parameter shows it. */
    static ObjectNode shareRepeatedRows(ObjectNode item) {
        for (String field : new String[] {"kbHtmlRow", "kbHtmlColumn", "kbHtmlSection"}) {
            Map<JsonNode, String> shownBy = new java.util.HashMap<>();
            for (JsonNode l : item.path("locationParameters")) {
                JsonNode view = l.path(field);
                if (!view.isObject() || view.has("sameAs")) continue;
                String first = shownBy.putIfAbsent(view, l.path("key").asText());
                if (first != null) ((ObjectNode) l).putObject(field).put("sameAs", first);
            }
        }
        return item;
    }

    /** The engine kept this parameter as a reference into another KB document, so the parent has no cell for it. */
    private static boolean isExternal(JsonNode p) {
        return "PRESERVE_EXTERNAL_REFERENCE".equals(p.path("mappingMethod").asText());
    }

    private void enrich(ObjectNode loc, KbSource source, String sourceId, int[] kbAt, boolean htmlOnly) throws Exception {
        ObjectNode control = null;
        if (kbAt != null) control = source.controlForCell(kbAt[0], kbAt[1], kbAt[2]);
        else if (sourceId != null) control = source.controlForHtmlObject(sourceId);
        if (control == null) loc.putNull("kbControl"); else loc.set("kbControl", control);
        ArrayNode comments = loc.putArray("kbComments");
        if (sourceId != null) source.comments(sourceId).forEach(comments::add);
        if (htmlOnly && sourceId != null) {
            ObjectNode row = source.htmlRow(sourceId);
            if (row != null) loc.set("kbHtmlRow", row);
            ObjectNode column = source.htmlColumn(sourceId);
            if (column != null) loc.set("kbHtmlColumn", column);
            ObjectNode section = source.htmlSection(sourceId);
            if (section != null) loc.set("kbHtmlSection", section);
        }
    }

    private static Integer sourceOrdinal(JsonNode p, String field) {
        JsonNode v = p.path("alignmentEvidence").path(field);
        return v.isNumber() ? v.asInt() : null;
    }

    private static String sourceObjectId(JsonNode p) {
        String id = p.path("sourceObjectId").asText("");
        return id.isEmpty() ? null : id;
    }

    private static boolean isRecipe(JsonNode pl) {
        boolean recipe = false, hasSource = false;
        for (JsonNode p : pl.path("parameters")) {
            JsonNode e = p.path("alignmentEvidence");
            if (e.has("recipeKey")) recipe = true;
            if (e.path("sourceTableOrdinal").isNumber() || !e.path("sourceObjectType").asText("").isEmpty()) hasSource = true;
        }
        return recipe && !hasSource;
    }

    private static void putText(ObjectNode node, String field, JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) node.putNull(field); else node.put(field, value.asText());
    }

    private static void putInt(ObjectNode node, String field, Integer value) {
        if (value == null) node.putNull(field); else node.put(field, value);
    }

    static String cap(String text, int n) { return text.length() <= n ? text : text.substring(0, n) + "…"; }

    static String slice(String text, int n) { return text.length() <= n ? text : text.substring(0, n); }

    static String norm(String text) { return text == null ? "" : String.join(" ", text.trim().split("\\s+")).trim(); }
}
