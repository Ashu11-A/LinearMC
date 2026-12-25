# Observability

Two commands show the same save counters.

- `/linearstats [filter]` shows every tracked folder, or only the paths that contain "filter". It takes no other arguments.
- `/linear stats [world]` shows the same panel, or only the folders whose path contains "world". Leave out the filter to see everything.

Both commands are read-only: they read the counters at the moment you run them, never trigger a save and never change data. `commands.md` covers `/linear convert`, `/linear queue` and `/linear help`.

## Empty and denied output

- Until this boot has done any Linear I/O, both commands print "linearstats: no Linear folders tracked (no linear I/O yet)."
- On a server that only uses Anvil, that line is the expected, healthy result.
- Rows appear only after real Linear I/O.
- A sender without permission gets "You do not have permission to use linearstats." and no rows.

Permissions (operators have them by default):

- `/linearstats` needs `linear.command.linearstats`; no other node grants it.
- `/linear stats` accepts `linear.command.linearstats` or `linear.command.linear`.
- The convert and queue commands need `linear.command.convert` or `linear.command.queue` respectively (or `linear.command.linear`); see `commands.md`.

## Field glossary

The output has one line per storage folder, sorted by world, and a TOTALS line at the end. A folder line looks like this:

```text
world L6 reg d3/512 f0 p99 25.0ms 78% 4.2s W4.2s hit 950/1000
```

| Field | Meaning |
| --- | --- |
| `world` | Folder name of the dimension, cut to 8 characters |
| `L6` | zstd compression level in effect for that folder |
| `reg`, `poi`, `ent` | The storage folder: `region`, `poi` or `entities` |
| `dN/512` | Region files with changes that are not on disk yet. Above 512, the oldest is saved early |
| `fN` | Saves that failed. A failed region stays in memory and is tried again |
| `p99` | 99 percent of the recent saves took at most this long. It is an upper bound, in steps such as 1, 5, 10, 25, 50 and 100 ms |
| `N%` | How much smaller the written data is than the chunks in it, since the start; `na` means nothing was saved yet. It counts only the parts of files that were compressed again |
| time | Time since the last save of that folder; `never` means none since the start |
| `W` + time | Time since the last save of any folder of that dimension |
| `hit N/M` | Region lookups that found the file open already, out of all lookups |
| `qN` | Empty (0-byte) files that were renamed to `.corrupt-<ms>`. Shown only above 0 |
| `cN` | Files that could not be read and were copied or moved to `linear-conflicts/`. Shown only above 0 |
| `oN` | Chunks refused because they are over 500 MiB. Shown only above 0 |

<!-- TODO(E5, server-smoke.sh on the Canvas fork): the Horizon hooks and the Folia patch count hits and misses; the storage overlay of Canvas is not written yet. -->

The TOTALS line sums `files` (region files written), `fail`, the space saved, the number of folders, `cache-hits` and `cache-misses`. It also shows `oversized`, `quarantined`, `conflicts` and `coupled-withheld` when they are above 0.

## Health thresholds

The panel colours each metric using these fixed limits: green, yellow and red.

| Metric | OK | Warn | Critical |
| --- | --- | --- | --- |
| dirty | 50 or fewer waiting | 51 to 256 waiting | More than 256 waiting |
| fail | 0 | 1 | 2 or more |
| p99 flush latency | Below 100 ms | 100 ms to 500 ms | Above 500 ms |

A dirty count close to the 512 maximum means flushes are falling behind writes. If the fail count is above zero, check disk space and permissions. The percentage is green from 25 to 70, red at 0 and yellow at any other value; it is a hint, not an alarm.

## Boot lines that show the effective format and level

When a startup property overrides the file config, the server logs which value won. The scope in brackets says whether that value applies to one world or the whole server. An invalid property is ignored, and the end of the line shows the value in effect.

- "[region-format] sysprop linearmc.format=LINEAR overrides file ANVIL -> effective LINEAR (server)"
- "[region-format] sysprop linearmc.compression-level=9 overrides file 6 -> effective 9 (world)"
- "[region-format] sysprop linearmc.format=BOGUS overrides file LINEAR -> effective LINEAR (server)"

