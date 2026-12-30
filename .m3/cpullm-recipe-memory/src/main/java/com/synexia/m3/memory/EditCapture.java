// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Records an edit as a candidate plan or as non-executable evidence. The host owns
 * the source files and serializes calls with reviews and replay on the same store.
 */
public final class EditCapture {
    private final RecipeMemory memory;
    private final Path moves;
    private final Path residues;

    /** A reason for keeping an edit outside the executable move index. */
    public enum Reason { NO_CHANGE, UNSUPPORTED_EDIT, MISSING_ATTRIBUTION, CONFLICT, INVALID_SOURCE, LIMIT }

    /** A source-free, immutable counterexample. Its ID can never be reviewed as a move. */
    public record Residue(RecipePlan.Metadata metadata, String input, String output, Reason reason) {}

    /** A move with its current review state or a RESIDUE with its reason. */
    public record Result(String id, String state, String check) {}

    /** Open the same local store used for explicit plans. */
    public EditCapture(Path root) {
        memory = new RecipeMemory(root);
        moves = root.resolve("moves");
        residues = root.resolve("residues");
    }

    /**
     * Infer supported operations from one Java edit. The normal recording gate
     * checks the proposal on the original source, including an independent second pass.
     * Existing review state for an identical full move is retained.
     */
    public Result capture(RecipePlan.Metadata metadata, String before, String after) throws IOException {
        return capture(metadata, before, after, item -> Ledger.append(item instanceof Residue ? residues : moves, item));
    }

    Result capture(RecipePlan.Metadata metadata, String before, String after, Recovery.Store store) throws IOException {
        if (!metadata.parent().isEmpty()) {
            memory.get(metadata.parent());
        }
        RecipePlan plan;
        try {
            plan = JavaEditInference.infer(metadata, before, after);
        } catch (JavaEditInference.Unresolved unresolved) {
            var evidence = new Residue(metadata, Ledger.digest(before), Ledger.digest(after), unresolved.reason());
            return new Result(store.save(evidence), "RESIDUE", unresolved.reason().name());
        }
        String id = memory.record(plan, before, after, store);
        return new Result(id, memory.state(id).name(), memory.get(id).check().name());
    }

    /** Read one residue by immutable ID with a digest check. */
    public Residue residue(String id) throws IOException {
        return Ledger.read(residues, id, Residue.class);
    }

    /** Search unsupported edits by intent, reason and tags without exposing them to replay. */
    public List<RecipeIndex.Hit> residues(RecipeIndex.Query query) throws IOException {
        var documents = new ArrayList<RecipeIndex.Document>();
        for (String id : Ledger.ids(residues)) {
            Residue value = residue(id);
            String text = value.metadata().summary() + " " + value.reason();
            documents.add(new RecipeIndex.Document(id, text, value.metadata().tags()));
        }
        return new RecipeIndex(documents).search(query);
    }
}
