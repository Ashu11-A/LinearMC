#!/usr/bin/env bash
# Fast checks before a push; test.yml runs the same. Prints only what fails, then a summary.
#
# usage: scripts/preflight.sh [--folia-dir DIR] [--compile] [--tests]
#   DIR: a Folia fork from scripts/stage.sh (default proof/fork-folia, else /tmp/folia-linear/folia)
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT" || exit 2
FORK="$ROOT/proof/fork-folia"; [ -d "$FORK/.git" ] || FORK=/tmp/folia-linear/folia
COMPILE=0; TESTS=0
while [ $# -gt 0 ]; do
  case "$1" in
    --folia-dir) FORK="$(cd "$OLDPWD" && realpath -m "${2:?--folia-dir needs a value}")"; shift ;;
    --compile) COMPILE=1 ;;
    --tests) TESTS=1 ;;
    *) sed -n '4,5p' "$0" >&2; exit 2 ;;
  esac
  shift
done
pass=0; fail=0
check() { # <what> <command...>
  local what="$1"; shift
  if "$@"; then pass=$((pass + 1)); else echo "FAIL: $what"; fail=$((fail + 1)); fi
}
none() { [ -z "$1" ] || { echo "$1"; return 1; }; }
pin() { check "$1 needs $2=$3" grep -qE "^$2=$3\$" "$1"; } # <file> <key> <pattern>

# No jar and nothing that a server writes is tracked.
check "tracked server files or jars" none "$(git ls-files '*.jar' server.jar horizon.yml libraries world logs cache nohup.out | grep -vE '^release/|/gradle/wrapper/')"

for f in versions/servers/*/upstream.properties; do
  for key in FOLIA_REPO FOLIA_BRANCH FOLIA_REF MC_VERSION; do pin "$f" $key '.+'; done
  pin "$f" FOLIA_BUILD '[0-9]+'
  leg="$(dirname "$f")/folia"
  names=$(find "$leg/patches" -name '*.patch' -printf '%f\n' | sed -E 's/-[0-9]+-Linear-.*//' | sort | uniq -c | xargs)
  check "$leg/patches: want 3 minecraft 2 paper, have $names" [ "$names" = "3 minecraft 2 paper" ]
  check "$leg/tests has no suite" [ -f "$leg/tests/LinearNmsTestSuite.java" ]
done
for f in versions/servers/*/upstream.canvas.properties; do
  for key in CANVAS_REPO CANVAS_BRANCH CANVAS_REF MC_VERSION; do pin "$f" $key '.+'; done
  pin "$f" CANVAS_BUILD '[0-9]+'
  leg="$(dirname "$f")/canvasmc"
  for family in nms paper config; do check "$leg/overlay/$family has no patch" compgen -G "$leg/overlay/$family/*.patch" > /dev/null; done
  check "$leg/tests has no suite" [ -f "$leg/tests/net/linear/LinearNmsTestSuite.java" ]
done
pin versions/plugins/horizon/upstream.horizon.properties HORIZON_BUILD '[0-9]+'
for key in HORIZON_MC_RANGE HORIZON_DEV_BUNDLE; do pin versions/plugins/horizon/upstream.horizon.properties $key '.+'; done

# A patch is a unified diff, and only calls our code: core/ and adapter/ hold it.
while IFS= read -r p; do
  check "$p is not a unified diff" [ "$(grep -oE '^(diff --git|@@)' "$p" | sort -u | wc -l)" = 2 ]
  check "$p holds code of ours" none "$(grep -E '^\+\+\+ .*(net/linear|io/linearmc)/' "$p")"
done < <(find versions/servers -name '*.patch')

# Every documented setting is in the config.yml of the plugin and is read by the adapter.
while IFS= read -r key; do
  case "$key" in implementation | grid-size) ;; # old names that a config.yml may still have
    *) check "config.yml of the plugin has no $key" grep -qE "^ *$key *:" versions/plugins/horizon/1.0.0/src/plugin/resources/config.yml ;; esac
  [ "$key" = log-flush-batches ] || # accepted, and changes nothing
    check "the adapter does not read $key" grep -qF "\"$key\"" adapter/src/main/kotlin/io/linearmc/server/ConfigFile.kt
done < <(grep -oE '^\| (region-format|linear)\.[^ |]+' docs/configuration.md | sed 's/.*\.//')

check "a gh release command without --repo" none "$(grep -nE 'gh release (upload|create|edit|delete)' .github/workflows/build.yml | grep -v -e --repo)"
if python3 -c 'import yaml' 2>/dev/null; then
  parity="$(bash scripts/parity-check.sh 2>&1)"; rc=$?
  check "parity contract: $(grep '^FAIL' <<< "$parity")" [ $rc = 0 ]
else
  echo "SKIP: parity contract (no PyYAML)"
fi

# In a staged fork, build-hunk.py must give the same build file again.
BUILD="$FORK/folia-server/build.gradle.kts.patch"
check "no Folia fork in $FORK" [ -f "$BUILD" ]
if grep -qs 'io\.linearmc:adapter:' "$BUILD"; then
  base="$(mktemp)"
  git -C "$FORK" show HEAD:folia-server/build.gradle.kts.patch > "$base"
  python3 versions/servers/26.3/folia/build-hunk.py "$base" "$(grep -oPm1 'io\.linearmc:adapter:\K[^":]+(?=")' "$BUILD")" > /dev/null
  check "build-hunk.py gives another file than the fork has" cmp -s "$base" "$BUILD"
  rm -f "$base"
else
  echo "SKIP: build-hunk.py (the fork is not staged)"
fi
[ $COMPILE = 0 ] || check "fork compileJava" "$FORK/gradlew" -p "$FORK" :folia-server:compileJava --stacktrace
[ $TESTS = 0 ] || check "Linear suites" "$FORK/gradlew" -p "$FORK" :folia-server:test --tests net.linear.LinearNmsTestSuite --stacktrace
echo "---- preflight: $pass passed, $fail failed ----"
[ $fail = 0 ]
