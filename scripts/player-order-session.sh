#!/usr/bin/env bash
# Player order with a real player: a player file is never written before the chunks around it.
#
# usage: scripts/player-order-session.sh <template-dir> <server.jar|horizon.jar|other server jar path> [minutes] [work-root]
#   [minutes]: how long the player stays, default 5; [work-root]: default proof/player-order (git-ignored)
#   env PLAYER_WAIT (seconds to wait for the player, default 900), PORT (default 25585), KEEP_WORK=1
# Steps for the player: .claude/skills/linearmc-test/player-order.md.
# Local test server on 127.0.0.1, fresh world, coupled save on (every 5 s, debug lines on). Waits for
# a player, gives the items, runs scripts/coupled-order-check.py for the whole session including the
# stop, then decodes every stored chunk. Exit 0 = PASS, 1 = FAIL, 3 = INCONCLUSIVE (nobody joined, or
# no player file was written in a way that proves the order): never read 3 as a PASS.
set -u
HEAP="${HEAP:-2G}"
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,7p' "$0" >&2; exit 2; }
MINUTES="${3:-5}"
live_init player-order "$1" "$2" "${4:-$LIVE_ROOT/proof/player-order}"
live_linear coupled-save.enabled true
live_linear coupled-save.interval 5
CHEST=8,201,8
live_boot session LINEAR -Dlinearmc.coupled-save.debug=true
live_send "forceload add 0 0 15 15" @5
for x in 5 6 7 8 9; do for z in 5 6 7 8 9; do echo "$x 200 $z glass"; done; done > platform.txt
echo "8 201 8 chest" >> platform.txt
live_place platform.txt
echo; echo ">>> Join 127.0.0.1:$(sed -n 's/^server-port=//p' server.properties) now (waiting ${PLAYER_WAIT:-900} s)"
PLAYER=""
if server_wait session.log 'joined the game' "${PLAYER_WAIT:-900}"; then
  PLAYER=$(grep -oE '[A-Za-z0-9_]{1,16} joined the game' session.log | head -n 1 | cut -d' ' -f1)
  live_send "op $PLAYER" "gamemode creative $PLAYER" "give $PLAYER minecraft:nether_star 64" "tp $PLAYER 6 201 6" @8
  echo ">>> $PLAYER is in. Follow the steps for $MINUTES minutes; stay connected until the server stops."
  # Samples until 45 s after the session, so that save-all and the stop are covered too.
  python3 "$LIVE_ROOT/scripts/coupled-order-check.py" "$WORK" --log "$WORK/session.log" --from-start --seconds $((MINUTES * 60 + 45)) \
    --chest "$CHEST=minecraft:nether_star" --snapshots "$WORK/snapshots" --report "$WORK/order.txt" > order.out 2>&1 &
  CHECK=$!
  sleep $((MINUTES * 60))
  echo ">>> Time is up; saving and stopping."
  live_send "save-all flush" @10
fi
live_halt session
live_check session world platform.txt
if [ -z "$PLAYER" ]; then
  say "nobody joined"; ORDER=3
else
  wait "$CHECK"; ORDER=$?
  tail -n 25 order.out | sed "s/$PLAYER/player/g" | tee -a "$REPORT"
fi
say "order check: exit $ORDER (0 PASS, 1 FAIL, 3 INCONCLUSIVE)"
if [ "$ORDER" = 3 ] && [ "$FAIL" = 0 ]; then say "RESULT: INCONCLUSIVE ($WORK)"; exit 3; fi
[ "$ORDER" = 0 ] || FAIL=1
live_finish
