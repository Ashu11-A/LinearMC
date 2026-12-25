# Mixin contract

This page lists every hook of the plugin and the server method it goes into. A
hook makes one call to `adapter/`, which does the work. Update the table in the
same change as a mixin.

One jar serves 26.1 to 26.3. It is compiled against 26.1.2 and declares
`api-version: "26.1"`. `MixinDescriptorsTest` applies the mixins to the server of
a dev bundle and looks for every hook below in the result. A required hook that
moved fails that test, and it also fails the start of a server.

## Hooks

`RegionFileStorage` has two lookups: `getRegionFile(ChunkPos;Z)` and
`moonrise$getRegionFileIfExists(II)`. "Both lookups" means these.

| Hook | Where in the server | What it does |
| --- | --- | --- |
| Region name | `getRegionFileName(II)` INVOKE in both lookups | `HostFiles.name`: the file that the region has in any format, or the configured format for a new one. Stops the server at a broken link |
| Region exists | `Files.exists` INVOKE in the second lookup before 26.3; `Files.isRegularFile` INVOKE in the first one on 26.3 | `HostFiles.exists`: a conversion may have moved the file after its name was read, and the server would remember the region as missing |
| Region open | `new RegionFile` NEW in both lookups | `HostFiles.open`: a `LinearFile`, or the class of the server for `.mca`. A new region gets its file here, so no later lookup misses it |
| Cache counters | `getAndMoveToFirst(J)` INVOKE in both lookups | `HostFiles.count`: hits and misses of `/linearstats` |
| Eviction | `RegionFile.close()` INVOKE in both lookups | `HostFiles.retire`: notes a Linear region that leaves the cache, and closes an `.mca` file. A region that another thread still uses stays usable, and opening it again finds the same one. After a live conversion to `.mca`, that thread works on the `.mca` file |
| Save after eviction | RETURN of `moonrise$startWrite`, `moonrise$finishWrite`, `moonrise$readData`, `moonrise$finishRead`, `read`, `write` and `scanChunk` | `HostFiles.drain`: saves those regions without the lock of the storage. **Never at the end of a lookup:** the thread still has to use the file it found, and during the save another thread could evict and close an `.mca` file |
| Chunk write | `moonrise$startWrite` INVOKE in `RegionFileStorage.moonrise$startWrite` | `HostFiles.startWrite`: a Linear region takes the NBT as it is. Without it the server compresses each chunk for `.mca` first |
| Storage flush and close | `flush` HEAD; `ExceptionCollector.throwIfPresent()` INVOKE in `close` | Every region of the folder is on disk afterwards |
| Upgrader | `listFiles`, `REGEX` and `new RegionFile` in `RegionStorageUpgrader.getAllChunkPositions` | Sees every format. Has no effect while Paper refuses `--forceUpgrade` |
| World save | `ServerChunkCache.save(Z)` TAIL | With `flush`, every region is on disk afterwards |
| `save-all` on Paper | `saveEverything(ZZZ)Z` INVOKE in `SaveAllCommand.saveAll`, `require = 0` | `RegionSave.saveEverything`: chunks, players, marker. The main thread waits for 20 s at most, below the 60 s of the watchdog. Folia and CanvasMC do not have this call |
| `save-all` on Folia and CanvasMC | `SaveAllCommand.saveAll(CommandSourceStack;Z)I` HEAD, `require = 0` | `RegionSave.run`: each region is saved on its own thread. Does nothing on Paper. The region classes are found at run time; without them the command fails and says so |
| `save-all` registration | `Commands.<init>(CommandSelection;CommandBuildContext;Z)V` RETURN, `require = 0` | Registers the command on Folia, which leaves it out |
| `save-off` | `MinecraftServer.setAutoSave(Z)Z` RETURN | Starts or ends the time limit |
| Periodic player save | `PlayerList.saveAll(I)V` INVOKE in `MinecraftServer.tickServer` | Nothing during `save-off`; a coupled save when it is due |
| Stop | `MinecraftServer.stopServer` HEAD | From here player files wait for the last chunks |
| End of the stop | `onServerExit()` INVOKE in `stopServer` (Paper) or `stopPart2` (Folia, CanvasMC) | After the last chunk write: every region and player file is on disk |
| Startup conversion | `SparksFly.enableEarlyIfRequested()` INVOKE in `DedicatedServer.initServer` | Runs before plugins load and worlds open. `false` ends the start |
| Player quits | `PlayerList.save(ServerPlayer)` INVOKE in `remove(ServerPlayer;Component)` | The chunks around are saved first |
| `Player#saveData` | `PlayerDataStorage.save(Player)` INVOKE in `CraftPlayer.saveData()` | The same |
| Player leaves a region | `ServerPlayer.preChangeDimension` and `respawn(Consumer;RespawnReason;Z)V` HEAD, `require = 0` | Folia and CanvasMC only: the region that the player leaves is saved. On Paper one save has every chunk |
| Player data | `PlayerDataStorage`: `<init>` RETURN, `save(Player)` HEAD, `Util.safeReplaceFile` INVOKE in `save`, `load(NameAndId;String)` HEAD and RETURN | Unfinished files are set aside; the file waits in memory during a coupled save and is read from there; one atomic replace; a warning when `.dat_old` was used |
| Statistics and advancements | `Files.newBufferedWriter`, `isRegularFile` and `newBufferedReader` INVOKE in `ServerStatsCounter` and `PlayerAdvancements` | The same for these files |

