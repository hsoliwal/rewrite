// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.BitSet;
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
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * Immutable retrieval snapshot. Search is advisory and never authorizes replay.
 * Build once per catalogue revision and share the resulting index between readers.
 * Storage scales with distinct token/document, tag/document and bigram/token pairs.
 */
public final class RecipeIndex {
    private static final int EXACT = 1000;
    private static final Pattern WORDS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+|(?<=\\p{Ll})(?=\\p{Lu})");
    private static final Pattern ACRONYM_END = Pattern.compile("\\p{Lu}(?=\\p{Lu}\\p{Ll})");
    private static final Comparator<Rank> BEST = Comparator.comparingInt(Rank::tier).reversed()
            .thenComparing(Comparator.comparingInt(Rank::score).reversed())
            .thenComparing(Rank::id);

    private final List<Document> documents;
    private final BitSet filterOnlyTags = new BitSet();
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

    /**
     * Bounded search with exact normalized tags. Require every {@code all} tag and at least
     * one {@code any} tag if given. Any {@code exclude} match vetoes the document.
     * Tag groups filter candidates without changing their lexical scores.
     */
    public record Query(String text, Set<String> all, Set<String> any, Set<String> exclude, int limit) {
        public Query {
            Objects.requireNonNull(text);
            if (limit < 1 || limit > 100) {
                throw new IllegalArgumentException("Expected a result limit of 1..100");
            }
            all = normalized(all);
            any = normalized(any);
            exclude = normalized(exclude);
        }
    }

    private record Rank(int slot, String id, int tier, int score) {}

    /** A confined writer for validated, distinct move IDs. Its private index never escapes. */
    static final class Appender {
        private final RecipeIndex index = new RecipeIndex(List.of());

        void append(Document document) {
            append(document, true);
        }

        /** Shared parent tags may filter a leaf without voting for every sibling. */
        void append(Document document, boolean scoreTags) {
            int slot = index.documents.size();
            index.documents.add(document);
            index.index(slot, document, scoreTags);
        }

        List<Hit> search(Query query, ToIntFunction<String> tier) {
            return index.search(query.text(), query.all(), query.any(), query.exclude(), query.limit(), tier);
        }
    }

    /** Index an isolated snapshot. Reject duplicate ids and blank tags. */
    public RecipeIndex(Collection<Document> documents) {
        this.documents = new ArrayList<>(documents);
        this.documents.sort(Comparator.comparing(Document::id));
        for (int slot = 0; slot < this.documents.size(); slot++) {
            Document document = this.documents.get(slot);
            if (slot > 0 && this.documents.get(slot - 1).id().equals(document.id())) {
                throw new IllegalArgumentException("Duplicate document id");
            }
            index(slot, document, true);
        }
    }

