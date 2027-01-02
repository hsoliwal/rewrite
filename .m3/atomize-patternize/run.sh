#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

# Resolve the documented relative command in this checkout, even with CDPATH.
here="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
target="$repo/.m3/target/atomize-patternize"
inventory="$here/inventory.tsv"
manifest="$target/source-files.tsv"
receipt="$target/execution-receipt.tsv"
recipe="${SYNEXIA_ATOM_PATTERN_RECIPE:-com.synexia.m3.EveryModuleAtomPatternMastery}"

fail() {
  printf '%s\n' "$1" >&2
  exit "${2:-4}"
}

# Acquire before any shared writer, including initialization of the receipt.
source "$here/attempt-lock.sh"
acquire_attempt_lock "$here"
mkdir -p "$target"
# The receipt describes this admitted invocation, never a previous successful run.
source "$here/receipt-state.sh"
reset_analysis_receipt "$receipt"
[[ -f "$inventory" && ! -L "$inventory" ]] || fail "M3_PLAN_INVENTORY_REQUIRED"
body="$target/source-files.body"
sorted="$target/source-files.sorted"

# Do not accept a partial traversal: process substitution hides find's exit status.
scan="$(mktemp "$target/source-scan.XXXXXX")"
# Keep the current status explicit until a complete receipt can be published.
postflight=''
receipt_rows=()
receipt_mode=''
envelope_stage=''
inventory_snapshot=''
receipt_ready=0
analysis_status=NOT_RUN
# WHAT: Publish exactly one complete result from the current run.
# HOW: Keep the verified rows in the owning shell until every wrapper returns.
# WHY: Build cleanup may remove temporary files before a status is appended.
# IN: Validated TSV rows, original permissions and the final analysis status.
# OUT: Atomic receipt replacement, or an explicit failure before success.
# EFFECTS: One same-directory temporary file and a single rename.
# COST: At most nine retained rows and a terminal status, independent of roots.
# EXAMPLE: A failed wrapper still records the bound root and its FAIL status.
publish_receipt() {
  local stage
  stage="$(mktemp "$target/execution-receipt.XXXXXX")" || fail "M3_RECEIPT_PUBLICATION_FAILED"
  if ! printf '%s\n' "${receipt_rows[@]}" $'analysisStatus\t'"$analysis_status" > "$stage" ||
     ! chmod "$receipt_mode" "$stage" ||
     ! mv -fT -- "$stage" "$receipt"; then
    rm -f -- "$stage"
    fail "M3_RECEIPT_PUBLICATION_FAILED"
  fi
}

finish_receipt() {
  local rc=$?
  trap - EXIT
  rm -f -- "$scan" "$body" "$sorted"
  if [[ -n "$envelope_stage" ]]; then rm -f -- "$envelope_stage"; fi
  if [[ -n "$postflight" ]]; then rm -f -- "$postflight"; fi
  if [[ -n "$inventory_snapshot" ]]; then rm -f -- "$inventory_snapshot"; fi
  if ((receipt_ready)); then
    if ((rc != 0)) && [[ "$analysis_status" != NOT_RUN ]]; then
      analysis_status=FAIL
    fi
    publish_receipt
  fi
  exit "$rc"
}
trap finish_receipt EXIT
inventory_snapshot="$(mktemp "$target/inventory-snapshot.XXXXXX")"
cat -- "$inventory" > "$inventory_snapshot" || fail "M3_INVENTORY_READ_FAILED"
inventory="$inventory_snapshot"
inventory_digest="$(sha256sum < "$inventory" | awk '{print $1}')"
# Validate one inventory snapshot before consuming its declarations.
LC_ALL=C awk -F '\t' '
  NR==1 { if ($0!="kind\tvalue") bad=1; next }
  NF!=2 || $2=="" { bad=1; next }
  $1 ~ /^(schema|mode|root|inspectedFiles|contentRoot|boundRoot|contentFiles|javaFiles|pomFiles)$/ {
    if (++seen[$1]!=1) bad=1
    next
  }
  $1=="pom" || $1=="javaRoot" { next }
  { bad=1 }
  END {
    split("schema mode root inspectedFiles contentRoot boundRoot contentFiles javaFiles pomFiles", required, " ")
    for (i in required) if (seen[required[i]]!=1) bad=1
    exit (bad ? 1 : 0)
  }
' "$inventory" || fail "M3_INVENTORY_SCHEMA_INVALID"
[[ "$(awk -F $'\t' '$1=="schema" {print $2}' "$inventory")" == BOOTSTRAP_V1 ]] || fail "M3_INVENTORY_SCHEMA_INVALID"

