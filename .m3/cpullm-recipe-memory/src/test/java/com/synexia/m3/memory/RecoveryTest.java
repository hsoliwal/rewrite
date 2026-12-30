// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.synexia.m3.memory.TaskMemory.Action.*;
import static org.junit.jupiter.api.Assertions.*;

/** A child JVM terminates at each commit boundary. No failure switch exists in the CLI. */
final class RecoveryTest {
    private static final String TASK = Ledger.digest("repair");
    private static final String OTHER = Ledger.digest("unrelated");
    private static final String CONTEXT = "demo/java21/v1";
    private static final String SOURCE = "class SecretMarker { String clean(String s) { return s.trim(); } }";
    private static final String INPUT = Ledger.digest(SOURCE);
    private static final int STOPPED = 73;
    @TempDir Path root;

    private static EditCapture.Result submit(Path store, TaskMemory tasks, boolean residue) throws IOException {
        var meta = new RecipePlan.Metadata("trim", Set.of("java"), "fixture", CONTEXT, "");
        return tasks.submit(TASK, CONTEXT, INPUT, writer -> new EditCapture(store).capture(
                meta, SOURCE, residue ? SOURCE : SOURCE.replace("trim", "strip"), writer));
    }

    /** Test child only. Abrupt termination bypasses finally blocks and drops the OS lock. */
    public static void main(String[] args) throws IOException {
        Path store = Path.of(args[0]);
        var stop = Recovery.Stage.valueOf(args[1]);
        var tasks = new TaskMemory(store, stage -> {
            if (stage == stop) {
                Runtime.getRuntime().halt(STOPPED);
            }
        });
        submit(store, tasks, Boolean.parseBoolean(args[2]));
        throw new AssertionError("Missing interruption");
    }

    private static Path pending(Path store, String task) {
        return store.resolve("recovery").resolve(task);
    }

    private static Path receipt(Path store) throws IOException {
        Path directory = pending(store, TASK);
        List<String> keys = Ledger.ids(directory);
        assertEquals(1, keys.size());
        return directory.resolve(keys.getFirst() + ".json");
    }

    private static TaskMemory.Decision lookup(Path store, String task) throws IOException {
        return new TaskMemory(store).resolve(task, CONTEXT, INPUT, "irrelevant");
    }

    private static void stopChild(Path store, Recovery.Stage stop, boolean residue) throws Exception {
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path exe = Path.of(System.getProperty("java.home"), "bin", "java");
        var process = new ProcessBuilder(exe.toString(), "-cp", cp, RecoveryTest.class.getName(),
                store.toString(), stop.name(), Boolean.toString(residue)).inheritIO().start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Timed out waiting for child");
            assertEquals(STOPPED, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void freshProcessCanRecoverEveryPublicationBoundary() throws Exception {
        for (Recovery.Stage stop : Recovery.Stage.values()) {
            Path store = root.resolve(stop.name());
            boolean residue = stop != Recovery.Stage.PUBLISHED;
            stopChild(store, stop, residue);
            Path path = receipt(store);
            byte[] data = Ledger.JSON.readTree(Files.readAllBytes(path)).get("data").binaryValue();
            assertFalse(new String(data, java.nio.charset.StandardCharsets.UTF_8).contains("SecretMarker"));
            String id = Ledger.digest(data);
            Path objects = store.resolve(residue ? "residues" : "moves");
            Path links = store.resolve("tasks").resolve(TASK);
            assertEquals(stop == Recovery.Stage.PREPARED ? 0 : 1, Ledger.ids(objects).size());
            assertEquals(stop == Recovery.Stage.LINKED ? 1 : 0, Ledger.ids(links).size());
            assertEquals(MISS, lookup(store, OTHER).state());
            assertTrue(Files.exists(path));
            var restored = lookup(store, TASK);
            assertEquals(residue ? RESIDUE : CANDIDATE, restored.state());
            assertEquals(id, restored.id());
            assertEquals(List.of(id), Ledger.ids(objects));
            assertEquals(1, Ledger.ids(links).size());
            assertFalse(Files.exists(path));
            assertEquals(restored, lookup(store, TASK));
            assertThrows(IllegalStateException.class, () -> submit(store, new TaskMemory(store), residue));
        }
    }

    private Path interrupted(Path store) throws IOException {
        var tasks = new TaskMemory(store, stage -> {
            if (stage == Recovery.Stage.PREPARED) {
                throw new IllegalStateException("stop");
            }
        });
        var stopped = assertThrows(IllegalStateException.class, () -> submit(store, tasks, true));
        assertEquals("stop", stopped.getMessage());
        return receipt(store);
    }

    @Test
    void staleRetryFirstRestoresTheDecisionAndNeverCallsItsSupplier() throws IOException {
        Path marker = interrupted(root);
        assertThrows(IllegalStateException.class, () -> new TaskMemory(root).submit(
                TASK, CONTEXT, INPUT, unused -> fail("must not run")));
        assertFalse(Files.exists(marker));
        assertEquals(RESIDUE, lookup(root, TASK).state());
    }

    @Test
    void corruptOrCrossTaskReceiptsCannotBecomeMisses() throws IOException {
        Path marker = interrupted(root);
        Path other = Files.createDirectories(pending(root, OTHER));
        Files.copy(marker, other.resolve(marker.getFileName()));
        assertThrows(IOException.class, () -> lookup(root, OTHER));
        Files.writeString(marker, "{}");
        assertThrows(IOException.class, () -> lookup(root, TASK));
        assertThrows(IOException.class, () -> submit(root, new TaskMemory(root), true));
        assertTrue(Files.exists(marker));
        assertFalse(Files.exists(root.resolve("residues")));
        assertFalse(Files.exists(root.resolve("tasks")));
    }

    @Test
    void conflictingObjectAndAmbiguousReceiptsFailClosed() throws IOException {
        Path marker = interrupted(root);
        String id = Ledger.JSON.readTree(Files.readAllBytes(marker)).get("id").textValue();
        Path object = Files.createDirectories(root.resolve("residues")).resolve(id + ".json");
        Files.writeString(object, "unrelated");
        assertThrows(IOException.class, () -> lookup(root, TASK));
        assertEquals("unrelated", Files.readString(object));
        assertTrue(Files.exists(marker));
        Files.delete(object);
        Files.writeString(marker.resolveSibling(Ledger.digest("different") + ".json"), "{}");
        assertThrows(IOException.class, () -> lookup(root, TASK));
        assertFalse(Files.exists(object));
    }

    @Test
    void competingRequestsAreRefusedOnlyForTheBusyTask() throws IOException {
        var tasks = new TaskMemory(root);
        tasks.submit(TASK, CONTEXT, INPUT, writer -> {
            assertThrows(IOException.class, () -> lookup(root, TASK));
            assertThrows(IOException.class, () -> submit(root, new TaskMemory(root), true));
            assertEquals(MISS, lookup(root, OTHER).state());
            var meta = new RecipePlan.Metadata("trim", Set.of("java"), "fixture", CONTEXT, "");
            return new EditCapture(root).capture(meta, SOURCE, SOURCE, writer);
        });
        assertEquals(RESIDUE, lookup(root, TASK).state());
    }
}