**Not a mixin.** The chunk writes that the server has not finished are read from
private fields of Moonrise (`RegionDataController.chunkTasks`, `ChunkIOTask`).
`CoupledTest` checks that they are found. On a server where they are not, coupled
save stays off and an ERROR says so.

**Gap on CanvasMC.** `World.save()` and the management protocol use the `save-all`
of Canvas, which no hook of the plugin reaches. It saves the players right after
it queued the chunks, so a crash at that moment can leave a player file ahead of
its chunks. The CanvasMC fork does not have this gap.

## Rules

- `defaultRequire` is 1, so a missing hook fails the start of the server.
- The hooks in both lookups have `require = 1` for the two together, because on
  26.3 the second lookup calls the first. The test is stricter: before 26.3 each
  lookup needs every hook that has a place there.
- The two hooks for "region exists" are a `@Group` with `min = 1`: each server has
  one of the two calls.
- `require = 0` is only for hooks that some hosts cannot have. The table names
  them, and the test expects each one on the servers that have the method.
- `linearmc.at` widens `RegionFileStorage.folder` for the `@Shadow` field.
- Every `new RegionFile` in `RegionFileStorage` must be redirected, because an
  `.mca` reader that opens a `.linear` file destroys it.
  `scripts/audit-mixin-sites.sh <server.jar>` checks a real server jar.

## Status

The pins are in `versions/plugins/horizon/upstream.horizon*.properties`.
"Verified" means that `MixinDescriptorsTest` looks for the hook on that bundle.

| Hooks | 26.1.2 | 26.2 | 26.3 | Folia 26.3 |
| --- | --- | --- | --- | --- |
| `getRegionFile` | verified | verified | verified | verified |
| `moonrise$getRegionFileIfExists` | verified | verified | calls the first | calls the first |
| `saveEverything` in `save-all` | verified | verified | verified | no such call |
| `ServerPlayer` | no such method | no such method | no such method | verified |
| End of the stop | `stopServer` | `stopServer` | `stopServer` | `stopPart2` |
| All others | verified | verified | verified | verified |

CanvasMC publishes no dev bundle for 26.x, so only a real server proves the hooks
there.

The boolean of `getRegionFile` means "create" on 26.3 and "existing only" on
26.1.2 and 26.2. No hook reads it.

## Packaging

- `META-INF/jars/libs/` has the adapter (with the core and a renamed Kotlin
  library), zstd, LZ4 and the hash. `META-INF/jars/plugin/` has the part that Paper
  loads.
- Our LZ4 has the version of the 26.x servers, because the server may load its own
  copy.
- The classes in `src/plugin` must not use the Kotlin library: the class loader of
  the plugin has none. The Gradle task `checkPlugin` checks this.
- The jar goes in the `plugins` folder.
