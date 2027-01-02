// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.State;
import com.synexia.m3.memory.RecipePlan.Step;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Deterministic discovery over a host-selected cohort. Verification of a larger
 * move is evidence for discovery only. No extracted slice has replay authority.
 */
public final class RecipePatterns {
    private static final int MAX_MOVES = 64;
    private static final int MAX_STEPS = 32;
    private static final System.Logger LOG = System.getLogger(RecipePatterns.class.getName());
    private final RecipeMemory memory;

    /** Use the current local ledger. The host serializes access with recording and review. */
    public RecipePatterns(Path store) {
        memory = new RecipeMemory(store);
    }

    /** Select related moves together with known failures. Oversized cohorts are refused intact. */
    public record Selection(List<String> ids) {
        public Selection {
            if (ids.isEmpty() || ids.size() > MAX_MOVES) {
                throw new IllegalArgumentException("Select 1..64 move IDs");
            }
            ids.forEach(RecipePlan::requireDigest);
            ids = List.copyOf(new TreeSet<>(ids));
        }
    }

    /** Supply a current pattern, new provenance and exactly the named variation slots. */
    public record Request(Selection selection, String pattern, RecipePlan.Metadata metadata,
                          Map<String, String> bindings) {
        public Request {
            RecipePlan.requireDigest(pattern);
            bindings = Map.copyOf(bindings);
        }
    }

    /** An empty option denotes a named parameter. Dependency IDs refer to earlier occurrences. */
    public record Atom(String id, RecipePlan.Operation recipe, String from, String to, List<String> requires) {
        public Atom {
            requires = List.copyOf(requires);
        }

        Step fill(Map<String, String> bindings) {
            return new Step(id, recipe, bindings.getOrDefault(id + ".from", from),
                    bindings.getOrDefault(id + ".to", to), Set.copyOf(requires));
        }
    }

    /** Evidence lists name whole moves, including failed contexts where the slice occurred. */
    public record Template(String id, List<Atom> steps, List<String> parameters, List<String> support,
                           List<String> blocked, List<String> pending, Map<String, Map<String, String>> examples) {
        public Template {
            steps = List.copyOf(steps);
            parameters = List.copyOf(parameters);
            support = List.copyOf(support);
            blocked = List.copyOf(blocked);
            pending = List.copyOf(pending);
            var frozen = new TreeMap<String, Map<String, String>>();
            examples.forEach((key, row) -> frozen.put(key, Collections.unmodifiableMap(new TreeMap<>(row))));
            examples = Collections.unmodifiableMap(frozen);
        }
    }

    private record Shape(String anchor, List<Atom> topology) {}
    private record Sample(String id, String origin, String input, State state, boolean whole, List<Step> steps) {}

