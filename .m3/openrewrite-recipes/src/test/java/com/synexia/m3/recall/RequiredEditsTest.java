// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;

import static com.synexia.m3.recall.RecipePlan.sha256;
import static org.junit.jupiter.api.Assertions.*;

class RequiredEditsTest {
    private static final String CONTEXT = sha256("required-v1");
    private static final String NAME = FindAndReplace.class.getName();
    private final AtomicInteger calls = new AtomicInteger();
    private final RecipeReplay engine = new RecipeReplay(Map.of(NAME, options -> {
        calls.incrementAndGet();
        return new FindAndReplace(options.get("find"), options.get("replace"), false, true, null, null, null);
    }));

    private static PlainText parse(String text) {
        return PlainText.builder().sourcePath(Path.of("input.txt")).text(text).build();
    }

    private static RecipePlan two(String find, String replace, String expected) {
        return RecipePlan.capture(sha256("old"), CONTEXT, sha256(expected), List.of(
                new RecipePlan.Step("first", NAME, List.of(), Map.of("find", "old", "replace", "middle")),
                new RecipePlan.Step("second", NAME, List.of("first"), Map.of("find", find, "replace", replace))));
    }

    @Test void aStaleStepCanHideBehindTheRightWholePlanDigest() {
        var plan = two("absent", "done", "middle");
        assertEquals("middle", engine.check(plan, CONTEXT, "old", RequiredEditsTest::parse));
        var error = assertThrows(IllegalStateException.class,
                () -> engine.checkEach(plan, CONTEXT, "old", RequiredEditsTest::parse));
        assertEquals("Step did not change printed source: second", error.getMessage());
    }

    @Test void repeatsARecipeWithFreshAttributionAndFreshFactories() {
        var plan = two("middle", "done", "done");
        var seen = new java.util.ArrayList<String>();
        assertEquals("done", engine.checkEach(plan, CONTEXT, "old", source -> {
            seen.add(source);
            return parse(source);
        }));
        assertEquals(List.of("old", "middle", "done"), seen);
        assertEquals(4, calls.get());
    }

    @Test void aTransientSecondPassEditIsNeverCancelledOut() {
        var plan = two("middle", "old", "old");
        var error = assertThrows(IllegalStateException.class,
                () -> engine.checkEach(plan, CONTEXT, "old", RequiredEditsTest::parse));
        assertTrue(error.getMessage().contains("fixed point"));
        assertEquals(3, calls.get());
    }

    @Test void refusesPathDriftEvenAtAnIntermediateStep() {
        var plan = two("middle", "done", "done");
        assertThrows(IllegalStateException.class, () -> engine.checkEach(plan, CONTEXT, "old", text ->
                text.equals("middle") ? parse(text).withSourcePath(Path.of("else.txt")) : parse(text)));
        assertEquals(1, calls.get());
    }

    @Test void checksBindingsBeforeInvocationAndValidatesFinalBytes() {
        var plan = two("middle", "done", "incorrect");
        assertThrows(IllegalArgumentException.class, () -> engine.checkEach(plan, CONTEXT, "wrong", s -> fail()));
        assertThrows(IllegalArgumentException.class, () -> engine.checkEach(plan, sha256("wrong"), "old", s -> fail()));
        assertThrows(IllegalArgumentException.class, () ->
                new RecipeReplay(Map.of()).checkEach(plan, CONTEXT, "old", s -> fail()));
        assertEquals(0, calls.get());
        assertThrows(IllegalStateException.class,
                () -> engine.checkEach(plan, CONTEXT, "old", RequiredEditsTest::parse));
        assertEquals(2, calls.get());
    }
}
