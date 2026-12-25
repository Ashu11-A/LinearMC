# Upgrading to 2.0.0

<!-- TODO(E5, old-worlds-smoke.sh and revert-smoke.sh on every leg): the list at the end names what those tests have to prove. Update it before the release. -->

This page is for server administrators who already run LinearMC. It says what changes, how to make a backup first, and how to go back.

## In short

- Your worlds and your configuration files work as they are. No conversion is required.
- Linear files are now always written in one layout, V3. Older ones are still read.
- An older Linear file is rewritten as V3 the first time one of its chunks changes.
- B_LINEAR is no longer written.
- Make a backup before the first start. Going back is possible, but only to v1.1.0 or newer.

## Make a backup first

1. Stop the server with the `stop` command and wait until the process has ended.
2. Check the free disk space: the copy needs as much as the server folder.
3. Copy the whole server folder: worlds, player files, configuration, plugins and the jar. Then add the marker that the operator manual asks for:

   ```bash
   cp -a /srv/minecraft /backup/minecraft-before-2.0.0
   diff -r /srv/minecraft /backup/minecraft-before-2.0.0 && date -u +%FT%TZ > /backup/minecraft-before-2.0.0/BACKUP_VERIFIED
   ```

   `diff` must print nothing. If it does, the copy is not good and the marker is not written.
4. Check the heap limit (`-Xmx`). Open regions now use Java heap instead of memory outside it. `performance.md` has the measured sizes.

Copy a `.b_linear` file always together with its `.b_linear.swp`. A copy of the whole folder does that.

## What happens to your files

| What you have | What 2.0.0 does |
| --- | --- |
| `.mca` in a world set to `ANVIL` | Read and written by the code of the server, as before |
| `.mca` in a world set to `LINEAR` | Converted to V3 at startup, as before. The server stops if a file cannot be converted |
| `.linear`, V1 | Read as it is. Rewritten as V3 when one of its chunks changes |
| `.linear`, V2 or V3 | Read as it is, and keeps its grid. V2 becomes V3 when one of its chunks changes |
| `.b_linear`, with or without `.b_linear.swp` | Read as it is. When a chunk changes, it becomes a `.linear` file, which is read back and compared; then the old files are deleted. If the old files are damaged, they stay. In a world set to `LINEAR`, a folder that still has an `.mca` file gets its `.b_linear` files converted at startup too |
| `.b_linear.swp` alone, left by a crash | Becomes a `.linear` file when the server first uses the folder, unless an `.mca` file has the same region |
| Pumpkin `.linear` | Read as it is. Before the first rewrite, the original is copied to `linear-legacy/` beside the storage folder |

This does not depend on the `format` setting: an old Linear file in a world set to `ANVIL` stays Linear and becomes V3 when it changes.

Only looking at a chunk never rewrites its region. At the first use of a folder with older files, the log says how many there are:

> `<folder>` has `<n>` regions in an old layout. Each one is rewritten as V3 the first time it changes.

The new speed applies only to files that are already V3. To rewrite a whole world at once, take a backup and run `/linear convert <world> --to linear --execute`. Pumpkin files need `--from pumpkin`.

## What changes in settings and commands

- `format: B_LINEAR` still loads, logs a warning and means `LINEAR`.
- `implementation`, `grid-size`, `compression-workers` and `long-distance-matching` do nothing now. The server names the ones it found in one log line. Keep them if you may go back.
- `/linear convert` accepts only `mca` and `linear` as targets. `--to v1`, `v2`, `v3`, `blinear` and `pumpkin`, `--to-blinear` and `--grid` are refused with a message.
- Without `--level`, a conversion uses the level of the world, not always 6.
- `/linearstats` has a new, shorter panel. Update any script that reads it.
- Some thread names changed, for example `linearmc-flush-heartbeat` is now `linear-pulse`.
- For plugin authors: the class names of the flush events and of `LinearStats` are the same. `getTotals()` of the events returns `LinearStats.FolderSnapshot` now, so a plugin that calls it has to be compiled again. The numbers of reads and writes and the averages in `LinearStats` are always 0.

`configuration.md`, `commands.md` and `observability.md` have the details.

## Which older versions can read the new files

| Version | Reads V3 files | How this is known |
| --- | --- | --- |
| v1.4.0-release.1, v1.4.0-release.2 | Yes | The storage code of this version read 200 regions written by the new core, with equal chunks and times |
| v1.1.0 to v1.3.0-release.2 | Yes | The code has a V3 reader for the same layout. Not tested with files of 2.0.0 |
| v1.0.0, and the old tags v1.2.0 and v1.3.0 without `-release` | **No** | It refuses the file with `Unsupported linear version 4`. Never start it on a world that 2.0.0 has changed |

The jar must also be for the Minecraft version of the world. The Folia fork is on 26.3 since v1.3.0-release.1, and one Horizon jar covers 26.1 to 26.3 since v1.1.2.

One rare case: a V3 file with grid 1 whose chunks were all deleted cannot be opened by an older version. Only files that already had grid 1 can get there.

## How to go back

Stop the server with `stop` first, then choose one:

- **To v1.4.0-release.2.** Put the old jar back, with your old configuration. It reads V3 files without conversion, and with its default settings it writes a region as V1 again when that region changes.
- **A world that was B_LINEAR.** The regions that became `.linear` stay `.linear` in the old version too, because an existing file wins over the setting. The old version can convert them with `/linear convert <world> --to-blinear --execute`.
- **A world with Pumpkin files.** The copies in `linear-legacy/` are from before the first change, so restoring one loses every later change of that region. To keep the changes and still have Pumpkin files, convert with the old version: `/linear convert <world> --from linear --to pumpkin --execute`.
- **To a server without LinearMC.** Do this while 2.0.0 still runs: set the world to `format: ANVIL`, restart, and run `/linear convert <world> --to-mca --execute`. Check that no file was SKIPPED or FAILED. A skipped file needs a restart and another run. Then replace the jar.
- **From the backup.** This always works, and loses what happened since the backup.

Before you convert with an older version, make sure that no region has two files. Up to v1.4.0-release.2, a conversion can delete a readable file when the other file of the same region has a different number of chunks. Run this in each `region`, `entities` and `poi` folder; it must print nothing:

```bash
ls | grep -E '^r\..*\.(mca|linear|b_linear)$' | sed -E 's/\.(mca|linear|b_linear)$//' | sort | uniq -d
```

## What is not proved yet

Proved so far, by automated tests of the storage core alone:

- 200 generated regions in each of the five layouts were read with equal chunks and times.
- 200 generated regions written by the new core were read by the last Java core with equal chunks and times.
- 200 random sequences of writes, deletes, saves and reopens ended with the same chunks in both.

Not proved, with the test that has to show it:

- Old worlds on a running server, and the way back to v1.4.0-release.2: TODO(old-worlds-smoke.sh, on every host).
- The way back to `.mca`: TODO(revert-smoke.sh, on every host).
- A plugin with its own Kotlin library beside LinearMC: TODO(kotlin-plugin-smoke.sh).
- The order of player files and chunks with a real player: TODO(player-order-session.sh).
- Real worlds on a running server. Speed was also measured on three real regions, without a server.
- Heap use on a server with many regions open. No test is planned.
- Long runs, network disks, and a power loss on real hardware. Crashes were only simulated, by failing each step of a save in a test.
