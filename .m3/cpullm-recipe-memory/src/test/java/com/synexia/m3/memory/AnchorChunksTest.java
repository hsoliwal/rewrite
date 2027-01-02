// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class AnchorChunksTest {
    @Test void recognizesOnlyLineStartsAndPreservesPhysicalLines() {
        String source = "intro # fragment\r\n  ## शीर्षक\rbody\n1. first\nStep 2: next\r\n"
                + "import java.util.List;\rpublic final class Ω {\n  public void run() {}\n"
                + "C:\\app\\Foo.java:17: error: missing\n[ERROR] Foo.java:[12,4] syntax\n"
                + "[INFO] done\n2026-12-29T08:01:00Z WARN retry";
        var chunks = check(source, 512);
        assertEquals(List.of("text", "heading", "step", "step", "java", "java", "java",
                "diagnostic", "diagnostic", "log", "log"),
                chunks.stream().map(AnchorChunks.Chunk::kind).toList());
        assertEquals(List.of(1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12),
                chunks.stream().map(AnchorChunks.Chunk::line).toList());
        assertEquals("## शीर्षक", chunks.get(1).anchor());
        assertEquals(source.indexOf("  ##"), chunks.get(1).start());
    }

    @Test void repeatedOccurrencesRetainTheirOwnOffsetsAndStableDigests() {
        String block = "# A\r\nbody\n";
        var chunks = check(block + block, 8192);
        assertEquals(2, chunks.size());
        assertEquals(chunks.getFirst().digest(), chunks.getLast().digest());
        assertEquals(block.length(), chunks.getLast().start());
        assertEquals(3, chunks.getLast().line());
        assertEquals(chunks, AnchorChunks.split(block + block, 8192));
        assertThrows(UnsupportedOperationException.class, chunks::clear);
    }

    @Test void keepsWholeLinesAndNeverCutsPairs() {
        String first = "a".repeat(24) + "\n";
        String second = "b".repeat(20) + "\r";
        var chunks = check(first + second + "x".repeat(31) + "😀end\n" + "z".repeat(31) + "\r\n", 32);
        assertEquals(first.length(), chunks.get(0).end());
        assertEquals(first.length() + second.length(), chunks.get(1).end());
        assertEquals(List.of(1, 2, 3, 3, 4, 4), chunks.stream().map(AnchorChunks.Chunk::line).toList());
        assertEquals("continuation", chunks.get(3).kind());
        assertTrue(check("", 32).isEmpty());
        check(" \t\n\r\r\n  ".repeat(50), 32);
    }

    @Test void boundedAnchorsAndLongNearMisses() {
        String source = "# " + "x".repeat(117) + "😀" + "y".repeat(50) + "\n"
                + "a:".repeat(250_000) + "end\r\n" + " ".repeat(50_000) + "tail";
        var chunks = check(source, 8192);
        assertEquals(119, chunks.getFirst().anchor().length());
        assertEquals("text", chunks.get(1).kind());
        assertTrue(chunks.size() > 60);
    }

    @Test void refusesMalformedUtf16AndInvalidLimits() {
        for (String text : List.of("\uD83D", "bad\uDE00", "a".repeat(31) + "\uD83D\n")) {
            assertThrows(IllegalArgumentException.class, () -> AnchorChunks.split(text, 32));
        }
        for (int max : List.of(Integer.MIN_VALUE, 31, 8193, Integer.MAX_VALUE)) {
            assertThrows(IllegalArgumentException.class, () -> AnchorChunks.split("", max));
        }
    }

    private static List<AnchorChunks.Chunk> check(String source, int max) {
        var chunks = AnchorChunks.split(source, max);
        int next = 0;
        for (var chunk : chunks) {
            assertEquals(next, chunk.start());
            String part = source.substring(next, chunk.end());
            assertTrue(!part.isEmpty() && part.length() <= max);
            assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(part));
            assertTrue(chunk.anchor().length() <= 120 && StandardCharsets.UTF_8.newEncoder().canEncode(chunk.anchor()));
            assertEquals(Ledger.digest(part), chunk.digest());
            next = chunk.end();
            assertFalse(part.endsWith("\r") && source.startsWith("\n", next));
        }
        assertEquals(source.length(), next);
        return chunks;
    }
}
