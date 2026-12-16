package com.knowledgecoach.kb.assigner.rulematcher.packet;

import java.util.Map;

/**
 * Purpose: classifies a rule parameter role as TARGET, SOURCE, VALUE or UNKNOWN by the catalog's exact names.
 * Place: copied from the Studio's ParameterRoles; unlisted roles stay UNKNOWN because names alone mislead.
 */
public final class ParameterRoles {
    public static final String TARGET = "TARGET";
    public static final String SOURCE = "SOURCE";
    /** A literal, form or engagement value that is not a location in the document. */
    public static final String VALUE = "VALUE";
    public static final String UNKNOWN = "UNKNOWN";

    private static final Map<String, String> KINDS = Map.ofEntries(
            Map.entry("Target", TARGET),
            Map.entry("Target Row", TARGET),
            Map.entry("sourceRow", TARGET),
            Map.entry("Source", SOURCE),
            Map.entry("Source Row", SOURCE),
            Map.entry("Value Source", SOURCE),
            Map.entry("Reference", SOURCE),
            Map.entry("cell", SOURCE),
            Map.entry("Answer", SOURCE),
            Map.entry("riskRow", SOURCE),
            Map.entry("Entity", VALUE),
            Map.entry("Target Value", VALUE),
            Map.entry("Source Value", VALUE),
            Map.entry("Target Form", VALUE),
            Map.entry("Target form", VALUE),
            Map.entry("Source Form", VALUE),
            Map.entry("Diagnostic Text Override", VALUE),
            Map.entry("Operator", VALUE),
            Map.entry("dataType", VALUE),
            Map.entry("riskType", VALUE),
            Map.entry("_Engagement", VALUE),
            Map.entry("_Risks", VALUE),
            Map.entry("_Form", VALUE));

    private ParameterRoles() {}

    public static String kindOf(String role) {
        return role == null ? UNKNOWN : KINDS.getOrDefault(role, UNKNOWN);
    }
}
