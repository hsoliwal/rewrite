// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.tree.ParseError;

/** In-memory check of a pinned single-source plan. Host factories must be pure and validate all options. */
public final class RecipeReplay {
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
        if (!plan.context().equals(currentContext) || !plan.before().equals(RecipePlan.sha256(input))) {
            throw new IllegalArgumentException("Input or context drift");
        }
        preflight(plan);
        SourceFile source = parse(parser, input);
        Path path = source.getSourcePath();
        String output = run(plan, source, false);
        if (!plan.after().equals(RecipePlan.sha256(output))) {
            throw new IllegalStateException("Unexpected output");
        }
        SourceFile fresh = parse(parser, output);
        if (fresh == source || !path.equals(fresh.getSourcePath())) {
            throw new IllegalStateException("Reparse must produce a fresh source at the same path");
        }
        run(plan, fresh, true);
        return output;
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
            Recipe recipe = registry.get(step.name()).create(step.options());
            if (!recipe.getName().equals(step.name()) || recipe.validateAll().stream().anyMatch(v -> !v.isValid())) {
                throw new IllegalArgumentException("Recipe binding or options mismatch");
            }
            recipes.add(recipe);
        }
        return new CompositeRecipe(recipes);
    }

    private String run(RecipePlan plan, SourceFile source, boolean verify) {
        var context = new InMemoryExecutionContext(error -> { throw new IllegalStateException(error); });
        var changes = bind(plan)
                .run(new InMemoryLargeSourceSet(List.of(source)), context, 1)
                .getChangeset().getAllResults();
        if (changes.isEmpty()) return source.printAll();
        if (verify) throw new IllegalStateException("Plan has no fixed point after one pass");
        if (changes.size() != 1 || changes.getFirst().getBefore() == null) {
            throw new IllegalStateException("Unexpected source set change");
        }
        SourceFile after = changes.getFirst().getAfter();
        if (after == null || !source.getId().equals(after.getId())
                || !source.getSourcePath().equals(after.getSourcePath())) {
            throw new IllegalStateException("Deleted, replaced or moved source");
        }
        return after.printAll();
    }
}
