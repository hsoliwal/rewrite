# CpuLLM recipe memory

A client hands the recorder a Java before/after pair and the intent behind it.
The recorder can infer a plan or validate a supplied one.
It can ask for similar plans before spending another model call. A suggestion
is useful even when its old proof cannot travel to the next file.

## Contract

The unit of work is one UTF-8 Java compilation unit. The metadata identifies
the source, task, revision parent and environment. A supplied plan also
identifies the dependency graph. A move ID
binds that proposal to both file digests. The caller owns the context fingerprint
(build, toolchain, classpath, module, policy and target identity) and must
recompute it before reuse. The engine uses the JDK and its own parser classpath.
It never loads a recipe name as a class or writes to a source path.

1. Resolve the task key. Use text and hard tag filters for discovery. Keep score and review state separate.
2. For a verified hit with identical context and bytes, replay and check the result.
3. On a miss, inspect suggestions, capture an edit or refine an earlier plan. The
   recorder checks the OpenRewrite result against the proposed output and runs
   the entire graph again. A no-op step, a changed second pass or a different
   result prevents verification.
4. Record independent gate outcomes against the exact ID. A failure blocks that
   revision. Link corrections through the parent ID. A child starts with no proof.

## Walk through a task

A queue repair can match the words of the opposite change perfectly.
For example, the query `java.util.LinkedList peekFirst to getFirst` gives
the forward repair 1000/1000. The tokens contain both method names. Search
offers plans to inspect. Only the host knows which direction the user wants.

Use an opaque lowercase SHA-256 key for a stable, directional task and its
constraints. Reuse it when the wording changes but the intent stays the same.
Change it for a different behavior. Keep source and context as independent
bindings. The task journal stores a key, an attempt ID, its kind and its
predecessor. No request text or source is added to the journal.

| Current observation | Task decision | Next action |
| --- | --- | --- |
| No linked attempt for the request or verified parent | `MISS` | Inspect related catalogue hits or ask for an edit |
| Matching input awaiting checks | `CANDIDATE` | Reconstruct a preview and review it |
| Matching input with complete evidence | `VERIFIED` | Replay the explicit ID |
| File equals the verified output in the same context | `ALREADY_APPLIED` | Leave it alone |
| Same task with another source or context and a verified parent | `ADAPT` | Inspect the offered parents and select one explicitly |
| Rejected operation or failing review | `BLOCKED` | Inspect the failure before submitting a correction |
| No supported graph | `RESIDUE` | Retain the reason and decide how to handle the edit |

The exact input decision takes precedence over adaptation. A failed child
stays blocked even when the parent is verified. If a verified output is
subsequently rejected, it loses its completion status. For a changed file
the host may decline adaptation, capture a different edit and bind it instead.
Use `task-bind` to migrate selected older moves. A fuzzy hit alone never
creates a link. Older objects keep their IDs and review history.

After defining `memory` in the queue example below, this separate store
exercises a restart with no shared search words. Each invocation starts a JVM.
The example uses a fixed task identifier and a digest of the exact input.

```sh
store=$(mktemp -d)
task=$(printf %s 'queue-empty-read-returns-null/v1' | sha256sum | cut -d' ' -f1)
src=$(sha256sum examples/before.txt | cut -d' ' -f1)
dst=$(sha256sum examples/after.txt | cut -d' ' -f1)
ctx=demo/java21/v1
memory task-lookup "$store" "$task" "$ctx" "$src" "empty queue bug"
memory task-capture "$store" "$task" "$ctx" "$src" examples/metadata.json examples/before.txt examples/after.txt
memory task-lookup "$store" "$task" "$ctx" "$src" "empty queue bug"
python3 examples/verify.py "$store"
id=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$store/example-review.json")
memory preview "$store" "$id" "$ctx" examples/before.txt
memory review "$store" "$store/example-review.json"
memory replay "$store" "$id" "$ctx" examples/before.txt
memory task-lookup "$store" "$task" "$ctx" "$dst" "empty queue bug"
```

