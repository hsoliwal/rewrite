// SPDX-FileCopyrightText: 2026 Hitesh Soliwal and Contributors to the Synexia Project
// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import org.openrewrite.config.RecipeDescriptor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Candidate-only, CPU-local projection of the existing OpenRewrite descriptor tree.
 * A descriptor is not executable authority. Caller-supplied invocation and artifact
 * digests must be independently established before any execution or replay.
 */
public final class M3RecipeDiscoveryIndex {
    private static final int MAX_NODES = 8192;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_WORDS = 65536;
    private static final int MAX_TEXT = 16384;
    private static final int MAX_SNAPSHOT_BYTES = 32 * 1024 * 1024;
    private static final int MAX_QUERY_TERMS = 12;

    public record Identity(String revision, String artifactSha256, String invocationSha256,
                           String contractSha256) {
        public Identity {
            hash(revision, 40, 64);
            hash(artifactSha256, 64);
            hash(invocationSha256, 64);
            hash(contractSha256, 64);
        }
        String key() {
            return digest(frame(revision, artifactSha256, invocationSha256, contractSha256));
        }
    }

    /** An occurrence, not a recipe class identity: repeated configured steps stay distinct. */
    public record Node(Identity identity, String occurrence, String name, String category,
                       String displayName, String description, List<String> tags,
                       List<String> children) {
        public Node {
            Objects.requireNonNull(identity);
            occurrence = checked(occurrence);
            name = checked(name);
            category = checked(category);
            displayName = checked(displayName);
            description = checked(description);
            tags = List.copyOf(tags);
            children = List.copyOf(children);
            if (name.isBlank() || tags.size() > MAX_NODES || children.size() > MAX_NODES
                    || !tags.equals(tags.stream().map(M3RecipeDiscoveryIndex::checked).distinct().sorted().toList()))
                throw new IllegalArgumentException("invalid descriptor fields");
            children.forEach(M3RecipeDiscoveryIndex::checked);
        }
        public String key() { return identity.key() + ":" + occurrence; }
    }

    public record Match(Node node, int score) {
        /** Fuzzy retrieval cannot confer permission to apply a transformation. */
        public boolean executionAuthority() { return false; }
    }

    /**
     * A history candidate binds an exact invocation, inputs, toolchain and evidence.
     * A cryptographic match is necessary, not sufficient, for admission.
     */
    public record ReplayKey(String closureRoot, String occurrenceKey, String inputSha256,
                            String toolchainSha256, String policySha256) {
        public ReplayKey {
            hash(closureRoot, 64);
            checkReplayOccurrence(occurrenceKey);
            hash(inputSha256, 64);
            hash(toolchainSha256, 64);
            hash(policySha256, 64);
        }
    }

    /** Require a canonical address that can fit in an ordered tree, even without its snapshot. */
    private static void checkReplayOccurrence(String key) {
        String[] path = checked(key).split("\\.", -1);
        if (path.length > MAX_DEPTH + 1 || !path[0].matches("[0-9a-f]{64}:0"))
            throw new IllegalArgumentException("invalid replay occurrence");
        int remaining = MAX_NODES - 1;
        for (int i = 1; i < path.length; i++) {
            // Each descent requires the child itself and all its preceding siblings.
            int ordinal = FrameReader.number(path[i], remaining - 1);
            remaining -= ordinal + 1;
        }
    }

    public enum Outcome { PASS, HOLD, FAIL }

    public record Receipt(ReplayKey key, Outcome outcome, String outputSha256, String evidenceSha256) {
        public Receipt {
            Objects.requireNonNull(key);
            Objects.requireNonNull(outcome);
            hash(outputSha256, 64);
            hash(evidenceSha256, 64);
        }
        /** No claim that supplied evidence is authentic or gates were executed. */
        public boolean exactCandidate(ReplayKey requested) {
            return outcome == Outcome.PASS && key.equals(requested);
        }
        public byte[] snapshot() {
            return ("M3_RECIPE_RECEIPT_1\n" + frame(key.closureRoot(), key.occurrenceKey(),
                    key.inputSha256(), key.toolchainSha256(), key.policySha256(),
                    outcome.name(), outputSha256, evidenceSha256)).getBytes(StandardCharsets.UTF_8);
        }
        public String receiptId() { return digest(snapshot()); }
        public static Receipt restore(byte[] bytes) {
            Objects.requireNonNull(bytes);
            if (bytes.length > 32768) throw new IllegalArgumentException("receipt budget");
            String text;
            try { text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
            catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException("receipt UTF-8", e); }
            String header = "M3_RECIPE_RECEIPT_1\n";
            if (!text.startsWith(header)) throw new IllegalArgumentException("receipt version");
            FrameReader r = new FrameReader(text, header.length());
            Receipt receipt = new Receipt(new ReplayKey(r.next(), r.next(), r.next(), r.next(), r.next()),
                    Outcome.valueOf(r.next()), r.next(), r.next());
            if (!Arrays.equals(bytes, receipt.snapshot())) throw new IllegalArgumentException("noncanonical receipt");
            return receipt;
        }
        public boolean executionAuthority() { return false; }
    }

