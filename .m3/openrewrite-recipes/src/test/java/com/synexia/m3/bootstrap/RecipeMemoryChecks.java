// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static com.synexia.m3.bootstrap.RecipeMemoryFixture.*;

public final class RecipeMemoryChecks {
    private static int checks;
    private static String hash(String s) { return sha256(s.getBytes(StandardCharsets.UTF_8)); }
    private static Key key(String name) { return new Key(name, hash("implementation:"+name), hash("options"), hash("java21")); }
    private static Entry entry(Key key, String scope, String before, String after, Status status, List<String> parents, String... tags) {
        return new Entry(key, scope, hash(before), hash(after), hash("evidence:"+after+status), status, parents, Set.of(tags));
    }
    private static void check(boolean pass) {
        checks++;
        if (!pass) throw new AssertionError("check " + checks);
    }
    @FunctionalInterface interface Attempt { void run() throws Exception; }
    private static void refuses(Class<? extends Throwable> type, Attempt action) throws Exception {
        checks++;
        try { action.run(); } catch (Throwable error) {
            if (type.isInstance(error)) return;
            throw new AssertionError("unexpected " + error, error);
        }
        throw new AssertionError("expected " + type);
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("reload")) {
            RecipeMemoryFixture memory = RecipeMemoryFixture.load(Path.of(args[1]), args[2]);
            var hit = memory.search("renam", "example/java", Set.of("method"), 5).getFirst();
            var entry = hit.entry();
            check(entry.key().equals(key("org.example.ChangeMethodName")));
            check(memory.reviewPlan(hit.id(), entry.key(), entry.scope(), hash("before"),
                    (id,e) -> e.evidence().equals(hash("evidence:afterQUALIFIED"))).equals(List.of(entry)));
            System.out.println("fresh-JVM recall checks="+checks+" snapshot="+args[2]);
            return;
        }
        Path dir = Path.of(args[0]);
        Files.createDirectories(dir);
        RecipeMemoryFixture m = new RecipeMemoryFixture();
        Key leafKey = key("org.example.ChangeMethodName");
        Entry leaf = entry(leafKey, "example/java", "before", "after", Status.QUALIFIED, List.of(), "java", "rename", "method");
        String l = m.append(leaf);
        check(l.equals(m.append(leaf)));
        Entry other = entry(key("org.example.ChangeClassName"), "example/java", "x", "y", Status.QUALIFIED, List.of(), "java", "rename", "class");
        String o = m.append(other);
        Entry top = entry(key("org.example.MigrateApi"), "example/java", "source", "target", Status.QUALIFIED, List.of(l, o, l), "java", "migration");
        String t = m.append(top);
        check(m.reviewPlan(t, top.key(), top.scope(), top.preimage(), (id, e) -> true).equals(List.of(leaf, other, top)));
        check(top.parents().equals(List.of(l, o, l)));
        check(m.search("method rename", "example/java", Set.of("java"), 5).getFirst().id().equals(l));
        check(m.search("renam", "example/java", Set.of("method"), 5).getFirst().id().equals(l));
        check(m.search("method", "example/java", Set.of("class", "unknown"), 5).isEmpty());
        check(m.search("nonexistent", "example/java", Set.of(), 5).isEmpty());
        m.append(entry(leafKey, "example/other", "other", "output", Status.QUALIFIED, List.of(), "java", "method"));
        check(m.search("method", "example/other", Set.of("java"), 100).size()==1);
        check(m.search("method", "example/java", Set.of("java"), 100).stream().allMatch(h -> h.entry().scope().equals("example/java")));
        check(m.search("", "example/java", Set.of("java"), 2).size() == 2);
        refuses(IllegalArgumentException.class, () -> m.append(entry(key("missing"), "example", "a", "b", Status.QUALIFIED, List.of(hash("missing")))));
        refuses(IllegalArgumentException.class, () -> m.reviewPlan(t, top.key(), top.scope(), hash("drift"), (id,e)->true));
        refuses(IllegalArgumentException.class, () -> m.reviewPlan(t, leafKey, top.scope(), top.preimage(), (id,e)->true));
        refuses(IllegalStateException.class, () -> m.reviewPlan(t, top.key(), top.scope(), top.preimage(), (id,e)->!id.equals(o)));
        Entry proposal = entry(key("org.example.Generated"), "example/java", "a", "b", Status.PROPOSED, List.of(), "generated");
        String p = m.append(proposal);
        refuses(IllegalStateException.class, () -> m.reviewPlan(p, proposal.key(), proposal.scope(), proposal.preimage(), (id,e)->true));
        Entry failed = entry(key("org.example.Failed"), "example/java", "a", "c", Status.FAILED, List.of(), "generated");
        String f = m.append(failed);
        refuses(IllegalStateException.class, () -> m.reviewPlan(f, failed.key(), failed.scope(), failed.preimage(), (id,e)->true));
        Path snapshot = dir.resolve("snapshot.tsv");
        String seal = m.save(snapshot);
        refuses(FileAlreadyExistsException.class, () -> m.save(snapshot));
        RecipeMemoryFixture restored = RecipeMemoryFixture.load(snapshot, seal);
        check(restored.search("rename", "example/java", Set.of("java"), 100).equals(m.search("rename", "example/java", Set.of("java"), 100)));
        check(restored.reviewPlan(t, top.key(), top.scope(), top.preimage(), (id,e)->true).equals(List.of(leaf, other, top)));
        check(restored.save(dir.resolve("replay.tsv")).equals(seal));
        check(Arrays.equals(Files.readAllBytes(snapshot), Files.readAllBytes(dir.resolve("replay.tsv"))));
        refuses(IllegalArgumentException.class, () -> RecipeMemoryFixture.load(snapshot, hash("wrong")));
        String data = Files.readString(snapshot);
        Path malformed = Files.writeString(dir.resolve("malformed.tsv"), data.replaceFirst("recipe-memory-v1", "recipe-memory-v2"));
        refuses(IllegalArgumentException.class, () -> RecipeMemoryFixture.load(malformed, sha256(Files.readAllBytes(malformed))));
        Path duplicate = Files.writeString(dir.resolve("duplicate.tsv"), data + data.lines().skip(1).findFirst().orElseThrow() + "\n");
        refuses(IllegalArgumentException.class, () -> RecipeMemoryFixture.load(duplicate, sha256(Files.readAllBytes(duplicate))));
        Path truncated = Files.writeString(dir.resolve("truncated.tsv"), data.substring(0,data.length()-1));
        refuses(IllegalArgumentException.class, () -> RecipeMemoryFixture.load(truncated, sha256(Files.readAllBytes(truncated))));
        m.append(entry(leafKey, leaf.scope(), "before", "after", Status.REVOKED, List.of(l), "java"));
        refuses(IllegalStateException.class, () -> m.reviewPlan(t, top.key(), top.scope(), top.preimage(), (id,e)->true));
        String revoked = m.save(dir.resolve("revoked.tsv"));
        RecipeMemoryFixture reloaded = RecipeMemoryFixture.load(dir.resolve("revoked.tsv"), revoked);
        refuses(IllegalStateException.class, () -> reloaded.reviewPlan(t, top.key(), top.scope(), top.preimage(), (id,e)->true));
        // Differential: same semantic corpus in different independent insertion orders.
        Random random = new Random(81);
        List<Entry> items = new ArrayList<>();
        for (int i=0; i<250; i++) items.add(entry(key("org.example.Method"+i), "example/java", "pre"+i, "post"+i,
                  Status.QUALIFIED, List.of(), i%2==0 ? "rename" : "inspect", "java"));
        RecipeMemoryFixture a = new RecipeMemoryFixture(), b = new RecipeMemoryFixture();
        items.forEach(a::append);
        Collections.shuffle(items, random);
        items.forEach(b::append);
        for (String q : List.of("method", "metod", "rename", "renam", "inspect", "java", "")) {
            check(a.search(q, "example/java", Set.of("java"), 1000).equals(b.search(q, "example/java", Set.of("java"), 1000)));
        }
        check(a.search("rename", "example/java", Set.of("rename"), 1000).size()==125);
        refuses(IllegalArgumentException.class, () -> m.search("x", "example/java", Set.of(), 0));
        refuses(IllegalArgumentException.class, () -> entry(key("illegal"), "scope\tbad", "a", "b", Status.PROPOSED, List.of()));
        System.out.println("recipe-memory checks="+checks+" fixtureSnapshot="+seal);
    }
}