A preview recomputes the candidate output and checks its digest and second
pass. It never changes review state. The fixture-specific oracle above
uses its own expected bytes. A real runner can use the preview to recover
the pending edit after a restart and must supply independent evidence.

## Capture an edit without a hand-written plan

Use `capture` with [metadata](examples/metadata.json), a Java input and the
model's proposed result. Its metadata has no recipe names, options or steps.
The recorder uses the attributed OpenRewrite Java trees to compare explicit
type uses outside imports and method calls in traversal order. It proposes
class changes first. When a type changes, it reparses the intermediate file
before constructing overload-specific method matchers. Repeated applications
of the same substitution share a node. Each method node depends on all type
nodes. That conservative ordering keeps a method matcher tied to the types
it was inferred against. The host still executes independent nodes serially.

The comparison proposes a graph. An actual run must reproduce every byte
of the supplied result and every step must be stable on a second run.
A wrong result or refused graph is saved as `BLOCKED`. For example,
ChangeType may print an import and a short name when the model kept the
qualified name. That difference blocks the graph even if both forms compile. Unsupported edits,
missing bindings, conflicting replacements, unchanged input and size limits
produce searchable `RESIDUE` records with metadata and digests only. No
residue can receive a passing review or run. Inspect it by ID with `residue`
or search the separate index with `residues`. The inference limit is 32
distinct substitutions. Changes to imports alone, arbitrary expression
rewrites and missing project types may require explicit recipes.

## Try the queue repair

The fixture deliberately repairs a bug. An empty queue used to throw. The
requested behavior is to return null. The plan changes the type first, then
matches a method on the new type. The optional explicit plan lists these nodes in reverse
order. The parser must preserve the matching comment and string literal.

From this directory, use a JDK 21, Maven 3.9 and Python 3.10 or later. Python
is only needed here for the example oracle and for reading a JSON response.
The module runs independently of the fork's Gradle build. The following
commands assume a POSIX shell and cached Maven dependencies.

```sh
set -eu
mvn -o -fae test org.apache.maven.plugins:maven-dependency-plugin:3.7.1:build-classpath \
    -Dmdep.outputFile=target/deps
memory() {
    java -XX:-UsePerfData -cp "target/classes:$(cat target/deps)" \
        com.synexia.m3.memory.MemoryCli "$@"
}
store=$(mktemp -d)
memory capture "$store" examples/metadata.json examples/before.txt examples/after.txt
memory query "$store" examples/query.json
memory record "$store" examples/proposal.json examples/before.txt examples/after.txt
memory search "$store" "migraiton" java collections
python3 examples/verify.py "$store"
memory review "$store" "$store/example-review.json"
id=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$store/example-review.json")
memory replay "$store" "$id" demo/java21/v1 examples/before.txt
sed 's/Example/Another/g' examples/before.txt > "$store/another.txt"
memory adapt "$store" "$id" demo/java21/v2 "$store/another.txt"
memory search "$store" "" java collections
```

The inferred and hand-written plans resolve to one move ID. The misspelled query scores 700 out of 1000. The first status is
`CANDIDATE`. The example oracle recognizes only the pinned fixture move,
compiles both files with warnings as errors, reproduces the exception, and
checks the repaired behavior and the unchanged literal. After review the
original is `VERIFIED`. The other file receives a separate `CANDIDATE`.
Use `memory history "$store" CHILD_ID` to read both revisions and their reviews.

## What to store

Follow [the proposal](examples/proposal.json). Use compact, non-sensitive
descriptions and provenance IDs. Treat prompts, source files and secrets as
private. Only the plan, metadata, checks and hashes go into the ledger.
Recipe options such as class names remain visible. Keep the directory private.

| Field | Meaning |
| --- | --- |
| summary, tags | Searchable intent and 1 to 64 whole tags |
| origin | Stable task, model invocation or source receipt reference |
| context | Caller-supplied fingerprint of everything required for safe reuse |
| parent | Empty for a first attempt, otherwise an earlier move ID. Reference a residue via origin |
| steps | 1 to 256 unique occurrences with local IDs and required predecessor IDs |
| CHANGE_TYPE | Fully qualified old and new type names, ignoring definitions |
| CHANGE_METHOD_NAME | OpenRewrite method pattern and new name, ignoring definitions and overrides |

