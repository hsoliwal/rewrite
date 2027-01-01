// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipePlan.Step;
import com.synexia.m3.memory.RecipeSummaries.Batch;
import com.synexia.m3.memory.RecipeSummaries.Input;
import com.synexia.m3.memory.RecipeSummaries.Report;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static org.junit.jupiter.api.Assertions.*;

final class RecipeSummariesTest {
    @TempDir Path root;
    private static final RecipeIndex.Query QUERY = new RecipeIndex.Query(
            "migraiton", Set.of("java"), Set.of("collections"), Set.of("retired"), 4);

    private String fixture() throws IOException {
        var plan = Ledger.JSON.readValue(Path.of("examples/proposal.json").toFile(), RecipePlan.class);
        return new RecipeMemory(root).record(plan, Files.readString(Path.of("examples/before.txt")),
                Files.readString(Path.of("examples/after.txt")));
    }

    private static Input request(String id, String previous, Map<String, String> sources) {
        Map<String, String> pins = new TreeMap<>();
        sources.forEach((key, source) -> pins.put(key, Ledger.digest(source)));
        return new Input(id, previous, sources, pins);
    }

    private static Step node(String id, String... requires) {
        return new Step(id, RecipePlan.Operation.CHANGE_TYPE, "a.A", "b.B", Set.of(requires));
    }

    private String diamond() throws IOException {
        var plan = new RecipePlan("Type", Set.of("java", "collections"), "fixture", "host", "",
                List.of(node("top", "left", "right"), node("right", "shared"),
                        node("left", "shared"), node("shared")));
        return Ledger.append(root.resolve("moves"), new RecipeMemory.Move("java21-rewrite-8.90.4-v1",
                plan, Ledger.digest("old"), Ledger.digest("new"), RecipeMemory.Check.MATCH));
    }

    @Test void repeatUsesSlotsAndKeepsShortContradictionsAcrossPasses() throws Exception {
        String id = fixture();
        var batch = Ledger.JSON.readValue(Path.of("examples/summary-passes.json").toFile(), Batch.class);
        var reports = batch.run(root);
        Report first = reports.get(0), second = reports.get(1), third = reports.get(2);
        assertEquals(id, first.move());
        assertEquals(RecipeMemory.State.CANDIDATE, first.state());
        assertEquals(List.of("type", "method"), first.steps().stream().map(RecipeSummaries.StepView::id).toList());
        assertEquals("ERROR", first.steps().getLast().signals().getFirst().token());
        assertTrue(first.signals().containsAll(Set.of("ERROR", "PASS", "NOT_RUN")));
        assertEquals(first.receipt(), second.previous());
        assertEquals(List.of("method"), second.changed());
        assertTrue(second.reused() > 0);
        assertEquals(Set.of("PASS"), third.signals());
        assertTrue(third.observed().containsAll(first.signals()));
        assertEquals(0, third.computed());
        assertEquals(second.receipt(), third.receipt());
        assertEquals(2, Ledger.ids(root.resolve("knowledge")).size());
        assertEquals("type", third.matches().getFirst().step());
        assertTrue(third.matches().getFirst().score() > 0);
        assertTrue(third.matches().stream().allMatch(hit -> hit.step().equals("type")));
        var resumed = new RecipeSummaries(root, 96, 1, 1).run(
                request(id, third.receipt(), batch.passes().getLast().sources()), QUERY);
        assertEquals(third.receipt(), resumed.receipt());
        assertTrue(resumed.computed() > 0);
        String saved = Files.readString(root.resolve("knowledge").resolve(first.receipt() + ".json"));
        assertFalse(saved.contains("empty queue"));
        assertFalse(saved.contains("ArrayList"));
    }

