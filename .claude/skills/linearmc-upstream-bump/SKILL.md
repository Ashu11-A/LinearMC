---
name: linearmc-upstream-bump
description: Track and adopt upstream changes - new CanvasMC builds, Folia or Paper commits, Horizon releases and dev bundles, new Minecraft versions. Use when asked to update a server base, check whether patches still apply, port to a new MC line, or assess upstream drift.
---

# Upstream bumps

## Pins

| Upstream | File |
| --- | --- |
| Folia | `versions/servers/26.3/upstream.properties` |
| CanvasMC | `versions/servers/26.3/upstream.canvas.properties` |
| Horizon, for the jar | `versions/plugins/horizon/upstream.horizon.properties` |
| Horizon, for the tests | `versions/plugins/horizon/upstream.horizon-*.properties`, one bundle each |

`*_REF` is a full 40-character commit and `*_BUILD` the build number of that commit.
Change both together. The table in `release/RELEASE.md`, "Version pins", mirrors them.

## Is there something new? (read-only)

```bash
for f in versions/servers/26.3/upstream*.properties versions/plugins/horizon/upstream.horizon.properties; do
  (. "$f"; for p in FOLIA CANVAS HORIZON; do r=${p}_REPO b=${p}_BRANCH c=${p}_REF
    [ -z "${!r}" ] || echo "$p pin ${!c:0:8} head $(git ls-remote "${!r}" "refs/heads/${!b}" | cut -c1-8)"; done)
done
```

## The same Minecraft version, a new build

1. Change the pin.
2. Run `scripts/validate-all.sh`. It stages, compiles and tests every leg.
3. If the patches apply unchanged, this is a release with `N + 1`. If a patch had to
   change, raise `X.Y.Z` (`release/TAGS.md`).

For CanvasMC, `OVERLAY.md` has the steps when a patch fails.

## A new Minecraft version

- **Forks:** `CONTRIBUTING.md`, "Porting to a new MC version".
- **Horizon:**
  1. Check first that the pinned Horizon supports that version.
  2. Add `upstream.horizon-<mc>.properties` and run the mixin and adapter tests with its
     bundle.
  3. Correct the hooks that moved, and add a column to the status table of
     `MIXIN-CONTRACT.md`.
  4. Change `HORIZON_MC_RANGE`, which is in the name of the jar.
- The jar stays compiled against the oldest supported version. If that one changes,
  change `oldest` in `adapter/build.gradle.kts`, the default of `devBundle` in the Horizon
  `build.gradle.kts` and the unsuffixed pin.

## After any bump

- `scripts/audit-mixin-sites.sh <server.jar>` on the new server.
- The real servers (skill `linearmc-test`). The unit tests do not prove what the adapter
  finds at run time on CanvasMC with the plugin.
- `docs/architecture.md`, "Server legs", names what tends to break.
