// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.bootstrap;

import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex.Outcome;
import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex.Receipt;
import com.synexia.m3.bootstrap.M3RecipeDiscoveryIndex.ReplayKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/** Shared JUnit and offline checks. No descriptor capture or recipe execution is needed. */
final class M3RecipeDiscoveryBoundaryChecks {
    private static final String HASH = "a".repeat(64);

    private M3RecipeDiscoveryBoundaryChecks() {}

    private static void rejects(String label, Runnable call) {
        try {
            call.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted " + label);
    }

    private static ReplayKey key(String path) {
        return new ReplayKey(HASH, HASH + ":" + path, HASH, HASH, HASH);
    }

    /** Encode independently so a constructor refusal cannot mask an invalid restored key. */
    private static byte[] receipt(String path) {
        StringBuilder out = new StringBuilder("M3_RECIPE_RECEIPT_1\n");
        for (String field : List.of(HASH, HASH + ":" + path, HASH, HASH, HASH, "PASS", HASH, HASH))
            out.append(field.length()).append(':').append(field);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    static void replay() {
        for (String path : List.of("0", "0.0", "0.8190", "0.8189.0", "0" + ".0".repeat(64))) {
            Receipt r = Receipt.restore(receipt(path));
            if (r.outcome() != Outcome.PASS || !r.exactCandidate(key(path)) || r.executionAuthority())
                throw new AssertionError("valid receipt changed " + path);
        }
        for (String path : List.of("0.00", "0.01", "0.1.00", "0.8191", "0.8190.0",
                "0.4095.4095", "0.9999999999", "0.", "0..0", "0.-1", "0" + ".0".repeat(65))) {
            rejects("key " + path, () -> key(path));
            rejects("receipt " + path, () -> Receipt.restore(receipt(path)));
        }
    }

    static void facets() {
        var index = M3RecipeDiscoveryIndex.accumulate(List.of());
        for (String query : List.of("...", "\u0301", "ordinary", "")) {
            if (!index.search(query, "valid", Set.of("tag"), 1).isEmpty())
                throw new AssertionError("unexpected match");
            for (String bad : List.of("\uD800", "\uDC00", "a".repeat(16_385))) {
                rejects("category", () -> index.search(query, bad, Set.of(), 1));
                rejects("required tag", () -> index.search(query, "", Set.of(bad), 1));
            }
        }
    }

    public static void main(String[] args) {
        replay();
        facets();
    }
}
