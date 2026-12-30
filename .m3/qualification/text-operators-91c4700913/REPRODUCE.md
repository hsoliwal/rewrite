# Replay and test
1. In a disposable checkout of hsoliwal/rewrite pin 91c4700913b45dbd34045c05a782e506fd236868, copy the evidence directory alongside the checkout and run `python3 reconcile.py <checkout>`. Second pass returns zero changes. The sealed Git patch requires all preimages or all postimages.
2. Restore the six original Java files and five selected postimages at their exact paths. SOURCE-LOCK.tsv lists donors; RECEIVER-MANIFEST.tsv binds each change. Use the same final four tests against the three original or three new operator sources. The upstream FindAndReplace.java is unchanged.
3. Use Java 21, Maven 3.9.12 and the POM. For each arm use an independent output:
   `mvn -B -ntp -f pom.xml -DsourceRoot=/absolute/original/rewrite-core -DtestRoot=/absolute/candidate/rewrite-core -DoutputRoot=/absolute/build-en -Dlanguage=en -Dcountry=US test`
   Repeat with candidate sourceRoot and with language=tr, country=TR. Fresh receiver classes precede the 8.90.4 dependency on the Surefire classpath. Initial no-parameters harness is kept only as a negative receipt.
4. Full Gradle and #31 joint conflicts remain distinct. No runtime LLM inference; existing CPU MOP regex/Luhn summary blob b867e15c4819e50b053143444a616f2e3c41378f was run normal and -O with identical output.
