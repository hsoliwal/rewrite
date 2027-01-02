<!-- SPDX-License-Identifier: Apache-2.0 -->
# Procedural recipe memory: public receiver qualification

A model may propose a move; an independently verified recipe makes the move repeatable. Recall a candidate mechanically before regenerating it. **Fuzzy to find; exact to run.** Procedural memory may persist across invocations; this is not a change to model weights or proof of general intelligence.

This fork already owns public OpenRewrite execution and the isolated `openrewrite-recipes` bootstrap. Retain the existing canonical source custody, recipe catalogue, evidence stores and DAG authorities. Do not copy private prompts, receipts, engine sources or catalogue data into this fork. This addition is a synthetic receiver test, not a new production ledger, recipe implementation, plugin or scheduler.

## Contract
- The receiving host supplies a permitted scope, exact recipe implementation/options/runtime identities, observed source and postimage hashes, ordered prerequisite record identities, and independent gate results. A name, tag, fuzzy match, hash-shaped string, model confidence or stored status cannot confer permission.
- Search only the admitted scope; intersect required tags and score distinct normalized lexical terms from an inverted word/trigram index. Ranking is advisory. In the synthetic fixture the scope is a test input, not authenticated authorization.
- Keep proposal, qualified, failed and revoked occurrences distinct. Record digests refer to evidence held by the canonical owner. A failed result remains searchable for investigation, not replayable.
- Bind root selection to exact recipe, options, runtime, scope and preimage. Re-check all dependencies and each independent receipt; refuse drift, failed or revoked predecessors. The evidence roster visits each node once but retains ordered parent occurrences in each node. The canonical plan, not the roster, determines executable order.
- SERIAL CONSTRUCTION → PARALLEL ORCHESTRATION → SERIAL JOIN. Seal each dependent step serially; independent reads may be prepared together; join in declared dependency order and record residuals before continuing. The public test runs two dependent SDK steps serially; parallel scheduler equivalence is not claimed.
- Persist a bounded, deterministic **test snapshot** using exclusive file creation; restart from a host-pinned digest and recalculate the index. Reject malformed, duplicated, tampered or truncated snapshots. The test format is not a production wire schema or crash-atomic store. Canonical evidence and retention policy remain external.

## Worked synthetic example

An original Java fixture declares and invokes `alpha()` in `example.Probe`. Actual OpenRewrite 8.17.1 `org.openrewrite.java.ChangeMethodName` runs alpha → beta, then beta → gamma. Both declaration and call change; the string literal "alpha" stays unchanged. A separately stored proposal is refused. An independently verified record chain is written, reloaded, and replayed with new recipe instances in dependency order. Strict compilation of the final fixture and the `run()` method returning 7 are checked. A fresh rerun has no further edits. No LLM calls and no changes to product files.

The portable fixture also exercises multi-tag typo discovery, deterministic tie-breaking across insertion orders, exact source/recipe matching, missing dependencies, failed/proposed/revoked records, evidence-verifier refusal, duplicate-row and truncation refusal, no-overwrite publication, and scope filtering. A separate Java process reopens the prior file and recalls a known fictional receipt without a model.

## Reproduction

From the fork root with Java 21 and Maven:

```sh
mvn -B -f .m3/openrewrite-recipes/pom.xml clean test
mvn -B -f .m3/openrewrite-recipes/pom.xml -DargLine=-Xint test
```

The test-only files are independently authored Apache-2.0 fixtures; the existing OpenRewrite dependency and its notices remain unchanged. Existing descriptor/catalogue/YAML/visitor behavior, core build, POM, and production sources remain unchanged. No private donor implementation or source material is copied.

## Beyond the synthetic receiver

Production: reuse the canonical typed recipe and DAG owners, canonical append-only repair receipt history, existing indexed search and CPU multipass refinement. Bind recipe revisions, model proposal events, prior/superseding decisions, independent evidence, scope and dependencies before projection. Explicitly record failed or inconclusive attempts, invalidate reverse-dependency closure when a source changes, and retest current baselines. No automatic apply, merge, or release. Full fork/upstream history, production authorization and custody, SDK version matrix, large-catalogue recall/latency, crash recovery, provider integration and hosted CI are separate HOLD gates. A lexical match is not a verified transformation; a fixture PASS is not estate-wide qualification.
