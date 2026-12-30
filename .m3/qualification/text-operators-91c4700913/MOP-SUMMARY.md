# MOP log summary

VERIFY.log: 9 lines; 0 kept by rules; 9 of 9 unmatched lines ranked by Luhn; 0 left

## Rule lines (always kept)
- none

## Luhn lines (best of the unmatched, in log order)
- line 1 (3.273): `PASS source-bound current upstream, donor #51 and literal test donor #55 (14 occurrences)`
- line 2 (1.000): `PASS five-path patch generated from reviewed source identities and exact postimage hashes`
- line 3 (2.083): `PASS replay 5 changes and repeat 0; six refusal controls normal and six optimized`
- line 4 (4.083): `FAIL exact upstream en-US 42/45: first LF, literal false, literal null`
- line 5 (5.000): `FAIL exact upstream tr-TR 41/45: same three plus uppercase ASCII option keys`
- line 6 (2.286): `PASS candidate en-US 45/45 no skip`
- line 7 (2.286): `PASS candidate tr-TR 45/45 no skip`
- line 8 (2.667): `PASS FindAndReplace unchanged production: 13 upstream and 5 donor visitor controls all four arms`
- line 9 (1.000): `HOLD full Gradle, outstanding sync paths, #55 separate sidecar replay gate, hosted CI`

## Rule hits

| rule | kind | lines |
|---|---|---|
| package-layout-root | ERROR | 0 |
| package-layout-package | ERROR | 0 |
| package-layout-split | ERROR | 0 |
| package-layout-prefixed-type | ERROR | 0 |
| package-layout-preexisting | OUTCOME | 0 |
| package-layout-resolved | OUTCOME | 0 |
| package-layout-baseline-refusal | FAILURE | 0 |
| m3-regex-amalgamation-source-fail | FAILURE | 0 |
| m3-regex-amalgamation-differential | OUTCOME | 0 |
| m3-regex-amalgamation-fixture | OUTCOME | 0 |
| m3-required-ngrams-source | OUTCOME | 0 |
| m3-fact-parity-pass | OUTCOME | 0 |
| m3-replay-exact | OUTCOME | 0 |
| ldd-diverge | FAILURE | 0 |
| maven-error | ERROR | 0 |
| javac-error | ERROR | 0 |
| error-colon | ERROR | 0 |
| exception | ERROR | 0 |
| caused-by | ERROR | 0 |
| traceback | ERROR | 0 |
| tsv-finding | ERROR | 0 |
| nonzero-count | FAILURE | 0 |
| build-failed | FAILURE | 0 |
| jtreg-failed | FAILURE | 0 |
| gha-error | ERROR | 0 |
| make-test-failed | FAILURE | 0 |
| jtreg-result | FAILURE | 0 |
| junit-platform-failures | FAILURE | 0 |
| node-spec-failed-test | FAILURE | 0 |
| node-tap-failed-test | FAILURE | 0 |
| node-spec-failed-count | FACT | 0 |
| node-spec-test-count | FACT | 0 |
| junit-console-failed-method | FAILURE | 0 |
| junit-console-failed-count | FACT | 0 |
| junit-console-test-count | FACT | 0 |
| node-tap-failed-count | FACT | 0 |
| node-tap-test-count | FACT | 0 |
| timed-out | FAILURE | 0 |
| failed | FAILURE | 0 |
| warning | WARNING | 0 |
| build-success | OUTCOME | 0 |
| tests-run | FACT | 0 |
| failures | FACT | 0 |
| errors | FACT | 0 |
| skipped | FACT | 0 |
| passed | FACT | 0 |
| failed-count | FACT | 0 |

## OBSERVED_CANDIDATE facts

```jsonl
```
