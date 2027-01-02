// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/** Single-command JSON transport. Caller supplies a dedicated store and serializes writes. */
public final class MemoryCli {
    private MemoryCli() {}

    /** Write exactly one JSON response on success. Keep raw source and parser errors out of diagnostics. */
    public static void main(String[] args) {
        try {
            System.out.write(Ledger.JSON.writeValueAsBytes(execute(args)));
            System.out.println();
        } catch (IOException | RuntimeException failure) {
            System.err.println("Recipe memory refused the request (" + failure.getClass().getSimpleName() + ")");
            System.exit(2);
        }
    }

    static Object execute(String... args) throws IOException {
        if (args.length < 3) {
            throw new IllegalArgumentException("Command, store and arguments required");
        }
        RecipeMemory memory = new RecipeMemory(Path.of(args[1]));
        return switch (args[0]) {
            case "root-publish", "root-binding", "root-lookup", "root-record", "root-capture",
                 "root-replay", "root-as-of" -> authority(args);
            case "summarize" -> {
                count(args, 3);
                yield Ledger.JSON.readValue(read(args[2]), RecipeSummaries.Batch.class).run(Path.of(args[1]));
            }
            case "patterns" -> {
                count(args, 3);
                yield new RecipePatterns(Path.of(args[1])).mine(
                        Ledger.JSON.readValue(read(args[2]), RecipePatterns.Selection.class));
            }
            case "instantiate" -> {
                count(args, 3);
                yield new RecipePatterns(Path.of(args[1])).instantiate(
                        Ledger.JSON.readValue(read(args[2]), RecipePatterns.Request.class));
            }
            case "step-query", "step-discover" -> {
                count(args, 3);
                var query = Ledger.JSON.readValue(read(args[2]), RecipeStepCatalogue.Query.class);
                var catalogue = new RecipeStepCatalogue(Path.of(args[1]));
                yield args[0].equals("step-query") ? catalogue.search(query) : catalogue.discover(query);
            }
            case "task-slice" -> {
                count(args, 8);
                var metadata = Ledger.JSON.readValue(read(args[4]), RecipePlan.Metadata.class);
                yield new TaskMemory(Path.of(args[1])).reuseSlice(
                        args[2], args[3], metadata, read(args[5]), args[6], args[7]);
            }
            case "task-lookup" -> {
                count(args, 6);
                yield new TaskMemory(Path.of(args[1])).resolve(args[2], args[3], args[4], args[5]);
            }
            case "task-bind" -> {
                count(args, 8);
                if (!Set.of("MOVE", "RESIDUE").contains(args[6])) {
                    throw new IllegalArgumentException("Unknown attempt kind");
                }
                new TaskMemory(Path.of(args[1])).bind(args[2], args[3], args[4], args[5],
                        args[6].equals("RESIDUE"), args[7]);
                yield Map.of("id", args[5]);
            }
            case "task-record", "task-capture" -> submit(args, memory);
            case "record", "record-bound" -> {
                int offset = args[0].equals("record") ? 2 : 4;
                count(args, offset + 3);
                RecipePlan proposal = Ledger.JSON.readValue(read(args[offset]), RecipePlan.class);
                String source = read(args[offset + 1]);
                if (offset == 4 && ((!args[2].isEmpty() && !args[2].equals(proposal.context()))
                        || (!args[3].isEmpty() && !args[3].equals(Ledger.digest(source))))) {
                    throw new IllegalArgumentException("Proposal binding mismatch");
                }
                String id = memory.record(proposal, source, read(args[offset + 2]));
                yield Map.of("id", id, "state", memory.state(id), "check", memory.get(id).check());
            }
            case "capture", "capture-bound" -> capture(args);
            case "residue" -> {
                count(args, 3);
                yield new EditCapture(Path.of(args[1])).residue(args[2]);
            }
            case "query", "residues" -> {
                count(args, 3);
                var query = Ledger.JSON.readValue(read(args[2]), RecipeIndex.Query.class);
                yield args[0].equals("query") ? memory.catalogue().search(query)
                        : new EditCapture(Path.of(args[1])).residues(query);
            }
            case "history" -> {
                count(args, 3);
                yield memory.history(args[2]);
            }
            case "review" -> {
                count(args, 3);
                var report = Ledger.JSON.readValue(read(args[2]), RecipeMemory.Review.class);
                yield Map.of("id", report.id(), "state", memory.review(report));
            }
            case "search" -> memory.catalogue().search(args[2],
                    Set.copyOf(Arrays.asList(args).subList(3, args.length)), 100);
            case "lookup" -> {
                if (args.length < 5) {
                    throw new IllegalArgumentException("Expected context, digest and query");
                }
                yield memory.catalogue().lookup(args[2], args[3], args[4],
                        Set.copyOf(Arrays.asList(args).subList(5, args.length)), 100);
            }
            case "preview" -> {
                count(args, 5);
                yield memory.preview(args[2], args[3], read(args[4]));
            }
            case "replay", "adapt" -> {
                count(args, 5);
                String source = read(args[4]);
                yield args[0].equals("replay") ? memory.replay(args[2], args[3], source)
                        : memory.adapt(args[2], args[3], source);
            }
            default -> throw new IllegalArgumentException("Unknown operation");
        };
    }

