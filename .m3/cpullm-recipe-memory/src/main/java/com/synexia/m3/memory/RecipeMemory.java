// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Single-writer local recipe catalogue. The host serializes record, review and replay.
 * Search can run on a snapshot and has no authority to select or activate a recipe.
 * A trusted independent runner supplies reviews. No method modifies a source file.
 */
public final class RecipeMemory {
    private static final String FORMAT = "java21-rewrite-8.90.4-v1";
    private final Path moves;
    private final Path reviews;

    /** Use a dedicated, access-controlled directory that supports hard links. */
    public RecipeMemory(Path root) {
        moves = root.resolve("moves");
        reviews = root.resolve("reviews");
    }

    /** What the local engine observed before the independent review. */
    public enum Check { MATCH, OUTPUT_MISMATCH, RECIPE_REFUSED }
    /** An unresolved gate is distinct from a negative result. */
    public enum Gate { PASS, FAIL, NOT_RUN }
    /** Only VERIFIED is eligible for exact replay. */
    public enum State { CANDIDATE, VERIFIED, BLOCKED }

    /** Immutable proposal, environment and before/after identities, without file contents. */
    public record Move(String format, RecipePlan plan, String input, String output, Check check) {
        public Move {
            if (!FORMAT.equals(format)) {
                throw new IllegalArgumentException("Unsupported engine contract");
            }
            Objects.requireNonNull(plan);
            Objects.requireNonNull(check);
            RecipePlan.requireDigest(input);
            RecipePlan.requireDigest(output);
        }
    }

    /** The runner binds a separate evidence artifact's SHA-256 to one exact revision. */
    public record Review(String id, String evidence, Gate diff, Gate lint, Gate compile, Gate test, Gate runtime) {
        public Review {
            RecipePlan.requireDigest(id);
            RecipePlan.requireDigest(evidence);
            Objects.requireNonNull(diff);
            Objects.requireNonNull(lint);
            Objects.requireNonNull(compile);
            Objects.requireNonNull(test);
            Objects.requireNonNull(runtime);
        }

        private State disposition() {
            List<Gate> gates = List.of(diff, lint, compile, test, runtime);
            if (gates.contains(Gate.FAIL)) {
                return State.BLOCKED;
            }
            return gates.contains(Gate.NOT_RUN) ? State.CANDIDATE : State.VERIFIED;
        }
    }

    /** The flattened read model allows callers to inspect the proposed graph and its provenance. */
    public record Candidate(@JsonUnwrapped RecipePlan plan, String input, String output, Check check) {}
    /** Relevance and evidence are intentionally independent. */
    public record Match(String id, int score, Set<String> matchedTags, State state, Candidate move) {}
    /** One revision and the observations attached to it, independent of descendants. */
    public record Revision(String id, Move move, State state, List<Review> reviews) {}
    /** A candidate source returned in memory for the caller to inspect. */
    public record Result(String id, String output) {}
    /** Pending source exclusively for independent evaluation. A preview never grants replay. */
    public record Preview(String id, State state, String output) {}

    /** Capture a completed model proposal, including refused attempts, without persisting source. */
    public String record(RecipePlan plan, String source, String expected) throws IOException {
        return record(plan, source, expected, move -> Ledger.append(moves, move));
    }

    String record(RecipePlan plan, String source, String expected, Recovery.Store store) throws IOException {
        if (!plan.parent().isEmpty()) {
            get(plan.parent());
        }
        Check check;
        try {
            String actual = new RewritePass().apply(plan, source);
            check = actual.equals(expected) ? Check.MATCH : Check.OUTPUT_MISMATCH;
        } catch (IllegalArgumentException | IllegalStateException refused) {
            check = Check.RECIPE_REFUSED;
        }
        return store.save(new Move(FORMAT, plan, Ledger.digest(source), Ledger.digest(expected), check));
    }

    private String save(RecipePlan plan, String source, String output, Check check) throws IOException {
        return Ledger.append(moves, new Move(FORMAT, plan, Ledger.digest(source), Ledger.digest(output), check));
    }

    /** Read one immutable entry. Unknown IDs and modified bytes fail closed. */
    public Move get(String id) throws IOException {
        return Ledger.read(moves, id, Move.class);
    }

    /** Submit an external observation. Repeated identical receipts occupy one object. */
    public State review(Review review) throws IOException {
        get(review.id());
        Ledger.append(reviews.resolve(review.id()), review);
        return state(review.id());
    }

    /** A negative observation vetoes a positive one. Partial reports cannot combine into a pass. */
    public State state(String id) throws IOException {
        return state(id, get(id));
    }

    private State state(String id, Move move) throws IOException {
        return disposition(move, observations(id));
    }

    private List<Review> observations(String id) throws IOException {
        Path folder = reviews.resolve(id);
        var receipts = new ArrayList<Review>();
        for (String key : Ledger.ids(folder)) {
            Review receipt = Ledger.read(folder, key, Review.class);
            if (!receipt.id().equals(id)) {
                throw new IOException("Review belongs to another move");
            }
            receipts.add(receipt);
        }
        return List.copyOf(receipts);
    }

    private static State disposition(Move move, List<Review> receipts) {
        if (move.check() != Check.MATCH) {
            return State.BLOCKED;
        }
        State result = State.CANDIDATE;
        for (Review receipt : receipts) {
            State observation = receipt.disposition();
            if (observation == State.BLOCKED) {
                return observation;
            }
            if (observation == State.VERIFIED) {
                result = observation;
            }
        }
        return result;
    }

