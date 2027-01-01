// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.State;
import com.synexia.m3.memory.RecipePlan.Operation;
import com.synexia.m3.memory.RecipePlan.Step;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Read-only, occurrence-level search over a snapshot of the existing move ledger. */
public final class RecipeStepCatalogue {
    private static final System.Logger LOG = System.getLogger(RecipeStepCatalogue.class.getName());
    private final RecipeMemory memory;
    private final Map<String, Occurrence> occurrences = new TreeMap<>();
    private final RecipeIndex.Appender index = new RecipeIndex.Appender();

    /** Exact filters are directional. All required operations must be strict ancestors. */
    public record Query(RecipeIndex.Query terms, Set<Operation> operations, String from, String to,
                        Set<Operation> prerequisites, int maxSteps) {
        public Query {
            Objects.requireNonNull(terms);
            operations = Set.copyOf(operations);
            prerequisites = Set.copyOf(prerequisites);
            if (maxSteps < 1 || maxSteps > 256 || from.length() > 2048 || to.length() > 2048) {
                throw new IllegalArgumentException("Invalid occurrence query bounds");
            }
        }

        private boolean directed() {
            return !operations.isEmpty() || !from.isEmpty() || !to.isEmpty() || !prerequisites.isEmpty();
        }

        private boolean accepts(Occurrence item) {
            Step step = item.step();
            return (operations.isEmpty() || operations.contains(step.recipe()))
                    && (from.isEmpty() || from.equals(step.from()))
                    && (to.isEmpty() || to.equals(step.to()))
                    && item.closure().cardinality() <= maxSteps
                    && item.ancestors().containsAll(prerequisites);
        }
    }

    /** State describes the complete parent. Returned steps are advisory, even with VERIFIED state. */
    public record Hit(String moveId, String stepId, int score, Set<String> matchedTags,
                      State state, List<Step> steps) {
        public Hit {
            matchedTags = Collections.unmodifiableSet(new TreeSet<>(matchedTags));
            steps = List.copyOf(steps);
        }
    }

    private record Occurrence(String move, RecipePlan plan, Step step, BitSet closure,
                              Set<Operation> ancestors) {
        private List<Step> ordered() {
            return closure.stream().mapToObj(plan.steps()::get).toList();
        }

        private String key() {
            return move + ":" + step.id();
        }
    }

    /** Build per-step postings once. Options from unrelated steps never share a document. */
    public RecipeStepCatalogue(Path root) throws IOException {
        memory = new RecipeMemory(root);
        for (String id : Ledger.ids(root.resolve("moves"))) {
            RecipePlan plan = memory.get(id).plan();
            for (Occurrence item : occurrences(id, plan)) {
                Step step = item.step();
                String text = step.recipe() + " " + step.from() + " " + step.to();
                index.append(new RecipeIndex.Document(item.key(), text, plan.tags()));
                occurrences.put(item.key(), item);
            }
        }
    }

    // The plan already has deterministic Kahn order. One mask per node, no powerset.
    private static List<Occurrence> occurrences(String id, RecipePlan plan) {
        var seen = new HashMap<String, Occurrence>();
        var result = new ArrayList<Occurrence>();
        for (Step step : plan.steps()) {
            BitSet closure = new BitSet(plan.steps().size());
            Set<Operation> ancestors = EnumSet.noneOf(Operation.class);
            for (String parent : step.requires()) {
                Occurrence prior = seen.get(parent);
                closure.or(prior.closure());
                ancestors.add(prior.step().recipe());
                ancestors.addAll(prior.ancestors());
            }
            closure.set(result.size());
            var item = new Occurrence(id, plan, step, closure, ancestors);
            seen.put(step.id(), item);
            result.add(item);
        }
        return result;
    }

    /** Deterministic, distinct dependency closures for a full pass over a move. */
    static Map<String, List<String>> closures(String id, RecipePlan plan) {
        var result = new TreeMap<String, List<String>>();
        for (Occurrence item : occurrences(id, plan)) {
            result.put(item.step().id(), item.ordered().stream().map(Step::id).toList());
        }
        return Map.copyOf(result);
    }

    /** Recompute from the current authoritative parent, never from a client-supplied result list. */
    static List<Step> select(String id, RecipePlan plan, String stepId) {
        return occurrences(id, plan).stream().filter(item -> item.step().id().equals(stepId))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown occurrence")).ordered();
    }

    /** Filter by live parent review before taking the requested number of results. */
    public List<Hit> search(Query query) throws IOException {
        return rank(query, true);
    }

    /** Include unreviewed and rejected counterexamples for inspection only. */
    public List<Hit> discover(Query query) throws IOException {
        return rank(query, false);
    }

    private List<Hit> rank(Query query, boolean verifiedOnly) throws IOException {
        var states = new HashMap<String, State>();
        var terms = query.terms();
        List<RecipeIndex.Hit> hits;
        try {
            java.util.function.ToIntFunction<String> tier = key -> {
                Occurrence item = occurrences.get(key);
                if (!query.accepts(item)) {
                    return -1;
                }
                State state = states.computeIfAbsent(item.move(), this::state);
                return !verifiedOnly || state == State.VERIFIED ? 0 : -1;
            };
            if (terms.text().isBlank() && terms.all().isEmpty() && terms.any().isEmpty() && query.directed()) {
                // Structural queries have no lexical evidence. Preserve stable occurrence order.
                hits = occurrences.values().stream()
                        .filter(item -> item.plan().tags().stream().map(RecipeIndex::tagKey)
                                .noneMatch(terms.exclude()::contains))
                        .filter(item -> tier.applyAsInt(item.key()) >= 0)
                        .limit(terms.limit()).map(item -> new RecipeIndex.Hit(item.key(), 0, Set.of())).toList();
            } else {
                hits = index.search(terms, tier);
            }
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        LOG.log(System.Logger.Level.DEBUG, "step query checked={0} hits={1}", states.size(), hits.size());
        return hits.stream().map(hit -> {
            Occurrence item = occurrences.get(hit.id());
            return new Hit(item.move(), item.step().id(), hit.score(), hit.matchedTags(),
                    states.get(item.move()), item.ordered());
        }).toList();
    }

    private State state(String id) {
        try {
            return memory.state(id);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
