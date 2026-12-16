package com.knowledgecoach.kb.assigner.parentselector;

/** One KB document as a parent candidate: its identity and the counts the Studio shows beside a candidate. */
public record KbDocument(
        long documentId, String title, String formCode, String family,
        int tables, int objects, int controls, int ruleInstances, int ruleTypes) {}
