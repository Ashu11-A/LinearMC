# shellcheck shell=bash
# shellcheck disable=SC2034  # LIVE_* / READ_* are read by the sourcing script
# Shared steps of the live smokes that check stored chunks (source it; it sources server.sh).
#   live_init <name> <template-dir> <jar> <work-root>   fresh copy without its world; cd into it
#        <jar>: a name inside the template (server.jar, horizon.jar) or the path of another server jar
#   live_set <paper-global key> <value>   |  live_linear <key> <value>   settings, on every leg
#   live_boot <phase> <format> [jvm args] |  live_halt <phase> [secs]    log: <phase>.log
#   live_send <command|@secs>...
#   live_place <markers> [function]       setblock every marker until the console confirms it; the
#                                         function runs between two attempts (every 4 s)
#   live_keep <markers>                   every marker position is still occupied in game
#   live_check <label> <dir> [markers] [layout]   decode EVERY stored chunk under <dir> (WorldCheck.java)
#   live_files <ext>                      number of region, entity and poi files with that ending
#   live_single <label>                   no region is stored as .mca and .linear at the same time
#   live_finish                           report, RESULT line, exit code
# Marker files hold one "x y z block" per line (overworld).
# Every halt counts failed chunk writes and failed reads of ALL chunks in the log, marked or not.
# A passing run deletes its copies of the server libraries; KEEP_WORK=1 keeps them.
LIVE_LIB="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIVE_ROOT="$(cd "$LIVE_LIB/../.." && pwd)"
. "$LIVE_LIB/server.sh"
. "$LIVE_LIB/probe.sh"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS
export LC_ALL=C
FAIL=0

# Any line that means "this chunk did not reach the disk" (all formats, all legs), and the read side.
WRITE_FAIL='Failed to write chunk data|Failed to save (chunk|entity|poi) data|Failed to store (entity )?chunk|Serialization task for chunk data failed|Failed to flush (linear|chunk storage)|[Ff]ailed to (evict|close evicted)|Cannot save .* left the cache|are not saved yet|chunk writes did not land|could not write staged|did not terminate within|[Rr]egion.* is closed|has been deleted from disk'
READ_FAIL='Failed to (read|decompress) chunk|Failed to load entity chunk|Unhandled .*load exception|Attempting to read chunk data at|Corrupt regionfile|will be regenerated|could not be opened|is empty \(0 bytes\)|cannot be read|cannot read [0-9]+ chunks|is damaged|unreadable (master|swap)|unverifiable sector'

say() { echo "$*" | tee -a "$REPORT"; }
bad() { say "FAIL: $*"; FAIL=1; }

