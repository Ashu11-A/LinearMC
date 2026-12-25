# LinearMC operator manual

This manual is for whoever is on call during a rollout. Keep a verified backup before you change any world. Every world runs on Linear unless you pin it back to Anvil. At startup, the `.mca` files of a Linear world are converted to `.linear`; the server stops if one cannot be converted. If you are updating from an older LinearMC, read `docs/upgrade-kotlin.md` first.

## Installing

Install on a clean machine before any rollout. You need Java 25; check it with `java -version`.

Keep about 2.5 times the world size free on disk. A full rollback needs about twice the size of the live worlds as working room, so if disk is short, stop here.

Stage the server directory, copy in the paperclip jar, and check its sha256 against the published value. Don't continue until the check prints OK.

Boot once without your worlds to generate the stock configs, accept the EULA, and stop the server. With your worlds in place, this boot would already convert them. Don't configure anything before this first boot.

Apply the shipped `region-format.yml` on top of the generated configs: what is under `world-defaults` goes into `paper-world-defaults.yml` and what is under `global` into `paper-global.yml`. Paste what is under `per-world-example` only into the `paper-world.yml` of worlds that should stay on Anvil. On CanvasMC and Horizon the files are others; `docs/configuration.md` lists them. Check that each edited file still parses as YAML.

Boot again. A healthy boot logs no `[region-format]` line that says `Falling back`; if you see one, fix the config before rolling out. Two other lines are harmless: one names settings that do nothing now, the other says that a `-Dlinearmc.*` flag overrides a file. The shipped defaults are the Linear format, compression level 6, the broken-symlink guard on, and a 10-second flush interval.

## Rolling out world by world

Convert one world at a time, lowest risk first. Pin all the others to Anvil before the first boot with your worlds, because a Linear world is converted at that boot. Never start with the spawn world, and never switch every world at once. Running worlds in different formats on one server is fully supported.

Stop the server first, then copy the whole server folder to a backup location. The world folder alone is not enough when player files are elsewhere, and players have to match the chunks around them. In the steps below, `/backup/<world>/` is that copy of the world.

Record the snapshot with `date -u +%FT%TZ > /backup/<world>/BACKUP_VERIFIED`. Never start a revert unless the backup has this marker file and a region folder tree.

Check health before switching. There must be no zero-byte `r.*.mca` files, and `find <world>/region <world>/poi <world>/entities -xtype l` must print nothing. Fix any broken symlink from backup before you go on, because the guard stops the server on purpose when it finds one.

Record a baseline with `du -sb region poi entities` and the counts of `*.mca` and `*.linear` files, so you can compare after the switch.

Switch one world, restart and watch the log. Let it run through at least one full save cycle and one more restart: Linear files update on the save schedule, and the restart proves they reopen. Then move to the next world, and leave the busiest worlds for last.

## Layouts

There is nothing to choose. New Linear files are always written as V3, and every older layout is read. An older file is rewritten the first time one of its chunks changes, so one folder can hold several layouts for a long time. `docs/upgrade-kotlin.md` has the details. Never separate a `.b_linear` file from its `.b_linear.swp`.

## Monitoring

After each save cycle and restart, check that new `r.X.Z.linear` files appear and grow. Use `ls <world>/region/*.linear | wc -l`, and `du -sb` before and after a save. Stock software never creates that extension, so growth shows that Linear writes are landing.

For a deeper check, confirm the on-disk marker; day to day, seeing `.linear` files grow with `ls` is enough. `head -c 8 <file>.linear | od -A x -t x1z` must start with `c3 ff 13 18 3c ca 9d 9a`, and the same eight bytes repeat at the end of the file. This confirms the format without relying on the logs.

Check timing with `ls -l --time-style=full-iso` across a save cycle. Linear file times should advance on the save schedule, not on every edit. That is by design: changes collect in memory first (see Crash-safety window).

Run `/linearstats` with no arguments. It needs the `linear.command.linearstats` permission, which operators have by default; without it you get a denial message and no rows. On an Anvil-only world, `linearstats: no Linear folders tracked (no linear I/O yet).` is normal.

