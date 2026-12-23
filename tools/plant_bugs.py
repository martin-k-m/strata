#!/usr/bin/env python3
"""Break the read path and the table move on purpose and check a test notices.

Each bug is one text replacement, applied to a throwaway copy of the repository.
The named test class must then fail. Needs a JDK 21 and Gradle on PATH.

    python3 tools/plant_bugs.py
"""

import pathlib
import shutil
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
TABLE = "src/main/java/dev/martinkm/strata/SSTable.java"
STORE = "src/main/java/dev/martinkm/strata/StrataStore.java"
READ = "StrataReadPathTest"
MOVE = "StrataTrivialMoveTest"

BUGS = [
    ("a table's last key counts as outside it", READ, TABLE,
     "key.compareTo(lastKey) <= 0", "key.compareTo(lastKey) < 0"),
    ("the first key comes from the unchecksummed index", READ, TABLE,
     "firstKey = readBlockRaw(ch, path, 0).entries()[0].key();", "firstKey = indexKeys[0];"),
    ("a wrong last block is accepted", READ, TABLE,
     "if (last.endOffset() != dataLen) {", "if (false) {"),
    ("the binary search never reaches a level's last table", READ, STORE,
     "int lo = 0, hi = run.size() - 1;", "int lo = 0, hi = run.size() - 2;"),
    ("only the newest covering level-0 table is asked", READ, STORE,
     "if (table.covers(key)) out.add(table);",
     "if (table.covers(key)) { out.add(table); break; }"),
    ("a table moves although the level below overlaps it", MOVE, STORE,
     "&& job.targetOverlap().isEmpty()\n", "\n"),
    ("a move carries tombstones to the deepest level", MOVE, STORE,
     "&& !(job.dropTombstones() && job.picked().hasTombstone())", ""),
    ("the old name goes before the manifest commit", MOVE, STORE,
     'moveHook.accept("linked");',
     'try { Files.delete(table.path()); } catch (IOException e) { throw new UncheckedIOException(e); }\n'
     '        moveHook.accept("linked");'),
]


def main():
    missed = 0
    for name, test, path, old, new in BUGS:
        with tempfile.TemporaryDirectory(prefix="strata-bug-") as tmp:
            copy = pathlib.Path(tmp) / "repo"
            shutil.copytree(ROOT, copy, ignore=shutil.ignore_patterns(".git", ".gradle", "build"))
            target = copy / path
            source = target.read_text()
            if source.count(old) != 1:
                sys.exit(f"'{name}': the text to replace is not there exactly once")
            target.write_text(source.replace(old, new))
            run = subprocess.run(
                ["gradle", "test", "--tests", f"*{test}", "--console=plain"],
                cwd=copy, capture_output=True, text=True, timeout=600)
            output = run.stdout + run.stderr
            # A compile error also fails the build and would prove nothing.
            caught = run.returncode != 0 and "There were failing tests" in output
            print(f"{'caught' if caught else 'MISSED'}: {name} ({test})", flush=True)
            if not caught:
                missed += 1
                print(output[-2000:])
    print(f"{len(BUGS) - missed} of {len(BUGS)} planted bugs caught")
    sys.exit(1 if missed else 0)


if __name__ == "__main__":
    main()
