// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Gate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.TaskMemory.Action.*;
import static org.junit.jupiter.api.Assertions.*;

final class RecallFirstTest {
    private static final String TASK = Ledger.digest("queue-v1");
    private static final String OTHER = Ledger.digest("only-type");
    private static final String CONTEXT = "demo/java21/v1";
    @TempDir Path root;

    private static String source(String name) throws IOException {
        return Files.readString(Path.of("examples", name + ".txt"));
    }

    private static RecipePlan.Metadata meta(String parent) {
        return new RecipePlan.Metadata("Queue", Set.of("java", "collections", "migration"),
                "fixture", CONTEXT, parent);
    }

    private static RecipeStepCatalogue.Query query() throws IOException {
        return Ledger.JSON.readValue(Path.of("examples/step-query.json").toFile(), RecipeStepCatalogue.Query.class);
    }

    private void review(String id, Gate result) throws IOException {
        new RecipeMemory(root).review(new RecipeMemory.Review(id, Ledger.digest(id + result),
                PASS, PASS, PASS, PASS, result));
    }

    private String parent() throws IOException {
        String id = new RecipeMemory(root).record(
                Ledger.JSON.readValue(Path.of("examples/proposal.json").toFile(), RecipePlan.class),
                source("before"), source("after"));
        review(id, PASS);
        return id;
    }

    @Test void callsProducerOnlyOnMissEvenAfterRestartAndVeto() throws IOException {
        String before = source("before");
        String input = Ledger.digest(before);
        var calls = new AtomicInteger();
        TaskMemory.EditSupplier producer = hints -> {
            assertTrue(hints.isEmpty());
            assertEquals(1, calls.incrementAndGet());
            assertThrows(IOException.class, () -> new TaskMemory(root).resolve(TASK, CONTEXT, input, ""));
            return source("after");
        };
        var first = new TaskMemory(root).recallOrCapture(TASK, input, meta(""), before, query(), producer);
        assertEquals(CANDIDATE, first.state());
        var retry = new TaskMemory(root);
        assertEquals(first, retry.recallOrCapture(TASK, input, meta(""), before, query(), producer));
        review(first.id(), PASS);
        assertEquals(VERIFIED, retry.recallOrCapture(TASK, input, meta(""), before, query(), producer).state());
        String after = source("after");
        assertEquals(ALREADY_APPLIED, retry.recallOrCapture(TASK, Ledger.digest(after),
                meta(""), after, query(), producer).state());
        String changed = before.replace("Example", "Another");
        assertEquals(ADAPT, retry.recallOrCapture(TASK, Ledger.digest(changed), meta(""), changed,
                query(), producer).state());
        review(first.id(), FAIL);
        assertEquals(BLOCKED, retry.recallOrCapture(TASK, input, meta(""), before, query(), producer).state());
        assertEquals(1, calls.get());
    }

    @Test void otherIntentGetsOnlyRelevantHintsAndAResidueSuppressesRegeneration() throws IOException {
        String verified = parent();
        String before = source("before");
        String input = Ledger.digest(before);
        var first = new TaskMemory(root).recallOrCapture(OTHER, input, meta(""), before, query(), hints -> {
            assertEquals(1, hints.size());
            assertEquals(verified, hints.getFirst().moveId());
            assertEquals("type", hints.getFirst().stepId());
            return before; // No supported change.
        });
        assertEquals(RESIDUE, first.state());
        assertEquals(first, new TaskMemory(root).recallOrCapture(OTHER, input, meta(""), before,
                query(), hints -> fail("Repeated call")));
        assertThrows(IllegalArgumentException.class, () -> new TaskMemory(root).recallOrCapture(
                TASK, input, meta(""), before + " ", query(), hints -> fail("Wrong source")));
    }

    @Test void partialReuseRequiresSeparateGatesAndCannotReplaceAnExistingBinding() throws IOException {
        String parent = parent();
        String before = source("before");
        String input = Ledger.digest(before);
        var tasks = new TaskMemory(root);
        var memory = new RecipeMemory(root);
        var child = tasks.reuseSlice(OTHER, input, meta(parent), before, parent, "type");
        assertEquals(CANDIDATE, child.state());
        assertEquals(2, memory.history(child.id()).size());
        assertEquals(parent, memory.get(child.id()).plan().parent());
        assertEquals(1, memory.get(child.id()).plan().steps().size());
        assertThrows(IllegalStateException.class, () -> memory.replay(child.id(), CONTEXT, before));
        assertThrows(IllegalStateException.class, () ->
                tasks.reuseSlice(OTHER, input, meta(parent), before, parent, "method"));
        assertEquals(child, new TaskMemory(root).reuseSlice(OTHER, input, meta(parent), before, parent, "type"));
        review(child.id(), FAIL);
        assertEquals(BLOCKED, tasks.reuseSlice(OTHER, input, meta(parent), before, parent, "type").state());
        assertEquals(2, Ledger.ids(root.resolve("moves")).size());
    }

