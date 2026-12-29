# SPDX-License-Identifier: Apache-2.0
"""Independent test oracle for the fixed queue example only. Never approves arbitrary files."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
EXPECTED = "555230fda67b43072ace6817a0be386c6b87b92f28ac68c97a54422c900bb885"
HARNESS = """
class Check {
    public static void main(String[] args) {
        var sample = new Example();
        if (!"ArrayList.getFirst()".equals(sample.literal())) throw new AssertionError();
        if (args[0].equals("after")) {
            if (sample.firstOrNull() != null) throw new AssertionError();
            return;
        }
        try {
            sample.firstOrNull();
            throw new AssertionError("The original defect no longer reproduces");
        } catch (java.util.NoSuchElementException expected) {
            // Defect reproduced.
        }
    }
}
"""


def digest(data):
    return hashlib.sha256(data).hexdigest()


def verify(store):
    raw = (store / "moves" / (EXPECTED + ".json")).read_bytes()
    if digest(raw) != EXPECTED:
        raise ValueError("Unrecognized fixture move")
    move = json.loads(raw)
    evidence = {"id": EXPECTED, "oracle": digest(HARNESS.encode())}
    for phase, key in (("before", "input"), ("after", "output")):
        source = (HERE / (phase + ".txt")).read_bytes()
        if digest(source) != move[key]:
            raise ValueError("Fixture drift")
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            (folder / "Example.java").write_bytes(source)
            (folder / "Check.java").write_text(HARNESS, encoding="utf-8")
            subprocess.run(["javac", "-proc:none", "--release", "21", "-Xlint:all", "-Werror",
                            "Example.java", "Check.java"], cwd=folder, check=True, timeout=60)
            subprocess.run(["java", "-cp", ".", "Check", phase], cwd=folder, check=True, timeout=60)
            evidence[phase] = digest((folder / "Example.class").read_bytes())
    proof = json.dumps(evidence, sort_keys=True).encode("ascii")
    (store / "example-evidence.json").write_bytes(proof)
    receipt = dict(id=EXPECTED, evidence=digest(proof), diff="PASS", lint="PASS",
                   compile="PASS", test="PASS", runtime="PASS")
    (store / "example-review.json").write_text(json.dumps(receipt), encoding="ascii")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