All steps run serially on the same compilation unit. A priority queue orders
ready nodes by ID. Cycles, duplicate IDs and missing predecessors fail before
execution. The next step sees reparsed Java. Only the two listed OpenRewrite
operations can execute. Arbitrary diffs, unsupported operations, project-wide
edits and other languages need separate work. A move inferred from an edit must pass the same checks as a supplied plan.

## Query and refine

[Multipass step summaries](MULTIPASS.md) link each source excerpt to its occurrence and line.
Use `summarize` to inspect a changed report, retained counterevidence and a warm retry.

To reuse one operation with only its dependencies, see [step search and recall](STEP_RECALL.md).
Use `step-query` for suggestions and `task-slice` to propose an explicit selection.
`TaskMemory.recallOrCapture` consults prior decisions before asking for a new Java edit.

For repeated queries, keep a `RecipeMemory.Catalogue` in the host process.
It indexes a snapshot of immutable moves, with fresh review reads. Rebuild
after adding moves. The CLI rebuilds on each invocation. Tag postings are
intersected using Unicode NFKC normalization, trimming and locale-neutral
lowercase. Text includes summaries, tags, operations and options. A distinct
query term contributes its highest matching token score. Exact matches earn
1000. For 4 to 64 code points, padded bigram Dice scores of at least 0.5
also contribute, capped at 999 for different words. Missing terms contribute
zero. The mean is ranked descending, then by ascending ID. Matching tags
describe the filters and token overlaps. Blank text with tags is a filter-only
query. NFKC normalization also applies to blank input. Acronym boundaries
make `URLParser` searchable as `URL` and `Parser` as well as `urlparser`.
CLI results are limited to 100. Discovery remains ordered by similarity.
The older bound `lookup` fills verified slots before pending ones, preserving
lexical order within each group. A task match can score zero.

| Command and arguments | Behavior |
| --- | --- |
| `task-lookup` with task key, context, input digest and query text | Resolve the current state. Only the task key and exact bindings identify the request |
| `task-capture` or `task-record` with task key, context, input digest, metadata or plan, original and expected paths | Submit the first attempt on a miss and retain its outcome |
| `task-bind` with task key, context, input digest, ID, kind and predecessor | Bind a selected MOVE or RESIDUE. Pass an empty predecessor for an initial selection. Corrections name the previous failed ID. A move correcting a blocked move must name it as its plan parent |
| `preview` with ID, context and original path | Reconstruct a pending candidate for review |
| `capture` with metadata, original and edited file paths | Infer a typed graph and check its replay against the edit |
| `capture-bound` with context, input SHA-256 and the three capture paths | Require both original bindings and reject drift before recording |
| `query` with a [query file](examples/query.json) | Filter by all mandatory tags, at least one alternative if present and no excluded tags, then rank the text. Set the limit from 1 to 100 |
| `residues` with a query file or `residue` with an ID | Find unsupported edits separately from executable moves |
| `search` with query and optional tags | Includes failed counterexamples |
| `lookup` with context, input SHA-256, query and optional tags | Applies bindings and removes blocked entries before the result limit. Empty context or digest omits that filter |
| `record` with proposal, original and expected file paths | Retains a matching, refused or mismatched proposal under its content ID |
| `record-bound` with context, input SHA-256 and the three record paths | Also rejects drift between generation and capture |
| `review` with report path | Appends a trusted runner observation for one revision |
| `history` with ID | Walks from the selected revision back to its root |
| `replay` with ID, context and original path | Requires verified state, exact bindings, expected result and a stable second pass |
| `adapt` with ID, context and new original path | Runs an explicitly selected verified plan. A different input or context starts a child with independent gates. A previously rejected child stays blocked |

The command precedes the store in every invocation. Responses are JSON on
standard output. A refused request returns exit code 2. A recorded failed
proposal returns an ID with `BLOCKED` and a reason. Review the reason before
refining. Keep the old ID as the new plan's parent, adjust the specific
options or edges, and supply a fresh expected result. A rejected graph
declaration has no ID. The CLI caps individual input files at 8 MiB.