    /** Follow immutable parent links from the requested move to the root. */
    public List<Revision> history(String id) throws IOException {
        RecipePlan.requireDigest(id);
        var result = new ArrayList<Revision>();
        String cursor = id;
        while (!cursor.isEmpty()) {
            Move move = get(cursor);
            List<Review> receipts = observations(cursor);
            result.add(new Revision(cursor, move, disposition(move, receipts), receipts));
            cursor = move.plan().parent();
        }
        return List.copyOf(result);
    }

    /** Build a reusable index for the current move set. New moves require a new snapshot. */
    public Catalogue catalogue() throws IOException {
        Map<String, Move> entries = new HashMap<>();
        for (String id : Ledger.ids(moves)) {
            entries.put(id, get(id));
        }
        return new Catalogue(Map.copyOf(entries));
    }

    static RecipeIndex.Document document(String id, Move move) {
        RecipePlan plan = move.plan();
        var text = new StringBuilder(plan.summary());
        for (RecipePlan.Step step : plan.steps()) {
            text.append(' ').append(step.recipe()).append(' ').append(step.from()).append(' ').append(step.to());
        }
        return new RecipeIndex.Document(id, text.toString(), plan.tags());
    }

    /** An immutable move index. Reviews are consulted afresh on every lookup. */
    public final class Catalogue {
        private final Map<String, Move> entries;
        private final RecipeIndex index;
        private final Map<String, Set<String>> byInput = new HashMap<>();

        private Catalogue(Map<String, Move> entries) {
            this.entries = entries;
            var documents = new ArrayList<RecipeIndex.Document>();
            entries.forEach((key, move) -> {
                byInput.computeIfAbsent(move.input(), ignored -> new HashSet<>()).add(key);
                documents.add(document(key, move));
            });
            index = new RecipeIndex(documents);
        }

        /** Search a snapshot with mandatory, alternative and excluded tags. */
        public List<Match> search(RecipeIndex.Query query) throws IOException {
            return matches(index.search(query));
        }

        /** Return deterministic suggestions, retaining blocked counterexamples. */
        public List<Match> search(String query, Set<String> tags, int limit) throws IOException {
            return matches(index.search(query, tags, limit));
        }

        /**
         * Filter by input and context. Fill verified slots first, then pending slots by relevance. The empty
         * string omits a binding for discovery. A result still requires explicit selection.
         */
        public List<Match> lookup(String context, String input, String query, Set<String> tags, int limit)
                throws IOException {
            if (!input.isEmpty()) {
                RecipePlan.requireDigest(input);
            }
            Set<String> pool = input.isEmpty() ? entries.keySet() : byInput.getOrDefault(input, Set.of());
            var verified = new HashSet<String>();
            var pending = new HashSet<String>();
            for (String id : pool) {
                Move value = entries.get(id);
                if (context.isEmpty() || context.equals(value.plan().context())) {
                    switch (state(id, value)) {
                        case VERIFIED -> verified.add(id);
                        case CANDIDATE -> pending.add(id);
                        case BLOCKED -> { /* Remains searchable through discovery. */ }
                    }
                }
            }
            var ranked = new ArrayList<>(index.search(query, tags, limit, verified::contains));
            if (ranked.size() < limit) {
                ranked.addAll(index.search(query, tags, limit - ranked.size(), pending::contains));
            }
            return matches(ranked);
        }

        private List<Match> matches(List<RecipeIndex.Hit> hits) throws IOException {
            var result = new ArrayList<Match>();
            for (var hit : hits) {
                Move value = entries.get(hit.id());
                var candidate = new Candidate(value.plan(), value.input(), value.output(), value.check());
                result.add(new Match(hit.id(), hit.score(), hit.matchedTags(), state(hit.id(), value), candidate));
            }
            return List.copyOf(result);
        }
    }

    private Move verified(String id) throws IOException {
        Move move = get(id);
        if (state(id, move) != State.VERIFIED) {
            throw new IllegalStateException("Revision lacks a complete uncontradicted review");
        }
        return move;
    }

    /** Replay only an exact verified binding. Always recheck the printed result and fixed point. */
    public Result replay(String id, String context, String source) throws IOException {
        return new Result(id, checkedOutput(verified(id), context, source));
    }

    /** Reconstruct a pending edit for the reviewer after restart without writing or promoting it. */
    public Preview preview(String id, String context, String source) throws IOException {
        Move move = get(id);
        if (state(id, move) != State.CANDIDATE) {
            throw new IllegalStateException("Only a pending candidate can be previewed");
        }
        return new Preview(id, State.CANDIDATE, checkedOutput(move, context, source));
    }

    private String checkedOutput(Move move, String context, String source) {
        if (!move.plan().context().equals(context) || !move.input().equals(Ledger.digest(source))) {
            throw new IllegalArgumentException("Source or context drift");
        }
        String output = new RewritePass().apply(move.plan(), source);
        if (!Ledger.digest(output).equals(move.output())) {
            throw new IllegalStateException("Output drift");
        }
        return output;
    }

    /**
     * Use an explicitly selected verified plan on another source without a model.
     * The new revision requires its own independent review, even on a clean fixed point.
     */
    public Result adapt(String id, String context, String source) throws IOException {
        Move move = verified(id);
        RecipePlan base = move.plan();
        if (base.context().equals(context) && move.input().equals(Ledger.digest(source))) {
            return replay(id, context, source);
        }
        var next = new RecipePlan(base.summary(), base.tags(), base.origin(), context, id, base.steps());
        String output = new RewritePass().apply(next, source);
        String child = save(next, source, output, Check.MATCH);
        if (state(child) == State.BLOCKED) {
            throw new IllegalStateException("Adaptation already rejected for this input and context");
        }
        return new Result(child, output);
    }
}
