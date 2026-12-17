package com.knowledgecoach.kb.assigner.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PlaceholdersTest {

    @Test
    void theContentControlPlaceholdersOfTheTargetsAreRecognised() {
        for (String text : new String[] {"Choose an item", "choose an item.", "Choose all that apply", "< Type to add new item. >",
                "<Type to add new item.>", "Type to add new item.", "Type to add finding", "Click or tap to enter a date.",
                "Choose\u00a0an item"}) {
            assertTrue(Placeholders.isPlaceholder(text), text);
        }
    }

    @Test
    void realTextAndEmptyCellsAreNotPlaceholders() {
        for (String text : new String[] {null, "", " ", "Yes No", "Describe significant change.", "Please choose an item from the list below",
                "Type to add the findings of the audit team"}) {
            assertFalse(Placeholders.isPlaceholder(text), String.valueOf(text));
        }
    }
}
