#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the actual shell entry points with temporary isolated repositories."""
import os
from pathlib import Path
import shutil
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
        for name in ("run.sh", "bootstrap.sh"):
            shutil.copyfile(BASE / name, self.scripts / name)
        self.target = self.root / ".m3/target/atomize-patternize"
        self.bin = Path(self.temp.name) / "bin"
        self.bin.mkdir()
        self.env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ["PATH"])
        self.inventory = self.scripts / "inventory.tsv"
        self.receipt = self.target / "execution-receipt.tsv"

    def tearDown(self):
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

if __name__ == "__main__":
    unittest.main(verbosity=2)
