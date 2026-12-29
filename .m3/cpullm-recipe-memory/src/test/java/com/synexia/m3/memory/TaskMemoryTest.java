// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipeMemory.Review;
import com.synexia.m3.memory.TaskMemory.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.TaskMemory.Action.*;
import static org.junit.jupiter.api.Assertions.*;

final class TaskMemoryTest {
    private static final String TASK = Ledger.digest("empty queue repair");
    private static final String CONTEXT = "demo/java21/v1";
    private static final String BEFORE = "examples/before.txt";
    private static final String AFTER = "examples/after.txt";
    private static final String META = "examples/metadata.json";
    private static final String PLAN = "examples/proposal.json";
    private static final String UNRELATED = "zzzzzzzz";
    @TempDir Path store;

    private static String digest(String path) throws IOException {
        return Ledger.digest(Files.readString(Path.of(path)));
    }

    private Decision lookup(String context, String input) throws IOException {
        return assertInstanceOf(Decision.class, MemoryCli.execute("task-lookup", store.toString(),
                TASK, context, input, UNRELATED));
    }

    private EditCapture.Result submit(String command, String proposal, String output) throws IOException {
        return assertInstanceOf(EditCapture.Result.class, MemoryCli.execute(command, store.toString(),
                TASK, CONTEXT, digest(BEFORE), proposal, BEFORE, output));
    }

    private Object bind(String id, String kind, String previous) throws IOException {
        return MemoryCli.execute("task-bind", store.toString(), TASK, CONTEXT, digest(BEFORE), id, kind, previous);
    }

    private static Review report(String id, Gate test) {
        return new Review(id, Ledger.digest("fixture" + id + test), PASS, PASS, PASS, test, PASS);
    }

    private static RecipePlan revision(String origin, String parent) throws IOException {
        var plan = Ledger.JSON.readValue(Path.of(PLAN).toFile(), RecipePlan.class);
        return new RecipePlan(plan.summary(), plan.tags(), origin, CONTEXT, parent, plan.steps());
    }

    @Test
    void exactTaskFindsAnUnrelatedSummaryAndRecognizesTheAppliedFile() throws IOException {
        String input = digest(BEFORE);
        String output = digest(AFTER);
        assertEquals(new Decision(MISS, "", "", List.of()), lookup(CONTEXT, input));
        String id = submit("task-capture", META, AFTER).id();
        Decision pending = lookup(CONTEXT, input);
        assertEquals(CANDIDATE, pending.state());
        assertEquals(id, pending.id());
        assertEquals(0, pending.matches().getFirst().score());
        assertEquals(id, pending.matches().getFirst().id());
        assertEquals(MISS, lookup(CONTEXT, output).state());
        assertThrows(IllegalStateException.class, () -> submit("task-record", PLAN, AFTER));
        var preview = assertInstanceOf(RecipeMemory.Preview.class,
                MemoryCli.execute("preview", store.toString(), id, CONTEXT, BEFORE));
        assertEquals(output, Ledger.digest(preview.output()));
        assertEquals(pending, lookup(CONTEXT, input));

        var memory = new RecipeMemory(store);
        memory.review(report(id, PASS));
        assertEquals(VERIFIED, lookup(CONTEXT, input).state());
        assertEquals(new Decision(ALREADY_APPLIED, id, "MATCH", List.of()), lookup(CONTEXT, output));
        assertEquals(MISS, new TaskMemory(store).resolve(Ledger.digest("another task"),
                CONTEXT, input, "migration").state());
        assertEquals(ADAPT, lookup("different", output).state());
        memory.review(report(id, FAIL));
        assertEquals(BLOCKED, lookup(CONTEXT, input).state());
        assertEquals(MISS, lookup(CONTEXT, output).state());
    }

    @Test
    void changedSourceOrContextOffersAParentAndRejectedChildHoldsItsOwnSlot() throws IOException {
        String id = submit("task-record", PLAN, AFTER).id();
        var memory = new RecipeMemory(store);
        memory.review(report(id, PASS));
        String changed = Files.readString(Path.of(BEFORE)).replace("Example", "Another");
        String input = Ledger.digest(changed);
        assertEquals(ADAPT, lookup("new", digest(BEFORE)).state());
        Decision proposed = lookup(CONTEXT, input);
        assertEquals(ADAPT, proposed.state());
        assertEquals(id, proposed.matches().getFirst().id());
        var child = memory.adapt(id, CONTEXT, changed);
        var tasks = new TaskMemory(store);
        tasks.bind(TASK, CONTEXT, input, child.id(), false, "");
        assertEquals(CANDIDATE, lookup(CONTEXT, input).state());
        memory.review(report(child.id(), FAIL));
        Decision failed = lookup(CONTEXT, input);
        assertEquals(BLOCKED, failed.state());
        assertEquals(child.id(), failed.id());
        assertTrue(failed.matches().isEmpty());
        assertEquals(VERIFIED, lookup(CONTEXT, digest(BEFORE)).state());
    }

