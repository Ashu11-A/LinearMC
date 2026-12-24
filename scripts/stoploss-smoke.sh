#!/usr/bin/env bash
# Last chunk writes before a clean stop, with a tiny region cache (one host per run, LINEAR).
#
# usage: scripts/stoploss-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/stoploss (git-ignored)
#   env BOOTS (default 6, at most 6), CACHE (region-file-cache-size, default 4), PORT, KEEP_WORK=1
# 12 regions, 16 force-loaded chunks each. Every boot overwrites one marker per chunk with a new
# block, waits until the console confirmed all 192, then sends "stop". Afterwards every stored
# chunk of the world is decoded and each marker must hold the block of THIS boot.
# Proves that a region evicted while a chunk write is on its way does not lose that write.
# It is a race: judge a fix on 6 boots with zero failed writes. Exit 0 = PASS.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
live_init stoploss "$1" "$2" "${3:-$LIVE_ROOT/proof/stoploss}"
live_set misc.region-file-cache-size "${CACHE:-4}"
BLOCKS=(red_concrete blue_concrete lime_concrete pink_concrete cyan_concrete black_concrete)
LOAD=()
for rx in 6 8 10 12; do for rz in 6 8 10; do LOAD+=("forceload add $((rx * 512)) $((rz * 512)) $((rx * 512 + 63)) $((rz * 512 + 63))"); done; done

for ((b = 1; b <= ${BOOTS:-6} && b <= 6; b++)); do
  for rx in 6 8 10 12; do for rz in 6 8 10; do for i in 0 1 2 3; do for j in 0 1 2 3; do
    echo "$((rx * 512 + i * 16 + 8)) 100 $((rz * 512 + j * 16 + 8)) ${BLOCKS[b - 1]}"
  done; done; done; done > markers.txt
  live_boot "boot$b" LINEAR
  live_send "${LOAD[@]}" @10
  live_place markers.txt
  live_send @5
  live_halt "boot$b"
  live_check "boot$b" world markers.txt
done
live_finish
