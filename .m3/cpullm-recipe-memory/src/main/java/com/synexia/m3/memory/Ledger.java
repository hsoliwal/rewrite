// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Immutable objects on a trusted local filesystem. A complete temporary file is
 * linked into place without replacing a previous object, even on duplicate writes.
 */
final class Ledger {
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    private Ledger() {}

    static String digest(String source) {
        return digest(source.getBytes(StandardCharsets.UTF_8));
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static List<String> ids(Path directory) throws IOException {
        if (Files.notExists(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".json")).sorted()
                    .map(name -> name.substring(0, name.length() - 5)).toList();
        }
    }

    static <T> T read(Path directory, String id, Class<T> kind) throws IOException {
        RecipePlan.requireDigest(id);
        byte[] bytes = Files.readAllBytes(directory.resolve(id + ".json"));
        if (!digest(bytes).equals(id)) {
            throw new IOException("Object digest mismatch");
        }
        return JSON.readValue(bytes, kind);
    }

    static String append(Path directory, Object object) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(object);
        String id = digest(bytes);
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "pending-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try (var file = java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE)) {
                file.force(true);
            }
            Path destination = directory.resolve(id + ".json");
            try {
                Files.createLink(destination, temporary);
            } catch (FileAlreadyExistsException duplicate) {
                if (Files.mismatch(temporary, destination) != -1L) {
                    throw new IOException("Existing object differs", duplicate);
                }
            }
            return id;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
