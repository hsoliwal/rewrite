# M3 atomize/patternize analysis

This directory is a non-destructive repository-analysis entry point. It does **not** replace the
repository's native build.

By default it runs the mastered read-only composite:

`com.synexia.m3.EveryModuleAtomPatternMastery`

That composite performs strict FILE -> PACKAGE -> MODULE -> PROJECT -> REPOSITORY atom/pattern
coverage and then reuses the canonical regex/String permutation campaign, compiler/JUnit/Java-JNI
mastery evidence and current V6 fan-in. It has no mutation, source-copy, replacement, merge, or
promotion authority.

For the lighter inventory-only lane, set:

```sh
export SYNEXIA_ATOM_PATTERN_RECIPE=com.synexia.m3.EveryModuleAtomPatternApplication
```

## Bootstrap an unbound repository

A rollout branch may intentionally contain only the shared runner/readme/bootstrap/attempt-lock/receipt-state scripts and no
`inventory.tsv` yet. Bind that repository's current ordinary Java/POM bytes first:

```sh
bash .m3/atomize-patternize/bootstrap.sh
```

The bootstrap does **not** invoke Maven or OpenRewrite. It creates only
`.m3/atomize-patternize/inventory.tsv` plus transient evidence under `.m3/target`.

If the repository changes later, rebinding is explicit:

```sh
SYNEXIA_REBIND_INVENTORY=1 bash .m3/atomize-patternize/bootstrap.sh
```

A normal run still fails closed when source/POM bytes drift from the bound inventory.

An admitted bootstrap (including an identical rebind or a failed traversal after
admission) invalidates any existing current receipt with exactly one
`analysisStatus=NOT_RUN` before touching the shared manifest. It does not claim
analysis evidence for the new binding. First bootstrap without a prior receipt
does not create one. An unadmitted bootstrap (inventory already exists without
rebind permission, lock contention or lock failure) leaves the receipt untouched.
An unsuccessful scan leaves the previous inventory in place; rerun explicitly.

Bootstrap publishes one ordinary inventory file. A pre-existing directory or
symbolic link is refused before admission, including on explicit rebind.
A unique stage beside the inventory is renamed onto the file itself. A failed
rename reports `M3_INVENTORY_PUBLICATION_FAILED` and leaves the previous
binding intact. A rebind that failed after admission still invalidates the
current analysis receipt. As with the receipt, the lock coordinates only
cooperating callers. The obsolete fixed target staging path is untouched.

## Content-bound execution

`inventory.tsv` binds the generated envelope to the exact ordinary Java and `pom.xml` bytes seen
when the envelope was created. Before Maven or OpenRewrite is invoked, `run.sh` rebuilds a sorted
`source-files.tsv`, hashes it, and refuses with `M3_SOURCE_CONTENT_DRIFT` or
`M3_SOURCE_FILE_SET_DRIFT` if the repository no longer matches that inventory.

The execution snapshot is retained under `.m3/target/atomize-patternize/`:

- `source-files.tsv` — exact kind/path/byte-count/SHA-256 rows,
- `execution-receipt.tsv` — structural/content/bound roots and selected recipe artifact,
- OpenRewrite/Maven output — analysis evidence only.

An unsuccessful file traversal refuses with `M3_SOURCE_SCAN_FAILED` even when its partial output
matches a previous inventory. No new inventory is bound from such a scan. The current run receipt
starts with `analysisStatus=NOT_RUN`, so a failed preflight cannot leave a previous successful
analysis status as the current result. The content scope remains ordinary Java and POM files;
this is not Kotlin, Gradle, or whole-repository coverage.

The current invocation publishes exactly one terminal analysis status. Before
the selected recipe starts it remains `NOT_RUN`; after a nonzero recipe
invocation it records `FAIL` while preserving the command's exit status;
successful unchanged inputs retain `PASS` or `NO_JAVA_SOURCE_ROOTS`.
The reset and completed receipt are staged and renamed in the same directory.
The runner retains the verified TSV rows and initial mode in the shell
until the final publication step. Build cleanup of intermediate files
cannot leave a status-only result or append a second status to that result.
Capturing the mode uses GNU `stat -c`. Writers outside the cooperative
lock can still change the published artifacts. A complete receipt describes
the invocation and does not independently certify recipe behavior.

Reset preserves ordinary permission bits (or the initial umask), refuses a
symbolic link or nonordinary receipt with `M3_RECEIPT_NOT_ORDINARY` and refuses
a failed reset with `M3_RECEIPT_RESET_FAILED` before other shared writes. A failed
final rename, including a directory at the receipt path, is
`M3_RECEIPT_PUBLICATION_FAILED`, not success. A failed reset cannot certify any
old receipt: the nonzero invocation exit is authoritative.

