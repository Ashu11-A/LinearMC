# Architecture

This page covers how Linear stores chunks, when bytes reach disk, and how the shared core relates to each server leg.

## Overview

Each server has a small adapter that delegates to one shared storage core, written in Kotlin (`core/`). The core owns the format and all policy. Adapters hold no storage logic, and the core never calls into server code: Minecraft is not on its classpath, so such a call would not compile. What the core needs from a server (opening an `.mca` file, listing chunk writes in flight, the worlds and their folders) it gets through small interfaces that the adapter implements.
<!-- TODO(E3): describe adapter/ and its jar here once the Horizon leg uses it. -->

```mermaid
flowchart LR
  Leg["server leg: thin adapter"] --> Region["core / region: open, read, write, find files"]
  Leg --> Save["core / save: save-all, player files"]
  Leg --> Command["core / command: /linear, /linearstats"]
  Command --> Convert["core / convert: .mca and .linear"]
  Region --> Layout["core / layout: read 5 layouts, write V3"]
  Convert --> Layout
  Region <--> Flush["core / flush: when to save, threads"]
  Save --> Flush
  Config["core / config"] --> Flush
  Layout --> Disk["region files in region / poi / entities"]
```

Every world has three storage folders (region, poi and entities), and each folder has its own write coordinator. All coordinators share the same threads.

## On-disk format

One region file holds a 32 by 32 square of chunks, 1024 slots in total.

- Every file starts and ends with the same magic number, C3FF13183CCA9D9A, so a torn or truncated file is easy to reject.
- Files are written only as V3 (version byte 4): one compressed frame per bucket, with a grid of 8 by 8 buckets of 16 chunks, and a table with the size and the hash of each frame.
- V1, V2, V3, Pumpkin and B_LINEAR files are read. Opening or reading never changes a file. The first save after a change writes the whole region as V3. V2 frames are already equal to V3 frames, so the ones that did not change are copied as they are. A V2 or V3 file keeps the grid it has.
- On open, the hash of every frame is checked, but no frame is unpacked. A bucket is unpacked when one of its chunks is first read, or when it has to be saved.
- `linear-format-requirements.md` has the exact bytes of every layout.
- Chunk payloads are opaque: whatever the game hands to storage comes back unchanged on read.
- There are no sidecar files (no `.mcc` files or anything like them). A single chunk larger than 500 megabytes is rejected instead of being spilled elsewhere, the same bound the vanilla game uses.
- The compression level is not stored in a V3 file. Readers never need it, so changing the level changes a setting, not the format.

## Write path

A write first lands only in memory. The durable file rewrite happens later, at flush time.

1. The incoming chunk payload is compressed with LZ4 in memory, outside any lock.
2. Under a short lock, the slot reference is swapped and the bucket of the chunk is marked dirty. From here on the in-memory copy is authoritative.
3. The first change after a save reports the file to the folder coordinator. Later changes do not repeat it.
4. At flush time, the file takes a snapshot of the dirty buckets and clears their marks under the lock. Then, without the lock, it compresses those buckets, reuses the frames of all others, and replaces the file on disk.
5. The replacement writes a temp file, syncs it to disk and renames it atomically, so a crash leaves either the old file or the new one, never half a file. The whole file is written each time, also when one bucket changed.
6. If any step fails, the temp file is deleted, the same buckets are marked dirty again, and the file is reported to the coordinator again.

A write that races a flush is safe. It either lands in the snapshot being written, or it marks the file dirty again and the next flush picks it up. No acknowledged write is lost.

```mermaid
flowchart TB
  W["incoming chunk write"] --> M["kept in memory, compressed"]
  M --> D["file marked dirty, memory is truth"]
  D --> T{"flush trigger?"}
  T -->|"old enough: background"| B["compress changed buckets off-thread"]
  T -->|"forced save or shutdown"| F["compress now, caller waits"]
  B --> P["whole file to temp, sync, atomic replace"]
  F --> P
  P -->|"success"| C["clean"]
  P -->|"failure"| D
```

