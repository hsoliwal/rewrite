// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.IncrementalCatalogue.Update;
import com.synexia.m3.memory.RecipeIndex.Query;
import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipeMemory.Match;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.FAIL;
import static com.synexia.m3.memory.RecipeMemory.Gate.PASS;
import static com.synexia.m3.memory.RecipeMemory.State.BLOCKED;
import static com.synexia.m3.memory.RecipeMemory.State.CANDIDATE;
import static com.synexia.m3.memory.RecipeMemory.State.VERIFIED;
import static org.junit.jupiter.api.Assertions.*;

final class IncrementalCatalogueTest {
    private static final String INPUT = Ledger.digest("queue");
    private static final String CONTEXT = "java21";
    private static final Query TYPO = new Query("migraiton", Set.of("ＪＡＶＡ"), Set.of("api", "type"),
            Set.of("legacy"), 8);
    private static final Query ONE = new Query("migration", Set.of("java"), Set.of(), Set.of(), 1);
    @TempDir Path store;

    // Synthetic moves exercise postings and review ordering only. These fixtures never authorize source edits.
    private String add(int ordinal, String summary, String scope, String input, String tag) throws IOException {
        var step = new RecipePlan.Step("type", RecipePlan.Operation.CHANGE_TYPE,
                "java.util.ArrayList", "java.util.LinkedList", Set.of());
        var plan = new RecipePlan(summary, Set.of(" JAVA ", tag), "task-" + ordinal, scope, "", List.of(step));
        var move = new RecipeMemory.Move("java21-rewrite-8.90.4-v1", plan, input, Ledger.digest("output"),
                RecipeMemory.Check.MATCH);
        return Ledger.append(store.resolve("moves"), move);
    }

    private String standard(int ordinal) throws IOException {
        return add(ordinal, "URLParser migration", CONTEXT, INPUT, "api");
    }

    private void review(String id, Gate test) throws IOException {
        new RecipeMemory(store).review(new RecipeMemory.Review(id, Ledger.digest(id + test),
                PASS, PASS, PASS, test, PASS));
    }

    @Test
    void reverseOrderTiesAndInterleavedDeltasMatchCleanRebuild() throws IOException {
        var index = new IncrementalCatalogue(store);
        var memory = new RecipeMemory(store);
        assertEquals(new Update(0, 0), index.refresh());
        var ids = new ArrayList<String>();
        for (int i = 0; i < 32; i++) {
            ids.add(standard(i));
        }
        ids.sort(Comparator.reverseOrder());
        assertEquals(new Update(32, 32), index.append(ids));
        assertEquals(new Update(0, 32), index.append(ids));
        assertEquals(memory.catalogue().search(TYPO), index.search(TYPO));
        assertEquals(ids.getLast(), index.search(ONE).getFirst().id());

        String a = add(50, "migration", CONTEXT, INPUT, "legacy");
        String b = add(51, "migrations", CONTEXT, INPUT, "type");
        assertEquals(new Update(1, 33), index.append(List.of(a, a, ids.getFirst())));
        assertEquals(new Update(1, 34), index.refresh());
        assertEquals(new Update(0, 34), index.refresh());
        var clean = memory.catalogue();
        for (Query q : List.of(TYPO, ONE,
                new Query("url", Set.of(), Set.of(), Set.of(), 31),
                new Query("\u00a0", Set.of("java"), Set.of("type"), Set.of("legacy"), 15))) {
            assertEquals(clean.search(q), index.search(q));
        }
        assertEquals(List.of(b), index.search(new Query(" ", Set.of("type"), Set.of(), Set.of(), 1))
                .stream().map(Match::id).toList());
    }

