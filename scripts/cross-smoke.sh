#!/usr/bin/env bash
# A world written by one plugin build opened by the other, and back (one host per run, LINEAR).
#
# usage: scripts/cross-smoke.sh <template-a> <jar-a> <template-b> <jar-b> [work-root]
#   A writes a new world, B opens it, A opens it again. Swap the templates for the other way round.
# Areas of 8 x 8 chunks: three are loaded again by B, one is only on disk there. Blocks, a bell (poi)
# and armour stands (entities) mark them. After every step every chunk that was stored before must
# still be stored and decode, and the chunks of the untouched area must be the same bytes. The server
# deletes an entity chunk when its last entity walks out, so such a chunk may go only when each of its
# entities (by UUID) is stored in another one.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 4 ] || { sed -n '2,9p' "$0" >&2; exit 2; }
ROOT_DIR="${5:-$LIVE_ROOT/proof/cross}"; START="$PWD"
live_init cross-a "$1" "$2" "$ROOT_DIR"; A_DIR="$WORK"; A_LAUNCH="$LAUNCH"; A_REPORT="$REPORT"
cd "$START" || exit 2
live_init cross-b "$3" "$4" "$ROOT_DIR"; B_DIR="$WORK"; B_LAUNCH="$LAUNCH"; export LIVE_EXTRA_WORK="$A_DIR"
{ grep -h sha256= "$A_REPORT"; for d in "$A_DIR" "$B_DIR"; do sha256sum "$d"/plugins/*.jar; done; } | tee -a "$REPORT"
use() { if [ "$1" = a ]; then cd "$A_DIR" && LAUNCH="$A_LAUNCH"; else cd "$B_DIR" && LAUNCH="$B_LAUNCH"; fi || exit 2; export OOM_DIR="$PWD/oom"; }
hand_over() { rm -rf "$2/world"; mv "$1/world" "$2/world" && cp "$1"/markers.txt "$1"/list.txt "$2/" || exit 2; }
AREAS=("3072 3072 3199 3199" "-3200 3072 -3073 3199" "5120 -5120 5247 -4993")
FAR="-4736 -4736 -4609 -4609"
compare() { # label far-comparison: list.old against list.txt
  python3 -I "$LIVE_LIB/compare.py" list.old list.txt "$2" > compare.txt; local rc=$?
  say "$1: $(tail -n 1 compare.txt)"; grep -vE '^before' compare.txt | tee -a "$REPORT"
  [ "$rc" = 0 ] || bad "$1: a stored chunk or entity is missing, or an untouched chunk changed"
}
step() { # dir label far-comparison
  mv list.txt list.old; cp list.old "list-before-$1.txt"; LIST="$PWD/list.txt" live_check "$1" world markers.txt; compare "$1" "$2"
}
use a
cat > markers.txt <<'M'
3080 100 3080 diamond_block
3180 100 3180 bell
-3080 100 3080 emerald_block
-3190 100 3190 lectern
5128 100 -5112 redstone_block
5240 100 -5000 barrel
-4600 100 -4600 iron_block
-4616 100 -4616 gold_block
-4730 100 -4730 bell
M
sed -i '/^-4600 /d' markers.txt   # outside the far area
live_boot 1-write LINEAR
for a in "${AREAS[@]}" "$FAR"; do live_send "forceload add $a" @4; done
live_place markers.txt
live_send "summon minecraft:armor_stand 3085 110 3085 {NoGravity:1b}" "summon minecraft:armor_stand -3085 110 3085 {NoGravity:1b}" "summon minecraft:armor_stand -4620 110 -4620 {NoGravity:1b}" @5
for a in "${AREAS[@]}" "$FAR"; do live_send "forceload remove $a"; done
live_send @3
live_halt 1-write
LIST="$PWD/list.txt" live_check 1-write world markers.txt

hand_over "$A_DIR" "$B_DIR"; use b
live_boot 2-other LINEAR
for a in "${AREAS[@]}"; do live_send "forceload add $a" @3; done
grep -v '^-4' markers.txt > near.txt; live_keep near.txt
echo "3081 100 3081 sponge" > added.txt; live_place added.txt
live_send "forceload add 7168 7168 7231 7231" @5
live_halt 2-other
cat added.txt >> markers.txt; step 2-other same

hand_over "$B_DIR" "$A_DIR"; use a
live_boot 3-back LINEAR
for a in "${AREAS[@]}" "$FAR"; do live_send "forceload add $a" @3; done
live_keep markers.txt
live_halt 3-back
step 3-back any
cp "$A_DIR"/*.log "$B_DIR/"; tail -n +2 "$A_REPORT" >> "$B_DIR/cross-a-report.txt"; use b
live_finish
