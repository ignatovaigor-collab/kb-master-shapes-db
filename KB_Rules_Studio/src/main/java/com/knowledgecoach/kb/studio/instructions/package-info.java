/**
 * Instructions: the prompts and rule cards the model can be given, kept as versions with an audit trail.
 *
 * <p>{@link com.knowledgecoach.kb.studio.instructions.InstructionService} maintains them: the prompts start from the
 * assigner's built-in ones, the rule cards exist only as versions in studio.db and are joined to the rule catalog by id.
 * {@link InstructionStore} keeps versions, the active choice, the audit log and snapshots in studio.db (migration 4).
 * {@link CardsFile} generates the cards file the assigner parses, from the catalog and the active Tier 3 texts.
 * {@link ExampleSpec} is the structured example of a card: template, check of the form, and the text for the model.
 *
 * <p>Contracts: the card header (id, name, category, observed label) is generated and never edited; only Tier 3 texts and
 * examples are edited, and the checks run first, so the generated file passes the assigner's card parser. A rule with no
 * active card is left out; a draft with placeholders cannot be activated. Versions are never changed or deleted;
 * activating moves a pointer. A card export file holds the active texts only; importing it previews first and then adds new
 * versions that are never activated. Example fields and choices are fixed; the only free text is short lines without line
 * breaks or code fences. The text is built only when a run's instructions are built.
 *
 * <p>Tests: InstructionsFlowTest, InstructionSnapshotTest, InstructionKbUsageTest.
 */
package com.knowledgecoach.kb.studio.instructions;