Lines of the same kind report bad file values and their fallbacks:

- "[region-format] Unknown region format, expected ANVIL, LINEAR or B_LINEAR. Falling back to ANVIL."
- "[region-format] linear.compression-level must be 1-22, got 99. Falling back to 6."

A boot with no "[region-format]" line at all is healthy: the file values were valid and no startup override was set. Two lines about old settings are harmless too; `configuration.md` quotes them.

## Warning and action lines

| Log line | Meaning | What to do |
| --- | --- | --- |
| "[region-format] Unknown region format, expected ANVIL, LINEAR or B_LINEAR. Falling back to ANVIL." | The "format:" value was misspelled or had the wrong case; that world runs on Anvil | Fix the spelling and case, then restart |
| "[region-format] linear.compression-level must be 1-22, got 99. Falling back to 6." | Level out of range; the server runs at level 6 | Set a level from 1 to 22, then restart |
| "Failed to flush linear region file for folder `<dir>`, will retry on next save" | A flush failed; the changes stay in memory and are tried again in the background | Check disk space, inodes, and directory permissions; if it repeats every save, stop and roll back |
| "`<file>` cannot be read (`<reason>`). Its bytes were copied to `<copy>`" | A region file is damaged. The original stays in place | Restore that region from a backup, or keep the copy for repair |
| "`<file>` is empty (0 bytes) and was renamed to `<name>`. Its chunks will generate again unless you restore a backup." | A region file had no data, usually after a crash | Restore that region from a backup before players visit it |
| "Cannot save `<region>`, which left the cache. It stays in memory to try again." | A region could not be saved when the server dropped it from its cache | Fix the disk before you stop the server; its changes are only in memory |
| "`<folder>` has `<n>` regions in an old layout. Each one is rewritten as V3 the first time it changes." | Normal after an upgrade | Nothing; see `upgrade-kotlin.md` |
| "`<old>` or its .swp is damaged. Both stay beside `<new>`, which replaces them. Damaged chunks cannot be read until you delete the old files." | A damaged B_LINEAR region became a `.linear` file | Restore the damaged chunks from a backup, or delete the old files to let those chunks generate again |
| "`<old>` differs from `<new>`, which is the file in use. Delete the old file when you do not need it." | A `.b_linear` file is beside a `.linear` file with other chunks | Compare the two, then move the old one away |
| "Linear region file `<path>` is a broken symbolic link, crashing to prevent data loss" | A Linear path is a dangling symlink; the server halted rather than treat the region as missing | Restore or repoint the symlink, then boot |
| "Attempting to read chunk data at `<pos>` but got chunk data for `<other>` instead! Attempting regionfile recalculation for regionfile `<file>`", then "Can't recalculate regionfile header for regionfile `<file>`" | Lines of the server itself: the chunk stored at that place belongs to another place. A Linear file has no header to rebuild | Note the coordinates and restore that region file from a backup |

## Troubleshooting

- **An Anvil-only server shows no rows.** That is healthy. "linearstats: no Linear folders tracked (no linear I/O yet)." means no Linear folder has been touched. Switch a world to Linear and run a save cycle to see rows.
- **Linear files exist but there are still no rows.** Counters only fill on actual I/O; files sitting on disk do not count. Change a chunk of that world, run `save-all flush`, then run the command again.
- **Rows never update.** Flushes are age-gated, so a changed file waits for `flush-frequency`. Check the time since the last save before assuming something is stuck.
- **Permission denied.** The sender gets "You do not have permission to use linearstats." Grant "linear.command.linearstats" for `/linearstats`, "linear.command.linear" for the `/linear` family, or operator status.
- **The fail counter keeps climbing.** Check disk space, inodes and write permission on that world folder. If every save fails, stop the server and roll back instead of letting the dirty queue grow.
- **A chunk was regenerated.** Search the log for its region file. A line of the table above says why the file could not be read and where its bytes were copied. Restore that region file from a backup if the chunk matters.
