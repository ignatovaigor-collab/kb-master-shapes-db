package com.knowledgecoach.kb.assigner.rulematcher.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import java.util.List;

/**
 * Purpose: what the extension pass reads of a finished placement job: its chunk packets and its usable decisions.
 * Place: loaded from the run database; it holds no engine result and no answer key, only what pass 1 saw and decided.
 */
public record ExtensionInput(String code, List<JsonNode> packets, List<ObjectNode> decisions) {

    public static ExtensionInput load(JudgementStore store, String placementJobId, String code) throws Exception {
        return new ExtensionInput(code, store.chunkPackets(placementJobId, code), store.decisions(placementJobId, code));
    }
}
