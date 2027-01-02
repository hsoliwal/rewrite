// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipePatterns.Request;
import com.synexia.m3.memory.RecipePatterns.Selection;
import com.synexia.m3.memory.RecipePatterns.Template;
import com.synexia.m3.memory.RecipePlan.Metadata;
import com.synexia.m3.memory.RecipePlan.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.RecipePlan.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

final class RecipePatternsTest {
    @TempDir Path store;

    private static Metadata meta(String origin) {
        return new Metadata("Queue API", Set.of("java", "collections"), origin, "fixture-v1", "");
    }

    private static Step type(String id) {
        return new Step(id, CHANGE_TYPE, "java.util.ArrayList", "java.util.LinkedList", Set.of());
    }

    private static List<Step> pair(String prefix, String method) {
        return List.of(type(prefix + "T"), new Step(prefix + "M", CHANGE_METHOD_NAME,
                "java.util.LinkedList getFirst()", method, Set.of(prefix + "T")));
    }

    private void review(String id, Gate test) throws IOException {
        new RecipeMemory(store).review(new RecipeMemory.Review(id, Ledger.digest("fixture-" + id + test),
                PASS, PASS, PASS, test, PASS));
    }

    // Test-only ledger entries isolate graph logic. The end-to-end test uses actual OpenRewrite.
    private String seed(String origin, String input, List<Step> steps, Gate gate) throws IOException {
        var move = new RecipeMemory.Move("java21-rewrite-8.90.4-v1", meta(origin).bind(steps),
                Ledger.digest(input), Ledger.digest("example"), RecipeMemory.Check.MATCH);
        String id = Ledger.append(store.resolve("moves"), move);
        review(id, gate);
        return id;
    }

    private Template pattern(Selection selection, int size) throws IOException {
        return new RecipePatterns(store).mine(selection).stream()
                .filter(item -> item.steps().size() == size).findFirst().orElseThrow();
    }

    @Test
    void twoRecordedExamplesYieldAnUnreviewedThirdPlan() throws IOException {
        String before = Files.readString(Path.of("examples/before.txt"));
        String after = Files.readString(Path.of("examples/after.txt"));
        var memory = new RecipeMemory(store);
        String first = memory.record(meta("a").bind(pair("x", "peekFirst")), before, after);
        String second = memory.record(meta("b").bind(pair("y", "peek")),
                before.replace("Example", "Second"), after.replace("Example", "Second").replace("peekFirst", "peek"));
        review(first, PASS);
        review(second, PASS);
        var selection = new Selection(List.of(first, second));
        Template pattern = pattern(selection, 2);
        assertEquals(List.of("n1.to"), pattern.parameters());
        assertEquals(List.of("n0"), pattern.steps().getLast().requires());
        assertEquals(Map.of("n1.to", "peekFirst"), pattern.examples().get(first));
        var request = new Request(selection, pattern.id(), meta("new"), Map.of("n1.to", "pollFirst"));
        var decoded = Ledger.JSON.readValue(Ledger.JSON.writeValueAsBytes(request), Request.class);
        var plan = new RecipePatterns(store).instantiate(decoded);
        assertEquals(2, Ledger.ids(store.resolve("moves")).size());
        String input = before.replace("Example", "Third");
        String output = after.replace("Example", "Third").replace("peekFirst", "pollFirst");
        String third = memory.record(plan, input, output);
        assertEquals(RecipeMemory.State.CANDIDATE, memory.state(third));
        assertThrows(IllegalStateException.class, () -> memory.replay(third, plan.context(), input));
    }

    @Test
    void extractsSharedAncestorsWithoutFlatteningSiblingEdges() throws IOException {
        var extended = new ArrayList<>(pair("p", "peek"));
        extended.add(new Step("extra", CHANGE_METHOD_NAME, "java.lang.String trim()", "strip", Set.of()));
        String a = seed("one", "a", extended, PASS);
        String b = seed("two", "b", pair("q", "peekFirst"), PASS);
        String c = seed("three", "c", List.of(type("c"), new Step("f", CHANGE_METHOD_NAME,
                "java.util.LinkedList getFirst()", "peek", Set.of())), PASS);
        var selection = new Selection(List.of(a, b, c, b));
        var mined = new RecipePatterns(store).mine(selection);
        assertEquals(2, mined.size());
        assertEquals(Set.of(a, b), Set.copyOf(pattern(selection, 2).support()));
        assertEquals(3, pattern(selection, 1).support().size());
        assertEquals(mined, new RecipePatterns(store).mine(new Selection(List.of(c, b, a))));
        assertThrows(UnsupportedOperationException.class, () -> pattern(selection, 1).examples().get(a).clear());
    }

