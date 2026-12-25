# Configuration

Every setting of LinearMC, its default, and what a bad value does. The defaults fit most servers.

Restart the server after a change. When a setting is in more than one place, this is the order, strongest first:

1. a `-Dlinearmc.*` flag on the `java` command line;
2. the value of the world;
3. the value of the server (Horizon plugin only);
4. the default.

## Where each setting lives

`<dimension>` is the folder of one world, for example `world/dimensions/minecraft/the_nether`.

| Server | Settings of worlds | Settings of the whole server |
| --- | --- | --- |
| Folia fork | `config/paper-world-defaults.yml` for all worlds, `<dimension>/paper-world.yml` for one | `config/paper-global.yml` |
| CanvasMC fork | `config/canvas-worlds.yml` for all worlds, `<dimension>/canvas-patch.yml` for one | `config/canvas-server.yml` |
| Horizon plugin | `plugins/LinearMC/config.yml`, under `region-format` for all worlds and under `worlds` for one | the same file, under `region-format` |

<!-- TODO(E5, live start of the Canvas fork): confirm the CanvasMC files on a running server. -->

The forks ignore a setting of the whole server in a file of worlds. The Horizon plugin does not read the `paper-*.yml` and `canvas-*.yml` files at all.

### Folia fork

`config/paper-world-defaults.yml`, or `<dimension>/paper-world.yml` for one world:

```yaml
region-format:
  format: LINEAR
  linear:
    compression-level: 6
    crash-on-broken-symlink: true
```

`config/paper-global.yml`:

```yaml
region-format:
  linear:
    flush-frequency: 10
    flush-max-threads: 1
    save-off-max-duration: 120
    durable-player-data: true
    coupled-save:
      enabled: true
      interval: 20
```

### CanvasMC fork

The names are the same, but the sections are shorter. `config/canvas-worlds.yml`, or `<dimension>/canvas-patch.yml` for one world:

```yaml
region-format:
  format: LINEAR
  compression-level: 6
  crash-on-broken-symlink: true
```

`config/canvas-server.yml`:

```yaml
linear:
  flush-frequency: 10
  flush-max-threads: 1
  save-off-max-duration: 120
  durable-player-data: true
  coupled-save:
    enabled: true
    interval: 20
```

### Horizon plugin

`plugins/LinearMC/config.yml`. The plugin creates it at the first start.

```yaml
region-format:
  format: LINEAR
  linear:
    compression-level: 6
    crash-on-broken-symlink: true
    flush-frequency: 10
    flush-max-threads: 1
    save-off-max-duration: 120
    durable-player-data: true
    coupled-save:
      enabled: true
      interval: 20
worlds:
  "minecraft:the_nether":
    format: ANVIL
  "minecraft:the_end":
    compression-level: 9
```

Under `worlds`, use the id of the dimension in quotes. Only `format` and `compression-level` work there.

## Settings

The keys are written as on the Folia fork and the Horizon plugin.

