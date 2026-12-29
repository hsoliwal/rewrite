// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;

/**
 * Read-only search over an M3RecipeDiscoveryIndex snapshot. No recipe activation,
 * option values, file access or approval decisions. Retain the caller's ordered descriptor snapshot
 * if you need to inspect a nomination. Rebuild after changing the available recipes.
 */
public final class RecipeIndex {
    private static final Pattern BOUNDARY = Pattern.compile(
            "(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern FUZZY = Pattern.compile("[a-z]{4,48}");
    private static final Comparator<Hit> RANK = Comparator.comparingInt(Hit::scoreMilli).reversed()
            .thenComparing(Hit::name).thenComparing(Hit::occurrenceKey)
            .thenComparing(Hit::displayName).thenComparingInt(Hit::ordinal);

    /** Ordinal is the zero-based position within this snapshot only, including same-name variants. */
    public record Hit(String name, String displayName, String occurrenceKey, Set<String> tags, int ordinal, int scoreMilli) {
        public Hit {
            tags = normalized(tags);
        }
    }

    private final List<Hit> rows;
    private final Map<String, Map<Integer, Integer>> postings = new HashMap<>();
    private final Map<String, Set<String>> spellings = new HashMap<>();

    public RecipeIndex(M3RecipeDiscoveryIndex catalogue) {
        var descriptors = catalogue.nodes();
        var snapshot = new java.util.ArrayList<Hit>(descriptors.size());
        for (var d : descriptors) {
            int ordinal = snapshot.size();
            var row = new Hit(d.name(), d.displayName(), d.key(), Set.copyOf(d.tags()), ordinal, 0);
            snapshot.add(row);
            index(ordinal, row.name() + " " + row.displayName() + " " + String.join(" ", row.tags()), 1000);
            index(ordinal, d.description(), 800);
        }
        rows = List.copyOf(snapshot);
        for (String word : postings.keySet()) {
            for (String key : keys(word)) {
                spellings.computeIfAbsent(key, unused -> new HashSet<>()).add(word);
            }
        }
    }

    private void index(int ordinal, String text, int weight) {
        for (String term : words(text)) {
            postings.computeIfAbsent(term, unused -> new HashMap<>()).merge(ordinal, weight, Math::max);
        }
    }

    /**
     * Require every distinct query term. Average the best score per term (name/display/tag 1000,
     * description 800, subtract 250 for a single typo). Whole tags are exact after trim and case
     * folding. A blank query with a positive tag filter browses the matching rows at score zero.
     */
    public List<Hit> search(String text, Set<String> all, Set<String> any, Set<String> exclude, int limit) {
        if (limit < 0 || limit > 8192 || text.length() > 16384) throw new IllegalArgumentException("query budget");
        if (limit == 0) return List.of();
        var required = normalized(all);
        var alternatives = normalized(any);
        var forbidden = normalized(exclude);
        var terms = words(text);
        if (terms.size() > 12) throw new IllegalArgumentException("too many search terms");
        if (terms.isEmpty() && (!text.isBlank() || required.isEmpty() && alternatives.isEmpty())) {
            return List.of();
        }
        Map<Integer, Long> totals = new HashMap<>();
        boolean first = true;
        for (String term : terms) {
            var matches = match(term);
            if (first) {
                matches.forEach((id, points) -> totals.put(id, points.longValue()));
                first = false;
            } else {
                totals.keySet().retainAll(matches.keySet());
                totals.replaceAll((id, total) -> total + matches.get(id));
            }
            if (totals.isEmpty()) return List.of();
        }
        var candidates = terms.isEmpty() ? rows.stream() : totals.keySet().stream().map(rows::get);
        return candidates.filter(h -> h.tags().containsAll(required))
                .filter(h -> alternatives.isEmpty() || !Collections.disjoint(h.tags(), alternatives))
                .filter(h -> Collections.disjoint(h.tags(), forbidden))
                .map(h -> new Hit(h.name(), h.displayName(), h.occurrenceKey(), h.tags(), h.ordinal(),
                        terms.isEmpty() ? 0 : (int) (totals.get(h.ordinal()) / terms.size())))
                .sorted(RANK).limit(limit).toList();
    }

    private Map<Integer, Integer> match(String term) {
        Map<Integer, Integer> matches = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (String key : keys(term)) {
            for (String word : spellings.getOrDefault(key, Set.of())) {
                if (!seen.add(word)) continue;
                int penalty = word.equals(term) ? 0 : 250;
                if (penalty != 0 && !oneEdit(term, word)) continue;
                postings.get(word).forEach((id, weight) -> matches.merge(id, weight - penalty, Math::max));
            }
        }
        return matches;
    }

    // Index one deletion per position in each distinct eligible word. Numbers, short and long
    // tokens remain exact. Verify collisions because equal deletion keys can also mean two edits.
    private static Set<String> keys(String word) {
        if (!FUZZY.matcher(word).matches()) return Set.of(word);
        Set<String> keys = new HashSet<>();
        keys.add(word);
        for (int i = 0; i < word.length(); i++) keys.add(word.substring(0, i) + word.substring(i + 1));
        return keys;
    }

    private static boolean oneEdit(String a, String b) {
        if (!FUZZY.matcher(a).matches() || !FUZZY.matcher(b).matches()) return false;
        if (a.length() < b.length()) return oneEdit(b, a);
        int i = 0;
        while (i < b.length() && a.charAt(i) == b.charAt(i)) i++;
        if (a.length() != b.length()) return a.substring(i + 1).equals(b.substring(i));
        return a.substring(i + 1).equals(b.substring(i + 1))
                || i + 1 < a.length() && a.charAt(i) == b.charAt(i + 1) && a.charAt(i + 1) == b.charAt(i)
                && a.substring(i + 2).equals(b.substring(i + 2));
    }

    private static Set<String> words(String text) {
        var matcher = WORD.matcher(BOUNDARY.matcher(text).replaceAll(" ").toLowerCase(Locale.ROOT));
        Set<String> terms = new HashSet<>();
        while (matcher.find()) terms.add(matcher.group());
        return terms;
    }

    private static Set<String> normalized(Set<String> tags) {
        Set<String> result = new TreeSet<>();
        for (String tag : tags) {
            if (tag.isBlank()) throw new IllegalArgumentException("blank tag");
            result.add(tag.strip().toLowerCase(Locale.ROOT));
        }
        return Collections.unmodifiableSet(result);
    }
}
