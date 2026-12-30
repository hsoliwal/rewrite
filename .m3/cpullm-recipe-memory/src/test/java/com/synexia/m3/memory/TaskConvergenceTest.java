// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.TaskMemory.Action.*;
import static org.junit.jupiter.api.Assertions.*;

/** Verify unions of independently recorded histories before making a replay decision. */
final class TaskConvergenceTest {
    private static final String TASK = Ledger.digest("queue-repair");
    private static final String INPUT = Ledger.digest("queue");
    private static final String CONTEXT = "java21";
    @TempDir Path store;

    private static String move(Path root, String origin, String input, String context) throws IOException {
        var step = new RecipePlan.Step("s", RecipePlan.Operation.CHANGE_TYPE,
                "example.Source", "example.Target", Set.of());
        var plan = new RecipePlan("queue " + origin, Set.of("java"), origin, context, "", List.of(step));
        return Ledger.append(root.resolve("moves"), new RecipeMemory.Move("java21-rewrite-8.90.4-v1",
                plan, input, Ledger.digest("output-" + origin), RecipeMemory.Check.MATCH));
    }

    private static void review(Path root, String id, RecipeMemory.Gate gate) throws IOException {
        new RecipeMemory(root).review(new RecipeMemory.Review(id, Ledger.digest("evidence-" + id + gate),
                PASS, PASS, PASS, gate, PASS));
    }

    private static void union(Path from, Path to) throws IOException {
        try (var paths = Files.walk(from)) {
            for (Path file : paths.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                Path target = to.resolve(from.relativize(file));
                Files.createDirectories(target.getParent());
                if (Files.exists(target)) {
                    assertEquals(-1L, Files.mismatch(file, target));
                } else {
                    Files.copy(file, target);
                }
            }
        }
    }

    @Test
    void independentAttemptsForOneBindingCannotBeDecidedByDigestOrder() throws IOException {
        Path a = store.resolve("a");
        Path b = store.resolve("b");
        String first = move(a, "first", INPUT, CONTEXT);
        String second = move(b, "second", INPUT, CONTEXT);
        review(a, first, first.compareTo(second) < 0 ? PASS : FAIL);
        review(b, second, first.compareTo(second) < 0 ? FAIL : PASS);
        new TaskMemory(a).bind(TASK, CONTEXT, INPUT, first, false, "");
        new TaskMemory(b).bind(TASK, CONTEXT, INPUT, second, false, "");
        Path combined = store.resolve("combined");
        union(a, combined);
        union(b, combined);
        var tasks = new TaskMemory(combined);
        assertThrows(IOException.class, () -> tasks.resolve(TASK, CONTEXT, INPUT, "queue"));
        assertThrows(IOException.class, () -> tasks.submit(TASK, CONTEXT, INPUT, unused -> fail("no supplier")));
        assertEquals(2, Ledger.ids(combined.resolve("tasks").resolve(TASK)).size());
    }

    @Test
    void sameAttemptWithContraryReviewsKeepsBothAndVetoesReplay() throws IOException {
        Path combined = store.resolve("combined");
        for (var gate : List.of(PASS, FAIL)) {
            Path root = store.resolve(gate.name());
            String id = move(root, "same", INPUT, CONTEXT);
            review(root, id, gate);
            new TaskMemory(root).bind(TASK, CONTEXT, INPUT, id, false, "");
            union(root, combined);
        }
        var decision = new TaskMemory(combined).resolve(TASK, CONTEXT, INPUT, "queue");
        assertEquals(BLOCKED, decision.state());
        assertEquals(2, new RecipeMemory(combined).history(decision.id()).getFirst().reviews().size());
    }

    @Test
    void importedCorrectionCannotHideAnotherSourceOrContext() throws IOException {
        for (boolean changedInput : List.of(false, true)) {
            Path root = store.resolve(Boolean.toString(changedInput));
            String prior = move(root, "parent", INPUT, CONTEXT);
            review(root, prior, FAIL);
            new TaskMemory(root).bind(TASK, CONTEXT, INPUT, prior, false, "");
            String child = move(root, "child", changedInput ? Ledger.digest("other") : INPUT,
                    changedInput ? CONTEXT : "different");
            Ledger.append(root.resolve("tasks").resolve(TASK),
                    new TaskJournalIntegrityTest.JournalLink(TASK, child, false, prior));
            assertThrows(IOException.class, () -> new TaskMemory(root).resolve(TASK, CONTEXT, INPUT, "queue"));
        }
    }

    @Test
    void independentBindingsRetainBestParentsAndDeterministicFallback() throws IOException {
        var fallback = new ArrayList<String>();
        String best = move(store, "isolatedwitness", INPUT, CONTEXT);
        review(store, best, PASS);
        new TaskMemory(store).bind(TASK, CONTEXT, INPUT, best, false, "");
        for (int i = 0; i < 101; i++) {
            String id = move(store, "item-" + i, i == 0 ? INPUT : Ledger.digest("queue-" + i),
                    i == 0 ? "different" : CONTEXT);
            review(store, id, PASS);
            Ledger.append(store.resolve("tasks").resolve(TASK),
                    new TaskJournalIntegrityTest.JournalLink(TASK, id, false, ""));
            fallback.add(id);
        }
        var choice = new TaskMemory(store).resolve(TASK, CONTEXT, Ledger.digest("new"), "isolatedwitness");
        assertEquals(ADAPT, choice.state());
        assertEquals(best, choice.matches().getFirst().id());
        assertEquals(fallback.stream().sorted().limit(99).toList(),
                choice.matches().stream().skip(1).map(RecipeMemory.Match::id).toList());
    }
}
