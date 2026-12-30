# SPDX-License-Identifier: Apache-2.0
# WHAT: One cooperating bootstrap or analysis owns the inventory and artifacts.
# HOW: Hold an exclusive, nonblocking OS lock on the stable rollout directory
# descriptor until the owning shell (and inheriting children) exits.
# WHY: A contender must not overwrite the owner's manifest or current receipt.
# IN: Existing rollout directory; caller provides fail(message, exit_status).
# OUT: Success retains the descriptor; busy exits 5; lock errors exit 4.
# EFFECTS: Read-only directory open, kernel advisory lock; no lockfile to clean.
# COST: One directory open and one flock, with no polling or lockfile creation.
# EXAMPLE: acquire_attempt_lock "$here" before reaching any shared writer.
acquire_attempt_lock() {
  command -v flock >/dev/null 2>&1 || fail "M3_ATTEMPT_LOCK_UNAVAILABLE"
  exec {m3_attempt_fd}<"$1" || fail "M3_ATTEMPT_LOCK_FAILED"
  local rc
  if flock -x -n -E 5 "$m3_attempt_fd"; then
    return 0
  else
    rc=$?
    if ((rc == 5)); then
      fail "M3_ATTEMPT_BUSY" 5
    fi
    fail "M3_ATTEMPT_LOCK_FAILED"
  fi
}
