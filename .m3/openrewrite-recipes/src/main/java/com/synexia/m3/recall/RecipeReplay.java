// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.tree.ParseError;

/** In-memory check of a pinned single-source plan. Host factories must be pure and validate all options. */
public final class RecipeReplay {
    private static final System.Logger LOG = System.getLogger(RecipeReplay.class.getName());
    // OpenRewrite defaults these three marker-printer hooks to empty output.
    private static final PrintOutputCapture.MarkerPrinter NO_MARKERS =
            new PrintOutputCapture.MarkerPrinter() { };

    @FunctionalInterface
    public interface Factory {
        Recipe create(Map<String, String> options);
    }

    private final Map<String, Factory> registry;

    public RecipeReplay(Map<String, Factory> trusted) {
        registry = Map.copyOf(trusted);
    }

    /** Reparse the postimage to ensure recipe markers cannot conceal a second edit. */
    public String check(RecipePlan plan, String currentContext, String input,
                        Function<String, SourceFile> parser) {
        admit(plan, currentContext, input);
        SourceFile source = parse(parser, input);
        String output = run(bind(plan), source, false);
        requireOutput(plan, output);
        SourceFile reparsed = fresh(parser, output, source);
        run(bind(plan), reparsed, true);
        return output;
    }

    /**
     * Check a plan whose contract requires every occurrence to change source bytes.
     * Diagnostic markers are not source bytes. Keep one ordered source, reparse each edit
     * without diagnostic rendering and test each occurrence again
     * against the final source. Use check for recipes with optional or marker-only steps.
     */
    public String checkEach(RecipePlan plan, String currentContext, String input,
                            Function<String, SourceFile> parser) {
        admit(plan, currentContext, input);
        SourceFile current = parse(parser, input);
        requireSourceText(current, input);
        String text = input;
        for (RecipePlan.Step step : plan.steps()) {
            LOG.log(System.Logger.Level.DEBUG, "required edit id={0} pass=apply", step.id());
            String next = run(bind(step), current, false, true);
            if (text.equals(next)) {
                throw new IllegalStateException("Step did not change printed source: " + step.id());
            }
            current = fresh(parser, next, current);
            requireSourceText(current, next);
            text = next;
        }
        requireOutput(plan, text);
        for (RecipePlan.Step step : plan.steps()) {
            LOG.log(System.Logger.Level.DEBUG, "required edit id={0} pass=verify", step.id());
            run(bind(step), current, true);
        }
        return text;
    }

    private void admit(RecipePlan plan, String currentContext, String input) {
        if (!plan.context().equals(currentContext) || !plan.before().equals(RecipePlan.sha256(input))) {
            throw new IllegalArgumentException("Input or context drift");
        }
        preflight(plan);
    }

    private static void requireOutput(RecipePlan plan, String output) {
        if (!plan.after().equals(RecipePlan.sha256(output))) {
            throw new IllegalStateException("Unexpected output");
        }
    }

    private static SourceFile fresh(Function<String, SourceFile> parser, String output, SourceFile source) {
        Path path = source.getSourcePath();
        SourceFile fresh = parse(parser, output);
        if (fresh == source || !path.equals(fresh.getSourcePath())) {
            throw new IllegalStateException("Reparse must produce a fresh source at the same path");
        }
        return fresh;
    }

    private static SourceFile parse(Function<String, SourceFile> parser, String text) {
        SourceFile file = parser.apply(text);
        if (file instanceof ParseError || file.getSourcePath() == null || !file.printAll().equals(text)) {
            throw new IllegalArgumentException("Expected a lossless source");
        }
        return file;
    }

    /** Index all configured occurrences under the plan digest using the existing snapshot owner. */
    public M3RecipeDiscoveryIndex describe(RecipePlan plan, String revision, String artifact, String contract) {
        var identity = new M3RecipeDiscoveryIndex.Identity(revision, artifact, plan.id(), contract);
        preflight(plan);
        return M3RecipeDiscoveryIndex.capture(identity, bind(plan).getDescriptor());
    }

    private void preflight(RecipePlan plan) {
        for (var step : plan.steps()) {
            if (!registry.containsKey(step.name())) throw new IllegalArgumentException("Unregistered recipe");
        }
    }

    private CompositeRecipe bind(RecipePlan plan) {
        List<Recipe> recipes = new ArrayList<>();
        for (RecipePlan.Step step : plan.steps()) {
            recipes.add(bind(step));
        }
        return new CompositeRecipe(recipes);
    }

    private Recipe bind(RecipePlan.Step step) {
        Recipe recipe = registry.get(step.name()).create(step.options());
        if (!recipe.getName().equals(step.name()) || recipe.validateAll().stream().anyMatch(v -> !v.isValid())) {
            throw new IllegalArgumentException("Recipe binding or options mismatch");
        }
        return recipe;
    }

    private static String sourceText(SourceFile source) {
        return source.printAll(new PrintOutputCapture<>(null, NO_MARKERS));
    }

    private static void requireSourceText(SourceFile source, String expected) {
        if (!sourceText(source).equals(expected)) {
            throw new IllegalArgumentException("Expected lossless source text without diagnostic markers");
        }
    }

    private static String run(Recipe recipe, SourceFile source, boolean verify) {
        return run(recipe, source, verify, false);
    }

    private static String run(Recipe recipe, SourceFile source, boolean verify, boolean sourceOnly) {
        var context = new InMemoryExecutionContext(error -> { throw new IllegalStateException(error); });
        var changes = recipe
                .run(new InMemoryLargeSourceSet(List.of(source)), context, 1)
                .getChangeset().getAllResults();
        if (changes.isEmpty()) return sourceOnly ? sourceText(source) : source.printAll();
        if (verify) throw new IllegalStateException("Plan has no fixed point after one pass");
        if (changes.size() != 1 || changes.getFirst().getBefore() == null) {
            throw new IllegalStateException("Unexpected source set change");
        }
        SourceFile after = changes.getFirst().getAfter();
        if (after == null || !source.getId().equals(after.getId())
                || !source.getSourcePath().equals(after.getSourcePath())) {
            throw new IllegalStateException("Deleted, replaced or moved source");
        }
        return sourceOnly ? sourceText(after) : after.printAll();
    }
}
