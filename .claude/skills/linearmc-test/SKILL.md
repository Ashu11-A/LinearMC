---
name: linearmc-test
description: Choose and run the right LinearMC tests - core and adapter JUnit, the Linear suite on both forks, Horizon mixin tests per dev bundle, mixin site audit, and the live Paper/Folia/CanvasMC servers with migration scenarios. Use before claiming any change works or when validating a release jar.
---

# Testing LinearMC

## Without a server, cheapest first

| Layer | Command | Covers |
| --- | --- | --- |
| Static | `scripts/preflight.sh` | Inventory, pins, patches, config keys, parity, import lint |
| Core | `versions/plugins/horizon/1.0.0/gradlew -p core test` | Layouts with golden files, durability with a failure at each step, flush, save order, conversion, commands |
| Adapter | the same with `-p adapter`, then again with `-PtestBundle=<pin>` | The adapter on the classes of each Paper version, with the mixins applied |
| Mixins | `./gradlew test -PdevBundle=<pin>` in `versions/plugins/horizon/1.0.0/` | `MixinDescriptorsTest`: every hook is in that server |
| All, with both forks | `scripts/validate-all.sh [--jars]` | All of the above and `LinearNmsTestSuite` on Folia and CanvasMC |
| Real server class | `scripts/audit-mixin-sites.sh <server.jar>` | Every `new RegionFile` is redirected |

Never skip a bundle: the targets of mixins move between versions.

## On a real server

Most scripts take `<template-dir> <jar>`: a server folder that has started once, with an
accepted `eula.txt`, and the jar to start in it. For the plugin that is `horizon.jar`, with
our jar in `plugins/`. They work on a copy in `proof/`. The header of each script has its
options.

| Script | Proves |
| --- | --- |
| `server-smoke.sh <dir> <loadgen\|forceload\|idle> <sec> [horizon] [format]` | Starts, writes, flushes and stops |
| `migration-smoke.sh` | A world that was `.mca` keeps its chunks as Linear, and a clean stop without `save-all` loses nothing |
| `revert-smoke.sh` | The way back to `.mca`, and the permissions |
| `unload-smoke.sh` | An unloaded region is on disk while the server still runs |
| `save-barrier-smoke.sh` | `save-all flush` and its marker, the limit of `save-off`, coupled save |
| `stoploss-smoke.sh` | The last writes before `stop` are on disk. It is a race: fewer than 6 boots prove nothing |
| `eviction-smoke.sh` | Regions that leave a small cache under load do not go back to an older state |
| `newregion-smoke.sh` | New regions that leave the cache before their first flush |
| `conflict-smoke.sh` | `.mca` and `.linear` of one region with different chunks: both files stay as they are |
| `old-worlds-smoke.sh` (also the folder and jar of v1.4.0-release.2) | Worlds of the Java version open, take new chunks, and open there again |
| `cross-smoke.sh` | A world of one server opened by another, and back, with every chunk and entity |
| `kotlin-plugin-smoke.sh` | A plugin with its own Kotlin library works beside ours |
| `player-order-session.sh` | Player files follow their chunks, with a person who plays: [player-order.md](player-order.md). Exit 3 is INCONCLUSIVE, never a PASS |

The scripts that source `scripts/lib/live.sh` read every stored chunk of the stopped world
with the reader of the released Java version, and count failed writes and reads in the log.
They need 11 GB of free disk. They do not see an old version of a chunk that has no marker
and no log line.

**Servers to cover:** Paper, Folia and CanvasMC with Horizon and the plugin, the Folia fork
and the CanvasMC fork. LoadGen works only on Folia and CanvasMC; use `forceload` on Paper.

**What to run:** for any change to open, save, stop or convert, at least `migration-smoke.sh`
on each affected server. A fresh world proves nothing about existing ones.

## Rules

- **Never kill a server as a test step.** No crash simulation and no `timeout`. Stop it with
  the `stop` command and wait. Only `server_stop` in `scripts/lib/server.sh` may kill, and only
  a server that hangs after `stop`: TERM, then -9. Then the test FAILED (`SERVER_STUCK`) and
  the report says so. `kill -0` only checks that a process lives, so it is allowed.
- Durability is proved while the server runs, or after a clean `stop`.
- A server JVM that runs out of memory exits with code 3. That is a FAIL. Delete the heap dump
  after you noted its histogram.
- At most 2 servers at the same time, and none beside a fork build.
- Never accept the EULA for someone else.
- Report a failure with its output. A save, stop or migration behaviour that only unit tests
  cover keeps its `test_gap` in `parity/capabilities.yml`.
- Test folders and results go in `proof/` or `tests/`, which git ignores.

Console notes: Paper logs the output of `say`, CanvasMC does not. Prove a state with the answer
of a command, as `setblock <pos> <block> keep` in `migration-smoke.sh`.
