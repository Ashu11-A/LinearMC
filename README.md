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
<strong>Minecraft worlds that take less disk space.</strong>
<br>
<sub>
LinearMC stores each region of a world as one compressed <code>.linear</code> file
instead of an <code>.mca</code> file. Blocks, items, players and plugins see the same world.
</sub>
</p>

</div>

---

## At a glance

* Two public worlds of 2 and 3 GiB became 49% and 57% smaller than with `.mca`.
* The `.mca` files of a Linear world are **converted at the first start**. Older Linear files are read as they are.
* Worlds can be converted back to `.mca`, and then the stock server jar works again.
* A player file is written only after the chunks around the player are on disk, so a crash does not lose an item that was just put in a chest.
* `save-all flush` returns when the world is on disk, and writes a marker that a backup script can check.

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

Size of two whole public worlds, all dimensions, with entities and points of interest:

| World | `.mca` | v2.0 | Smaller |
| --- | ---: | ---: | ---: |
| [Hermitcraft 9](https://archive.org/details/hermitcraft9) | 2,101 MiB | 1,066 MiB | 49% |
| [CoffeeCraft season 0](https://archive.org/details/CoffeeCraft_S00_World) | 3,010 MiB | 1,284 MiB | 57% |

Size of single regions:

| Real region | `.mca` (estimate) | v2.0 | v2.0 against `.mca` |
| --- | ---: | ---: | ---: |
| Overworld | 8.65 MiB | 5.80 MiB | 33% smaller |
| Modpack dimension, mostly empty | 4.34 MiB | 0.60 MiB | 86% smaller |
| The End, nearly empty | 4.03 MiB | 0.08 MiB | 98% smaller |

These are medians of the storage code alone, without a server or players, and each version uses its default layout (v1.4 writes V1, v2.0 writes V3). They do not promise the same gain in TPS. A file from v1 gets the fast saves after its first save in v2. `docs/performance.md` has the method, the other regions and the cases without a gain.

## Compatibility

| Your server | What to use |
| --- | --- |
| Folia 26.3 | The Folia fork, or the Horizon plugin |
| CanvasMC 26.3 | The CanvasMC fork, or the Horizon plugin |
| Paper 26.1 to 26.3 | The Horizon plugin |
| Folia or CanvasMC 26.1 and 26.2 | The Horizon plugin |

The fork is a complete server jar. The plugin is one jar for all of these servers, and needs [Horizon](https://github.com/CraftCanvasMC/Horizon) to load it. All three have the same commands, permissions and settings.

## Quick start

> **Before you start:** LINEAR is the default format. The first start converts every `.mca` region of your worlds. Make a backup first.

1. Install **Java 25**. Check it with `java -version`.
2. Stop your server with the `stop` command and copy the whole server folder to another place.
3. If you already use LinearMC, read [Upgrading to 2.0.0](docs/upgrade-kotlin.md).
4. Download the jar for your server from the [releases page](https://github.com/Ashu11-A/LinearMC/releases).
5. Put it in place:
   * **Fork:** use it instead of your server jar.
   * **Plugin:** put it in the `plugins` folder of a server that already runs with Horizon.
6. Start the server as you always do. For a fork:

   ```bash
   java -Xmx4G -jar <your-downloaded-jar> --nogui
   ```

   A new server stops once and asks you to accept the EULA in `eula.txt`.
7. Run `/linear stats` in game, or `linear stats` in the console. Each world has a line for every storage folder.

To install without converting anything yet, add `-Dlinearmc.format=ANVIL` before `-jar`. The [operator manual](release/OPERATOR-NOTES.md) shows how to convert one world at a time.

## Settings

The defaults fit most servers. These two are the ones you may want to change, in the config file or as a flag on the `java` command line:

| Setting | Flag | Values | Default |
| --- | --- | --- | --- |
| `format` | `-Dlinearmc.format` | `LINEAR` or `ANVIL` | `LINEAR` |
| `compression-level` | `-Dlinearmc.compression-level` | 1 to 22. **12 and above are unsafe** | `6` |

A flag applies to every world and wins over the files. Changes need a restart. [Configuration](docs/configuration.md) has the file of each server and every other setting.

## Commands

| Command | What it does |
| --- | --- |
| `/linear stats [filter]`, `/linearstats [filter]` | Shows how the storage is doing |
| `/linear convert <world> --to-linear` or `--to-mca` | Lists what a conversion would take. Add `--execute` to convert |
| `/linear queue list` | Shows the conversion jobs. `status`, `pause`, `resume`, `cancel` and `clear` manage them |
| `/linear help` | Shows a summary |

Operators can use all of them. [Commands](docs/commands.md) has every option and the permissions.

## Going back

Follow [Going back to the stock server](release/OPERATOR-NOTES.md#going-back-to-the-stock-server). In short: set the format to `ANVIL`, restart, convert every world with `--to-mca --execute`, check that nothing is left, and only then change the jar.

A stock server cannot read `.linear` files. If you change the jar before you convert, it generates those chunks again.

## Safety and limits

* **Keep backups.** A crash still loses the last seconds or minutes of changes, and a broken disk can lose more.
* **Do not use compression level 12 or above.** In testing, the shutdown ran out of time and chunks were lost.
* **Map tools and editors that read only `.mca` do not see the chunks in `.linear` files.**
* **Never run two servers on the same world folder.**

[Limitations](docs/limitations.md) says what a crash can lose, and what was not tested.

## Documentation

| Page | For |
| --- | --- |
| [Operator manual](release/OPERATOR-NOTES.md) | Installing, moving worlds, backups, going back, solving problems |
| [Upgrading to 2.0.0](docs/upgrade-kotlin.md) | Coming from an older LinearMC |
| [Configuration](docs/configuration.md) | Every setting |
| [Commands](docs/commands.md) | Every command and permission |
| [Observability](docs/observability.md) | The stats panel and the log lines |
| [Limitations](docs/limitations.md) | What to know before you use it |
| [FAQ](docs/FAQ.md) | Short answers |

The [documentation index](docs/README.md) has the rest. To build from source or change the code, read [CONTRIBUTING.md](CONTRIBUTING.md).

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
