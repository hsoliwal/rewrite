// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import static org.junit.jupiter.api.Assertions.*;
import static com.synexia.m3.bootstrap.RecipeMemoryFixture.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Result;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.ChangeMethodName;
import org.openrewrite.java.JavaParser;

class RecipeMemoryTest {
    @TempDir Path scratch;
    private static final String BEFORE = "package example; public class Probe { public static int alpha() { return 7; } public static int run() { return alpha(); } String literal = \"alpha\"; }";
    private static final String MIDDLE = "package example; public class Probe { public static int beta() { return 7; } public static int run() { return beta(); } String literal = \"alpha\"; }";
    private static final String AFTER = "package example; public class Probe { public static int gamma() { return 7; } public static int run() { return gamma(); } String literal = \"alpha\"; }";

    @Test void portableChecks() throws Exception {
        RecipeMemoryChecks.main(new String[]{scratch.resolve("portable").toString()});
    }

    @Test void actualOpenRewriteOrderedReplayAfterReload() throws Exception {
        RecipeMemoryFixture memory = new RecipeMemoryFixture();
        ChangeMethodName first = recipe("alpha", "beta");
        ChangeMethodName second = recipe("beta", "gamma");
        Key k1 = key(first, "alpha", "beta"), k2 = key(second, "beta", "gamma");
        assertNotEquals(k1, k2);
        Entry proposal = new Entry(k1, "example/Probe.java", hash(BEFORE), hash(MIDDLE),
                hash("synthetic proposal"), Status.PROPOSED, List.of(), Set.of("java", "method", "rename"));
        String p = memory.append(proposal);
        assertThrows(IllegalStateException.class, () -> memory.reviewPlan(p, k1, proposal.scope(), proposal.preimage(), (id,e)->true));

        // The original proposal never becomes proof. Observed results are separate immutable entries.
        assertEquals(MIDDLE, apply(first, BEFORE));
        assertEquals(AFTER, apply(second, MIDDLE));
        assertEquals(AFTER, apply(second, AFTER));
        Entry e1 = receipt(k1, BEFORE, MIDDLE, List.of());
        String id1 = memory.append(e1);
        Entry e2 = receipt(k2, MIDDLE, AFTER, List.of(id1));
        String id2 = memory.append(e2);
        Path snapshot = scratch.resolve("memory.tsv");
        RecipeMemoryFixture loaded = RecipeMemoryFixture.load(snapshot, memory.save(snapshot));

        // Reconstruct with independent actual SDK instances; verify exact source and output receipts.
        Map<Key, ChangeMethodName> admitted = Map.of(k1, recipe("alpha", "beta"), k2, recipe("beta", "gamma"));
        Map<String, String> inputs = Map.of(hash(BEFORE), BEFORE, hash(MIDDLE), MIDDLE);
        List<Entry> plan = loaded.reviewPlan(id2, k2, e2.scope(), hash(MIDDLE), (id, e) -> {
            var r = admitted.get(e.key());
            var source = inputs.get(e.preimage());
            if (r == null || source == null) return false;
            String actual = apply(r, source);
            return hash(actual).equals(e.postimage()) && evidence(e.key(), source, actual).equals(e.evidence());
        });
        assertEquals(List.of(e1,e2), plan);
        String replayed = BEFORE;
        for (Entry e : plan) {
            assertEquals(e.preimage(), hash(replayed));
            replayed = apply(admitted.get(e.key()), replayed);
            assertEquals(e.postimage(), hash(replayed));
        }
        assertEquals(AFTER, replayed);
        assertEquals(AFTER, apply(recipe("alpha","beta"), replayed));
        assertEquals(AFTER, apply(recipe("beta","gamma"), replayed));
        assertThrows(IllegalArgumentException.class, () -> loaded.reviewPlan(id2, k2, e2.scope(), hash(BEFORE), (id,e)->true));
        Path source = Files.writeString(scratch.resolve("Probe.java"), replayed);
        Path classes = Files.createDirectory(scratch.resolve("classes"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "21", "-Xlint:all", "-Werror", "-d", classes.toString(), source.toString()));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{classes.toUri().toURL()}, null)) {
            assertEquals(7, loader.loadClass("example.Probe").getMethod("run").invoke(null));
        }
    }

    private static ChangeMethodName recipe(String from, String to) {
        return new ChangeMethodName("example.Probe " + from + "()", to, false, false);
    }

    private static String apply(ChangeMethodName recipe, String text) {
        var context = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });
        try (var stream = JavaParser.fromJavaVersion().build().parseInputs(
                List.of(Parser.Input.fromString(Path.of("example/Probe.java"), text)), null, context)) {
            var files = stream.toList();
            assertEquals(1, files.size());
            assertEquals(text, files.getFirst().printAll());
            List<Result> changes = recipe.run(new InMemoryLargeSourceSet(files), context, 2).getChangeset().getAllResults();
            if (changes.isEmpty()) return text;
            assertEquals(1, changes.size());
            var result = changes.getFirst();
            assertNotNull(result.getBefore());
            assertNotNull(result.getAfter());
            assertEquals(text, result.getBefore().printAll());
            return result.getAfter().printAll();
        }
    }

    private static Key key(ChangeMethodName recipe, String from, String to) throws Exception {
        Path jar = Path.of(ChangeMethodName.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        // Fixture identity for the exact SDK implementation plus explicit options and runtime version.
        return new Key(recipe.getName(), sha256(Files.readAllBytes(jar)),
                hash("example.Probe "+from+"()\n"+to+"\nfalse\nfalse"),
                hash("OpenRewrite 8.17.1\n"+System.getProperty("java.runtime.version")));
    }
    private static Entry receipt(Key key, String before, String after, List<String> parents) {
        return new Entry(key, "example/Probe.java", hash(before), hash(after),
                evidence(key, before, after), Status.QUALIFIED, parents, Set.of("java","method","rename"));
    }
    private static String evidence(Key key, String before, String after) {
        return hash(key.recipe()+"\n"+key.implementation()+"\n"+key.options()+"\n"+key.runtime()+"\n"+hash(before)+"\n"+hash(after));
    }
    private static String hash(String text) { return sha256(text.getBytes(StandardCharsets.UTF_8)); }
}
