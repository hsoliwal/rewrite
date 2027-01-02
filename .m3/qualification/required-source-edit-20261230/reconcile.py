#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exact receiver-side replay of reviewed required-source-edit delta (reuse #56 exact replay mechanism)."""
import csv
import hashlib
import subprocess
import sys
from pathlib import Path

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else "ABSENT"

def main():
    root = Path(sys.argv[1]).resolve()
    recipe = Path(__file__).resolve().parent
    with (recipe/"RECEIVER-MANIFEST.tsv").open() as manifest:
        rows = list(csv.DictReader(manifest, delimiter="\t"))
    state = [sha(root/r["path"]) for r in rows]
    pre = [r["pre_sha256"] for r in rows]
    post = [r["post_sha256"] for r in rows]
    if state == post:
        print("REPLAY changes=0"); return 0
    if state != pre:
        raise SystemExit("REFUSE: mixed, missing or drifted receiver state")
    patch = recipe/"required-source-edit.patch"
    subprocess.run(["git","apply","--check",str(patch)],cwd=root,check=True)
    subprocess.run(["git","apply",str(patch)],cwd=root,check=True)
    if [sha(root/r["path"]) for r in rows] != post:
        raise SystemExit("REFUSE: transformed bytes differ")
    print(f"REPLAY changes={len(rows)}")
    return 0
if __name__=="__main__": raise SystemExit(main())
