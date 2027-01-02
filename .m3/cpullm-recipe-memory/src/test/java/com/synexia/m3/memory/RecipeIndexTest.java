// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.RecipeIndex.Document;
import com.synexia.m3.memory.RecipeIndex.Hit;
import com.synexia.m3.memory.RecipeIndex.Query;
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
    void searchableAcronymsKeepTheOriginalTokenAndExplainTagOverlaps() {
        var variants = new RecipeIndex(List.of(
                new Document("a", "URLParser", Set.of("XMLReader")),
                new Document("b", "unrelated", Set.of("ＵＲＬParser"))));
        List<Hit> expected = List.of(new Hit("a", 1000, Set.of()),
                new Hit("b", 1000, Set.of("urlparser")));
        assertEquals(expected, variants.search("url", Set.of(), 2));
        assertEquals(expected, variants.search("parser", Set.of(), 2));
        assertEquals(expected, variants.search("urlparser", Set.of(), 2));
        assertEquals(expected, variants.search("URLParser", Set.of(), 2));
        assertEquals(List.of(new Hit("a", 1000, Set.of("xmlreader"))),
                variants.search("xml reader", Set.of(), 2));
        assertTrue(variants.search("", Set.of("url"), 2).isEmpty());
    }

    @Test
    void excludedSiblingCannotSupplyEvidenceForAFilterOnlyTag() {
        var leaves = new RecipeIndex.Appender();
        leaves.append(new Document("a", "migration", Set.of("Java", "boundary.heading")), false);
        var query = new Query("migration java", Set.of(), Set.of(), Set.of("boundary.java"), 1);
        var expected = List.of(new Hit("a", 500, Set.of()));
        assertEquals(expected, leaves.search(query, id -> 0));

        leaves.append(new Document("b", "java", Set.of("Java", "boundary.java")), false);
        assertEquals(expected, leaves.search(query, id -> 0));
    }

    @Test
    void explicitFiltersAndScoredTagsStillExplainTheirOwnHits() {
        var leaves = new RecipeIndex.Appender();
        leaves.append(new Document("a", "java", Set.of("Java", "boundary.heading")), false);
        leaves.append(new Document("b", "migration", Set.of("Java")));
        var text = new Query("java", Set.of(), Set.of(), Set.of(), 2);
        assertEquals(List.of(new Hit("a", 1000, Set.of()), new Hit("b", 1000, Set.of("java"))),
                leaves.search(text, id -> 0));
        var filtered = new Query("java", Set.of("JAVA"), Set.of("boundary.heading"), Set.of(), 2);
        assertEquals(List.of(new Hit("a", 1000, Set.of("java", "boundary.heading"))),
                leaves.search(filtered, id -> 0));
    }

    @Test
    void normalizedSpacesAllowTagOnlyQueriesButNeverUnfilteredEnumeration() {
        String spaces = "\u00a0\u2007\u202f";
        assertEquals(index.search("", Set.of("java"), 2), index.search(spaces, Set.of("java"), 2));
        var query = new Query(spaces, Set.of(), Set.of("java"), Set.of("migration"), 2);
        assertEquals(List.of(new Hit("b", 1000, Set.of("java"))), index.search(query));
        assertTrue(index.search(spaces, Set.of(), 2).isEmpty());
        assertTrue(index.search(spaces + "!", Set.of("java"), 2).isEmpty());
    }

    @Test
    void tagOnlyUnionExplainsEachMatchAndHonorsWholeTagVetoes() {
        Set<String> any = Set.of("Scope:Method", " migration ", "scope:class", "absent");
        var a = new Hit("a", 1000, Set.of("scope:method", "migration"));
        var b = new Hit("b", 1000, Set.of("scope:class"));
        assertEquals(List.of(a, b), index.search(new Query(" ", Set.of(), any, Set.of(), 100)));
        assertEquals(List.of(b), index.search(new Query("", Set.of(), any, Set.of("ＭＩＧＲＡＴＩＯＮ"), 1)));
        assertTrue(index.search(new Query("", Set.of("java"), Set.of("method"), Set.of(), 1)).isEmpty());
        assertTrue(index.search(new Query("", Set.of("java"), any, Set.of("JAVA"), 1)).isEmpty());
    }

    @Test
    void combinedTagGroupsFilterBeforeTopKWithoutChangingTextScores() {
        var query = new Query("chagne", Set.of("ＪＡＶＡ"), Set.of("scope:class", "migration"),
                Set.of("scope:method"), 1);
        int score = index.search("chagne", Set.of(), 2).getLast().score();
        assertTrue(score > 0 && score < 1000);
        assertEquals(List.of(new Hit("b", score, Set.of("java", "scope:class"))), index.search(query));
        assertEquals(List.of(new Hit("b", score, Set.of())),
                index.search(new Query("chagne", Set.of(), Set.of(), Set.of("migration"), 1)));
        assertTrue(index.search(new Query("change", Set.of("migration"), Set.of("scope:class"),
                Set.of(), 1)).isEmpty());
    }

    @Test
    void noPositiveSignalGivesNoHitsAndEligibilityComesBeforeTheLimit() {
        assertTrue(index.search(new Query("", Set.of(), Set.of(), Set.of("migration"), 1)).isEmpty());
        assertTrue(index.search(new Query("...", Set.of(), Set.of("java"), Set.of(), 1)).isEmpty());
        var query = new Query("change", Set.of(), Set.of("java"), Set.of(), 1);
        assertEquals(List.of(new Hit("b", 1000, Set.of("java"))), index.search(query, "b"::equals));
        assertEquals(index.search("change", Set.of("java"), 1, "b"::equals), index.search(query, "b"::equals));
    }

    @Test
    void boundedQueriesFreezeNormalizedFiltersAndLeaveLegacyLimitsAlone() {
        var tags = new HashSet<>(Set.of("java", " ＪＡＶＡ "));
        var query = new Query("", tags, tags, Set.of(" OTHER "), 100);
        tags.clear();
        assertEquals(Set.of("java"), query.all());
        assertEquals(Set.of("java"), query.any());
        assertEquals(Set.of("other"), query.exclude());
        assertThrows(UnsupportedOperationException.class, query.any()::clear);
        assertEquals(index.search("", Set.of("java"), Integer.MAX_VALUE), index.search(query));
        assertThrows(IllegalArgumentException.class, () -> new Query("", tags, tags, tags, 0));
        assertThrows(IllegalArgumentException.class, () -> new Query("", tags, tags, tags, 101));
        assertThrows(IllegalArgumentException.class, () -> new Query("", tags, tags, Set.of("\u00a0"), 1));
    }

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
