// SPDX-FileCopyrightText: 2026 Hitesh Soliwal and Contributors to the Synexia Project
// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.JavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.openrewrite.config.RecipeDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class M3RecipeDiscoveryIndexTest {
    private static String hash(char c) { return String.valueOf(c).repeat(64); }
    private static M3RecipeDiscoveryIndex.Identity id(char c) {
        return new M3RecipeDiscoveryIndex.Identity("a".repeat(40), hash('b'), hash(c), hash('d'));
    }
    private static RecipeDescriptor actual() {
        return new M3BootstrapInventoryRecipe().getDescriptor();
    }

    @Test void fuzzyFacetsDiscoverRealRecipeWithoutApplyingIt() {
        var catalogue = M3RecipeDiscoveryIndex.capture(id('c'), actual());
        var exact = catalogue.search("inventory", "com.synexia", Set.of("m3", "read-only"), 10);
        var fuzzy = catalogue.search("inventry", "com.synexia", Set.of("m3", "read-only"), 10);
        assertEquals(1, exact.size());
        assertEquals(1, fuzzy.size());
        assertEquals(exact.getFirst().node(), fuzzy.getFirst().node());
        assertTrue(exact.getFirst().score() > fuzzy.getFirst().score());
        assertFalse(fuzzy.getFirst().executionAuthority());
        assertTrue(catalogue.search("inventry nonexistent", "", Set.of(), 10).isEmpty());
        assertTrue(catalogue.search("inventry", "unrelated", Set.of(), 10).isEmpty());
        assertTrue(catalogue.search("inventry", "", Set.of("missing"), 10).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> catalogue.search("inventory", "", Set.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> catalogue.search(
                "a b c d e f g h i j k l m", "", Set.of(), 10));
    }

    @Test void repeatOccurrencesRemainOrderedAndNeverCollapseByClassName() {
        RecipeDescriptor leaf = actual();
        RecipeDescriptor composite = leaf.withRecipeList(List.of(leaf, leaf));
        var catalogue = M3RecipeDiscoveryIndex.capture(id('c'), composite);
        assertEquals(3, catalogue.nodes().size());
        assertEquals(List.of("0.0", "0.1"), catalogue.nodes().getFirst().children());
        assertEquals(catalogue.nodes().get(1).name(), catalogue.nodes().get(2).name());
        assertNotEquals(catalogue.nodes().get(1).key(), catalogue.nodes().get(2).key());
        assertNotEquals(catalogue.closureRoot(catalogue.nodes().get(1).key()),
                catalogue.closureRoot(catalogue.nodes().get(2).key()));
    }

    @Test void appendRestoreAndReplayAcrossIndependentAdditions() {
        var original = M3RecipeDiscoveryIndex.capture(id('c'), actual());
        var independent = M3RecipeDiscoveryIndex.capture(id('e'), actual());
        var accumulated = M3RecipeDiscoveryIndex.accumulate(List.of(original, independent, original));
        var reversed = M3RecipeDiscoveryIndex.accumulate(List.of(independent, original));
        assertArrayEquals(accumulated.snapshot(), reversed.snapshot());
        assertArrayEquals(original.snapshot(),
                M3RecipeDiscoveryIndex.accumulate(List.of(original, original)).snapshot());
        assertNotEquals(original.root(), accumulated.root());
        var restored = M3RecipeDiscoveryIndex.restore(accumulated.snapshot());
        assertEquals(accumulated.root(), restored.root());
        assertEquals(accumulated.nodes(), restored.nodes());
        String occurrence = original.nodes().getFirst().key();
        assertEquals(original.closureRoot(occurrence), restored.closureRoot(occurrence));
        var key = new M3RecipeDiscoveryIndex.ReplayKey(original.closureRoot(occurrence),
                occurrence, hash('1'), hash('2'), hash('3'));
        var receipt = new M3RecipeDiscoveryIndex.Receipt(key, M3RecipeDiscoveryIndex.Outcome.PASS, hash('4'), hash('5'));
        assertTrue(receipt.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(occurrence), occurrence, hash('1'), hash('2'), hash('3'))));
        assertFalse(receipt.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(occurrence), occurrence, hash('6'), hash('2'), hash('3'))));
        assertFalse(receipt.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(occurrence), occurrence, hash('1'), hash('6'), hash('3'))));
        assertFalse(receipt.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(occurrence), occurrence, hash('1'), hash('2'), hash('6'))));
        assertFalse(receipt.executionAuthority());
        var recoveredReceipt = M3RecipeDiscoveryIndex.Receipt.restore(receipt.snapshot());
        assertEquals(receipt.receiptId(), recoveredReceipt.receiptId());
        assertEquals(receipt, recoveredReceipt);
        var failed = new M3RecipeDiscoveryIndex.Receipt(key, M3RecipeDiscoveryIndex.Outcome.FAIL, hash('4'), hash('5'));
        assertFalse(failed.exactCandidate(key));
        assertNotEquals(failed.receiptId(), receipt.receiptId());
        assertThrows(IllegalArgumentException.class, () -> M3RecipeDiscoveryIndex.Receipt.restore(
                Arrays.copyOf(receipt.snapshot(), receipt.snapshot().length - 1)));
    }

    @Test void receiptOccurrencesMustFitAnOrderedDescriptorTree() {
        M3RecipeDiscoveryBoundaryChecks.replay();
    }

    @Test void tokenlessSearchChecksEveryFacet() {
        M3RecipeDiscoveryBoundaryChecks.facets();
    }

    @Test void conflictCorruptionAndDepthFailClosed() {
        var original = M3RecipeDiscoveryIndex.capture(id('c'), actual());
        var conflict = M3RecipeDiscoveryIndex.capture(id('c'), actual().withRecipeList(List.of(actual())));
        assertThrows(IllegalArgumentException.class,
                () -> M3RecipeDiscoveryIndex.accumulate(List.of(original, conflict)));
        byte[] bytes = original.snapshot();
        assertThrows(IllegalArgumentException.class,
                () -> M3RecipeDiscoveryIndex.restore(Arrays.copyOf(bytes, bytes.length - 1)));
        assertThrows(IllegalArgumentException.class,
                () -> M3RecipeDiscoveryIndex.restore(new byte[]{(byte) 0xc0, (byte) 0xaf}));
        assertThrows(IllegalArgumentException.class,
                () -> M3RecipeDiscoveryIndex.restore("M3_RECIPE_DISCOVERY_1\n0001:a".getBytes(StandardCharsets.UTF_8)));
        RecipeDescriptor chain = actual();
        for (int i = 0; i < 65; i++) chain = actual().withRecipeList(List.of(chain));
        RecipeDescriptor deep = chain;
        assertThrows(IllegalArgumentException.class, () -> M3RecipeDiscoveryIndex.capture(id('c'), deep));
        assertThrows(IllegalArgumentException.class, () -> original.closureRoot("unknown"));
    }

    @Test void actualRecipeExecutionCanBeRecordedAndRecalled(@TempDir Path scratch) throws Exception {
        var recipe = new M3BootstrapInventoryRecipe();
        byte[] artifact;
        try (var in = M3BootstrapInventoryRecipe.class.getResourceAsStream("M3BootstrapInventoryRecipe.class")) {
            assertNotNull(in);
            artifact = in.readAllBytes();
        }
        var identity = new M3RecipeDiscoveryIndex.Identity(
                "294cb4f5168ece0ab46a0483b8301f2fafdc2c5a",
                sha(artifact), shaUtf8(recipe.getName() + ":no-options"),
                shaUtf8("read-only:exact-source-and-zero-diff"));
        var index = M3RecipeDiscoveryIndex.capture(identity, recipe.getDescriptor());
        var occurrence = index.search("inventry", "com.synexia", Set.of("read-only"), 1)
                .getFirst().node();
        String code = "package sample; class Example { int one() { return 1; } }";
        var context = new InMemoryExecutionContext(t -> { throw new IllegalStateException(t); });
        String printed;
        try (var parsed = JavaParser.fromJavaVersion().build().parseInputs(
                List.of(Parser.Input.fromString(Path.of("sample/Example.java"), code)), null, context)) {
            List<SourceFile> sources = parsed.toList();
            assertEquals(1, sources.size());
            assertEquals(code, sources.getFirst().printAll());
            assertTrue(recipe.run(new InMemoryLargeSourceSet(sources), context, 1)
                    .getChangeset().getAllResults().isEmpty());
            assertTrue(recipe.run(new InMemoryLargeSourceSet(sources), context, 1)
                    .getChangeset().getAllResults().isEmpty());
            printed = sources.getFirst().printAll();
        }
        String toolchain = shaUtf8(Runtime.version() + ":" + sha(Files.readAllBytes(
                Path.of(Recipe.class.getProtectionDomain().getCodeSource().getLocation().toURI()))));
        var key = new M3RecipeDiscoveryIndex.ReplayKey(index.closureRoot(occurrence.key()),
                occurrence.key(), shaUtf8(code), toolchain, shaUtf8("fixture:two-zero-diffs:v1"));
        String evidence = "source-parsed=1;first-diff=0;second-diff=0;source-identical="
                + code.equals(printed);
        assertEquals(code, printed);
        var receipt = new M3RecipeDiscoveryIndex.Receipt(key, M3RecipeDiscoveryIndex.Outcome.PASS,
                shaUtf8(printed), shaUtf8(evidence));
        Files.write(scratch.resolve("catalogue.m3"), index.snapshot());
        Files.write(scratch.resolve(receipt.receiptId() + ".m3"), receipt.snapshot());
        Files.writeString(scratch.resolve("evidence.txt"), evidence, StandardCharsets.UTF_8);
        var restored = M3RecipeDiscoveryIndex.restore(Files.readAllBytes(scratch.resolve("catalogue.m3")));
        var remembered = M3RecipeDiscoveryIndex.Receipt.restore(
                Files.readAllBytes(scratch.resolve(receipt.receiptId() + ".m3")));
        assertEquals(remembered.evidenceSha256(), sha(Files.readAllBytes(scratch.resolve("evidence.txt"))));
        var selected = restored.search("inventry", "", Set.of("read-only"), 1).getFirst().node();
        assertTrue(remembered.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(selected.key()), selected.key(), shaUtf8(code), toolchain,
                key.policySha256())));
        assertFalse(remembered.exactCandidate(new M3RecipeDiscoveryIndex.ReplayKey(
                restored.closureRoot(selected.key()), selected.key(), shaUtf8(code + " "), toolchain,
                key.policySha256())));
        assertFalse(remembered.executionAuthority());
    }

    private static String shaUtf8(String text) throws Exception {
        return sha(text.getBytes(StandardCharsets.UTF_8));
    }
    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test void oneEditMatchesIndependentDynamicProgrammingOracle() {
        List<String> words = new ArrayList<>(List.of(""));
        for (int length = 1; length <= 6; length++)
            for (int i = 0; i < 1 << length; i++) {
                StringBuilder s = new StringBuilder();
                for (int j = 0; j < length; j++) s.append((i & 1 << j) == 0 ? 'a' : 'b');
                words.add(s.toString());
            }
        for (String a : words) for (String b : words)
            assertEquals(distance(a, b) == 1, M3RecipeDiscoveryIndex.oneEdit(a, b), a + "/" + b);
    }
    private static int distance(String a, String b) {
        int[][] d = new int[a.length()+1][b.length()+1];
        for (int i = 0; i <= a.length(); i++) d[i][0] = i;
        for (int j = 0; j <= b.length(); j++) d[0][j] = j;
        for (int i = 1; i <= a.length(); i++) for (int j = 1; j <= b.length(); j++)
            d[i][j] = Math.min(Math.min(d[i-1][j]+1, d[i][j-1]+1),
                    d[i-1][j-1]+(a.charAt(i-1)==b.charAt(j-1)?0:1));
        return d[a.length()][b.length()];
    }
}
