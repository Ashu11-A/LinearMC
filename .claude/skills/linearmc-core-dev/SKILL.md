---
name: linearmc-core-dev
description: Change the Kotlin core/ (layouts, regions, flush, save order, conversion, commands, config) or adapter/ (what knows the server) safely. Use for any edit under core/ or adapter/, for a new layout, or when logic found in a patch, overlay or mixin has to move out of it.
---

# Changing core/ and adapter/

## Where code goes

| Part | Holds | Must not |
| --- | --- | --- |
| `core/` (`io.linearmc.*`) | Every rule: `layout`, `region`, `flush`, `save`, `convert`, `command`, `config` | Name Minecraft, Paper or Bukkit; it would not compile |
| `adapter/` (`io.linearmc.server`) | What needs a server type: `HostFiles`, `LinearFile`, `AnvilStore`, `HostSave`, `RegionSave`, `PlayerHooks`, `StartupHost`, `ConfigFile`, `BukkitCommand`, `FlushEvents` | Hold a rule that the core could hold |
| Patch, overlay, mixin (Java) | One short call per change | Hold a rule |

The core reaches the server through `RegionStore`, `AnvilOpener`, `SaveHost` and
`FlushListener`. The adapter finds what only Folia and CanvasMC have by reflection,
because it is compiled against Paper 26.1.2 and the same classes run everywhere.

Plugins use these names, so they never change: `LinearRegionFlushCompletedEvent` (in
three packages) and `io.papermc.paper.linear.LinearStats`.

## Rules that are easy to break

1. A new layout needs a new version byte, a detection rule, golden files and a section
   in `docs/linear-format-requirements.md`. The bytes of an existing one never change.
2. One `LinearRegion` per region while anything uses it. Leaving the cache of the
   server saves it and does not close it.
3. `HostFiles.drain` never runs between finding a file and using it.
4. Locks of a region: `flushLock` first, then the others. Never do I/O under `slotLock`
   or under the monitor of `FolderFlush`.
5. A forced flush never runs on a `linear-flush`, `linear-barrier` or `linear-pulse`
   thread.
6. `Regions.locked` is one lock for every folder, so its action must be short.
7. Every public behaviour has a JUnit 5 test in `src/test/kotlin`. A change to
   `SafeFiles` or to the write path also needs a case in `DurabilityTest`, which makes
   each step fail.
8. Little code, readable at first read. No wrapper that only passes a call on.

## Done means

- Core green; adapter and Horizon green on every pinned bundle; both forks green
  (`scripts/validate-all.sh`). `CONTRIBUTING.md`, "Tests", has the single commands.
- Dependency versions changed in all four places ("The build-file hunk" in
  `CONTRIBUTING.md`).
- `parity/capabilities.yml` updated when a capability changed (skill `linearmc-parity`).
- Reviewed (skill `linearmc-review`).
