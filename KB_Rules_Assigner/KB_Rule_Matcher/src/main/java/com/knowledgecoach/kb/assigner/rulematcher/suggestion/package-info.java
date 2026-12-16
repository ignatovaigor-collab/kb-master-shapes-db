/**
 * Pass 3, suggestion: offers rules that pass 1 and 2 did not place, table by table, with guards against bad offers.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.rulematcher.suggestion.SuggestionPacketSource} builds packets from the
 * target's tables (facts, comments) and the {@code RuleIndex}; the unit to decide is a table named T&lt;number&gt;, so
 * the runner's splitting works unchanged. {@link SuggestionInput} says which rules were already placed on which table.
 * {@link SuggestionConfig} selects the rules that may be offered: cards of the observed confidence levels (HIGH and
 * MEDIUM by default); gated levels (LOW, NONE) only on request ({@code --offer-gated}). {@link RuleFamilies} reads
 * {@code KB_Config/rule_families.json}: rule types that do the same job, so a rule is not suggested where its partner is
 * already placed.
 *
 * <p>Contracts: all offered rules go into every packet; placed rules and covered partners are listed per table.
 * {@link SuggestionValidator} requires each table to be decided once and only rules from the index; it drops a rule that
 * is already placed or covered and a gated rule without an exact quoted author comment (compared on letters and digits
 * only); drops are kept, not lost. A pair with {@code enabled: false} is listed but never applied.
 *
 * <p>Relations: runs behind the shared runner of the {@code judgement} package (PassSpec.SUGGESTION), started by the
 * suggest command of the assigner application. Tests: SuggestionPacketSourceTest, SuggestionValidatorTest,
 * SuggestionInputTest, SuggestCommandTest, RuleFamiliesTest.
 */
package com.knowledgecoach.kb.assigner.rulematcher.suggestion;
