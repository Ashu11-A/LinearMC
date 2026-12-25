#!/usr/bin/env bash
# save-all flush and its marker file, and the time limit of save-off (one host per run, LINEAR).
#
# usage: scripts/save-barrier-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/barrier (git-ignored)
#   env PORT, KEEP_WORK=1
# Five rounds: save-off, change blocks, `save-all flush`, wait for a new id in save-all.done. Then
# nothing failed, no region file is newer than the marker, no temporary file is left, and a round
# wrote a region between its start and its end. After that a save-off without save-on must end by itself.
# Coupled save is on; the order of player files needs a player: scripts/player-order-session.sh.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '4,6p' "$0" >&2; exit 2; }
live_init barrier "$1" "$2" "${3:-$LIVE_ROOT/proof/barrier}"
live_linear save-off-max-duration 20
live_linear durable-player-data true
live_linear coupled-save.enabled true
live_linear coupled-save.interval 5
DONE=world/linear-checkpoint/save-all.done
field() { grep -oE "\"$1\" *: *[0-9]+" $DONE 2>/dev/null | grep -oE '[0-9]+$' || echo 0; }
flush() { # save-all flush, until the marker has a new id
  local before i; before=$(field id); server_send "save-all flush"
  for ((i = 0; i < 90; i++)); do [ "$(field id)" -gt "$before" ] && return 0; sleep 1; done
  bad "$1: no new marker for 90 s"; return 1
}
written() { find world \( -path '*/region/*' -o -path '*/entities/*' -o -path '*/poi/*' \) -name '*.linear' -printf '%T@\n' | awk "$@" | wc -l; }

live_boot run LINEAR
live_send "forceload add -32 -32 31 31" @20
inside=0
for r in 1 2 3 4 5; do
  live_send save-off @2
  for x in 3 -3; do for z in 2 -2; do live_send "setblock $((x * r)) 100 $((z * r)) minecraft:stone"; done; done
  live_send @1
  if flush "round $r"; then
    sleep 3
    during=$(written -v s="$(field startMs)" -v e="$(field endMs)" '$1 * 1000 >= s && $1 * 1000 <= e')
    after=$(written -v m="$(stat -c %.9Y $DONE)" '$1 > m')
    temp=$(find world \( -path '*/region/*' -o -path '*/entities/*' -o -path '*/poi/*' \) \( -name '*.tmp' -o -name '*.wip' -o -name '*.linear.*' \) | wc -l)
    say "round $r: failed=$(field failed) written_during=$during written_after=$after temporary=$temp"
    [ "$(field failed)$after$temp" = 000 ] || bad "round $r"
    inside=$((inside + during))
  fi
  live_send save-on @10
done
[ "$inside" -gt 0 ] || bad "no round wrote a region, so nothing was tested"
live_send save-off
if server_wait run.log 'longer than linear.save-off-max-duration' 45; then sleep 2; flush "after the limit of save-off"
else bad "save-off did not end by itself"; server_send save-on; fi
live_halt run; live_check run world
live_finish