    private void index(int slot, Document document, boolean scoreTags) {
        if (!scoreTags) {
            filterOnlyTags.set(slot);
        }
        Set<String> terms = indexedTokens(document.summary());
        for (String tag : document.tags()) {
            byTag.computeIfAbsent(tagKey(tag), key -> new ArrayList<>()).add(slot);
            if (scoreTags) terms.addAll(indexedTokens(tag));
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
        return search(query, normalized(requiredTags), Set.of(), Set.of(), limit, tier(eligible));
    }

    /** Blank text requires a positive tag group. Exclusions alone never enumerate the catalogue. */
    public List<Hit> search(Query query) {
        return search(query, id -> true);
    }

    List<Hit> search(Query query, Predicate<String> eligible) {
        return search(query.text(), query.all(), query.any(), query.exclude(), query.limit(), tier(eligible));
    }

    private static ToIntFunction<String> tier(Predicate<String> eligible) {
        return id -> eligible.test(id) ? 0 : -1;
    }

    private List<Hit> search(String query, Set<String> all, Set<String> any, Set<String> exclude,
                             int limit, ToIntFunction<String> tier) {
        boolean constrained = !all.isEmpty() || !any.isEmpty();
        String normalized = Normalizer.normalize(query, Normalizer.Form.NFKC);
        if (limit == 0 || (!constrained && normalized.isBlank())) {
            return List.of();
        }
        Set<Integer> allowed = positiveSlots(all, any);
        if (constrained && allowed.isEmpty()) {
            return List.of();
        }
        Set<Integer> vetoed = union(exclude);
        Set<String> terms = tokens(normalized, false);
        Set<String> matched = new HashSet<>();
        Map<Integer, Long> totals = new HashMap<>();
        if (normalized.isBlank()) {
            allowed.removeAll(vetoed);
            allowed.forEach(slot -> totals.put(slot, (long) EXACT));
        }
        for (String term : terms) {
            Map<Integer, Integer> best = new HashMap<>();
            similarities(term).forEach((word, score) -> {
                matched.add(word);
                for (int slot : byToken.get(word)) {
                    if ((!constrained || allowed.contains(slot)) && !vetoed.contains(slot)) {
                        best.merge(slot, score, Integer::max);
                    }
                }
            });
            best.forEach((slot, score) -> totals.merge(slot, score.longValue(), Long::sum));
        }
        var top = new PriorityQueue<>(BEST.reversed());
        int divisor = Math.max(1, terms.size());
        totals.forEach((slot, sum) -> {
            String id = documents.get(slot).id();
            int priority = tier.applyAsInt(id);
            if (priority < 0) {
                return;
            }
            top.add(new Rank(slot, id, priority, Math.max(1, (int) (sum / divisor))));
            if (top.size() > limit) {
                top.remove();
            }
        });
        return top.stream().sorted(BEST).map(rank -> explain(rank, all, any, matched)).toList();
    }

    private Set<Integer> union(Set<String> tags) {
        Set<Integer> slots = new HashSet<>();
        for (String tag : tags) {
            slots.addAll(byTag.getOrDefault(tag, List.of()));
        }
        return slots;
    }

    private Set<Integer> positiveSlots(Set<String> all, Set<String> any) {
        if (all.isEmpty()) {
            return union(any);
        }
        List<List<Integer>> lists = all.stream().map(tag -> byTag.getOrDefault(tag, List.of()))
                .sorted(Comparator.comparingInt(List::size)).toList();
        Set<Integer> slots = new HashSet<>(lists.getFirst());
        for (int i = 1; i < lists.size() && !slots.isEmpty(); i++) {
            slots.retainAll(new HashSet<>(lists.get(i)));
        }
        if (!any.isEmpty() && !slots.isEmpty()) {
            slots.retainAll(union(any));
        }
        return slots;
    }

    private Hit explain(Rank rank, Set<String> all, Set<String> any, Set<String> matched) {
        Document document = documents.get(rank.slot());
        Set<String> tags = new HashSet<>(all);
        // The matched words span all postings, including siblings that did not pass the filters.
        boolean scoreTags = !filterOnlyTags.get(rank.slot());
        for (String tag : document.tags()) {
            String key = tagKey(tag);
            if (any.contains(key) || (scoreTags && !Collections.disjoint(indexedTokens(tag), matched))) {
                tags.add(key);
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

    private static Set<String> indexedTokens(String text) {
        return tokens(Normalizer.normalize(text, Normalizer.Form.NFKC), true);
    }

    /** Keep URLParser as one term. Index URL and Parser as aliases without adding query votes. */
    private static Set<String> tokens(String normalized, boolean aliases) {
        Set<String> words = new HashSet<>();
        for (String word : WORDS.split(normalized)) {
            if (word.isEmpty()) {
                continue;
            }
            words.add(word.toLowerCase(Locale.ROOT));
            if (aliases) {
                var boundary = ACRONYM_END.matcher(word);
                if (boundary.find()) {
                    words.add(word.substring(0, boundary.end()).toLowerCase(Locale.ROOT));
                    words.add(word.substring(boundary.end()).toLowerCase(Locale.ROOT));
                }
            }
        }
        return words;
    }

    private static Set<String> normalized(Set<String> tags) {
        Set<String> keys = new TreeSet<>();
        tags.forEach(tag -> keys.add(tagKey(tag)));
        return Collections.unmodifiableSet(keys);
    }

    static String tagKey(String tag) {
        String key = Normalizer.normalize(tag, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Blank tag");
        }
        return key;
    }
}
