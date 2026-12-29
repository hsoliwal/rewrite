// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex;
import org.openrewrite.Recipe;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Optional exchange with the public descriptor index. The root's invocation digest
 * resolves to the full move, including options and edges omitted by the tree view.
 * A descriptor match confers no authority to run a recipe.
 */
public final class DescriptorExchange {
    private DescriptorExchange() {}

    /** Obtain a projection of one recorded plan. The host supplies the three independent pins. */
    public static M3RecipeDiscoveryIndex capture(RecipeMemory memory, String id, String revision,
                                                  String artifact, String contract) throws IOException {
        RecipePlan plan = memory.get(id).plan();
        var identity = new M3RecipeDiscoveryIndex.Identity(revision, artifact, id, contract);
        Recipe projection = new Recipe() {
            @Override public String getName() { return "com.synexia.m3.memory.RecordedPlan"; }
            @Override public String getDisplayName() { return plan.summary(); }
            @Override public String getDescription() { return "Recorded OpenRewrite plan for discovery."; }
            @Override public Set<String> getTags() { return plan.tags(); }
            @Override public List<Recipe> getRecipeList() {
                return plan.steps().stream().map(RewritePass::recipe).toList();
            }
        };
        return M3RecipeDiscoveryIndex.capture(identity, projection.getDescriptor());
    }

    /** Exercise the two-step queue fixture through capture, duplicate union, restart and recall. */
    public static void main(String[] args) throws IOException {
        var memory = new RecipeMemory(Path.of(args[0]));
        var index = capture(memory, args[1], args[2], args[3], args[4]);
        var combined = M3RecipeDiscoveryIndex.accumulate(List.of(index, index));
        var restored = M3RecipeDiscoveryIndex.restore(combined.snapshot());
        var hits = restored.search("migrte", "com.synexia.m3.memory", Set.of("java", "collections"), 5);
        if (hits.size() != 1 || hits.getFirst().executionAuthority() || !index.root().equals(restored.root())
                || !args[1].equals(hits.getFirst().node().identity().invocationSha256())
                || !hits.getFirst().node().children().equals(List.of("0.0", "0.1"))
                || !restored.nodes().stream().map(M3RecipeDiscoveryIndex.Node::name).toList().equals(List.of(
                    "com.synexia.m3.memory.RecordedPlan", "org.openrewrite.java.ChangeType",
                    "org.openrewrite.java.ChangeMethodName"))) {
            throw new IllegalStateException("Descriptor exchange mismatch");
        }
        System.out.println(restored.root());
    }
}
