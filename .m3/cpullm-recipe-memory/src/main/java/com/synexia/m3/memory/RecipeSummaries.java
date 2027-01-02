// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.AnchorChunks.Chunk;
import com.synexia.m3.memory.RecipeMemory.State;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Serial roster, parallel extractors, independent source checks, ordered DAG reduction
 * and an immutable knowledge receipt. The host serializes store mutations. Extracts
 * and lexical signals are advisory and cannot change the move's review state.
 */
public final class RecipeSummaries {
    private static final System.Logger LOG = System.getLogger(RecipeSummaries.class.getName());
    private static final String FORMAT = "recipe-summary-v1";
    private static final Pattern SIGNAL = Pattern.compile(
            "(?i)(?<![a-z0-9_])(FAIL|FAILED|ERROR|BLOCKED|WARN|WARNING|NOT_RUN|UNKNOWN|PASS|PASSED)(?![a-z0-9_])");
    private static final Set<String> ADVERSE = Set.of("FAIL", "FAILED", "ERROR", "BLOCKED", "WARN", "WARNING");
    private static final Set<String> OTHER = Set.of("PASS", "PASSED", "UNKNOWN", "NOT_RUN");
    private static final int MAX_CHUNKS = 4096;
    private static final int MAX_CHARS = 1 << 20;
    private final Path knowledge;
    private final Path root;
    private final RecipeMemory memory;
    private final int chunkChars;
    private final int slots;
    private final int workers;
    private final Function<String, Extract> worker;
    private final LinkedHashMap<String, Extract> cache = new LinkedHashMap<>();

    /** Sources and independent host pins are keyed by occurrence ID, including repeated text. */
    public record Input(String move, String previous, Map<String, String> sources, Map<String, String> pins) {
        public Input {
            RecipePlan.requireDigest(move);
            if (!previous.isEmpty() && !previous.equals("last")) RecipePlan.requireDigest(previous);
            sources = Map.copyOf(sources);
            pins = Map.copyOf(pins);
        }
    }

    /** One memory window for successive passes. Each successful pass commits separately. */
    public record Batch(int chunkChars, int slots, int workers, List<Input> passes, RecipeIndex.Query query) {
        public Batch {
            passes = List.copyOf(passes);
            if (passes.isEmpty() || passes.size() > 64) throw new IllegalArgumentException("Pass budget");
        }

        public List<Report> run(Path root) throws IOException {
            var engine = new RecipeSummaries(root, chunkChars, slots, workers);
            var results = new ArrayList<Report>();
            Input prior = null;
            long remaining = 4L * MAX_CHARS;
            for (Input pass : passes) {
                if ("last".equals(pass.previous())) {
                    if (results.isEmpty()) throw new IllegalArgumentException("Missing prior pass");
                    var sources = new TreeMap<String, String>();
                    if (pass.move().equals(prior.move())) sources.putAll(prior.sources());
                    sources.putAll(pass.sources());
                    pass = new Input(pass.move(), results.getLast().receipt(), sources, pass.pins());
                }
                remaining -= pass.sources().values().stream().mapToLong(String::length).sum();
                if (remaining < 0) throw new IllegalArgumentException("Expanded batch budget");
                results.add(engine.run(pass, query));
                prior = pass;
            }
            return List.copyOf(results);
        }
    }

    /** Offsets are absolute UTF-16 indices in the original step report. */
    public record Signal(int offset, String token) {}
    public record Leaf(int start, int end, int line, String kind, String anchor, String digest,
                       int offset, String excerpt) {}
    public record StepView(String id, List<String> requires, String digest, List<Leaf> chunks,
                           List<Signal> signals, List<String> closure, int adverse, String focus) {}
    public record Match(String step, int start, int score, Set<String> matchedTags) {}
    public record Report(String move, State state, String receipt, String previous, List<StepView> steps,
                         Set<String> signals, Set<String> observed, List<String> changed, List<String> affected,
                         List<String> removed, int computed, int reused, List<Match> matches) {}

    // The store holds commitments and a controlled vocabulary, never the snippets.
    private record Receipt(String format, String move, String previous, String reviews, int chunkChars,
                           Map<String, String> steps, String projection, Set<String> observed) {}
    private record Work(Map<String, List<Chunk>> chunks, Map<String, String> unique) {}
    record Extract(int offset, String text) {}