## Keep the catalogue open

Use `com.synexia.m3.memory.IncrementalCatalogueCli STORE` on the same
classpath as MemoryCli. Each line on standard input is one JSON operation.
A cold process starts empty. A refresh scans filenames and tokenizes unseen
moves. Append a known batch by ID when the caller already has its delta.

```jsonl
{"op":"refresh"}
{"op":"search","query":{"text":"migraiton","all":["java"],"any":["collections"],"exclude":["retired"],"limit":10}}
{"op":"refresh"}
```

A successful response to `{"op":"append","ids":["..."]}` counts only new IDs.
For `lookup`, also supply the original `context` and `input` digest with the
query. Each eligible candidate is checked against current reviews. Discovery
preserves counterexamples. An invalid request stops the process. The postings
live in the process, while the immutable move and review files survive restarts.

## From verified edits to a template

Use `patterns STORE selection.json` with an object containing an `ids` array
of up to 64 related move IDs. Include rejected and pending examples. Each
participating plan can have up to 32 steps. The miner walks the complete
graph and each node with all its prerequisites. It preserves order and
edge direction. Occurrence masks bound this to at most 33 slices per plan.

Templates group the same ordered graph shape and first source option.
Only verified examples with distinct source digests and origins count
toward the minimum support of two. Origin identifiers are a host claim.
Rewording the same source cannot increase support. Options that differ
become named slots. The template includes supporting examples, pending
work and blocked IDs. Different topological orders can form different
groups. This bounded comparison is deliberately conservative.

For example, two queue repairs agree on the type change and differ on
`peekFirst` versus `peek`. Their two-step template can expose `n1.to`.
Call `instantiate STORE request.json` with the original `selection`, the
chosen template ID as `pattern`, fresh `metadata` as in the queue example
and `bindings` such as `{"n1.to":"peek"}`. Supply exactly the listed slots.
A changed evidence set invalidates a stale template. An exact blocked
whole-plan combination in the selection is refused. A failed enclosing
graph remains visible without assigning blame to any individual step.

The result is an ordinary proposal. Record it with an expected result,
compile the affected callers, test behavior and require new evidence.
A name like `removeFirst` can compile and reach a fixed point while still
throwing on empty input. Independent runtime checks must catch that case.

## Operating invariant

For defects, documentation gaps, enhancements and proposals, start with
one bounded question and its expected observation. Trace the affected
contract down to the operator, capture an example or counterexample and
verify back through the actual consumers. Keep missing checks explicit.
A debug event locates a step. It cannot certify the result. Retain the
original observation and use corrections as new revisions.

## Verification boundary

Use a trusted local runner, one writer and a filesystem supporting hard links.
Content-addressed files deduplicate identical bytes and detect changed objects.
They cannot establish who wrote the report or prevent deletion. Restrict
ledger access and keep the evidence artifact in your own build system.
Bound task submissions first publish a recovery receipt containing the checked
object and task identity. After process interruption, the next task lookup,
submission or bind takes an exclusive local task lock and completes any
missing object or link. Recovery is idempotent. Multiple or corrupt receipts
stop the operation. The receipt contains the same metadata as its object
and excludes source files. Debug stages are PREPARED, PUBLISHED and LINKED.
Use a writable local store with file locking, even for task lookup.

The guarantee begins at receipt publication and covers process interruption.
Power loss, supplier calls before submission, separate manual capture and
binding, and unlinked objects from older releases require host reconciliation.
A busy task must be retried without treating it as a miss.
Guard the final source write in the host with a fresh preimage check. The
host must serialize reviews, recording and replay. The module does not sign
reports, fetch proofs, run arbitrary build commands or authorize a merge.

A review contains the exact move ID, the evidence artifact's SHA-256 under
`evidence`, and `diff`, `lint`, `compile`, `test`, `runtime` results. Each
is `PASS`, `FAIL` or `NOT_RUN`. One complete all-pass review is required.
A failure vetoes that ID even after later passes. Incomplete reports cannot
be assembled into a pass. A local refusal or mismatch also blocks the ID.
An exact replay rechecks the source, final output and fixed point. No search
score or repeated observation overrides these gates.

