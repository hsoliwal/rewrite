// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Lossless evidence slices. Line profiles are navigation hints, never a source parser. */
public final class AnchorChunks {
    private static final System.Logger LOG = System.getLogger(AnchorChunks.class.getName());
    private static final Pattern HEADING = Pattern.compile("^#{1,6}(?:\\h|$)");
    private static final Pattern STEP = Pattern.compile(
            "(?i)^(?:step\\h++\\p{Nd}++\\b|\\(?\\p{Nd}++[.)]\\h)");
    private static final Pattern DIAGNOSTIC = Pattern.compile(
            "(?i)^(?:error:|warning:|fatal error:|.{1,384}:(?:\\d++:(?=\\h|$|error:|warning:)"
            + "|\\[\\d++,\\d++]|\\d++\\h++(?:error|warning)))");
    private static final Pattern JAVA = Pattern.compile(
            "^(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp|default|synchronized)\\h++)*+"
            + "(?:(?:package|import|class|record|interface|@interface|enum)\\h++\\p{javaJavaIdentifierStart}"
            + "|[\\p{javaJavaIdentifierPart}.<>?,\\[\\]]++\\h++\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+\\h*+\\()");
    private static final Pattern LOG_LINE = Pattern.compile(
            "(?i)^(?:\\d{4}-\\d{2}-\\d{2}[T ]\\S++\\h++)?\\[?(?:trace|debug|info|warn|warning|error|fatal)\\b");

    private AnchorChunks() {}

    /** Original UTF-16 [start,end), one-based physical line and UTF-8 digest of that exact slice. */
    public record Chunk(int start, int end, int line, String kind, String anchor, String digest) {}

    /**
     * Start at structural boundaries and pack complete lines until the next line would overflow.
     * Split an oversized line only between code points, keeping CRLF together. Empty input has no slices.
     * Requires well-formed UTF-16 and a limit of 32 to 8192 code units inclusive.
     */
    public static List<Chunk> split(String source, int maxChars) {
        return split(source, maxChars, Integer.MAX_VALUE);
    }

    static List<Chunk> split(String source, int maxChars, int limit) {
        if (maxChars < 32 || maxChars > 8192) throw new IllegalArgumentException("Invalid chunk limit");
        var result = new ArrayList<Chunk>();
        int start = 0, firstLine = 1;
        String kind = "text";
        for (int pos = 0, line = 1; pos < source.length(); line++) {
            if (result.size() >= limit) throw new IllegalArgumentException("Chunk budget");
            int stop = lineEnd(source, pos);
            int end = stop + (stop == source.length() ? 0 : source.startsWith("\r\n", stop) ? 2 : 1);
            String profile = profile(source, pos, stop);
            if (pos > start && (!profile.equals("text") || end - start > maxChars)) {
                result.add(chunk(source, start, pos, firstLine, kind));
                start = pos;
            }
            if (start == pos) {
                firstLine = line;
                kind = profile;
            }
            while (end - start > maxChars) {
                if (result.size() >= limit) throw new IllegalArgumentException("Chunk budget");
                int cut = start + maxChars;
                if (Character.isLowSurrogate(source.charAt(cut)) || source.startsWith("\r\n", cut - 1)) cut--;
                result.add(chunk(source, start, cut, firstLine, kind));
                start = cut;
                kind = "continuation";
            }
            pos = end;
        }
        if (start < source.length() && result.size() >= limit) throw new IllegalArgumentException("Chunk budget");
        if (start < source.length()) result.add(chunk(source, start, source.length(), firstLine, kind));
        LOG.log(System.Logger.Level.DEBUG, "chunks.split chars={0} chunks={1}", source.length(), result.size());
        return List.copyOf(result);
    }

    private static int lineEnd(String source, int pos) {
        while (pos < source.length()) {
            char c = source.charAt(pos);
            if (c == '\r' || c == '\n') break;
            pos++;
            if (Character.isSurrogate(c)) {
                if (pos == source.length() || !Character.isSurrogatePair(c, source.charAt(pos))) {
                    throw new IllegalArgumentException("Malformed UTF-16");
                }
                pos++;
            }
        }
        return pos;
    }

    // Fixed, bounded input even for a single huge physical line. Only the preview is trimmed.
    private static String profile(String source, int pos, int stop) {
        int limit = pos + Math.min(stop - pos, 512);
        if (limit < stop && Character.isLowSurrogate(source.charAt(limit))) limit--;
        String prefix = source.substring(pos, limit).stripLeading();
        if (prefix.isEmpty()) return "text";
        if (HEADING.matcher(prefix).lookingAt()) return "heading";
        if (STEP.matcher(prefix).lookingAt()) return "step";
        if (DIAGNOSTIC.matcher(prefix).lookingAt()) return "diagnostic";
        if (LOG_LINE.matcher(prefix).lookingAt()) return "log";
        if (JAVA.matcher(prefix).lookingAt()) return "java";
        return "text";
    }

    private static Chunk chunk(String source, int start, int end, int line, String kind) {
        String slice = source.substring(start, end);
        int n = 0;
        while (n < slice.length() && n < 120 && slice.charAt(n) != '\n' && slice.charAt(n) != '\r') n++;
        if (n > 0 && Character.isHighSurrogate(slice.charAt(n - 1))) n--;
        String anchor = slice.substring(0, n).strip();
        return new Chunk(start, end, line, kind, anchor, Ledger.digest(slice));
    }
}
