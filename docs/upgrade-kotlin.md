# Upgrading to 2.0.0


For servers that already run LinearMC. If you come from a server without it, use the [quick start](../README.md#quick-start).

- Your worlds and config files work as they are. You do not have to convert anything.
- New Linear files are always V3. An older one is rewritten as V3 the first time one of its chunks changes.
- You can go back, but only to v1.1.0 or newer.

## Upgrade

1. Stop the server with `stop` and wait until the process has ended.
2. Copy the whole server folder: worlds, players, config, plugins and jar. You need free space for all of it.

   ```bash
   cp -a /srv/minecraft /backup/minecraft-before-2.0.0
   diff -r /srv/minecraft /backup/minecraft-before-2.0.0 && date -u +%FT%TZ > /backup/minecraft-before-2.0.0/BACKUP_VERIFIED
   ```

   If `diff` prints something, the copy is not good.
3. Check the heap limit (`-Xmx`). Open regions are now in the Java heap. [Performance](performance.md#memory) has the sizes.
4. Replace the jar.
5. Start the server and read the log. This line is normal:

   ```text
   <folder> has <n> regions in an old layout. Each one is rewritten as V3 the first time it changes.
   ```

Files that are already V3 save and open faster. To rewrite a whole world at once, make a backup and run:

```text
/linear convert <world> --to linear --execute
```

Pumpkin files need `--from pumpkin` as well.

## What happens to your files

| What you have | What 2.0.0 does |
| --- | --- |
| `.mca` in a world set to `ANVIL` | Leaves the format as it is |
| `.mca` in a world set to `LINEAR` | Converts it at the start, as before |
| `.linear` with V1 or V2 | Reads it. It becomes V3 when a chunk changes |
| `.linear` with V3 | Reads and writes it |
| `.linear` of the Pumpkin server | Reads it. When a chunk changes, copies the file to `linear-legacy` and writes V3 |
| `.b_linear`, with or without `.b_linear.swp` | Reads it. When a chunk changes, writes a `.linear` file, compares it, and deletes the old files. Damaged old files stay |
| `.b_linear.swp` alone, left by a crash | Makes a `.linear` file when the server first uses the folder, unless an `.mca` file has the same region |

An old Linear file in a world set to `ANVIL` stays Linear, and becomes V3 too. In a world set to `LINEAR`, `.b_linear` files are converted at the start if their folder still has an `.mca` file.

## What changes in settings and commands

- `format: B_LINEAR` still loads, logs a warning and means `LINEAR`.
- `implementation`, `grid-size`, `compression-workers` and `long-distance-matching` do nothing. Keep them if you may go back.
- `/linear convert` has only the targets `mca` and `linear`. `--to v1`, `v2`, `v3`, `blinear` and `pumpkin`, `--to-blinear` and `--grid` are refused.
- Without `--level`, a conversion uses the level of the world. It used to be 6.
- The stats panel is new and shorter. Change scripts that read it.
- The thread `linearmc-flush-heartbeat` is now `linear-pulse`.

For plugin authors: the names of the flush events and of `LinearStats` are the same. `getTotals()` of the events now returns `LinearStats.FolderSnapshot`, so a plugin that calls it has to be compiled again. The numbers of reads and writes and the averages in `LinearStats` are always 0.

## Which older versions can read the new files

| Version | Reads V3 files | How this is known |
| --- | --- | --- |
| v1.4.0-release.1, v1.4.0-release.2 | Yes | The storage code of this version read 200 regions written by the new core, with equal chunks and times |
| v1.1.0 to v1.3.0-release.2 | Yes | The code has a V3 reader for the same layout. Not tested with files of 2.0.0 |
| v1.0.0, and the old tags v1.2.0 and v1.3.0 without `-release` | **No** | It refuses the file with `Unsupported linear version 4` |

**Never start a version of the last row on a world that 2.0.0 has changed.**

The jar must also be for the Minecraft version of the world. The Folia fork is on 26.3 since v1.3.0-release.1, and one Horizon jar covers 26.1 to 26.3 since v1.1.2.

One rare case: an older version cannot open a V3 file with grid 1 whose chunks were all deleted. Only files that already had grid 1 can become one.

## How to go back

Stop the server with `stop` first.

### To v1.4.0-release.2

1. Put the old jar and your old config files back.
2. Start the server. It reads V3 files without a conversion.

With its default settings, that version writes a region as V1 again when the region changes.

### To B_LINEAR files

Go back to v1.4.0-release.2, do the [check for double files](#before-you-convert-with-an-older-version), and convert:

```text
/linear convert <world> --to-blinear --execute
```

Regions that became `.linear` stay that way until you do this, because an existing file wins over the setting.

### To Pumpkin files

The copies in `linear-legacy` are from before the first change. If you restore one, you lose every later change in that region. To keep the changes, go back to v1.4.0-release.2, do the [check for double files](#before-you-convert-with-an-older-version), and convert:

```text
/linear convert <world> --from linear --to pumpkin --execute
```

### To a server without LinearMC

Do this while 2.0.0 still runs: [Going back to the stock server](../release/OPERATOR-NOTES.md#going-back-to-the-stock-server).

### From the backup

This always works. You lose what happened since the backup.

### Before you convert with an older version

Up to v1.4.0-release.2, a conversion can **delete a readable file** when another file of the same region has a different number of chunks. Make sure that no region has two files. Run this in each `region`, `entities` and `poi` folder. It must print nothing:

```bash
ls | grep -E '^r\..*\.(mca|linear|b_linear)$' | sed -E 's/\.(mca|linear|b_linear)$//' | sort | uniq -d
```

## What was tested

By automated tests of the storage code alone:

- 200 generated regions in each of the five layouts were read with equal chunks and times.
- 200 generated regions written by the new core were read by the last Java core with equal chunks and times.
- 200 random sequences of writes, deletes, saves and reopens ended with the same chunks in both.

On real servers, on both forks and with the Horizon plugin on Paper 26.1.2, Paper 26.3, Folia 26.3 and CanvasMC 26.1.2:

- New worlds written by v1.4.0 as `.mca`, V1, V2, V3 and B_LINEAR were opened, got new chunks, and opened again in v1.4.0. Every stored chunk could be read. The forks used the published v1.4.0-release.2, the plugin an unpublished build of v1.4.0 with later fixes.
- A `.mca` world was converted at the start, and converted back to `.mca`.
- A world of the Folia fork was opened by the CanvasMC fork and back, and the other way round.
- A plugin with its own Kotlin library ran beside the Horizon plugin.

Not tested:

- Worlds that were played for a long time, on a running server. The worlds of these tests were new. Speed was measured on three real regions, without a server.
- Memory on a server with many open regions.
- Long runs, network disks, and a power cut on real hardware. Crashes were only simulated, by making each step of a save fail in a test.
