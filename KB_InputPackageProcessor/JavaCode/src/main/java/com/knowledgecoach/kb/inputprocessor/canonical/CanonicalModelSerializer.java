package com.knowledgecoach.kb.inputprocessor.canonical;

import com.knowledgecoach.kb.inputprocessor.model.CanonicalDocument;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.io.IOException;

/**
 * Serializes/deserializes the CanonicalDocument model to/from JSON.
 */
public class CanonicalModelSerializer {

    private static final ObjectMapper mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public static void writeJson(CanonicalDocument doc, File outputFile) throws IOException {
        mapper.writeValue(outputFile, doc);
    }

    public static String toJsonString(CanonicalDocument doc) throws IOException {
        return mapper.writeValueAsString(doc);
    }

    public static CanonicalDocument readJson(File inputFile) throws IOException {
        return mapper.readValue(inputFile, CanonicalDocument.class);
    }
}