    private final List<Node> nodes;
    private final NavigableMap<String, BitSet> postings = new TreeMap<>();
    private final String root;

    private M3RecipeDiscoveryIndex(List<Node> values) {
        if (values.size() > MAX_NODES) throw new IllegalArgumentException("node budget");
        nodes = values.stream().sorted(Comparator.comparing(Node::key)).toList();
        Map<String, Node> keys = new HashMap<>();
        long totalChars = 0;
        for (int i = 0; i < nodes.size(); i++) {
            Node n = nodes.get(i);
            if (keys.putIfAbsent(n.key(), n) != null) throw new IllegalArgumentException("duplicate occurrence");
            totalChars += (long) n.name().length() + n.category().length() + n.displayName().length()
                    + n.description().length() + n.occurrence().length() + 512;
            for (String tag : n.tags()) totalChars += tag.length() + 12L;
            for (String child : n.children()) totalChars += child.length() + 12L;
            if (totalChars > MAX_SNAPSHOT_BYTES / 4L) throw new IllegalArgumentException("snapshot budget");
            for (String word : words(String.join(" ", n.name(), n.category(), n.displayName(),
                    n.description(), String.join(" ", n.tags())))) {
                postings.computeIfAbsent(word, ignored -> new BitSet()).set(i);
                if (postings.size() > MAX_WORDS) throw new IllegalArgumentException("vocabulary budget");
            }
        }
        for (Node n : nodes) {
            String prefix = n.identity().key() + ":";
            if (!n.occurrence().matches("0(?:\\.[0-9]+){0,64}"))
                throw new IllegalArgumentException("invalid occurrence");
            int dot = n.occurrence().lastIndexOf('.');
            if (dot >= 0) {
                Node parent = keys.get(prefix + n.occurrence().substring(0, dot));
                if (parent == null || !parent.children().contains(n.occurrence()))
                    throw new IllegalArgumentException("orphan occurrence");
            }
            for (int i = 0; i < n.children().size(); i++) {
                String expected = n.occurrence() + "." + i;
                if (!expected.equals(n.children().get(i)) || !keys.containsKey(prefix + expected))
                    throw new IllegalArgumentException("missing or unordered child");
            }
        }
        root = digest(snapshot());
    }

    /** Captures a source-revision-and-invocation-bound ordered descriptor tree. */
    public static M3RecipeDiscoveryIndex capture(Identity identity, RecipeDescriptor descriptor) {
        List<Node> values = new ArrayList<>();
        collect(identity, descriptor, "0", 0, values, new IdentityHashMap<>());
        return new M3RecipeDiscoveryIndex(values);
    }

    private static void collect(Identity id, RecipeDescriptor descriptor, String path, int depth,
                                List<Node> values, IdentityHashMap<RecipeDescriptor, Boolean> active) {
        Objects.requireNonNull(descriptor);
        if (depth > MAX_DEPTH || values.size() == MAX_NODES)
            throw new IllegalArgumentException("descriptor budget");
        if (active.put(descriptor, Boolean.TRUE) != null)
            throw new IllegalArgumentException("descriptor cycle");
        String name = checked(descriptor.getName());
        int dot = name.lastIndexOf('.');
        List<RecipeDescriptor> children = descriptor.getRecipeList();
        if (children.size() > MAX_NODES - values.size() - 1)
            throw new IllegalArgumentException("child budget");
        List<String> childPaths = new ArrayList<>();
        for (int i = 0; i < children.size(); i++) childPaths.add(path + "." + i);
        values.add(new Node(id, path, name, dot < 0 ? "" : name.substring(0, dot),
                descriptor.getDisplayName(), descriptor.getDescription(),
                descriptor.getTags().stream().map(M3RecipeDiscoveryIndex::checked).sorted().toList(),
                childPaths));
        for (int i = 0; i < children.size(); i++)
            collect(id, children.get(i), childPaths.get(i), depth + 1, values, active);
        active.remove(descriptor);
    }

