/**
 * KB_Rule_Consolidator (stage 3): merges the matcher's pass 1 and pass 2 decisions of a run, classifies each placement
 * into a review lane, applies the accept policy and exports the KC CMS import file.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.ruleconsolidator.Consolidator} reads the judgement tables through
 * {@link com.knowledgecoach.kb.assigner.ruleconsolidator.DecisionReader}: pass 1 is applied when usable (as the Studio
 * exported it), pass 2 only at HIGH confidence, and a placement that repeats another applied one (same rule, cells and input
 * values; the higher confidence stays) is not applied twice. An applied LOW item gets the flag LOW_CONFIDENCE, and
 * {@code Coverage} lists markup input cells no applied placement touches, in tables an applied one touches.
 * {@link com.knowledgecoach.kb.assigner.ruleconsolidator.RuleNameMapping} holds, by rule id, the rules to flag or skip
 * where the rule catalog and the KB name rules differently. {@link com.knowledgecoach.kb.assigner.ruleconsolidator.CmsExporter}
 * is the Studio's KcCmsExportService and KcCmsRuleBuilder on a consolidated result.
 *
 * <p>The Studio's engine-agreement lanes are not lanes here: {@link com.knowledgecoach.kb.assigner.ruleconsolidator.Agreement}
 * is a separate signal on each pass 1 item and changes neither lane nor applied. The scoring against analyst answer keys is a
 * separate offline tool and is not called from any stage.
 *
 * <p>Markup (pass 4): {@code MarkupMerger} turns the entries of the run's markup job into the {@code markup} section of the
 * result: an entry is applied when it is usable and at the policy confidence (controls HIGH, or MEDIUM too on request; child
 * rows HIGH, with an applied or top-level parent and level + 1 over the whole table); the rest is listed with a reason.
 * {@code SourceControls} keeps the KB drop-downs that entries copy in the run database (V7). {@code MarkupHtml} writes the
 * applied entries into the HTML text for {@code CmsExporter}: a control only in an empty cell (a content-control
 * placeholder counts as empty and is replaced), a child row's parent and
 * level on its start tag; whatever cannot be written is skipped and counted.
 *
 * <p>References into another form: a rule parameter whose landlord is not the KB source document's keeps the KB's
 * objectId and landlord in the export ({@code CmsRuleBuilder}), unless the matcher resolved it: the result then lists
 * {@code foreignReferences} (status, the title document and the cell found there) and {@code ForeignLinks} lets the builder
 * write the cell's id (from the title document's HTML, {@code SiblingHtml}) and its landlord (from its Metadata sidecar).
 *
 * <p>Controls: {@code ControlReconciler} adds {@code controls} to the consolidated result: for each applied placement
 * whose KB source cell carries a control (read from the stored pass 1 packets) one entry per target cell with the kind
 * the cell needs, or CONFLICT when two placements need different kinds; empty when the run has no stored pass 1 packets.
 * It is data for the reviewer; the markup pass ({@code rulematcher.markup}) reads the placements itself, and the export
 * writes the markup entries, not this list.
 *
 * <p>How the CMS HTML marks controls and hierarchy (read from the annotated KB documents; what {@code MarkupHtml} writes):
 * a control is an element inside the cell with its own uuid id. Text is
 * {@code <input class="wk-field-input" type="text" name="input_text">}; number is {@code type="number"} with
 * {@code data-type="currency"} or {@code "percentage"} for amounts; date is {@code type="date"}; a text area is
 * {@code <textarea class="wk-field-input wk-field-input-textarea" name="multiline_text">}; a sign-off adds class
 * {@code sign-off} and {@code data-signoff}; a target adds {@code data-target} (and {@code data-drill-down} to drill);
 * a drop-down is {@code <select class="wk-field-select" data-dynamic-list-id>} with {@code <option value>} (and
 * {@code data-multiple} for several choices). A child row is {@code <tr class="level-N" data-row-parent="<parent row id>"
 * data-row-level="N">}; header rows carry {@code data-row-type="header"}; some rows name their input cell in
 * {@code data-row-input-cell}. The KB's {@code ref_input_control} keeps only input and select elements, as
 * {@code singleSelect}, {@code multiSelect}, {@code target}, {@code signoff} or the input type; a text area is not in it,
 * and currency, percentage and drill-down are only in its raw control JSON, which can rebuild a control to clone.
 */
package com.knowledgecoach.kb.assigner.ruleconsolidator;