    private static Object authority(String[] args) throws IOException {
        if (args.length < 4) throw new IllegalArgumentException("Host pin required");
        var host = new TaskAuthority(Path.of(args[1]));
        var pin = Ledger.JSON.readValue(read(args[3]), TaskAuthority.Pin.class);
        return switch (args[0]) {
            case "root-publish" -> {
                count(args, 5);
                Path snapshot = Path.of(args[4]);
                if (!Files.isRegularFile(snapshot) || Files.size(snapshot) > 8L * 1024 * 1024) {
                    throw new IOException("Expected bounded authority snapshot");
                }
                yield Map.of("publication", host.publish(args[2], pin, Files.readAllBytes(snapshot)));
            }
            case "root-binding" -> {
                count(args, 5);
                yield host.binding(args[2], pin, args[4]);
            }
            case "root-lookup" -> {
                count(args, 7);
                yield host.resolve(args[2], pin, args[4], args[5], args[6]);
            }
            case "root-record", "root-capture" -> {
                count(args, 9);
                yield host.submit(args[2], pin, args[4], args[0].replace("root-", "task-"),
                        args[5], args[6], args[7], args[8]);
            }
            case "root-replay" -> {
                count(args, 6);
                yield host.replay(args[2], pin, args[4], read(args[5]));
            }
            case "root-as-of" -> {
                count(args, 4);
                yield host.asOf(args[2], pin);
            }
            default -> throw new IllegalArgumentException("Unknown authority operation");
        };
    }

    private static EditCapture.Result submit(String[] args, RecipeMemory memory) throws IOException {
        count(args, 8);
        var tasks = new TaskMemory(Path.of(args[1]));
        return tasks.submit(args[2], args[3], args[4], store -> propose(args, memory, store));
    }

    private static EditCapture.Result propose(String[] args, RecipeMemory memory, Recovery.Store store)
            throws IOException {
        String source = read(args[6]);
        if (!args[4].equals(Ledger.digest(source))) {
            throw new IllegalArgumentException("Source drift");
        }
        if (args[0].equals("task-capture")) {
            var meta = Ledger.JSON.readValue(read(args[5]), RecipePlan.Metadata.class);
            if (!args[3].equals(meta.context())) {
                throw new IllegalArgumentException("Context drift");
            }
            return new EditCapture(Path.of(args[1])).capture(meta, source, read(args[7]), store);
        }
        var plan = Ledger.JSON.readValue(read(args[5]), RecipePlan.class);
        if (!args[3].equals(plan.context())) {
            throw new IllegalArgumentException("Context drift");
        }
        String id = memory.record(plan, source, read(args[7]), store);
        return new EditCapture.Result(id, memory.state(id).name(), memory.get(id).check().name());
    }

    private static EditCapture.Result capture(String[] args) throws IOException {
        boolean bound = args[0].equals("capture-bound");
        int start = bound ? 4 : 2;
        count(args, start + 3);
        var meta = Ledger.JSON.readValue(read(args[start]), RecipePlan.Metadata.class);
        String source = read(args[start + 1]);
        if (bound && (!meta.context().equals(args[2]) || !Ledger.digest(source).equals(args[3]))) {
            throw new IllegalArgumentException("Edit binding mismatch");
        }
        return new EditCapture(Path.of(args[1])).capture(meta, source, read(args[start + 2]));
    }

    private static String read(String name) throws IOException {
        Path path = Path.of(name);
        if (!Files.isRegularFile(path) || Files.size(path) > 8L * 1024 * 1024) {
            throw new IOException("Expected a regular file up to 8 MiB");
        }
        return Files.readString(path);
    }

    private static void count(String[] args, int size) {
        if (args.length != size) {
            throw new IllegalArgumentException("Unexpected argument count");
        }
    }
}
