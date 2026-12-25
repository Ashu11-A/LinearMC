#!/usr/bin/env bash
# The way back from Linear to .mca with the convert command (one host per run).
#
# usage: scripts/revert-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/revert (git-ignored)
#   env PORT, KEEP_WORK=1
# A ANVIL: an .mca world. B LINEAR: a new region, then convert all to .linear. C LINEAR: convert all
# back to .mca. D and E ANVIL: everything is there, twice, and the console may use both stats commands
# (LinearPermissionsTest covers who may not). Nothing is force-loaded during a convert.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '4,6p' "$0" >&2; exit 2; }
live_init revert "$1" "$2" "${3:-$LIVE_ROOT/proof/revert}"
echo "2056 100 2056 diamond_block" > old.txt
echo "-2040 100 -2040 gold_block" > new.txt
cat old.txt new.txt > all.txt
load() { live_send "forceload $1 2048 2048 2063 2063" "forceload $1 -2048 -2048 -2033 -2033"; }
convert() { local w; for w in world world_nether world_the_end; do live_send "linear convert $w --to-$1 --execute"; done; }
gone() { local n; n=$(live_files "$2"); [ "$n" = 0 ] || bad "$1: $n .$2 files are left"; }

live_boot A ANVIL
load add; live_place old.txt; live_send "save-all flush" @8; load remove; live_send @3
live_halt A
live_boot B LINEAR
load add; live_send @10; live_keep old.txt; live_place new.txt; load remove
live_send @5; convert linear; live_send @25
live_halt B; live_check B world all.txt; gone B mca
live_boot C LINEAR
live_send @5; convert mca; live_send @30
live_halt C; live_check C world all.txt; gone C linear; gone C b_linear
for phase in D E; do
  live_boot $phase ANVIL
  load add; live_send @10; live_keep all.txt; live_send "linear stats" "linearstats" @2; load remove; live_send @3
  live_halt $phase; gone $phase linear
  [ "$(grep -c 'Linear stats (' $phase.log)" -ge 2 ] || bad "$phase: the console did not get both stats"
done
live_check E world all.txt
live_finish
