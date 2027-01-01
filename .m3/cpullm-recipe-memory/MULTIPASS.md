<!-- SPDX-License-Identifier: Apache-2.0 -->
# Return evidence from one recipe pass to the next

**Serial Construction → Parallel Orchestration → Independent Verification → Serial Join → Knowledge Return**

A recipe step may have many observations. It can also share an identical
log fragment with another step. Keep both locations and do the extraction
once. A new observation updates the current view. Earlier evidence remains
addressable through the receipt chain.

## Run the three passes

From this module, use the [queue walkthrough](README.md#try-the-queue-repair)
to prepare JDK 21, Maven dependencies and the `memory` shell function.
Use a fresh store. The reports are synthetic observations of the queue
problem. They do not constitute a review.

```sh
store=$(mktemp -d)
memory record "$store" examples/proposal.json examples/before.txt examples/after.txt
memory summarize "$store" examples/summary-passes.json > "$store/reports.json"
```

The CLI writes one JSON array to stdout. Treat this output as private. It
contains anchors and excerpts. The store writes digest-only references,
step IDs, controlled signal words and lineage into `knowledge/`. Keep the
source reports separately. Restarting with the same receipt and sources
can recover the same summary identity even with an empty memory window.

| Pass | Input | Expected checks |
| --- | --- | --- |
| 1 | Type and method reports | Two steps. ERROR and NOT_RUN stay visible alongside PASS |
| 2 | Changed method report | Reuse the type excerpt. Only method changes. Earlier signals remain in observed |
| 3 | Identical retry | No extraction. Same receipt as pass 2. Current signals contain only PASS |

The fixture spells migration as `migraiton`. The first match points to the
type step. All, any and excluded tags filter results without supplying a
lexical vote to every sibling. A leaf's `matchedTags` lists the required
tags and the matching alternatives from the query. For example, searching
for `migration java` can find a heading containing only `migration`. A
different leaf containing `java` does not make the heading's inherited
`java` tag a match. Require that tag explicitly to filter and explain it.

Search covers anchors, extracts and the controlled signal vocabulary.
Use `boundary.heading`, `boundary.java`,
`boundary.step`, `boundary.diagnostic`, `boundary.log`, `boundary.text`
or `boundary.continuation` for structural queries. The boundary namespace
is reserved. Search results have no execution authority.

## Supply the next pass

* Supply the move ID and independent SHA-256 pins over exact UTF-8 bytes for
  **every** step ID. Do not normalize line endings. Source offsets use Java
  UTF-16 units and half-open ranges. Physical lines start at one.
* Start with an empty previous ID. For a separate invocation, use a prior
  receipt for the same move or its immediate parent and supply full sources.
  Within a batch, `"previous": "last"` allows sparse overrides on the same
  move. Supply only the changed sources and all current pins. An empty
  sources object rechecks the previous reports.
* A run retains the previous observation set and identifies changed,
  transitively affected and removed steps. Each step reports its distinct
  prerequisite closure in execution order. The adverse count includes
  warnings and errors across that closure. A shared ancestor contributes once.
* A repeated receipt can equal the requested previous ID in the response.
  The stored receipt keeps its original predecessor. Changing review
  evidence changes the receipt, even on a full cache hit.
* The caller controls evidence custody, serialization and retention.
  Source membership and completeness can be checked mechanically. Trust
  still comes from independent reviewers of the exact move. PASS in a log
  cannot promote a move. ERROR in a quote cannot veto it.

## Execution and bounds

1. Freeze the move roster in topological order. Use fixed anchored regex
   profiles to cut lossless chunks. Split long lines between code points
   without separating CRLF. The boundary classifier is a navigation aid.
2. Schedule one extractor per missing content digest. Workers see one
   fragment each. Extract up to 160 UTF-16 units near the strongest signal.
   Adverse, uncertain and positive observations have decreasing priority.
3. Verify every reference against the pinned source, including cache hits.
   A separate full-source scanner retains words spanning a cut. The ASCII
   vocabulary is PASS, PASSED, FAIL, FAILED, ERROR, BLOCKED, WARN, WARNING,
   UNKNOWN and NOT_RUN. Each occurrence keeps its absolute position.
4. Join checked leaves in recipe order and build a step focus and a closure
   count. The host can inspect both current and accumulated signals. An
   incomplete pass publishes neither its slots nor its receipt.
5. Commit one immutable receipt per distinct transition. Refresh bounded
   slots in encounter order. `computed` counts distinct cold extractions.
   `reused` counts all remaining occurrences, including within-pass repeats.
   Verification and query projection still run. A failed later pass does
   not roll back earlier complete passes in the same batch.

Use one `RecipeSummaries` instance for an in-process window. The CLI keeps
one window per batch. Workers are capped by the available processors and
the requested limit of 1–64. A pass permits 1–4096 slots, 32–8192 UTF-16
units per chunk, 4096 chunks, 16,384 signal occurrences and 1,048,576
UTF-16 units overall. A batch permits 64 passes and 4,194,304 expanded
units. The CLI's existing 8 MiB file limit also applies. A complete roster
requires nonblank text for every step. Use a host-generated NOT_RUN record
when that is the actual observation.
