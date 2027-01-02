<!-- SPDX-License-Identifier: Apache-2.0 -->
# Source-text admission for required recipe occurrences

Scope: public OpenRewrite fork #55 at exact head
69bb13f5ad584d68d297703ed509114a6f4c21ae. The #34 discovery index and all
existing POM, plan, index and transport contracts stay unchanged. #56
(954669ed80a80879dfa57e92ad9252d1f9afe7bf) remains a separate text branch.

## New failing behavior

Actual OpenRewrite Find with regex ^old$ does not edit PlainText source
"old" but attaches SearchResult. The default printer renders "~~>old".
The existing required-edit replay accepts this as an actual edit. The
reparse then launders the rendered search annotation into literal source,
and the regex no longer matches, falsely appearing fixed-point. A real
edit with attached diagnostic marker is also mis-hashed against actual
source bytes; and a parser that returns default marker-rendered bytes can
reach a trusted recipe factory despite not returning the stated source.

## Reuse and fix

Problem category: procedural-memory required-write evidence / source
projection versus annotation. Do not remove marker-like substrings by
regex; that would delete legitimate source text. Do not duplicate the
parser or visitor. Reuse OpenRewrite PrintOutputCapture.MarkerPrinter's
existing three default empty hooks in required-edit mode. Preserve
legacy check's marker-aware composite semantics, including its optional
steps. The strict loop now reparses marker-suppressed source; it still
requires every final occurrence to make no changes, not merely no net
text change. Compare raw source output, not rendered diagnostics. The
new strict policy should receive new host context/cache identity.

## Executed gates

| Arm | Version | Tests | Result |
|---|---|---:|---|
| Exact parent, four new tests | 8.17.1 | 4 | 1 pass, 2 failure, 1 error |
| Corrected exact crate, full suite | 8.17.1 | 34 | 34 pass |
| Corrected new controls, -Xint | 8.17.1 | 4 | 4 pass |
| Exact parent, focused modern ABI | 8.90.4 | 4 | 1 pass, 2 failure, 1 error |
| Corrected focused modern ABI | 8.90.4 | 4 | 4 pass |

All were executed with Java 21 and Maven 3.9.12. The exact original POM
pinned compiler 3.15.0, Surefire 3.5.6 and strict -Xlint:all -Werror. The
modern ABI arm changes only one test constructor's seventh-to-eighth
nullable argument, uses the existing test's runtime Find adaptation,
and uses exact owner sources. Existing 30 focused tests are unchanged;
only four new tests represent additional coverage. The exact assertion
witnesses include actual OpenRewrite marker-only search, real source
with marker-like text, actual edit plus SearchResult, and parser
diagnostic rendering before invocation. The existing hash-pinned replay
was reused from #56, applied 3, repeated 0, reversed and reapplied 3,
and refused modified receiver state.

Not qualified: full Gradle repository, hosted CI, combined #55/#56
merge, host production migration/cache invalidation or CPULLM inference.
No merge, release, automatic execution authority, or deployment.
