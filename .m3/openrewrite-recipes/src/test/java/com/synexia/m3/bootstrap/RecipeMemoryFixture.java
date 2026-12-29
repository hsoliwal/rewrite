// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * A synthetic receiving-test projection for recipe evidence, not a recipe executor
 * or an authority to modify sources. One writer constructs each snapshot.
 */
final class RecipeMemoryFixture {
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9_.$:/-]{1,256}");
    private static final int MAX_ROWS = 10_000;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    public enum Status { PROPOSED, QUALIFIED, FAILED, REVOKED }

    /** Identity includes exact recipe/options/toolchain, not merely the recipe name. */
    public record Key(String recipe, String implementation, String options, String runtime) {
        public Key {
            symbol(recipe);
            digest(implementation);
            digest(options);
            digest(runtime);
        }
    }

    /**
     * A record preserves a generated proposal or an observed refinement.
     * Evidence identifies an externally verified receipt, not proof by itself.
     * Parents are ordered dependency record IDs, including repeated occurrences.
     */
    public record Entry(Key key, String scope, String preimage, String postimage,
                        String evidence, Status status, List<String> parents, Set<String> tags) {
        public Entry {
            Objects.requireNonNull(key);
            symbol(scope);
            digest(preimage);
            digest(postimage);
            digest(evidence);
            Objects.requireNonNull(status);
            parents = List.copyOf(parents);
            parents.forEach(RecipeMemoryFixture::digest);
            if (parents.size() > 256 || tags.size() > 64) throw new IllegalArgumentException("bounds");
            tags = Collections.unmodifiableSet(new TreeSet<>(tags));
            tags.forEach(RecipeMemoryFixture::symbol);
        }

        public String id() { return sha256(row(this).getBytes(StandardCharsets.UTF_8)); }
    }

    public record Hit(String id, Entry entry, int score) {}

    /** Required to be supplied by the host, not controlled by the stored proposal. */
    @FunctionalInterface
    public interface EvidenceVerifier {
        boolean verified(String id, Entry entry);
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, Set<String>> postings = new HashMap<>();
    private final Map<String, Set<String>> gramTerms = new HashMap<>();
    private record ReplayIdentity(Key key, String scope, String preimage, String postimage) {}
    private final Set<ReplayIdentity> revocations = new HashSet<>();

    private static ReplayIdentity identity(Entry e) {
        return new ReplayIdentity(e.key(), e.scope(), e.preimage(), e.postimage());
    }

    public String append(Entry entry) {
        Objects.requireNonNull(entry);
        String id = entry.id();
        Entry previous = entries.get(id);
        if (previous != null) {
            if (!previous.equals(entry)) throw new IllegalStateException("identity collision");
            return id;
        }
        if (entries.size() >= MAX_ROWS) throw new IllegalStateException("row limit");
        for (String parent : entry.parents()) {
            if (!entries.containsKey(parent)) throw new IllegalArgumentException("unknown predecessor " + parent);
        }
        entries.put(id, entry);
        for (String token : tokens(entry)) {
            postings.computeIfAbsent(token, ignored -> {
                if (token.length() >= 3) {
                    for (String gram : grams(token)) {
                        gramTerms.computeIfAbsent(gram, unused -> new HashSet<>()).add(token);
                    }
                }
                return new HashSet<>();
            }).add(id);
        }
        if (entry.status() == Status.REVOKED) revocations.add(identity(entry));
        return id;
    }

    /** Search is advisory; exact facets restrict candidates, fuzzy tokens only rank. */
    public List<Hit> search(String query, String authorizedScope, Set<String> requiredTags, int limit) {
        Objects.requireNonNull(query);
        symbol(authorizedScope);
        if (query.length() > 1024 || limit < 1 || limit > 1000) throw new IllegalArgumentException("query bounds");
        Set<String> facets = Set.copyOf(requiredTags);
        facets.forEach(RecipeMemoryFixture::symbol);
        Set<String> terms = words(query);
        Map<String, Integer> scores = new HashMap<>();
        for (String term : terms) {
            Map<String, Integer> best = new HashMap<>();
            Set<String> candidateTerms = new HashSet<>();
            if (postings.containsKey(term)) candidateTerms.add(term);
            if (term.length() >= 3) {
                for (String gram : grams(term)) {
                    candidateTerms.addAll(gramTerms.getOrDefault(gram, Set.of()));
                }
            }
            for (String candidate : candidateTerms) {
                int score = similarity(term, candidate);
                if (score > 0) {
                    for (String id : postings.get(candidate)) {
                        Entry entry = entries.get(id);
                        if (entry.scope().equals(authorizedScope) && entry.tags().containsAll(facets)) {
                            best.merge(id, score, Math::max);
                        }
                    }
                }
            }
            best.forEach((id, score) -> scores.merge(id, score, Integer::sum));
        }
        if (terms.isEmpty()) entries.keySet().forEach(id -> scores.put(id, 0));
        return scores.entrySet().stream()
                .filter(e -> entries.get(e.getKey()).scope().equals(authorizedScope)
                        && entries.get(e.getKey()).tags().containsAll(facets))
                .map(e -> new Hit(e.getKey(), entries.get(e.getKey()), e.getValue()))
                .sorted(Comparator.comparingInt(Hit::score).reversed().thenComparing(Hit::id))
                .limit(limit).toList();
    }

    /**
     * Return a unique, ordered dependency-closed evidence roster for host review only.
     * This is not an executable schedule: repeated operand occurrences remain in each Entry. Exact current
     * observation must match the proposed root; every receipt is independently checked.
     * Any recorded revocation for this exact key/scope/preimage/postimage denies reuse.
     */
    public List<Entry> reviewPlan(String root, Key key, String scope, String preimage,
                                  EvidenceVerifier verifier) {
        Objects.requireNonNull(verifier);
        digest(root);
        Entry selected = entries.get(root);
        if (selected == null || !selected.key().equals(key) || !selected.scope().equals(scope)
                || !selected.preimage().equals(preimage)) {
            throw new IllegalArgumentException("root identity mismatch");
        }
        ArrayList<Entry> ordered = new ArrayList<>();
        // Iterative DFS: protect against deep dependency chains and retain parent occurrence order.
        record Frame(String id, boolean exit) {}
        Deque<Frame> work = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        work.push(new Frame(root, false));
        while (!work.isEmpty()) {
            Frame frame = work.pop();
            if (visited.contains(frame.id())) continue;
            Entry candidate = entries.get(frame.id());
            if (frame.exit()) {
                visited.add(frame.id());
                if (candidate.status() != Status.QUALIFIED || revoked(candidate)
                        || !verifier.verified(frame.id(), candidate)) {
                    throw new IllegalStateException("unqualified evidence " + frame.id());
                }
                ordered.add(candidate);
            } else {
                work.push(new Frame(frame.id(), true));
                List<String> parents = candidate.parents();
                for (int i = parents.size() - 1; i >= 0; i--) work.push(new Frame(parents.get(i), false));
            }
        }
        return List.copyOf(ordered);
    }

    private boolean revoked(Entry e) {
        return revocations.contains(identity(e));
    }

    /** Canonical, bounded snapshot. Exclusive creation; no overwrite or merge authority. */
    public String save(Path path) throws IOException {
        byte[] bytes = encode();
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return sha256(bytes);
    }

    /** Read only a host-pinned snapshot. Corrupt, reordered or partial images fail closed. */
    public static RecipeMemoryFixture load(Path path, String expected) throws IOException {
        digest(expected);
        byte[] bytes;
        try (var in = Files.newInputStream(path)) {
            bytes = in.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES || !sha256(bytes).equals(expected)) {
            throw new IllegalArgumentException("snapshot seal mismatch");
        }
        String data = new String(bytes, StandardCharsets.UTF_8);
        if (!data.startsWith("recipe-memory-v1\n") || !data.endsWith("\n")) {
            throw new IllegalArgumentException("snapshot format");
        }
        RecipeMemoryFixture memory = new RecipeMemoryFixture();
        String[] lines = data.split("\n", -1);
        if (lines.length > MAX_ROWS + 2) throw new IllegalArgumentException("row limit");
        for (int i = 1; i < lines.length - 1; i++) {
            String[] f = lines[i].split("\t", -1);
            if (f.length != 12) throw new IllegalArgumentException("row format");
            Entry e = new Entry(new Key(f[1], f[2], f[3], f[4]), f[5], f[6], f[7], f[8],
                    Status.valueOf(f[9]), split(f[10]), Set.copyOf(split(f[11])));
            if (!e.id().equals(f[0]) || memory.entries.containsKey(f[0])) {
                throw new IllegalArgumentException("row identity");
            }
            memory.append(e);
        }
        if (!Arrays.equals(bytes, memory.encode())) throw new IllegalArgumentException("noncanonical snapshot");
        return memory;
    }

    private byte[] encode() {
        StringBuilder b = new StringBuilder("recipe-memory-v1\n");
        entries.forEach((id, e) -> b.append(id).append('\t').append(row(e)).append('\n'));
        byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("snapshot size");
        return bytes;
    }

    private static List<String> split(String value) {
        return value.isEmpty() ? List.of() : List.of(value.split(",", -1));
    }

    private static String row(Entry e) {
        Key k = e.key();
        return String.join("\t", k.recipe(), k.implementation(), k.options(), k.runtime(),
                e.scope(), e.preimage(), e.postimage(), e.evidence(), e.status().name(),
                String.join(",", e.parents()), String.join(",", e.tags()));
    }

    private static Set<String> tokens(Entry e) {
        Set<String> result = new HashSet<>(words(e.key().recipe()));
        result.addAll(words(e.scope()));
        e.tags().forEach(tag -> result.addAll(words(tag)));
        return result;
    }

    private static Set<String> words(String s) {
        Set<String> result = new HashSet<>();
        for (String w : s.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!w.isEmpty()) result.add(w);
        }
        return result;
    }

    private static int similarity(String a, String b) {
        if (a.equals(b)) return 1000;
        if (a.length() < 3 || b.length() < 3) return 0;
        Set<String> x = grams(a), y = grams(b);
        int union = x.size() + y.size();
        x.retainAll(y);
        int overlap = x.size();
        int score = 1000 * overlap / (union - overlap);
        return score >= 300 ? score : 0;
    }

    private static Set<String> grams(String s) {
        Set<String> result = new HashSet<>();
        String padded = "^" + s + "$";
        for (int i = 0; i + 3 <= padded.length(); i++) result.add(padded.substring(i, i + 3));
        return result;
    }

    private static void symbol(String s) {
        if (s == null || !SYMBOL.matcher(s).matches()) throw new IllegalArgumentException("invalid symbol");
    }

    private static void digest(String s) {
        if (s == null || !SHA.matcher(s).matches()) throw new IllegalArgumentException("invalid SHA-256");
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