    /** Extract each ancestor-closed slice and the whole DAG, grouped by topology and first input option. */
    public List<Template> mine(Selection selection) throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "Mining {0} recipe moves", selection.ids().size());
        return List.copyOf(discover(selection).keySet());
    }

    /** Recompute the evidence snapshot and return a proposal for the ordinary record and review gates. */
    public RecipePlan instantiate(Request request) throws IOException {
        LOG.log(System.Logger.Level.DEBUG, "Instantiating a recipe pattern");
        for (var entry : discover(request.selection()).entrySet()) {
            Template template = entry.getKey();
            if (!template.id().equals(request.pattern())) {
                continue;
            }
            if (!request.bindings().keySet().equals(Set.copyOf(template.parameters()))) {
                throw new IllegalArgumentException("Missing or extra pattern bindings");
            }
            var steps = template.steps().stream().map(atom -> atom.fill(request.bindings())).toList();
            for (Sample sample : entry.getValue()) {
                // A failure in a larger DAG does not establish which of its operations failed.
                if (sample.state() == State.BLOCKED && sample.whole() && sample.steps().equals(steps)) {
                    throw new IllegalStateException("Selected cohort contains this blocked substitution");
                }
            }
            return request.metadata().bind(steps);
        }
        throw new IllegalStateException("Pattern absent or its supporting evidence changed");
    }

    private Map<Template, List<Sample>> discover(Selection selection) throws IOException {
        var groups = new HashMap<Shape, List<Sample>>();
        for (String id : selection.ids()) {
            var move = memory.get(id);
            State state = memory.state(id);
            for (List<Step> slice : slices(move.plan().steps())) {
                var topology = slice.stream().map(s -> atom(s, "", "")).toList();
                var shape = new Shape(slice.getFirst().from(), topology);
                groups.computeIfAbsent(shape, k -> new ArrayList<>())
                        .add(new Sample(id, move.plan().origin(), move.input(), state,
                                slice.size() == move.plan().steps().size(), slice));
            }
        }
        var found = new TreeMap<Template, List<Sample>>(Comparator.comparing(Template::id));
        for (List<Sample> group : groups.values()) {
            List<Sample> support = distinctSupport(group);
            if (support.size() >= 2) {
                found.put(generalize(group, support), group);
            }
        }
        return found;
    }

    // Maximum bipartite matching avoids counting an origin or input twice. An earlier
    // shared example can move to a different input to make room for a new witness.
    private static List<Sample> distinctSupport(List<Sample> group) {
        var choices = new TreeMap<String, List<Sample>>();
        for (Sample sample : group) {
            if (sample.state() == State.VERIFIED) {
                choices.computeIfAbsent(sample.origin(), key -> new ArrayList<>()).add(sample);
            }
        }
        var selected = new HashMap<String, Sample>();
        for (String origin : choices.keySet()) {
            assign(origin, choices, selected, new HashSet<>());
        }
        return selected.values().stream().sorted(Comparator.comparing(Sample::id)).toList();
    }

    private static boolean assign(String origin, Map<String, List<Sample>> choices,
                                  Map<String, Sample> selected, Set<String> visited) {
        for (Sample sample : choices.get(origin)) {
            if (visited.add(sample.input())) {
                Sample prior = selected.get(sample.input());
                if (prior == null || assign(prior.origin(), choices, selected, visited)) {
                    selected.put(sample.input(), sample);
                    return true;
                }
            }
        }
        return false;
    }

    private static Template generalize(List<Sample> group, List<Sample> support) throws IOException {
        var atoms = new ArrayList<Atom>();
        var columns = new Columns(support);
        var baseline = support.getFirst().steps();
        for (int i = 0; i < baseline.size(); i++) {
            Step first = baseline.get(i);
            String from = columns.option(i, first.id() + ".from", Step::from);
            String to = columns.option(i, first.id() + ".to", Step::to);
            atoms.add(atom(first, from, to));
        }
        String id = Ledger.digest("recipe-pattern-v1\n" + Ledger.JSON.writeValueAsString(group));
        return new Template(id, atoms, columns.slots, ids(support, State.VERIFIED), ids(group, State.BLOCKED),
                ids(group, State.CANDIDATE), columns.examples);
    }

    private static final class Columns {
        private final List<Sample> support;
        private final List<String> slots = new ArrayList<>();
        private final Map<String, Map<String, String>> examples = new TreeMap<>();

        private Columns(List<Sample> support) {
            this.support = support;
            for (Sample sample : support) {
                examples.put(sample.id(), new TreeMap<>());
            }
        }

        private String option(int index, String name, Function<Step, String> field) {
            String first = field.apply(support.getFirst().steps().get(index));
            if (support.stream().allMatch(s -> first.equals(field.apply(s.steps().get(index))))) {
                return first;
            }
            slots.add(name);
            for (Sample sample : support) {
                examples.get(sample.id()).put(name, field.apply(sample.steps().get(index)));
            }
            return "";
        }
    }

    private static List<String> ids(List<Sample> group, State state) {
        return group.stream().filter(s -> s.state() == state).map(Sample::id).distinct().toList();
    }

    private static Atom atom(Step step, String from, String to) {
        return new Atom(step.id(), step.recipe(), from, to, List.copyOf(step.requires()));
    }

    // Bit i represents occurrence i. A 32-step plan has at most 33 slices, never its powerset.
    private static List<List<Step>> slices(List<Step> steps) {
        if (steps.size() > MAX_STEPS) {
            throw new IllegalArgumentException("Pattern mining supports at most 32 steps per move");
        }
        var ancestors = new HashMap<String, Long>();
        var masks = new TreeSet<Long>();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            long closure = 1L << i;
            for (String parent : step.requires()) {
                closure |= ancestors.get(parent);
            }
            ancestors.put(step.id(), closure);
            masks.add(closure);
        }
        masks.add((1L << steps.size()) - 1);
        return masks.stream().map(mask -> canonical(steps, mask)).toList();
    }

    private static List<Step> canonical(List<Step> steps, long mask) {
        var names = new HashMap<String, String>();
        var result = new ArrayList<Step>();
        int size = Long.bitCount(mask);
        while (mask != 0) {
            Step old = steps.get(Long.numberOfTrailingZeros(mask));
            mask &= mask - 1;
            String name = (size > 10 && result.size() < 10 ? "n0" : "n") + result.size();
            names.put(old.id(), name);
            var requires = new TreeSet<String>();
            old.requires().forEach(parent -> requires.add(names.get(parent)));
            result.add(new Step(name, old.recipe(), old.from(), old.to(), requires));
        }
        return List.copyOf(result);
    }
}