    /** Append-only set union; the same occurrence cannot silently change its metadata. */
    public static M3RecipeDiscoveryIndex accumulate(List<M3RecipeDiscoveryIndex> passes) {
        Map<String, Node> values = new TreeMap<>();
        for (M3RecipeDiscoveryIndex pass : passes) for (Node node : pass.nodes) {
            Node previous = values.putIfAbsent(node.key(), node);
            if (previous != null && !previous.equals(node))
                throw new IllegalArgumentException("conflicting occurrence " + node.key());
            if (values.size() > MAX_NODES) throw new IllegalArgumentException("node budget");
        }
        return new M3RecipeDiscoveryIndex(new ArrayList<>(values.values()));
    }

    public List<Node> nodes() { return nodes; }
    public String root() { return root; }

    /** Canonical length-framed metadata; store the exact bytes in versioned custody. */
    public byte[] snapshot() { return snapshot(nodes); }

    /** Stable across unrelated catalogue additions, but binds the selected ordered subtree. */
    public String closureRoot(String key) {
        String descendant = key + ".";
        List<Node> closure = nodes.stream()
                .filter(n -> n.key().equals(key) || n.key().startsWith(descendant)).toList();
        if (closure.isEmpty() || closure.stream().noneMatch(n -> n.key().equals(key)))
            throw new IllegalArgumentException("unknown occurrence");
        return digest(snapshot(closure));
    }

