#!/usr/bin/env bash
# Brand-new regions evicted before their first flush (one host per run, LINEAR).
#
# usage: scripts/newregion-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/newregion (git-ignored)
#   env CACHE (default 4), PORT, HEAP (default 3G), KEEP_WORK=1
# Nothing but an eviction or the stop writes a region here: flush-frequency 100000 s, coupled save
# off, level 9, cache 4. 12 regions x 3 areas of 32 chunks, 16 markers each; areas already marked
# are unloaded and loaded again while the next ones are marked. Then: clean stop, decode every
# stored chunk; restart, load every area, stop, decode again. Exit 0 = PASS.
set -u
HEAP="${HEAP:-3G}"
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
live_init newregion "$1" "$2" "${3:-$LIVE_ROOT/proof/newregion}"
live_set misc.region-file-cache-size "${CACHE:-4}"
live_yaml config/paper-world-defaults.yml chunks.delay-chunk-unloads-by 1s
live_linear flush-frequency 100000
live_linear compression-level 9
live_linear coupled-save.enabled false
BLOCKS=(red_concrete blue_concrete lime_concrete)
REGIONS=(); for x in 6 8 10 12; do for z in 6 8 10; do REGIONS+=("$((x * 512)) $((z * 512))"); done; done
box() { local x z; read -r x z <<< "${REGIONS[$1]}"; echo "$x $((z + $2 * 160)) $((x + 63)) $((z + $2 * 160 + 127))"; }   # region area
markers() { local x z i j; read -r x z <<< "${REGIONS[$1]}"
  for i in 0 1 2 3; do for j in 0 2 4 6; do echo "$((x + i * 16 + 8)) 100 $((z + $2 * 160 + j * 16 + 8)) ${BLOCKS[$2]}"; done; done; }
churn() { # region area tick: loaded for two ticks, unloaded for two
  if [ $((($3 + $1 + $2) % 4)) -lt 2 ]; then server_send "forceload add $(box "$1" "$2")"; else server_send "forceload remove $(box "$1" "$2")"; fi; }
churn_marked() { # tick; every area marked before batch $b of area $a
  local g o
  for ((g = 0; g < 12; g++)); do for ((o = 0; o <= a; o++)); do
    if [ "$o" -lt "$a" ] || [ "$g" -lt "$b" ]; then churn "$g" "$o" "$1"; fi
  done; done; }

live_boot run1 LINEAR
for a in 0 1 2; do for b in 0 4 8; do
  for ((g = b; g < b + 4; g++)); do server_send "forceload add $(box "$g" "$a")"; markers "$g" "$a"; done > batch.txt
  live_place batch.txt churn_marked
  cat batch.txt >> markers.txt
done; done
for ((t = 1; t <= 16; t++)); do
  for ((g = 0; g < 12; g++)); do for a in 0 1 2; do churn "$g" "$a" "$t"; done; done
  sleep 5
done
live_halt run1 1200
live_check run1 world markers.txt
live_boot run2 LINEAR
for ((g = 0; g < 12; g++)); do for a in 0 1 2; do server_send "forceload add $(box "$g" "$a")"; done; done
live_send @40
live_halt run2 1200
live_check run2 world markers.txt
live_finish
