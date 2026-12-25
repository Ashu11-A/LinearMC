# Release package

New worlds are Linear by default, and a world can stay on Anvil. The `.mca` files
of a Linear world are converted when the server starts, so make a backup first.
Older Linear layouts are read as they are.
[../docs/upgrade-kotlin.md](../docs/upgrade-kotlin.md) covers the update from 1.x.

## 1. Contents

| Path | What |
| --- | --- |
| `RELEASE.md` | Pins, install steps, builds |
| [OPERATOR-NOTES.md](OPERATOR-NOTES.md) | Rollout, opt-out, monitoring, rollback |
| [region-format.yml](region-format.yml) | Settings of the Folia fork to paste: `global`, `world-defaults` and `per-world-example` |
| [TAGS.md](TAGS.md) | Names of tags and jars |

The jars are on the GitHub release, not in this folder.

## 2. Version pins

The pin files are the source of truth, and this table mirrors them:
`versions/servers/<line>/upstream.properties` (Folia),
`versions/servers/<line>/upstream.canvas.properties` (CanvasMC) and
`versions/plugins/horizon/upstream.horizon.properties` (Horizon).

Supported matrix (v2.0.0-release.1):

| Leg | Pin | Build |
| --- | --- | --- |
| Folia 26.3 | `ver/26.3.x` at `4e39ccda910bb159c647468e9c05276eb69f9c0e` | #30 |
| CanvasMC 26.3 | `main` at `7b8da22c18ff9855568fea2acfb13cd5a864b7e1` | #1060 |
| Horizon 1.0.0, for 26.1 to 26.3 | `main` at `31d1a1b70c8e0b5f5a62ded774bb9f1f8bf3e7bc`; compiled against Paper `26.1.2.build.74-stable` | #90 |

`HORIZON_BUILD` is the build of Horizon, not of the Paper bundle. Folia 26.1.x
and CanvasMC 26.1.2 and 26.2 are archived in `versions/servers/removed/`. Hosts
on those versions use the Horizon plugin.

| Component | Version |
| --- | --- |
| Java, to build and to run | 25 |
| Kotlin library, inside our jar under another package name | `2.5.0` |
| zstd-jni | `1.5.6-8` |
| LZ4 (`at.yawk.lz4:lz4-java`) | `1.10.1` in the Horizon plugin; the forks use the one of Minecraft |
| OpenHFT zero-allocation-hashing (XXH64) | `2026.0` |

The release page shows the sha256 of each asset. A local build is another file
with another checksum. Check the one of the jar you deploy.

<!-- TODO(release build in CI): the sha256 of the three v2.0.0-release.1 jars. -->

## 3. Install on a clean node

These steps are for the Folia fork.
[../docs/configuration.md](../docs/configuration.md) has the files of the other
legs.

```bash
# 0. Java 25, and free space of about 2.5 times the size of the worlds.
java -version

# 1. Put the jar in a new folder and check it.
export SRV=<server folder>
mkdir -p "$SRV"
cp <paperclip jar> "$SRV/"
(cd "$SRV" && sha256sum -c - <<<"<expected sha>  <jar name>")   # must print OK

# 2. Start once WITHOUT your worlds, to create the config files.
#    Accept the EULA, start again, then stop with "stop".
(cd "$SRV" && java -jar <jar name> --nogui)

# 3. Copy the settings from region-format.yml:
#    global            -> config/paper-global.yml
#    world-defaults    -> config/paper-world-defaults.yml
#    per-world-example -> paper-world.yml of a world that must stay on Anvil

# 4. With the server stopped, back up everything BEFORE your worlds load on it.
cp -a <server folder> <backup folder>
diff -r <server folder> <backup folder> && date -u +%FT%TZ > <backup folder>/BACKUP_VERIFIED
#    Never go back without a verified copy like this one.

# 5. Start. No [region-format] line in the log may say "Falling back".
```

[OPERATOR-NOTES.md](OPERATOR-NOTES.md) says how to switch world by world.

## 4. Knob defaults

[../docs/configuration.md](../docs/configuration.md) is the home of every
setting, its default and its name on each leg. `region-format.yml` has the
defaults of the Folia fork, ready to paste. The `config-check` job of `test.yml`
checks its format (`LINEAR`, and `ANVIL` in the example) and its level (6).

## 5. Per-version builds

`.github/workflows/build.yml` builds every leg and attaches one jar for each to
the GitHub release. [TAGS.md](TAGS.md) has their names. A tag always builds every
leg. To build only some of them again, start the workflow by hand on the tag:

```bash
gh workflow run build.yml --repo Ashu11-A/LinearMC --ref v2.0.0-release.1 -f versions=26.3
gh workflow run build.yml --repo Ashu11-A/LinearMC --ref v2.0.0-release.1 -f versions=horizon
```

`26.3` is both forks. The plugin needs its own word, `horizon`.
[../CONTRIBUTING.md](../CONTRIBUTING.md#build-from-source) has the local build.
