# Release package

Linear is the default, and each world can opt out to Anvil. New worlds write
`.linear` unless an operator pins a world back with
`region-format.format: ANVIL` in that world's `paper-world.yml`. The `.mca`
files of a Linear world are converted at startup. Every older Linear layout is
read; [../docs/upgrade-kotlin.md](../docs/upgrade-kotlin.md) covers the update
from 1.x.

The server jar is not copied into this directory. This file gives its path and
sha256; verify the checksum before you deploy it.

## 1. Contents

| Path | What |
| --- | --- |
| `RELEASE.md` | This file: pins, install, checks |
| `OPERATOR-NOTES.md` | Rollout, opt-out, monitoring, rollback |
| `region-format.yml` | Settings to paste: `global`, `world-defaults` (`LINEAR`, level `6`) and `per-world-example` (`ANVIL`) |

Referenced but not included:

| Artifact | Where |
| --- | --- |
| Paperclip jar | Built locally, or `linearmc-<server>-<mcversion>-<project>+build.<N>.jar` from the GitHub release for a project `v*` tag (the Horizon plugin is `linearmc-horizon-26.1-26.3-<project>+build.<N>.jar`, one jar for Paper/Folia/CanvasMC 26.1-26.3) |

## 2. Version pins

Single source of truth: `versions/servers/<line>/upstream.properties` for
Folia and `upstream.canvas.properties` for Canvas. Both carry a `<PREFIX>_BUILD`
used by the release notes and asset suffix. The Horizon pin lives at
`versions/plugins/horizon/upstream.horizon.properties` and carries
`HORIZON_BUILD` (the Horizon Jenkins build of `HORIZON_REF`, not the Paper
dev-bundle build) plus `HORIZON_MC_RANGE`.

Supported matrix (v2.0.0-release.1):

| Leg | Pin | Build |
| --- | --- | --- |
| Folia 26.3 | `ver/26.3.x` at `4e39ccda910bb159c647468e9c05276eb69f9c0e` | #30 |
| CanvasMC 26.3 | `main` at `7b8da22c18ff9855568fea2acfb13cd5a864b7e1` | #1060 |
| Horizon 1.0.0 | `31d1a1b7` (Horizon stable #90); Paper `26.1.2.build.74-stable` | #90 |

Folia 26.1.x and CanvasMC 26.1.2/26.2 are archived under `versions/servers/removed/` (Folia 26.1.2 hosts are served by
the Horizon plugin) and
are not part of the active matrix.

| Component | Pin |
| --- | --- |
| Java, build and runtime | `25` (verified on Temurin 25+36 LTS) |
| zstd-jni | `1.5.6-8` |
| LZ4 (`at.yawk.lz4:lz4-java`) | `1.10.1` in the Horizon plugin; the forks use the one of Minecraft |
| Kotlin library, inside our jar under another package name | `2.5.0` |
| OpenHFT zero-allocation-hashing | `2026.0` (XXH64) |
| Config defaults | `format: LINEAR`, `compression-level: 6`, `crash-on-broken-symlink: true`, `flush-frequency: 10`, `flush-max-threads: 1` |

The release page shows the sha256 of each asset. A local build is a different
file with a different sha. Always check the sha of the jar you deploy.
<!-- TODO(release build in CI): the sha256 of the three v2.0.0-release.1 jars. -->

## 3. Install on a clean node

```bash
# 0. Prereqs: Java 25 and roughly 2.5x the world size free.
java -version

# 1. Stage the server directory.
export SRV=/opt/folia-linear/node1
mkdir -p "$SRV"
cp <paperclip jar> "$SRV/"
(cd "$SRV" && sha256sum -c - <<<"<expected sha>  <jar name>")   # must print OK

# 2. First boot to generate stock configs, without your worlds, then stop.
#    cd "$SRV" && java -jar <jar> --nogui
#    Accept the EULA, stop the server.

# 3. Lay the region-format defaults over the generated configs.
#    paper-world-defaults.yml  <- what is under world-defaults in region-format.yml
#    paper-global.yml          <- what is under global in region-format.yml
#    Per-world paper-world.yml: leave the block out to inherit LINEAR; paste the
#    per-world-example block only to pin a world back to ANVIL.
#    Validate: python3 -c "import yaml,sys; yaml.safe_load(open(sys.argv[1]))" <file>

# 4. With the server stopped, back up everything before your worlds load on it:
cp -a <server folder> <backup folder>
diff -r <server folder> <backup folder> && date -u +%FT%TZ > <backup folder>/BACKUP_VERIFIED
#    Never revert without a snapshot like this.

# 5. Boot and confirm that no [region-format] line says "Falling back".
#    OPERATOR-NOTES.md has the order for switching world by world.
```

## 4. Knob defaults

| Key | Default | Notes |
| --- | --- | --- |
| `region-format.format` | `LINEAR` | An unknown value logs a warning and falls back to `ANVIL` |
| `region-format.linear.compression-level` | `6` | Outside 1-22 logs a warning and falls back to `6` |
| `region-format.linear.crash-on-broken-symlink` | `true` | A broken `.linear` symlink halts the server by design |
| `region-format.linear.flush-frequency` | `10` | Seconds. Below 1 logs a warning and falls back to `10` |
| `region-format.linear.flush-max-threads` | `1` | Threads that save region files |
| `region-format.linear.save-off-max-duration` | `120` | Seconds until saving turns on again; `0` = no limit |
| `region-format.linear.durable-player-data` | `true` | Player files are replaced with one rename |
| `region-format.linear.coupled-save.enabled` | `true` | Player files wait for the chunks around the player |
| `region-format.linear.coupled-save.interval` | `20` | Seconds between two saves of a region |

These are the names on the Folia fork.
[../docs/configuration.md](../docs/configuration.md) has the names of the other
legs and the settings that do nothing now.

## 5. Checks of this package

`region-format.yml` parses with `yaml.safe_load`, and the `config-check` job in
`.github/workflows/test.yml` checks its defaults. This runbook did not boot a
server.

## 6. Per-version builds

The supplement is version-scoped: each supported server line lives under
`versions/servers/<line>/` with its own pin, patches and tests. Folia 26.3
is built locally with `scripts/build.sh`; CanvasMC 26.3 and Horizon need the
post-apply overlay / standalone Gradle staging, so their paperclip jars are
owned by `.github/workflows/build.yml` (or a manual dispatch of it).

```bash
scripts/build.sh --mc 26.3     # Folia 26.3
scripts/build.sh               # every Folia line (Canvas-only lines skip)
```

Each supported leg produces its own jar. New release tags use
`vX.Y.Z-release.N`; `v1.1.4-release.1` is the first. One release attaches one
jar per matrix leg: fork legs are named
`linearmc-<server>-<mcversion>-<project>+build.<N>.jar` (so a
`v2.0.0-release.1` release containing Folia 26.3 at build #30 ships
`linearmc-folia-26.3-2.0.0+build.30.jar`), the Horizon plugin is
`linearmc-horizon-26.1-26.3-<project>+build.<N>.jar` (one generic jar for
Paper/Folia/CanvasMC 26.1-26.3). Deploy the jar matching your server line.

To release only some folders (a fix that applies to one line), dispatch the
workflow manually on the tag with the `versions` input:

```bash
gh workflow run build.yml --ref v2.0.0-release.1 -f versions=26.3
```

Pushed tags always release every version.