    public RecipeSummaries(Path root, int chunkChars, int slots, int workers) {
        this(root, chunkChars, slots, workers, RecipeSummaries::extract);
    }

    RecipeSummaries(Path root, int chunkChars, int slots, int workers, Function<String, Extract> worker) {
        if (slots < 1 || slots > MAX_CHUNKS || chunkChars < 32 || chunkChars > 8192
                || workers < 1 || workers > 64) throw new IllegalArgumentException("Invalid summary budget");
        this.root = root;
        this.knowledge = root.resolve("knowledge");
        this.memory = new RecipeMemory(root);
        this.slots = slots;
        this.workers = Math.min(workers, Runtime.getRuntime().availableProcessors());
        this.chunkChars = chunkChars;
        this.worker = worker;
    }

    public synchronized int slotCount() {
        return cache.size();
    }

    /** No cache publication or receipt until every worker and every independent check succeeds. */
    public synchronized Report run(Input pass, RecipeIndex.Query query) throws IOException {
        var plan = memory.get(pass.move()).plan();
        var prior = previous(pass, plan);
        var work = construct(pass, plan);
        LOG.log(System.Logger.Level.DEBUG, "summary roster steps={0} distinct={1}", plan.steps().size(), work.unique().size());
        Map<String, Extract> extracts = compute(work);
        var checked = verify(pass, plan, work, extracts);
        var views = reduce(pass, plan, checked);
        int computed = (int) extracts.keySet().stream().filter(k -> !cache.containsKey(k)).count();
        var report = join(pass, prior, views, query, plan, computed);
        // Touch only after a successful join, in encounter order even on a warm pass.
        for (List<Chunk> chunks : work.chunks().values()) {
            for (Chunk chunk : chunks) {
                String key = chunk.digest();
                cache.remove(key);
                cache.put(key, extracts.get(key));
                if (cache.size() > slots) cache.pollFirstEntry();
            }
        }
        LOG.log(System.Logger.Level.DEBUG, "summary return computed={0} reused={1}", report.computed(), report.reused());
        return report;
    }

    private Receipt previous(Input pass, RecipePlan plan) throws IOException {
        if (pass.previous().isEmpty()) return null;
        Receipt prior = Ledger.read(knowledge, pass.previous(), Receipt.class);
        if (!FORMAT.equals(prior.format()) || !(prior.move().equals(pass.move()) || prior.move().equals(plan.parent()))) {
            throw new IllegalArgumentException("Unrelated pass");
        }
        return prior;
    }

    private Work construct(Input pass, RecipePlan plan) {
        if (!pass.sources().keySet().equals(pass.pins().keySet()) || pass.sources().size() != plan.steps().size()) {
            throw new IllegalArgumentException("Incomplete roster");
        }
        var chunks = new LinkedHashMap<String, List<Chunk>>();
        var unique = new LinkedHashMap<String, String>();
        int remaining = MAX_CHUNKS;
        int chars = MAX_CHARS;
        for (var step : plan.steps()) {
            String source = pass.sources().get(step.id());
            if (source == null || source.length() > chars || source.isBlank()
                    || !Ledger.digest(source).equals(pass.pins().get(step.id()))) {
                throw new IllegalArgumentException("Missing or changed step evidence");
            }
            chars -= source.length();
            var ranges = AnchorChunks.split(source, chunkChars, remaining);
            remaining -= ranges.size();
            chunks.put(step.id(), ranges);
            for (Chunk chunk : ranges) {
                String slice = source.substring(chunk.start(), chunk.end());
                String previous = unique.putIfAbsent(chunk.digest(), slice);
                if (previous != null && !previous.equals(slice)) throw new IllegalStateException("Conflicting leaf");
            }
        }
        return new Work(chunks, unique);
    }

