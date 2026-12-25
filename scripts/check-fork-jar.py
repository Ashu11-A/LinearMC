#!/usr/bin/env python3
"""Fails unless a fork server jar has the LinearMC adapter, one LZ4 library, and no class of the Java core or of a Kotlin library that is not renamed.

usage: scripts/check-fork-jar.py <jar>...
Pass the bundler jar too: the paperclip jar has the server itself only as a binary patch.
"""
import io
import sys
import zipfile

ONCE = ("io/linearmc/server/LinearFile.class", "com/github/luben/zstd/Zstd.class")
LZ4 = "net/jpountz/lz4/LZ4Factory.class"  # from Minecraft, so the paperclip jar gets it with the download


def classes(jar):
    """Every class name in the jar and in the jars inside it."""
    for name in jar.namelist():
        if name.endswith(".jar"):
            yield from classes(zipfile.ZipFile(io.BytesIO(jar.read(name))))
        elif name.endswith(".class"):
            yield name


def check(path):
    found = list(classes(zipfile.ZipFile(path)))
    server = any(name.startswith("net/minecraft/") for name in found)
    expected = {**dict.fromkeys(ONCE, 1), LZ4: int(server)}
    problems = [f"{name} found {found.count(name)}x, expected {count}x" for name, count in expected.items() if found.count(name) != count]
    for prefix in ("net/linear/", "kotlin/"):
        count = sum(name.startswith(prefix) for name in found)
        if count:
            problems.append(f"{count} classes in {prefix}")
    for problem in problems:
        print(f"FAIL: {path}: {problem}", file=sys.stderr)
    if not problems:
        print(f"OK: {path} has the adapter ({len(found)} classes looked at)")
    return not problems


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    sys.exit(0 if all([check(path) for path in sys.argv[1:]]) else 1)


if __name__ == "__main__":
    main()
