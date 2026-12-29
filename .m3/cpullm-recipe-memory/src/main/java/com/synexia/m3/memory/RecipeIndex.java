// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Immutable retrieval snapshot. Search is advisory and never authorizes replay.
 * Build once per catalogue revision and share the resulting index between readers.
 * Storage scales with distinct token/document, tag/document and bigram/token pairs.
 */
public final class RecipeIndex {
    private static final int EXACT = 1000;
    private static final Pattern WORDS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+|(?<=\\p{Ll})(?=\\p{Lu})");
    private static final Comparator<Rank> BEST = Comparator.comparingInt(Rank::score).reversed()
            .thenComparingInt(Rank::slot);

    private final List<Document> documents;
    private final Map<String, List<Integer>> byTag = new HashMap<>();
    private final Map<String, List<Integer>> byToken = new HashMap<>();
    private final Map<String, List<String>> byGram = new HashMap<>();
    private final Map<String, Integer> widths = new HashMap<>();

    /** Opaque id, searchable summary and structured tags. Ids never contribute lexical evidence. */
    public record Document(String id, String summary, Set<String> tags) {
        public Document {
            if (id.isBlank()) {
                throw new IllegalArgumentException("Blank document id");
            }
            Objects.requireNonNull(summary);
            tags = Set.copyOf(tags);
        }
    }

    /** Candidate score in thousandths and normalized matching tags, ordered for stable reporting. */
    public record Hit(String id, int score, Set<String> matchedTags) {
        public Hit {
            matchedTags = Collections.unmodifiableSet(new TreeSet<>(matchedTags));
        }
    }

    private record Rank(int slot, int score) {}

    /** Index an isolated snapshot. Reject duplicate ids and blank tags. */
    public RecipeIndex(Collection<Document> documents) {
        this.documents = documents.stream().sorted(Comparator.comparing(Document::id)).toList();
        for (int slot = 0; slot < this.documents.size(); slot++) {
            Document document = this.documents.get(slot);
            if (slot > 0 && this.documents.get(slot - 1).id().equals(document.id())) {
                throw new IllegalArgumentException("Duplicate document id");
            }
            index(slot, document);
        }
    }

    private void index(int slot, Document document) {
        Set<String> terms = tokens(document.summary());
        for (String tag : document.tags()) {
            byTag.computeIfAbsent(tagKey(tag), key -> new ArrayList<>()).add(slot);
            terms.addAll(tokens(tag));
        }
        for (String term : terms) {
            List<Integer> postings = byToken.computeIfAbsent(term, key -> new ArrayList<>());
            if (postings.isEmpty()) {
                Set<String> grams = bigrams(term);
                widths.put(term, grams.size());
                for (String gram : grams) {
                    byGram.computeIfAbsent(gram, key -> new ArrayList<>()).add(term);
                }
            }
            postings.add(slot);
        }
    }

    /**
     * Intersect whole tags (NFKC, stripped, lower case) and rank by the mean best token
     * similarity per distinct query term, including zero for misses. Ties use ascending id.
     * Blank text requires at least one tag. A negative limit or blank tag is invalid.
     * Search visits matching postings and retains at most {@code limit} ranked slots.
     */
    public List<Hit> search(String query, Set<String> requiredTags, int limit) {
        return search(query, requiredTags, limit, id -> true);
    }

    List<Hit> search(String query, Set<String> requiredTags, int limit, Predicate<String> eligible) {
        if (limit < 0) {
            throw new IllegalArgumentException("Negative result limit");
        }
        Set<String> filters = new HashSet<>();
        requiredTags.forEach(tag -> filters.add(tagKey(tag)));
        Set<Integer> allowed = intersect(filters);
        if (limit == 0 || (!filters.isEmpty() && allowed.isEmpty())) {
            return List.of();
        }
        Set<String> terms = tokens(query);
        Set<String> matched = new HashSet<>();
        Map<Integer, Long> totals = new HashMap<>();
        if (query.isBlank()) {
            allowed.forEach(slot -> totals.put(slot, (long) EXACT));
        }
        for (String term : terms) {
            Map<Integer, Integer> best = new HashMap<>();
            similarities(term).forEach((word, score) -> {
                matched.add(word);
                for (int slot : byToken.get(word)) {
                    if (filters.isEmpty() || allowed.contains(slot)) {
                        best.merge(slot, score, Integer::max);
                    }
                }
            });
            best.forEach((slot, score) -> totals.merge(slot, score.longValue(), Long::sum));
        }
        var top = new PriorityQueue<>(BEST.reversed());
        int divisor = Math.max(1, terms.size());
        totals.forEach((slot, sum) -> {
            if (!eligible.test(documents.get(slot).id())) {
                return;
            }
            top.add(new Rank(slot, Math.max(1, (int) (sum / divisor))));
            if (top.size() > limit) {
                top.remove();
            }
        });
        return top.stream().sorted(BEST).map(rank -> explain(rank, filters, matched)).toList();
    }

    private Set<Integer> intersect(Set<String> filters) {
        if (filters.isEmpty()) {
            return Set.of();
        }
        List<List<Integer>> lists = filters.stream().map(tag -> byTag.getOrDefault(tag, List.of()))
                .sorted(Comparator.comparingInt(List::size)).toList();
        Set<Integer> slots = new HashSet<>(lists.getFirst());
        for (int i = 1; i < lists.size() && !slots.isEmpty(); i++) {
            slots.retainAll(new HashSet<>(lists.get(i)));
        }
        return slots;
    }

    private Hit explain(Rank rank, Set<String> filters, Set<String> matched) {
        Document document = documents.get(rank.slot());
        Set<String> tags = new HashSet<>(filters);
        for (String tag : document.tags()) {
            if (!Collections.disjoint(tokens(tag), matched)) {
                tags.add(tagKey(tag));
            }
        }
        return new Hit(document.id(), rank.score(), tags);
    }

    /** Padded bigram Dice coefficient, at least 0.5. Only identical tokens earn full credit. */
    private Map<String, Integer> similarities(String term) {
        Map<String, Integer> scores = new HashMap<>();
        Set<String> grams = bigrams(term);
        for (String gram : grams) {
            for (String word : byGram.getOrDefault(gram, List.of())) {
                scores.merge(word, 1, Integer::sum);
            }
        }
        scores.replaceAll((word, overlap) ->
                Math.min(EXACT - 1, 2 * EXACT * overlap / (grams.size() + widths.get(word))));
        scores.values().removeIf(score -> score < EXACT / 2);
        if (byToken.containsKey(term)) {
            scores.put(term, EXACT);
        }
        return scores;
    }

    /** Short identifiers and very long tokens are exact-only. Keep Unicode code points intact. */
    private static Set<String> bigrams(String term) {
        int length = term.codePointCount(0, term.length());
        if (length < 4 || length > 64) {
            return Set.of();
        }
        int[] points = ("^" + term + "$").codePoints().toArray();
        Set<String> grams = new HashSet<>();
        for (int i = 1; i < points.length; i++) {
            grams.add(new String(points, i - 1, 2));
        }
        return grams;
    }

    private static Set<String> tokens(String text) {
        Set<String> words = new HashSet<>();
        for (String word : WORDS.split(Normalizer.normalize(text, Normalizer.Form.NFKC))) {
            if (!word.isEmpty()) {
                words.add(word.toLowerCase(Locale.ROOT));
            }
        }
        return words;
    }

    static String tagKey(String tag) {
        String key = Normalizer.normalize(tag, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Blank tag");
        }
        return key;
    }
}
