// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import com.synexia.m3.recall.RecipeIndex.Hit;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Optional view of an explicit set of local moves. One row per move, with separate
 * local and descriptor matches. Reopen the view to admit more moves. Keep the
 * store serialized, including reviews, during a call. No score authorizes a write.
 */
public final class JoinedCatalogue {
    private static final System.Logger LOG = System.getLogger(JoinedCatalogue.class.getName());
    private static final int MAX_MOVES = 64;
    private final RecipeMemory memory;
    private final RecipeIndex local;
    private final M3RecipeDiscoveryIndex snapshot;
    private final com.synexia.m3.recall.RecipeIndex descriptors;
    private final Map<String, Set<String>> tags = new HashMap<>();

    /** A missing channel has a null score. Keys are stable descriptor occurrence keys. */
    public record Candidate(String id, Integer localScore, Integer descriptorScore,
                            List<String> occurrences, RecipeMemory.State state) {
        public Candidate {
            occurrences = List.copyOf(occurrences);
        }
    }

    /** Build both existing search views from the same checked local records. */
    public JoinedCatalogue(RecipeMemory memory, Collection<String> selection, String revision,
                           String artifact, String contract) throws IOException {
        this.memory = memory;
        if (selection.isEmpty() || selection.size() > MAX_MOVES) {
            throw new IllegalArgumentException("Select 1..64 move ids");
        }
        var documents = new ArrayList<RecipeIndex.Document>();
        var trees = new ArrayList<M3RecipeDiscoveryIndex>();
        for (String id : new TreeSet<>(selection)) {
            var move = memory.get(id);
            documents.add(RecipeMemory.document(id, move));
            var keys = new TreeSet<String>();
            move.plan().tags().forEach(tag -> keys.add(RecipeIndex.tagKey(tag)));
            tags.put(id, Set.copyOf(keys));
            trees.add(DescriptorExchange.capture(memory, id, revision, artifact, contract));
        }
        local = new RecipeIndex(documents);
        snapshot = M3RecipeDiscoveryIndex.accumulate(trees);
        descriptors = new com.synexia.m3.recall.RecipeIndex(snapshot);
        LOG.log(System.Logger.Level.DEBUG, "joined moves={0} occurrences={1}", tags.size(), snapshot.nodes().size());
    }

    /** Inspect proposals and counterexamples. Retain each matching configured occurrence. */
    public List<Candidate> search(RecipeIndex.Query query) throws IOException {
        return select(query, null, null);
    }

    /** Filter on both bindings and the latest veto before applying the requested result limit. */
    public List<Candidate> lookup(RecipeIndex.Query query, String context, String input) throws IOException {
        RecipePlan.requireDigest(input);
        if (context.isBlank()) {
            throw new IllegalArgumentException("Missing context");
        }
        return select(query, context, input);
    }

    private List<Candidate> select(RecipeIndex.Query q, String context, String input) throws IOException {
        var order = new LinkedHashSet<String>();
        var scores = new HashMap<String, Integer>();
        var occurrences = new HashMap<String, List<Hit>>();
        var full = new RecipeIndex.Query(q.text(), q.all(), q.any(), q.exclude(), MAX_MOVES);
        for (var hit : local.search(full)) {
            scores.put(hit.id(), hit.score());
            order.add(hit.id());
        }
        // Descriptor children carry SDK tags. Enforce the owning move's facets even on a child hit.
        String text = Normalizer.normalize(q.text(), Normalizer.Form.NFKC);
        if (!text.isBlank()) {
            var hits = descriptors.search(text, Set.of(), Set.of(), Set.of(), snapshot.nodes().size());
            for (var hit : hits) {
                String id = snapshot.nodes().get(hit.ordinal()).identity().invocationSha256();
                if (accepts(q, tags.get(id))) {
                    occurrences.computeIfAbsent(id, ignored -> new ArrayList<>()).add(hit);
                    order.add(id);
                }
            }
        }
        var result = new ArrayList<Candidate>();
        for (String id : order) {
            var move = memory.get(id);
            var state = memory.state(id);
            if (context != null && (!context.equals(move.plan().context()) || !input.equals(move.input())
                    || state == RecipeMemory.State.BLOCKED)) {
                continue;
            }
            var hits = occurrences.getOrDefault(id, List.of());
            result.add(new Candidate(id, scores.get(id), hits.isEmpty() ? null : hits.getFirst().scoreMilli(),
                    hits.stream().map(Hit::occurrenceKey).toList(), state));
        }
        // Stable partition preserves each channel's rank within the verified and pending tiers.
        if (context != null) {
            result.sort(java.util.Comparator.comparing(c -> c.state() != RecipeMemory.State.VERIFIED));
        }
        result.subList(Math.min(q.limit(), result.size()), result.size()).clear();
        LOG.log(System.Logger.Level.DEBUG, "joined matches={0} bound={1}", result.size(), context != null);
        return List.copyOf(result);
    }

    private static boolean accepts(RecipeIndex.Query q, Set<String> ownerTags) {
        return ownerTags.containsAll(q.all()) && Collections.disjoint(ownerTags, q.exclude())
                && (q.any().isEmpty() || !Collections.disjoint(ownerTags, q.any()));
    }

    /** Project a selected move into the existing bounded OR1 format. Options remain private. */
    public com.synexia.m3.recall.RecipePlan project(String id) throws IOException {
        if (!tags.containsKey(id)) {
            throw new IllegalArgumentException("Move outside selection");
        }
        var move = memory.get(id);
        var steps = new ArrayList<com.synexia.m3.recall.RecipePlan.Step>();
        for (var step : move.plan().steps()) {
            String name = RewritePass.recipe(step).getName();
            steps.add(new com.synexia.m3.recall.RecipePlan.Step(step.id(), name, List.copyOf(step.requires()),
                    Map.of("from", step.from(), "to", step.to())));
        }
        return com.synexia.m3.recall.RecipePlan.capture(move.input(), Ledger.digest(move.plan().context()),
                move.output(), steps);
    }

    /** Recheck the independently pinned wire and the exact move. Never transfer a sibling's review. */
    public RecipeMemory.Result replay(String id, String wire, String pinnedPlan,
                                      String context, String input) throws IOException {
        var supplied = com.synexia.m3.recall.RecipePlan.read(wire, pinnedPlan);
        if (!project(id).wire().equals(supplied.wire())) {
            throw new IllegalArgumentException("Plan does not describe this move");
        }
        return memory.replay(id, context, input);
    }
}
