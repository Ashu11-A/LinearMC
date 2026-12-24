# shellcheck shell=bash
# Chunk reader for the live smokes (source it): the released Java reader, so a world that passes is
# also a world the Java version can read.
#   probe_build                 compiles it once into proof/probe/ (git-ignored); sets PROBE_CP
#   probe_java <class> <args>   runs WorldCheck or RegionChunkProbe
# Sources: linear-core at the tag $PROBE_REF, or the working tree when the tag is not there.
PROBE_REF="${PROBE_REF:-v1.4.0-release.2}"
PROBE_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

probe_build() {
  local dir="$PROBE_ROOT/proof/probe" libs="${CORE_LIBS:-$PROBE_ROOT/proof/corelibs}" maven=https://repo1.maven.org/maven2 name url stamp
  mkdir -p "$dir" "$libs" || return 1
  while read -r name url; do
    [ -s "$libs/$name" ] || { curl -fsSL --max-time 120 -o "$libs/$name.part" "$url" && mv "$libs/$name.part" "$libs/$name"; } || return 1
  done <<LIBS
lz4-java.jar $maven/org/lz4/lz4-java/1.8.0/lz4-java-1.8.0.jar
zstd-jni.jar $maven/com/github/luben/zstd-jni/1.5.6-8/zstd-jni-1.5.6-8.jar
openhft-hashing.jar $maven/net/openhft/zero-allocation-hashing/2026.0/zero-allocation-hashing-2026.0.jar
slf4j.jar $maven/org/slf4j/slf4j-api/2.0.13/slf4j-api-2.0.13.jar
mojang-logging.jar https://libraries.minecraft.net/com/mojang/logging/1.6.11/logging-1.6.11.jar
LIBS
  PROBE_CP="$dir/classes:$libs/lz4-java.jar:$libs/zstd-jni.jar:$libs/openhft-hashing.jar:$libs/slf4j.jar:$libs/mojang-logging.jar"
  export PROBE_CP
  stamp="$PROBE_REF $(cat "$PROBE_ROOT/scripts/RegionChunkProbe.java" "$PROBE_ROOT/scripts/lib/WorldCheck.java" | sha256sum)"
  [ "$(cat "$dir/stamp" 2>/dev/null)" = "$stamp" ] && return 0
  rm -rf "$dir/src" "$dir/classes"; mkdir -p "$dir/src" "$dir/classes"
  if git -C "$PROBE_ROOT" rev-parse -q --verify "$PROBE_REF^{commit}" > /dev/null; then
    git -C "$PROBE_ROOT" archive "$PROBE_REF" linear-core | tar -x -C "$dir/src" || return 1
  else
    cp -r "$PROBE_ROOT/linear-core" "$dir/src/" || return 1
  fi
  find "$dir/src" -path '*/src/net/*.java' > "$dir/sources.txt"
  javac -J-Xmx512m -nowarn -proc:none -d "$dir/classes" -cp "$PROBE_CP" @"$dir/sources.txt" \
    "$PROBE_ROOT/scripts/RegionChunkProbe.java" "$PROBE_ROOT/scripts/lib/WorldCheck.java" 2> "$dir/javac.log" || { cat "$dir/javac.log" >&2; return 1; }
  rm -rf "$dir/src"; echo "$stamp" > "$dir/stamp"
}

probe_java() { java -Xmx1g --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow -cp "$PROBE_CP" "$@"; }
