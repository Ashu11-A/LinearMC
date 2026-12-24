# Upgrading to the Kotlin version

<!-- Draft for the release notes. TODO(E3, E4, E5): recheck every point on the three finished legs before publishing. -->

This page is for server administrators who already run LinearMC. It says what changes, what to do first, and how to go back. It is a draft: `What is not proved yet` lists what still has to be tested.

## In short

- Your worlds and your configuration files work as they are. No conversion is required.
- Linear files are now always written in one layout, V3. Older ones are still read.
- An older Linear file is rewritten as V3 the first time one of its chunks changes.
- B_LINEAR is no longer written.
- Make a backup before the first start. Going back is possible, but see the Pumpkin and B_LINEAR notes below.

## Before you start

1. Stop the server cleanly and wait until it has ended.
2. Back up every world, with the marker file that the operator manual describes (`../release/OPERATOR-NOTES.md`).
3. Keep the jar and the configuration files of the version you run now.
4. Check the heap limit (`-Xmx`). Open regions now use Java heap instead of memory outside it. `performance.md` has the measured sizes.

## What happens to your files

| What you have | What the new version does |
| --- | --- |
| `.mca` | Same as before: read as it is, and converted at startup in a world set to Linear |
| `.linear`, V1 or V2 | Read as it is. Rewritten as V3 when one of its chunks changes |
| `.linear`, V3 | Read as it is. Keeps its grid |
| `.b_linear` with or without `.b_linear.swp` | Read as it is. When a chunk changes, it becomes a `.linear` file, which is read back and compared; then the old files are deleted. If the old files are damaged, they stay |
| `.b_linear.swp` alone, left by a crash | Becomes a `.linear` file when the server first uses the folder. The old version could miss such a file |
| Pumpkin `.linear` | Read as it is. Before the first rewrite, the original is copied to `linear-legacy/` beside the storage folder |

Only looking at a chunk never rewrites its region. At the first use of a folder with older files, the log says how many there are:

> `<folder>` has `<n>` regions in an old layout. Each one is rewritten as V3 the first time it changes.

The new speed applies only to files that are already V3. To rewrite a whole world at once, take a backup and run `/linear convert <world> --to linear --execute`. Pumpkin files need `--from pumpkin`.

## What changes in settings and commands

- `format: B_LINEAR` still loads, logs a warning and means `LINEAR`.
- `implementation`, `grid-size`, `compression-workers` and `long-distance-matching` do nothing now. The server names them in one log line. Keep them if you may go back.
- `/linear convert` accepts only `mca` and `linear` as targets. `--to v1`, `v2`, `v3`, `blinear` and `pumpkin`, `--to-blinear` and `--grid` are refused with a message.
- Without `--level`, a conversion uses the level of the world, not always 6.
- `/linearstats` has a new, shorter panel. Update any script that reads it.
- Some thread names changed, for example `linearmc-flush-heartbeat` is now `linear-pulse`.

`configuration.md`, `commands.md` and `observability.md` have the details.

## How to go back

Stop the server cleanly first, then choose one:

- **To the last Java version of LinearMC.** Put the old jar back, with your old configuration. It reads V3 files without conversion, and with its default settings it writes a region as V1 again when that region changes.
- **A world that was B_LINEAR.** The regions that became `.linear` stay `.linear` in the old version too, because an existing file wins over the setting. The old version can convert them with `/linear convert <world> --to-blinear --execute`.
- **A world with Pumpkin files.** The copies in `linear-legacy/` are from before the first change, so restoring one loses every later change of that region. To keep the changes and still have Pumpkin files, convert with the old version: `/linear convert <world> --from linear --to pumpkin --execute`.
- **To a server without LinearMC.** Before you replace the jar, set the world to `format: ANVIL` and run `/linear convert <world> --to-mca --execute`. Check that no file was SKIPPED or FAILED. A skipped file needs a restart and another run.
- **From the backup.** This always works, and loses what happened since the backup.

One rare case: a V3 file with grid 1 whose chunks were all deleted cannot be opened by the old version. Only files that already had grid 1 can get there.

## What is not proved yet

Proved so far, by automated tests of the storage core alone:

- 200 generated regions in each of the five layouts were read with equal chunks and times.
- 200 generated regions written by the Kotlin core were read by the last Java core with equal chunks and times.
- 200 random sequences of writes, deletes, saves and reopens ended with the same chunks in both.

Not proved:

- The Kotlin version on a running server: Folia, CanvasMC or Horizon, with or without players.
- Going back with a whole world on a real server. Only single region files were tested, and not the conversions by the old version named above.
- Real worlds. Regions and speed numbers are synthetic so far.
- Heap use on a server with many regions open.
- The order of player files and chunks with a real player.
- Long runs, network disks, and a power loss on real hardware. Crashes were only simulated, by failing each step of a save in a test.
