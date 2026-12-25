---
name: linearmc-explore
description: Map LinearMC code fast. Use when locating where a behaviour lives, finding the same hook on the Folia patches, the CanvasMC overlay or the Horizon mixins, understanding the save or open path, or reading the upstream code of Paper, Folia, Canvas or Horizon.
---

# Exploring LinearMC

## Where things live

| Concern | `core/` (`io.linearmc.*`) | `adapter/` (`io.linearmc.server`) | Folia (`folia/patches/`) | CanvasMC (`canvasmc/overlay/`) | Horizon (`mixins/`) |
| --- | --- | --- | --- | --- | --- |
| Region lookup, open, eviction | `region/Regions`, `region/LinearRegion` | `HostFiles`, `LinearFile`, `AnvilStore` | `minecraft-0021` | `nms/*RegionFileStorage*`, `nms/*RegionStorageUpgrader*` | `RegionFileStorageMixin`, `RegionStorageUpgraderMixin` |
| Layouts | `layout/*`, `region/Envelope` | none | none | none | none |
| Durable files, files set aside | `region/SafeFiles` | none | none | none | none |
| When to save | `flush/FolderFlush`, `flush/FlushPool` | `FlushEvents` | `minecraft-0021`, `minecraft-0022` | `nms/*ServerChunkCache*` | `ServerChunkCacheMixin` |
| `save-all`, `save-off`, stop | `save/SaveBarrier`, `save/SaveLease` | `RegionSave`, `HostSave` | `minecraft-0022`, `minecraft-0023` | `nms/*SaveAllCommand*`, `nms/*MinecraftServer*` | `SaveAllCommandMixin`, `CommandsMixin`, `MinecraftServerMixin` |
| Player files | `save/CoupledSave`, `save/PlayerFiles` | `HostSave`, `PlayerHooks` | `minecraft-0022`, `paper-0015` | `nms/*Player*`, `nms/*ServerStatsCounter*`, `paper/*CraftPlayer*` | the player mixins, `ServerStatsCounterMixin` |
| Settings | `config/Config` | `ConfigFile` | `paper-0014` | `config/*` | `src/plugin/resources/config.yml` |
| Conversion | `convert/*` | `StartupHost` | `minecraft-0023` | `nms/*DedicatedServer*` | `DedicatedServerMixin` |
| Commands, statistics | `command/*`, `flush/FolderStats` | `BukkitCommand` | `paper-0015` | `paper/*PaperCommands*` | `LinearPlugin` in `src/plugin` |

`scripts/parity-check.sh --matrix` prints every capability per leg, and
`parity/capabilities.yml` has the file and symbol of each.

## Recipes

- Who calls a function of the adapter:
  `grep -rn "HostFiles.drain" adapter/src versions/servers/26.3 versions/plugins`. In a
  patch, added lines start with `+`.
- What a patched class looks like: `scripts/stage.sh folia`, then read
  `proof/fork-folia/folia-server/src/minecraft/java` or `proof/fork-folia/paper-server`.
  Moonrise is there too.
- What a mixin really hits: extract the class from the server jar and run
  `javap -p -c`.
- Why something is as it is: `git log -S'<symbol>'`, `CHANGELOG.md`, and the notes in
  ai-memory (`decisions/`, `gotchas/`).

## Gotchas already paid for

- The server checks that the file exists BEFORE it creates the `RegionFile`. Hooking only
  `new RegionFile` misses reads.
- Plugins are disabled before the final save of the worlds, so `onDisable` proves nothing
  about the stop.
- `versions/servers/removed/` still matches a search. Leave it out.