## Optional descriptor exchange

See also the [combined discovery and OR1 checks](src/it/README.md) and
[task journal convergence](JOURNAL-INTEGRITY.md).

[The public discovery index in PR 34](https://github.com/hsoliwal/rewrite/pull/34)
indexes recipe descriptors by category and tag. The optional adapter in
`src/it` exports the executable plan as a descriptor root and ordered children.
The root's invocation digest is the full move ID. Use it to retrieve the
original plan and reviews. Only the original plan carries the dependency
edges. Treat a restored descriptor as a discovery hint.

To run the additional compatibility check after the example, supply the
reviewed source from commit `b40b0dcb5c810c36b4d9e6cf74242750b4184786`.
The adapter is outside the Maven source roots so the build is independent of
the draft. This check compiles the pinned index against this sidecar's SDK.
It exercises the two-step example, union, snapshot restore and fuzzy recall.

```sh
index=target/M3RecipeDiscoveryIndex.java
git show b40b0dcb5c810c36b4d9e6cf74242750b4184786:.m3/openrewrite-recipes/src/main/java/com/synexia/m3/bootstrap/M3RecipeDiscoveryIndex.java > "$index"
test "$(git hash-object "$index")" = c58113310deaa55deb2f9f9e9c3059a8c5415187
cp="target/classes:$(cat target/deps)"
mkdir -p target/it
javac --release 21 -proc:none -Xlint:all -Werror -cp "$cp" -d target/it \
    "$index" src/it/java/com/synexia/m3/memory/DescriptorExchange.java
jar=$(tr ':' '\n' < target/deps | grep '/rewrite-java/8.90.4/rewrite-java-8.90.4.jar$')
rev=$(unzip -p "$jar" META-INF/MANIFEST.MF | awk '/^Full-Change:/ {print $2}' | tr -d '\r')
java -cp "target/it:$cp" com.synexia.m3.memory.DescriptorExchange "$store" "$id" \
    "$rev" "$(sha256sum "$jar" | cut -d' ' -f1)" "$(sha256sum examples/verify.py | cut -d' ' -f1)"
```

## Host-pinned task admission (opt-in)

Use the existing task store, not a second recipe catalogue. The trusted host chooses a stable task digest and publishes a current authority pin (JSON: authority, scope, revision, epoch, snapshotSha256, state ACTIVE or WITHDRAWN) alongside the independently acquired snapshot bytes. The snapshot must hash to the pin. Revision and epoch are positive Java longs. A same-revision withdrawal requires a higher epoch; an active publication may not be resurrected at that revision.

```text
root-publish STORE TASK PIN.json SNAPSHOT
root-binding STORE TASK PIN.json HOST_CONTEXT
root-lookup STORE TASK PIN.json HOST_CONTEXT INPUT_SHA QUERY
root-capture STORE TASK PIN.json HOST_CONTEXT INPUT_SHA METADATA BEFORE AFTER
root-record STORE TASK PIN.json HOST_CONTEXT INPUT_SHA PLAN BEFORE AFTER
root-replay STORE TASK PIN.json HOST_CONTEXT BEFORE
root-as-of STORE TASK HISTORICAL_PIN.json
```

Supply the context returned by `root-binding` in new metadata or a plan. Both the task and plan identities incorporate the exact authority publication ID. Review the new candidate via the existing review operation. The authority lock serializes current root publication, task access and replay. Once withdrawn, a perfectly intact previous verified recipe is not executable through these root commands. The old record is retained for explicit historical inventory; a new revision requires a fresh candidate and review. The caller continues to guard installation after a replay.

This is a trusted local-host contract, not authentication, signature validation, an anti-tamper guarantee against a writer deleting the whole journal, or proof of real-world truth. The host must freshly obtain and validate its current pin and protect the ledger. Legacy unrooted commands are retained for compatibility/diagnostics and must not be exposed as an alternative admission path. Review remains the existing independently supplied gate contract.