## Flush coordination

There is one coordinator per storage folder. The whole server shares the threads below, which are created once.

- The dirty set per coordinator is meant to stay at 512 files or fewer. Duplicates coalesce, so repeated writes to the same file do not grow the set.
- Flushing depends on age. Routine saves only write files whose oldest dirty mark is older than the flush interval (10 seconds by default); younger files wait.
- When the set goes over 512, the oldest files are saved early in the background without blocking the game thread.
- Background drains never block the caller, which carries on as soon as the work is handed off.
- Forced saves and shutdown flush everything regardless of age and wait for all of it to finish, including flushes that another thread started earlier (a background save whose rename is still pending) in the same folder: a forced flush joins them before it returns, so after a forced save every earlier edit is renamed into place and its folder synced. The stop loses nothing as long as the flushes finish inside the shutdown settle window (about 30 seconds). At unsafe compression levels they may not finish in time; see `limitations.md`.
- `save-all flush` sits on top of that barrier. A leg opens a ticket, registers one task per unit of work (a region section on the forks, the one synchronous save on Paper), and seals it after the last one is scheduled, so it cannot complete early. When every task is done, the ticket (on its own thread, never a region thread) first waits for every chunk I/O task still in flight (the leg's fence host, the same Moonrise task map the coupled save reads), then for staged coupled player saves, then runs the forced coordinator barrier and replaces `<world>/linear-checkpoint/save-all.done` atomically. A wait budget bounds the first two steps (60 s on the forks, 20 s on Horizon on Paper, whose main thread waits). The forced barrier joins every flush already running. The save-off lease and the player file replace live in the core too; the legs only hook `setAutoSave`, `PlayerDataStorage.save`, and the stats and advancements writers.
- Coupled save order (behind `coupled-save.enabled`) sits on the same forced barrier. A leg opens a capture in a region's tick, saves every chunk holder the region owns, and saves the region's players inside it: `PlayerDataStorage.save` and the stats/advancements writers stage their bytes in an in-memory overlay instead of writing. Closing the capture lists every chunk I/O task in flight (Moonrise's task map, `MoonriseRegionFileIO.linear$snapshotInFlight` on the forks, read reflectively on Horizon) and hands it to the `linear-coupled-save` thread, which polls those fences without blocking (a task is done once it left the map after a successful write; a failed write stays FAILED even after the chunk system replaced its task), runs the forced storage flush, and then writes the staged files atomically (each temp forced, one folder fsync per folder per batch). A player leaving a region (cross-region teleport, portal, respawn) runs a departure capture on the source region thread first. A capture whose files were all superseded completes without another barrier. A failed barrier re-lists the fences and retries with backoff; staged files are keyed by path, so a newer capture or a direct write supersedes an older one, and the player load paths read the overlay first. Region threads never wait on that I/O. The legs keep only the adapter (`LinearCoupledSave` on Folia/Canvas, `HorizonCoupledSave`) and the hooks: the periodic player save site, `PlayerList.remove`, `CraftPlayer.saveData`, `ServerPlayer.preChangeDimension` and respawn (departure), `save-all`, the player file read and write paths, and the stop path.
- Background work runs on the shared threads, so a slow save never stalls the game thread. A core heartbeat (`linear-pulse`, every second, on all legs) submits folders with regions older than `flush-frequency`, so a region file reaches disk at most `flush-frequency` + 1 second (plus the write time) after its first unsaved chunk write, whether or not saves or chunk unloads happen. The crash window for an edit is longer: the server hands a chunk to the region file only at its chunk autosave (`auto-save-interval`), unload or a save; see `limitations.md`.
- Each flush writes `<name>.tmp`, forces it, renames it over the region with an atomic move, then syncs the folder so the rename itself survives a host crash. A filesystem that refuses a folder sync logs one WARN and the flush still succeeds.
- Unloading a world flushes whatever is still dirty in its folders and drops the coordinator registration, so unloaded worlds do not leak coordinators.

## Coupled save and unloads

A chunk unloaded shortly before a coupled-save capture is covered by the capture's fence list: on both forks Moonrise `NewChunkHolder.unloadStage2` calls `saveChunk(chunk, true, ...)`, which registers its chunk I/O task with `MoonriseRegionFileIO.scheduleSave` synchronously on the region thread, before serialization finishes.

### Threads

| Thread | Work |
| --- | --- |
| Chunk I/O threads of the server | Compress the chunk with LZ4, change it in memory, open regions and buckets |
| `linear-flush-<n>` | Background saves, one task per folder. `flush-max-threads` sets how many |
| `linear-barrier-<n>` | Help a forced save, 2 to 4 threads. The caller works too, and waits |
| `linear-pulse` | Every second: starts the background saves that are due and drops unpacked chunks that nobody used for 10 seconds |
| `linear-coupled-save` | Writes player files after their chunks |
| `linear-save-<id>` | One `save-all flush` |
| `linear-save-lease` | Waits for the end of a `save-off` |
| `linear-convert-<id>`, `linear-convert-<n>` | One conversion job, and its 1 to 4 workers |

A forced save must not run on a `linear-flush` or `linear-barrier` thread, because it could wait for itself; the core throws an error if one tries. Unused threads of the two pools end after a minute.

## Reading and coexistence

- Storage looks for `.mca` first, then `.linear`, then `.b_linear`, and opens the first that exists.
- The lookup runs whatever the configured format is, so switching the format setting in either direction is safe.
- The format setting only decides what newly created files look like. It never stops the other kinds from being read.
- The first time a folder is used, the core repairs what a crash left: unfinished `.tmp` files of Linear regions are deleted, and a `.b_linear.swp` without its `.b_linear` becomes a `.linear` file.
- A `.b_linear` region becomes a `.linear` file at its first save. The new file is synced, read back and compared; only then are the old files deleted. If a crash leaves both, `.linear` is the one in use, and the next start deletes the old one only when the new file has every chunk of it.
- A region that is closing and is opened again waits for the close to end. If its save failed, the open returns the region that is still in memory.
<!-- TODO(E3, E4, E5): the region cache, the miss cache and the upgrade scans belong to the legs; describe them when the legs use the core. -->

## Server legs

<!-- TODO(E3, E4, E5): this section still describes the Java legs. Rewrite it when they call the adapter. -->

The server legs under `versions/servers` are thin patches over the game. They adapt the chunk I/O seams, configuration, commands and conversion triggers, and delegate to the core.

- All call sites share a single mapping from world configuration to storage format, so when formats disagree there is one place to look.
- The game keeps its per-write flush behaviour for the old format. Only Linear hands durability to the coordinator.
- Hunks that are byte-identical across servers live once under `versions/servers/26.3/common`. It is currently empty because the old flush-unlock hunk was folded into Folia `minecraft-0009`. Hunks that are nearly identical but differ in mappings stay per server as thin adapters.
- Dependencies always point inward: legs call the core, never the reverse, which keeps ports and rebases small.

## Concurrency rules

- Each file is guarded by short locks that are never held during disk or compression work, so flushes of different files never block each other.
- The whole server shares two bounded pools. There is no thread per file and no pool per folder.
- Work buffers and zstd contexts are reused. Writing a chunk allocates only the compressed chunk that is kept, and a save allocates only the frames that are kept. Everything is on the Java heap.
- Statistics change only when a file is saved or refused, apart from three lock-free counters for cache hits, misses and oversized chunks.
- On every leg, at most one conversion runs per storage folder (the core keeps the claims). A job claims all of its folders (`region/`, `entities/`, `poi/`) or none of them, and a second `--execute` on a busy folder is rejected with `conversion already running for <folder>` before any job is queued. Jobs for different folders run at the same time.
