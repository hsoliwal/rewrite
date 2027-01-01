// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Bind an explicit host task to its attempts. The digest identifies the intent and
 * tag constraints, independent of a generated summary. Serialize calls per store.
 */
public final class TaskMemory {
    private static final System.Logger LOG = System.getLogger(TaskMemory.class.getName());
    private final Path root;
    private final Path tasks;
    private final RecipeMemory memory;
    private final Recovery recovery;
    private final EditCapture edits;

    /** Open the request index next to the existing move and residue stores. */
    public TaskMemory(Path root) {
        this(root, ignored -> {});
    }

    TaskMemory(Path root, java.util.function.Consumer<Recovery.Stage> progress) {
        this.root = root;
        recovery = new Recovery(root, progress);
        tasks = root.resolve("tasks");
        memory = new RecipeMemory(root);
        edits = new EditCapture(root);
    }

    /** Only MISS asks for an initial proposal. ADAPT requires explicit host selection. */
    public enum Action { MISS, CANDIDATE, VERIFIED, BLOCKED, RESIDUE, ALREADY_APPLIED, ADAPT }

    /** Exact decisions name a single attempt. ADAPT offers verified parents, never executable results. */
    public record Decision(Action state, String id, String check, List<RecipeMemory.Match> matches) {
        public Decision {
            matches = List.copyOf(matches);
        }
    }

    private record Binding(String context, String input) {}
    private record Link(String task, String id, boolean residue, String previous) {}
    private record Attempt(Link link, String input, String output, String context, Action state,
                           String check, RecipeMemory.Move move) {
        private Binding binding() {
            return new Binding(context, input);
        }
    }

    /** Look up one task, including failed attempts. Text only explains lexical relevance. */
    public Decision resolve(String task, String context, String input, String text) throws IOException {
        RecipePlan.requireDigest(input);
        if (context.isBlank()) {
            throw new IllegalArgumentException("Context required");
        }
        return recovery.locked(task, this::bindActive, () -> resolveActive(task, context, input, text));
    }

    EditCapture.Result submit(String task, String context, String input, Recovery.Proposal proposal) throws IOException {
        RecipePlan.requireDigest(input);
        if (context.isBlank()) {
            throw new IllegalArgumentException("Context required");
        }
        return recovery.locked(task, this::bindActive, () -> {
            if (resolveActive(task, context, input, "").state() != Action.MISS) {
                throw new IllegalStateException("Task already has a decision");
            }
            return proposal.record(item -> recovery.commit(task, context, input, item, this::bindActive));
        });
    }

    /** Supply a Java postimage only when the exact task has no recorded outcome. */
    @FunctionalInterface
    public interface EditSupplier {
        String propose(List<RecipeStepCatalogue.Hit> suggestions) throws IOException;
    }