    @Test
    void rejectionRequiresAnExplicitCorrectionWithTheRightParent() throws IOException {
        String rejected = submit("task-record", PLAN, AFTER).id();
        var memory = new RecipeMemory(store);
        memory.review(report(rejected, FAIL));
        memory.review(report(rejected, PASS));
        assertEquals(BLOCKED, lookup(CONTEXT, digest(BEFORE)).state());
        assertThrows(IllegalStateException.class, () -> submit("task-capture", META, AFTER));
        String before = Files.readString(Path.of(BEFORE));
        String after = Files.readString(Path.of(AFTER));
        String unlinked = memory.record(revision("unlinked", ""), before, after);
        assertThrows(IllegalArgumentException.class, () -> bind(unlinked, "MOVE", rejected));
        String correction = memory.record(revision("corrected", rejected), before, after);
        assertThrows(IllegalStateException.class, () -> bind(correction, "MOVE", unlinked));
        assertEquals(Map.of("id", correction), bind(correction, "MOVE", rejected));
        assertEquals(Map.of("id", correction), bind(correction, "MOVE", rejected));
        assertThrows(IllegalStateException.class, () -> bind(correction, "MOVE", unlinked));
        var active = lookup(CONTEXT, digest(BEFORE));
        assertEquals(correction, active.id());
        assertEquals(CANDIDATE, active.state());
        assertEquals(RecipeMemory.State.BLOCKED, memory.history(correction).getLast().state());
        assertThrows(IllegalStateException.class, () -> bind(rejected, "MOVE", correction));
    }

    @Test
    void unresolvedAttemptSurvivesRestartAndItsCorrectionRetainsTheLink() throws IOException {
        String residue = submit("task-capture", META, BEFORE).id();
        var held = new Decision(RESIDUE, residue, "NO_CHANGE", List.of());
        assertEquals(held, lookup(CONTEXT, digest(BEFORE)));
        assertThrows(IllegalStateException.class, () -> submit("task-capture", META, AFTER));
        Path links = store.resolve("tasks").resolve(TASK);
        Path original = links.resolve(Ledger.ids(links).getFirst() + ".json");
        var memory = new RecipeMemory(store);
        String corrected = memory.record(revision(residue, ""), Files.readString(Path.of(BEFORE)),
                Files.readString(Path.of(AFTER)));
        assertThrows(IllegalStateException.class, () -> bind(corrected, "MOVE", ""));
        assertEquals(Map.of("id", corrected), bind(corrected, "MOVE", residue));
        assertEquals(corrected, lookup(CONTEXT, digest(BEFORE)).id());
        assertEquals(EditCapture.Reason.NO_CHANGE, new EditCapture(store).residue(residue).reason());
        memory.review(report(corrected, FAIL));
        assertThrows(IllegalStateException.class, () -> bind(residue, "RESIDUE", corrected));
        Files.move(original, store.resolve("detached-link"));
        assertThrows(IOException.class, () -> lookup(CONTEXT, digest(BEFORE)));
    }

    @Test
    void staleSubmissionOrBrokenBindingCannotCreateAnAttempt() throws IOException {
        String input = digest(BEFORE);
        String wrong = digest(AFTER);
        String root = store.toString();
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("task-capture",
                root, TASK, CONTEXT, wrong, META, BEFORE, AFTER));
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("task-record",
                root, TASK, "other", input, PLAN, BEFORE, AFTER));
        assertFalse(Files.exists(store.resolve("moves")));
        assertThrows(IllegalArgumentException.class, () -> lookup("", input));
        assertThrows(IllegalArgumentException.class, () -> lookup(CONTEXT, "bad"));
        assertThrows(IOException.class, () -> bind(wrong, "MOVE", ""));
        var meta = Ledger.JSON.readValue(Path.of(META).toFile(), RecipePlan.Metadata.class);
        String id = new EditCapture(store).capture(meta, "same", "same").id();
        assertThrows(IllegalArgumentException.class, () -> bind(id, "UNKNOWN", ""));
        assertThrows(IOException.class, () -> bind(id, "MOVE", ""));
        assertThrows(IllegalArgumentException.class, () -> bind(id, "RESIDUE", ""));
        var tasks = new TaskMemory(store);
        assertThrows(IllegalArgumentException.class, () -> tasks.bind(TASK, "other",
                Ledger.digest("same"), id, true, ""));
        assertThrows(IllegalArgumentException.class, () -> tasks.bind(TASK, CONTEXT,
                Ledger.digest("same"), id, true, wrong));
        assertFalse(Files.exists(store.resolve("tasks")));
        assertEquals(MISS, lookup(CONTEXT, input).state());
    }

    @Test
    void aHundredPerfectPendingHitsCannotHideALowerScoringVerifiedMove() throws IOException {
        var memory = new RecipeMemory(store);
        String input = digest(BEFORE);
        String output = digest(AFTER);
        var tags = Set.of("java");
        var steps = revision("sample", "").steps();
        for (int i = 0; i < 100; i++) {
            indexed(new RecipePlan("migration", tags, "pending-" + i, CONTEXT, "", steps), input, output);
        }
        String reviewed = indexed(new RecipePlan("migraiton", tags, "reviewed", CONTEXT, "", steps),
                input, output);
        var catalogue = memory.catalogue();
        memory.review(report(reviewed, PASS));
        assertTrue(catalogue.search("migration", tags, 100).stream().noneMatch(m -> reviewed.equals(m.id())));
        var results = catalogue.lookup(CONTEXT, input, "migration", tags, 100);
        assertEquals(100, results.size());
        assertEquals(reviewed, results.getFirst().id());
        assertTrue(results.getFirst().score() < results.getLast().score());
        assertEquals(RecipeMemory.State.CANDIDATE, results.getLast().state());
        assertEquals(reviewed, catalogue.lookup(CONTEXT, input, "migration", tags, 1).getFirst().id());
        memory.review(report(reviewed, FAIL));
        assertEquals(RecipeMemory.State.CANDIDATE,
                catalogue.lookup(CONTEXT, input, "migration", tags, 1).getFirst().state());
    }

    private String indexed(RecipePlan plan, String input, String output) throws IOException {
        return Ledger.append(store.resolve("moves"), new RecipeMemory.Move(
                "java21-rewrite-8.90.4-v1", plan, input, output, RecipeMemory.Check.MATCH));
    }
}
