// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeIndex.Document;
import com.synexia.m3.memory.RecipeIndex.Hit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RecipeIndexTest {
    private static final Document CHANGE = new Document(
            "a", "ChangeMethodName", Set.of("Java", "scope:method", "migration"));
    private static final Document OTHER = new Document(
            "b", "change method name", Set.of("java", "scope:class"));
    private final RecipeIndex index = new RecipeIndex(List.of(OTHER, CHANGE));

    @Test
    void intersectsWholeTagsBeforeRankingAndKeepsTheMatchingTags() {
        List<Hit> result = index.search("migrtaion methdo", Set.of(" JAVA ", "scope:method"), 1);
        assertEquals(1, result.size());
        Hit hit = result.getFirst();
        assertEquals("a", hit.id());
        assertTrue(hit.score() > 500 && hit.score() < 1000);
        assertEquals(Set.of("java", "scope:method", "migration"), hit.matchedTags());
        assertTrue(index.search("migration", Set.of("java", "scope:class"), 1).isEmpty());
        assertTrue(index.search("migration", Set.of("jvaa"), 1).isEmpty());
        assertTrue(index.search("migration", Set.of("method"), 1).isEmpty());
    }

    @Test
    void ignoresRepeatedSignalsAndBreaksTiesByIdRegardlessOfInputOrder() {
        List<Hit> expected = List.of(new Hit("a", 1000, Set.of("scope:method")),
                new Hit("b", 1000, Set.of()));
        assertEquals(expected, index.search("change method", Set.of(), 10));
        assertEquals(expected, new RecipeIndex(List.of(CHANGE, OTHER))
                .search("ChangeMethod method CHANGE", Set.of(), 2));
        assertEquals(expected.subList(0, 1), index.search("method", Set.of(), 1));
        assertEquals(500, index.search("method unmatched", Set.of(), 1).getFirst().score());
    }

    @Test
    void exactTermBeatsATypoAndMetadataDoesNotBecomeEvidence() {
        RecipeIndex variants = new RecipeIndex(List.of(
                new Document("a", "renmae", Set.of()),
                new Document("z", "rename", Set.of()),
                new Document("f".repeat(64), "unrelated", Set.of())));
        assertEquals("z", variants.search("rename", Set.of(), 1).getFirst().id());
        assertEquals(2, variants.search("rename", Set.of(), 3).size());
        assertTrue(variants.search("f".repeat(63), Set.of(), 3).isEmpty());
    }

    @Test
    void tagOnlySearchSupportsUnicodeAndAvoidsAccidentalFullScans() {
        assertEquals(List.of(new Hit("b", 1000, Set.of("java", "scope:class"))),
                index.search("", Set.of("ＪＡＶＡ", "scope:class"), 3));
        assertTrue(index.search(" ", Set.of(), 1).isEmpty());
        assertTrue(index.search("...?", Set.of("java"), 1).isEmpty());
        assertTrue(index.search("change", Set.of(), 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> index.search("x", Set.of(), -1));
        assertThrows(IllegalArgumentException.class, () -> index.search("x", Set.of(" "), 3));
    }

    @Test
    void shortAndOversizedWordsRequireExactMatches() {
        String longToken = "x".repeat(65);
        RecipeIndex shortWords = new RecipeIndex(List.of(
                new Document("x", "m3 " + longToken, Set.of("cpu"))));
        assertTrue(shortWords.search("m4", Set.of(), 1).isEmpty());
        assertTrue(shortWords.search(longToken + "x", Set.of(), 1).isEmpty());
        assertEquals(List.of(new Hit("x", 1000, Set.of("cpu"))),
                shortWords.search("M3 cpu " + longToken, Set.of(), 1));
    }

    @Test
    void boundedSelectionAgreesWithFullRankingAcrossDifferentMatchStrengths() {
        var corpus = new ArrayList<Document>();
        for (int i = 0; i < 100; i++) {
            String text = switch (i % 3) {
                case 0 -> "rename";
                case 1 -> "renmae method";
                default -> "rename method";
            };
            corpus.add(new Document("r" + i, text, Set.of("java", "v" + (i % 2))));
        }
        var catalogue = new RecipeIndex(corpus.reversed());
        var tags = Set.of("java", "v1");
        var all = catalogue.search("rename method", tags, Integer.MAX_VALUE);
        assertEquals(50, all.size());
        assertEquals(1000, all.getFirst().score());
        assertEquals(500, all.getLast().score());
        assertEquals(all.subList(0, 22), catalogue.search("rename method", tags, 22));
    }

    @Test
    void snapshotAndResultsCannotBeChangedByCallers() {
        var tags = new HashSet<>(Set.of("tag"));
        var documents = new ArrayList<>(List.of(new Document("x", "example", tags)));
        var snapshot = new RecipeIndex(documents);
        tags.clear();
        documents.clear();
        List<Hit> hits = snapshot.search("example", Set.of("tag"), 1);
        assertEquals(List.of(new Hit("x", 1000, Set.of("tag"))), hits);
        assertThrows(UnsupportedOperationException.class, hits::clear);
        assertThrows(UnsupportedOperationException.class, hits.getFirst().matchedTags()::clear);
        assertThrows(IllegalArgumentException.class, () -> new RecipeIndex(List.of(CHANGE, CHANGE)));
    }
}
