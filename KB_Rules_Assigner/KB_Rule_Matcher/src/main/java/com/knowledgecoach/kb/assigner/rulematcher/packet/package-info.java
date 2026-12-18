/**
 * Packet building: what the model may see of one target document, its parent in the KB, and the placements of pass 1.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder} is the {@link PacketSource} of pass 1. It
 * joins four read-only views: {@code TargetView} (visible HTML tables with capped cell text, comments; public face
 * {@link TargetFacts}), {@code KbSource} (tables, controls, comments and HTML rows, columns and sections of the selected parent, bound to
 * the build and the parent's document id), {@code RuleContext} (rule definition and the Tier 3 block of the
 * reasoning card) and {@link PlacementReader} (the placements of one SUCCEEDED matcher run, as a {@link RunView}). A
 * parameter the engine mapped as PRESERVE_EXTERNAL_REFERENCE is sent with no KB cell, marked as outside the document,
 * with the form code of the document it points into.
 * {@link RuleIndex} is the one-line index of all rules (id, name, Purpose, first guidance line) offered in pass 3.
 * {@link KbTableMarkup} is the KB side of pass 4: a KB table with the level and parent of each row and the kind of each
 * cell's control (read from the control's element: currency, percentage, drill-down, several choices).
 *
 * <p>Contracts: a packet holds the KB coordinates of each rule parameter and never where the engine put it in the
 * target; {@link EngineTargets} keeps that engine side apart, only the review compares with it. Table, row and cell
 * numbers are 1-based in visible HTML order. Item ids are CODE-NNN with NNN the 1-based position of the placement, so
 * the proposal order must be kept. {@link ParameterRoles} classifies roles (TARGET, SOURCE, VALUE, UNKNOWN) by the
 * catalog's exact names; anything unlisted stays UNKNOWN. Card text other than the Tier 3 block fails the run, except an Authoring source link.
 * A KB row or column view shown for several parameters of one item is written once; the others carry {@code {"sameAs": key}}
 * ({@code PacketBuilder.shareRepeatedRows}, SharedRowsTest). A KB column (a col element has no cell numbers) is sent as
 * {@code kbHtmlColumn}: its position and the cells of its column in the first rows ({@code KbSource.htmlColumn}); a column
 * that says nothing about itself also gets {@code tablesAround}, the tables either side of its table; a 1x1 table (as a column
 * or as the row of a source cell) also gets its position in the run of consecutive 1x1 tables, {@code runOf1x1Tables}. A KB section target (no
 * text of its own) is sent as {@code kbHtmlSection}: the paragraphs and tables that carry its id ({@code KbSource.htmlSection}).
 * The KB document's HTML objects are read once and walked in memory ({@code KbSource.loadHtmlTree}).
 *
 * <p>Relations: used by {@code judgement.JudgementRunner} through {@link PacketSource}; the {@code extension},
 * {@code suggestion} and {@code markup} packages supply their own sources. Tests: PacketBuilderTest, SharedRowsTest, PlacementReaderTest, RuleContextTest,
 * RuleIndexTest, TargetFactsTest, EngineTargetsTest, KbTableMarkupTest.
 */
package com.knowledgecoach.kb.assigner.rulematcher.packet;
