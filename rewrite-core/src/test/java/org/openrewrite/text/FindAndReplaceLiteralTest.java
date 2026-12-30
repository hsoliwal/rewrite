/*
 * Copyright 2022 the original author or authors.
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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FindAndReplaceLiteralTest {
    @Test
    void caseSensitiveReplacementKeepsShellVariables() {
        String value = "echo \"$1 ${HOME}\"";
        assertEquals(value, apply("token", "token", value, false, true));
    }

    @Test
    void defaultReplacementKeepsBackslashesAndDollarSigns() {
        String value = "C:\\temp\\$1\\";
        assertEquals(value + " " + value, apply("Token TOKEN", "token", value, null, null));
    }

    @Test
    void caseInsensitiveReplacementKeepsTemplateSyntax() {
        String value = "\\$1 ${setting} \\\\";
        assertEquals(value, apply("TOKEN", "token", value, false, false));
    }

    @Test
    void regexReplacementStillExpandsGroups() {
        assertEquals("two one", apply("one two", "(one) (two)", "$2 $1", true, true));
    }

    @Test
    void literalReplacementCanStillDelete() {
        FindAndReplace recipe = new FindAndReplace("TOKEN", null, false, null, null, null, null, null);
        assertEquals("both", print("boTOkENth", recipe));
    }

    private static String apply(String input, String find, String replacement, @Nullable Boolean regex, @Nullable Boolean sensitive) {
        return print(input, new FindAndReplace(find, replacement, regex, sensitive, null, null, null, null));
    }

    private static String print(String input, FindAndReplace recipe) {
        PlainText source = PlainText.builder().text(input).build();
        SourceFile changed = (SourceFile) recipe.getVisitor().visitNonNull(source, new InMemoryExecutionContext());
        return changed.printAll();
    }
}
