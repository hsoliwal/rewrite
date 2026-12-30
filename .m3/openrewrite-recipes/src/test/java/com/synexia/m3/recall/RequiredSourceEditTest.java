// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.text.Find;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import static com.synexia.m3.recall.RecipePlan.sha256;
import static org.junit.jupiter.api.Assertions.*;

class RequiredSourceEditTest {
    private static final String CONTEXT = sha256("source-edit-v1");
    private static PlainText parse(String source) {
        return PlainText.builder().sourcePath(Path.of("input.txt")).text(source).build();
    }
    private static Recipe finder() {
        try {
            try {
                return Find.class.getConstructor(String.class, Boolean.class, Boolean.class, Boolean.class,
                        Boolean.class, String.class).newInstance("^old$", true, true, false, false, null);
            } catch (NoSuchMethodException modern) {
                return Find.class.getConstructor(String.class, Boolean.class, Boolean.class, Boolean.class,
                        Boolean.class, String.class, Boolean.class, Integer.class)
                        .newInstance("^old$", true, true, false, false, null, null, null);
            }
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static RecipePlan single(String name, String input, String output) {
        return RecipePlan.capture(sha256(input), CONTEXT, sha256(output), List.of(
                new RecipePlan.Step("only", name, List.of(), Map.of())));
    }
    @Test void markerOnlySearchCannotCountAsSourceEdit() {
        var runner = new RecipeReplay(Map.of(Find.class.getName(), options -> finder()));
        var plan = single(Find.class.getName(), "old", "~~>old");
        assertEquals("~~>old", runner.check(plan, CONTEXT, "old", RequiredSourceEditTest::parse));
        var refusal = assertThrows(IllegalStateException.class,
                () -> runner.checkEach(plan, CONTEXT, "old", RequiredSourceEditTest::parse));
        assertTrue(refusal.getMessage().contains("only"));
    }
    @Test void actualSourceCanLiterallyContainMarkerCharacters() {
        var runner = new RecipeReplay(Map.of(FindAndReplace.class.getName(), options ->
                new FindAndReplace("old", "~~>new", false, true, null, null, null)));
        assertEquals("~~>new", runner.checkEach(single(FindAndReplace.class.getName(), "old", "~~>new"),
                CONTEXT, "old", RequiredSourceEditTest::parse));
    }
    @Test void realEditWithDiagnosticMarkerDoesNotMaterializeAnnotationAsSource() {
        var name = MarkedEdit.class.getName();
        var runner = new RecipeReplay(Map.of(name, options -> new MarkedEdit()));
        var sourcePlan = single(name, "old", "new");
        assertEquals("new", runner.checkEach(sourcePlan, CONTEXT, "old", RequiredSourceEditTest::parse));
        var wrongDigest = single(name, "old", "~~>new");
        assertThrows(IllegalStateException.class,
                () -> runner.checkEach(wrongDigest, CONTEXT, "old", RequiredSourceEditTest::parse));
    }
    @Test void diagnosticRenderingCannotMasqueradeAsParsedInput() {
        var runner = new RecipeReplay(Map.of(FindAndReplace.class.getName(), options ->
                fail("Factory must not execute if parser supplied a rendered marker")));
        var plan = single(FindAndReplace.class.getName(), "~~>old", "new");
        assertThrows(IllegalArgumentException.class, () ->
                runner.checkEach(plan, CONTEXT, "~~>old", ignored -> SearchResult.found(parse("old"))));
    }
    public static final class MarkedEdit extends Recipe {
        @Override public String getDisplayName() { return "Marked write"; }
        @Override public String getDescription() { return "Replace a source atom and attach a search marker."; }
        @Override public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new PlainTextVisitor<ExecutionContext>() {
                @Override public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return text.getText().equals("old") ? SearchResult.found(text.withText("new")) : text;
                }
            };
        }
    }
}