    @Test void staleSelectionsAndTamperedBindingsNeverCreateAChild() throws IOException {
        String parent = parent();
        String before = source("before");
        String input = Ledger.digest(before);
        var tasks = new TaskMemory(root);
        assertThrows(IllegalArgumentException.class, () ->
                tasks.reuseSlice(OTHER, input, meta(""), before, parent, "type"));
        assertThrows(IllegalArgumentException.class, () ->
                tasks.reuseSlice(OTHER, input, meta(parent), before, parent, "missing"));
        assertThrows(IllegalArgumentException.class, () ->
                tasks.reuseSlice(OTHER, input, meta(parent), before + " ", parent, "type"));
        review(parent, FAIL);
        assertThrows(IllegalStateException.class, () ->
                tasks.reuseSlice(OTHER, input, meta(parent), before, parent, "type"));
        assertEquals(MISS, tasks.resolve(OTHER, CONTEXT, input, "").state());
        assertEquals(1, Ledger.ids(root.resolve("moves")).size());
    }

    @Test void interruptedSliceRecoversTheFullPrerequisiteSet() throws IOException {
        String parent = parent();
        String before = source("before");
        String input = Ledger.digest(before);
        var interrupted = new TaskMemory(root, stage -> {
            if (stage == Recovery.Stage.PREPARED) throw new IllegalStateException("Interrupted");
        });
        assertThrows(IllegalStateException.class, () ->
                interrupted.reuseSlice(OTHER, input, meta(parent), before, parent, "method"));
        assertEquals(1, Ledger.ids(root.resolve("recovery").resolve(OTHER)).size());
        var recovered = new TaskMemory(root).recallOrCapture(OTHER, input, meta(""), before,
                query(), hints -> fail("Tried to regenerate a prepared result"));
        assertEquals(CANDIDATE, recovered.state());
        assertEquals(source("after"), new RecipeMemory(root).preview(recovered.id(), CONTEXT, before).output());
        assertTrue(Ledger.ids(root.resolve("recovery").resolve(OTHER)).isEmpty());
    }

    @Test void incompatibleSliceIsRecordedAndSuppressesRegeneration() throws IOException {
        String parent = parent();
        String source = "class Unrelated {}";
        String input = Ledger.digest(source);
        var refused = new TaskMemory(root).reuseSlice(OTHER, input, meta(parent), source, parent, "type");
        assertEquals(BLOCKED, refused.state());
        assertEquals("RECIPE_REFUSED", refused.check());
        var ledger = new RecipeMemory(root);
        assertEquals(input, ledger.get(refused.id()).output());
        review(refused.id(), PASS);
        assertEquals(RecipeMemory.State.BLOCKED, ledger.state(refused.id()));
        assertEquals(refused, new TaskMemory(root).recallOrCapture(OTHER, input, meta(""), source,
                query(), hints -> fail("Regenerated a refused slice")));
        assertEquals(refused, new TaskMemory(root).reuseSlice(OTHER, input, meta(parent), source, parent, "type"));
    }

    @Test void vetoDuringRecoveryKeepsHistoryWithoutGrantingReplay() throws IOException {
        String parent = parent();
        String before = source("before");
        String input = Ledger.digest(before);
        var interrupted = new TaskMemory(root, stage -> {
            if (stage == Recovery.Stage.PREPARED) throw new IllegalStateException("Interrupted");
        });
        assertThrows(IllegalStateException.class, () ->
                interrupted.reuseSlice(OTHER, input, meta(parent), before, parent, "type"));
        review(parent, FAIL);
        var recovered = new TaskMemory(root).resolve(OTHER, CONTEXT, input, "");
        assertEquals(CANDIDATE, recovered.state());
        var ledger = new RecipeMemory(root);
        assertEquals(RecipeMemory.State.BLOCKED, ledger.state(parent));
        assertThrows(IllegalStateException.class, () -> ledger.replay(recovered.id(), CONTEXT, before));
        assertTrue(new RecipeStepCatalogue(root).search(query()).isEmpty());
    }
}
