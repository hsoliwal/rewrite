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
import org.openrewrite.binary.Binary;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.quark.Quark;
import org.openrewrite.remote.Remote;
import org.openrewrite.table.TextMatches;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class Find extends Recipe {

    String displayName = "Find text";

    @Override
    public String getDescription() {
        return "Textual search, optionally using Regular Expression (regex) to query.";
    }

    @Option(displayName = "Find",
            description = "The text to find. This snippet can be multiline.",
            example = "blacklist")
    String find;

    @Option(displayName = "Regex",
            description = "If true, `find` will be interpreted as a [Regular Expression](https://en.wikipedia.org/wiki/Regular_expression). Default `false`.",
            required = false)
    @Nullable
    Boolean regex;

    @Option(displayName = "Case sensitive",
            description = "If `true` the search will be sensitive to case. Default `false`.",
            required = false)
    @Nullable
    Boolean caseSensitive;

    @Option(displayName = "Regex multiline mode",
            description = "When performing a regex search setting this to `true` allows \"^\" and \"$\" to match the beginning and end of lines, respectively. " +
                          "When performing a regex search when this is `false` \"^\" and \"$\" will match only the beginning and ending of the entire source file, respectively." +
                          "Has no effect when not performing a regex search. Default `false`.",
            required = false)
    @Nullable
    Boolean multiline;

    @Option(displayName = "Regex dot all",
            description = "When performing a regex search setting this to `true` allows \".\" to match line terminators." +
                          "Has no effect when not performing a regex search. Default `false`.",
            required = false)
    @Nullable
    Boolean dotAll;

    @Option(displayName = "File pattern",
            description = "A glob expression that can be used to constrain which directories or source files should be searched. " +
                          "Multiple patterns may be specified, separated by a semicolon `;`. " +
                          "If multiple patterns are supplied any of the patterns matching will be interpreted as a match. " +
                          "When not set, all source files are searched.",
            required = false,
            example = "**/*.java")
    @Nullable
    String filePattern;

    @Option(displayName = "Description",
            description = "Add the matched value(s) as description on the search result marker.  Default `false`.",
            required = false)
    @Nullable
    Boolean description;

    @Option(displayName = "Context size for Datatable",
            description = "The number of characters to include in the datatable before and after the match. Default `0`, " +
                          "`-1` includes the entire matching line or lines, without marker decorations.",
            required = false,
            example = "50")
    @Nullable
    Integer contextSize;

    transient TextMatches textMatches = new TextMatches(this);

    private String dataTableInstanceName() {
        return "Text matches for `" + find + "`";
    }

    @Override
    public String getInstanceName() {
        return String.format("Find text `%s`", find);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return searchVisitor(true);
    }

    /** The multiselect variant marks the same spans without publishing a data table. */
    TreeVisitor<?, ExecutionContext> searchVisitor(boolean recordMatches) {

        TreeVisitor<?, ExecutionContext> visitor = new TreeVisitor<Tree, ExecutionContext>() {

            @Override
            public Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                SourceFile sourceFile = (SourceFile) requireNonNull(tree);
                if (sourceFile instanceof Quark || sourceFile instanceof Remote || sourceFile instanceof Binary) {
                    return sourceFile;
                }
                PlainText plainText = PlainTextParser.convert(sourceFile);

                String searchStr = find;
                if (!Boolean.TRUE.equals(regex)) {
                    searchStr = Pattern.quote(searchStr);
                }
                int patternOptions = 0;
                if (!Boolean.TRUE.equals(caseSensitive)) {
                    patternOptions |= Pattern.CASE_INSENSITIVE;
                }
                if (Boolean.TRUE.equals(multiline)) {
                    patternOptions |= Pattern.MULTILINE;
                }
                if (Boolean.TRUE.equals(dotAll)) {
                    patternOptions |= Pattern.DOTALL;
                }
                Pattern pattern = Pattern.compile(searchStr, patternOptions);

                List<PlainText.Snippet> input = ListUtils.concat(snippet(plainText.getText()), plainText.getSnippets());
                String fullText = sourceText(input);
                Matcher matcher = pattern.matcher(fullText).useAnchoringBounds(false).useTransparentBounds(true);
                Set<Integer> markedPositions = zeroWidthResults(input);
                List<PlainText.Snippet> output = new ArrayList<>();
                boolean changed = false;
                int offset = 0;
                for (PlainText.Snippet part : input) {
                    int end = offset + part.getText().length();
                    // A region bounds consumption. Anchors and lookarounds still see the source document.
                    if (part.getMarkers().findFirst(SearchResult.class).isPresent() ||
                            !processMatches(part, matcher.region(offset, end), fullText, markedPositions, output,
                                    sourceFile.getSourcePath().toString(), ctx)) {
                        output.add(part);
                    } else {
                        changed = true;
                    }
                    offset = end;
                }
                return changed ? plainText.withText("").withSnippets(output) : sourceFile;
            }

            /**
             * Append the matches and gaps in one unmarked region. An untouched region retains
             * its original snippet. Adjacent regions can share an empty match at the same offset.
             */
            private boolean processMatches(PlainText.Snippet original, Matcher matcher, String text,
                                           Set<Integer> markedPositions,
                                           List<PlainText.Snippet> output, String path, ExecutionContext ctx) {
                int previousEnd = matcher.regionStart();
                boolean found = false;
                while (matcher.find()) {
                    int start = matcher.start();
                    int end = matcher.end();
                    if (start == end && !markedPositions.add(start)) {
                        continue;
                    }
                    // Keep the original identity and its markers once, at the original start.
                    if (start > previousEnd) {
                        String gap = text.substring(previousEnd, start);
                        output.add(found ? snippet(gap) : original.withText(gap));
                    } else if (!recordMatches) {
                        output.add(snippet(""));
                    }
                    String matched = text.substring(start, end);
                    PlainText.Snippet hit = !found && start == previousEnd ? original.withText(matched) : snippet(matched);
                    output.add(SearchResult.found(hit, Boolean.TRUE.equals(description) ? matched : null));
                    if (recordMatches) {
                        textMatches.insertRow(ctx, new TextMatches.Row(path, context(text, start, end)));
                    }
                    previousEnd = end;
                    found = true;
                }
                if (found && (previousEnd < matcher.regionEnd() || !recordMatches)) {
                    output.add(snippet(text.substring(previousEnd, matcher.regionEnd())));
                }
                return found;
            }

            /** Clip each side to its line before adding offsets, even for Integer.MAX_VALUE. */
            private String context(String text, int start, int end) {
                int limit = contextSize == null ? 0 : contextSize;
                int left = start;
                int right = end;
                while (left > 0 && (limit == -1 || start - left < limit) && text.charAt(left - 1) != '\n') {
                    left--;
                }
                while (right < text.length() && (limit == -1 || right - end < limit) && text.charAt(right) != '\n') {
                    right++;
                }
                StringBuilder row = new StringBuilder();
                if (left > 0 && text.charAt(left - 1) != '\n') {
                    row.append("...");
                }
                row.append(text, left, start).append("~~>").append(text, start, right);
                if (right < text.length() && text.charAt(right) != '\n') {
                    row.append("...");
                }
                return row.toString();
            }
        };
        if (filePattern != null) {
            visitor = Preconditions.check(new FindSourceFiles(filePattern), visitor);
        }
        return visitor;
    }

    /** Build the marker-free context once, with no copy for an unsplit file. */
    private static String sourceText(List<PlainText.Snippet> input) {
        if (input.size() == 1) {
            return input.get(0).getText();
        }
        StringBuilder text = new StringBuilder();
        for (PlainText.Snippet part : input) {
            text.append(part.getText());
        }
        return text.toString();
    }

    /** Keep an existing empty match stable across recipe cycles. */
    private static Set<Integer> zeroWidthResults(List<PlainText.Snippet> input) {
        Set<Integer> positions = new HashSet<>();
        int offset = 0;
        for (PlainText.Snippet part : input) {
            if (part.getText().isEmpty() && part.getMarkers().findFirst(SearchResult.class).isPresent()) {
                positions.add(offset);
            }
            offset += part.getText().length();
        }
        return positions;
    }

    private static PlainText.Snippet snippet(String text) {
        return new PlainText.Snippet(Tree.randomId(), Markers.EMPTY, text);
    }

}
