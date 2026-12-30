#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Isolated regression against two pinned repository source files and published dependencies.
set -eu
here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
root=$(git rev-parse --show-toplevel)
base=294cb4f5168ece0ab46a0483b8301f2fafdc2c5a
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
main=rewrite-core/src/main/java/org/openrewrite/text/Find.java
test=rewrite-core/src/test/java/org/openrewrite/text/FindTest.java
for f in "$main" "$test"; do
    mkdir -p "before/$(dirname "$f")"
    git -C "$root" show "$base:$f" > "before/$f"
done
cp -R before after
python3 "$here/correct.py" after
python3 "$here/correct.py" after
for f in "$main" "$test"; do
    cmp "after/$f" "$root/$f"
done
mkdir deps
while read -r sha path; do
    curl -fsS "https://repo.maven.apache.org/maven2/$path" -o "deps/${path##*/}"
    printf '%s  deps/%s\n' "$sha" "${path##*/}" | sha256sum --check -
done < "$here/dependencies.sha256"
for v in before after; do
    mkdir "$v-classes"
    java com.sun.tools.javac.Main -encoding UTF-8 -parameters -cp "$(printf '%s:' deps/*.jar)" -d "$v-classes" "$v/$main" "after/$test"
    rc=0
    java -cp "$v-classes:deps/*" org.junit.platform.console.ConsoleLauncher execute --disable-banner --disable-ansi-colors --select-class org.openrewrite.text.FindTest --details=summary > "$v.txt" || rc=$?
    cat "$v.txt"
    if test "$v" = before; then
        test "$rc" -eq 1
        grep -F 'matchBeginningWithLineFeed()' before.txt
        grep -F 'IndexOutOfBoundsException' before.txt
        grep -E ' 1 tests failed' before.txt
    else
        test "$rc" -eq 0
        grep -E ' 17 tests successful' after.txt
    fi
done
