#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the actual shell entry points with temporary isolated repositories."""
import os
import hashlib
from pathlib import Path
import shutil
import shlex
import signal
import time
import subprocess
import tempfile
import unittest

BASE = Path(__file__).resolve().parent

class ScanFailure(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name) / "repo"
        self.scripts = self.root / ".m3/atomize-patternize"
        self.scripts.mkdir(parents=True)
        for name in ("run.sh", "bootstrap.sh", "attempt-lock.sh", "receipt-state.sh"):
            shutil.copyfile(BASE / name, self.scripts / name)
        self.target = self.root / ".m3/target/atomize-patternize"
        self.bin = Path(self.temp.name) / "bin"
        self.bin.mkdir()
        self.env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ["PATH"])
        self.inventory = self.scripts / "inventory.tsv"
        self.receipt = self.target / "execution-receipt.tsv"

    def tearDown(self):
        self.doCleanups()
        self.temp.cleanup()

    def invoke(self, name):
        completed = subprocess.run(["bash", str(self.scripts / name)], env=self.env,
                                   capture_output=True, text=True, check=False)
        print(f"boundary={name} status={completed.returncode} stdout={completed.stdout.strip()!r} stderr={completed.stderr.strip()!r}")
        return completed

    def fail_find(self, partial=False):
        # The exact search returns a possible prefix and then an I/O failure.
        find = self.bin / "find"
        payload = 'printf "%s\\0" "$1/pom.xml"\n' if partial else ""
        find.write_text("#!/bin/sh\n" + payload + "echo simulated-traversal-failure >&2\nexit 1\n")
        find.chmod(0o755)

    def assert_refusal(self, result):
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("M3_SOURCE_SCAN_FAILED", result.stderr)

    def test_bootstrap_refuses_empty_failed_traversal(self):
        self.fail_find()
        self.assert_refusal(self.invoke("bootstrap.sh"))
        self.assertFalse(self.inventory.exists())

    def test_bootstrap_refuses_partial_failed_traversal(self):
        (self.root / "pom.xml").write_text("<project/>")
        self.fail_find(partial=True)
        self.assert_refusal(self.invoke("bootstrap.sh"))
        self.assertFalse(self.inventory.exists())

    def test_run_refuses_failed_scan_matching_empty_manifest(self):
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.fail_find()
        self.assert_refusal(self.invoke("run.sh"))
        self.assertIn("analysisStatus\tNOT_RUN", self.receipt.read_text())
        self.assertNotIn("analysisStatus\tNO_JAVA_SOURCE_ROOTS", self.receipt.read_text())

    def test_run_refuses_failed_scan_matching_partial_manifest(self):
        (self.root / "pom.xml").write_text("<project/>")
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.fail_find(partial=True)
        self.assert_refusal(self.invoke("run.sh"))

    def test_failed_rebind_preserves_previous_inventory(self):
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        initial = self.inventory.read_bytes()
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        self.fail_find()
        self.assert_refusal(self.invoke("bootstrap.sh"))
        self.assertEqual(self.inventory.read_bytes(), initial)

    def test_missing_inventory_invalidates_current_receipt(self):
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.inventory.unlink()
        result = self.invoke("run.sh")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("M3_PLAN_INVENTORY_REQUIRED", result.stderr)
        self.assertIn("analysisStatus\tNOT_RUN", self.receipt.read_text())

    def test_stale_success_not_current_after_drift(self):
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.assertIn("analysisStatus\tNO_JAVA_SOURCE_ROOTS", self.receipt.read_text())
        (self.root / "Changed.java").write_text("class Changed {}")
        result = self.invoke("run.sh")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("M3_SOURCE_CONTENT_DRIFT", result.stderr)
        self.assertIn("analysisStatus\tNOT_RUN", self.receipt.read_text())
        self.assertNotIn("analysisStatus\tNO_JAVA_SOURCE_ROOTS", self.receipt.read_text())

    def test_java_recipe_entrypoint_pass_and_preflight_refusal(self):
        (self.root / "Main.java").write_text("class Main {}")
        (self.root / "pom.xml").write_text("<project/>")
        wrapper = self.root / "mvnw"
        attempts = Path(self.temp.name) / "maven-calls"
        wrapper.write_text("#!/bin/sh\nprintf '%s\\n' invoked >> \"$M3_TEST_CALLS\"\n")
        wrapper.chmod(0o755)
        self.env["M3_TEST_CALLS"] = str(attempts)
        self.env["SYNEXIA_RECIPE_VERSION"] = "fixture"
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.assertIn("analysisStatus\tPASS", self.receipt.read_text())
        self.assertEqual(attempts.read_text(), "invoked\n")
        self.fail_find()
        self.assert_refusal(self.invoke("run.sh"))
        self.assertIn("analysisStatus\tNOT_RUN", self.receipt.read_text())
        self.assertEqual(attempts.read_text(), "invoked\n")

    def test_healthy_inventory_and_receipt_replay_identical(self):
        (self.root / "pom.xml").write_text("<project/>")
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        initial = self.inventory.read_bytes()
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        first = self.receipt.read_bytes()
        self.assertEqual(self.invoke("run.sh").returncode, 0)
        self.assertEqual(self.inventory.read_bytes(), initial)
        self.assertEqual(self.receipt.read_bytes(), first)

    def java_setup(self, reactor=True, exit_code=0):
        (self.root / "Main.java").write_text("class Main {}")
        if reactor:
            (self.root / "pom.xml").write_text("<project/>")
        wrapper = self.root / "mvnw"
        wrapper.write_text(f"#!/bin/sh\nprintf '%s\\n' invoked >> \"$M3_TEST_CALLS\"\nexit {exit_code}\n")
        wrapper.chmod(0o755)
        calls = Path(self.temp.name) / "maven-calls"
        self.env["M3_TEST_CALLS"] = str(calls)
        self.env["SYNEXIA_RECIPE_VERSION"] = "fixture"
        self.assertEqual(self.invoke("bootstrap.sh").returncode, 0)
        return calls

    def assert_status(self, value):
        rows = [line.split("\t", 1)[1] for line in self.receipt.read_text().splitlines()
                if line.startswith("analysisStatus\t")]
        self.assertEqual([value], rows)

    def test_missing_recipe_version_has_explicit_not_run(self):
        calls = self.java_setup()
        self.env.pop("SYNEXIA_RECIPE_VERSION")
        result = self.invoke("run.sh")
        self.assertNotEqual(0, result.returncode)
        self.assert_status("NOT_RUN")
        self.assertFalse(calls.exists())

    def test_failed_maven_reactor_has_explicit_fail(self):
        calls = self.java_setup(exit_code=17)
        result = self.invoke("run.sh")
        self.assertEqual(17, result.returncode)
        self.assert_status("FAIL")
        self.assertEqual("invoked\n", calls.read_text())

    def test_failed_external_envelope_has_explicit_fail(self):
        calls = self.java_setup(reactor=False, exit_code=19)
        result = self.invoke("run.sh")
        self.assertEqual(19, result.returncode)
        self.assert_status("FAIL")
        self.assertEqual("invoked\n", calls.read_text())

    def test_success_then_failed_maven_has_one_current_status(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")
        first = self.receipt.read_bytes()
        self.receipt.chmod(0o640)
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assertEqual(first, self.receipt.read_bytes())
        self.assertEqual(0o640, self.receipt.stat().st_mode & 0o777)
        # Wrapper is outside the Java/POM content manifest.
        wrapper = self.root / "mvnw"
        wrapper.write_text("#!/bin/sh\nexit 23\n")
        self.assertEqual(23, self.invoke("run.sh").returncode)
        self.assert_status("FAIL")


    def alter_inventory(self, field, value, *, rehash=False, duplicate=False):
        rows = [line.split("\t", 1) for line in self.inventory.read_text().splitlines()]
        if duplicate:
            rows.append([field, value])
        else:
            for row in rows:
                if row[0] == field:
                    row[1] = value
        if rehash:
            single = dict(rows)
            plan = "\n".join(["M3-REPOSITORY-ATOM-PATTERN-BOOTSTRAP/1", single["mode"],
                              "\x1f".join(v for k, v in rows if k == "pom"),
                              "\x1f".join(v for k, v in rows if k == "javaRoot"),
                              single["inspectedFiles"]])
            root = hashlib.sha256(plan.encode()).hexdigest()
            if field == "root":
                root = value
            for row in rows:
                if row[0] == "root":
                    row[1] = root
                elif row[0] == "boundRoot":
                    row[1] = hashlib.sha256("\n".join([
                        "M3-REPOSITORY-ATOM-PATTERN-BOOTSTRAP-BOUND/1",
                        root, single["contentRoot"]]).encode()).hexdigest()
        self.inventory.write_text("".join("\t".join(row) + "\n" for row in rows))

    def assert_inventory_refused(self, result, calls):
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_", result.stderr)
        self.assert_status("NOT_RUN")
        self.assertFalse(calls.exists())

    def test_forged_bound_root_is_refused_before_recipe(self):
        calls = self.java_setup()
        self.alter_inventory("boundRoot", "0" * 64)
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_forged_plan_root_with_consistent_bound_is_refused(self):
        calls = self.java_setup()
        self.alter_inventory("root", "0" * 64, rehash=True)
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_resealed_wrong_pom_roster_is_refused(self):
        calls = self.java_setup()
        self.alter_inventory("pom", "unrelated/pom.xml", rehash=True)
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_resealed_wrong_java_root_roster_is_refused(self):
        calls = self.java_setup()
        self.alter_inventory("javaRoot", "unrelated", rehash=True)
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_wrong_java_count_is_refused(self):
        calls = self.java_setup()
        self.alter_inventory("javaFiles", "7")
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_duplicate_schema_is_refused(self):
        calls = self.java_setup()
        self.alter_inventory("schema", "BOOTSTRAP_V1", duplicate=True)
        self.assert_inventory_refused(self.invoke("run.sh"), calls)

    def test_non_java_changes_still_preserve_content_bound_contract(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        first = self.receipt.read_bytes()
        (self.root / "docs.txt").write_text("out of scope")
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assertEqual(first, self.receipt.read_bytes())

    def during_analysis(self, action, *, reactor=True):
        """WHAT: Observe the last selected snapshot when a wrapper acts.
        HOW: Run a fixed fixture action after preflight, then check custody.
        WHY: The published receipt must describe the original manifest.
        """
        calls = self.java_setup(reactor=reactor)
        expected = (self.target / "source-files.tsv").read_bytes()
        (self.root / "mvnw").write_text(
            '#!/bin/sh\nset -eu\ncd "$(dirname "$0")"\n'
            'echo invoked >> "$M3_TEST_CALLS"\n' + action + '\n')
        result = self.invoke("run.sh")
        self.assertEqual("invoked\n", calls.read_text())
        self.assertEqual(expected, (self.target / "source-files.tsv").read_bytes())
        self.assertFalse(list(self.target.glob("postflight.*")))
        return result

    def test_reactor_rejects_same_size_source_edit(self):
        result = self.during_analysis("printf 'class Next {}' > Main.java")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_SOURCE_CHANGED_DURING_ANALYSIS", result.stderr)
        self.assert_status("FAIL")

    def test_external_envelope_rejects_new_source(self):
        result = self.during_analysis("printf 'class New {}' > New.java", reactor=False)
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_SOURCE_CHANGED_DURING_ANALYSIS", result.stderr)
        self.assert_status("FAIL")

    def test_reactor_rejects_removed_pom(self):
        result = self.during_analysis("rm pom.xml")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_SOURCE_CHANGED_DURING_ANALYSIS", result.stderr)
        self.assert_status("FAIL")

    def test_failed_final_scan_never_publishes_pass(self):
        self.env["M3_TEST_FIND"] = shutil.which("find")
        finder = self.bin / "find"
        finder.write_text('#!/bin/sh\n[ ! -e "$1/after-analysis" ] || exit 1\n'
                          'exec "$M3_TEST_FIND" "$@"\n')
        finder.chmod(0o755)
        result = self.during_analysis("touch after-analysis")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_SOURCE_SCAN_FAILED", result.stderr)
        self.assert_status("FAIL")

    def test_maven_failure_precedes_recheck(self):
        result = self.during_analysis("rm Main.java\nexit 25")
        self.assertEqual(25, result.returncode)
        self.assert_status("FAIL")

    def test_ignored_outputs_still_allow_pass(self):
        result = self.during_analysis("mkdir target\ntouch target/Generated.java docs.txt")
        self.assertEqual(0, result.returncode)
        self.assert_status("PASS")

    def run_with_change(self, command, *, reactor=True):
        """Change a temporary repository inside an otherwise successful invocation."""
        self.java_setup(reactor=reactor)
        baseline = self.invoke("run.sh")
        self.assertEqual(0, baseline.returncode)
        self.assert_status("PASS")
        first = self.receipt.read_bytes()
        manifest = self.target / "source-files.tsv"
        original = manifest.read_bytes()
        wrapper = self.root / "mvnw"
        wrapper.write_text('#!/bin/sh\nset -eu\ncd "$(dirname "$0")"\n' + command + '\n')
        result = self.invoke("run.sh")
        self.assertEqual(original, manifest.read_bytes())
        self.assertFalse(list(self.target.glob("postflight.*")))
        return result, first

    def test_reactor_java_drift_after_success_fails_analysis(self):
        result, _ = self.run_with_change("echo 'class Changed {}' > Main.java")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_POSTFLIGHT_CONTENT_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_reactor_pom_loss_after_success_fails_analysis(self):
        result, _ = self.run_with_change("rm pom.xml")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_POSTFLIGHT_CONTENT_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_external_envelope_source_addition_fails_analysis(self):
        result, _ = self.run_with_change("echo 'class Added {}' > Added.java", reactor=False)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_POSTFLIGHT_CONTENT_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_incomplete_postflight_cannot_publish_success(self):
        # Trigger the failure from the wrapper, after a healthy preflight.
        control = self.bin / "find"
        system_find = shutil.which("find")
        self.assertIsNotNone(system_find)
        control.write_text('#!/bin/sh\nif test -f "$1/break-scan"; then exit 1; fi\n'
                           'exec "' + system_find + '" "$@"\n')
        control.chmod(0o755)
        result, _ = self.run_with_change("touch break-scan")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_SOURCE_SCAN_FAILED", result.stderr)
        self.assert_status("FAIL")

    def test_replaced_inventory_cannot_publish_success(self):
        result, _ = self.run_with_change("rm .m3/atomize-patternize/inventory.tsv")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_POSTFLIGHT_INVENTORY_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_removed_manifest_cannot_publish_success(self):
        self.java_setup()
        wrapper = self.root / "mvnw"
        wrapper.write_text('#!/bin/sh\ncd "$(dirname "$0")" || exit 1\n'
                           'rm .m3/target/atomize-patternize/source-files.tsv\n')
        result = self.invoke("run.sh")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("M3_POSTFLIGHT_MANIFEST_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_out_of_scope_output_preserves_receipt(self):
        result, first = self.run_with_change("mkdir -p target; touch report.txt target/Generated.java")
        self.assertEqual(0, result.returncode)
        self.assert_status("PASS")
        self.assertEqual(first, self.receipt.read_bytes())

    def test_wrapper_failure_keeps_its_exit_even_after_drift(self):
        result, _ = self.run_with_change("rm Main.java\nexit 31")
        self.assertEqual(31, result.returncode)
        self.assert_status("FAIL")

    def test_same_bytes_via_inventory_alias_requires_rebinding(self):
        result, _ = self.run_with_change(
            "cd .m3/atomize-patternize\n"
            "mv inventory.tsv previous.tsv\n"
            "ln -s previous.tsv inventory.tsv")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_POSTFLIGHT_INVENTORY_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_inventory_rewrite_must_match_preflight_bytes(self):
        result, _ = self.run_with_change(
            "printf 'updated\\n' >> .m3/atomize-patternize/inventory.tsv\n"
            "cp .m3/atomize-patternize/inventory.tsv .m3/target/atomize-patternize/inventory-snapshot.*")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_POSTFLIGHT_INVENTORY_DRIFT", result.stderr)
        self.assert_status("FAIL")


    def assert_manifest_digests(self):
        manifest = self.target / "source-files.tsv"
        for row in manifest.read_text().splitlines()[1:]:
            kind, rel, size, digest = row.split("\t")
            data = (self.root / rel).read_bytes()
            print(f"scope={kind} boundary=verify-digest expected={hashlib.sha256(data).hexdigest()} observed={digest}")
            self.assertEqual(str(len(data)), size)
            self.assertEqual(hashlib.sha256(data).hexdigest(), digest)
        inventory = dict(line.split("\t") for line in self.inventory.read_text().splitlines()[1:]
                         if not line.startswith(("pom\t", "javaRoot\t")))
        self.assertEqual(hashlib.sha256(manifest.read_bytes()).hexdigest(), inventory["contentRoot"])

    def test_backslash_in_module_path_keeps_canonical_source_digests(self):
        module = self.root / "module\\literal"
        module.mkdir()
        (module / "pom.xml").write_text("<project/>")
        (module / "Main.java").write_text("class Main {}")
        calls = self.java_setup()
        self.assert_manifest_digests()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_manifest_digests()
        self.assert_status("PASS")
        self.assertTrue(calls.exists())

    def test_backslash_in_repository_path_keeps_canonical_manifest_root(self):
        renamed = self.root.with_name("repo\\literal")
        self.root.rename(renamed)
        self.root = renamed
        self.scripts = self.root / ".m3/atomize-patternize"
        self.target = self.root / ".m3/target/atomize-patternize"
        self.inventory = self.scripts / "inventory.tsv"
        self.receipt = self.target / "execution-receipt.tsv"
        calls = self.java_setup()
        self.assert_manifest_digests()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_manifest_digests()
        self.assert_status("PASS")
        self.assertTrue(calls.exists())

    def hold_owner(self, entry, phase):
        # A real process waits at a known callee, not an assumed scheduling delay.
        marker = Path(self.temp.name) / "owner-started"
        release = Path(self.temp.name) / "owner-release"
        self.env.update(M3_TEST_ROLE="contender", M3_TEST_STARTED=str(marker),
                        M3_TEST_RELEASE=str(release), SYNEXIA_REBIND_INVENTORY="1")
        if phase == "maven":
            hook = self.root / "mvnw"
            tail = 'printf "%s\\n" "$M3_TEST_ROLE" >> "$M3_TEST_CALLS"\n'
        else:
            hook = self.bin / "find"
            real_find = shutil.which("find")
            tail = 'exec ' + shlex.quote(real_find) + ' "$@"\n'
        hook.write_text(
            '#!/bin/sh\nif [ "$M3_TEST_ROLE" = owner ]; then\n'
            '  : > "$M3_TEST_STARTED"\n'
            '  while [ ! -f "$M3_TEST_RELEASE" ]; do sleep 0.02; done\n'
            'fi\n' + tail)
        hook.chmod(0o755)
        env = dict(self.env, M3_TEST_ROLE="owner")
        owner = subprocess.Popen(["bash", str(self.scripts / entry)], env=env,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 text=True, start_new_session=True)
        self.addCleanup(self.stop_owner, owner, release)
        deadline = time.monotonic() + 10
        while not marker.exists():
            if owner.poll() is not None or time.monotonic() > deadline:
                self.fail("owner did not reach " + phase)
            time.sleep(0.01)
        print(f"scope={entry} callee={phase} phase=entered outcome=observed")
        return owner, release

    def stop_owner(self, owner, release):
        release.touch()
        try:
            owner.communicate(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(owner.pid, signal.SIGKILL)
            owner.communicate(timeout=10)

    def contend(self, entry):
        before = {p: p.read_bytes() for p in (self.inventory, self.receipt,
                  self.target / "source-files.tsv") if p.exists()}
        result = subprocess.run(["bash", str(self.scripts / entry)], env=self.env,
                                capture_output=True, text=True, timeout=10)
        print(f"scope={entry} callee=attempt-lock phase=exit status={result.returncode} stderr={result.stderr.strip()!r}")
        self.assertEqual(5, result.returncode)
        self.assertIn("M3_ATTEMPT_BUSY", result.stderr)
        for path, content in before.items():
            self.assertEqual(content, path.read_bytes(), str(path))
        if self.receipt not in before:
            self.assertFalse(self.receipt.exists())

    def assert_owner_finishes(self, owner, release):
        release.touch()
        out, err = owner.communicate(timeout=10)
        print(f"scope=owner phase=exit status={owner.returncode} stdout={out.strip()!r} stderr={err.strip()!r}")
        self.assertEqual(0, owner.returncode, err)

    def test_run_rejects_simultaneous_run_without_clobber(self):
        calls = self.java_setup()
        owner, release = self.hold_owner("run.sh", "maven")
        self.assert_status("NOT_RUN")
        self.contend("run.sh")
        self.assertFalse(calls.exists())
        self.assert_owner_finishes(owner, release)
        self.assert_status("PASS")
        self.assertEqual("owner\n", calls.read_text())

    def test_run_rejects_simultaneous_rebind(self):
        self.java_setup()
        owner, release = self.hold_owner("run.sh", "maven")
        self.contend("bootstrap.sh")
        self.assert_owner_finishes(owner, release)
        self.assert_status("PASS")

    def test_rebind_rejects_simultaneous_run(self):
        self.java_setup()
        owner, release = self.hold_owner("bootstrap.sh", "find")
        self.contend("run.sh")
        self.assert_owner_finishes(owner, release)
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")

    def test_rebind_rejects_simultaneous_rebind(self):
        self.java_setup()
        owner, release = self.hold_owner("bootstrap.sh", "find")
        self.contend("bootstrap.sh")
        self.assert_owner_finishes(owner, release)
        self.assertEqual(0, self.invoke("bootstrap.sh").returncode)

    def test_owner_group_death_releases_lock(self):
        self.java_setup()
        owner, release = self.hold_owner("run.sh", "maven")
        self.contend("run.sh")
        os.killpg(owner.pid, signal.SIGKILL)
        owner.communicate(timeout=10)
        self.assertEqual(-signal.SIGKILL, owner.returncode)
        release.touch()
        self.assert_status("NOT_RUN")
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")

    def test_lock_error_does_not_replace_receipt_or_manifest(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        before = [p.read_bytes() for p in (self.inventory, self.receipt, self.target / "source-files.tsv")]
        hook = self.bin / "flock"
        hook.write_text("#!/bin/sh\nexit 74\n")
        hook.chmod(0o755)
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        for entry in ("run.sh", "bootstrap.sh"):
            result = self.invoke(entry)
            self.assertEqual(4, result.returncode)
            self.assertIn("M3_ATTEMPT_LOCK_FAILED", result.stderr)
            self.assertEqual(before, [p.read_bytes() for p in
                             (self.inventory, self.receipt, self.target / "source-files.tsv")])
        hook.unlink()
        self.assertEqual(0, self.invoke("run.sh").returncode)



    def test_missing_flock_fails_closed_before_shared_writes(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        paths = (self.inventory, self.receipt, self.target / "source-files.tsv")
        before = [p.read_bytes() for p in paths]
        (self.bin / "dirname").symlink_to(shutil.which("dirname"))
        env = dict(self.env, PATH=str(self.bin), SYNEXIA_REBIND_INVENTORY="1")
        for entry in ("run.sh", "bootstrap.sh"):
            result = subprocess.run([shutil.which("bash"), str(self.scripts / entry)],
                                    env=env, capture_output=True, text=True, timeout=10)
            print(f"scope={entry} callee=attempt-lock phase=missing-tool status={result.returncode} stderr={result.stderr.strip()!r}")
            self.assertEqual(4, result.returncode)
            self.assertIn("M3_ATTEMPT_LOCK_UNAVAILABLE", result.stderr)
            self.assertEqual(before, [p.read_bytes() for p in paths])


    def assert_reset_receipt(self):
        self.assertEqual(b"kind\tvalue\nanalysisStatus\tNOT_RUN\n", self.receipt.read_bytes())

    def test_new_binding_invalidates_previous_pass(self):
        calls = self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")
        prior = self.inventory.read_bytes()
        (self.root / "Main.java").write_text("class Main { int x; }")
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        self.assertEqual(0, self.invoke("bootstrap.sh").returncode)
        self.assertNotEqual(prior, self.inventory.read_bytes())
        self.assert_reset_receipt()
        self.assertEqual("invoked\n", calls.read_text())
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")

    def test_admitted_failed_rebind_invalidates_old_pass(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        before = self.inventory.read_bytes()
        manifest = self.target / "source-files.tsv"
        initial_manifest = manifest.read_bytes()
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        self.fail_find()
        self.assert_refusal(self.invoke("bootstrap.sh"))
        self.assertEqual(before, self.inventory.read_bytes())
        self.assertEqual(initial_manifest, manifest.read_bytes())
        self.assert_reset_receipt()

    def test_equal_rebind_invalidates_previous_attempt_and_preserves_mode(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.receipt.chmod(0o640)
        before = self.inventory.read_bytes()
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        self.assertEqual(0, self.invoke("bootstrap.sh").returncode)
        self.assertEqual(before, self.inventory.read_bytes())
        self.assert_reset_receipt()
        self.assertEqual(0o640, self.receipt.stat().st_mode & 0o777)
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")
        self.assertEqual(0o640, self.receipt.stat().st_mode & 0o777)

    def test_unadmitted_bootstrap_retains_current_receipt(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        paths = (self.inventory, self.receipt, self.target / "source-files.tsv")
        before = [p.read_bytes() for p in paths]
        result = self.invoke("bootstrap.sh")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_PLAN_INVENTORY_ALREADY_EXISTS", result.stderr)
        self.assertEqual(before, [p.read_bytes() for p in paths])

    def assert_invalid_receipt_field(self, env_name, field):
        calls = self.java_setup()
        for char in ("\t", "\r", "\n"):
            with self.subTest(field=field, control=repr(char)):
                self.env[env_name] = "prefix" + char + "suffix"
                result = self.invoke("run.sh")
                print(f"scope=run.sh callee=receipt-field field={field} control={ord(char)} status={result.returncode}")
                self.assertEqual(4, result.returncode)
                self.assertIn("M3_RECEIPT_FIELD_CONTROL_CHARACTER:" + field,
                              result.stderr)
                self.assertNotIn("prefix", result.stderr)
                self.assert_status("NOT_RUN")
                self.assertTrue(all(len(line.split("\t")) == 2
                                    for line in self.receipt.read_text().splitlines()))
                self.assertFalse(calls.exists())

    def test_recipe_field_rejects_control_characters(self):
        self.assert_invalid_receipt_field("SYNEXIA_ATOM_PATTERN_RECIPE", "recipe")

    def test_recipe_version_rejects_control_characters(self):
        self.assert_invalid_receipt_field("SYNEXIA_RECIPE_VERSION", "recipeArtifact")

    def test_plugin_version_rejects_control_characters(self):
        self.assert_invalid_receipt_field("SYNEXIA_REWRITE_PLUGIN_VERSION", "pluginVersion")

    def test_no_java_receipt_rejects_bad_recipe_but_not_unused_maven_version(self):
        self.assertEqual(0, self.invoke("bootstrap.sh").returncode)
        self.env["SYNEXIA_ATOM_PATTERN_RECIPE"] = "bad\nanalysisStatus\tPASS"
        bad = self.invoke("run.sh")
        self.assertEqual(4, bad.returncode)
        self.assertIn("M3_RECEIPT_FIELD_CONTROL_CHARACTER:recipe", bad.stderr)
        self.assert_reset_receipt()
        self.env.pop("SYNEXIA_ATOM_PATTERN_RECIPE")
        self.env["SYNEXIA_RECIPE_VERSION"] = "unused\nvalue"
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("NO_JAVA_SOURCE_ROOTS")

    def test_receipt_alias_is_refused_without_touching_aliased_bytes(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        victim = Path(self.temp.name) / "external-evidence"
        victim.write_bytes(b"prior independent evidence\n")
        self.receipt.unlink()
        self.receipt.symlink_to(victim)
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        for entry in ("bootstrap.sh", "run.sh"):
            with self.subTest(entry=entry):
                result = self.invoke(entry)
                self.assertEqual(4, result.returncode)
                self.assertIn("M3_RECEIPT_NOT_ORDINARY", result.stderr)
                self.assertTrue(self.receipt.is_symlink())
                self.assertEqual(b"prior independent evidence\n", victim.read_bytes())

    def test_reset_publication_failure_refuses_before_shared_writes(self):
        self.java_setup()
        self.assertEqual(0, self.invoke("run.sh").returncode)
        paths = (self.inventory, self.receipt, self.target / "source-files.tsv")
        before = [p.read_bytes() for p in paths]
        real = shlex.quote(shutil.which("mv"))
        hook = self.bin / "mv"
        hook.write_text('#!/bin/sh\nfor arg do\n case "$arg" in *.reset.*) exit 74;; esac\ndone\nexec ' + real + ' "$@"\n')
        hook.chmod(0o755)
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        for entry in ("bootstrap.sh", "run.sh"):
            with self.subTest(entry=entry):
                result = self.invoke(entry)
                self.assertEqual(4, result.returncode)
                self.assertIn("M3_RECEIPT_RESET_FAILED", result.stderr)
                self.assertEqual(before, [p.read_bytes() for p in paths])
                self.assertEqual([], list(self.target.glob("execution-receipt.tsv.reset.*")))



    def test_receipt_directory_cannot_report_success(self):
        self.java_setup()
        wrapper = self.root / "mvnw"
        wrapper.write_text("#!/bin/sh\ncd \"$(dirname \"$0\")\"\nrm .m3/target/atomize-patternize/execution-receipt.tsv\nmkdir .m3/target/atomize-patternize/execution-receipt.tsv\n")
        result = self.invoke("run.sh")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_RECEIPT_PUBLICATION_FAILED", result.stderr)
        self.assertEqual([], list(self.receipt.iterdir()))


    def test_generated_pom_drift_after_success(self):
        result, _ = self.run_with_change(
            'printf changed > .m3/target/atomize-patternize/pom.xml', reactor=False)
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_ENVELOPE_POM_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_generated_pom_removed_after_success(self):
        result, _ = self.run_with_change('rm .m3/target/atomize-patternize/pom.xml', reactor=False)
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_ENVELOPE_POM_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_generated_pom_alias_after_success(self):
        result, _ = self.run_with_change(
            'p=.m3/target/atomize-patternize/pom.xml; mv "$p" "$p.orig"; ln -s pom.xml.orig "$p"',
            reactor=False)
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_ENVELOPE_POM_DRIFT", result.stderr)
        self.assert_status("FAIL")

    def test_generated_pom_drift_stops_next_root(self):
        (self.root / "second").mkdir()
        (self.root / "second/Other.java").write_text("class Other {}")
        calls = self.java_setup(reactor=False)
        (self.root / "mvnw").write_text(
            '#!/bin/sh\nset -eu\ncd "$(dirname "$0")"\n'
            'echo invoked >> "$M3_TEST_CALLS"\nprintf changed > .m3/target/atomize-patternize/pom.xml\n')
        result = self.invoke("run.sh")
        self.assertEqual("invoked\n", calls.read_text())
        self.assertEqual(4, result.returncode)
        self.assert_status("FAIL")

    def test_generated_pom_preexisting_alias_is_refused(self):
        calls = self.java_setup(reactor=False)
        original = self.root / "ordinary.txt"
        original.write_text("retain")
        (self.target / "pom.xml").symlink_to(original)
        result = self.invoke("run.sh")
        self.assertEqual("retain", original.read_text())
        self.assertEqual(4, result.returncode)
        self.assertFalse(calls.exists())
        self.assert_status("NOT_RUN")

    def test_generated_pom_wrapper_status_precedes_drift(self):
        result, _ = self.run_with_change(
            'rm .m3/target/atomize-patternize/pom.xml; exit 17', reactor=False)
        self.assertEqual(17, result.returncode)
        self.assert_status("FAIL")

    def test_generated_pom_healthy_replay_preserves_mode(self):
        self.java_setup(reactor=False)
        pom = self.target / "pom.xml"
        pom.write_text("old")
        pom.chmod(0o640)
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assert_status("PASS")
        before = (pom.read_bytes(), self.receipt.read_bytes())
        self.assertEqual(0, self.invoke("run.sh").returncode)
        self.assertEqual(before, (pom.read_bytes(), self.receipt.read_bytes()))
        self.assertEqual(0o640, pom.stat().st_mode & 0o777)
        self.assertFalse(list(self.target.glob("envelope-stage.*")))


    def check_completed_receipt(self, action, *, reactor=True, exit_code=0):
        """Compare the completed receipt with its unperturbed replay."""
        self.java_setup(reactor=reactor, exit_code=exit_code)
        self.assertEqual(exit_code, self.invoke("run.sh").returncode)
        expected = self.receipt.read_bytes()
        self.receipt.chmod(0o640)
        wrapper = self.root / "mvnw"
        wrapper.write_text('#!/bin/sh\nset -eu\ncd "$(dirname "$0")"\n'
                           'for f in .m3/target/atomize-patternize/execution-receipt.??????; do\n'
                           '  [ -f "$f" ] || continue\n  ' + action + '\ndone\n'
                           f'exit {exit_code}\n')
        result = self.invoke("run.sh")
        print(f"boundary=publish exit={result.returncode} reactor={reactor} "
              f"expectedBytes={len(expected)} observedBytes={self.receipt.stat().st_size}")
        self.assertEqual(exit_code, result.returncode)
        self.assert_status("FAIL" if exit_code else "PASS")
        self.assertEqual(expected, self.receipt.read_bytes())
        self.assertEqual(0o640, self.receipt.stat().st_mode & 0o777)
        self.assertFalse(list(self.target.glob("execution-receipt.??????")))

    def test_terminal_cleanup_keeps_reactor_binding(self):
        self.check_completed_receipt('rm -f -- "$f"')

    def test_terminal_cleanup_keeps_external_binding(self):
        self.check_completed_receipt(': > "$f"', reactor=False)

    def test_terminal_wrapper_status_cannot_replace_owner(self):
        self.check_completed_receipt('printf "analysisStatus\\tFAIL\\n" >> "$f"')

    def test_terminal_cleanup_keeps_failed_command_evidence(self):
        self.check_completed_receipt('rm -f -- "$f"', exit_code=19)

    def test_terminal_relative_scripts_use_local_directory(self):
        shadow = Path(self.temp.name) / "other"
        relative = self.scripts.relative_to(self.root)
        (shadow / relative).mkdir(parents=True)
        self.env["CDPATH"] = str(shadow)
        for entry in ("bootstrap.sh", "run.sh"):
            result = subprocess.run(["bash", str(relative / entry)], cwd=self.root,
                                    env=self.env, capture_output=True, text=True, check=False)
            print(f"boundary={entry} cdpath=shadow exit={result.returncode}")
            self.assertEqual(0, result.returncode, result.stderr)
        self.assert_status("NO_JAVA_SOURCE_ROOTS")
        self.assertEqual([], list((shadow / relative).iterdir()))

    def test_inventory_destination_directory_refused(self):
        self.inventory.mkdir()
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        result = self.invoke("bootstrap.sh")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_INVENTORY_NOT_ORDINARY", result.stderr)
        self.assertNotIn("BOOTSTRAP_PASS", result.stdout)
        self.assertEqual([], list(self.inventory.iterdir()))

    def test_inventory_destination_dangling_link_refused(self):
        self.inventory.symlink_to("unbound")
        result = self.invoke("bootstrap.sh")
        self.assertEqual(4, result.returncode)
        self.assertTrue(self.inventory.is_symlink())
        self.assertFalse((self.scripts / "unbound").exists())

    def test_inventory_destination_legacy_stage_left_alone(self):
        self.target.mkdir(parents=True)
        legacy = self.target / "inventory.tsv.new"
        retained = self.target / "older"
        retained.write_text("retained")
        legacy.symlink_to(retained)
        result = self.invoke("bootstrap.sh")
        self.assertEqual(0, result.returncode)
        self.assertEqual("retained", retained.read_text())
        self.assertTrue(legacy.is_symlink())
        self.assertFalse(self.inventory.is_symlink())
        self.assertEqual(0, self.invoke("run.sh").returncode)

    def test_inventory_destination_failed_publication_preserves_binding(self):
        self.assertEqual(0, self.invoke("bootstrap.sh").returncode)
        self.assertEqual(0, self.invoke("run.sh").returncode)
        before = self.inventory.read_bytes()
        self.env["SYNEXIA_REBIND_INVENTORY"] = "1"
        real_mv = shutil.which("mv")
        self.assertIsNotNone(real_mv)
        fake = self.bin / "mv"
        fake.write_text("#!/bin/sh\nfor arg do last=$arg; done\n"
                        "case $last in */inventory.tsv) exit 13;; esac\n"
                        f'exec {shlex.quote(real_mv)} "$@"\n')
        fake.chmod(0o755)
        result = self.invoke("bootstrap.sh")
        self.assertEqual(4, result.returncode)
        self.assertIn("M3_INVENTORY_PUBLICATION_FAILED", result.stderr)
        self.assertEqual(before, self.inventory.read_bytes())
        self.assertFalse(list(self.scripts.glob("inventory.tsv.stage.*")))
        self.assert_reset_receipt()


if __name__ == "__main__":
    unittest.main(verbosity=2)