live_init() {
  local name="$1" free
  [ -d "$2" ] || { echo "template dir not found: $2" >&2; exit 2; }
  TEMPLATE="$(cd "$2" && pwd)"; LAUNCH="$3"; LIVE_JAR=""
  if [ ! -f "$TEMPLATE/$LAUNCH" ]; then
    [ -f "$LAUNCH" ] || { echo "launch jar not found: $TEMPLATE/$LAUNCH or $LAUNCH" >&2; exit 2; }
    LIVE_JAR="$(realpath "$LAUNCH")"; LAUNCH=server.jar
  fi
  grep -qsi '^eula=true' "$TEMPLATE/eula.txt" || { echo "$TEMPLATE/eula.txt does not hold an accepted EULA; only its owner may accept it" >&2; exit 2; }
  mkdir -p "$4" || exit 2
  free=$(df --output=avail -BG "$4" | tail -1 | tr -dc 0-9)
  [ "$free" -ge "${MIN_FREE_GB:-11}" ] || { echo "only $free GB of disk free (MIN_FREE_GB=${MIN_FREE_GB:-11})" >&2; exit 2; }
  WORK="$(cd "$4" && pwd)/$name-$(basename "$TEMPLATE")-$(date +%Y%m%d-%H%M%S)"
  mkdir "$WORK" || exit 2
  for free in libraries versions cache; do [ ! -d "$TEMPLATE/$free" ] || cp -al "$TEMPLATE/$free" "$WORK/"; done   # jars that nothing changes: hard links save disk
  tar -C "$TEMPLATE" --no-wildcards-match-slash --exclude=./libraries --exclude=./versions --exclude=./cache --exclude=./world --exclude=./world_nether --exclude=./world_the_end --exclude=./logs \
    --exclude='./*.log' --exclude=./oom --exclude='./*.txt' --exclude=./cmd.pipe -cf - . | tar -C "$WORK" -xf - || exit 2
  cp "$TEMPLATE/eula.txt" "$WORK/"
  [ -z "$LIVE_JAR" ] || cp "$LIVE_JAR" "$WORK/$LAUNCH" || exit 2
  cd "$WORK" || exit 2
  REPORT="$WORK/$name-report.txt"; : > "$REPORT"
  touch server.properties
  live_property server-ip 127.0.0.1; live_property server-port "${PORT:-25585}"
  live_property enable-rcon false; live_property enable-query false; live_property management-server-enabled false
  if [ "$LAUNCH" = horizon.jar ]; then LIVE_LEG=horizon
  elif [ -f config/canvas-server.yml ]; then LIVE_LEG=canvas
  else LIVE_LEG=folia; fi
  probe_build || { echo "could not build the chunk probe" >&2; exit 2; }
  say "$name: leg=$LIVE_LEG jar=$(basename "${LIVE_JAR:-$LAUNCH}") sha256=$(sha256sum "$LAUNCH" | cut -c1-16)"
}