    @Test void contentSlotsSharePayloadButPreserveOccurrencesAndDAGOrder() throws Exception {
        String id = diamond();
        var input = request(id, "", Map.of("shared", "FAIL", "left", "ok", "right", "ok", "top", "ok"));
        var single = new RecipeSummaries(root, 32, 2, 1).run(input, QUERY);
        var engine = new RecipeSummaries(root, 32, 2, 4);
        var parallel = engine.run(input, QUERY);
        assertEquals(single, parallel);
        assertEquals(2, single.computed());
        assertEquals(4, single.steps().size());
        assertEquals(List.of("shared", "left", "right", "top"), single.steps().getLast().closure());
        assertEquals(1, single.steps().getLast().adverse());
        var changed = engine.run(request(id, parallel.receipt(), Map.of("shared", "PASS",
                "left", "ok", "right", "ok", "top", "ok")), QUERY);
        assertEquals(List.of("shared"), changed.changed());
        assertEquals(List.of("shared", "left", "right", "top"), changed.affected());
        assertEquals(1, changed.computed());
        assertEquals(2, engine.slotCount());
    }

    @Test void splitSignalIsStillVisibleAndFalseWordMatchesStayOut() throws Exception {
        var input = request(diamond(), "", Map.of("shared", "🔍" + " ".repeat(28) + "ERROR",
                "left", "PASSING", "right", "_FAIL", "top", "not_run\r\nWARN"));
        var report = new RecipeSummaries(root, 32, 8, 2).run(input, QUERY);
        assertEquals(Set.of("ERROR", "NOT_RUN", "WARN"), report.signals());
        assertTrue(report.steps().getFirst().focus().contains("ERROR"));
        assertEquals(30, report.steps().getFirst().signals().getFirst().offset());
        assertEquals(2, report.steps().getFirst().chunks().size());
        assertEquals(2, report.steps().getLast().adverse());
    }

    @Test void invalidPinsIncompleteInputsAndForeignChainsNeverPublish() throws Exception {
        String id = diamond();
        var engine = new RecipeSummaries(root, 32, 8, 1);
        var ok = request(id, "", Map.of("shared", "a", "left", "b", "right", "c", "top", "d"));
        assertThrows(IllegalArgumentException.class, () -> engine.run(
                new Input(id, "", ok.sources(), Map.of()), QUERY));
        var changed = new TreeMap<>(ok.sources());
        changed.put("top", "drift");
        assertThrows(IllegalArgumentException.class, () -> engine.run(
                new Input(id, "", changed, ok.pins()), QUERY));
        changed.remove("top");
        assertThrows(IllegalArgumentException.class, () -> engine.run(request(id, "", changed), QUERY));
        assertEquals(0, engine.slotCount());
        assertTrue(Ledger.ids(root.resolve("knowledge")).isEmpty());
        var initial = engine.run(ok, QUERY);
        var other = request(fixture(), initial.receipt(), Map.of("type", "a", "method", "b"));
        assertThrows(IllegalArgumentException.class, () -> engine.run(other, QUERY));
        Files.writeString(root.resolve("knowledge").resolve(initial.receipt() + ".json"), "{}");
        assertThrows(IOException.class, () -> engine.run(request(id, initial.receipt(), ok.sources()), QUERY));
    }

    @Test void badWorkerOrExceptionNeverPoisonsSlotsOrCommitsPartialKnowledge() throws Exception {
        String id = diamond();
        var input = request(id, "", Map.of("shared", "a", "left", "b", "right", "c", "top", "d"));
        var attempts = new AtomicInteger();
        var engine = new RecipeSummaries(root, 32, 2, 2, text -> {
            if (attempts.getAndIncrement() == 0) return new RecipeSummaries.Extract(0, "invented");
            return RecipeSummaries.extract(text);
        });
        assertThrows(IllegalStateException.class, () -> engine.run(input, QUERY));
        assertEquals(0, engine.slotCount());
        assertTrue(Ledger.ids(root.resolve("knowledge")).isEmpty());
        var crashing = new RecipeSummaries(root, 32, 2, 2, text -> { throw new IllegalStateException(); });
        assertThrows(IllegalStateException.class, () -> crashing.run(input, QUERY));
        assertTrue(Ledger.ids(root.resolve("knowledge")).isEmpty());
        var recovered = engine.run(input, QUERY);
        assertEquals(4, recovered.computed());
        assertEquals(2, engine.slotCount());
    }

