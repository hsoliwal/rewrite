// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.config.RecipeDescriptor;

import static org.junit.jupiter.api.Assertions.*;

class RecipeIndexTest {
    private static final Set<String> NONE = Set.of();

    private static RecipeDescriptor recipe(String name, Set<String> tags, String value) {
        var option = new OptionDescriptor("target", "String", "Target", "Destination.",
                null, null, true, value);
        return new RecipeDescriptor("demo." + name, "Edit a declaration", "Updates call sites.",
                tags, null, List.of(option), List.of(), List.of(), List.of(), List.of(), List.of(),
                URI.create("classpath:/recipes.yml"));
    }

    private static RecipeIndex catalogue(List<RecipeDescriptor> descriptors) {
        var snapshots = new java.util.ArrayList<M3RecipeDiscoveryIndex>();
        for (var d : descriptors) {
            var id = new M3RecipeDiscoveryIndex.Identity("1".repeat(40), "2".repeat(64),
                    RecipePlan.sha256("fixture-" + snapshots.size()), "3".repeat(64));
            snapshots.add(M3RecipeDiscoveryIndex.capture(id, d));
        }
        return new RecipeIndex(M3RecipeDiscoveryIndex.accumulate(snapshots));
    }

    private static List<RecipeIndex.Hit> find(RecipeIndex index, String query) {
        return index.search(query, NONE, NONE, NONE, 10);
    }

    @Test void eachTermMustMatchAndTyposCostPoints() {
        var index = catalogue(List.of(recipe("RenameMethod", Set.of("migration"), "x"),
                recipe("RenamePackage", NONE, "y")));
        for (String query : List.of("renmae method", "renme method", "renaame method", "reneme method")) {
            var hits = find(index, query);
            assertEquals(1, hits.size());
            assertEquals("demo.RenameMethod", hits.getFirst().name());
            assertTrue(hits.getFirst().scoreMilli() < 1000);
        }
        assertEquals(1000, find(index, "demo.RenameMethod").getFirst().scoreMilli());
        assertEquals(1, find(index, "migration sites").size());
        assertTrue(find(index, "rename socket").isEmpty());
        assertTrue(find(index, "???").isEmpty());
        assertTrue(find(index, "").isEmpty());
    }

    @Test void sharedDeletionKeyAloneDoesNotProveASingleEdit() {
        var index = catalogue(List.of(recipe("Abcde", Set.of("java21", "xml"), "x")));
        assertTrue(find(index, "bcdea").isEmpty());
        assertTrue(find(index, "java22").isEmpty());
        assertTrue(find(index, "xsl").isEmpty());
    }

    @Test void exactFacetsApplyBeforeTheLimitAndCanBrowseWithoutText() {
        var index = catalogue(List.of(
                recipe("ARename", Set.of("java", "stable", "cleanup", "experimental"), "x"),
                recipe("BRename", Set.of("java", "stable"), "y"),
                recipe("CRename", Set.of("java", "cleanup"), "z"),
                recipe("DRename", Set.of("Java", "stable", "migration"), "w")));
        for (String query : List.of("rename", "")) {
            var hits = index.search(query, Set.of(" JAVA ", "stable"),
                    Set.of("cleanup", "migration"), Set.of("experimental"), 1);
            assertEquals(List.of("demo.DRename"), hits.stream().map(RecipeIndex.Hit::name).toList());
        }
        assertTrue(index.search("rename", Set.of("javb"), NONE, NONE, 1).isEmpty());
        assertTrue(index.search("rename", NONE, NONE, NONE, 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> index.search("rename", NONE, NONE, NONE, -1));
    }

    @Test void preserveOptionOnlyVariantsWithoutIndexingTheirValues() {
        var a = recipe("Rename", Set.of("java"), "unpublishedValueOne");
        var b = recipe("Rename", Set.of("java"), "unpublishedValueTwo");
        var index = catalogue(List.of(a, b));
        assertEquals(2L, find(index, "rename").stream().map(RecipeIndex.Hit::occurrenceKey).distinct().count());
        assertTrue(find(index, "unpublished").isEmpty());
    }

    @Test void freezeInputAndResolveTiesByNameBeforeOrdinal() {
        var mutable = new HashSet<>(Set.of("Java"));
        var index = catalogue(List.of(recipe("RenameType", mutable, "x"),
                recipe("RenameMethod", mutable, "y")));
        mutable.clear();
        var hits = index.search("rename", Set.of("java"), NONE, NONE, 5);
        assertEquals(List.of("demo.RenameMethod", "demo.RenameType"),
                hits.stream().map(RecipeIndex.Hit::name).toList());
        assertEquals(hits, find(index, "rename"));
        assertThrows(UnsupportedOperationException.class, () -> hits.getFirst().tags().clear());
        assertThrows(UnsupportedOperationException.class, hits::clear);
    }
}
