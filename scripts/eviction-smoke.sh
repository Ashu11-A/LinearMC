#!/usr/bin/env bash
# Region cache eviction under rolling load, change and unload (one host per run).
#
# usage: scripts/eviction-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/eviction (git-ignored)
#   env FORMAT (default LINEAR; B_LINEAR for the Java version), CACHE (default 4), PORT, KEEP_WORK=1
# 12 regions with a cache of 4. Three rounds: load a region, set a new marker and overwrite a
# shared one, unload it while the next one loads. The shared marker shows a rollback to an older
# round. Then: clean stop, decode every stored chunk; restart, look at the markers in game; stop,
# decode again. Exit 0 = PASS.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
live_init eviction "$1" "$2" "${3:-$LIVE_ROOT/proof/eviction}"
live_set misc.region-file-cache-size "${CACHE:-4}"
live_yaml config/paper-world-defaults.yml chunks.delay-chunk-unloads-by 1s
FORMAT="${FORMAT:-LINEAR}"
NAMES=()
for kind in concrete stained_glass shulker_box glazed_terracotta wool; do
  for color in white orange magenta light_blue yellow lime pink gray light_gray cyan purple blue brown green red black; do NAMES+=("${color}_$kind"); done
done
REGIONS=(); for x in 6 8 10 12; do for z in 6 8 10; do REGIONS+=("$((x * 512)) $((z * 512))"); done; done
marker() { # region slot block-number   (slot 0 = shared, 1..3 = one per round)
  local x z; read -r x z <<< "${REGIONS[$1]}"; echo "$((x + $2 * 16 + 8)) 100 $((z + 8)) ${NAMES[$3]}"; }
box() { local x z; read -r x z <<< "${REGIONS[$1]}"; echo "$x $z $((x + 63)) $((z + 15))"; }

live_boot run1 "$FORMAT"
for r in 1 2 3; do
  for ((i = 0; i < 12; i++)); do
    { marker "$i" "$r" $(((r - 1) * 12 + i)); marker "$i" 0 $((36 + (r - 1) * 12 + i)); } > round.txt
    server_send "forceload add $(box "$i")"
    live_place round.txt
    server_send "forceload remove $(box "$i")"   # unload and eviction overlap the next regions
  done
  if [ "$r" = 2 ]; then server_send "save-all flush"; else sleep 13; fi
done
live_halt run1
for ((i = 0; i < 12; i++)); do
  for r in 1 2 3; do marker "$i" "$r" $(((r - 1) * 12 + i)); done
  marker "$i" 0 $((60 + i))
done > markers.txt
live_check run1 world markers.txt
live_boot run2 "$FORMAT"
for ((i = 0; i < 12; i++)); do live_send "forceload add $(box "$i")" @1; done
live_keep markers.txt
live_halt run2
live_check run2 world markers.txt
live_finish
