<!-- SPDX-License-Identifier: Apache-2.0 -->
# Reuse a step with its prerequisites

A whole plan can mention two changes without making one depend on the other.
Find the exact occurrence you need and inspect its prerequisites before
reusing it. The catalogue reads the existing append-only move store.
There is no extra database. Rebuild the snapshot when new moves arrive.

## Contract

* The fuzzy index uses the step's operation, from and to values and the
  enclosing move's tags. Whole-plan summaries and sibling options cannot
  contribute a lexical vote. Use the existing query command for full intent.
* A directed filter compares from and to separately with exact case.
  An empty string omits a field. Operations are alternatives. Every named
  prerequisite operation must occur strictly above the selected step.
  maxSteps counts the selected occurrence plus all distinct transitive
  prerequisites. Apply these tests and live review eligibility before top-k.
* A verified parent is evidence for a suggestion. Each derived slice gets a
  new parent-linked proposal, checked locally on the caller's exact source
  and context and held for its own review. The host chooses the move and
  node explicitly. Search never invokes a recipe.
* Reuse the task journal and its recovery lock. An exact request can be
  resumed without another producer call, including negative and pending
  results. No raw Java or prompt is persisted. Metadata, operation names
  and options are visible to readers of the private store.

## Try the two-step queue example

Use the [queue walkthrough](README.md#try-the-queue-repair) to build the module
and populate a local store. With its shell function and store available, run

```sh
memory step-query "$store" examples/step-query.json
memory step-discover "$store" examples/step-query.json
```

The example applies the `java` and `collections` tag filters, excludes
`retired` and asks for the forward type change with a budget of one step.
The misspelling `migraiton` matches a tag at 700/1000 under the existing
token scorer. The returned `steps` list contains only `type`. The dependent
method rename is outside this selection. Asking for `method` with a budget
of two would include both steps. A purely structural query gets a score of
zero. `step-discover` also returns unverified parents for inspection.

The host supplies a new directional task digest, current source digest,
metadata with a nonempty `parent` matching the selected move ID, and the
original Java file. The CLI shape is

```sh
memory task-slice "$store" "$task" "$input" "$metadata" "$before" "$move" "$step"
```

Run the full check from this module with the walkthrough's classpath.
It creates an isolated store and supplies all those variables internally.

```sh
python3 examples/verify_slice.py . "target/classes:$(cat target/deps)"
```

The check compiles the original and derived source on JDK 21, compares
exact bytes and tests the empty queue behavior in fresh processes.
The child still throws on an empty queue. An independent check that
expects null fails and vetoes later replay.

## Ask for an edit only when needed

```java
var tasks = new TaskMemory(store);
var decision = tasks.recallOrCapture(task, input, metadata, before, query,
        hints -> provider.proposeJava(before, hints));
```

Here the provider is a host callback returning proposed Java text. Use
root metadata with an empty parent. Include intent, direction and tag
constraints in the task digest. Bind the current execution environment
and policy to the context. A changed search phrase alone cannot invalidate
a stored decision. Only a MISS builds a fresh suggestion index and calls
the callback. ADAPT requires the host to choose a parent explicitly.
For a known selection call `reuseSlice` directly to avoid inference.

The host serializes mutations to the store, enforces provider time and size
limits and decides which fields may leave the process. The callback runs
under the task lock and must not reenter the store. A transport failure
before a proposal is committed can be retried. This API cannot guarantee
exactly-once remote execution. An interrupted prepared submission resumes
from its receipt, even if the parent was subsequently vetoed. The child
retains its own evidence state and never inherits the parent's approval.

An incompatible slice records `RECIPE_REFUSED` with the unchanged input
digest as its output. A later lookup returns BLOCKED. Correct a blocked
attempt with a new revision through the existing explicit task binding API.
Use `preview`, independent gates, `review` and `replay` as for a full plan.
The supported operations remain ChangeType and ChangeMethodName.
