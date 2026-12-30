# SPDX-License-Identifier: Apache-2.0
# WHAT: Invalidate the prior current receipt before any admitted shared write.
# HOW: Stage exactly one NOT_RUN row in the same directory and rename it.
# WHY: A successful prior analysis cannot attest to a new attempt or binding.
# IN: Receipt path; caller holds the attempt lock and supplies fail(message).
# OUT: Ordinary NOT_RUN receipt or explicit refusal; retain ordinary mode bits.
# EFFECTS: Replace the current receipt, never write through an alias.
# COST: One temporary file, chmod and atomic same-directory rename.
# EXAMPLE: reset_analysis_receipt "$receipt" after admission, before scanning.
reset_analysis_receipt() {
  local receipt=$1 stage mask
  local -a mode_arg
  [[ ! -L "$receipt" && ( ! -e "$receipt" || -f "$receipt" ) ]] ||
    fail "M3_RECEIPT_NOT_ORDINARY"
  if [[ -f "$receipt" ]]; then
    mode_arg=(--reference="$receipt")
  else
    mask="$(umask)"
    mode_arg=("$(printf '%03o' "$((0666 & ~8#$mask))")")
  fi
  stage="$(mktemp "${receipt}.reset.XXXXXX")" || fail "M3_RECEIPT_RESET_FAILED"
  if ! printf 'kind\tvalue\nanalysisStatus\tNOT_RUN\n' > "$stage" ||
     ! chmod "${mode_arg[@]}" "$stage" ||
     ! mv -fT -- "$stage" "$receipt"; then
    rm -f -- "$stage"
    fail "M3_RECEIPT_RESET_FAILED"
  fi
}

# WHAT: Validate a free-form value before it enters the two-column receipt.
# HOW: Refuse tab, CR and LF, without logging the value itself.
# WHY: A configuration value must not introduce another field or status row.
# IN: Constant field name and the value; caller provides fail(message).
# OUT: Success for a single line; otherwise fail without executing a recipe.
# EFFECTS: None on valid input; bounded field-only diagnostic on refusal.
# COST: One shell pattern match.
# EXAMPLE: require_receipt_field recipe "$recipe" before staging the receipt.
require_receipt_field() {
  case "$2" in
    *$'\t'*|*$'\r'*|*$'\n'*) fail "M3_RECEIPT_FIELD_CONTROL_CHARACTER:$1" ;;
  esac
}
