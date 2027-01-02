// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Local process-interruption recovery for task submissions. One published receipt
 * contains the checked ledger object and its task binding, never the Java files.
 * Ordinary review and final source installation remain host responsibilities.
 */
final class Recovery {
    private static final System.Logger LOG = System.getLogger(Recovery.class.getName());
    private static final Set<Path> LOCKED = ConcurrentHashMap.newKeySet();
    private final Path root;
    private final Consumer<Stage> progress;

    enum Stage { PREPARED, PUBLISHED, LINKED }

    interface Store {
        String save(Object attempt) throws IOException;
    }

    interface Proposal {
        EditCapture.Result record(Store store) throws IOException;
    }

    interface Binding {
        void link(String task, String context, String input, String id, boolean residue, String previous)
                throws IOException;
    }

    interface Operation<T> {
        T run() throws IOException;
    }

    private record Receipt(String task, String id, boolean residue, byte[] data) {}
    private record Payload(boolean residue, String context, String input, String parent, Object value) {}

    Recovery(Path root, Consumer<Stage> progress) {
        this.root = root;
        this.progress = progress;
    }

    /** An overlapping host must retry this request instead of interpreting a race as a miss. */
    <T> T locked(String task, Binding binding, Operation<T> operation) throws IOException {
        RecipePlan.requireDigest(task);
        Path directory = root.resolve("recovery").resolve(task);
        Files.createDirectories(directory);
        // A second local channel closing can drop process-scoped locks on some filesystems.
        Path key = directory.toRealPath();
        if (!LOCKED.add(key)) {
            throw new IOException("Task busy");
        }
        try (var channel = FileChannel.open(directory.resolve("task.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            if (lock == null) {
                throw new IOException("Task busy");
            }
            resume(task, directory, binding);
            return operation.run();
        } catch (OverlappingFileLockException busy) {
            throw new IOException("Task busy", busy);
        } finally {
            LOCKED.remove(key);
        }
    }

    String commit(String task, String context, String input, Object object, Binding binding) throws IOException {
        Payload item = payload(object);
        if (!context.equals(item.context()) || !input.equals(item.input())) {
            throw new IllegalArgumentException("Submission binding mismatch");
        }
        Path directory = root.resolve("recovery").resolve(task);
        byte[] data = Ledger.JSON.writeValueAsBytes(object);
        Receipt receipt = new Receipt(task, Ledger.digest(data), item.residue(), data);
        String key = Ledger.append(directory, receipt);
        signal(Stage.PREPARED);
        finish(directory, key, receipt, item, binding);
        return receipt.id();
    }

    private void resume(String task, Path directory, Binding binding) throws IOException {
        var keys = Ledger.ids(directory);
        if (keys.isEmpty()) {
            return;
        }
        if (keys.size() != 1) {
            throw new IOException("Ambiguous recovery receipts");
        }
        String key = keys.getFirst();
        Receipt receipt = Ledger.read(directory, key, Receipt.class);
        if (!task.equals(receipt.task()) || !receipt.id().equals(Ledger.digest(receipt.data()))) {
            throw new IOException("Corrupt recovery receipt");
        }
        Object value = receipt.residue() ? Ledger.JSON.readValue(receipt.data(), EditCapture.Residue.class)
                : Ledger.JSON.readValue(receipt.data(), RecipeMemory.Move.class);
        if (!java.util.Arrays.equals(receipt.data(), Ledger.JSON.writeValueAsBytes(value))) {
            throw new IOException("Noncanonical recovery payload");
        }
        finish(directory, key, receipt, payload(value), binding);
    }

    private void finish(Path directory, String key, Receipt receipt, Payload item, Binding binding)
            throws IOException {
        if (!item.parent().isEmpty()) {
            Ledger.read(root.resolve("moves"), item.parent(), RecipeMemory.Move.class);
        }
        Path target = root.resolve(item.residue() ? "residues" : "moves");
        if (!Ledger.append(target, item.value()).equals(receipt.id())) {
            throw new IOException("Unexpected object identity");
        }
        signal(Stage.PUBLISHED);
        binding.link(receipt.task(), item.context(), item.input(), receipt.id(), item.residue(), "");
        signal(Stage.LINKED);
        Files.delete(directory.resolve(key + ".json"));
    }

    private static Payload payload(Object attempt) {
        if (attempt instanceof EditCapture.Residue r) {
            return new Payload(true, r.metadata().context(), r.input(), r.metadata().parent(), r);
        }
        if (attempt instanceof RecipeMemory.Move m) {
            return new Payload(false, m.plan().context(), m.input(), m.plan().parent(), m);
        }
        throw new IllegalArgumentException("Expected a move or residue");
    }

    private void signal(Stage stage) {
        LOG.log(System.Logger.Level.DEBUG, "task commit {0}", stage);
        progress.accept(stage);
    }
}
