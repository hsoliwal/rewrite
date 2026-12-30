<!-- SPDX-FileCopyrightText: 2026 Hitesh Soliwal and Contributors to the Synexia Project -->
<!-- SPDX-License-Identifier: Apache-2.0 -->
# Recipe discovery and procedural memory (candidate exchange v1)

A model should not regenerate a transformation that has already been captured and
qualified. This is a **procedural retrieval layer**, not a trained model or an
execution engine. A recipe's executable implementation remains the authority;
the index points to it without loading or applying an untrusted recipe.

## Reuse the existing owners

* OpenRewrite's `RecipeDescriptor` already exposes name, display name,
  description, multiple tags and the ordered list of child descriptors.
  Capture these descriptors from a trusted, explicitly selected environment.
* The existing bootstrap Maven crate and OpenRewrite runtime remain unchanged.
  This additive index creates no independent parser, execution scheduler or
  language-model runtime. The version here is the crate's existing 8.17.1.
* Exact source revision, artifact SHA-256, configured invocation SHA-256 and
  contract SHA-256 are mandatory supplied identity fields. The producer must
  actually hash the artifact and canonical configured invocation, including
  options and preconditions. Descriptor names alone cannot establish equivalence.
  The index does not infer these hashes or claim to verify caller provenance.

## CPU-first multipass lifecycle

1. Capture descriptors and their **ordered occurrence graph**, indexing recipe
   category names, tags, names, display labels and descriptions. Duplicate
   recipe classes in a composite retain distinct occurrence addresses.
2. Search exact category (or descendants) and all required tags, then intersect
   exact and bounded one-edit lexical token postings. Exact matches outrank
   approximate matches; stable occurrence keys break ties. This is lexical
   discovery, not semantic equivalence. No model is required.
3. Freeze a reviewed invocation plan, including independently declared
   dependency/read-write edges, option values, preconditions, lifecycle phases,
   input tree and contract. The descriptor tree is a projection, not a complete
   executable DAG or a proof that siblings may run concurrently.
4. Execute the original OpenRewrite recipe under its canonical Maven runtime.
   Isolate candidate changes; compile, lint, run affected unit/differential
   tests, compare contracts, verify second-run fixed point and reject drift.
   Serial construction, parallel orchestration only for proven independent work,
   and serial evidence admission remain separate.
5. Preserve the original recipe/artifact and qualified evidence in version
   control. Append a canonical receipt for PASS, HOLD or FAIL; do not erase
   failed attempts. An exact prior PASS is a replay candidate only when the
   selected occurrence closure, source inputs, toolchain and policy still match.
   Revalidate evidence outside the index; no match grants execution authority.
6. Accumulate new candidate packs by exact occurrence-key union. Conflicts fail
   closed; repeat packs are idempotent. Restore exact canonical bytes after
   restart. An unrelated new pack changes the global catalogue root but not a
   previous occurrence's closure root. The next pass can therefore retrieve
   existing evidence without re-generating the procedure.

## Usage

```java
var index = M3RecipeDiscoveryIndex.capture(identity, reviewedRecipe.getDescriptor());
var candidates = index.search("inventry", "com.synexia",
                               Set.of("m3", "read-only"), 10);
var joined = M3RecipeDiscoveryIndex.accumulate(List.of(previousIndex, index));
var restored = M3RecipeDiscoveryIndex.restore(joined.snapshot());
var key = new M3RecipeDiscoveryIndex.ReplayKey(
    restored.closureRoot(selectedOccurrenceKey), selectedOccurrenceKey,
    sourceInputSha256, toolchainSha256, policySha256);
```

Each snapshot and receipt is a versioned length-framed UTF-8 blob. Store exact
bytes in the existing authorized catalogue or content-addressed store, together
with source and checksums. Names, descriptions and tags are metadata, not
instructions. Reject untrusted executable inputs and never publish private
source or raw model prompts as part of a public catalogue. A receipt's claimed
PASS must be authenticated and independently validated by the consuming gate.

## Bounds and explicit holds

Maximum 8,192 occurrences, 64 depth, 65,536 vocabulary entries, 12 query terms,
bounded text/snapshot bytes. One-edit distance counts UTF-16 units, not grapheme
clusters. Fuzzy vocabulary traversal has linear worst-case cost, while exact
postings use a map; no throughput savings or neural inference claim is made.
This projection does not evaluate full OpenRewrite options, newer descriptor
preconditions or recipe scanning/generation order. Cross-project canonical DAG
integration and live CPULLM selection, installed product and hosted CI remain
separate qualification tasks.

A receipt occurrence starts at index zero. Each child ordinal uses canonical
decimal digits without leading zeroes. Selecting child i requires room for
that child and its i preceding siblings. Including the root, the path must
fit the same depth and node limits as the ordered descriptor tree. For
example, `0.8189.0` fits exactly. The path `0.8190.0` exceeds the limit.
A plausible address still requires a separate check against the actual tree.

Search validates category and tag text for every query. A nonblank query
with no lexical tokens returns no results after those checks.

Run the existing crate:

```sh
mvn -f .m3/openrewrite-recipes/pom.xml test
```

## Local verification

On the exact fork baseline `294cb4f5168ece0ab46a0483b8301f2fafdc2c5a`,
the unchanged existing Maven crate with JDK 21 and OpenRewrite 8.17.1
executed **9 tests, zero failures, zero errors, zero skipped**, including six
new discovery-memory tests and three existing bootstrap tests. The suite
includes 16,129 exhaustive independent edit-distance comparisons on binary
strings of length 0–6, exact/fuzzy multi-tag discovery, ordered repeated
descriptors, conflict/refusal and canonical snapshot/receipt restore, plus a
real OpenRewrite inventory run and fixed-point rerun followed by filesystem
receipt recall and changed-input refusal. The actual recipe fixture is
read-only; it is not evidence for a mutation's production behavior.
