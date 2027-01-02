# SPDX-License-Identifier: Apache-2.0
"""Verify one fixed queue DAG slice across fresh JVMs. Run with SIDECAR_ROOT CLASSPATH."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

PARENT = "555230fda67b43072ace6817a0be386c6b87b92f28ac68c97a54422c900bb885"
TYPE = {"id": "type", "recipe": "CHANGE_TYPE", "from": "java.util.ArrayList",
        "to": "java.util.LinkedList", "requires": []}
HARNESS = """
class Check {
    public static void main(String[] args) {
        var sample = new Example();
        if (!"ArrayList.getFirst()".equals(sample.literal())) throw new AssertionError();
        try {
            if (sample.firstOrNull() == null && args.length > 0) return;
            throw new AssertionError("An empty queue must still throw");
        } catch (java.util.NoSuchElementException expected) {
            if (args.length != 0) System.exit(23);  // Negative control expects null.
        }
    }
}
"""


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def expect(ok, label):
    if not ok:
        raise AssertionError(label)


def run(*args, cwd=None, status=0):
    p = subprocess.run(args, cwd=cwd, capture_output=True, timeout=90)
    expect(p.returncode == status, f"{Path(args[0]).name} returned {p.returncode}, expected {status}")
    return p.stdout


def verify(root, cp, work):
    ex = root / "examples"
    store = work / "store"
    before = ex / "before.txt"
    raw = before.read_bytes()
    src = sha(raw)
    task = sha(b"queue-type-change-only/v1")
    context = "demo/java21/type-only"
    expected = raw.replace(b"import java.util.ArrayList;", b"import java.util.LinkedList;")
    expected = expected.replace(b"new ArrayList<String>()", b"new LinkedList<String>()")

    def packet(name, value):
        path = work / (name + ".json")
        path.write_text(json.dumps(value, sort_keys=True), encoding="ascii")
        return path

    def cli(op, *args, refuse=False):
        data = run("java", "-XX:-UsePerfData", "-cp", cp, "com.synexia.m3.memory.MemoryCli",
                   op, store, *args, status=2 if refuse else 0)
        if refuse:
            expect(not data, op + " emitted output on refusal")
        else:
            return json.loads(data)

    parent = cli("task-capture", sha(b"queue-empty-read-returns-null/v1"), "demo/java21/v1",
                 src, ex / "metadata.json", before, ex / "after.txt")
    expect(parent["id"] == PARENT and parent["state"] == "CANDIDATE", "parent fixture drift")
    run(sys.executable, ex / "verify.py", store)
    expect(cli("review", store / "example-review.json")["state"] == "VERIFIED", "parent review")
    query = dict(terms=dict(text="migraiton", all=["java"], any=["collections"], exclude=[], limit=5),
                 operations=["CHANGE_TYPE"], prerequisites=[], maxSteps=1)
    query.update({key: TYPE[key] for key in ("from", "to")})
    hit, = cli("step-query", packet("query", query))
    expect(hit["moveId"] == PARENT and hit["stepId"] == "type" and hit["steps"] == [TYPE]
           and hit["state"] == "VERIFIED" and 0 < hit["score"] < 1000
           and {"java", "collections"} <= set(hit["matchedTags"]), "directional fuzzy lookup")
    meta = dict(summary="Use LinkedList and preserve getFirst", tags=["collections", "java"],
                origin="example/type-only", context=context, parent=PARENT)
    child = cli("task-slice", task, src, packet("metadata", meta), before, hit["moveId"], hit["stepId"])
    ident = child["id"]
    expect(child["state"] == "CANDIDATE" and child["check"] == "MATCH" and ident != PARENT, "slice")
    move = (store / "moves" / (ident + ".json")).read_bytes()
    entry = json.loads(move)
    expect(sha(move) == ident and entry["plan"] == dict(meta, steps=[TYPE])
           and entry["input"] == src and entry["output"] == sha(expected), "exact child binding")
    preview = cli("preview", ident, context, before)
    expect(preview["state"] == "CANDIDATE" and preview["output"].encode() == expected, "preview")
    cli("replay", ident, context, before, refuse=True)

    proof = dict(id=ident, oracle=sha(HARNESS.encode()))
    for phase, source in (("before", raw), ("after", expected)):
        folder = work / phase
        folder.mkdir()
        (folder / "Example.java").write_bytes(source)
        (folder / "Check.java").write_text(HARNESS, encoding="ascii")
        run("javac", "--release", "21", "-proc:none", "-Xlint:all", "-Werror",
            "Example.java", "Check.java", cwd=folder)
        run("java", "-cp", ".", "Check", cwd=folder)
        proof[phase] = sha((folder / "Example.class").read_bytes())
    review = dict(id=ident, evidence=sha(packet("proof", proof).read_bytes()), diff="PASS",
                  lint="PASS", compile="PASS", test="PASS", runtime="PASS")
    expect(cli("review", packet("pass", review))["state"] == "VERIFIED", "child review")
    expect(cli("replay", ident, context, before)["output"].encode() == expected, "verified replay")
    done = cli("task-lookup", task, context, sha(expected), "")
    expect(done["id"] == ident and done["state"] == "ALREADY_APPLIED", "postimage lookup")
    run("java", "-cp", ".", "Check", "expect-null", cwd=work / "after", status=23)
    veto = dict(review, runtime="FAIL", evidence=sha(packet("control", dict(proof, exit=23)).read_bytes()))
    expect(cli("review", packet("veto", veto))["state"] == "BLOCKED", "independent veto")
    cli("replay", ident, context, before, refuse=True)
    print(json.dumps(dict(parent=PARENT, child=ident, score=hit["score"], steps=1,
                          replay="PASS", postimage=done["state"], veto="BLOCKED"), sort_keys=True))


if __name__ == "__main__":
    try:
        with tempfile.TemporaryDirectory() as temp:
            verify(Path(sys.argv[1]).resolve(), sys.argv[2], Path(temp))
    except AssertionError as error:
        sys.exit("Slice verification failed: " + str(error))
    except Exception as error:
        sys.exit("Slice verification failed: " + type(error).__name__)
