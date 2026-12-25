# Observability

How to see whether the storage works: the stats panel for the numbers, the log for the problems.

## The stats panel

Run `/linear stats` or `/linearstats`. There is one line for each storage folder, sorted by world, and a line with the totals:

```text
Linear stats (3 folders)
overworl L6 ent d0/512 f0 p99 5.0ms 71% 12.0s W4.2s hit 13/50
overworl L6 poi d0/512 f0 p99 1.0ms 64% 12.0s W4.2s hit 40/50
overworl L6 reg d3/512 f0 p99 25.0ms 78% 4.2s W4.2s hit 950/1000
TOTALS files=41 fail=0 76% 3 folders cache-hits=1003 cache-misses=97
```

| Field | Meaning |
| --- | --- |
| `overworl` | Folder name of the world, cut to 8 characters |
| `L6` | Compression level |
| `reg`, `ent`, `poi` | The `region`, `entities` or `poi` folder |
| `d3/512` | Regions with changes that are not on disk yet. Above 512, the oldest ones are saved early |
| `f0` | Saves that failed since the start. A failed save is tried again |
| `p99` | 99 of 100 recent saves took at most this long. It is rounded up to a step, such as 1, 5, 10, 25, 50 or 100 ms |
| `78%` | How much smaller the written data is than the chunks in it. `na` means that nothing was saved |
| `4.2s` | Time since the last save of this folder. `never` means none since the start |
| `W4.2s` | Time since the last save of any folder of this world |
| `hit 950/1000` | Lookups that found the region open, out of all lookups |

These appear only when they are above 0:

| Folder line | Totals line | Meaning |
| --- | --- | --- |
| `q1` | `quarantined=1` | Empty files that were renamed to `<name>.corrupt-<time>` |
| `c1` | `conflicts=1` | Files that could not be read and were put in `linear-conflicts` |
| `o1` | `oversized=1` | Chunks that were refused because they are over 500 MiB |
| | `coupled-withheld=1` | Coupled saves whose player files wait because the chunks cannot be written |

<!-- TODO(E5, server-smoke.sh on the Canvas fork): confirm the hit counter on a running CanvasMC fork. -->

The numbers count from the start of the server. A world on `ANVIL` has lines too, with `na` and `never`, because only Linear files are measured. Before the server has looked for any region, the panel says `linearstats: no Linear folders tracked (no linear I/O yet).`

### What is healthy

| Value | Green | Yellow | Red |
| --- | --- | --- | --- |
| `d` | up to 50 | 51 to 256 | over 256 |
| `f` | 0 | 1 | 2 or more |
| `p99` | under 100 ms | 100 to 500 ms | over 500 ms |

- **`f` grows:** look for `Failed to flush linear region file` in the log. Check the disk space and the permissions of the folder.
- **`d` stays high:** saves are slower than changes. Check the disk, and lower the compression level if it is above 6.
- The percentage is green from 25 to 70, red at 0 and yellow for other values. It is not an alarm.

## Healthy log lines

```text
Coupled save order on: players are saved after their region's chunks are durable, every 20 s per region, or per server on a host without regions (periodic player autosave off)
[Linear] Startup conversion done: <folder> (converted=8, validated=8, deleted=8, failed=0).
save-all 1: 1 region(s), 0 failed, 40 ms, marker written
LinearMC: final stop drain complete
```

The last one means that a stop saved everything. With the Horizon plugin, two lines show that it loaded:

```text
LinearMC: host=PAPER (generic Paper/Folia/Canvas 26.1-26.3 adapter)
LinearMC: format=LINEAR level=6
```

These are harmless:

- `Jobs were lost on restart. Start them again (0).` appears at every start.
- `<folder> has <n> regions in an old layout. Each one is rewritten as V3 the first time it changes.` is normal after an [upgrade](upgrade-kotlin.md).