# Use the same selection, ordering and byte checks before and after analysis.
snapshot_sources() {
  local output=$1 file rel kind bytes sha bytes_again sha_again
  : > "$body"
  find "$repo" \
      \( -type d \( -name .git -o -name .gradle -o -name .idea -o -name .mvn -o -name target -o -name build -o -name out -o -name node_modules -o -name generated-sources -o -name generated-test-sources -o -name vendor -o -name site-packages \) -prune \) -o \
      \( -type f \( -name '*.java' -o -name pom.xml \) -print0 \) > "$scan" || fail "M3_SOURCE_SCAN_FAILED"

  while IFS= read -r -d '' file; do
    case "$file" in
      "$repo"/*) rel="${file#"$repo"/}" ;;
      *) fail "M3_SOURCE_PATH_ESCAPE:$file" ;;
    esac
    case "$rel" in
      *$'\n'*|*$'\r'*|*$'\t'*) fail "M3_SOURCE_PATH_CONTROL_CHARACTER" ;;
    esac
    [[ -f "$file" && ! -L "$file" ]] || fail "M3_SOURCE_NOT_ORDINARY:$rel"
    if [[ "${file##*/}" == pom.xml ]]; then
      kind=POM
    else
      kind=JAVA
    fi
    bytes="$(wc -c < "$file" | tr -d '[:space:]')"
    sha="$(sha256sum < "$file" | awk '{print $1}')"
    bytes_again="$(wc -c < "$file" | tr -d '[:space:]')"
    sha_again="$(sha256sum < "$file" | awk '{print $1}')"
    [[ "$bytes" == "$bytes_again" && "$sha" == "$sha_again" ]] || \
      fail "M3_SOURCE_CHANGED_DURING_SCAN:$rel"
    printf '%s\t%s\t%s\t%s\n' "$kind" "$rel" "$bytes_again" "$sha_again" >> "$body"
  done < "$scan"

  LC_ALL=C sort -t $'\t' -k2,2 -k1,1 "$body" > "$sorted"
  {
    printf 'kind\tpath\tbytes\tsha256\n'
    cat "$sorted"
  } > "$output"
  rm -f -- "$body" "$sorted"
}

snapshot_sources "$manifest"
content_root="$(sha256sum < "$manifest" | awk '{print $1}')"
content_files="$(( $(wc -l < "$manifest") - 1 ))"
expected_content_root="$(awk -F $'\t' '$1=="contentRoot" {print $2}' "$inventory")"
expected_content_files="$(awk -F $'\t' '$1=="contentFiles" {print $2}' "$inventory")"
expected_mode="$(awk -F $'\t' '$1=="mode" {print $2}' "$inventory")"
[[ "$expected_content_root" =~ ^[0-9a-f]{64}$ ]] || fail "M3_CONTENT_ROOT_REQUIRED"
[[ "$expected_content_files" =~ ^[0-9]+$ ]] || fail "M3_CONTENT_FILE_COUNT_REQUIRED"
[[ "$content_root" == "$expected_content_root" ]] || fail "M3_SOURCE_CONTENT_DRIFT expected=$expected_content_root actual=$content_root"
[[ "$content_files" == "$expected_content_files" ]] || fail "M3_SOURCE_FILE_SET_DRIFT expected=$expected_content_files actual=$content_files"