| Key | Applies to | Default | What it does | Bad value |
| --- | --- | --- | --- | --- |
| region-format.format | world | `LINEAR` | Format of new region files, see [Format](#format) | A warning, and `ANVIL`. CanvasMC refuses the file instead |
| linear.compression-level | world | `6` | zstd level of Linear files, 1 to 22, see [Compression level](#compression-level) | A warning, and 6 |
| linear.crash-on-broken-symlink | world; on Horizon, server | `true` | Stops the server at a broken link, see [Broken symlinks](#broken-symlinks) | |
| linear.flush-frequency | server | `10` | Seconds that a changed region may wait in memory before it is saved in the background. Checked every second | Below 1: a warning, and 10 |
| linear.flush-max-threads | server | `1` | Folders that are saved in the background at the same time. A negative number counts back from the number of cores: `-1` is all but one | 0 works as 1 |
| linear.save-off-max-duration | server | `120` | Seconds after which a `save-off` ends by itself. `0` means never. See [Save commands](commands.md#save-commands) | Below 0: a warning, and 120 |
| linear.durable-player-data | server | `true` | Replaces player files with one rename, see [Player files](#player-files) | |
| linear.coupled-save.enabled | server | `true` | Writes player files only after the chunks around the player, see [Player files](#player-files) | |
| linear.coupled-save.interval | server | `20` | Seconds between two coupled saves of a region | Below 1: a warning, and 20 |

The Horizon plugin ignores a value of the wrong type, such as a number in quotes, without a log line. The default applies.

If the `config.yml` of the plugin has no `format` key or cannot be read, new regions are `.mca` files. If it cannot be read, the log says `LinearMC: could not read config.yml, so new regions are .mca files`.

### Settings that do nothing

Files of older versions can have these keys. They still load, and you can delete them. Keep them if you may go back to an older version.

| Key | Log line |
| --- | --- |
| linear.implementation | Named as ignored. On CanvasMC only when it is not `V1` |
| linear.grid-size | Named as ignored. On CanvasMC only when it is not `8` |
| linear.compression-workers | Named as ignored when above 0 |
| linear.long-distance-matching | Named as ignored when above 0 |
| linear.log-flush-batches | None |

The flags `-Dlinearmc.implementation` and `-Dlinearmc.grid-size` do nothing either, and are named too.

## Format

`LINEAR` creates `.linear` files and `ANVIL` creates `.mca` files. Each world can have its own. `B_LINEAR`, from older versions, means `LINEAR`.

- **A world set to `LINEAR` is converted when the server starts.** Every `.mca` region becomes a `.linear` file before the world loads. [Limitations](limitations.md#conversion) has the details.
- **A world set to `ANVIL` is not converted.** Its Linear files are still read, and changes to their chunks stay in them. Use [`/linear convert`](commands.md#convert) to change them to `.mca`.
- Changing the format never hides chunks: the server looks for a region in every format before it creates one.
- Write the name in capitals. The Horizon plugin takes `linear` in lower case for an unknown value, so the world would use `ANVIL`.

## Compression level

A higher level makes smaller files and slower saves. Every level can be read, so a change needs no conversion. A save compresses only the groups of 16 chunks that changed, so the rest of a file keeps its old level.

**Do not use level 12 or above.** In testing with the old version, the shutdown ran out of time and chunks were lost. [Performance](performance.md#level-choice) has more about the choice.

## Broken symlinks

If the `.linear` file of a region is a symbolic link to nothing, for example because a disk is not mounted, the server stops. Otherwise it would generate the region again.

The check covers `.linear` links in worlds set to `LINEAR`. It does not cover `.mca` links. Set `crash-on-broken-symlink: false` only to start a server for an inspection.

## Player files

These are the `.dat` files, the statistics and the advancements.

**`durable-player-data`** replaces each file with one rename, so after a crash it is the old one or the new one, never half of one. The previous `.dat` is kept as `.dat_old`. When the server starts, unfinished files of a crash are moved to `players/data/linear-quarantine/`. With `false`, the server writes the files in its own way, unless `coupled-save` is on, which always uses the rename.

**`coupled-save`** makes player files wait for the chunks around the player:

1. Every `interval` seconds, each region with players saves its chunks. On Paper, the whole server does. The players are saved in memory.
2. A background thread waits until those chunks are on disk.
3. Then it writes the player files.

The same happens when a player quits or leaves a region, when a plugin calls `Player#saveData`, and with `save-all`. It replaces the periodic player save of the server (`player-auto-save`). When the server stops, player files are written after the last chunks.
<!-- TODO(E5, player-order-session.sh): CanvasMC removes the players early in its stop; confirm there that the files wait. -->

If the chunks cannot be saved, the player files keep waiting, and the log says `Coupled save: <n> player file(s) withheld`. [Observability](observability.md#log-lines) says what to do. [Limitations](limitations.md#what-a-crash-can-lose) says what this order protects.

## Flags

Put flags before `-jar`:

```bash
java -Dlinearmc.format=ANVIL -Dlinearmc.compression-level=6 -jar <server-jar> --nogui
```

| Flag | Effect |
| --- | --- |
| `-Dlinearmc.format` | Format of every world, in upper or lower case |
| `-Dlinearmc.compression-level` | Level of every world, and of every conversion |
| `-Dlinearmc.coupled-save.debug=true` | Logs each coupled save. Only for `scripts/coupled-order-check.py` |

An invalid or empty value is ignored, and the files decide.

## Log lines about settings

Each line appears once per start. If there is no `[region-format]` line, the settings in the files are valid and no flag changes them.

A flag that differs from the file is named, together with the value that is used. Read the end of the line, because an invalid flag is named too:

```text
[region-format] sysprop linearmc.compression-level=9 overrides file 6 -> effective 9 (world)
```

`(world)` is about one world. `(server)` is about the whole server. The forks have no server value for these settings, so there the `(server)` line says `file null`; look at the `(world)` lines.

A bad value is replaced. Fix it in the file:

```text
[region-format] Unknown region format, expected ANVIL, LINEAR or B_LINEAR. Falling back to ANVIL.
[region-format] linear.compression-level must be 1-22, got <value>. Falling back to 6.
[region-format] linear.flush-frequency must be >= 1, got <value>. Falling back to 10.
[region-format] linear.save-off-max-duration must be >= 0 (0 disables), got <value>. Falling back to 120.
[coupled-save] interval must be >= 1 second, got <value>. Falling back to 20.
[region-format] linear.compression-workers must be >= 0, got <value>. Falling back to 0.
[region-format] linear.long-distance-matching must be >= 0, got <value>. Falling back to 0.
```

Two lines about old settings are harmless:

```text
[region-format] B_LINEAR files are only read now. New files are LINEAR: use that name to remove this warning.
[region-format] These settings do nothing now and can be removed: <names>. Linear files are always written as V3.
```
