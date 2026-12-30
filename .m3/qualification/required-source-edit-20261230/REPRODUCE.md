<!-- SPDX-License-Identifier: Apache-2.0 -->
# Reproduction

Base fork commit: `69bb13f5ad584d68d297703ed509114a6f4c21ae` (#55).
Work entirely in the existing .m3/openrewrite-recipes crate. Obtain exact
parent files and verify SOURCE-LOCK.tsv (Git blob and SHA-256). Copy only
the new RequiredSourceEditTest.java into the parent crate, leaving
RecipeReplay.java untouched, for the failing arm.

Use Java 21 and Maven 3.9.12. The exact existing POM pins OpenRewrite 8.17.1,
compiler 3.15.0, Surefire 3.5.6, JUnit 5.10.2. It was not changed.
Compiler runs with -Xlint:all -Werror.

```sh
# in parent crate with new regression test but original RecipeReplay
mvn -B -ntp -Dtest=RequiredSourceEditTest test
# in independent exact parent clone, use this evidence folder
python3 /path/to/evidence/reconcile.py .m3/openrewrite-recipes
python3 -O /path/to/evidence/reconcile.py .m3/openrewrite-recipes
# in corrected crate
mvn -B -ntp test
mvn -B -ntp -Dtest=RequiredSourceEditTest -DargLine=-Xint test
```

The replay uses #56's existing hash-pinned patch mechanism (public donor
blob `47fdeb405817fc7b3be807a1ab3a9c4d3f48d354`, Apache-2.0), with
only its patch filename and description changed. Forward apply changed 3
files, exact repeat changed 0, reverse followed by forward changed 3.
Appending a newline to a postimage refused without modifying the drifted
file. The replay changes only recipe owner, regression test and documentation;
all previous source entries are unchanged.

Logs use the original Maven output with only the scratch prefix replaced
by <WORKSPACE>. Raw digests are retained. The previous #55 tests are
regression evidence, not additional implementation claims.

For the separate 8.90.4 ABI witness, use a scratch crate with the same POM
and only exact M3RecipeDiscoveryIndex, RecipePlan, RecipeReplay and the new
test. Set -Drewrite.version=8.90.4. Change only the test's FindAndReplace
constructor invocation by appending the eighth nullable option; the test
handles Find's old/new constructor signatures. No owner code receives an
ABI adapter. Run the same test against parent and corrected RecipeReplay.
The modern ABI witness does not merge #56 or exercise the complete Gradle
fork build.