    @Test void reviewChangesAreObservedEvenOnAllSlotHits() throws Exception {
        String id = diamond();
        var input = request(id, "", Map.of("shared", "PASS", "left", "PASS", "right", "PASS", "top", "PASS"));
        var memory = new RecipeMemory(root);
        memory.review(new RecipeMemory.Review(id, Ledger.digest("first"), PASS, PASS, PASS, PASS, PASS));
        var engine = new RecipeSummaries(root, 32, 8, 2);
        var first = engine.run(input, QUERY);
        memory.review(new RecipeMemory.Review(id, Ledger.digest("hold"), PASS, FAIL, PASS, PASS, PASS));
        var blocked = engine.run(request(id, first.receipt(), input.sources()), QUERY);
        assertEquals(RecipeMemory.State.VERIFIED, first.state());
        assertEquals(RecipeMemory.State.BLOCKED, blocked.state());
        assertNotEquals(first.receipt(), blocked.receipt());
        assertEquals(0, blocked.computed());
        assertEquals(Set.of("PASS"), blocked.signals());
    }

    @Test void sparseUpdatesRequireCompleteCurrentPinsAndRetainEveryStep() throws Exception {
        var b = Ledger.JSON.readValue(Path.of("examples/summary-passes.json").toFile(), Batch.class);
        fixture();
        var full = b.passes().get(1);
        var delta = new Input(full.move(), "last", Map.of("method", full.sources().get("method")), full.pins());
        var repeat = new Input(full.move(), "last", Map.of(), full.pins());
        var sparse = new Batch(96, 32, 2, List.of(b.passes().getFirst(), delta, repeat), QUERY);
        assertEquals(b.run(root), sparse.run(root));
        var missing = new Batch(96, 32, 2, List.of(b.passes().getFirst(), repeat), QUERY);
        assertThrows(IllegalArgumentException.class, () -> missing.run(root));
        assertThrows(IllegalArgumentException.class, () -> new Batch(96, 2, 1, List.of(delta), QUERY).run(root));
        assertEquals(2, Ledger.ids(root.resolve("knowledge")).size());
    }

    @Test void replayBudgetAndMalformedOverridesDoNotPublish() throws Exception {
        String id = diamond();
        var engine = new RecipeSummaries(root, 32, 8, 1);
        for (String value : List.of("\ud800", "# h\n".repeat(4100), "FAIL ".repeat(16385))) {
            var input = request(id, "", Map.of("shared", value, "left", "a", "right", "b", "top", "c"));
            assertThrows(IllegalArgumentException.class, () -> engine.run(input, QUERY));
        }
        assertEquals(0, engine.slotCount());
        assertTrue(Ledger.ids(root.resolve("knowledge")).isEmpty());
    }

    @Test void projectedChildReportsRemovedStepsAndCannotForgeBoundaryFilters() throws Exception {
        String parent = diamond();
        var engine = new RecipeSummaries(root, 32, 5, 2);
        var before = engine.run(request(parent, "", Map.of("shared", "ok", "left", "ok",
                "right", "ok", "top", "ok")), QUERY);
        var plan = new RecipePlan("Subset", Set.of("ＢＯＵＮＤＡＲＹ.diagnostic"), "fixture", "host",
                parent, List.of(node("shared")));
        String child = Ledger.append(root.resolve("moves"), new RecipeMemory.Move("java21-rewrite-8.90.4-v1",
                plan, Ledger.digest("old"), Ledger.digest("new"), RecipeMemory.Check.MATCH));
        var query = new RecipeIndex.Query("", Set.of("boundary.diagnostic"), Set.of(), Set.of(), 2);
        var after = engine.run(request(child, before.receipt(), Map.of("shared", "ok")), query);
        assertTrue(after.matches().isEmpty());
        assertEquals(List.of("left", "right", "top"), after.removed());
        assertTrue(after.changed().isEmpty());
    }

    @Test void signalsSpanningCutsRemainSearchable() throws Exception {
        var query = new RecipeIndex.Query("ERROR", Set.of("java"), Set.of(), Set.of(), 1);
        var input = request(diamond(), "", Map.of("shared", "x".repeat(29) + " ERROR",
                "left", "ok", "right", "ok", "top", "ok"));
        var hit = new RecipeSummaries(root, 32, 8, 2).run(input, query).matches().getFirst();
        assertEquals("shared", hit.step());
        assertEquals(0, hit.start());
        assertEquals(1000, hit.score());
    }
}
