// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Check;
import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipeMemory.Move;
import com.synexia.m3.memory.RecipeMemory.Review;
import com.synexia.m3.memory.RecipePlan.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.RecipeMemory.State.*;
import static com.synexia.m3.memory.RecipePlan.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

final class RecipeMemoryTest {
    private static final String CONTEXT = "demo/java21/v1";
    private static final Set<String> TAGS = Set.of("java", "collections");
    private static final String PROPOSAL = "examples/proposal.json";
    private static final String BEFORE = "examples/before.txt";
    private static final String AFTER = "examples/after.txt";
    @TempDir Path store;

    private static RecipePlan plan() throws IOException {
        return Ledger.JSON.readValue(Path.of(PROPOSAL).toFile(), RecipePlan.class);
    }

    private static String text(String path) throws IOException {
        return Files.readString(Path.of(path));
    }

    private static Review report(String id, Gate test) {
        return new Review(id, Ledger.digest("fixture" + id + test), PASS, PASS, PASS, test, PASS);
    }

    @Test
    void restartSearchReviewReplayAndAdapt() throws IOException {
        var memory = new RecipeMemory(store);
        String source = text(BEFORE);
        String expected = text(AFTER);
        String id = memory.record(plan(), source, expected);
        assertEquals(Check.MATCH, memory.get(id).check());
        assertEquals(CANDIDATE, memory.state(id));
        assertThrows(IllegalStateException.class, () -> memory.replay(id, CONTEXT, source));
        assertThrows(IllegalStateException.class, () -> memory.adapt(id, CONTEXT, source));
        var restarted = new RecipeMemory(store);
        var catalogue = restarted.catalogue();
        var hits = catalogue.search("migraiton", TAGS, 5);
        assertEquals(1, hits.size());
        assertEquals(id, hits.getFirst().id());
        assertTrue(hits.getFirst().score() < 1000);
        assertEquals(CANDIDATE, restarted.review(report(id, NOT_RUN)));
        assertEquals(VERIFIED, restarted.review(report(id, PASS)));
        assertEquals(VERIFIED, catalogue.search("peekFirst", TAGS, 1).getFirst().state());
        assertEquals(expected, restarted.replay(id, CONTEXT, source).output());
        assertThrows(IllegalArgumentException.class, () -> memory.replay(id, CONTEXT, source + " "));
        assertThrows(IllegalArgumentException.class, () -> memory.replay(id, "stale", source));
        var child = restarted.adapt(id, "second", source.replace("Example", "Another"));
        assertEquals(expected.replace("Example", "Another"), child.output());
        assertEquals(id, memory.get(child.id()).plan().parent());
        assertEquals(CANDIDATE, memory.state(child.id()));
        assertEquals(1, catalogue.search("migration", TAGS, 5).size());
        assertEquals(2, memory.catalogue().search("migration", TAGS, 5).size());
        assertEquals(BLOCKED, memory.review(report(id, FAIL)));
        assertEquals(BLOCKED, restarted.review(report(id, PASS)));
        assertEquals(3, Ledger.ids(store.resolve("reviews").resolve(id)).size());
        assertThrows(IllegalStateException.class, () -> restarted.replay(id, CONTEXT, source));
        assertEquals(BLOCKED, catalogue.search("migration", TAGS, 5).getFirst().state());
        assertTrue(catalogue.lookup(CONTEXT, Ledger.digest(source), "migration", TAGS, 5).isEmpty());
    }

    @Test
    void repeatedAdaptationCannotReturnAnAlreadyRejectedChild() throws IOException {
        var memory = new RecipeMemory(store);
        String input = text(BEFORE);
        String id = memory.record(plan(), input, text(AFTER));
        assertEquals(VERIFIED, memory.review(report(id, PASS)));
        String revised = input.replace("Example", "Second");
        var child = memory.adapt(id, "second", revised);
        assertEquals(BLOCKED, memory.review(report(child.id(), FAIL)));
        assertEquals(VERIFIED, memory.state(id));
        assertThrows(IllegalStateException.class, () -> memory.adapt(id, "second", revised));
    }

    @Test
    void mismatchIsRetainedAndCanBeRefinedWithoutErasingTheFailure() throws IOException {
        var memory = new RecipeMemory(store);
        String source = text(BEFORE);
        String bad = memory.record(plan(), source, "wrong");
        assertEquals(Check.OUTPUT_MISMATCH, memory.get(bad).check());
        assertEquals(BLOCKED, memory.review(report(bad, PASS)));
        var fix = new RecipePlan("queue bug", TAGS, "review-2", CONTEXT, bad, plan().steps());
        String good = memory.record(fix, source, text(AFTER));
        assertNotEquals(bad, good);
        assertEquals(bad, memory.get(good).plan().parent());
        assertEquals(CANDIDATE, memory.state(good));
        assertEquals(BLOCKED, memory.state(bad));
        var lineage = memory.history(good);
        assertEquals(List.of(good, bad), lineage.stream().map(RecipeMemory.Revision::id).toList());
        assertEquals(List.of(report(bad, PASS)), lineage.getLast().reviews());
        assertEquals(BLOCKED, lineage.getLast().state());
        assertEquals(lineage, MemoryCli.execute("history", store.toString(), good));
        var missing = new RecipePlan("queue", TAGS, "attempt", CONTEXT, "f".repeat(64), plan().steps());
        assertThrows(IOException.class, () -> memory.record(missing, source, "unknown"));
        assertEquals(2, Ledger.ids(store.resolve("moves")).size());
    }