The config warnings below mean the world booted, but not the way you intended. Fix the value in the YAML:

- `[region-format] Unknown region format, expected ANVIL, LINEAR or B_LINEAR. Falling back to ANVIL.` The format value is misspelled or in the wrong case (for example lowercase `linear`), and the world is running Anvil.
- `[region-format] B_LINEAR files are only read now. New files are LINEAR: use that name to remove this warning.` The world is running Linear.
- `[region-format] linear.compression-level must be 1-22, got <v>. Falling back to 6.` The level is out of range, and the server runs at 6.
- `[region-format] linear.flush-frequency must be >= 1, got <v>. Falling back to 10.` The interval is below 1, and the server runs at 10.

## When something looks wrong

| What you see | What it means and what to do |
| --- | --- |
| `Linear region file <path> is a broken symbolic link, crashing to prevent data loss` | The symlink guard stopped the server so it would not regenerate chunks. Restore or fix the symlink from backup. The guard is on by default; turn it off only briefly for forensics, then fix the link. |
| `Failed to flush linear region file for folder <dir>, will retry on next save` | A delayed write failed and stays queued for the next save. Check disk space, inodes and permissions on that folder. If it repeats on every save, stop and switch the world back to Anvil. |
| `Can't recalculate regionfile header for regionfile <file>` | A line of the server: the chunk stored at one place of that file belongs to another place. The line before it has both positions. Restore that region file from a backup. |
| `Chunk at (<x>,<z>) in regionfile '<name>' exceeds max size of <n>MiB, it has been deleted from disk` | An oversized chunk was deleted, as the stock server does. An occasional hit on a corrupt or oversized chunk is expected; frequent hits point to the world generator or a plugin. |
| `/linear convert` reports a region as FAILED | That region was not converted and its files are untouched. The report says why. `docs/commands.md` lists the cases with two files for one region. |
| `[Linear] Startup conversion PROTECTION HALT: ...` | An `.mca` file of a Linear world could not be converted, so the server stopped before loading the worlds. The report in the log names the file. Restore it from a backup, or set the world to `ANVIL`. |

## Opting a world out

To keep a world on Anvil, set `region-format.format: ANVIL` in that world's own `paper-world.yml` and nowhere else. The per-world Anvil override block in the shipped `region-format.yml` is the template.

Use the same safe order as a rollout: a quiesced backup with the BACKUP_VERIFIED marker, the symlink and zero-byte checks, baseline sizes, then one world at a time with one save cycle and a restart each. If more worlds need pinning, repeat for each, busiest last.

## Rolling back

Every path below needs a verified backup first: a snapshot that contains `BACKUP_VERIFIED` and a region folder tree. Also check the jar sha and the free disk space before you change anything. You restart the server yourself when you are ready.

The fast path keeps the Linear jar and switches back to Anvil: set `region-format.format: ANVIL` in the world's config (and drop `-Dlinearmc.format`, which wins over it). Restart and confirm there is no `Falling back` line. New regions are written as `r.X.Z.mca`. Existing Linear files stay Linear, for new chunks too.

The full path returns to stock. Convert the files back with `/linear convert <world> --to-mca --execute`, check that the report shows nothing as SKIPPED or FAILED, and only then swap in the stock server jar. A region in use is SKIPPED: restart and run the conversion again. The conversion deletes each Linear file after its copy was checked, so a `.linear` or `.b_linear` file that is left still holds chunks that exist nowhere else. Do not delete it.

To apply Linear to specific worlds again later, set their format back to Linear, restart, and confirm that Linear files grow as described under Monitoring.

## Crash-safety window

An edit waits twice: first for the server to save the chunk (its own autosave, or the coupled save of LinearMC), then in memory until it is older than the flush interval (10 seconds by default, checked every second). A crash loses what is still waiting. `docs/limitations.md` has the exact times.

A clean stop loses nothing. Shutdown waits for queued writes to finish instead of interrupting them. Always stop the server cleanly instead of killing it, and keep the verified backup until the next world has run through a save cycle and a restart.
