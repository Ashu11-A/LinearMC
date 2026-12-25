<div align="center">

# LinearMC

![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-302D41?style=for-the-badge&color=302D41&labelColor=f9e2af&logoColor=302D41)
![Stars](https://img.shields.io/github/stars/Ashu11-A/LinearMC?style=for-the-badge&color=302D41&labelColor=f9e2af&logoColor=302D41)
![Last Commit](https://img.shields.io/github/last-commit/Ashu11-A/LinearMC?style=for-the-badge&color=302D41&labelColor=b4befe&logoColor=302D41)
![Repo Size](https://img.shields.io/github/repo-size/Ashu11-A/LinearMC?style=for-the-badge&color=302D41&labelColor=90dceb&logoColor=302D41)

![Tests](https://img.shields.io/github/actions/workflow/status/Ashu11-A/LinearMC/test.yml?label=tests&style=for-the-badge&color=302D41&labelColor=a6e3a1&logoColor=302D41)
![Java 25](https://img.shields.io/badge/java-25-302D41?style=for-the-badge&color=302D41&labelColor=f9e2af&logoColor=302D41)
![Folia 26.3](https://img.shields.io/badge/folia-26.3-302D41?style=for-the-badge&color=302D41&labelColor=a6e3a1&logoColor=302D41)
![Canvas 26.3](https://img.shields.io/badge/canvas-26.3-302D41?style=for-the-badge&color=302D41&labelColor=89b4fa&logoColor=302D41)
![Horizon 1.0.0](https://img.shields.io/badge/horizon-1.0.0-302D41?style=for-the-badge&color=302D41&labelColor=cba6f7&logoColor=302D41)

<br>
<br>

<p align="center">
<strong>Minecraft worlds that take less disk space and play exactly the same.</strong>
<br>
<sub>
LinearMC stores each region as one compressed <code>.linear</code> file
instead of a padded file of 4 KiB sectors. On large survival worlds that saves
up to <strong>45% of disk</strong>. Java players, Bedrock players and plugins
all see the same world, and a crash no longer leaves player inventories out of
step with the chunks around them.
</sub>
</p>

</div>

---

## At a glance

* Region files become compact `.linear` files. Gameplay does not change.
* Existing `.mca` files of a Linear world are converted at startup. Older Linear files are read as they are.
* Any world can go back to the normal format, and once it has, you can swap in the stock server jar.
* `/linearstats` or `/linear stats` shows live compression figures in game.
* A player file is written only after the chunks of the player's region reach the disk, so a crash cannot delete an item the player just put in a chest.
* `save-all flush` returns only when the world is on disk, and leaves a marker file that backup scripts can check.

## v1 and v2 compared

LinearMC v2 is a rewrite in Kotlin. It compresses only the groups of 16 chunks that changed, where v1 compressed the whole region on every save.

CPU time on a real overworld region with 1,024 chunks (43 MiB unpacked):

| Operation | v1.4 | v2.0 | Less CPU |
| --- | ---: | ---: | ---: |
| Open a region and read 1 chunk | 132.7 ms | 5.3 ms | 25x |
| Save after 1 changed chunk | 584.5 ms | 11.7 ms | 50x |
| Save after 32 changed chunks close together | 561.3 ms | 50.6 ms | 11x |
| Save after 32 changed chunks spread over the region | 531.7 ms | 163.5 ms | 3.3x |
| Save after every chunk changed | 578.8 ms | 411.0 ms | 1.4x |

Size of the same chunks on disk:

| Real region | `.mca` (estimate) | v1.4 | v2.0 | v2.0 against `.mca` |
| --- | ---: | ---: | ---: | ---: |
| Overworld | 8.65 MiB | 5.71 MiB | 5.80 MiB | 33% smaller |
| Modpack dimension, mostly empty | 4.34 MiB | 0.55 MiB | 0.60 MiB | 86% smaller |
| The End, nearly empty | 4.03 MiB | 0.05 MiB | 0.08 MiB | 98% smaller |

These are medians of the storage code alone, without a server or players, and each version uses its default layout (v1.4 writes V1, v2.0 writes V3). They do not promise the same gain in TPS. A file from v1 gets the fast saves after its first save in v2. `docs/performance.md` has the method, the other regions and the cases without a gain.

## Compatibility

* **Folia 26.3**: supported. On Folia 26.1.2, use the Horizon plugin; the 26.1.x fork is archived.
* **CanvasMC 26.3**: supported.
* **Horizon plugin 1.0.0**: one jar for Paper, Folia and CanvasMC 26.1 through 26.3. It adapts to the host and needs no server rebuild. [What is Horizon?](https://github.com/CraftCanvasMC/Horizon)

All three legs ship the same features: format, commands, permissions, config keys, startup conversion, and save/stop durability. The contract lives in `parity/capabilities.yml`, and a release is refused if any leg is missing a feature.

## Quick start

You don't need to compile anything. Every server type has a ready-to-run jar on the [GitHub Releases page](https://github.com/Ashu11-A/LinearMC/releases).

1. Install **Java 25** and check it with `java -version`.
2. Download the jar for your server type (see Compatibility).
3. If you already have worlds, stop the server and back up the whole server folder. Coming from an older LinearMC, read `docs/upgrade-kotlin.md`.
4. Start the server with the Linear flag. The flag takes priority over the config files, so regions are written as Linear from the first boot and you don't have to boot, stop and edit configs first. On a brand-new server, accept the EULA, then start it again:

   ```bash
   java -Dlinearmc.format=LINEAR -jar <your-downloaded-jar> --nogui
   ```

5. After a save, new `.linear` files appear in the world folder.
6. Run `/linearstats` or `/linear stats` in game to see compression figures.

To build from source, see the single build command in `CONTRIBUTING.md`.

## Commands

| Command | What it does |
| --- | --- |
| `/linearstats [filter]` | Live compression figures for every tracked folder, optionally filtered |
| `/linear stats [world]` | Same figures, optionally limited to one world |
| `/linear convert <world> --to-linear\|--to-mca [--from <layout>] [--level 1..22] [--threads N] [--execute\|--dry-run]` | Queues a world conversion job; dry-run is the default, `--execute` really converts |
| `/linear queue list\|status\|pause\|resume\|cancel\|clear` | Manages background conversion jobs by id |
| `/linear help` | Prints an in-game summary of the above |

Operators have every permission by default. Everyone else needs the exact node; `docs/commands.md` lists them.

## Startup parameters

There are two JVM flags. Put them on the `java` command line before `-jar`. A valid flag overrides the matching config value. If a flag is misspelled, blank or missing, the config file decides. Changes take effect after a restart.

| Parameter | Values | Effect |
| --- | --- | --- |
| `-Dlinearmc.format` | `LINEAR` or `ANVIL` (any case) | Format of every world. |
| `-Dlinearmc.compression-level` | `1`–`22` | Compression of Linear files, overriding the config default of `6`. Levels `12` and above are unsafe. |

Example:

```bash
java -Xmx4G -Dlinearmc.format=LINEAR -jar <your-downloaded-jar> --nogui
```

## Settings

On the Folia fork, the `region-format` section of `paper-world-defaults.yml` holds the settings of the worlds, and each world can override them:

```yaml
region-format:
  format: LINEAR
  linear:
    compression-level: 6
```

The same section of `paper-global.yml` holds the settings of the whole server, for example:

```yaml
region-format:
  linear:
    save-off-max-duration: 120
    durable-player-data: true
    coupled-save:
      enabled: true
      interval: 20
```

`format` takes `LINEAR` for compact files or `ANVIL` for normal files. The match is exact, so a misspelled value logs a warning and that world runs on Anvil. An existing Linear file stays Linear in an Anvil world until you convert it.

`compression-level` accepts 1 to 22. Keep it at 6 unless you accept the risk, and never go to 12 or higher.

The settings of the whole server control crash safety (see the next section). `save-off-max-duration` turns saving back on, with a warning to operators, when a `save-off` has lasted that many seconds; `0` disables the limit. CanvasMC and the Horizon plugin have their own files; `docs/configuration.md` lists them with the exact paths and every other key.

## Crash safety

A vanilla server saves the world and the players on separate timers. If it dies between the two saves, a player can come back with an inventory from after a move and a chest from before it, and the item is gone. LinearMC closes that gap:

* With `coupled-save.enabled` (on by default), each region saves its chunks every `interval` seconds and keeps its players' files in memory until those chunks are on disk. Logout, `save-all` and a player leaving the region use the same order. A crash can still roll a player back a few seconds together with the world, and at worst duplicate an item moved just before it, but it does not lose one.
* `save-all flush` waits until every region file is written, renamed and synced, then writes `<world>/linear-checkpoint/save-all.done`.
* Player files (`.dat`, stats, advancements) are replaced with one atomic rename (`durable-player-data`), so a crash never leaves one half-written.
* After each region rename the folder itself is synced, so a power cut cannot undo the rename. A zero-length region file is moved aside to `.corrupt-<ms>`, and an unreadable one is copied to `<dimension>/linear-conflicts/` before anything else touches it.

The ordering holds within a region. It is not a transaction across regions, and `docs/limitations.md` lists the cases it does not cover.

## Layouts

LinearMC writes one layout, V3: a region is split into groups of 16 chunks, each compressed on its own with a checksum, so a small edit compresses little again. It reads V1, V2, V3, the files of the Pumpkin server, the older `.b_linear` files and `.mca`. An older Linear file is rewritten as V3 the first time one of its chunks changes. There is nothing to choose; `docs/concepts.md` explains the layouts.

## Reverting

You are never locked in, and the conversion commands handle reverting without any script:

1. **Stop writing Linear.** Set the world's format back to `ANVIL` (on Horizon, `region-format.format: ANVIL` in `plugins/LinearMC/config.yml`), or start with `-Dlinearmc.format=ANVIL`. New regions go to `.mca`. Existing `.linear` files still load, and stay `.linear` until you convert them.
2. **Convert the files back.** Run `/linear convert <world> --to-mca --execute` in game. Each file is converted and validated before it replaces the original. Without `--execute`, the command only reports what it would do. A region in use is skipped: restart and run it again.
3. **Leave completely.** Once every world is back on `.mca` and the report shows nothing as SKIPPED or FAILED, swap in the stock server jar.

Back up every world before you start, and keep the backup until players confirm the world is intact.

## Safety and limits

* The default compression level is **6**. Levels **12 and above are unsafe** and have caused chunk loss in testing.
* Tools that read only `.mca` files cannot see chunks stored in `.linear` files.
* A crash still loses the last few seconds of play, for the world and the players alike. A disk that fails, or a host without power-loss protection, can lose more. Keep backups.

## Documentation

* `docs/` covers concepts, settings, operations, limits, health checks and performance.
* `docs/architecture.md` explains how the save path connects to the format.
* `release/OPERATOR-NOTES.md` covers opting worlds out, rolling back and watching health.
* `CONTRIBUTING.md` covers patches, ports and releases. Read it before you change build, format or release behavior.

## Credits

* [LinearRegionFileFormatTools](https://github.com/xymb-endcrystalme/LinearRegionFileFormatTools)
  and [LinearPaper](https://github.com/xymb-endcrystalme/LinearPaper): the format and the reference implementation.
* [Kaiiju](https://github.com/KaiijuMC/Kaiiju): the dual-format architecture.
* [paper-zstd](https://github.com/UltraVanilla/paper-zstd): the codec constraints.
* Spottedleaf's [SectorTool](https://github.com/PaperMC/SectorTool): a spec reference, and the GC rules for hot-path buffers that came out of its review.
* [DivineMC](https://github.com/BX-Team/DivineMC): the V2/V3 bucketed layout (wire bytes 3 and 4) and the per-version codec structure. LinearMC reads both and writes V3.
* [Pumpkin](https://github.com/Pumpkin-MC/Pumpkin) (a Rust server): the Pumpkin bucketed layout (wire byte 2, dense buckets), used as the structural reference for detection and conversion.
* LinearPurpur: the practice of a hot per-chunk zstd level on the write path next to the tick.
* [Paper](https://github.com/PaperMC/Paper) / [Folia](https://github.com/PaperMC/Folia)
  and [Canvas](https://github.com/CraftCanvasMC/Canvas) /
  [Horizon](https://github.com/CraftCanvasMC/Horizon): the supported server lines.

## License

Copyright (C) 2026 Ashu11-A.

LinearMC is free software under the GNU General Public License v3.0, the same license as the Paper, Folia and Kaiiju line it builds on. The full license text is in [LICENSE](LICENSE), and the copyright notice is in [NOTICE](NOTICE).
