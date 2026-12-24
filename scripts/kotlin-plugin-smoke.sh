#!/usr/bin/env bash
# A plugin that brings its own, newer Kotlin library runs beside LinearMC (one host per run, LINEAR).
#
# usage: scripts/kotlin-plugin-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/kotlin-plugin (git-ignored)
#   env PORT, KEEP_WORK=1
# Builds scripts/lib/kotlin-probe/ (never checked in as a jar) and boots twice with it. The plugin
# must see only its own library classes and be able to use them, and LinearMC must still store and
# read back its markers. The report names the Kotlin that the server itself has: "server=none" means
# that this jar has no plain Kotlin on the server's class path, so nothing could clash. Exit 0 = PASS.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
live_init kotlin-plugin "$1" "$2" "${3:-$LIVE_ROOT/proof/kotlin-plugin}"
mkdir -p plugins
if "$LIVE_LIB/kotlin-probe/build.sh" libraries plugins/KotlinProbe.jar > build.out 2>&1; then say "$(tail -n 1 build.out)"; else tail -n 20 build.out; bad "plugin build"; live_finish; fi
printf '%s\n' "3080 100 3080 diamond_block" "-3080 100 3080 gold_block" > markers.txt
for phase in write read; do
  live_boot "$phase" LINEAR
  live_send "forceload add 3072 3072 3087 3087" "forceload add -3088 3072 -3073 3087" @5
  if [ "$phase" = write ]; then live_place markers.txt; else live_keep markers.txt; fi
  live_halt "$phase"
  live_check "$phase" world markers.txt
  say "$phase: $(grep -o 'KotlinProbe: plugin=.*' "$phase.log" || echo 'KotlinProbe did not run')"
  say "$phase: $(grep -o 'KotlinProbe: library.*' "$phase.log")"
  grep -q 'KotlinProbe: OK' "$phase.log" || { bad "$phase: the plugin did not report OK"; grep -A8 KotlinProbe "$phase.log" | cut -c1-240 | head -n 30 >> "$REPORT"; }
done
live_finish