    @Test
    void duplicateOriginsInputsAndPendingExamplesCannotManufactureSupport() throws IOException {
        var graph = pair("x", "peek");
        String a = seed("one", "a", graph, PASS);
        String b = seed("one", "b", graph, PASS);
        String c = seed("three", "a", graph, PASS);
        String d = seed("four", "d", graph, NOT_RUN);
        var miner = new RecipePatterns(store);
        assertTrue(miner.mine(new Selection(List.of(a, b, d))).isEmpty());
        assertTrue(miner.mine(new Selection(List.of(a, c, d))).isEmpty());
        var selection = new Selection(List.of(a, b, c, d));
        assertEquals(Set.of(b, c), Set.copyOf(pattern(selection, 2).support()));
        assertEquals(List.of(d), pattern(selection, 2).pending());
        assertTrue(pattern(selection, 2).parameters().isEmpty());
    }

    @Test
    void freshNegativeObservationInvalidatesPatternAndHoldsTheBlockedCombination() throws IOException {
        String a = seed("one", "a", pair("x", "peek"), PASS);
        String b = seed("two", "b", pair("y", "peekFirst"), PASS);
        String bad = seed("failed", "c", pair("z", "peek"), NOT_RUN);
        var selection = new Selection(List.of(a, b, bad));
        var miner = new RecipePatterns(store);
        var initial = pattern(selection, 2);
        review(bad, FAIL);
        assertThrows(IllegalStateException.class, () -> miner.instantiate(
                new Request(selection, initial.id(), meta("stale"), initial.examples().get(b))));
        var current = pattern(selection, 2);
        assertEquals(List.of(bad), current.blocked());
        assertThrows(IllegalStateException.class, () -> miner.instantiate(
                new Request(selection, current.id(), meta("blocked"), current.examples().get(a))));
        assertEquals("peekFirst", miner.instantiate(new Request(selection, current.id(), meta("ok"),
                current.examples().get(b))).steps().getLast().to());
        var ancestor = pattern(selection, 1);
        assertEquals(1, miner.instantiate(new Request(selection, ancestor.id(), meta("slice"), Map.of()))
                .steps().size());
        assertThrows(IllegalArgumentException.class, () -> miner.instantiate(
                new Request(selection, current.id(), meta("missing"), Map.of())));
        assertThrows(IllegalArgumentException.class, () -> miner.instantiate(
                new Request(selection, current.id(), meta("extra"), Map.of("n0.to", "a", "n1.to", "b"))));
        review(a, FAIL);
        assertTrue(miner.mine(selection).isEmpty());
    }

    @Test
    void preservesAllThirtyTwoOccurrencesAndRefusesLargerInputs() throws IOException {
        var steps = new ArrayList<Step>();
        for (int i = 0; i < 32; i++) {
            steps.add(type("step" + i));
        }
        String a = seed("one", "a", steps, PASS);
        String b = seed("two", "b", steps, PASS);
        var selection = new Selection(List.of(a, b));
        var whole = pattern(selection, 32);
        var miner = new RecipePatterns(store);
        var plan = miner.instantiate(new Request(selection, whole.id(), meta("new"), Map.of()));
        assertEquals("n31", plan.steps().getLast().id());
        assertEquals(32, plan.steps().size());
        assertThrows(IllegalArgumentException.class, () -> new Selection(Collections.nCopies(65, a)));
        assertThrows(IllegalArgumentException.class, () -> new Selection(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Selection(List.of("bad")));
        steps.add(type("extra"));
        String large = seed("oversize", "c", steps, PASS);
        assertThrows(IllegalArgumentException.class, () -> miner.mine(new Selection(List.of(a, b, large))));
    }
}
