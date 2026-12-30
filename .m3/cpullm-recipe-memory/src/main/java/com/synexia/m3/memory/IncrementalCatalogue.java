// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * In-process index of append-only move IDs. The host serializes calls with writes and reviews.
 * Search remains advisory. The owning memory rechecks every selected ID before replay.
 */
public final class IncrementalCatalogue {
    private static final System.Logger LOG = System.getLogger(IncrementalCatalogue.class.getName());
    private final RecipeMemory memory;
    private final Path moves;
    private final Map<String, RecipeMemory.Move> entries = new HashMap<>();
    private final RecipeIndex.Appender index = new RecipeIndex.Appender();

    /** New documents tokenized in this update, and total distinct documents retained. */
    public record Update(int added, int total) {}

    /** Start empty. Call refresh once to include the store or append a selected set of IDs. */
    public IncrementalCatalogue(Path root) {
        memory = new RecipeMemory(root);
        moves = root.resolve("moves");
    }

    /** Scan filenames to discover unseen moves. A missing known file violates append-only storage. */
    public synchronized Update refresh() throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "catalogue.refresh");
        var current = new HashSet<>(Ledger.ids(moves));
        if (!current.containsAll(entries.keySet())) {
            throw new IOException("Indexed move disappeared");
        }
        return append(current);
    }

    /** Index only new IDs without a directory scan. Check the entire batch before publishing it. */
    public synchronized Update append(Collection<String> ids) throws IOException {
        var batch = new LinkedHashMap<String, RecipeMemory.Move>();
        for (String id : ids) {
            if (!entries.containsKey(id) && !batch.containsKey(id)) {
                batch.put(id, memory.get(id));
            }
        }
        batch.forEach((id, move) -> index.append(RecipeMemory.document(id, move)));
        entries.putAll(batch);
        LOG.log(System.Logger.Level.DEBUG, "catalogue.append added={0} total={1}", batch.size(), entries.size());
        return new Update(batch.size(), entries.size());
    }

    /** Discover by score and ID with fresh review state. Include negative counterexamples. */
    public synchronized List<RecipeMemory.Match> search(RecipeIndex.Query query) throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "catalogue.search");
        return matches(index.search(query, id -> 0));
    }

    /**
     * Select only matching context and input before truncation. Empty bindings permit discovery.
     * Verify candidate status at query time. Negative evidence vetoes even a perfect lexical hit.
     */
    public synchronized List<RecipeMemory.Match> lookup(String context, String input, RecipeIndex.Query query)
            throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "catalogue.lookup");
        if (!input.isEmpty()) {
            RecipePlan.requireDigest(input);
        }
        try {
            return matches(index.search(query, eligibility(context, input)));
        } catch (UncheckedIOException unreadable) {
            throw unreadable.getCause();
        }
    }

    private ToIntFunction<String> eligibility(String context, String input) {
        return id -> {
            var move = entries.get(id);
            if ((!context.isEmpty() && !move.plan().context().equals(context))
                    || (!input.isEmpty() && !move.input().equals(input))) {
                return -1;
            }
            try {
                return switch (memory.state(id)) {
                    case VERIFIED -> 1;
                    case CANDIDATE -> 0;
                    case BLOCKED -> -1;
                };
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        };
    }

    private List<RecipeMemory.Match> matches(List<RecipeIndex.Hit> hits) throws IOException {
        var result = new ArrayList<RecipeMemory.Match>(hits.size());
        for (var hit : hits) {
            var move = entries.get(hit.id());
            var candidate = new RecipeMemory.Candidate(move.plan(), move.input(), move.output(), move.check());
            result.add(new RecipeMemory.Match(hit.id(), hit.score(), hit.matchedTags(), memory.state(hit.id()),
                    candidate));
        }
        return List.copyOf(result);
    }
}
