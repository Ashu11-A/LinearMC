# Mixin contract

Every hook of the plugin, and the method of the server it goes into. The jar is
compiled against 26.1.2 and declares `api-version: "26.1"`; the same jar runs on
26.2 and 26.3. Each hook makes one call to `adapter/`, which does the work.

`MixinDescriptorsTest` applies the mixins to the server of a dev bundle and looks
for every hook below in the result. A hook that moved fails that test, and it
fails the boot of a server.

| Hook | Where in the server | What it does |
| --- | --- | --- |
| Region name | `getRegionFileName(II)` INVOKE in `RegionFileStorage.getRegionFile(ChunkPos;Z)` and `moonrise$getRegionFileIfExists(II)` | `HostFiles.name`: the file that the region has in any format, or the configured format for a new one. Stops the server at a broken link |
| Region exists | `Files.exists` INVOKE in the second method before 26.3, `Files.isRegularFile` INVOKE in the first one on 26.3 | `HostFiles.exists`: a running conversion may have moved the file after its name was read, and the host would remember the region as missing |
| Region open | `new RegionFile` NEW in the same two methods | `HostFiles.open`: a `LinearFile`, or the class of the server for `.mca`. A new region gets its file here, so no later lookup misses it |
| Cache counters | `getAndMoveToFirst(J)` INVOKE in the same two methods | `HostFiles.count`: hits and misses of `/linearstats` |
| Eviction | `RegionFile.close()` INVOKE in the same two methods | `HostFiles.retire`: takes note of a Linear region that leaves the cache, and closes an `.mca` file like the server. A region evicted while another thread uses it stays usable: opening it again finds the same one. After a live conversion to `.mca` what that thread does goes to the `.mca` file |
| Save after eviction | RETURN of `moonrise$startWrite`, `moonrise$finishWrite`, `moonrise$readData`, `moonrise$finishRead`, `read`, `write` and `scanChunk` | `HostFiles.drain`: saves those regions without the lock of the storage. Never at the end of a lookup: the thread still has to use the file it found, and during the save another thread could evict and close an `.mca` file |
| Chunk write | `moonrise$startWrite` INVOKE in `RegionFileStorage.moonrise$startWrite` | `HostFiles.startWrite`: a Linear region takes the NBT as it is. Without it the server compresses each chunk for `.mca` first |
| Storage flush and close | `flush` HEAD, `ExceptionCollector.throwIfPresent()` INVOKE in `close` | Every region of the folder is on disk afterwards |
| Upgrader | `RegionStorageUpgrader.getAllChunkPositions`: `listFiles`, `REGEX`, `new RegionFile` | Sees every format. Does nothing while Paper 26.x blocks `--forceUpgrade` |
| World save | `ServerChunkCache.save(Z)` TAIL | With `flush`, every region is on disk afterwards |
| `save-all` on Paper | `saveEverything(ZZZ)Z` INVOKE in `SaveAllCommand.saveAll`, `require = 0` | `RegionSave.saveEverything`: chunks, players, marker. The main thread waits for 20 s at most, below the 60 s of the watchdog. Folia and CanvasMC do not have this call |
| `save-all` on Folia and CanvasMC | `SaveAllCommand.saveAll(CommandSourceStack;Z)I` HEAD, `require = 0` | `RegionSave.run`: each region is saved on its own thread. Does nothing on Paper. The region classes are found at run time; if they are not there, the command fails and says so |
| `save-all` registration | `Commands.<init>(CommandSelection;CommandBuildContext;Z)V` RETURN, `require = 0` | Registers the command on Folia, which leaves it out |
| `save-off` | `MinecraftServer.setAutoSave(Z)Z` RETURN | Starts or ends the lease |
| Periodic player save | `PlayerList.saveAll(I)V` INVOKE in `MinecraftServer.tickServer` | Nothing during `save-off`; a coupled save when it is due |
| Stop | `MinecraftServer.stopServer` HEAD | From here player files wait for the last chunks |
| End of the stop | `onServerExit()` INVOKE in `stopServer` (Paper) or `stopPart2` (Folia, CanvasMC) | After the last chunk write: every region and player file is on disk |
| Startup conversion | `DedicatedServer.initServer`, before `SparksFly.enableEarlyIfRequested()` | Before plugins load and worlds open. `false` ends the start |
| Player quits | `PlayerList.save(ServerPlayer)` INVOKE in `remove(ServerPlayer;Component)` | The chunks around are saved first |
| `Player#saveData` | `PlayerDataStorage.save(Player)` INVOKE in `CraftPlayer.saveData()` | The same |
| Player leaves a region | `ServerPlayer.preChangeDimension` and `respawn(Consumer;RespawnReason;Z)V` HEAD, `require = 0` | Folia and CanvasMC only: the region that the player leaves is saved. On Paper one save has every chunk |
| Player data | `PlayerDataStorage`: `<init>` RETURN, `save(Player)` HEAD, `Util.safeReplaceFile` INVOKE in `save`, `load(NameAndId;String)` HEAD and RETURN | Unfinished files are set aside; the file waits in memory during a coupled save and is read from there; one atomic replace; a warning when `.dat_old` was used |
| Statistics and advancements | `Files.newBufferedWriter`, `isRegularFile` and `newBufferedReader` INVOKE in `ServerStatsCounter` and `PlayerAdvancements` | The same for these files |

