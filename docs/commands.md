# Commands

This page lists every command Linear adds, what it does and who may run it.
`observability.md` explains each field of the two stats commands.

## Permissions

Operators have all of these by default. Everyone else needs the exact node.
`linear.command.linear` is the fallback for the whole family and also grants
convert, queue and stats. The core applies one rule on every leg: `/linear` itself needs any one of the
four nodes, so someone who holds only `linear.command.convert` or
`linear.command.queue` can still reach that subcommand.

| Node | Grants |
| --- | --- |
| `linear.command.linearstats` | `/linearstats` and `/linear stats`; nothing else grants `/linearstats` |
| `linear.command.linear` | The whole `/linear` family plus `/linear stats` |
| `linear.command.convert` | `/linear convert` |
| `linear.command.queue` | `/linear queue ...` |

## Vanilla save commands

LinearMC changes three vanilla commands on the Folia and CanvasMC forks and
on Horizon on every host (Paper, Folia, CanvasMC); the grammar and the
permission (operator level 4) stay vanilla.

- `save-all flush` is a durability barrier: success is reported only after
  every region was saved, the chunk writes it queued have landed, and every
  Linear file is renamed and directory synced, and it writes
  `<world>/linear-checkpoint/save-all.done`
  (`{"id","startMs","endMs","regions","failed"}`; the id is an
  auto-increment). `failed` above 0 makes the command report failure. Plain
  `save-all` behaves as before and writes no marker. The Folia fork
  registers `save-all` again (Folia upstream left it out).

  | Leg / host | Barrier | Marker | Players after their chunks |
  | --- | --- | --- | --- |
  | Folia fork, CanvasMC fork | yes | yes | yes |
  | Horizon on Paper | yes (tick frozen while it waits, at most 20 s) | yes | yes |
  | Horizon on CanvasMC | yes (region-scheduled, as the CanvasMC fork) | yes | yes |
  | Horizon on Folia | yes (Horizon registers `save-all`, as the Folia fork) | yes | yes |

  A backup script can check the marker on every leg and host; see
  `configuration.md`.
- `save-off` also pauses the periodic player autosave, and expires after
  `linear.save-off-max-duration` seconds (default 120, 0 never) with a WARN
  and an operator broadcast.
- `save-on` behaves as before and cancels the pending expiry.

## Stats

- `/linearstats [filter]` shows every tracked folder, or only paths that contain the filter word.
- `/linear stats [world]` shows the same panel, optionally for one world.

Both are read-only. `observability.md` covers every field and the health thresholds.

## Convert

`/linear convert <world> [--to-linear|--to-mca] [--level 1..22] [--threads N] [--execute|--dry-run]`

`/linear convert <world> --from mca|v1|v2|v3|blinear|pumpkin|linear|auto --to mca|linear [--level 1..22] [--threads N] [--execute|--dry-run]`

This starts a conversion job for one world. **Dry-run is the default**: without `--execute` the job only lists what it would take, up to 20 file names and a count per folder. Pass `--execute` to convert for real.

| Option | Meaning |
| --- | --- |
| `--to-linear` (default) | Everything except Pumpkin files becomes `.linear` V3 |
| `--to-mca` | Every kind of Linear file, Pumpkin included, becomes `.mca` |
| `--from` | Takes only that kind. `linear` is any `.linear` layout, Pumpkin included; `auto` is everything except Pumpkin. Needs `--to` |
| `--to mca`, `--to linear` | The target. `linear` always means V3 |
| `--level` | zstd level for this job. Without it, the level of the world (see `configuration.md`) |
| `--threads` | Files converted at the same time: 1 by default, at most 4. A higher number is accepted and works as 4 |

`--to v1`, `--to v2`, `--to v3`, `--to blinear`, `--to pumpkin`, `--to-blinear` and `--grid` are refused, because nothing writes those layouts any more. The answer names `--to linear` instead.

A `.linear` file that is already V3 is left as it is, also when it has another grid. Startup conversion never rewrites Pumpkin files. Before a Pumpkin file is replaced, it is copied to `linear-legacy/` beside the storage folder.

Converting rewrites live world data, so treat it like a rollout. Take a quiesced backup with the verification marker first (see the operator manual), convert one world at a time, then run a save cycle and restart to confirm.

What happens to each region:

1. The new file is written in a separate folder (`new_region`, `new_entities` or `new_poi`, beside the storage folder), then read back. Every chunk and its time must be equal to the source.
2. The new file is renamed into place and synced to disk. Only then is the source deleted.
3. A region that the server is using is left for later and reported as SKIPPED. `limitations.md` says how to finish those.
4. A region that fails is tried 3 times. The job stops after the folder with the failure, and the source of every failed file is still there.

When a region already has more than one file, the converter compares them chunk by chunk:

| What it finds | What it does |
| --- | --- |
| One file has every chunk of the others | Keeps that content in the target and deletes the redundant files |
| The target cannot be read, the source can | Moves the target to `linear-conflicts/` and converts |
| The files hold different chunks | FAILED; no file is touched. Compare them and move one away |
| The file the server would use cannot be read | FAILED; no file is touched |

The job first saves the unsaved changes of the world's folders. If a folder still has unsaved changes after that, nothing is converted and the answer has `quiesce gate: <n> folder(s) still dirty after flush; convert NOT started`. Other worlds do not matter.

Only one conversion can run per storage folder at a time. A second `--execute` on a folder that is already converting is rejected with `conversion already running for <folder>` and blocks nothing. Jobs for different worlds run at the same time, each on its own thread, so start them one by one if the disk is slow.

The dry-run list is made from file names and layouts, without reading the chunks. It can therefore include a region that the real run skips or reports as FAILED.

Every leg converts all three storage folders of the world (`region/`, `entities/`, `poi/`), so a full revert to `.mca` leaves nothing behind. Converting `entities/` and `poi/` while the server runs touches files the server reopens often, so prefer a quiet server (or convert right after a restart), and follow the backup rule above.
<!-- TODO(E3, E4, E5): the leg gives the core the list of worlds and folders; confirm on each leg. -->

## Queue

Conversion jobs run in the background and are forgotten at a restart. You manage them by job id; the first 8 characters are enough to name one, and fewer than 4 are refused.

- `/linear queue list` lists all known jobs.
- `/linear queue status <jobId>` shows the details of one job.
- `/linear queue pause <jobId>` and `/linear queue resume <jobId>` hold a running job and start it again. Files that already began are finished first.
- `/linear queue cancel <jobId>` stops a job after the files that already began. Converted files stay converted; run the command again to continue.
- `/linear queue clear` forgets finished jobs.

## Help

`/linear help` prints a short plain-language summary of these commands in game.
