// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.ChangeMethodName;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.tree.J;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-invocation OpenRewrite engine. No fixture text, input source or output is cached here. */
final class RewritePass {
    private final JavaParser parser = JavaParser.fromJavaVersion().build();
    private final AtomicBoolean error = new AtomicBoolean();
    private final InMemoryExecutionContext context = new InMemoryExecutionContext(failure -> error.set(true));

    /** Every step must contribute on pass one and abstain on pass two, including intermediate steps. */
    String apply(RecipePlan plan, String source) {
        String result = run(plan, source, true);
        run(plan, result, false);
        return result;
    }

    private String run(RecipePlan plan, String source, boolean expectChange) {
        SourceFile current = parse(source);
        for (RecipePlan.Step step : plan.steps()) {
            Recipe recipe = recipe(step);
            if (!recipe.validate().isValid()) {
                throw new IllegalArgumentException("Invalid recipe options at " + step.id());
            }
            var results = recipe.run(new InMemoryLargeSourceSet(List.of(current)), context)
                    .getChangeset().getAllResults();
            if (error.get() || results.size() != (expectChange ? 1 : 0)) {
                throw new IllegalStateException((expectChange ? "Step failed or did not apply: "
                        : "Step is not at a fixed point: ") + step.id());
            }
            if (expectChange) {
                SourceFile after = results.getFirst().getAfter();
                if (!(after instanceof J.CompilationUnit) || !current.getSourcePath().equals(after.getSourcePath())
                        || current.printAll().equals(after.printAll())) {
                    throw new IllegalStateException("Expected an in-place Java change");
                }
                // The next method matcher must see the new types, not stale attribution.
                current = parse(after.printAll());
            }
        }
        return current.printAll();
    }

    private SourceFile parse(String source) {
        var files = parser.reset().parse(context, source).toList();
        if (error.get() || files.size() != 1 || !(files.getFirst() instanceof J.CompilationUnit unit)
                || !unit.printAll().equals(source)) {
            throw new IllegalArgumentException("Expected one round-trippable Java source");
        }
        return unit;
    }

    static Recipe recipe(RecipePlan.Step step) {
        return switch (step.recipe()) {
            case CHANGE_METHOD_NAME -> new ChangeMethodName(step.from(), step.to(), false, true);
            case CHANGE_TYPE -> new ChangeType(step.from(), step.to(), true);
        };
    }
}
