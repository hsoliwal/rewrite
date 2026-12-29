<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persisted task-journal recovery

A task attempt references its predecessor within the same task journal. A valid predecessor roster is a finite collection of chains. Unknown predecessors, duplicate successors, repeated attempts and cycles must refuse recovery; a corrupt journal is not an absent task. In particular, a disconnected cycle must not disappear from the active frontier and trigger a new model request.

Recovery is read-only. The existing single trusted writer, content-addressed ledger and independent evidence rules remain controlling. This change does not claim authentication of a hostile store, atomicity of two separate appends, or recovery from deletion. Explicit reconciliation of an interrupted move/link append remains required. The verified-parent retrieval path uses one advisory fuzzy index over the current verified roster, keeping legacy score ordering and zero-score fallback; no lexical result grants replay authority.

The native `TaskJournalIntegrityTest` exercises the real filesystem-backed ledger with synthetic malformed envelopes, a valid predecessor chain and empty history. The existing module tests remain controlling. No model invocation is necessary for recovery validation.