    private Map<String, Extract> compute(Work work) throws IOException {
        var ready = new HashMap<String, Extract>();
        var pending = new LinkedHashMap<String, Future<Extract>>();
        try (var pool = Executors.newFixedThreadPool(Math.min(workers, work.unique().size()))) {
            for (var item : work.unique().entrySet()) {
                String key = item.getKey();
                Extract hit = cache.get(key);
                if (hit == null) pending.put(key, pool.submit(() -> worker.apply(item.getValue())));
                else ready.put(key, hit);
            }
            try {
                for (var item : pending.entrySet()) ready.put(item.getKey(), item.getValue().get());
            } catch (InterruptedException interrupted) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted summary", interrupted);
            } catch (ExecutionException failed) {
                pool.shutdownNow();
                throw new IllegalStateException("Summary worker failed", failed.getCause());
            }
        }
        return ready;
    }

    /** Prefer an adverse line, then uncertainty, then positive or ordinary content. */
    static Extract extract(String slice) {
        int best = -1, at = 0;
        var matcher = SIGNAL.matcher(slice);
        while (matcher.find()) {
            int rank = priority(matcher.group().toUpperCase(Locale.ROOT));
            if (rank > best) {
                best = rank;
                at = matcher.start();
            }
        }
        if (best < 0) {
            while (at < slice.length() && Character.isWhitespace(slice.charAt(at))) at++;
            if (at == slice.length()) return new Extract(0, "");
        }
        return lineAt(slice, at);
    }

    private static Extract lineAt(String slice, int at) {
        int start = at;
        while (start > 0 && at - start < 64 && slice.charAt(start - 1) != '\n' && slice.charAt(start - 1) != '\r') start--;
        if (Character.isLowSurrogate(slice.charAt(start))) start++;
        int end = at;
        while (end < slice.length() && end - start < 160 && slice.charAt(end) != '\r' && slice.charAt(end) != '\n') end++;
        if (Character.isHighSurrogate(slice.charAt(end - 1))) end--;
        String line = slice.substring(start, end);
        String excerpt = line.strip();
        return new Extract(start + line.indexOf(excerpt), excerpt);
    }

    private static int priority(String token) {
        return ADVERSE.contains(token) ? 3 : token.equals("UNKNOWN") || token.equals("NOT_RUN") ? 2 : 1;
    }

    // Full-source scanner intentionally independent of the chunk regex. A cut can split ERROR in two.
    private static boolean word(char ch) {
        return ch == '_' || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9';
    }

    private static List<Signal> signals(String source, int budget) {
        var result = new ArrayList<Signal>();
        for (int i = 0; i < source.length();) {
            if (!word(source.charAt(i))) {
                i++;
                continue;
            }
            int start = i++;
            while (i < source.length() && word(source.charAt(i))) i++;
            if (i - start > 7) continue;
            String token = source.substring(start, i).toUpperCase(Locale.ROOT);
            if (ADVERSE.contains(token) || OTHER.contains(token)) {
                if (result.size() >= budget) throw new IllegalArgumentException("Signal budget");
                result.add(new Signal(start, token));
            }
        }
        return List.copyOf(result);
    }

    private record Checked(List<Leaf> leaves, List<Signal> signals) {}

    private static Map<String, Checked> verify(Input pass, RecipePlan plan, Work work, Map<String, Extract> extracts) {
        var checked = new HashMap<String, Checked>();
        int total = 0;
        for (var step : plan.steps()) {
            String id = step.id();
            String source = pass.sources().get(id);
            var leaves = new ArrayList<Leaf>();
            int next = 0;
            for (Chunk c : work.chunks().get(id)) {
                String text = source.substring(c.start(), c.end());
                Extract e = extracts.get(c.digest());
                if (c.start() != next || text.isEmpty() || !Ledger.digest(text).equals(c.digest())
                        || e == null || e.text().length() > 160 || !text.startsWith(e.text(), e.offset())
                        || e.text().isBlank() != text.isBlank()
                        || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(e.text())) {
                    throw new IllegalStateException("Invalid summary reference");
                }
                leaves.add(new Leaf(c.start(), c.end(), c.line(), c.kind(), c.anchor(), c.digest(),
                        c.start() + e.offset(), e.text()));
                next = c.end();
            }
            if (next != source.length()) throw new IllegalStateException("Incomplete source coverage");
            List<Signal> found = signals(source, 16384 - total);
            total += found.size();
            checked.put(id, new Checked(List.copyOf(leaves), found));
        }
        return Map.copyOf(checked);
    }

    private static List<StepView> reduce(Input pass, RecipePlan plan, Map<String, Checked> checked) {
        var closures = RecipeStepCatalogue.closures(pass.move(), plan);
        var adverse = new HashMap<String, Integer>();
        var result = new ArrayList<StepView>();
        for (var step : plan.steps()) {
            String id = step.id();
            String source = pass.sources().get(id);
            var leaves = checked.get(id).leaves();
            var found = checked.get(id).signals();
            adverse.put(id, (int) found.stream().filter(s -> ADVERSE.contains(s.token())).count());
            var closure = closures.get(id);
            int count = closure.stream().mapToInt(adverse::get).sum();
            int best = 0, offset = 0;
            for (Signal s : found) {
                if (priority(s.token()) > best) {
                    best = priority(s.token());
                    offset = s.offset();
                }
            }
            // A critical word can straddle two chunks. Read the original span for step-level focus.
            String focus = best > 0 ? lineAt(source, offset).text()
                    : leaves.stream().map(Leaf::excerpt).filter(t -> !t.isBlank()).findFirst().orElseThrow();
            result.add(new StepView(id, List.copyOf(step.requires()), pass.pins().get(id), leaves,
                    found, closure, count, focus));
        }
        return List.copyOf(result);
    }

    private static String digest(Object value) throws IOException {
        return Ledger.digest(Ledger.JSON.writeValueAsBytes(value));
    }

    private Report join(Input pass, Receipt previous, List<StepView> views, RecipeIndex.Query query,
                        RecipePlan plan, int computed) throws IOException {
        var seen = new TreeSet<String>();
        var current = new TreeSet<String>();
        var fingerprints = new TreeMap<String, String>();
        var changed = new ArrayList<String>();
        var affected = new ArrayList<String>();
        int count = 0;
        for (int n = 0; n < views.size(); n++) {
            var view = views.get(n);
            String key = digest(List.of(plan.steps().get(n), view.digest()));
            fingerprints.put(view.id(), key);
            if (previous == null || !key.equals(previous.steps().get(view.id()))) changed.add(view.id());
            if (view.closure().stream().anyMatch(changed::contains)) affected.add(view.id());
            view.signals().forEach(s -> current.add(s.token()));
            count += view.chunks().size();
        }
        var removed = new TreeSet<String>();
        if (previous != null) {
            seen.addAll(previous.observed());
            removed.addAll(previous.steps().keySet());
            removed.removeAll(fingerprints.keySet());
        }
        seen.addAll(current);
        List<Match> matches = search(views, query, plan);
        String reviews = digest(Ledger.ids(root.resolve("reviews").resolve(pass.move())));
        State state = memory.state(pass.move());
        String projection = digest(views);
        boolean repeated = previous != null && previous.move().equals(pass.move())
                && previous.projection().equals(projection) && previous.reviews().equals(reviews)
                && previous.chunkChars() == chunkChars;
        String id = repeated ? pass.previous() : Ledger.append(knowledge,
                new Receipt(FORMAT, pass.move(), pass.previous(), reviews, chunkChars, fingerprints, projection, seen));
        return new Report(pass.move(), state, id, pass.previous(), views, Collections.unmodifiableSet(current),
                Collections.unmodifiableSet(seen), List.copyOf(changed), List.copyOf(affected),
                List.copyOf(removed), computed, count - computed, matches);
    }

    private static List<Match> search(List<StepView> views, RecipeIndex.Query query, RecipePlan plan) {
        var index = new RecipeIndex.Appender();
        var rows = new HashMap<String, Leaf>();
        var owners = new HashMap<String, String>();
        var inherited = new TreeSet<>(plan.tags());
        inherited.removeIf(tag -> RecipeIndex.tagKey(tag).startsWith("boundary."));
        for (var view : views) {
            int next = 0;
            for (var leaf : view.chunks()) {
                String id = view.id() + ":" + leaf.start();
                var tags = new TreeSet<>(inherited);
                var terms = new TreeSet<String>();
                while (next < view.signals().size() && view.signals().get(next).offset() < leaf.end()) {
                    terms.add(view.signals().get(next++).token());
                }
                tags.add("boundary." + leaf.kind());
                String text = leaf.anchor() + " " + leaf.excerpt() + " " + String.join(" ", terms);
                index.append(new RecipeIndex.Document(id, text, tags), false);
                rows.put(id, leaf);
                owners.put(id, view.id());
            }
        }
        return index.search(query, ignored -> 0).stream().map(hit ->
                new Match(owners.get(hit.id()), rows.get(hit.id()).start(), hit.score(), hit.matchedTags())).toList();
    }
}
