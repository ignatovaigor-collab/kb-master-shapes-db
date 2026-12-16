/**
 * The target document as the stages see it: tables, rows, cells, controls and objects read from an enriched target JSON.
 *
 * <p>Source. The enriched JSON is the output of KB_InputPackageProcessor for a new document (a Word file paired with its
 * HTML, or HTML only). {@link com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader} drops any
 * {@code ground_truth_rules} before the data reaches a stage, so an answer key can never leak into a run.
 *
 * <p>Coordinates. Table ordinals follow the visible HTML table order, not the Word order: a table that exists only in Word
 * stays in the object graph as evidence but does not shift T1, T2, and so on. Row and cell ordinals are 1-based.
 *
 * <p>Origin. Behavior was moved unchanged from the Studio's {@code Word2HTML.inheritance.TargetDocumentLoader}; the
 * profiles feed the parent ranking and must stay equal to the Studio's so the two rankings can be compared.
 */
package com.knowledgecoach.kb.assigner.common.target;