live_property() { if grep -q "^$1=" server.properties; then sed -i "s|^$1=.*|$1=$2|" server.properties; else echo "$1=$2" >> server.properties; fi; }
live_yaml() { python3 -I "$LIVE_LIB/yaml-set.py" "$@" >> "$REPORT" || { bad "could not set $2 in $1"; live_finish; }; }
live_set() { live_yaml config/paper-global.yml "$1" "$2"; }
live_linear() {
  case "$LIVE_LEG/$1" in
    horizon/*) live_yaml plugins/LinearMC/config.yml "region-format.linear.$1" "$2" ;;
    canvas/compression-level) live_yaml config/canvas-worlds.yml "region-format.$1" "$2" ;;
    canvas/*) live_yaml config/canvas-server.yml "linear.$1" "$2" ;;
    folia/compression-level) live_yaml config/paper-world-defaults.yml "region-format.linear.$1" "$2" ;;
    *) live_yaml config/paper-global.yml "region-format.linear.$1" "$2" ;;
  esac
}

live_boot() {
  local phase="$1" format="$2"; shift 2
  # shellcheck disable=SC2086  # LIVE_ARGS: server arguments
  server_start "$phase.log" -Xms512M "-Xmx${HEAP:-1G}" "-Dlinearmc.format=$format" "$@" -jar "$LAUNCH" --nogui ${LIVE_ARGS:-}
  if ! server_wait "$phase.log" 'Done (' "${BOOT_WAIT:-400}"; then
    bad "$phase: SERVER_NOT_READY"; server_stop 90; tail -n 15 "$phase.log" >> "$REPORT"; live_finish
  fi
}

live_halt() {
  local phase="$1" w r
  server_stop "${2:-240}"
  w=$(grep -cE "$WRITE_FAIL" "$phase.log"); r=$(grep -cE "$READ_FAIL" "$phase.log")
  say "$phase: exit=$SERVER_RC stuck=$SERVER_STUCK failed_writes=$w failed_reads=$r (all chunks)"
  if [ "$w" != 0 ] || [ "$r" != 0 ]; then
    FAIL=1
    grep -E "$WRITE_FAIL|$READ_FAIL" "$phase.log" | cut -c1-260 | sort | uniq -c | head -n 20 >> "$REPORT"
  fi
  [ "$SERVER_RC" = 0 ] || bad "$phase: java exit $SERVER_RC"
  if [ "$SERVER_STUCK" = 1 ] || [ "$SERVER_OOM" = 1 ]; then bad "$phase: hung after stop, or out of memory"; live_finish; fi
}

live_send() { local c; for c in "$@"; do case "$c" in @*) sleep "${c#@}" ;; *) server_send "$c"; sleep 0.2 ;; esac; done; }

live_place() {
  local from i x y z block missing
  from=$(($(stat -c %s "$SERVER_LOG") + 1))
  for ((i = 0; i < 480; i++)); do
    tail -c "+$from" "$SERVER_LOG" | grep -oE 'Changed the block at [-0-9]+, [-0-9]+, [-0-9]+' > placed.tmp
    missing=0
    while read -r x y z block; do
      grep -qxF "Changed the block at $x, $y, $z" placed.tmp && continue
      missing=$((missing + 1))
      [ $((i % 8)) != 0 ] || server_send "setblock $x $y $z minecraft:$block"
    done < "$1"
    [ "$missing" = 0 ] && break
    kill -0 "$SERVER_PID" 2>/dev/null || break
    [ $((i % 8)) != 7 ] || [ -z "${2:-}" ] || "$2" $((i / 8))
    sleep 0.5
  done
  rm -f placed.tmp
  [ "$missing" = 0 ] || bad "$missing of $(wc -l < "$1") markers never confirmed by the console"
}

live_keep() { # one at a time, so that every answer belongs to its marker
  local x y z _ from i answer kept=0 total=0
  while read -r x y z _; do
    total=$((total + 1)); answer=""
    for ((i = 0; i < 100; i++)); do
      if [ $((i % 20)) = 0 ]; then from=$(($(stat -c %s "$SERVER_LOG") + 1)); server_send "setblock $x $y $z minecraft:bedrock keep"; fi
      sleep 0.1
      answer=$(tail -c "+$from" "$SERVER_LOG" | grep -oE "Could not set the block|Changed the block at $x, $y, $z" | head -n 1)
      [ -n "$answer" ] && break
    done
    if [ "$answer" = "Could not set the block" ]; then kept=$((kept + 1)); else bad "in game: $x $y $z is ${answer:-unanswered}"; fi
  done < "$1"
  say "in game: $kept/$total markers present"
}

live_check() {
  local out rc
  out=$(probe_java WorldCheck "$2" "${3:--}" "${4:--}" 2> "check-$1.err"); rc=$?
  say "disk $1: $(tail -n 1 <<< "$out")"
  [ "$rc" = 0 ] && { rm -f "check-$1.err"; return 0; }
  FAIL=1
  { grep '^BAD' <<< "$out" | head -n 40; grep -vE '^SLF4J|INFO' "check-$1.err" | head -n 10; } | tee -a "$REPORT"
  return 1
}

live_files() { find world \( -path '*/region/*' -o -path '*/entities/*' -o -path '*/poi/*' \) -name "*.$1" 2>/dev/null | wc -l; }
live_single() {
  local f both=0
  while IFS= read -r f; do [ ! -f "${f%.mca}.linear" ] || both=$((both + 1)); done < <(find world -name '*.mca')
  [ "$both" = 0 ] || bad "$1: $both regions are stored as .mca and .linear"
}

live_finish() {
  {
    echo "--- warnings and errors ---"
    grep -hE 'WARN|ERROR|Exception' ./*.log 2>/dev/null | sed 's/^\[[0-9:]* //' | grep -vE 'OFFLINE|no attempt to auth|internet access|online-mode' \
      | cut -c1-240 | sort | uniq -c | sort -rn 2>/dev/null | head -n 25
  } >> "$REPORT"
  if [ "$FAIL" = 0 ]; then
    say "RESULT: PASS ($WORK)"
    [ "${KEEP_WORK:-0}" = 1 ] || for d in "$WORK" "${LIVE_EXTRA_WORK:-}"; do [ -z "$d" ] || rm -rf "$d/libraries" "$d/versions" "$d/cache"; done
    exit 0
  fi
  say "RESULT: FAIL ($WORK)"; exit 1
}
