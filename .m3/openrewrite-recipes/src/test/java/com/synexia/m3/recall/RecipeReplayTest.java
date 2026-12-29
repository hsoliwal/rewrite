// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.openrewrite.SourceFile;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.JavaParser;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;

import static com.synexia.m3.recall.RecipePlan.sha256;
import static org.junit.jupiter.api.Assertions.*;

class RecipeReplayTest {
    private static final String FIND = FindAndReplace.class.getName();
    private static final String CONTEXT = sha256("fixture-v1");
    private static final String ID = "6f0ff6bcd8ce4674556bea04ae11add541c4f4060ad8b45cc4e28f9b827695bc";
    private static final RecipeReplay.Factory LITERAL = options -> {
        if (!options.keySet().equals(Set.of("find", "replace")) || options.get("find").isEmpty()) {
            throw new IllegalArgumentException("Invalid literal options");
        }
        return new FindAndReplace(options.get("find"), options.get("replace"), false, true, null, null, null);
    };

    private static String fixture() throws IOException {
        try (var stream = RecipeReplayTest.class.getResourceAsStream("/diamond.or1")) {
            assertNotNull(stream);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static SourceFile plain(String text) {
        return PlainText.builder().sourcePath(Path.of("example.txt")).text(text).build();
    }

    private static RecipePlan single(String before, String after, String name, String options) {
        String wire = "OR1\t" + sha256(before) + "\t" + CONTEXT + "\t" + sha256(after) + "\n"
                + "apply\t" + name + "\t\t" + options + "\n";
        return RecipePlan.read(wire, sha256(wire));
    }

    @Test void replaysFourConfiguredOccurrencesWithSharedPrerequisite() throws IOException {
        var plan = RecipePlan.read(fixture(), ID);
        assertEquals(List.of("a", "b", "c", "d"), plan.steps().stream().map(RecipePlan.Step::id).toList());
        assertEquals(List.of("b", "c"), plan.steps().getLast().requires());
        AtomicInteger calls = new AtomicInteger();
        var runner = new RecipeReplay(Map.of(FIND, options -> {
            calls.incrementAndGet();
            return LITERAL.create(options);
        }));
        assertEquals("done", runner.check(plan, CONTEXT, "old", RecipeReplayTest::plain));
        assertEquals(8, calls.get());
        assertFalse(plan.steps().getFirst().toString().contains("red blue"));
    }

    @Test void captureAndReloadRoundTripsThroughTheExistingDiscoveryCatalogue() throws IOException {
        var original = RecipePlan.read(fixture(), ID);
        var plan = RecipePlan.capture(sha256("old"), CONTEXT, sha256("done"), original.steps().reversed());
        assertEquals(fixture(), plan.wire());
        assertEquals(ID, plan.id());
        var runner = new RecipeReplay(Map.of(FIND, LITERAL));
        var index = runner.describe(plan, "1".repeat(40), sha256("artifact"), sha256("contract"));
        var restored = M3RecipeDiscoveryIndex.restore(index.snapshot());
        var hits = new RecipeIndex(restored).search("replcae", Set.of(), Set.of(), Set.of(), 10);
        assertEquals(4, hits.size());
        assertEquals(4L, hits.stream().map(RecipeIndex.Hit::occurrenceKey).distinct().count());
        for (var hit : hits) {
            assertEquals(plan.id(), restored.nodes().get(hit.ordinal()).identity().invocationSha256());
        }
    }

    @Test void changesAnAttributedJavaTypeAndPreservesTheCommentAndStringLiteral() {
        String before = "class A { java.util.List<String> values; /* List */ String s = \"List\"; }";
        String after = "import java.util.Collection;\n\n" + before.replace("java.util.List", "java.util.Collection");
        String name = ChangeType.class.getName();
        var plan = single(before, after, name,
                "from:" + encode("java.util.List") + ",to:" + encode("java.util.Collection"));
        var runner = new RecipeReplay(Map.of(name, options -> {
            if (!options.keySet().equals(Set.of("from", "to"))) throw new IllegalArgumentException();
            return new ChangeType(options.get("from"), options.get("to"), true);
        }));
        assertEquals(after, runner.check(plan, CONTEXT, before,
                text -> JavaParser.fromJavaVersion().build().parse(text).findFirst().orElseThrow()));
    }

    @Test void driftOrUnknownRecipeIsRefusedBeforeFactoryOrParser() throws IOException {
        String wire = fixture();
        assertThrows(IllegalArgumentException.class, () -> RecipePlan.read(wire + "\n", ID));
        var plan = RecipePlan.read(wire, ID);
        var runner = new RecipeReplay(Map.of(FIND, options -> fail("Unexpected activation")));
        assertThrows(IllegalArgumentException.class, () -> runner.check(plan, CONTEXT, "x", s -> fail()));
        assertThrows(IllegalArgumentException.class, () -> runner.check(plan, sha256("v2"), "old", s -> fail()));
        assertThrows(IllegalArgumentException.class, () ->
                new RecipeReplay(Map.of()).check(plan, CONTEXT, "old", s -> fail()));
    }

    @Test void graphOrOptionAmbiguityIsRefusedEvenWithMatchingDigest() throws IOException {
        String wire = fixture();
        for (String invalid : List.of(wire.replace("\tb,c\t", "\tb,e\t"),
                wire.replace("\t\tfind:", "\td\tfind:"), wire.replace("\nb\t", "\na\t"),
                wire.replace("\tb,c\t", "\tb,b\t"), wire.replace("replace:", "find:"),
                wire.replace("b2xk", "b2xk="), wire.replace("b2xk", "_w"),
                wire.replace("OR1", "OR2"), wire.stripTrailing())) {
            assertThrows(IllegalArgumentException.class, () -> RecipePlan.read(invalid, sha256(invalid)));
        }
    }

    @Test void wrongPostimageOrChangeOnFreshSecondPassFails() {
        var runner = new RecipeReplay(Map.of(FIND, LITERAL));
        for (String expected : List.of("aa", "other")) {
            var plan = single("a", expected, FIND, "find:YQ,replace:YWE");
            var error = assertThrows(IllegalStateException.class,
                    () -> runner.check(plan, CONTEXT, "a", RecipeReplayTest::plain));
            assertTrue(error.getMessage().contains(expected.equals("aa") ? "fixed point" : "output"));
        }
    }

    @Test void stringOptionsRoundTripDelimitersAndUnicode() {
        var plan = single("old", "", FIND, "find:" + encode("✓\t,:\n") + ",replace:");
        assertEquals(Map.of("find", "✓\t,:\n", "replace", ""), plan.steps().getFirst().options());
        assertThrows(UnsupportedOperationException.class, () -> plan.steps().getFirst().options().clear());
    }
}
