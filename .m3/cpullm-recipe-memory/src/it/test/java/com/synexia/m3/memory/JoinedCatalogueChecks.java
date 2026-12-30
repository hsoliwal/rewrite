// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static com.synexia.m3.memory.RecipeMemory.Gate.FAIL;
import static com.synexia.m3.memory.RecipeMemory.Gate.PASS;

/** Standalone receiver for the fixed queue example. Requires Java 21 and Python 3. */
public final class JoinedCatalogueChecks {
    private static final String PLAN = "b4bf08b0a6f025791c72e473e46a97ca183bac0ae35596114ac66ba7e72c2094";
    private static final String ID = "555230fda67b43072ace6817a0be386c6b87b92f28ac68c97a54422c900bb885";
    private static final Path EXAMPLES = Path.of("examples");

    private JoinedCatalogueChecks() {}

    /** Use an isolated ledger. The fixture oracle accepts only its pinned example. */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("joined-");
        try {
            verify(root);
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void verify(Path root) throws Exception {
        var memory = new RecipeMemory(root);
        var plan = Ledger.JSON.readValue(Files.readAllBytes(EXAMPLES.resolve("proposal.json")), RecipePlan.class);
        String input = Files.readString(EXAMPLES.resolve("before.txt"));
        String output = Files.readString(EXAMPLES.resolve("after.txt"));
        check(ID.equals(memory.record(plan, input, output)), "fixture move");
        // A second observation has the same wire and another origin. Leave it pending.
        var sibling = new RecipePlan(plan.summary(), plan.tags(), "peer-7", plan.context(), "", plan.steps());
        String other = memory.record(sibling, input, output);
        check(!ID.equals(other), "sibling identity");
        var joined = new JoinedCatalogue(memory, List.of(ID, other, ID), "a".repeat(40),
                Ledger.digest("fixture-sdk"), Ledger.digest("fixture-contract"));
        String wire = joined.project(ID).wire();
        check(joined.project(other).wire().equals(wire) && joined.project(ID).id().equals(PLAN), "OR1 identity");
        refused(() -> joined.replay(ID, wire, PLAN, plan.context(), input));
        if (new ProcessBuilder("python3", "-B", "examples/verify.py", root.toString())
                .inheritIO().start().waitFor() != 0) {
            throw new IllegalStateException("Fixture verification failed");
        }
        memory.review(Ledger.JSON.readValue(Files.readAllBytes(root.resolve("example-review.json")),
                RecipeMemory.Review.class));
        check(joined.replay(ID, wire, PLAN, plan.context(), input).output().equals(output), "replay");
        refused(() -> joined.replay(other, wire, PLAN, plan.context(), input));
        refused(() -> joined.replay(ID, wire, PLAN, "wrong context", input));
        refused(() -> joined.replay(ID, wire, PLAN, plan.context(), input + " "));
        refused(() -> joined.replay(ID, wire, "0".repeat(64), plan.context(), input));
        var query = new RecipeIndex.Query("migrtae", Set.of(" ＪＡＶＡ "), Set.of("collections"), Set.of("x"), 2);
        var hits = joined.search(query);
        check(hits.size() == 2 && hits.stream().allMatch(h -> h.descriptorScore() != null), "transposition");
        var child = new RecipeIndex.Query("change", Set.of("java"), Set.of("collections"), Set.of(), 2);
        check(joined.search(child).stream().filter(h -> h.occurrences().size() >= 2).count() == 2,
                "configured child occurrences");
        var veto = new RecipeIndex.Query("change", Set.of("java"), Set.of(), Set.of("ＣＯＬＬＥＣＴＩＯＮＳ"), 2);
        check(joined.search(veto).isEmpty(), "inherited exclusion");
        var one = new RecipeIndex.Query("change", Set.of("java"), Set.of(), Set.of(), 1);
        String digest = Ledger.digest(input);
        String first = joined.lookup(one, plan.context(), digest).getFirst().id();
        check(other.compareTo(ID) < 0 && first.equals(ID), "verified before lower-id pending");
        memory.review(new RecipeMemory.Review(first, Ledger.digest("negative fixture"), PASS, PASS, PASS, FAIL, PASS));
        var surviving = joined.lookup(one, plan.context(), digest);
        check(surviving.size() == 1 && !surviving.getFirst().id().equals(first), "late veto before limit");
        check(joined.search(child).size() == 2, "preserve counterexample");
        check(joined.lookup(one, "other", digest).isEmpty(), "exact context");
        refused(() -> joined.replay(first, wire, PLAN, plan.context(), input));
        System.out.println("PASS queue OR1=" + PLAN + " moves=2 repeated=deduplicated live-veto=observed");
    }

    private static void refused(Check check) throws IOException {
        try {
            check.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            return;
        }
        throw new AssertionError("unexpected acceptance");
    }

    private static void check(boolean result, String reason) {
        if (!result) {
            throw new AssertionError(reason);
        }
    }

    @FunctionalInterface
    private interface Check {
        void run() throws IOException;
    }
}