    @Test
    void verifiedBeforeTruncationAndFreshContradictionWithoutReindex() throws IOException {
        var index = new IncrementalCatalogue(store);
        for (int i = 0; i < 104; i++) {
            standard(i);
        }
        String reviewed = add(200, "migraiton", CONTEXT, INPUT, "type");
        String wrongContext = add(201, "migration", "old", INPUT, "type");
        String wrongSource = add(202, "migration", CONTEXT, Ledger.digest("other"), "type");
        assertEquals(new Update(107, 107), index.refresh());
        assertEquals(CANDIDATE, index.lookup(CONTEXT, INPUT, ONE).getFirst().state());
        for (String id : List.of(reviewed, wrongContext, wrongSource)) {
            review(id, PASS);
        }
        var hit = index.lookup(CONTEXT, INPUT, ONE).getFirst();
        assertEquals(reviewed, hit.id());
        assertEquals(VERIFIED, hit.state());
        assertTrue(hit.score() < 1000);
        assertEquals(new RecipeMemory(store).catalogue().lookup(CONTEXT, INPUT, "migration", Set.of("java"), 1),
                List.of(hit));
        review(reviewed, FAIL);
        assertEquals(CANDIDATE, index.lookup(CONTEXT, INPUT, ONE).getFirst().state());
        var direct = new Query("migraiton", Set.of("type"), Set.of(), Set.of(), 1);
        assertEquals(BLOCKED, index.search(direct).getFirst().state());
        assertEquals(new Update(0, 107), index.refresh());
        assertThrows(IllegalArgumentException.class, () -> index.lookup("", "bad", ONE));
    }

    @Test
    void deltaFailureCannotPublishPartialUpdatesAndBadEvidenceNeverBecomesAMiss() throws IOException {
        var index = new IncrementalCatalogue(store);
        String id = standard(1);
        String unknown = "a".repeat(64);
        assertThrows(IOException.class, () -> index.append(List.of(id, unknown)));
        assertTrue(index.search(ONE).isEmpty());
        assertEquals(new Update(1, 1), index.refresh());
        Path file = store.resolve("moves").resolve(id + ".json");
        byte[] bytes = Files.readAllBytes(file);
        Files.writeString(file, "corrupt");
        assertThrows(IOException.class, () -> index.lookup(CONTEXT, INPUT, ONE));
        assertThrows(IOException.class, () -> index.search(ONE));
        Files.delete(file);
        assertThrows(IOException.class, index::refresh);
        Files.write(file, bytes);
        assertEquals(id, index.lookup(CONTEXT, INPUT, ONE).getFirst().id());
        Path receipts = Files.createDirectories(store.resolve("reviews").resolve(id));
        Files.writeString(receipts.resolve(unknown + ".json"), "changed");
        assertThrows(IOException.class, () -> index.lookup(CONTEXT, INPUT, ONE));
    }

    @Test
    void sessionAnswersMultipleRequestsWithTheSameIndex() throws IOException {
        String id = standard(1);
        review(id, PASS);
        var lines = List.of(Map.of("op", "append", "ids", List.of(id)), Map.of("op", "refresh"),
                Map.of("op", "search", "query", TYPO),
                Map.of("op", "lookup", "context", CONTEXT, "input", INPUT, "query", ONE));
        var input = new StringBuilder();
        for (var line : lines) {
            input.append(Ledger.JSON.writeValueAsString(line)).append("\r\n");
        }
        String[] responses = session(input.toString().stripTrailing()).split("\n");
        assertEquals(4, responses.length);
        assertEquals(new Update(1, 1), Ledger.JSON.readValue(responses[0], Update.class));
        assertEquals(new Update(0, 1), Ledger.JSON.readValue(responses[1], Update.class));
        assertEquals(id, Ledger.JSON.readTree(responses[2]).get(0).get("id").textValue());
        assertEquals("VERIFIED", Ledger.JSON.readTree(responses[3]).get(0).get("state").textValue());
    }

    @Test
    void invalidSessionsCannotChangeTheStore() {
        for (String bad : List.of("{}", "{\"op\":\"record\"}", "{\"op\":\"refresh\",\"extra\":1}",
                "{\"op\":\"append\",\"ids\":true}", "{\"op\":\"append\",\"ids\":[1]}",
                "{\"op\":\"lookup\",\"context\":1,\"input\":\"\",\"query\":{}}")) {
            assertThrows(IllegalArgumentException.class, () -> session(bad));
        }
        assertThrows(IOException.class, () -> session("{\"op\":\"append\",\"op\":\"refresh\"}"));
        assertThrows(IOException.class, () -> session(" ".repeat(1024 * 1024 + 1)));
        assertFalse(Files.exists(store.resolve("moves")));
    }

    private String session(String requests) throws IOException {
        var output = new ByteArrayOutputStream();
        var input = new ByteArrayInputStream(requests.getBytes(StandardCharsets.UTF_8));
        IncrementalCatalogueCli.run(store, input, output);
        return output.toString(StandardCharsets.UTF_8);
    }
}
