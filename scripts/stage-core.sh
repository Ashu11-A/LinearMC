#!/usr/bin/env bash
# Guard: no leg patch holds code of ours. A patch only calls it, so the guard fails on
#   * every hunk of a file in io/linearmc/ (owned by core/ and adapter/);
#   * every hunk of a file in net/linear/ (owned by linear-core/), except the
#     tests in src/test, which may use that package for package-visible access.
# (Retired replay direction: this script used to stage net/linear/* out of
# the patches into common/linear-core/src; core is now the source of truth,
# so replaying from patches would resurrect stale duplicates.)
#
# Usage: scripts/stage-core.sh [--mc <ver>]  (default: 26.3)
set -u
SUPPLEMENT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MC="${1:-}"
if [ "${1:-}" = "--mc" ]; then MC="${2:?--mc needs a value}"; fi
MC="${MC:-26.3}"

VD="$SUPPLEMENT_DIR/versions/servers/$MC"
hunks() { grep -rn "^+++.*$1/" "$VD/folia/patches" "$VD/folia/patches-next" "$VD/common" "$VD/canvasmc/patches" "$VD/canvasmc/overlay" "$SUPPLEMENT_DIR/versions/servers/common/canvas/overlay" 2>/dev/null; }
OFFENDERS="$(hunks net/linear | grep -v 'src/test/'; hunks io/linearmc)"
if [ -n "$OFFENDERS" ]; then
  echo "stage-core GUARD FAIL: net/linear/* and io/linearmc/* belong in linear-core/, core/ and adapter/, not in patches:" >&2
  echo "$OFFENDERS" >&2
  exit 1
fi
echo "stage-core guard OK: no net/linear/* or io/linearmc/* hunks in $VD/{folia/{patches,patches-next},common,canvasmc/{patches,overlay}} + versions/servers/common/canvas/overlay"
