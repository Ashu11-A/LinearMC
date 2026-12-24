#!/usr/bin/env bash
# Builds the KotlinProbe test plugin with its own, unrelocated Kotlin library.
#
# usage: scripts/lib/kotlin-probe/build.sh <folder with the server's libraries/> <out.jar>
# The library must be NEWER than the one LinearMC ships (core/build.gradle.kts); raise VERSION and
# the checksums together. Compiler jars go to proof/kotlin-probe/ (git-ignored, about 60 MB).
set -euo pipefail
[ $# = 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
VERSION=2.5.20-Beta1
here="$(cd "$(dirname "$0")" && pwd)"; root="$(cd "$here/../../.." && pwd)"
libs="$1"; out="$(realpath -m "$2")"; build="$root/proof/kotlin-probe"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS
shipped=$(sed -n 's/.*kotlin("jvm") version "\([^"]*\)".*/\1/p' "$root/core/build.gradle.kts")
[ "$(printf '%s\n%s\n' "${shipped%%-*}" "${VERSION%%-*}" | sort -V | tail -n 1)" = "${VERSION%%-*}" ] && [ "${shipped%%-*}" != "${VERSION%%-*}" ] \
	|| { echo "Kotlin $VERSION is not newer than the shipped $shipped" >&2; exit 1; }
mkdir -p "$build/lib"
while read -r sum path; do
	file="$build/lib/${path##*/}"
	[ -s "$file" ] || curl -fsSL --max-time 300 -o "$file" "https://repo1.maven.org/maven2/org/jetbrains/$path"
	echo "$sum  $file" | sha256sum --quiet -c - || { rm -f "$file"; exit 1; }
done <<SUMS
88157a471cfc19c2f82648330342fc2f126cfe6ada4d0c4f721000ab9d1b4d15 kotlin/kotlin-compiler-embeddable/$VERSION/kotlin-compiler-embeddable-$VERSION.jar
c10a4ba2d6b4758c94d6a642a55a31b5ce42b478abd51e8c4da9d98c35f6190a kotlin/kotlin-stdlib/$VERSION/kotlin-stdlib-$VERSION.jar
380313a1389e1fd20828ccac499e9f0ea0b136401c4723cdc1565d670abb8b8c kotlin/kotlin-script-runtime/$VERSION/kotlin-script-runtime-$VERSION.jar
ccf45672de19dee0a8480800f092a4582da4b76e5a98db5250a0c4c391e358b9 kotlin/kotlin-daemon-embeddable/$VERSION/kotlin-daemon-embeddable-$VERSION.jar
c9cf6e490c25968dc75fe3dfceebfa057a91eaf22bb079f9def78abee419e56a kotlin/kotlin-build-tools-api/$VERSION/kotlin-build-tools-api-$VERSION.jar
3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203 kotlin/kotlin-reflect/1.6.10/kotlin-reflect-1.6.10.jar
9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5 kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar
SUMS
api="$(find "$libs" -name '*.jar' -printf '%p:')"
[ -n "$api" ] || { echo "no jars under $libs (a template that booted once has them)" >&2; exit 1; }
stdlib="$build/lib/kotlin-stdlib-$VERSION.jar"
rm -rf "$build/jar"; mkdir -p "$build/jar"
(cd "$build/jar" && jar xf "$stdlib" && rm -rf META-INF)
java -Xmx768m -cp "$(printf '%s:' "$build"/lib/*.jar)" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
	-no-stdlib -no-reflect -nowarn -jvm-target 21 -cp "$stdlib:$api" -d "$build/jar" "$here/KotlinProbe.kt"
cp "$here/plugin.yml" "$build/jar/"
jar --create --file "$out" -C "$build/jar" .
rm -rf "$build/jar"
echo "KotlinProbe with Kotlin $VERSION (LinearMC ships $shipped): $(basename "$out")"
