package com.knowledgecoach.kb.assigner.rulematcher.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Purpose: builds the extension packets: the candidates of a plan, split into chunks, each with its tables and rules.
 * Place: the packet() of the experiment's run_ext.py; one packet per call, in the experiment one call per document.
 * Contract: a packet holds the target's visible text, comments, rule definitions and candidates with examples only.
 * Verification: ExtensionCandidatesTest.
 */
public final class ExtensionPacketSource implements PacketSource {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final ExtensionPlan plan;
    private final ExtensionConfig config;

    public ExtensionPacketSource(ExtensionPlan plan, ExtensionConfig config) {
        this.plan = plan;
        this.config = config;
    }

    @Override
    public List<Chunk> chunks(String targetCode, RunView run) throws IOException {
        List<Chunk> chunks = new ArrayList<>();
        List<ObjectNode> all = plan.candidates();
        for (int from = 0; from < all.size(); from += config.maxCandidatesPerChunk()) {
            List<ObjectNode> part = all.subList(from, Math.min(all.size(), from + config.maxCandidatesPerChunk()));
            chunks.add(new Chunk(String.format("%s_ext_chunk%02d", plan.code(), chunks.size() + 1), packet(part)));
        }
        return chunks;
    }

    ObjectNode packet(List<ObjectNode> part) {
        ObjectNode packet = NODES.objectNode();
        ObjectNode document = packet.putObject("document");
        document.put("code", plan.code());
        document.set("targetTablesOverview", plan.overview());
        Set<Integer> tables = new LinkedHashSet<>();
        Set<String> rules = new LinkedHashSet<>();
        for (ObjectNode c : part) {
            tables.add(c.path("T").asInt());
            rules.add(c.path("ruleId").asText());
        }
        ArrayNode targetTables = packet.putArray("targetTables");
        for (int t : tables) {
            ObjectNode table = targetTables.addObject();
            table.put("T", t);
            table.set("rows", plan.grids().get(t));
        }
        packet.set("targetDocumentComments", plan.comments());
        ObjectNode definitions = packet.putObject("ruleDefinitions");
        for (String id : rules) definitions.set(id, plan.ruleDefinitions().get(id));
        ArrayNode candidates = packet.putArray("candidates");
        for (ObjectNode c : part) {
            ObjectNode candidate = candidates.addObject();
            for (String field : List.of("candId", "ruleId", "ruleName", "T", "R", "cells", "targetRowText")) {
                candidate.set(field, c.get(field));
            }
            ArrayNode examples = candidate.putArray("examples");
            JsonNode rows = plan.grids().get(c.path("T").asInt());
            for (JsonNode e : c.path("examples")) {
                ObjectNode example = examples.addObject();
                example.set("kbRowLabel", e.path("kbRowLabel"));
                example.put("R", e.path("targetRow").asInt());
                example.set("targetRowText", rows.get(e.path("targetRow").asInt() - 1));
            }
        }
        return packet;
    }
}
