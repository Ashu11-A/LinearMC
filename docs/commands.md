# Commands

The commands are the same on the forks and with the Horizon plugin. In the console, leave out the `/`.

## Permissions

Operators have all of them. Give other players the exact node.

| Node | Allows |
| --- | --- |
| `linear.command.linear` | Everything under `/linear`, but not `/linearstats` |
| `linear.command.linearstats` | `/linearstats` and `/linear stats` |
| `linear.command.convert` | `/linear convert` |
| `linear.command.queue` | `/linear queue` |

Any of the four nodes also allows `/linear help`.

## Stats

```text
/linear stats [filter]
/linearstats [filter]
```

Both show the same panel and change nothing. The filter is a part of the folder path, with upper and lower case as in the path. For the Nether use `the_nether`, and not `world_nether`: the folder is `world/dimensions/minecraft/the_nether`.

[Observability](observability.md) explains the panel.

## Convert

```text
/linear convert <world> [--to-linear | --to-mca] [options]
/linear convert <world> --from <kind> --to <mca | linear> [options]
```

**Without `--execute`, the command only lists what it would take.** The list has the number of files in each folder and up to 20 names. It is made without reading the chunks, so a real run can still leave out some of these files.

`<world>` is the name that Bukkit uses, such as `world`, `world_nether` or `world_the_end`. The tab key completes it.

| Option | Meaning |
| --- | --- |
| `--to-linear` | Converts to `.linear`. This is the default. Leaves out Pumpkin files |
| `--to-mca` | Converts every Linear file to `.mca`, Pumpkin files too |
| `--from <kind>` | Takes only one kind of file: `mca`, `v1`, `v2`, `v3`, `blinear`, `pumpkin`, `linear` (any `.linear` file) or `auto` (everything but Pumpkin). Needs `--to` |
| `--to <format>` | `mca` or `linear`. Without `--from`, it works like `--from auto` |
| `--level <1..22>` | zstd level for this job. Without it, the level of the world. The flag `-Dlinearmc.compression-level` wins over both |
| `--threads <n>` | Files converted at the same time. The default is 1, and more than 4 works as 4 |
| `--execute` | Converts |
| `--dry-run` | Only lists. This is the default |

A `.linear` file that already has the V3 layout is left as it is.

Before you convert, make a backup. Convert when few players are online: a region that is in use is left for later.

### What happens to each file

1. The new file is written in a folder beside the old one: `new_region`, `new_entities` or `new_poi`.
2. It is read back. Every chunk and its time must be the same as in the old file.
3. It is moved into place, and then the old file is deleted.

The job converts the `region`, `entities` and `poi` folders of the world, one after the other. A file that fails is tried 3 times. If it still fails, it stays as it was, and the job stops after that folder.

While a job converts a world to `.mca`, new regions of that world are `.mca` files too. That ends with the job. If the format of the world is still `LINEAR`, the next start converts everything to `.linear` again.

### Check the result

A region that the server is using is left as it is. The last line of the answer then says `NOT COMPLETE: <n> file(s) left. Convert again later.`, even after `Finished 100%`, and the log has a line for each file that was in use:

```text
Linear conversion: <file> was left for later: <reason>
```

Run the same command without `--execute` to see what is left:

```text
/linear convert world --to-mca
```

The conversion is complete when the answer says `0 candidate file(s)`. If files are left, restart the server and convert again before players join.

When no file is left, the last line is `Every old file was checked and replaced`.

### When a region has more than one file

| What the job finds | What it does |
| --- | --- |
| One file has every chunk of the others | Keeps that content and deletes the other files |
| The file at the target cannot be read, another one can | Moves the unreadable file to `linear-conflicts` and converts the other |
| The files have different chunks | Fails and changes nothing. Compare the files and move one away |
| The file that the server uses cannot be read | Fails and changes nothing |

### Messages that stop a job

| Message | Meaning |
| --- | --- |
| `conversion already running for <folder>` | Another job has this world. Wait for it |
| `quiesce gate: <n> folder(s) still dirty after flush; convert NOT started` | The server kept writing to the world. Try again when it is quiet |
| `<option> is not supported any more, ...` | `--to v1`, `v2`, `v3`, `blinear` and `pumpkin`, `--to-blinear` and `--grid` are gone. Use `--to linear` |

## Queue

A conversion runs in the background. The first 8 characters of its id are enough, and at least 4 are needed. A restart forgets all jobs.

| Command | What it does |
| --- | --- |
| `/linear queue list` | Lists the jobs |
| `/linear queue status <id>` | Shows one job |
| `/linear queue pause <id>` | Holds a running job. Files that already began are finished |
| `/linear queue resume <id>` | Continues a paused job |
| `/linear queue cancel <id>` | Ends a job. Files that are converted stay converted |
| `/linear queue clear` | Forgets the jobs that ended |

Jobs of different worlds run at the same time. On a slow disk, start one after the other.

## Help

`/linear help` shows a summary in game.

## Save commands

LinearMC changes three commands of the server. Their permissions stay the same. On Folia, which has no `save-all`, LinearMC adds it.

### save-all flush

`save-all flush` returns when every region file and player file is on disk. The chunks are saved first and the players after them, also when `coupled-save` is off. Then it replaces the marker `<level>/linear-checkpoint/save-all.done`, where `<level>` is the main world folder:

```json
{"id":7,"startMs":1767225600000,"endMs":1767225601200,"regions":12,"failed":0}
```

- `id` grows by one with each `save-all`, also after a restart.
- `failed` counts what could not be saved. **Trust the save only when `failed` is 0 and the `id` is new.** Above 0, the command also reports a failure.

The save fails when the disk takes too long. On Paper the limit is 20 seconds, and the server does not tick while it waits. On Folia and CanvasMC it is 60 seconds, and the server goes on.
<!-- TODO(E5, save-barrier-smoke.sh on every host): confirm on real servers. -->

`save-all` without `flush` returns earlier and writes no marker.

The [operator manual](../release/OPERATOR-NOTES.md#backups-of-a-running-server) shows how to use the marker in a backup script.

### save-off and save-on

`save-off` also pauses the periodic save of players. It ends by itself after [`save-off-max-duration`](configuration.md#settings), 120 seconds by default, because a backup program that dies would leave saving off for ever. The console and the operators see:

```text
Saving was off for 120 s, longer than linear.save-off-max-duration (120 s): saving re-enabled automatically. Run save-off again if you still need it.
```

`save-on` turns saving on again.