The lines that start with `[region-format]` are in [Configuration](configuration.md#log-lines-about-settings).

## Log lines

What each problem means and what to do.

### Saving

| Log line | What to do |
| --- | --- |
| `Failed to flush linear region file for folder <folder>, will retry on next save` | The changes are still in memory. Check disk space, inodes and permissions. If it repeats, solve it before you stop the server |
| `Cannot save <region>, which left the cache. It stays in memory to try again.` | The same |
| `Some regions of <folder> are not saved yet. They stay in memory, and saving them will be tried again.` | The same |
| `LinearMC: final stop drain failed` | The stop could not save everything. The lines before it say what. Do not start the server before you copied the world |
| `Cannot sync folder <folder> (<reason>). Logged once.` | The file system does not support this. A power cut can undo the last renames |
| `Coupled save: <n> player file(s) withheld (<reason>); attempt <n>, ...` | Chunks cannot be written, so player files wait. It is an error after 60 seconds. Solve the problem of the disk or the region. Then wait for the next attempt, or run `stop` |
| `save-all <n>: chunk writes did not land (<reason>); the marker reports failed` | Do not use this save for a backup. Run `save-all flush` again |

### Files that cannot be read

| Log line | What to do |
| --- | --- |
| `<file> cannot be read (<reason>). Its bytes were copied to <copy>` | The file is damaged. Restore it from a backup, or keep the copy for a repair |
| `<file> is empty (0 bytes) and was renamed to <name>. Its chunks will generate again unless you restore a backup.` | Stop the server and restore the file before players visit the region |
| `Linear region file <file> is a broken symbolic link, crashing to prevent data loss` | The server stops on purpose. Mount the disk or repair the link |
| `Attempting to read chunk data at <position> but got chunk data for <other> instead!`, then `Can't recalculate regionfile header for regionfile <file>` | A chunk is stored at the wrong place. Restore the file from a backup |
| `Chunk at (<x>,<z>) in regionfile '<file>' exceeds max size of <n>MiB, it has been deleted from disk.` | The chunk was too big. If it repeats, look for the plugin or the world generator that fills it |
| `<old> or its .swp is damaged. Both stay beside <new>, which replaces them. Damaged chunks cannot be read until you delete the old files.` | Restore the damaged chunks from a backup. Or delete the old files, and those chunks generate again |
| `<old> differs from <new>, which is the file in use. Delete the old file when you do not need it.` | A `.b_linear` and a `.linear` file have the same region. Compare them and move the old one away |
| `Quarantined orphan player data temp file <file> to <folder>` | A crash interrupted the save of a player. If the line also says that the `.dat` is missing, this file can have the newest save of that player |
| `Player data for <player> (<id>) was read from <id>.dat_old: ...` | The `.dat` was missing or damaged. The player has the save before the last one |

### Conversion

| Log line | What to do |
| --- | --- |
| `[Linear] Startup conversion PROTECTION HALT: ...` | An `.mca` file could not be converted, so the server stopped. The lines after it name the file. Restore it from a backup, or set the world to `ANVIL` |
| `[Linear] Startup conversion: could not read world config for <folder>, skipping (treating as ANVIL).` | Repair the config file of that world and restart |
| `[Linear] Startup conversion: unexpected error converting <folder>; skipping folder.` | The `.mca` files are still used. The error follows the line |
| `LINEAR CONVERSION PROTECTION MODE` | A report about files that were not converted. Their old files are still there |
| `Linear conversion: <file> was left for later: <reason>` | Restart and [convert again](commands.md#check-the-result) |

## Troubleshooting

- **`/linear stats world_nether` shows nothing.** The filter is a part of the folder path. Use `the_nether`.
- **There are no `.linear` files.** Look for a `[region-format]` line that says `Falling back` or `effective ANVIL`. With the Horizon plugin, the line `LinearMC: format=` has the format of the server.
- **The numbers do not change.** A region is saved when its change is older than `flush-frequency`. Run `save-all flush` to save now.
- **Chunks were generated again.** Search the log for the name of the region file and for the lines above. Look in `linear-conflicts` beside the storage folder.
- **`You do not have permission to use linearstats.`** Give the player the node in [Commands](commands.md#permissions).

## For plugins

`LinearStats.snapshots()` in the package `io.papermc.paper.linear` has the same numbers for each folder. `LinearRegionFlushCompletedEvent` is called after each batch of saves, on its own thread, so a listener must not touch a world.
