#!/usr/bin/env bash
# Golden region fixtures, written by the Java linear-core.
#   golden.sh <folder>            write them (the folder must be empty or missing)
#   golden.sh --verify <folder>   read them back with the Java core and compare with manifest.tsv
# Needs linear-core/ (sources and tests). It stops working once linear-core is removed; the fixtures stay valid.
# Jars and classes go to proof/golden/ (git-ignored).
set -euo pipefail
mode=write
[ "${1:-}" = --verify ] && { mode=verify; shift; }
[ $# = 1 ] || { echo "usage: golden.sh [--verify] <folder>" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"; root="$(cd "$here/../.." && pwd)"
out="$(realpath -m "$1")"; build="$root/proof/golden"; core="$root/linear-core"
[ -d "$core" ] || { echo "linear-core is gone: these fixtures can no longer be regenerated" >&2; exit 1; }
if [ $mode = write ] && [ -e "$out" ] && [ -n "$(ls -A "$out")" ]; then
	echo "refusing to overwrite non-empty $out" >&2; exit 1
fi
unset JDK_JAVA_OPTIONS JAVA_TOOL_OPTIONS
mkdir -p "$build/lib" "$build/classes"
jar() {
	local file="$build/lib/${1##*/}"
	[ -s "$file" ] || { curl -fsSL --max-time 90 -o "$file.part" "$1" && mv "$file.part" "$file"; }
}
maven=https://repo1.maven.org/maven2
jar $maven/org/lz4/lz4-java/1.8.0/lz4-java-1.8.0.jar
jar $maven/com/github/luben/zstd-jni/1.5.6-8/zstd-jni-1.5.6-8.jar
jar $maven/net/openhft/zero-allocation-hashing/2026.0/zero-allocation-hashing-2026.0.jar
jar $maven/org/slf4j/slf4j-api/2.0.13/slf4j-api-2.0.13.jar
jar https://libraries.minecraft.net/com/mojang/logging/1.6.11/logging-1.6.11.jar
cp="$(printf '%s:' "$build"/lib/*.jar)"
find "$core" -path '*/src/*.java' > "$build/sources.txt"
javac -J-Xmx512m -nowarn -d "$build/classes" -cp "$cp" @"$build/sources.txt" "$here/Golden.java" 2> "$build/javac.log" \
	|| { cat "$build/javac.log" >&2; exit 1; }
work="$(mktemp -d "$build/work.XXXXXX")"; trap 'rm -rf "$work"' EXIT
java -Xmx1g --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow -cp "$build/classes:$cp" \
	Golden $mode "$out" "$work" "$core/codec/tests/net/linear"
if [ $mode = write ]; then
	cd "$out"
	find . -type f ! -name SHA256SUMS -printf '%P\n' | LC_ALL=C sort | xargs sha256sum > "$work/sums"
	mv "$work/sums" SHA256SUMS
fi
