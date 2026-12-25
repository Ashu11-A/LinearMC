#!/usr/bin/env python3
"""Adds the LinearMC adapter and its libraries to Folia's build.gradle.kts.patch.

usage: build-hunk.py <folia-server/build.gradle.kts.patch> <adapter version>

The hunk is spliced in, because git cannot parse the headers that paperweight uses.
scripts/stage.sh puts the adapter in linearmc-repo/ at the root of the fork. It has to
come from a Maven repository: with files(...) the fork compiles, but createBundlerJar
leaves the jar out of the server without a warning.

Fails when the place in the upstream file moved. Does nothing when already applied.
"""
import pathlib
import sys

ANCHOR = "@@ -179,14 +_,14 @@"  # the upstream hunk after ours
ADDED = """\
+
+    // LinearMC: core, adapter and a renamed Kotlin library in one jar
+    implementation("io.linearmc:adapter:@VERSION@")
+    implementation("com.github.luben:zstd-jni:1.5.6-8")
+    implementation("net.openhft:zero-allocation-hashing:2026.0")
+    testRuntimeOnly("io.linearmc:adapter:@VERSION@:tests") { isTransitive = false }
 }
 
+repositories {
+    exclusiveContent {
+        forRepository { maven(rootDir.resolve("linearmc-repo")) }
+        filter { includeGroup("io.linearmc") }
+    }
+}
+
"""
HUNK = """\
@@ -165,6 +_,@LINES@ @@ dependencies {
     // Spark
     implementation("me.lucko:spark-api:0.1-20240720.200737-2")
     implementation("me.lucko:spark-paper:1.10.191")
""" + ADDED + """\
 tasks.jar {
"""


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: build-hunk.py <folia-server/build.gradle.kts.patch> <adapter version>", file=sys.stderr)
        return 2
    target = pathlib.Path(sys.argv[1])
    lines = HUNK.count("\n") - 1  # all but the header are in the new file
    hunk = HUNK.replace("@LINES@", str(lines)).replace("@VERSION@", sys.argv[2])
    text = target.read_text()
    if hunk in text:
        print("adapter hunk already applied")
        return 0
    if "io.linearmc:adapter" in text or "zstd-jni" in text:
        print("ABORT: the patch has another adapter hunk; stage the fork again", file=sys.stderr)
        return 1
    if text.count(ANCHOR) != 1:
        print(f"ABORT: {ANCHOR!r} found {text.count(ANCHOR)}x, expected once: upstream moved, place the hunk by hand", file=sys.stderr)
        return 1
    target.write_text(text.replace(ANCHOR, hunk + ANCHOR))
    print(f"patched {target}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