    /**
     * Resolve under the existing task lock before calling a bounded, host-owned producer.
     * Every prior decision, including ADAPT and failed attempts, bypasses the producer.
     * The host must not reenter the same store. Only metadata and digests enter the journal.
     */
    public Decision recallOrCapture(String task, String input, RecipePlan.Metadata metadata, String source,
                                    RecipeStepCatalogue.Query query, EditSupplier supplier) throws IOException {
        requireSource(input, source);
        String context = metadata.context();
        return recovery.locked(task, this::bindActive, () -> {
            Decision prior = resolveActive(task, context, input, query.terms().text());
            if (prior.state() != Action.MISS) {
                return prior;
            }
            if (!metadata.parent().isEmpty()) {
                throw new IllegalArgumentException("Initial edit cannot claim a parent");
            }
            List<RecipeStepCatalogue.Hit> hints = new RecipeStepCatalogue(root).search(query);
            LOG.log(System.Logger.Level.DEBUG, "task proposal MISS suggestions={0}", hints.size());
            String after = supplier.propose(hints);
            if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(after)) {
                throw new IllegalArgumentException("Invalid Java text");
            }
            edits.capture(metadata, source, after,
                    item -> recovery.commit(task, context, input, item, this::bindActive));
            return resolveActive(task, context, input, query.terms().text());
        });
    }

    /**
     * Construct a fresh candidate from an explicitly selected verified parent occurrence.
     * Read the exact parent and rederive dependencies under the task lock. No model call,
     * source write or transfer of a parent's PASS is permitted.
     */
    public Decision reuseSlice(String task, String input, RecipePlan.Metadata metadata, String source,
                               String moveId, String stepId) throws IOException {
        requireSource(input, source);
        RecipePlan.requireDigest(moveId);
        if (!moveId.equals(metadata.parent())) {
            throw new IllegalArgumentException("Selected parent disagrees with metadata");
        }
        String context = metadata.context();
        return recovery.locked(task, this::bindActive, () -> {
            Decision prior = resolveActive(task, context, input, "");
            if (memory.state(moveId) != RecipeMemory.State.VERIFIED) {
                throw new IllegalStateException("Parent lacks a current complete review");
            }
            var parent = memory.get(moveId);
            var plan = metadata.bind(RecipeStepCatalogue.select(moveId, parent.plan(), stepId));
            if (prior.state() != Action.MISS && prior.state() != Action.ADAPT) {
                if ((prior.state() == Action.CANDIDATE || prior.state() == Action.VERIFIED
                        || prior.state() == Action.BLOCKED) && memory.get(prior.id()).plan().equals(plan)) {
                    return prior;
                }
                throw new IllegalStateException("Binding already has a different decision");
            }
            LOG.log(System.Logger.Level.DEBUG, "task slice parent={0} steps={1}", moveId, plan.steps().size());
            RecipeMemory.Move child;
            try {
                String output = new RewritePass().apply(plan, source);
                child = new RecipeMemory.Move(parent.format(), plan, input, Ledger.digest(output),
                        RecipeMemory.Check.MATCH);
            } catch (IllegalArgumentException | IllegalStateException refused) {
                // No postimage exists. Preserve the untouched input and the refused graph.
                child = new RecipeMemory.Move(parent.format(), plan, input, input, RecipeMemory.Check.RECIPE_REFUSED);
            }
            recovery.commit(task, context, input, child, this::bindActive);
            return resolveActive(task, context, input, "");
        });
    }

    private static void requireSource(String input, String source) {
        RecipePlan.requireDigest(input);
        if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(source)
                || !input.equals(Ledger.digest(source))) {
            throw new IllegalArgumentException("Source drift");
        }
    }

    private Decision resolveActive(String task, String context, String input, String text) throws IOException {
        var active = active(task);
        var parents = new ArrayList<Attempt>();
        Attempt finished = null;
        for (Attempt a : active) {
            if (context.equals(a.context()) && input.equals(a.input())) {
                List<RecipeMemory.Match> hits = switch (a.state()) {
                    case CANDIDATE, VERIFIED -> List.of(match(a, text));
                    default -> List.of();
                };
                return new Decision(a.state(), a.link().id(), a.check(), hits);
            }
            if (a.state() == Action.VERIFIED) {
                if (context.equals(a.context()) && input.equals(a.output())) {
                    finished = a;
                }
                parents.add(a);
            }
        }
        if (finished != null) {
            return new Decision(Action.ALREADY_APPLIED, finished.link().id(), "MATCH", List.of());
        }
        if (parents.isEmpty()) {
            return new Decision(Action.MISS, "", "", List.of());
        }
        return new Decision(Action.ADAPT, "", "", matchParents(parents, text));
    }

    private static RecipeMemory.Match match(Attempt a, String text) {
        var move = a.move();
        String id = a.link().id();
        var index = new RecipeIndex(List.of(RecipeMemory.document(id, move)));
        List<RecipeIndex.Hit> hits = index.search(text, Set.of(), 1);
        var hit = hits.isEmpty() ? new RecipeIndex.Hit(id, 0, Set.of()) : hits.getFirst();
        return match(a, hit);
    }

    /** Rank the verified roster once and preserve the legacy zero-score fallback. */
    private static List<RecipeMemory.Match> matchParents(List<Attempt> parents, String text) {
        Map<String, Attempt> byId = new TreeMap<>();
        var documents = new ArrayList<RecipeIndex.Document>(parents.size());
        for (Attempt parent : parents) {
            String id = parent.link().id();
            byId.put(id, parent);
            documents.add(RecipeMemory.document(id, parent.move()));
        }
        var index = new RecipeIndex(documents);
        var matches = new ArrayList<RecipeMemory.Match>(Math.min(100, parents.size()));
        for (RecipeIndex.Hit hit : index.search(text, Set.of(), 100)) {
            matches.add(match(byId.remove(hit.id()), hit));
        }
        for (var entry : byId.entrySet()) {
            if (matches.size() == 100) {
                break;
            }
            matches.add(match(entry.getValue(), new RecipeIndex.Hit(entry.getKey(), 0, Set.of())));
        }
        return List.copyOf(matches);
    }

    private static RecipeMemory.Match match(Attempt a, RecipeIndex.Hit hit) {
        var move = a.move();
        String id = a.link().id();
        var candidate = new RecipeMemory.Candidate(move.plan(), move.input(), move.output(), move.check());
        return new RecipeMemory.Match(id, hit.score(), hit.matchedTags(),
                RecipeMemory.State.valueOf(a.state().name()), candidate);
    }

    /**
     * Explicitly associate an existing move or residue with a task. A correction
     * names the current failed attempt. A move correcting a blocked move must
     * also preserve its parent in the plan. Receipts never transfer.
     */
    public void bind(String task, String context, String input, String id, boolean residue,
                     String previous) throws IOException {
        recovery.locked(task, this::bindActive, () -> {
            bindActive(task, context, input, id, residue, previous);
            return null;
        });
    }

    private void bindActive(String task, String context, String input, String id, boolean residue,
                            String previous) throws IOException {
        var link = new Link(task, id, residue, previous);
        var next = load(link);
        if (!input.equals(next.input()) || !context.equals(next.context())) {
            throw new IllegalArgumentException("Attempt binding mismatch");
        }
        Decision prior = resolveActive(task, context, input, "");
        if (id.equals(prior.id()) && prior.state() != Action.ALREADY_APPLIED) {
            Path directory = tasks.resolve(task);
            for (String key : Ledger.ids(directory)) {
                if (link.equals(Ledger.read(directory, key, Link.class))) {
                    return;
                }
            }
            throw new IllegalStateException("Stale predecessor");
        }
        if (prior.state() == Action.MISS || prior.state() == Action.ADAPT) {
            if (!previous.isEmpty()) {
                throw new IllegalArgumentException("Unknown predecessor");
            }
        } else {
            if (!prior.id().equals(previous)
                    || (prior.state() != Action.BLOCKED && prior.state() != Action.RESIDUE)) {
                throw new IllegalStateException("Expected the current failed attempt");
            }
            if (prior.state() == Action.BLOCKED && !residue && !previous.equals(next.move().plan().parent())) {
                throw new IllegalArgumentException("Preserve the rejected parent");
            }
        }
        for (String key : Ledger.ids(tasks.resolve(task))) {
            Link old = Ledger.read(tasks.resolve(task), key, Link.class);
            if (old.id().equals(id)) {
                throw new IllegalStateException("Cannot resurrect an earlier attempt");
            }
        }
        Ledger.append(tasks.resolve(task), link);
    }

    private List<Attempt> active(String task) throws IOException {
        RecipePlan.requireDigest(task);
        Path directory = tasks.resolve(task);
        Map<String, Attempt> all = new TreeMap<>();
        var replaced = new HashSet<String>();
        for (String key : Ledger.ids(directory)) {
            var link = Ledger.read(directory, key, Link.class);
            if (!task.equals(link.task()) || all.put(link.id(), load(link)) != null
                    || (!link.previous().isEmpty() && !replaced.add(link.previous()))) {
                throw new IOException("Inconsistent task history");
            }
        }
        if (!all.keySet().containsAll(replaced)) {
            throw new IOException("Missing task predecessor");
        }
        validateChains(all, replaced);
        all.keySet().removeAll(replaced);
        return List.copyOf(all.values());
    }

    private static void validateChains(Map<String, Attempt> all, Set<String> replaced) throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "task history attempts={0} heads={1}",
                all.size(), all.size() - replaced.size());
        // Every finite predecessor chain must be reachable from an unreplaced frontier.
        // A disconnected cyclic component would otherwise disappear as a false MISS.
        var visited = new HashSet<String>();
        var bindings = new HashSet<Binding>();
        for (var entry : all.entrySet()) {
            if (replaced.contains(entry.getKey())) {
                continue;
            }
            // Two stores may each have a valid head for the same task, context and input.
            // Never use hash ordering to choose a winner after those stores are combined.
            Binding binding = entry.getValue().binding();
            if (!bindings.add(binding)) {
                throw new IOException("Ambiguous task binding");
            }
            String id = entry.getKey();
            while (!id.isEmpty()) {
                if (!visited.add(id)) {
                    throw new IOException("Inconsistent task predecessor chain");
                }
                Attempt attempt = all.get(id);
                if (!binding.equals(attempt.binding())) {
                    throw new IOException("Task correction changed context or input");
                }
                id = attempt.link().previous();
            }
        }
        if (visited.size() != all.size()) {
            throw new IOException("Cyclic task predecessor chain");
        }
    }

    private Attempt load(Link link) throws IOException {
        if (link.residue()) {
            var item = edits.residue(link.id());
            return new Attempt(link, item.input(), item.output(), item.metadata().context(),
                    Action.RESIDUE, item.reason().name(), null);
        }
        var move = memory.get(link.id());
        return new Attempt(link, move.input(), move.output(), move.plan().context(),
                Action.valueOf(memory.state(link.id()).name()), move.check().name(), move);
    }
}