    private static byte[] snapshot(List<Node> selected) {
        StringBuilder b = new StringBuilder("M3_RECIPE_DISCOVERY_1\n");
        for (Node n : selected) {
            b.append(frame(n.identity().revision(), n.identity().artifactSha256(),
                    n.identity().invocationSha256(), n.identity().contractSha256(), n.occurrence(),
                    n.name(), n.category(), n.displayName(), n.description(),
                    Integer.toString(n.tags().size())));
            n.tags().forEach(t -> b.append(frame(t)));
            b.append(frame(Integer.toString(n.children().size())));
            n.children().forEach(c -> b.append(frame(c)));
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Restore an exact canonical versioned projection; callers verify custody separately. */
    public static M3RecipeDiscoveryIndex restore(byte[] bytes) {
        Objects.requireNonNull(bytes);
        if (bytes.length > MAX_SNAPSHOT_BYTES) throw new IllegalArgumentException("snapshot budget");
        String text;
        try { text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException("snapshot UTF-8", e); }
        String header = "M3_RECIPE_DISCOVERY_1\n";
        if (!text.startsWith(header)) throw new IllegalArgumentException("snapshot version");
        FrameReader r = new FrameReader(text, header.length());
        List<Node> values = new ArrayList<>();
        while (r.pos < text.length()) {
            if (values.size() == MAX_NODES) throw new IllegalArgumentException("node budget");
            Identity id = new Identity(r.next(), r.next(), r.next(), r.next());
            String occurrence = r.next(), name = r.next(), category = r.next(), display = r.next(), desc = r.next();
            List<String> tags = r.list(), children = r.list();
            if (!tags.equals(tags.stream().distinct().sorted().toList()))
                throw new IllegalArgumentException("noncanonical tags");
            values.add(new Node(id, occurrence, name, category, display, desc, tags, children));
        }
        M3RecipeDiscoveryIndex restored = new M3RecipeDiscoveryIndex(values);
        if (!Arrays.equals(bytes, restored.snapshot())) throw new IllegalArgumentException("noncanonical snapshot");
        return restored;
    }

    private static final class FrameReader {
        private final String text;
        private int pos;
        FrameReader(String text, int pos) { this.text = text; this.pos = pos; }
        String next() {
            int colon = text.indexOf(':', pos);
            if (colon < 0 || colon - pos < 1 || colon - pos > 5)
                throw new IllegalArgumentException("invalid frame");
            int length = number(text.substring(pos, colon), MAX_TEXT);
            pos = colon + 1;
            if (length > text.length() - pos) throw new IllegalArgumentException("truncated frame");
            String value = checked(text.substring(pos, pos + length));
            pos += length;
            return value;
        }
        List<String> list() {
            int count = number(next(), MAX_NODES);
            List<String> values = new ArrayList<>(count);
            for (int i = 0; i < count; i++) values.add(next());
            return values;
        }
        static int number(String s, int maximum) {
            if (!s.matches("0|[1-9][0-9]{0,4}")) throw new IllegalArgumentException("invalid count");
            int n = Integer.parseInt(s);
            if (n > maximum) throw new IllegalArgumentException("frame budget");
            return n;
        }
    }

    /** All terms must match. Exact category/tag facets are mandatory, not fuzzy filters. */
    public List<Match> search(String query, String category, Set<String> requiredTags, int limit) {
        if (limit < 1 || limit > MAX_NODES) throw new IllegalArgumentException("result limit");
        Set<String> terms = words(checked(query));
        if (terms.size() > MAX_QUERY_TERMS) throw new IllegalArgumentException("query budget");
        checked(category);
        requiredTags.forEach(M3RecipeDiscoveryIndex::checked);
        if (!query.isBlank() && terms.isEmpty()) return List.of();
        BitSet candidates = new BitSet(nodes.size());
        candidates.set(0, nodes.size());
        int[] scores = new int[nodes.size()];
        for (String term : terms) {
            BitSet seen = new BitSet(), exact = new BitSet();
            BitSet matched = postings.get(term);
            if (matched != null) { exact.or(matched); seen.or(matched); }
            // One insertion/deletion/substitution for non-short words; no vague short-word matches.
            if (term.length() >= 4) postings.forEach((word, ids) -> {
                if (word.length() >= 3 && oneEdit(term, word)) seen.or(ids);
            });
            candidates.and(seen);
            for (int id = candidates.nextSetBit(0); id >= 0; id = candidates.nextSetBit(id + 1))
                scores[id] += exact.get(id) ? 2 : 1;
        }
        List<Match> results = new ArrayList<>();
        for (int i = candidates.nextSetBit(0); i >= 0; i = candidates.nextSetBit(i + 1)) {
            Node n = nodes.get(i);
            if ((category.isEmpty() || n.category().equals(category)
                    || n.category().startsWith(category + "."))
                    && n.tags().containsAll(requiredTags)) results.add(new Match(n, scores[i]));
        }
        return results.stream().sorted(Comparator.comparingInt(Match::score).reversed()
                .thenComparing(m -> m.node().key())).limit(limit).toList();
    }

    private static Set<String> words(String text) {
        Set<String> result = new TreeSet<>();
        for (String token : text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
            if (!token.isEmpty()) result.add(token);
        return result;
    }

    static boolean oneEdit(String a, String b) {
        if (a.equals(b) || Math.abs(a.length() - b.length()) > 1) return false;
        if (a.length() > b.length()) return oneEdit(b, a);
        int i = 0, j = 0, edits = 0;
        while (i < a.length() && j < b.length()) {
            if (a.charAt(i) == b.charAt(j)) { i++; j++; }
            else {
                if (++edits > 1) return false;
                if (a.length() == b.length()) i++;
                j++;
            }
        }
        return edits + (b.length() - j) == 1;
    }

    private static String frame(String... fields) {
        StringBuilder b = new StringBuilder();
        for (String field : fields) b.append(field.length()).append(':').append(field);
        return b.toString();
    }

    private static String checked(String s) {
        Objects.requireNonNull(s);
        if (s.length() > MAX_TEXT || !StandardCharsets.UTF_8.newEncoder().canEncode(s))
            throw new IllegalArgumentException("text budget or malformed UTF-16");
        return s;
    }
    private static void hash(String h, int... lengths) {
        Objects.requireNonNull(h);
        if (Arrays.stream(lengths).noneMatch(n -> h.length() == n) || !h.matches("[0-9a-f]+"))
            throw new IllegalArgumentException("invalid digest");
    }
    private static String digest(String value) { return digest(value.getBytes(StandardCharsets.UTF_8)); }
    private static String digest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
