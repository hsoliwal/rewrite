// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import static org.junit.jupiter.api.Assertions.*;

/** Recovery controls using the real content-addressed filesystem ledger. */
final class TaskJournalIntegrityTest {
    private static final String TASK = Ledger.digest("journal integrity fixture");
    private static final String INPUT = Ledger.digest("input");
    private static final String CONTEXT = "fixture/java21";
    @TempDir Path store;

    /** Exact persisted envelope shape; deliberately bypasses the public bind guard. */
    record JournalLink(String task, String id, boolean residue, String previous) {}

    private List<String> journal(Path root, int... predecessors) throws IOException {
        var ids = new ArrayList<String>();
        var step = new RecipePlan.Step("s", RecipePlan.Operation.CHANGE_TYPE,
                "example.Before", "example.After", Set.of());
        for (int i = 0; i < predecessors.length; i++) {
            var plan = new RecipePlan("recovery fixture", Set.of("java"), "attempt-" + i,
                    CONTEXT, "", List.of(step));
            var move = new RecipeMemory.Move("java21-rewrite-8.90.4-v1", plan, INPUT,
                    Ledger.digest("output-" + i), RecipeMemory.Check.RECIPE_REFUSED);
            ids.add(Ledger.append(root.resolve("moves"), move));
        }
        for (int i = 0; i < predecessors.length; i++) {
            int previous = predecessors[i];
            String parent = previous == 0 ? "" : previous <= ids.size()
                    ? ids.get(previous - 1) : Ledger.digest("missing predecessor");
            Ledger.append(root.resolve("tasks").resolve(TASK),
                    new JournalLink(TASK, ids.get(i), false, parent));
        }
        return List.copyOf(ids);
    }

    private static Map<String, String> snapshot(Path root) throws IOException {
        var result = new TreeMap<String, String>();
        if (Files.notExists(root)) return result;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                result.put(root.relativize(path).toString(), Ledger.digest(Files.readString(path)));
            }
        }
        return result;
    }

    /** An otherwise idle lookup adds only the persistent, empty coordination file. */
    private static Map<String, String> expectedAfterLookup(Path root) throws IOException {
        var expected = new TreeMap<>(snapshot(root));
        String lock = Path.of("recovery", TASK, "task.lock").toString();
        assertNull(expected.put(lock, Ledger.digest("")));
        return expected;
    }

    private static TaskMemory.Decision lookup(Path root) throws IOException {
        return new TaskMemory(root).resolve(TASK, CONTEXT, INPUT, "recovery");
    }

    @Test
    void validChainAndEmptyStoreRetainTheirDecisions() throws IOException {
        Path root = store.resolve("valid");
        List<String> ids = journal(root, 0, 1, 2);
        var before = expectedAfterLookup(root);
        var expected = new TaskMemory.Decision(TaskMemory.Action.BLOCKED, ids.getLast(),
                "RECIPE_REFUSED", List.of());
        assertEquals(expected, lookup(root));
        assertEquals(expected, lookup(root));
        assertEquals(before, snapshot(root));
        Path empty = store.resolve("empty");
        var expectedEmpty = expectedAfterLookup(empty);
        assertEquals(TaskMemory.Action.MISS, lookup(empty).state());
        assertEquals(expectedEmpty, snapshot(empty));
        assertFalse(Files.exists(empty.resolve("tasks")));
    }

    @Test
    void firstSubmissionDistinguishesBrokenHistoryFromAnEmptyStore() throws IOException {
        Path broken = store.resolve("first-broken");
        journal(broken, 2, 1, 0);
        var expected = expectedAfterLookup(broken);
        assertThrows(IOException.class, () -> new TaskMemory(broken).submit(TASK, CONTEXT, INPUT,
                writer -> fail("Disconnected cycle reached proposal generation")));
        assertEquals(expected, snapshot(broken));

        Path empty = store.resolve("first-empty");
        var expectedEmpty = expectedAfterLookup(empty);
        var stop = new IOException("Proposal requested");
        assertSame(stop, assertThrows(IOException.class, () -> new TaskMemory(empty).submit(
                TASK, CONTEXT, INPUT, writer -> { throw stop; })));
        assertEquals(expectedEmpty, snapshot(empty));
        assertFalse(Files.exists(empty.resolve("tasks")));
    }

    @Test
    void cyclicOrBrokenPredecessorsRefuseWithoutMutatingHistory() throws IOException {
        int[][] cases = {{1}, {2, 1}, {2, 3, 1, 0}, {9}, {0, 1, 1}};
        for (int i = 0; i < cases.length; i++) {
            Path root = store.resolve("broken-" + i);
            journal(root, cases[i]);
            var before = expectedAfterLookup(root);
            assertThrows(IOException.class, () -> lookup(root));
            assertThrows(IOException.class, () -> lookup(root));
            var tasks = new TaskMemory(root);
            assertThrows(IOException.class, () -> tasks.submit(TASK, CONTEXT, INPUT, writer -> {
                throw new AssertionError("Invalid history reached proposal generation");
            }));
            assertEquals(before, snapshot(root));
        }
    }
}