# Materialize the manifest roster once for both root checks and invocation.
pom_values="$(awk -F $'\t' 'NR>1 && $1=="POM" {print $2}' "$manifest")"
java_values="$(awk -F $'\t' 'NR>1 && $1=="JAVA" {print $2}' "$manifest")"
root_values="$(
  while IFS= read -r rel; do
    [[ -n "$rel" ]] || continue
    case "$rel" in
      src/main/java/*) root='src/main/java' ;;
      */src/main/java/*) root="${rel%%/src/main/java/*}/src/main/java" ;;
      src/test/java/*) root='src/test/java' ;;
      */src/test/java/*) root="${rel%%/src/test/java/*}/src/test/java" ;;
      src/it/java/*) root='src/it/java' ;;
      */src/it/java/*) root="${rel%%/src/it/java/*}/src/it/java" ;;
      src/integrationTest/java/*) root='src/integrationTest/java' ;;
      */src/integrationTest/java/*) root="${rel%%/src/integrationTest/java/*}/src/integrationTest/java" ;;
      *) root="$(dirname "$rel")" ;;
    esac
    printf '%s\n' "$root"
  done <<< "$java_values" | LC_ALL=C sort -u
)"
pom_rel=()
roots=()
while IFS= read -r rel; do
  if [[ -n "$rel" ]]; then pom_rel+=("$rel"); fi
done <<< "$pom_values"
while IFS= read -r root; do
  if [[ -n "$root" ]]; then roots+=("$root"); fi
done <<< "$root_values"

java_files="$(awk -F $'\t' 'NR>1 && $1=="JAVA" {n++} END {print n+0}' "$manifest")"
if ((java_files == 0)); then
  mode=NO_JAVA_SOURCE_ROOTS
elif ((${#pom_rel[@]})); then
  mode=MAVEN_REACTOR
else
  mode=EXTERNAL_ENVELOPE
fi
[[ "$mode" == "$expected_mode" ]] || fail "M3_PLAN_MODE_DRIFT expected=$expected_mode actual=$mode"
[[ "$java_files" == "$(awk -F $'\t' '$1=="javaFiles" {print $2}' "$inventory")" &&
   "${#pom_rel[@]}" == "$(awk -F $'\t' '$1=="pomFiles" {print $2}' "$inventory")" ]] ||
  fail "M3_PLAN_COUNT_DRIFT"
[[ "$pom_values" == "$(awk -F $'\t' '$1=="pom" {print $2}' "$inventory")" &&
   "$root_values" == "$(awk -F $'\t' '$1=="javaRoot" {print $2}' "$inventory")" ]] ||
  fail "M3_PLAN_ROSTER_DRIFT"

# Bootstrap inspectedFiles is historical, not a live non-Java file count.
inspected_files="$(awk -F $'\t' '$1=="inspectedFiles" {print $2}' "$inventory")"
[[ "$inspected_files" =~ ^(0|[1-9][0-9]{0,17})$ ]] && ((inspected_files >= content_files)) ||
  fail "M3_INSPECTED_COUNT_INVALID"
pom_join="${pom_values//$'\n'/$'\037'}"
root_join="${root_values//$'\n'/$'\037'}"
# Recompute the exact existing versioned bootstrap format.
plan_root="$(
  printf '%s\n%s\n%s\n%s\n%s' 'M3-REPOSITORY-ATOM-PATTERN-BOOTSTRAP/1' "$mode" "$pom_join" "$root_join" "$inspected_files" |
  sha256sum | awk '{print $1}'
)"
bound_root="$(
  printf '%s\n%s\n%s' 'M3-REPOSITORY-ATOM-PATTERN-BOOTSTRAP-BOUND/1' "$plan_root" "$content_root" |
  sha256sum | awk '{print $1}'
)"
[[ "$plan_root" == "$(awk -F $'\t' '$1=="root" {print $2}' "$inventory")" ]] ||
  fail "M3_PLAN_ROOT_DRIFT"
[[ "$bound_root" == "$(awk -F $'\t' '$1=="boundRoot" {print $2}' "$inventory")" ]] ||
  fail "M3_BOUND_ROOT_DRIFT"

require_receipt_field recipe "$recipe"
receipt_mode="$(stat -c '%a' -- "$receipt")" || fail "M3_RECEIPT_PUBLICATION_FAILED"
receipt_rows=(
  $'kind\tvalue'
  $'mode\t'"$mode"
  $'contentRoot\t'"$content_root"
  $'contentFiles\t'"$content_files"
  $'inventoryRoot\t'"$plan_root"
  $'boundRoot\t'"$bound_root"
  $'recipe\t'"$recipe"
)
receipt_ready=1

if ((java_files == 0)); then
  analysis_status=NO_JAVA_SOURCE_ROOTS
  echo "NO_JAVA_SOURCE_ROOTS"
  exit 0
fi

version="${SYNEXIA_RECIPE_VERSION:?set SYNEXIA_RECIPE_VERSION to an installed synexia-openrewrite-recipes version}"
plugin="${SYNEXIA_REWRITE_PLUGIN_VERSION:-5.23.1}"
artifact="com.synexia:synexia-openrewrite-recipes:${version}"
require_receipt_field recipeArtifact "$artifact"
require_receipt_field pluginVersion "$plugin"
receipt_rows+=($'recipeArtifact\t'"$artifact" $'pluginVersion\t'"$plugin")

if [[ -x "$repo/mvnw" ]]; then
  maven=("$repo/mvnw")
elif command -v mvn >/dev/null 2>&1; then
  maven=("$(command -v mvn)")
else
  fail "MAVEN_REQUIRED" 2
fi

rewrite() {
  analysis_status=FAIL
  "${maven[@]}" -B -ntp "$@" \
    "org.openrewrite.maven:rewrite-maven-plugin:${plugin}:dryRunNoFork" \
    "-Drewrite.recipeArtifactCoordinates=${artifact}" \
    "-Drewrite.activeRecipes=${recipe}" \
    -Drewrite.exportDatatables=true \
    -Drewrite.failOnInvalidActiveRecipes=true \
    -Drewrite.failOnDryRunResults=false
}

# A successful tool exit cannot confirm that its inputs are still current.
finish_analysis() {
  local current_root
  postflight="$(mktemp "$target/postflight.XXXXXX")"
  snapshot_sources "$postflight"
  current_root="$(sha256sum < "$postflight" | awk '{print $1}')"
  [[ "$current_root" == "$content_root" ]] || fail "M3_POSTFLIGHT_CONTENT_DRIFT M3_SOURCE_CHANGED_DURING_ANALYSIS"
  [[ -f "$manifest" && ! -L "$manifest" ]] ||
    fail "M3_POSTFLIGHT_MANIFEST_DRIFT M3_SOURCE_CHANGED_DURING_ANALYSIS"
  cmp -s -- "$postflight" "$manifest" || fail "M3_POSTFLIGHT_MANIFEST_DRIFT M3_SOURCE_CHANGED_DURING_ANALYSIS"
  # Both files live on disk. Retain the original digest across the Maven calls.
  [[ -f "$here/inventory.tsv" && ! -L "$here/inventory.tsv" &&
     -f "$inventory_snapshot" && ! -L "$inventory_snapshot" ]] ||
    fail "M3_POSTFLIGHT_INVENTORY_DRIFT"
  [[ "$(sha256sum < "$inventory_snapshot" | awk '{print $1}')" == "$inventory_digest" ]] ||
    fail "M3_POSTFLIGHT_INVENTORY_DRIFT"
  cmp -s -- "$inventory_snapshot" "$here/inventory.tsv" || fail "M3_POSTFLIGHT_INVENTORY_DRIFT"
  analysis_status=PASS
}

if ((${#pom_rel[@]} > 4096)); then
  fail "MAVEN_POM_LIMIT" 3
fi

if ((${#pom_rel[@]})); then
  for rel in "${pom_rel[@]}"; do
    rewrite -N -f "$repo/$rel"
  done
  finish_analysis
  exit 0
fi

if ((${#roots[@]} == 0)); then
  fail "NO_JAVA_SOURCE_ROOTS"
fi
if ((${#roots[@]} > 4096)); then
  fail "REPOSITORY_SOURCE_ROOT_LIMIT" 3
fi

# WHAT: Bind each external Maven invocation to the generated input.
# HOW: Compare the ordinary POM bytes with the in-memory template digest.
# WHY: The Java/POM scan deliberately prunes the generated target tree.
# IN: External POM path and expected SHA-256 from the staged template.
# OUT: Success or M3_ENVELOPE_POM_DRIFT before another root can run.
# EFFECTS: Read one small file without changing inventory or receipt fields.
# COST: One hash per check, independent of repository size.
# EXAMPLE: Check immediately before and after a successful wrapper invocation.
require_envelope_pom() {
  local observed
  [[ -f "$pom" && ! -L "$pom" ]] || fail "M3_ENVELOPE_POM_DRIFT"
  observed="$(sha256sum < "$pom" | awk '{print $1}')" || fail "M3_ENVELOPE_POM_DRIFT"
  [[ "$observed" == "$envelope_digest" ]] || fail "M3_ENVELOPE_POM_DRIFT"
}

pom="$target/pom.xml"
[[ ! -L "$pom" && ( ! -e "$pom" || -f "$pom" ) ]] || fail "M3_ENVELOPE_POM_NOT_ORDINARY"
envelope_stage="$(mktemp "$target/envelope-stage.XXXXXX")"
envelope_digest="$(tee "$envelope_stage" <<'POM' | sha256sum | awk '{print $1}'
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.synexia.analysis</groupId>
  <artifactId>external-donor-analysis-envelope</artifactId>
  <version>1.0-SNAPSHOT</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <build>
    <sourceDirectory>${m3.source.root}</sourceDirectory>
  </build>
</project>
POM
)"
if [[ -f "$pom" ]]; then
  chmod --reference="$pom" "$envelope_stage"
else
  mask="$(umask)"
  chmod "$(printf '%03o' "$((0666 & ~8#$mask))")" "$envelope_stage"
fi
mv -fT -- "$envelope_stage" "$pom"
envelope_stage=''

for root in "${roots[@]}"; do
  require_envelope_pom
  rewrite -f "$pom" "-Dm3.source.root=$repo/$root"
  require_envelope_pom
done
finish_analysis
