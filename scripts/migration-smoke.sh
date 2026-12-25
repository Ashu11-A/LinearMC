#!/usr/bin/env bash
# A world that was .mca keeps its chunks as Linear, and a clean stop loses nothing (one host per run).
#
# usage: scripts/migration-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/migration (git-ignored)
#   env FORCE_UPGRADE=1 (forks only: one more boot, with --forceUpgrade), PORT, KEEP_WORK=1
# A ANVIL:  an .mca world. B LINEAR: its chunks are there; change it, add a region, stop without save-all.
# C LINEAR: all of it is there. E ANVIL: two .mca regions, one unloaded again. F ANVIL: live convert:
# the unloaded region becomes .linear, the open one stays .mca and takes a change. G LINEAR: all is there.
# A lost marker is placed again by its check, so the first phase that misses it is the one that counts.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '4,6p' "$0" >&2; exit 2; }
live_init migration "$1" "$2" "${3:-$LIVE_ROOT/proof/migration}"
printf '%s\n' "8 100 8 diamond_block" "-8 100 -520 gold_block" > old.txt
printf '%s\n' "9 100 9 emerald_block" "2056 100 2056 lapis_block" > new.txt
printf '%s\n' "-2040 100 -2040 redstone_block" "-4090 100 -4090 iron_block" > convert.txt
echo "-2041 100 -2041 coal_block" > open.txt
cat old.txt new.txt > linear.txt; cat linear.txt convert.txt open.txt > all.txt
region() { find world -path "*/region/$1" | wc -l; }

live_boot A ANVIL
live_send "forceload add -16 -528 15 15"; live_place old.txt; live_send "save-all flush" @8
live_halt A; live_check A world old.txt
live_boot B LINEAR
live_send @10; live_keep old.txt
live_send "forceload add 2048 2048 2063 2063"; live_place new.txt
live_halt B; live_check B world linear.txt; live_single B
[ "$LIVE_LEG" != horizon ] || grep -q 'final stop drain complete' B.log || bad "B: no final stop drain"
live_boot C LINEAR
live_send @10; live_keep linear.txt
live_halt C
if [ "${FORCE_UPGRADE:-0}" = 1 ]; then
  LIVE_ARGS=--forceUpgrade live_boot D LINEAR
  live_send @5; live_keep linear.txt
  live_halt D; live_check D world linear.txt
fi
live_boot E ANVIL
live_send "forceload add -2048 -2048 -2033 -2033" "forceload add -4096 -4096 -4081 -4081"; live_place convert.txt
live_send "forceload remove -4096 -4096 -4081 -4081" @3
live_halt E
live_boot F ANVIL
live_send @10 "linear convert world --to-linear --execute" @20; live_place open.txt
live_halt F; live_check F world all.txt; live_single F
[ "$(region r.-8.-8.linear)$(region r.-8.-8.mca)" = 10 ] || bad "F: the convert did not replace the unloaded .mca"
[ "$(region r.-4.-4.mca)" = 1 ] || bad "F: the convert took the open .mca away"
live_boot G LINEAR
live_send "forceload add -4096 -4096 -4081 -4081" @10; live_keep all.txt
live_halt G; live_check G world all.txt
live_finish
