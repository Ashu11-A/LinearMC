# Limitations

Read this page before you use LinearMC on a server that matters.

## What a crash can lose

A clean `stop` loses nothing, because it waits until everything is on disk. After a crash, a kill or a power cut, changes that were still in memory are gone.

A change waits twice:

1. **Until the server saves the chunk.** In a region with players this happens every [`coupled-save.interval`](configuration.md#settings), 20 seconds by default. In other regions it happens at the autosave of the server or when the chunk unloads. The default of `ticks-per.autosave` in `bukkit.yml` is 6000 ticks, which is 5 minutes at 20 ticks per second.
2. **Until LinearMC writes the region file.** A coupled save does it at once. Otherwise it happens when the first change is `flush-frequency` seconds old, 10 by default. That is checked every second.

A region file is always replaced as a whole, so a crash leaves the old file or the new one. If the file system refuses to sync a folder, the log says so once, and a power cut can undo the last renames.

### Players and chunks

With `coupled-save` on, which is the default, a player file is never written before the chunks around the player are on disk:

| Just before the crash | After the crash |
| --- | --- |
| A player put an item in a chest | The item is not lost. It can exist twice |
| A player took an item from a chest, mined or picked it up | The item **can be lost**, because a chunk can reach the disk before the player file |
| An item moved to another region | It can be in both regions or in neither |

The order does not cover:

- a player file that a plugin saves from another thread or with `Server#savePlayers`, and every player save during `save-off`. These are written at once;
- a region that splits while its player walks away from the part with the change;
- `World.save()` and the management protocol on CanvasMC with the Horizon plugin. They use the save of CanvasMC, which does not wait for the chunks;
- `.mca` files in two cases: a power cut can damage a chunk that is being written, as on every server, and the rename of a `.mcc` file is not synced.

When a chunk cannot be written, **all** waiting player files wait with it, without a limit. A crash then takes those players back to their last written file. [Observability](observability.md#log-lines) has the log line to watch for. A `stop` tries for 10 seconds and then writes the player files anyway, with an error in the log.

If LinearMC cannot read the chunk writes of a server version, coupled save stays off and the log says `Coupled save stays OFF`.

This was tested with three scripted players on both forks, and with the Horizon plugin on Paper 26.3, Folia 26.3 and CanvasMC 26.1.2. They moved items into chests, placed blocks, left, came back and were connected during `stop`. No item was lost or doubled. Not tested: a person playing, dropped items, death, portals, and a crash. A player who was just moved to land that is still being generated can be saved before that land is.

### save-all

- On Folia and CanvasMC, `save-all flush` saves each region on its own, not the whole server at one moment. An item that crosses from one region to another during the save can be in both or in neither.
- On Folia it saves chunks and players. The level data keeps the schedule of Folia, which is the stop. CanvasMC saves that data first.
- On Folia and CanvasMC it uses classes of the server that can change with a new version. If they are missing, `save-all` fails with an error and saves nothing.
- During `save-off`, the periodic player save pauses on Paper when any world has saving off. On Folia and CanvasMC only the world of the region counts.
- `save-off` ends after `save-off-max-duration`, also when a backup is still copying. Set it above your longest backup.

## Conversion

- **At the start**, each storage folder of a `LINEAR` world that has an `.mca` region is converted. The `.b_linear` files of that folder are converted too. Older `.linear` files are not: each one is rewritten when one of its chunks changes.
- If a file fails 3 times, the server stops before the worlds load. If a folder cannot be processed at all, the log has a warning and the server starts with the `.mca` files.
- **While the server runs**, a region is left for later when it has unsaved changes, when it changes during the conversion, or when it is an `.mca` file that the server opened since the start. [Commands](commands.md#check-the-result) shows how to find these files.
- **Empty files** (0 bytes): a `.linear` or `.b_linear` file is renamed to `<name>.corrupt-<time>`. An `.mca` file becomes a `.linear` file without chunks. In both cases the chunks generate again, so restore such a file from a backup before you convert.
- **Chunks that the server cannot read** from an `.mca` file are not converted. The whole `.mca` is copied to `linear-conflicts` first, and the log has the number of chunks.
- **Chunks in `.mcc` files** go into the `.linear` file. The `.mcc` files stay in the folder. A conversion to `.mca` creates them again when a chunk needs one.
- Have free disk space of about two and a half times the size of the worlds before you convert or go back. The backup, the old files and the new files have to fit.

## Files

- A chunk over 500 MiB is not saved. The server logs it and deletes the chunk.
- A Linear region file cannot be larger than 1 GiB. Saving a larger one fails.
- **A damaged region file** stays where it is, and a copy goes to `linear-conflicts/<folder>/` beside the storage folder. If one group of 16 chunks cannot be unpacked, reading those chunks fails. The next save of that group writes only its new chunks, so the others are then only in the copy.
- **Nothing cleans** `linear-conflicts`, `linear-legacy` and the `.corrupt-<time>` files. Delete them yourself when you do not need them.
- A chunk that is stored at the wrong place cannot be repaired. The log names the file and both positions. Restore the file from a backup.
- **Do not replace region files while the server runs.** What it has in memory wins over your file.
- A region that cannot be saved stays in memory and is tried again. Until that works, a crash loses its changes.
- The [check for broken symlinks](configuration.md#broken-symlinks) was only tested with prepared files, never on a real server.
- Tools that read only `.mca` do not see the chunks in Linear files.

### Regions still in B_LINEAR

These points apply until a `.b_linear` region becomes a `.linear` file.

- A `.b_linear` file and its `.b_linear.swp` belong together. Never move, copy or delete one without the other.
- After a crash, the newer copy of each chunk is used. If the clock of the computer went back between the two writes, that can be the older one.
- A chunk that was deleted just before a crash can come back.
- A damaged chunk in the `.swp` is replaced by the copy in the `.b_linear`. Without that copy, reading the chunk fails. In both cases the old files stay beside the new `.linear` file, and `/linear convert` fails for that region.
- A `.swp` whose header cannot be read is ignored with a warning. It is not deleted, but its chunks are not used.
- A `.swp` without its `.b_linear` becomes a `.linear` file when the server first uses the folder. If an `.mca` file has the same region, that one is used, with a warning.

## Where you can run it

- Only a local disk was tested. Network file systems and shared disks were not.
- Never run two servers on the same world folder.
- `--forceUpgrade` and `--recreateRegionFiles` work only on the forks. Paper 26.x turns them off on every server that runs the Horizon plugin.
- A new Minecraft version needs a new release of the forks.

## What was not measured

[Performance](performance.md#what-was-not-measured) lists it. The most important point: speed was measured on the storage code alone, without a server and without players.
