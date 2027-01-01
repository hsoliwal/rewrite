// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Opt-in, trusted-host admission boundary for the existing task and recipe ledger.
 * Pins are deployment inputs, not model output. Digests bind data, not authority.
 */
public final class TaskAuthority {
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    private final Path root;
    private final Recovery recovery;

    /** Open the existing store; the host must protect it and serialize reviews. */
    public TaskAuthority(Path root) {
        this.root = root;
        recovery = new Recovery(root, ignored -> {});
    }

    /** Explicitly withdrawn authority is never executable. */
    public enum State { ACTIVE, WITHDRAWN }

    /** Current authority snapshot and monotonic publication epoch, supplied by the host. */
    public record Pin(String authority, String scope, long revision, long epoch,
                      String snapshotSha256, State state) {
        public Pin {
            if (!LABEL.matcher(authority).matches() || !LABEL.matcher(scope).matches()
                    || revision <= 0 || epoch <= 0 || state == null) {
                throw new IllegalArgumentException("Invalid authority pin");
            }
            RecipePlan.requireDigest(snapshotSha256);
        }
    }

    /** Scoped binding used by the existing proposal and review pipeline. */
    public record Binding(String task, String context, String pinSha256) {}

    private record Publication(String task, Pin pin, String previous) {}
    private record Entry(String id, Publication publication) {}

    /** Publish a validated host pin and matching raw snapshot, never a model-selected pin. */
    public String publish(String task, Pin pin, byte[] snapshot) throws IOException {
        if (!Ledger.digest(snapshot).equals(pin.snapshotSha256())) {
            throw new IllegalArgumentException("Authority snapshot mismatch");
        }
        return locked(task, () -> {
            var history = history(task);
            String previous = "";
            if (!history.isEmpty()) {
                Entry current = history.getLast();
                if (current.publication().pin().equals(pin)) return current.id();
                transition(current.publication().pin(), pin);
                previous = current.id();
            }
            return Ledger.append(directory(task), new Publication(task, pin, previous));
        });
    }

    /** Return only a current active binding; no fallback to stale or lexical evidence. */
    public Binding binding(String task, Pin pin, String context) throws IOException {
        return locked(task, () -> active(task, pin, context));
    }

    /** Replay the exact current, independently reviewed attempt. No source write occurs. */
    public RecipeMemory.Result replay(String task, Pin pin, String context, String source) throws IOException {
        return locked(task, () -> {
            Binding b = active(task, pin, context);
            var decision = new TaskMemory(root).resolve(b.task(), b.context(), Ledger.digest(source), "");
            if (decision.state() != TaskMemory.Action.VERIFIED) {
                throw new IllegalStateException("No verified current attempt");
            }
            return new RecipeMemory(root).replay(decision.id(), b.context(), source);
        });
    }

    /** Look up the current scoped task through the existing TaskMemory owner. */
    public TaskMemory.Decision resolve(String task, Pin pin, String context, String input, String text)
            throws IOException {
        return locked(task, () -> {
            Binding b = active(task, pin, context);
            return new TaskMemory(root).resolve(b.task(), b.context(), input, text);
        });
    }

    /** Submit via the existing CLI and recovery transaction while the authority is locked. */
    Object submit(String task, Pin pin, String context, String command, String input,
                  String proposal, String source, String expected) throws IOException {
        if (!List.of("task-record", "task-capture").contains(command)) {
            throw new IllegalArgumentException("Unsupported task submission");
        }
        return locked(task, () -> {
            Binding b = active(task, pin, context);
            return MemoryCli.execute(command, root.toString(), b.task(), b.context(), input,
                    proposal, source, expected);
        });
    }

    /** Explicit as-of inventory only; it grants no replay access or current authority. */
    public Map<String, Object> asOf(String task, Pin pin) throws IOException {
        return locked(task, () -> {
            var entries = history(task);
            for (Entry e : entries) {
                if (e.publication().pin().equals(pin)) {
                    return Map.of("pin", pin, "publication", e.id(), "historical", true, "authorized", false);
                }
            }
            throw new IOException("Unknown historical pin");
        });
    }

    private Binding active(String task, Pin pin, String context) throws IOException {
        if (context.isBlank()) throw new IllegalArgumentException("Host context required");
        var entries = history(task);
        if (entries.isEmpty() || !entries.getLast().publication().pin().equals(pin)
                || pin.state() != State.ACTIVE) {
            throw new IOException("Missing, stale or withdrawn authority");
        }
        String id = entries.getLast().id();
        // Publication identity is part of BOTH task and plan identity. Fresh
        // captures cannot inherit an old globally verified recipe ID.
        return new Binding(Ledger.digest("authority-task:" + task + ":" + id),
                "authority:" + Ledger.digest(context) + ":" + id, id);
    }

    private Path directory(String task) {
        RecipePlan.requireDigest(task);
        return root.resolve("authority").resolve(task);
    }

    private <T> T locked(String task, Recovery.Operation<T> operation) throws IOException {
        RecipePlan.requireDigest(task);
        return recovery.locked(Ledger.digest("authority-lock:" + task),
                (a, b, c, d, e, f) -> { throw new IOException("Unexpected authority recovery receipt"); }, operation);
    }

    private List<Entry> history(String task) throws IOException {
        Path directory = directory(task);
        var entries = new ArrayList<Entry>();
        for (String id : Ledger.ids(directory)) {
            Publication value = Ledger.read(directory, id, Publication.class);
            if (!task.equals(value.task())) throw new IOException("Foreign authority task");
            entries.add(new Entry(id, value));
        }
        entries.sort(Comparator.comparingLong(e -> e.publication().pin().epoch()));
        Entry previous = null;
        for (Entry current : entries) {
            String parent = previous == null ? "" : previous.id();
            if (!parent.equals(current.publication().previous())) {
                throw new IOException("Broken authority history");
            }
            if (previous != null) transition(previous.publication().pin(), current.publication().pin());
            previous = current;
        }
        return entries;
    }

    private static void transition(Pin old, Pin next) {
        if (!old.authority().equals(next.authority()) || !old.scope().equals(next.scope())
                || next.epoch() <= old.epoch() || next.revision() < old.revision()
                || (next.revision() == old.revision()
                    && (old.state() != State.ACTIVE || next.state() != State.WITHDRAWN))) {
            throw new IllegalArgumentException("Authority revision conflict or rollback");
        }
    }
}
