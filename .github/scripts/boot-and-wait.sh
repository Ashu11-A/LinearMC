#!/usr/bin/env bash
# Starts a paperclip jar, waits for `Done (` in its log and stops it with the `stop` command.
#
# Usage: boot-and-wait.sh <jar> <workdir> <logfile> <max-wait-secs>
# Exit 0 only if the server came up and then stopped by itself. A server that never
# comes up, or hangs after `stop`, is killed as cleanup, and the check has failed.
set -u
JAR="$1"; DIR="$2"; LOG="$3"; MAXWAIT="${4:-240}"; STOPWAIT=120

cd "$DIR" || exit 1
echo "eula=true" > eula.txt
: > "$LOG"
PIPE="$(mktemp -u)"; mkfifo "$PIPE" || exit 1
java -jar "$JAR" --nogui < "$PIPE" > "$LOG" 2>&1 &
SRV=$!
exec 3> "$PIPE"; rm -f "$PIPE"
trap '' PIPE
echo "boot-and-wait: pid $SRV booting $JAR (cap ${MAXWAIT}s)"

fail() {
	echo "boot-and-wait: FAIL: $1; tail:"
	tail -n 40 "$LOG"
	if kill "$SRV" 2>/dev/null; then sleep 10; kill -9 "$SRV" 2>/dev/null; fi
	exit 1
}

for ((s = 0; ; s++)); do
	grep -q 'Done (' "$LOG" && break
	kill -0 "$SRV" 2>/dev/null || fail "the server ended before Done"
	((s < MAXWAIT)) || fail "no Done within ${MAXWAIT}s"
	sleep 1
done
echo "boot-and-wait: Done after about ${s}s"

echo stop >&3
for ((s = 0; s < STOPWAIT; s++)); do kill -0 "$SRV" 2>/dev/null || break; sleep 1; done
kill -0 "$SRV" 2>/dev/null && fail "still running ${STOPWAIT}s after stop"
wait "$SRV"; rc=$?
[ "$rc" = 0 ] || fail "the server ended with code $rc"
echo "boot-and-wait: OK, stopped after about ${s}s"
grep -ciE '^\[.*ERROR\]' "$LOG" || true
