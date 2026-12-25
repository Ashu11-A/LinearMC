#!/usr/bin/env bash
# An unloaded region is on disk while the server still runs, without save-all or stop (one host per run).
#
# usage: scripts/unload-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/unload (git-ignored)
#   env UNLOAD_WAIT (seconds from the unload to the check, default 25: flush-frequency is 10), PORT, KEEP_WORK=1
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '4,6p' "$0" >&2; exit 2; }
live_init unload "$1" "$2" "${3:-$LIVE_ROOT/proof/unload}"
printf '%s\n' "3080 100 3080 diamond_block" "-3080 100 3080 gold_block" > markers.txt
load() { live_send "forceload $1 3072 3072 3087 3087" "forceload $1 -3088 3072 -3073 3087"; }

live_boot A LINEAR
load add; live_place markers.txt
touch unloaded; load remove; live_send "@${UNLOAD_WAIT:-25}"
for r in r.6.6 r.-7.6; do
  [ -n "$(find world -path "*/region/$r.linear" -newer unloaded)" ] || bad "$r.linear was not written after the unload"
done
cp -r world copy   # files are replaced as a whole, so a copy of a running world has no half file
kill -0 "$SERVER_PID" 2>/dev/null || bad "the server did not run during the check"
live_check running copy markers.txt
live_halt A; live_check A world markers.txt
[ "$(live_files mca)" = 0 ] || bad "A: a new Linear world has .mca files"
live_boot B LINEAR
load add; live_send @10; live_keep markers.txt
live_halt B
live_finish
