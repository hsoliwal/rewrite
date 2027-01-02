// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class EditCaptureTest {
    private static final String META = "examples/metadata.json";
    private static final String BEFORE = "examples/before.txt";
    private static final String AFTER = "examples/after.txt";
    private static final String QUERY = "examples/query.json";
    private static final String CONTEXT = "demo/java21/v1";
    private static final String QUEUE_ID = "555230fda67b43072ace6817a0be386c6b87b92f28ac68c97a54422c900bb885";
    @TempDir Path store;

    private EditCapture.Result infer(String input, String output) throws IOException {
        var meta = Ledger.JSON.readValue(Path.of(META).toFile(), RecipePlan.Metadata.class);
        return new EditCapture(store).capture(meta, input, output);
    }

    @Test
    void capturesExactlyTheExplicitGraphAndResumesFromDisk() throws IOException {
        String original = Files.readString(Path.of(BEFORE));
        var response = MemoryCli.execute("capture-bound", store.toString(), CONTEXT, Ledger.digest(original),
                META, BEFORE, AFTER);
        assertEquals(new EditCapture.Result(QUEUE_ID, "CANDIDATE", "MATCH"), response);
        var memory = new RecipeMemory(store);
        var move = memory.get(QUEUE_ID);
        var explicit = Ledger.JSON.readValue(Path.of("examples/proposal.json").toFile(), RecipePlan.class);
        assertEquals(explicit, move.plan());
        assertEquals(Set.of("type"), move.plan().steps().getLast().requires());
        assertEquals(List.of(QUEUE_ID), Ledger.ids(store.resolve("moves")));
        var result = (List<?>) MemoryCli.execute("query", store.toString(), QUERY);
        assertEquals(QUEUE_ID, assertInstanceOf(RecipeMemory.Match.class, result.getFirst()).id());
        assertThrows(IllegalStateException.class, () -> memory.replay(QUEUE_ID, CONTEXT, original));
    }

    @Test
    void repeatedCallsShareAnOverloadSpecificStep() throws IOException {
        String input = """
                class Sample {
                    // indexOf("q") stays here
                    int find(String value) {
                        return value.indexOf("q") + value.indexOf("x") + value.indexOf(7);
                    }
                }
                """;
        String output = input.replace("value.indexOf(\"", "value.lastIndexOf(\"");
        var result = infer(input, output);
        assertEquals("MATCH", result.check());
        var steps = new RecipeMemory(store).get(result.id()).plan().steps();
        assertEquals(1, steps.size());
        assertEquals("java.lang.String indexOf(java.lang.String)", steps.getFirst().from());
        assertEquals("lastIndexOf", steps.getFirst().to());
    }

    @Test
    void typeOnlyChangeIsReplayChecked() throws IOException {
        String before = "import java.util.ArrayList;\n\nclass A { ArrayList<String> data; }";
        var result = infer(before, before.replace("ArrayList", "LinkedList"));
        assertEquals("MATCH", result.check());
        assertEquals(RecipePlan.Operation.CHANGE_TYPE,
                new RecipeMemory(store).get(result.id()).plan().steps().getFirst().recipe());
    }

    @Test
    void keepsImportDriftAndRefinesItWithoutMovingTheOriginalProof() throws IOException {
        String before = "class A { java.util.ArrayList<String> data; }";
        var mismatch = infer(before, before.replace("ArrayList", "LinkedList"));
        assertEquals("BLOCKED", mismatch.state());
        assertEquals("OUTPUT_MISMATCH", mismatch.check());
        var meta = new RecipePlan.Metadata("use imported name", Set.of("java"), "revision-2",
                CONTEXT, mismatch.id());
        String exact = "import java.util.LinkedList;\n\nclass A { LinkedList<String> data; }";
        var child = new EditCapture(store).capture(meta, before, exact);
        assertEquals("CANDIDATE", child.state());
        var history = new RecipeMemory(store).history(child.id());
        assertEquals(List.of(child.id(), mismatch.id()), history.stream().map(RecipeMemory.Revision::id).toList());
        assertEquals(RecipeMemory.State.BLOCKED, history.getLast().state());
    }

    @Test
    void nestedCallsPreserveEveryDistinctOperation() throws IOException {
        String before = "class A { String f(String s) { return s.trim().toLowerCase(); } }";
        String after = before.replace("trim", "strip").replace("toLowerCase", "toUpperCase");
        var result = infer(before, after);
        assertEquals("MATCH", result.check());
        var steps = new RecipeMemory(store).get(result.id()).plan().steps();
        assertEquals(2, steps.size());
        assertEquals(Set.of("strip", "toUpperCase"),
                Set.of(steps.getFirst().to(), steps.getLast().to()));
    }

    @Test
    void partialRenameCannotAuthorizeAGlobalTransformation() throws IOException {
        String before = "class A { String a(String s) { return s.trim() + s.trim(); } }";
        var result = infer(before, before.replace("s.trim() +", "s.strip() +"));
        assertEquals("BLOCKED", result.state());
        assertEquals("OUTPUT_MISMATCH", result.check());
        assertThrows(IllegalStateException.class, () -> new RecipeMemory(store).replay(result.id(), CONTEXT, before));
    }

    @Test
    void contradictoryTargetsAndMissingOwnersArePreserved() throws IOException {
        String before = "class A { String a(String s) { return s.trim() + s.trim(); } }";
        String after = before.replace("s.trim() + s.trim()", "s.strip() + s.stripLeading()");
        assertEquals("CONFLICT", infer(before, after).check());
        String missing = "class A { void f(Missing m) { m.first(); } }";
        assertEquals("MISSING_ATTRIBUTION", infer(missing, missing.replace("first", "second")).check());
        assertEquals("NO_CHANGE", infer(before, before).check());
        assertEquals(3, Ledger.ids(store.resolve("residues")).size());
    }

    @Test
    void commentsAndStringLiteralsNeverBecomeCodeChanges() throws IOException {
        String input = "class X { String text = \"secret.trim()\"; /* example.trim() */ }";
        var found = infer(input, input.replace("trim", "strip"));
        assertEquals("RESIDUE", found.state());
        assertEquals("UNSUPPORTED_EDIT", found.check());
        assertEquals(found, infer(input, input.replace("trim", "strip")));
        var lookup = (List<?>) MemoryCli.execute("residues", store.toString(), QUERY);
        assertEquals(1, lookup.size());
        var residue = MemoryCli.execute("residue", store.toString(), found.id());
        assertFalse(Ledger.JSON.writeValueAsString(residue).contains("secret"));
        assertTrue(new RecipeMemory(store).catalogue().search("migration", Set.of(), 1).isEmpty());
        assertThrows(IOException.class, () -> new RecipeMemory(store).get(found.id()));
    }

    @Test
    void unresolvedSyntaxAndOversizedPlansNeverEnterTheMoveIndex() throws IOException {
        assertEquals("INVALID_SOURCE", infer("class Broken {", "class Broken {}").check());
        var declarations = new StringBuilder("class Many {");
        var calls = new StringBuilder("void all() {");
        for (int i = 0; i < 33; i++) {
            declarations.append("void a").append(i).append("(){} void b").append(i).append("(){} ");
            calls.append("this.a").append(i).append("();");
        }
        String input = declarations.toString() + calls + "}}";
        assertEquals("LIMIT", infer(input, input.replace("this.a", "this.b")).check());
        assertTrue(Ledger.ids(store.resolve("moves")).isEmpty());
    }

    @Test
    void mandatoryBindingsAndStrictMetadataAreCheckedBeforeCapture() throws IOException {
        var root = store.toString();
        var input = Ledger.digest(Files.readString(Path.of(BEFORE)));
        assertThrows(IllegalArgumentException.class,
                () -> MemoryCli.execute("capture-bound", root, "stale", input, META, BEFORE, AFTER));
        assertThrows(IllegalArgumentException.class,
                () -> MemoryCli.execute("capture-bound", root, CONTEXT, "a".repeat(64), META, BEFORE, AFTER));
        assertThrows(IllegalArgumentException.class,
                () -> MemoryCli.execute("capture-bound", root, "", "", META, BEFORE, AFTER));
        assertThrows(IOException.class,
                () -> MemoryCli.execute("capture", root, "examples/proposal.json", BEFORE, AFTER));
        assertFalse(Files.exists(store.resolve("moves")));
        assertFalse(Files.exists(store.resolve("residues")));
    }
}
