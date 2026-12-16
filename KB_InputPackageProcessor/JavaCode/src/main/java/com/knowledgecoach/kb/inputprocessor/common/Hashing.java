package com.knowledgecoach.kb.inputprocessor.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Purpose: SHA-256 of a file as lowercase hex, the hash recorded for sources, manifests and enriched files.
 * Contract: streams the file, so size is not limited; an unreadable file throws IOException.
 * Verification: PipelineSmokeTest, through the inventory hashes and the audit hash checks.
 */
public final class Hashing {

    private Hashing() {}

    public static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String hex(byte[] value) {
        StringBuilder hex = new StringBuilder(value.length * 2);
        for (byte b : value) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
