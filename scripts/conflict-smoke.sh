#!/usr/bin/env bash
# One region stored as .mca AND .linear with different chunks (one host per run).
#
# usage: scripts/conflict-smoke.sh <template-dir> <server.jar|horizon.jar|other server jar path> [work-root]
#   [work-root]: default proof/conflict (git-ignored)
#   env PORT, KEEP_WORK=1
# Builds r.8.8.linear (gold marker, chunk 287,287) and r.8.8.mca (diamond marker, chunk 256,256)
# in separate worlds, puts both in one folder and boots LINEAR. The server must name r.8.8 in the
# log and leave both files byte-identical, so that nothing is lost and a person can choose.
# Control: the same world without the .linear converts and keeps the diamond. Exit 0 = PASS.
# Whether the conflict boot ends by itself or runs until "stop" is reported, not judged.
set -u
. "$(dirname "$0")/lib/live.sh"
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
live_init conflict "$1" "$2" "${3:-$LIVE_ROOT/proof/conflict}"
echo "4600 100 4600 gold_block" > gold.txt
echo "4104 100 4104 diamond_block" > diamond.txt
region() { find world -path '*overworld/region/r.8.8.*' -type f; }

live_boot linear LINEAR
live_send "forceload add 4592 4592" @5
live_place gold.txt
live_halt linear
live_check linear world gold.txt
mkdir -p kept/region mca/region both/region
cp "$(region)" kept/region/ || bad "no single r.8.8.linear"
rm -rf world
live_boot anvil ANVIL
live_send "forceload add 4096 4096" @5
live_place diamond.txt
live_halt anvil
live_check anvil world diamond.txt ANVIL
D="$(dirname "$(region | head -n 1)")"
cp "$D/r.8.8.mca" mca/region/
# The two files must really differ in chunks, or the test proves nothing.
if probe_java WorldCheck kept diamond.txt - > /dev/null 2>&1; then bad "setup: the .linear already holds the diamond"; fi
if probe_java WorldCheck mca gold.txt - > /dev/null 2>&1; then bad "setup: the .mca already holds the gold"; fi
cp kept/region/r.8.8.linear "$D/"
cp -a world world.before
( cd "$D" && sha256sum r.8.8.* ) > before.sha

server_start conflict.log -Xms512M -Xmx1G -Dlinearmc.format=LINEAR -jar "$LAUNCH" --nogui
if server_wait conflict.log 'Done (' 240; then READY=yes; sleep 5; else READY=no; fi
server_stop 180 || bad "conflict: hung after stop, or out of memory"
say "conflict: started=$READY exit=$SERVER_RC"
if ( cd "$D" && sha256sum r.8.8.* ) | cmp -s - before.sha; then say "conflict: both files unchanged"; else bad "conflict: the files of r.8.8 changed: $(cd "$D" && echo r.8.8.*)"; fi
if grep -q 'r\.8\.8' conflict.log; then say "conflict: named in the log"; else bad "conflict: r.8.8 is not in the log"; fi

rm -rf world; mv world.before world; rm "$D/r.8.8.linear"
live_boot control LINEAR
live_send "forceload add 4096 4096" @5
live_keep diamond.txt
live_halt control
live_check control world diamond.txt
[ -f "$D/r.8.8.linear" ] && [ ! -f "$D/r.8.8.mca" ] || bad "control: r.8.8.mca was not converted"
live_finish
