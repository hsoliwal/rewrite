/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.text;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import java.util.Set;

import static org.openrewrite.test.SourceSpecs.text;

class FindMultiselectTest implements RewriteTest {

    @DocumentExample
    @Test
    void findText() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, null, null)),
          text(
            """
              This is text.
              """,
            """
              This is ~~>text.
              """
          )
        );
    }

    @Test
    void findRegexIgnoringCaseByDefault() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("te[a-z]+", true, null, null)),
          text(
            """
              This is Text.
              """,
            """
              This is ~~>Text.
              """
          )
        );
    }

    @Test
    void honorCaseSensitiveOption() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", true, Set.of("Case-sensitive"), null)),
          text(
            """
              Text and text.
              """,
            """
              Text and ~~>text.
              """
          )
        );
    }

    @Test
    void ignoreRegexOptionsForLiteralText() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("a.b", false, Set.of("Case-sensitive", "Dot all"), null)),
          text("A.B and a.b and axb", "~~>A.B and ~~>a.b and axb")
        );
    }

    @Test
    void ignoreRegexOptionsWhenRegexIsOmitted() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, Set.of("Case-sensitive"), null)),
          text("Text and text", "~~>Text and ~~>text")
        );
    }

    @Test
    void honorUppercaseRegexOptions() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("^start", true, Set.of("CASE-SENSITIVE", "MULTILINE"), null)),
          text("first\nStart\nstart", "first\nStart\n~~>start")
        );
    }

    @Test
    void honorMultilineOption() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("^start", true, Set.of("Multiline"), null)),
          text("first\nStart here", "first\n~~>Start here")
        );
    }

    @Test
    void honorDotAllOption() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("a.b", true, Set.of("Dot all"), null)),
          text("a\nb", "~~>a\nb")
        );
    }

    @Test
    void combineRegexOptions() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("^a.b", true, Set.of("Case-sensitive", "Multiline", "Dot all"), null)),
          text("A\nb\na\nb", "A\nb\n~~>a\nb")
        );
    }

    @Test
    void leadingEmptyPatternDoesNotWidenFileSelection() {
        assertPatternSelection(";;**/*.md");
    }

    @Test
    void emptyPatternBetweenGlobsDoesNotWidenFileSelection() {
        assertPatternSelection("**/*.yaml;;**/*.md");
    }

    @Test
    void blankPatternBetweenGlobsDoesNotWidenFileSelection() {
        assertPatternSelection("**/*.yaml;   ;**/*.md");
    }

    @Test
    void secondPatternAndTrailingEmptyRemainValid() {
        assertPatternSelection("**/*.yaml;  ./**/*.md ;");
    }

    private void assertPatternSelection(String patterns) {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, null, patterns)),
          text("text", "~~>text", spec -> spec.path("docs/README.md")),
          text("text", spec -> spec.path("docs/notes.txt"))
        );
    }

    @Test
    void separatorsAloneKeepEmptySelection() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, null, ";;")),
          text("text", spec -> spec.path("notes.txt"))
        );
    }

    @Test
    void emptyStringDoesNotRestrictSearch() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, null, "")),
          text("text", "~~>text", spec -> spec.path("notes.txt"))
        );
    }

    @Test
    void restrictToFilePattern() {
        rewriteRun(
          spec -> spec.recipe(new FindMultiselect("text", null, null, "**/*.md")),
          text(
            "This is text.",
            "This is ~~>text.",
            spec -> spec.path("README.md")
          ),
          text(
            "This is text.",
            spec -> spec.path("notes.txt")
          )
        );
    }

    @Test
    void findInEarlierAndLaterUnmarkedText() {
        rewriteRun(
          spec -> spec.recipes(
            new Find("middle", false, true, null, null, null, null, null),
            new FindMultiselect("edge", false, null, null)
          ),
          text("edge middle edge", "~~>edge ~~>middle ~~>edge")
        );
    }

    @Test
    void composeWithRegexSearch() {
        rewriteRun(
          spec -> spec.recipes(
            new FindMultiselect("foo", false, null, null),
            new FindMultiselect("b.r", true, Set.of("Case-sensitive"), null)
          ),
          text("foo BAR bar", "~~>foo BAR ~~>bar")
        );
    }

    @Test
    void leaveAnExistingDescribedMatchIntact() {
        rewriteRun(
          spec -> spec.recipes(
            new Find("SAME", false, true, null, null, null, true, null),
            new FindMultiselect("same", false, null, null)
          ),
          text("SAME same", "~~(SAME)~~>SAME ~~>same")
        );
    }

    @Test
    void doNotSpanAnEarlierMatch() {
        rewriteRun(
          spec -> spec.recipes(
            new Find("middle", false, true, null, null, null, null, null),
            new FindMultiselect("before.*after", true, null, null)
          ),
          text("before middle after", "before ~~>middle after")
        );
    }

    @Test
    void regexMayLookBehindAnEarlierMarker() {
        rewriteRun(
          spec -> spec.recipes(
            new Find("left", false, true, null, null, null, null, null),
            new FindMultiselect("(?<=left)right", true, null, null)
          ),
          text("leftright", "~~>left~~>right")
        );
    }

    @Test
    void zeroWidthSearchPreservesEarlierResults() {
        rewriteRun(
          spec -> spec.recipes(
            new Find("bar", false, true, null, null, null, null, null),
            new FindMultiselect("(?=x)", true, null, null)
          ),
          text("bar x", "~~>bar ~~>x")
        );
    }
}