The writes that the server has not finished are read from private fields of
Moonrise (`RegionDataController.chunkTasks`, `ChunkIOTask`), which is not a
mixin. `CoupledTest` checks on every bundle that they are found. On a server
where they are not, coupled save stays off and an ERROR says so.

On CanvasMC `World.save()` and the management protocol do not go through these
hooks. They use its own save-all, which saves the players right after it queued
the chunks, so a crash at that moment can leave a player file ahead of them.

## Rules

- `defaultRequire` is 1, so a missing hook fails the boot.
- The hooks in both storage methods use `require = 1` for the two together: on
  26.3 `moonrise$getRegionFileIfExists` calls `getRegionFile`. The test is
  stricter: before 26.3 each of the two needs every hook that has a place there.
- The two hooks for "region exists" are a `@Group` with `min = 1`: each server
  has one of the two calls.
- `require = 0` is only for hooks that some hosts cannot have. The table names
  them, and the test expects each one on the servers that have the method.
- `linearmc.at` widens `RegionFileStorage.folder` for the `@Shadow` field.

## Status

`HORIZON_REF` `31d1a1b7` is Horizon stable build #90. The pins are in
`versions/plugins/horizon/upstream.horizon*.properties`.

| Hooks | 26.1.2 | 26.2 | 26.3 | Folia 26.3 |
| --- | --- | --- | --- | --- |
| `getRegionFile` | verified | verified | verified | verified |
| `moonrise$getRegionFileIfExists` | verified | verified | delegates | delegates |
| `saveEverything` in `save-all` | verified | verified | verified | no such call |
| `ServerPlayer` | no such method | no such method | no such method | verified |
| End of the stop | `stopServer` | `stopServer` | `stopServer` | `stopPart2` |
| All others | verified | verified | verified | verified |

CanvasMC publishes no dev bundle for 26.x, so only a real server proves the
hooks there.

The boolean of `getRegionFile` means "create" on 26.3 and "existing only" on
26.1.2 and 26.2. No hook reads it.

## Packaging

- `META-INF/jars/libs/` has the adapter (with the core and a renamed Kotlin
  library), zstd, LZ4 and the hash. `META-INF/jars/plugin/` has the part that
  Paper loads.
- LZ4 has the version of the 26.x servers, because their copy may be loaded
  first.
- The jar must be in the `plugins` folder.

For behavior and settings see `docs/architecture.md` and `docs/configuration.md`.
