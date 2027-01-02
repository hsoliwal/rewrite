<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persisted task-journal recovery

Each task journal consists of finite correction chains. A correction names a
predecessor in the same task, context and input. Unknown predecessors, duplicate
successors, repeated attempts and cycles invalidate the journal. The reader
visits every chain from its current end, including when a disconnected cycle
would otherwise disappear and produce a false `MISS`.

Predecessor validation reads the journal without editing it. Each lookup first acquires a local task lock. A first lookup creates an empty `recovery/<task>/task.lock` even on a miss. When a recovery receipt is pending, the recorder can finish the interrupted publication before lookup. Retain the receipt on failure and retry busy tasks. Use a writable local filesystem with file locking. See [the recovery contract](README.md).

Verified-parent retrieval uses one advisory fuzzy index over the verified roster. It preserves score ordering and the zero-score fallback. Lexical relevance cannot authorize replay. Independent evidence and the trusted local writer remain required.

## Combining independent records

Independent writers can start two different attempts for the same task,
context and input in separate stores. Combining the records would leave two
active attempts for that binding. A digest determines ordering only. It cannot
decide between them. The reader refuses the ambiguous task with an I/O error
before selecting an attempt or asking for another proposal. Retain both source
stores and reconcile the competing records explicitly in a separate store.
An identical move with two contrary reviews still resolves to `BLOCKED`.

Different inputs or contexts remain independent. The verified-parent path
builds one advisory fuzzy index over the verified attempts, keeping the
previous score ordering and zero-score fallback. No score authorizes replay.

## Recovery and evidence

Task lookup takes an exclusive local lock. It may create a lock file even for
an unknown task. Recovery completes a previously published checked receipt
before ordinary lookup. Validation leaves the journal itself unchanged. Use
a trusted local writer and keep review evidence accessible. See the
[verification boundary](README.md#verification-boundary) for interruption
and storage limits.

`TaskJournalIntegrityTest` checks malformed histories, a valid chain and an
empty store. `TaskConvergenceTest` checks independent journals, contradictory
reviews, cross-binding corrections and a roster larger than the result limit.
`RecoveryTest` interrupts real child processes and checks the next lookup.
