package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonValue;

public enum ObjectType {
    SECTION("section"),
    PARAGRAPH("paragraph"),
    RUN("run"),
    TABLE("table"),
    TABLE_ROW("table_row"),
    TABLE_CELL("table_cell"),
    LIST_ITEM("list_item"),
    IMAGE("image"),
    HYPERLINK("hyperlink"),
    FOOTNOTE("footnote"),
    ENDNOTE("endnote");

    private final String value;

    ObjectType(String value) { this.value = value; }

    @JsonValue
    public String getValue() { return value; }
}

