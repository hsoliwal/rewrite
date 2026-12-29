<!-- SPDX-License-Identifier: Apache-2.0 -->
# Reuse a verified recipe instead of regenerating a patch

CpuLLM can carry procedural state outside the prompt: a recipe ID, the inputs that make it applicable, its required checks, and the receipt that records what happened. A model proposal starts as a candidate, not as a trusted transformation.

1. Search an index by fuzzy aliases and multiple exact facets (for example language, goal and scope). Treat the ranking as a shortlist, never as permission or proof.
2. Bind a reviewed choice to the exact recipe version, source, configuration and contract. Select its prerequisites and its independent verification step using the existing serial recipe planner. A plan is not a passed check.
3. Use a fresh dry-run report directory and validate the resulting edit against the approved scope. Compile, run the behavior test and check the no-change fixed point.
4. Keep accepted, refused and superseded attempts separately. Later, revalidate the receipt and its input pins before reuse. On drift, hold or requalify. Do not replay a patch simply because the next request has similar words.

## Synthetic witness

An exact selection retained **remove-import → prove-import**, with the unrelated ordering step left out. The [stock OpenRewrite recipe](https://docs.openrewrite.org/recipes/java/removeunusedimports) ran through Maven 5.23.1 on a disposable Java example. Fresh dry run reported the unused import; apply yielded the expected bytes; a fresh dry run made no changes; JUnit passed. A behavior mutation failed the same test. Two new Python processes, including optimized mode, reused the verified result without running OpenRewrite again. A byte change in the input or receipt refused reuse.

[Receipt](SYNTHETIC-REPLAY-RECEIPT.json) · [Verification scope](VERIFICATION.txt) · [OpenRewrite recipe composition](https://docs.openrewrite.org/reference/yaml-format-reference). This is a public proof handoff only. The canonical authoring, index and planner stay with their owners. The public fork introduces no production engine, dependency, workflow or API. No model was called; this does not measure tokens/GPU savings or demonstrate model training.