The free-form recipe, recipe artifact and plugin version values must each fit
one TSV field, with no tab, CR or LF. A violation emits
`M3_RECEIPT_FIELD_CONTROL_CHARACTER:<field>` without logging the value,
leaves an explicit NOT_RUN receipt and never calls Maven. Unused Maven version
settings are not evaluated for a no-Java scan.
Bootstrap and run share an exclusive, nonblocking advisory lock on the
existing rollout directory. The admitted attempt retains that descriptor through
preflight, analysis, postflight, cleanup and receipt publication. A cooperating
contender exits 5 with `M3_ATTEMPT_BUSY` before touching the inventory, manifest or
receipt; the current receipt belongs to the admitted owner, not the contender.
Retry after the owner exits. A missing `flock` fails closed with
`M3_ATTEMPT_LOCK_UNAVAILABLE`; other acquisition failures emit
`M3_ATTEMPT_LOCK_FAILED` (exit 4). No lockfile or PID-based stale-lock cleanup
is needed; inherited descriptors keep the lock until the last owner closes it.

This requires Bash and util-linux `flock` on a filesystem supporting advisory
directory locks. Only cooperating invocations using the same directory inode
are serialized. This is not a guarantee against external file writers, directory
replacement, non-cooperating older scripts, cross-host filesystems, abrupt partial
artifact writes, or wrappers retaining inherited descriptors after the runner exits.
A killed analysis is not a successful analysis; rerun explicitly.

The runner reads one inventory snapshot, validates its exact BOOTSTRAP_V1
record roster and independently recomputes the structural and bound roots
from the verified Java/POM manifest and historical inspectedFiles count.
Declared POM/root rows and category counts must agree with the actual
manifest before any recipe can start. A malformed or inconsistently
rehashed plan is NOT_RUN. The historical inspectedFiles count is not an
authenticated measurement of current non-Java files; changing those files
does not invalidate the selected Java/POM content contract.

After all requested Maven invocations succeed, the runner repeats the same
Java/POM scan once. It checks the selected content against the initial
digest, the retained manifest against the new scan and the inventory
against its original snapshot. A failed scan or mismatch records `FAIL`
and exits nonzero. The postflight scan leaves the initial manifest in
place. For example, adding a Java file during analysis produces
`M3_POSTFLIGHT_CONTENT_DRIFT` even if the wrapper exits zero. Inspect
the change and restore the intended inputs or explicitly rebind them
before retrying. Changes to the manifest or selected source also keep the
general diagnostic `M3_SOURCE_CHANGED_DURING_ANALYSIS`. The inventory has a
separate `M3_POSTFLIGHT_INVENTORY_DRIFT` diagnostic. If Maven fails, its exit
code takes precedence and the extra scan does not run.

The runner keeps the original inventory digest in memory. Both inventory
files and the retained manifest must still be regular files with no symbolic
links at the final check. Comparing two updated copies alone could otherwise
mistake a changed inventory for the one selected at entry.

This adds one complete scan per successful analysis. The checks compare
two observations. They cannot detect changes reverted between scans or
changes made after the last observation.

Generated/build/vendor trees remain excluded. File names containing tab, CR, or LF are refused by
the generator because this evidence format is deliberately line-oriented and exact.

On filesystems that accept literal backslashes in paths, SHA-256 fields contain only
the 64 lowercase hexadecimal digits of the file bytes, never filename-escaping
markers from a hash utility. Older inventories bound to escaped digest rows must
be explicitly rebound; ordinary-path inventory and receipt bytes are unchanged.

## Prerequisite

Install the matching `com.synexia:synexia-openrewrite-recipes` artifact into the Maven repository
visible to this project, then set:

```sh
export SYNEXIA_RECIPE_VERSION=<installed-version>
```

A repository with no Java source is content-verified first and then exits cleanly with
`NO_JAVA_SOURCE_ROOTS`; it does not require Maven or a recipe artifact.

## Regression fixture

```sh
python3 .m3/atomize-patternize/test_scan_failure.py
```

The fixture runs both actual shell entry points on temporary repositories, including partial
traversal, stale receipt, healthy replay, all four contention pairings, process-group death, lock acquisition failure, admitted rebind receipt invalidation, receipt grammar and publication failure cases. It does not install or invoke an external recipe.

## Run

```sh
bash .m3/atomize-patternize/run.sh
```

Both scripts resolve relative paths from the invoking directory.
An inherited `CDPATH` remains available to the caller.

Existing Maven reactors are used directly. Repositories without Maven build files use a temporary
POM under `.m3/target/atomize-patternize/` and the Java roots from the verified source manifest.

OpenRewrite DataTables are analysis evidence only. Any content drift, parse/dependency/build
failure, or recipe failure is explicit residue to resolve; it is not permission to copy or mutate
donor source.

### Generated Maven input

In external-envelope mode, the generated POM is a build input even though it
lives under the excluded target tree. The runner stages the template beside
the destination and retains its SHA-256 digest. It refuses a pre-existing
nonordinary POM before invoking Maven. Each root requires the expected POM
before invocation and after a zero exit. A changed or missing POM produces
`M3_ENVELOPE_POM_DRIFT`, prevents the next root from running and withholds
`PASS`. Maven failures keep their original exit status. Restore an ordinary
destination and rerun. As with the source checks, an edit restored between
observations can escape detection. No repository-wide target scan is added.
