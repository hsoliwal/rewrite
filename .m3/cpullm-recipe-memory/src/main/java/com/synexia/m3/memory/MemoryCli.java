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
            case "replay", "adapt" -> {
                count(args, 5);
                String source = read(args[4]);
                yield args[0].equals("replay") ? memory.replay(args[2], args[3], source)
                        : memory.adapt(args[2], args[3], source);
            }
            default -> throw new IllegalArgumentException("Unknown operation");
        };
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
