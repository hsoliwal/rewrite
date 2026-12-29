// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipeMemory.Move;
import com.synexia.m3.memory.RecipeMemory.Preview;
import com.synexia.m3.memory.RecipeMemory.Review;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.RecipeMemory.State.*;
import static org.junit.jupiter.api.Assertions.*;

final class CandidatePreviewTest {
    private static final String CONTEXT = "fixture/java21/v1";
    private static final String INPUT = "class X { String clean(String s) { return s.trim(); } }";
    private static final String OUTPUT = INPUT.replace("trim", "strip");
    @TempDir Path store;

    private String record(RecipeMemory memory) throws IOException {
        var step = new RecipePlan.Step("method", RecipePlan.Operation.CHANGE_METHOD_NAME,
                "java.lang.String trim()", "strip", Set.of());
        var plan = new RecipePlan("Trim spaces", Set.of("java"), "proposal", CONTEXT, "", List.of(step));
        return memory.record(plan, INPUT, OUTPUT);
    }

    private static Review review(String id, Gate test) {
        return new Review(id, Ledger.digest(id + test), PASS, PASS, PASS, test, PASS);
    }

    @Test
    void restartRecoversPendingBytesWithoutGrantingReplayOrWritingSource() throws IOException {
        String id = record(new RecipeMemory(store));
        var restarted = new RecipeMemory(store);
        assertEquals(CANDIDATE, restarted.review(review(id, NOT_RUN)));
        var source = Files.writeString(store.resolve("X.java"), INPUT);
        var history = restarted.history(id);
        var result = MemoryCli.execute("preview", store.toString(), id, CONTEXT, source.toString());
        assertEquals(new Preview(id, CANDIDATE, OUTPUT), result);
        assertEquals(INPUT, Files.readString(source));
        assertEquals(history, restarted.history(id));
        assertEquals(List.of(id), Ledger.ids(store.resolve("moves")));
        assertThrows(IllegalStateException.class, () -> restarted.replay(id, CONTEXT, INPUT));
        assertThrows(IllegalStateException.class, () -> restarted.adapt(id, "other", INPUT));
        assertThrows(IllegalArgumentException.class, () -> MemoryCli.execute("preview", store.toString(), id));
    }

    @Test
    void previewRequiresAllBindingsAndRefusesFinalDecisions() throws IOException {
        var memory = new RecipeMemory(store);
        String id = record(memory);
        assertThrows(IllegalArgumentException.class, () -> memory.preview(id, "other", INPUT));
        assertThrows(IllegalArgumentException.class, () -> memory.preview(id, CONTEXT, INPUT + " "));
        var move = memory.get(id);
        String drift = Ledger.append(store.resolve("moves"), new Move(move.format(), move.plan(),
                move.input(), Ledger.digest("different"), move.check()));
        assertThrows(IllegalStateException.class, () -> memory.preview(drift, CONTEXT, INPUT));
        assertEquals(VERIFIED, memory.review(review(id, PASS)));
        assertThrows(IllegalStateException.class, () -> memory.preview(id, CONTEXT, INPUT));
        assertEquals(OUTPUT, memory.replay(id, CONTEXT, INPUT).output());
        assertEquals(BLOCKED, memory.review(review(id, FAIL)));
        assertThrows(IllegalStateException.class, () -> memory.preview(id, CONTEXT, INPUT));
        assertThrows(IllegalStateException.class, () -> memory.replay(id, CONTEXT, INPUT));
    }
}
