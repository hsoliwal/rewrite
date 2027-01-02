// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeMemory.Gate;
import com.synexia.m3.memory.RecipePlan.Step;
import com.synexia.m3.memory.RecipeStepCatalogue.Query;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.*;
import static com.synexia.m3.memory.RecipePlan.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

final class RecipeStepCatalogueTest {
    @TempDir Path root;

    // A synthetic ledger fixture isolates graph and retrieval semantics from the Java parser.
    private String store(String label, List<Step> steps, Set<String> tags) throws IOException {
        var plan = new RecipePlan("siblingOnlyWord", tags, label, "ctx", "", steps);
        return Ledger.append(root.resolve("moves"), new RecipeMemory.Move("java21-rewrite-8.90.4-v1", plan,
                Ledger.digest("input-" + label), Ledger.digest("after-" + label), RecipeMemory.Check.MATCH));
    }

    private void review(String id, Gate gate) throws IOException {
        new RecipeMemory(root).review(new RecipeMemory.Review(id, Ledger.digest(id + gate),
                PASS, PASS, PASS, PASS, gate));
    }

    private static RecipeIndex.Query terms(String text) {
        return new RecipeIndex.Query(text, Set.of("ＪＡＶＡ"), Set.of("migration", "api"),
                Set.of("retired"), 1);
    }

    private static Query directed(String from, String to) {
        return new Query(terms("migraiton"), Set.of(CHANGE_TYPE), from, to, Set.of(), 1);
    }

    @Test void directionAndCurrentReviewAreCheckedBeforeTheCutoff() throws Exception {
        var forward = new Step("x", CHANGE_TYPE, "a.Source", "b.Target", Set.of());
        var backward = new Step("x", CHANGE_TYPE, "b.Target", "a.Source", Set.of());
        var tags = Set.of("java", "migration");
        String correct = store("yes", List.of(forward), tags);
        String wrong = store("wrong", List.of(backward), tags);
        String higher = store("exact", List.of(forward), Set.of("java", "api", "migraiton"));
        String retired = store("retired", List.of(forward), Set.of("java", "api", "migraiton", "retired"));
        var index = new RecipeStepCatalogue(root);
        for (String id : List.of(wrong, retired, correct)) {
            review(id, PASS);
        }
        Query q = directed("a.Source", "b.Target");
        assertEquals(higher, index.discover(q).getFirst().moveId());
        var hit = index.search(q).getFirst();
        assertEquals(correct, hit.moveId());
        assertTrue(hit.score() > 0 && hit.score() < 1000);
        assertEquals(Set.of("java", "migration"), hit.matchedTags());
        assertEquals(wrong, index.search(directed("b.Target", "a.Source")).getFirst().moveId());
        assertTrue(index.search(directed("a.source", "b.Target")).isEmpty());
        review(higher, PASS);
        assertEquals(higher, index.search(q).getFirst().moveId());
        review(higher, FAIL);
        assertEquals(correct, index.search(q).getFirst().moveId());
        review(correct, FAIL);
        assertTrue(index.search(q).isEmpty());
        assertEquals(RecipeMemory.State.BLOCKED, index.discover(q).getFirst().state());
    }

    @Test void directedDiamondRetainsAncestorsOnceAndOmitsUnrelatedSiblings() throws Exception {
        var steps = List.of(new Step("sink", CHANGE_METHOD_NAME, "p.Queue poll()", "take", Set.of("l", "r")),
                new Step("r", CHANGE_METHOD_NAME, "p.Queue a()", "b", Set.of("root")),
                new Step("sibling", CHANGE_TYPE, "p.Satellite", "p.Other", Set.of("root")),
                new Step("l", CHANGE_TYPE, "p.Left", "p.Right", Set.of("root")),
                new Step("root", CHANGE_TYPE, "p.Old", "p.Queue", Set.of()));
        String id = store("fork", steps, Set.of("java", "api"));
        review(id, PASS);
        var index = new RecipeStepCatalogue(root);
        var q = new Query(terms("poll"), Set.of(CHANGE_METHOD_NAME), "", "take",
                Set.of(CHANGE_TYPE, CHANGE_METHOD_NAME), 4);
        var selected = index.search(q).getFirst();
        assertEquals("sink", selected.stepId());
        assertEquals(List.of("root", "l", "r", "sink"), selected.steps().stream().map(Step::id).toList());
        assertEquals(Set.of("l", "r"), selected.steps().getLast().requires());
        assertThrows(UnsupportedOperationException.class, () -> selected.steps().clear());
        assertTrue(index.search(new Query(q.terms(), q.operations(), "", "take", q.prerequisites(), 3)).isEmpty());
        for (String unrelated : List.of("Satellite", "siblingOnlyWord")) {
            assertTrue(index.search(new Query(terms(unrelated), q.operations(), "", "take",
                    Set.of(), 4)).isEmpty());
        }
        assertTrue(index.search(new Query(terms("Queue"), Set.of(CHANGE_TYPE), "", "p.Queue",
                Set.of(CHANGE_TYPE), 4)).isEmpty());
    }

    @Test void allMaskWordsAndRepeatedConfigurationsSurviveRestart() throws Exception {
        List<Step> steps = new ArrayList<>();
        for (int i = 0; i < 256; i++) {
            steps.add(new Step("s" + i, CHANGE_TYPE, "a.From", "a.To",
                    i == 0 ? Set.of() : Set.of("s" + (i - 1))));
        }
        Collections.reverse(steps);
        String id = store("deep", steps, Set.of("java", "migration"));
        review(id, PASS);
        var original = new RecipeMemory(root).get(id).plan();
        assertEquals(original.steps(), RecipeStepCatalogue.select(id, original, "s255"));
        assertThrows(IllegalArgumentException.class, () -> RecipeStepCatalogue.select(id, original, "unknown"));
        var q = new Query(new RecipeIndex.Query("", Set.of(), Set.of(), Set.of(), 10),
                Set.of(CHANGE_TYPE), "", "a.To", Set.of(), 3);
        var index = new RecipeStepCatalogue(root);
        var results = index.search(q);
        assertEquals(List.of("s0", "s1", "s2"), results.stream().map(RecipeStepCatalogue.Hit::stepId).toList());
        assertEquals(results, new RecipeStepCatalogue(root).search(q));
        assertEquals(0, results.getFirst().score());
        assertThrows(IllegalArgumentException.class, () -> new Query(q.terms(), Set.of(), "", "", Set.of(), 257));
        Files.writeString(root.resolve("moves/" + id + ".json"), "{}");
        assertThrows(IOException.class, () -> index.search(q));
    }
}
