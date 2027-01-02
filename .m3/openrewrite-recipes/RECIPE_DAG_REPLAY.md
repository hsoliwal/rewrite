<!-- SPDX-License-Identifier: Apache-2.0 -->
# Record, find and replay a configured recipe DAG

The [discovery catalogue](RECIPE_MEMORY.md) retains OpenRewrite descriptor
occurrences and receipts. A RecipePlan adds the configured steps and dependency
edges needed to run a selected procedure again. RecipeReplay checks one
in-memory source with the existing Java 21 and OpenRewrite 8.17.1 runtime.
No files are written. The caller stores the plan and supplies trust separately.

## Record a move

```java
var steps = List.of(
    new RecipePlan.Step("rename", "org.openrewrite.text.FindAndReplace",
            List.of(), Map.of("find", "old", "replace", "new")));
var plan = RecipePlan.capture(RecipePlan.sha256("old"), contextDigest,
        RecipePlan.sha256("new"), steps);
String privatePayload = plan.wire();
String candidateId = plan.id();
```

An id names an occurrence. Repeated uses of the same recipe class retain
different option values. The lowest ready id runs first. Declare dependencies
for every order-sensitive pair. Edges order edits on one source and shared
prerequisites run once per pass. The [diamond fixture](src/test/resources/diamond.or1)
expands old into two words, changes each word, and joins the result into done.
The expected output comes from a reviewed example or an independent oracle.

## Find a stored plan

```java
var registry = Map.<String, RecipeReplay.Factory>of(
    FindAndReplace.class.getName(), options -> {
        if (!options.keySet().equals(Set.of("find", "replace")) || options.get("find").isEmpty())
            throw new IllegalArgumentException();
        return new FindAndReplace(options.get("find"), options.get("replace"),
                                  false, true, null, null, null);
    });
var runner = new RecipeReplay(registry);
var snapshot = runner.describe(plan, revision, artifactDigest, contractDigest);
var restored = M3RecipeDiscoveryIndex.restore(snapshot.snapshot());
var hits = new RecipeIndex(restored).search("replcae", Set.of(), Set.of(), Set.of(), 5);
String selectedPlanId = restored.nodes().get(hits.getFirst().ordinal()).identity().invocationSha256();
```

Only describe plans already reviewed for the host registry. This calls the
trusted factories and reads descriptors. Search uses a disposable index over
that snapshot. The three sets select all required tags, any alternative and
excluded tags, respectively. Exact tags are trimmed and case folded before
filtering. A blank query can browse by positive tags. Names, display labels
and tags score 1000 per term, descriptions 800. A single verified insertion,
deletion, substitution or adjacent transposition costs 250 for alphabetic
ASCII words of length 4 to 48. Every term must match. The index stores at most
one deletion per character per distinct eligible token. Use the original
catalogue search for hierarchical category selection. Ordinals are local to
one snapshot. Persist occurrence keys and digests.

## Check an independently selected plan

```java
var reviewed = RecipePlan.read(privatePayload, independentlyPinnedPlanId);
String text = runner.check(reviewed, currentContextDigest, "old",
    s -> PlainText.builder().sourcePath(Path.of("example.txt")).text(s).build());
```

The host pins the plan and current context separately. Bind the target path,
classpath, recipe artifact, factory options, parser, policy and preconditions
into that context. Register only reviewed side-effect-free factories with
strict option schemas. A search score never authorizes execution. A hash
alone does not authenticate its producer. Keep options private. Base64 is
reversible. The runtime assumes a trusted, fresh, lossless parser and trusted
recipes. It provides no sandbox for arbitrary plugins.

The runner rejects unknown registrations, stale inputs, unexpected output,
source-set changes, moved paths and further edits on a fresh second pass.
Use the normal independent compilation, test, review and promotion gates
before accepting source changes. Multi-file writes, dynamic class loading,
model invocation and automatic acceptance are outside this receiver.

## OR1 transport and verification

ASCII, LF including final LF, tab-separated fields. The header contains OR1,
input UTF-8 SHA-256, context SHA-256 and expected output UTF-8 SHA-256. Each
row contains id, fully qualified recipe name, sorted comma-separated
prerequisite ids and sorted comma-separated key:value options. Encode values
as unpadded URL-safe Base64 of UTF-8. Empty lists occupy empty fields.
Canonical parsing rejects duplicates, reordered steps, cycles and missing
ids. Limits are 1 MiB, 128 steps, 1024 edges, 32 string options per step
and 4096 Unicode code points per value. Preserve LF when transferring bytes.

Run `mvn -B -ntp -fae -f .m3/openrewrite-recipes/pom.xml clean verify`.
[Replay tests](src/test/java/com/synexia/m3/recall/RecipeReplayTest.java)
exercise a Java type change, option round trips, reloaded discovery,
fixed points and negative cases. This addition builds on fork PR #34.

## Required edits

Choose `RecipeReplay.checkEach` when every recorded occurrence promises an
actual source-text edit (not merely rendered diagnostic markers). A type rename can succeed while a stale method matcher does
nothing. A final digest of that partial change alone cannot distinguish
this failure. The strict runner rejects it and reports the occurrence ID.
It prints edits using the existing OpenRewrite marker-suppressed printer, preserving
real source bytes including literal marker-like text. It refuses a marker-only step,
reparses only source text after each edit for fresh attribution, checks the final
source digest, then requires every step to abstain on the final source. It also
refuses parser output where diagnostic rendering masquerades as input text.
The host must bind this revised policy into its provider revision when caching
results; a prior rendered-marker digest is not a strict source-edit receipt.

Use `check` for composite semantics such as conditional steps or markers
shared within a pass. It continues to validate the final result as a whole.
Both paths use the same plan, option checks and trusted factory registry.
A visible edit alone cannot establish that an intended behavior was fixed.
Keep an independent test for the original defect.
