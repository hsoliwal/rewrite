<!-- SPDX-License-Identifier: Apache-2.0 -->
# Exact OpenRewrite text-operator reconciliation

Target: upstream sync PR #31, receiving head 91c4700913b45dbd34045c05a782e506fd236868.
Donor #51 (stacked #48) a9f9628628e592e7e8906ef519f5e6613ce1c42e,
and #55 69bb13f5ad584d68d297703ed509114a6f4c21ae. Fork main at
294cb4f5168ece0ab46a0483b8301f2fafdc2c5a is not modified.

| Atom | Disposition | Proven test |
|---|---|---|
| Find first match begins with a line feed | Reapply the one-line #51 context bound matchStart-1 on current upstream. | Same regression reproduced on exact upstream in both locales, then passed. |
| FindMultiselect literal options | Reuse #48 guard: options are ignored when regex is false or null. | Both distinct upstream baseline failures resolved in both JVMs. |
| FindMultiselect ASCII option keys | Reuse #51 Locale.ROOT. | CASE-SENSITIVE/MULTILINE baseline fails in tr-TR only; candidate passes. |
| FindAndReplace literal replacement | Keep current upstream production blob 685ea5d93df902ed854f93644de8748d7504280f unchanged. Upstream fdb144e49d31be5afc667a9b104e87de487590b3 is an ancestor. | All 13 upstream replacement tests and 5 nonidentical fork #55 direct visitor controls pass before and after in both locales. |
| Required per-step .m3 recipe replay gate | Separate #55 feature; left untouched. | Its existing qualification remains on #55; not claimed here. |

Mechanical replay is a hash-sealed five-path patch derived from the exact
existing reviewed donor and current upstream. Four paths are changed and
one test is added. No new runtime framework, public interface or core
FindAndReplace code is introduced. Output equals donor exact postimages.
Replay applies 5 then 0; five independent input/occupied-target drifts and
one mixed state refused without mutation in both normal and optimized modes.
The new review commit retains current upstream and #51 ancestry. This is
not a merge of the sync PR or any contributor's default branch.

## Runtime evidence

Actual source-compiled three text operators, four JUnit suites,
stock OpenJDK 21.0.13.1, Maven 3.9.12 and released OpenRewrite 8.90.4
core/test dependencies. Report classpaths have test-classes and
fresh receiver classes first, followed by SDK jars. This is a focused
source qualification, not full upstream Gradle build or current-source
reactor.

| Receiver and locale | Pass/total | Failures |
|---|---:|---:|
| exact upstream en-US | 42/45 | 3 |
| exact upstream tr-TR | 41/45 | 4 |
| corrected en-US | 45/45 | 0 |
| corrected tr-TR | 45/45 | 0 |

The same four test files are used in every arm. Initial isolated harness
omitted javac -parameters, causing Jackson recipe serialization errors
(37/45 in each arm). Retained those initial failure identities and hashes;
fixed the harness compiler metadata, not production code. Final logs
and exact test roster contain real baseline failures and current green
results. No skips. Remaining 42-path conflict review, full Gradle build,
hosted tests and separate #55 sidecar replay integration HOLD. No merge or
deployment.
