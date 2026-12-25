# Architecture

This page covers how Linear stores chunks, when bytes reach disk, and how the shared core relates to each server leg.

## Overview

LinearMC has three parts:

- **The core** (`core/`, Kotlin) owns the format and all policy. It never calls server code: Minecraft is not on its classpath, so such a call would not compile. What it needs from a server (opening an `.mca` file, listing chunk writes in flight, the worlds and their folders) it gets through small interfaces.
- **The adapter** (`adapter/`, Kotlin) implements those interfaces with the classes of the server: the region file that the server keeps in its cache, `save-all`, player files, the startup conversion, the settings file of the plugin, the commands and the events. It is compiled once, against the oldest supported server (26.1.2). What only Folia and CanvasMC have, it finds at run time.
- **The legs** are the lines inside server classes that call the adapter: patches in the Folia fork, an overlay in the CanvasMC fork, mixins in the Horizon plugin. They are Java and hold no rules.

Core and adapter ship as one jar, with a copy of the Kotlin library under another package name, so that no plugin sees our copy. All three legs use that same jar.

```mermaid
flowchart LR
  Leg["server leg: patch, overlay or mixin"] --> Adapter["adapter: region files, saves, commands"]
  Adapter --> Region["core / region: open, read, write, find files"]
  Adapter --> Save["core / save: save-all, player files"]
  Adapter --> Command["core / command: /linear, /linearstats"]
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
- `save-all flush` sits on top of that barrier. The adapter opens a ticket and registers one task per unit of work: a region section on Folia and CanvasMC, the one save on Paper. When every task is done, the ticket waits for every chunk write still in flight and for player files that are held back, forces every folder, and replaces `<world>/linear-checkpoint/save-all.done` atomically. On Folia and CanvasMC it does that on a thread of its own and waits for the first two steps for up to 60 s. On Paper the main thread waits, up to 20 s.
- Coupled save order (behind `coupled-save.enabled`) sits on the same barrier. A capture runs in the tick of a region: it saves every chunk of the region, and then its players, whose files stay in memory. The `linear-coupled-save` thread waits until the server has written the chunks that were in flight at that moment, forces the storages, and only then writes the player files. If a step fails, it tries again with growing pauses. A newer save of the same player replaces the one in memory, and a player who joins gets the save in memory before the file. A region thread never waits for this. Quitting, `Player#saveData`, `save-all`, leaving a region and the stop use captures too.
- Background work runs on the shared threads, so a slow save never stalls the game thread. A core heartbeat (`linear-pulse`, every second, on all legs) submits folders with regions older than `flush-frequency`, so a region file reaches disk at most `flush-frequency` + 1 second (plus the write time) after its first unsaved chunk write, whether or not saves or chunk unloads happen. The crash window for an edit is longer: the server hands a chunk to the region file only at its chunk autosave (`auto-save-interval`), unload or a save; see `limitations.md`.
- Each flush writes `<name>.tmp`, forces it, renames it over the region with an atomic move, then syncs the folder so the rename itself survives a host crash. A filesystem that refuses a folder sync logs one WARN and the flush still succeeds.
- Unloading a world flushes whatever is still dirty in its folders and drops the coordinator registration, so unloaded worlds do not leak coordinators.

## Coupled save and unloads

A chunk unloaded shortly before a coupled-save capture is covered by the capture, because it waits for every chunk write in flight: on Folia and CanvasMC Moonrise `NewChunkHolder.unloadStage2` calls `saveChunk(chunk, true, ...)`, which registers its chunk I/O task with `MoonriseRegionFileIO.scheduleSave` synchronously on the region thread, before serialization finishes.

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
- The server keeps its own cache of open regions. While anything still uses a region, there is exactly one copy of it in memory: when the server drops it from its cache it is saved but not closed, and opening it again finds the same copy. A thread that still holds it can go on writing.
- A new region gets a small empty file as soon as it opens, so a lookup never takes it for missing.
- The name of a region file is looked up again right before the server checks that it exists, because a running conversion may have moved it. If a region was converted to `.mca` while it was open, from then on only the server writes to that file.
- `--forceUpgrade` and `--recreateRegionFiles` see each region once, in the format it has.

## Server legs

<!-- TODO(E5): the CanvasMC overlay has only the settings, the commands and the startup conversion so far. -->

Each leg calls the adapter at the same points of the server:

| Point | What the adapter does |
| --- | --- |
| Region lookup, open and eviction | Finds the file in any format, opens it, and saves what leaves the cache outside the lock of the server |
| Chunk write | Takes the chunk as it is, before the server compresses it for `.mca`. An `.mca` region keeps the code of the server |
| Flush and close of a storage | Puts every region of the folder on disk |
| Player save and load | Holds files back during a capture, replaces them with one rename, and reads what is not written yet |
| `save-all`, `save-off`, periodic save | Barrier, time limit and captures |
| Before plugins load | Converts leftover `.mca` files of Linear worlds |
| Start and end of the stop | Holds player files until the last chunks are on disk |

- Every leg uses the same adapter, so a rule changes in one place. `MIXIN-CONTRACT.md` lists the exact methods for the Horizon plugin.
- An `.mca` region uses the unchanged code of the server.
- Only the settings differ per leg; `configuration.md` lists the files.
- Dependencies always point inward: the legs call the adapter and the adapter calls the core, never the reverse.
- What tends to break on a new server version: the region cache (`RegionFileStorage`), the chunk write of Moonrise, `save-all`, the stop sequence, and the region classes that the adapter finds at run time.

## Concurrency rules

- Each file is guarded by short locks that are never held during disk or compression work, so flushes of different files never block each other.
- The whole server shares two bounded pools. There is no thread per file and no pool per folder.
- Work buffers and zstd contexts are reused. Writing a chunk allocates only the compressed chunk that is kept, and a save allocates only the frames that are kept. Everything is on the Java heap.
- Statistics change only when a file is saved or refused, apart from three lock-free counters for cache hits, misses and oversized chunks.
- On every leg, at most one conversion runs per storage folder (the core keeps the claims). A job claims all of its folders (`region/`, `entities/`, `poi/`) or none of them, and a second `--execute` on a busy folder is rejected with `conversion already running for <folder>` before any job is queued. Jobs for different folders run at the same time.
