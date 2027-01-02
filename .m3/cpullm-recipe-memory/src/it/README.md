# Search configured descriptors and recorded moves together

Use [JoinedCatalogue](java/com/synexia/m3/memory/JoinedCatalogue.java) on an explicitly selected set of up to 64 moves. It uses the existing discovery index, OR1 reader and typed memory recorder. It never loads classes from a plan. The default build remains independent of the other sidecar.

- Supply the host's revision, artifact digest and contract digest. Every move is read from the local content-addressed ledger. Descriptor occurrences are rebuilt from those moves, including repeated uses of the same recipe class.
- Search returns local hits first, followed by additional descriptor-only results in the descriptor index's order. Scores stay separate. The owning move's normalized all, any and excluded tags apply to every occurrence. Blank searches with positive tags use the local index. Text queries must fit both owners' limits, including the 12-term descriptor budget.
- Lookup requires input and context. It checks current reviews and drops blocked moves, then ranks verified moves ahead of pending proposals before truncation. A candidate still needs independent review. Use the directional task key for routing. Discovery never chooses the task or initiates a supplier call.
- Project creates a canonical OR1 representation for compatible plans. OR1 has tighter limits than local storage, including 128 steps, 1,024 edges and identifiers starting with a letter or underscore. Incompatible projections fail without modifying the ledger. Metadata and evidence stay with the local move. Two moves with the same wire can have opposite review results.
- Replay accepts a host-selected move, separately pinned OR1 and the current source and context. It checks the wire, move identity, live review, printed output and second pass. The caller owns target selection, serialization and installation. Keep options and wire bytes private.

## Run the optional interoperability tests

Run these Bash commands in the memory module after generating the dependency classpath as described in the [module guide](../../README.md). A local checkout must include the adjacent discovery and recall sources. This exercises those sources with this module's SDK. It leaves the neighboring module's own SDK and POM unchanged.

```sh
set -euo pipefail
d=../openrewrite-recipes/src/main/java/com/synexia/m3
it=$(mktemp -d)
cp="target/classes:$(cat target/deps)"
javac --release 21 -proc:none -Xlint:all -Werror -cp "$cp" -d "$it" \
  "$d/bootstrap/M3RecipeDiscoveryIndex.java" "$d"/recall/*.java \
  src/it/java/com/synexia/m3/memory/*.java src/it/test/java/com/synexia/m3/memory/*.java
java -cp "$it:$cp" com.synexia.m3.memory.JoinedCatalogueChecks
```
