// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * A model or human proposal for one source. Node IDs name occurrences, so two
 * instances of one recipe can have different parameters and prerequisites.
 * The parent is an earlier move's digest or the empty string for a root.
 */
public record RecipePlan(String summary, Set<String> tags, String origin, String context,
                         String parent, List<Step> steps) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

    /** Validate and freeze the complete plan, independently of declaration order. */
    public RecipePlan {
        tags = new Metadata(summary, tags, origin, context, parent).tags();
        if (steps.isEmpty() || steps.size() > 256) {
            throw new IllegalArgumentException("Expected 1..256 steps");
        }
        steps = order(steps);
    }

    /** Intent and provenance shared by structured plans and raw edit capture. */
    public record Metadata(String summary, Set<String> tags, String origin, String context, String parent) {
        public Metadata {
            requireText(summary);
            requireText(origin);
            requireText(context);
            if (!parent.isEmpty()) {
                requireDigest(parent);
            }
            if (tags.isEmpty() || tags.size() > 64) {
                throw new IllegalArgumentException("Expected 1..64 tags");
            }
            tags.forEach(RecipePlan::requireText);
            tags.forEach(RecipeIndex::tagKey);
            tags = Collections.unmodifiableSet(new TreeSet<>(tags));
        }

        RecipePlan bind(List<Step> steps) {
            return new RecipePlan(summary, tags, origin, context, parent, steps);
        }
    }

    /** Closed set of supported, typed OpenRewrite recipes. */
    public enum Operation { CHANGE_METHOD_NAME, CHANGE_TYPE }

    /** One transformation. Every required ID is local to this plan. */
    public record Step(String id, Operation recipe, String from, String to, Set<String> requires) {
        public Step {
            if (!ID.matcher(id).matches()) {
                throw new IllegalArgumentException("Invalid step ID");
            }
            Objects.requireNonNull(recipe);
            requireText(from);
            requireText(to);
            requires = Collections.unmodifiableSet(new TreeSet<>(requires));
        }
    }

    static void requireDigest(String digest) {
        if (!SHA.matcher(digest).matches()) {
            throw new IllegalArgumentException("Expected a lowercase SHA-256 digest");
        }
    }

    private static void requireText(String value) {
        if (value.isBlank() || value.length() > 2048 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a short nonempty field");
        }
    }

    /** Kahn traversal. Resolve independent writes to the same file by ascending occurrence ID. */
    private static List<Step> order(List<Step> steps) {
        Map<String, Step> nodes = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        Map<String, Integer> pending = new HashMap<>();
        var ready = new PriorityQueue<String>();
        for (Step step : steps) {
            if (nodes.put(step.id(), step) != null) {
                throw new IllegalArgumentException("Duplicate step ID");
            }
            int count = step.requires().size();
            pending.put(step.id(), count);
            if (count == 0) {
                ready.add(step.id());
            }
            for (String required : step.requires()) {
                dependents.computeIfAbsent(required, key -> new ArrayList<>()).add(step.id());
            }
        }
        if (!nodes.keySet().containsAll(dependents.keySet())) {
            throw new IllegalArgumentException("Missing prerequisite");
        }
        var result = new ArrayList<Step>();
        while (!ready.isEmpty()) {
            String next = ready.remove();
            result.add(nodes.get(next));
            for (String child : dependents.getOrDefault(next, List.of())) {
                if (pending.merge(child, -1, Integer::sum) == 0) {
                    ready.add(child);
                }
            }
        }
        if (result.size() != steps.size()) {
            throw new IllegalArgumentException("Cyclic plan");
        }
        return List.copyOf(result);
    }
}
