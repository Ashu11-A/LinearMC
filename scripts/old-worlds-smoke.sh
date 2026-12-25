#!/usr/bin/env bash
# Worlds of the released Java version open on another build, and the way back (one host per run).
#
# usage: scripts/old-worlds-smoke.sh <template-dir> <jar> <java-template-dir> <java-jar> [work-root]
#   <jar>, <java-jar>: a name inside its template (server.jar, horizon.jar) or a server jar path.
#     <java-jar> is the released Java version (tag v1.4.0-release.2) for the same Minecraft version.
#     Horizon: horizon.jar, with the plugin jar to test in each template's plugins/.
#   [work-root]: default proof/old-worlds (git-ignored)
#   env FORMATS (default "ANVIL V1 V2 V3 B_LINEAR"), PORT, KEEP_WORK=1
# Per format:
#   1 Java   : writes a new world in that format, 8 markers in 4 far regions, clean stop. The files
#              that hold the markers must really be in that format.
#   2 new    : boots the world as LINEAR; the 8 markers are in game; one more marker in an old
#              region and one in a new region; clean stop; all 10 on disk. Region r.-9.-9 is only on
#              disk, never loaded: an untouched region must survive too.
#   3 Java   : boots what the new build wrote with its own defaults; the 10 markers are in game;
#              one more; clean stop; all 11 on disk.
# PUMPKIN is not here: no server writes it by setting, and "/linear convert --to pumpkin" of the
# released Folia jar fails on every region (sources kept). Its reader is covered by the golden files.
# Every phase decodes every stored chunk with the Java reader. Exit 0 = PASS.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 4 ] || { sed -n '2,9p' "$0" >&2; exit 2; }
ROOT_DIR="${5:-$LIVE_ROOT/proof/old-worlds}"
START="$PWD"
live_init old-worlds-java "$3" "$4" "$ROOT_DIR"
JAVA_DIR="$WORK"; JAVA_LAUNCH="$LAUNCH"; JAVA_REPORT="$REPORT"
cd "$START" || exit 2
live_init old-worlds "$1" "$2" "$ROOT_DIR"
NEW_DIR="$WORK"; NEW_LAUNCH="$LAUNCH"; export LIVE_EXTRA_WORK="$JAVA_DIR"
grep -h 'sha256=' "$JAVA_REPORT" >> "$REPORT"
use() { if [ "$1" = java ]; then cd "$JAVA_DIR" && LAUNCH="$JAVA_LAUNCH"; else cd "$NEW_DIR" && LAUNCH="$NEW_LAUNCH"; fi || exit 2; export OOM_DIR="$PWD/oom"; }
hand_over() { rm -rf "$2/world"; mv "$1/world" "$2/world" && cp "$1"/markers*.txt "$2/" || exit 2; }

LOAD=("forceload add 3072 3072 3103 3087" "forceload add -3104 3072 -3073 3087" "forceload add 5120 -5120 5151 -5105")
for format in ${FORMATS:-ANVIL V1 V2 V3 B_LINEAR}; do
  say "== $format"
  case "$format" in
    ANVIL | B_LINEAR) args=("$format") ;;
    V1 | V2 | V3) args=(LINEAR "-Dlinearmc.implementation=$format") ;;
    *) bad "unknown format $format"; continue ;;
  esac
  use java; rm -rf world markers*.txt
  cat > markers-old.txt <<'MARKERS'
3080 100 3080 diamond_block
3096 100 3080 gold_block
-3080 100 3080 emerald_block
-3096 100 3080 lapis_block
5128 100 -5112 redstone_block
5144 100 -5112 coal_block
MARKERS
  printf '%s\n' "-4600 100 -4600 iron_block" "-4584 100 -4600 copper_block" > markers-untouched.txt
  live_boot "$format-1-java" "${args[@]}"
  live_send "${LOAD[@]}" "forceload add -4608 -4608 -4577 -4593" @5
  cat markers-old.txt markers-untouched.txt > markers.txt
  live_place markers.txt
  live_send "${LOAD[@]/ add / remove }" "forceload remove -4608 -4608 -4577 -4593" @3
  live_halt "$format-1-java"
  live_check "$format written by Java" world markers.txt "$format"

  hand_over "$JAVA_DIR" "$NEW_DIR"; use new
  live_boot "$format-2-new" LINEAR
  live_send "${LOAD[@]}" "forceload add 7168 7168 7183 7183" @5
  live_keep markers-old.txt
  printf '%s\n' "3081 100 3081 sponge" "7176 100 7176 bookshelf" > added.txt
  live_place added.txt
  live_send "forceload remove all" @3
  live_halt "$format-2-new"
  cat added.txt >> markers-old.txt; cat added.txt >> markers.txt
  live_check "$format after the new build" world markers.txt

  hand_over "$NEW_DIR" "$JAVA_DIR"; use java
  live_boot "$format-3-back" LINEAR
  live_send "${LOAD[@]}" "forceload add -4608 -4608 -4577 -4593" "forceload add 7168 7168 7183 7183" @5
  live_keep markers.txt
  echo "3082 100 3082 obsidian" > added.txt
  live_place added.txt
  live_halt "$format-3-back"
  cat added.txt >> markers.txt
  live_check "$format back on Java" world markers.txt
done
cp "$JAVA_DIR"/*.log "$NEW_DIR/"; use new
live_finish
