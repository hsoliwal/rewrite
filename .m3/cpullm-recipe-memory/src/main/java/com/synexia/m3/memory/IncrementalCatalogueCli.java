// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;

/**
 * Long-lived, read-only JSON Lines transport. Each complete request gets one flushed reply.
 * Start with refresh or append. Invalid requests and unreadable evidence terminate the session.
 */
public final class IncrementalCatalogueCli {
    private static final int MAX_LINE = 1024 * 1024;

    private IncrementalCatalogueCli() {}

    /** Supply the local store as the sole argument. EOF ends the session. */
    public static void main(String[] args) {
        try {
            if (args.length != 1) {
                throw new IllegalArgumentException("Expected a store");
            }
            run(Path.of(args[0]), System.in, System.out);
        } catch (IOException | RuntimeException failure) {
            System.err.println("Catalogue refused the request (" + failure.getClass().getSimpleName() + ")");
            System.exit(2);
        }
    }

    static void run(Path store, InputStream input, OutputStream output) throws IOException {
        var catalogue = new IncrementalCatalogue(store);
        var stream = new BufferedInputStream(input);
        var line = new ByteArrayOutputStream();
        for (int next = stream.read(); next >= 0; next = stream.read()) {
            if (next == '\n') {
                reply(catalogue, line, output);
                line.reset();
            } else if (line.size() < MAX_LINE) {
                line.write(next);
            } else {
                throw new IOException("Request over 1 MiB");
            }
        }
        if (line.size() != 0) {
            reply(catalogue, line, output);
        }
    }

    private static void reply(IncrementalCatalogue catalogue, ByteArrayOutputStream line, OutputStream output)
            throws IOException {
        JsonNode request = Ledger.JSON.readTree(line.toByteArray());
        Object result = switch (text(request.get("op"))) {
            case "refresh" -> {
                size(request, 1);
                yield catalogue.refresh();
            }
            case "append" -> {
                size(request, 2);
                JsonNode ids = request.required("ids");
                if (!ids.isArray()) {
                    throw new IllegalArgumentException("Expected move IDs");
                }
                var batch = new ArrayList<String>();
                ids.forEach(id -> batch.add(text(id)));
                yield catalogue.append(batch);
            }
            case "search" -> {
                size(request, 2);
                yield catalogue.search(query(request));
            }
            case "lookup" -> {
                size(request, 4);
                yield catalogue.lookup(text(request.get("context")), text(request.get("input")), query(request));
            }
            default -> throw new IllegalArgumentException("Unknown operation");
        };
        output.write(Ledger.JSON.writeValueAsBytes(result));
        output.write('\n');
        output.flush();
    }

    private static RecipeIndex.Query query(JsonNode request) throws IOException {
        return Ledger.JSON.treeToValue(request.required("query"), RecipeIndex.Query.class);
    }

    private static String text(JsonNode field) {
        if (field == null || !field.isTextual()) {
            throw new IllegalArgumentException("Expected text");
        }
        return field.textValue();
    }

    private static void size(JsonNode request, int expected) {
        if (request.size() != expected) {
            throw new IllegalArgumentException("Unexpected fields");
        }
    }
}
