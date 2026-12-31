/*
 * Copyright 2023 the original author or authors.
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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;

import java.util.Locale;
import java.util.Set;

import static java.util.stream.Collectors.toSet;

@Incubating(since = "8.2.0")
@Value
@EqualsAndHashCode(callSuper = false)
public class FindMultiselect extends Recipe {

    String displayName = "Experimental find text with multiselect";

    String description = "Search for text, treating all textual sources as plain text. " +
               "This version of the recipe exists to experiment with multiselect recipe options.";

    @Option(displayName = "Find",
            description = "The text to find. This snippet can be multiline.",
            example = "blacklist")
    String find;

    @Option(displayName = "Regex",
            description = "If true, `find` will be interpreted as a Regular Expression. Default `false`.",
            required = false)
    @Nullable
    Boolean regex;

    @Option(displayName = "Regex options",
            description = "Regex processing options. Multiple options may be specified. These options do nothing if `regex` mode is not enabled.\n" +
                          "* Case-sensitive - The search will be sensitive to letter case. " +
                          "* Multiline - Allows `^` and `$` to match the beginning and end of lines, respectively." +
                          "* Dot all - Allows `.` to match line terminators.",
            valid = {"Case-sensitive", "Multiline", "Dot all"},
            required = false)
    @Nullable
    Set<String> regexOptions;

    @Option(displayName = "File pattern",
            description = "A glob expression that can be used to constrain which directories or source files should be searched. " +
                          "Multiple patterns may be specified, separated by a semicolon `;`. " +
                          "If multiple patterns are supplied any of the patterns matching will be interpreted as a match. " +
                          "Blank entries in a list are ignored. Separators alone select no files. " +
                          "When not set, all source files are searched. ",
            required = false,
            example = "**/*.java")
    @Nullable
    String filePattern;

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        Boolean caseSensitive;
        Boolean multiline;
        Boolean dotAll;
        if (Boolean.TRUE.equals(regex) && regexOptions != null) {
            Set<String> lowerCaseOptions = regexOptions.stream()
                    .map(option -> option.toLowerCase(Locale.ROOT))
                    .collect(toSet());
            caseSensitive = lowerCaseOptions.contains("case-sensitive");
            multiline = lowerCaseOptions.contains("multiline");
            dotAll = lowerCaseOptions.contains("dot all");
        } else {
            caseSensitive = null;
            multiline = null;
            dotAll = null;
        }

        // A list made entirely of separators historically selected nothing.
        if (filePattern != null && filePattern.matches(";+")) {
            return TreeVisitor.noop();
        }
        return new Find(find, regex, caseSensitive, multiline, dotAll, filePattern, null, null)
                .searchVisitor(false);
    }
}
