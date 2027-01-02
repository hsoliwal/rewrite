# SPDX-License-Identifier: Apache-2.0
"""Apply to the pinned OpenRewrite checkout. Verify a second run makes no changes."""
import json
import subprocess
import sys
from pathlib import Path

BASE = '294cb4f5168ece0ab46a0483b8301f2fafdc2c5a'
ROOT = Path(sys.argv[1])
METHOD = r'''    @Test
    void matchBeginningWithLineFeed() {
        rewriteRun(
          spec -> spec.recipe(new Find("\nnext", false, true, null, null, null, null, -1))
            .dataTable(TextMatches.Row.class, rows -> {
                assertThat(rows).hasSize(1);
                assertThat(rows.getFirst().getMatch()).isEqualTo("previous~~>\nnext line");
            }),
          text("previous\nnext line", "previous~~>\nnext line")
        );
    }

'''
anchor = '    @Test\n    void sequentialFinds()'
old = r"fullText.lastIndexOf('\n', matchStart)"
new = r"fullText.lastIndexOf('\n', matchStart - 1)"
plan = [('main','Find','8c86a6b337c3d0d766be5a133282e4cea5c62bcd',old,new),
        ('test','FindTest','aebe8e54644cecf80b0917c42ba0f619e9803f56',anchor,METHOD+anchor)]
def blob(text):
    return subprocess.check_output(['git','hash-object','--stdin'],input=text.encode()).decode().strip()
def log(phase,**fields):
    print(json.dumps(dict(recipe='FindLF',revision=BASE,phase=phase,**fields),sort_keys=True))
writes=[]
for package,name,expected,before,after in plan:
    path=ROOT/f'rewrite-core/src/{package}/java/org/openrewrite/text/{name}.java'
    original=path.read_bytes().decode()
    log('entry',scope=name,source=blob(original))
    if original.count(after)==1 and blob(original.replace(after,before))==expected:
        log('fixed-point',scope=name)
        continue
    if original.count(before)!=1 or blob(original)!=expected:
        log('conflict',scope=name)
        raise SystemExit('unexpected source')
    writes.append((path,original.replace(before,after)))
for path,candidate in writes:
    path.write_bytes(candidate.encode())
    log('exit',scope=path.stem,output=blob(candidate))
