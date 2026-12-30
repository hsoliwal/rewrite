<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persisted task-journal recovery

A task attempt references its predecessor within the same task journal. A valid predecessor roster is a finite collection of chains. Unknown predecessors, duplicate successors, repeated attempts and cycles must refuse recovery; a corrupt journal is not an absent task. In particular, a disconnected cycle must not disappear from the active frontier and trigger a new model request.

Predecessor validation reads the journal without editing it. Each lookup first acquires a local task lock. A first lookup creates an empty `recovery/<task>/task.lock` even on a miss. When a recovery receipt is pending, the recorder can finish the interrupted publication before lookup. Retain the receipt on failure and retry busy tasks. Use a writable local filesystem with file locking. See [the recovery contract](README.md).

Verified-parent retrieval uses one advisory fuzzy index over the verified roster. It preserves score ordering and the zero-score fallback. Lexical relevance cannot authorize replay. Independent evidence and the trusted local writer remain required.

The native `TaskJournalIntegrityTest` exercises the real filesystem-backed ledger with synthetic malformed envelopes, a valid predecessor chain and empty history. The existing module tests remain controlling. No model invocation is necessary for recovery validation.