    @Test
    void refusesNoOpAndReactivatedStepsEvenIfNetOutputLooksStable() throws IOException {
        var memory = new RecipeMemory(store);
        String source = text(AFTER);
        String noOp = memory.record(plan(), source, source);
        assertEquals(Check.RECIPE_REFUSED, memory.get(noOp).check());
        Step one = new Step("one", CHANGE_TYPE, "java.lang.StringBuffer", "java.lang.StringBuilder", Set.of());
        Step two = new Step("two", CHANGE_TYPE, one.to(), one.from(), Set.of("one"));
        var cycle = new RecipePlan("undo", TAGS, "counterexample", CONTEXT, "", List.of(two, one));
        String input = "class Example { StringBuffer text; }";
        String undo = memory.record(cycle, input, input);
        assertEquals(Check.RECIPE_REFUSED, memory.get(undo).check());
        assertEquals(BLOCKED, memory.review(report(undo, PASS)));
    }

    @Test
    void diamondAndRepeatedRecipesAreCanonicalWithoutDroppingOccurrences() throws IOException {
        Step start = node("start");
        Step left = node("left", "start");
        Step right = node("right", "start");
        Step end = node("end", "right", "left");
        var steps = List.of(start, left, right, end);
        assertEquals(steps, graph(steps.reversed()).steps());
        assertArrayEquals(Ledger.JSON.writeValueAsBytes(graph(steps)),
                Ledger.JSON.writeValueAsBytes(graph(steps.reversed())));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(start, start)));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(left)));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(node("a", "b"), node("b", "a"))));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(node("a", "a"))));
        assertThrows(IllegalArgumentException.class, () -> new RecipePlan("x", Set.of("\u00a0"),
                "origin", CONTEXT, "", steps));
    }

    private static Step node(String id, String... edges) {
        return new Step(id, CHANGE_TYPE, "x.A", "x.B", Set.of(edges));
    }

    private static RecipePlan graph(List<Step> steps) {
        return new RecipePlan("diamond", TAGS, "fixture", CONTEXT, "", steps);
    }

    @Test
    void exactBindingsAndNegativeReviewsAreAppliedBeforeTheLimit() throws IOException {
        var memory = new RecipeMemory(store);
        var ids = new ArrayList<String>();
        String input = Ledger.digest("source");
        for (int i = 0; i < 105; i++) {
            var plan = new RecipePlan("migration", TAGS, "fixture-" + i, CONTEXT, "", List.of(node("t")));
            ids.add(Ledger.append(store.resolve("moves"),
                    new Move("java21-rewrite-8.90.4-v1", plan, input, Ledger.digest("after"), Check.MATCH)));
        }
        ids.sort(String::compareTo);
        for (String id : ids.subList(0, 104)) {
            memory.review(report(id, FAIL));
        }
        var catalogue = memory.catalogue();
        assertEquals(BLOCKED, catalogue.search("migration", TAGS, 1).getFirst().state());
        assertEquals(ids.getLast(), catalogue.lookup(CONTEXT, input, "migration", TAGS, 1).getFirst().id());
        assertTrue(catalogue.lookup("other", input, "migration", TAGS, 1).isEmpty());
        assertTrue(catalogue.lookup(CONTEXT, Ledger.digest("different"), "migration", TAGS, 1).isEmpty());
    }

    @Test
    void ledgerChecksReplayBindingCorruptionAndDuplicateWrites() throws IOException {
        var memory = new RecipeMemory(store);
        String id = memory.record(plan(), text(BEFORE), text(AFTER));
        assertEquals(id, Ledger.append(store.resolve("moves"), memory.get(id)));
        assertEquals(1, Ledger.ids(store.resolve("moves")).size());
        assertThrows(IllegalArgumentException.class, () -> memory.get("../bad"));
        Path reviewDir = store.resolve("reviews").resolve(id);
        Ledger.append(reviewDir, report("a".repeat(64), PASS));
        assertThrows(IOException.class, () -> memory.state(id));
        Files.writeString(store.resolve("moves").resolve(id + ".json"), "{}");
        assertThrows(IOException.class, () -> memory.get(id));
        assertThrows(IOException.class, memory::catalogue);
    }

    @Test
    void cliRejectsAmbiguousPlansAndStaleModelResultsBeforeWriting() throws IOException {
        String dir = store.toString();
        String sha = Ledger.digest(text(BEFORE));
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("record-bound",
                dir, "other", sha, PROPOSAL, BEFORE, AFTER));
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("record-bound",
                dir, CONTEXT, "0".repeat(64), PROPOSAL, BEFORE, AFTER));
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("record", dir, PROPOSAL));
        assertThrows(IOException.class, () -> Ledger.JSON.readValue(text(PROPOSAL)
                .replace("CHANGE_TYPE", "LOAD_CLASS"), RecipePlan.class));
        assertThrows(IOException.class, () -> Ledger.JSON.readValue(text(PROPOSAL)
                .replace("\"parent\":", "\"parent\":\"\",\"parent\":"), RecipePlan.class));
        assertFalse(Files.exists(store.resolve("moves")));
    }
}
