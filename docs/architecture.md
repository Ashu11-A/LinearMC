# Architecture

This page is for contributors. It says how the code is split, how a chunk gets to disk, and what must stay true when you change it.

## Overview

LinearMC has three parts:

- **The core** (`core/`, Kotlin) owns the format and every rule. Minecraft is not on its classpath, so a call to server code does not compile. What it needs from a server, such as opening an `.mca` file or listing the chunk writes in flight, comes through small interfaces (`RegionStore`, `AnvilOpener`, `SaveHost`).
- **The adapter** (`adapter/`, Kotlin) implements those interfaces with the classes of the server: region files, `save-all`, player files, the startup conversion, the settings file of the plugin, commands and events. It is compiled once, against the oldest supported server (26.1.2). What only Folia and CanvasMC have, it finds at run time.
- **The legs** are the lines inside server classes that call the adapter: patches in the Folia fork, an overlay in the CanvasMC fork, mixins in the Horizon plugin. They are Java and hold no rules.

Core and adapter ship as one jar, the same for every leg. It has a copy of the Kotlin library under another package name, so no plugin sees it. The Java core of 1.x (`linear-core/`) no longer exists.

```mermaid
flowchart LR
  Leg["server leg: patch, overlay or mixin"] --> Adapter["adapter: region files, saves, commands"]
  Adapter --> Region["core / region: open, read, write, find files"]
  Adapter --> Save["core / save: save-all, player files"]
  Adapter --> Command["core / command: /linear, /linearstats"]
  Adapter --> Config["core / config"]
  Command --> Convert["core / convert: .mca and .linear"]
  Region --> Layout["core / layout: read 5 layouts, write V3"]
  Convert --> Layout
  Region <--> Flush["core / flush: when to save, threads"]
  Save --> Flush
  Config --> Flush
  Layout --> Disk["region files in region / poi / entities"]
```

Every world has three storage folders: `region`, `poi` and `entities`. Each one has its own coordinator, which knows the regions with unsaved changes. All coordinators share the same threads.

## On-disk format

[linear-format-requirements.md](linear-format-requirements.md) has the exact bytes. In short:

- A region file has 32 by 32 chunks. New files are V3: 64 buckets of 16 chunks, one zstd frame per bucket, and a table with the size and hash of each frame.
- V1, V2, V3, Pumpkin and B_LINEAR files are read. The first save after a change writes the region as V3.
- Opening a V2 or V3 file checks the hash of every frame and unpacks none. A bucket is unpacked when one of its chunks is read, or when it has to be saved.
- The bytes that the game hands over come back unchanged on read.
- There are no extra files for big chunks, like the `.mcc` files of Anvil. A chunk over 500 MiB is refused.

## Write path

A write changes only memory. The file is replaced later, by a flush.

1. The chunk is compressed with LZ4, outside any lock.
2. Under a short lock, the new chunk takes its slot and its bucket is marked dirty. From here on, memory has the truth.
3. The first change after a save registers the region with the coordinator of its folder.
4. The flush takes a snapshot of the dirty buckets and clears their marks under the lock. Without the lock, it compresses those buckets and reuses the frames of all others.
5. It writes the whole file to `<name>.tmp`, syncs it, renames it over the region in one atomic step, and syncs the folder. A crash leaves the old file or the new one.
6. If a step fails, the temporary file is deleted, the buckets are dirty again, and the region is registered again.

A write during a flush is safe: it is in the snapshot, or it marks the region dirty for the next flush.

```mermaid
flowchart TB
  W["chunk write"] --> M["kept in memory, compressed"]
  M --> D["bucket dirty, memory has the truth"]
  D --> T{"what starts the flush?"}
  T -->|"old enough"| B["background thread compresses changed buckets"]
  T -->|"forced save or stop"| F["compress now, the caller waits"]
  B --> P["whole file to .tmp, sync, atomic rename, sync folder"]
  F --> P
  P -->|"success"| C["clean"]
  P -->|"failure"| D
```

A file system that refuses to sync a folder gets one warning in the log, and the flush still counts as good.

## Flush coordination

**Background.** `linear-pulse` looks at every folder once per second and hands over those with a region whose first unsaved change is older than `flush-frequency` (10 seconds by default). So a region reaches the disk at most that time plus about one second, plus the write, after the server hands its chunk over. It does not matter whether saves or unloads happen. The crash window of a player's edit is longer, because the server hands a chunk over only at its autosave, at an unload or at a save; see [limitations.md](limitations.md).

**Pressure.** When a folder has more than 512 dirty regions, the oldest are saved early in the background. The writer does not wait.

**Forced flush.** It saves every dirty region of the folder, whatever its age, and waits for the regions that another thread is saving. When it returns, every earlier write is on disk. A region that could not be saved is counted, stays in memory and is tried again.

**`save-all flush`.** It opens a ticket with one task per region of the server, or one task in total on Paper. When every task has ended, the ticket does these steps, and does the later ones even if an earlier one fails:

1. wait for the chunk writes in flight, up to 30 seconds;
2. wait for the player files that are held back;
3. force every storage, `.mca` files included;
4. replace `linear-checkpoint/save-all.done` in the level folder, with the number of failures.

Steps 1 and 2 may take 60 seconds together on Folia and CanvasMC, where a thread of its own waits. On Paper the main thread waits, for 20 seconds at most, because the watchdog stops a server after 60.

**Unloading a world** flushes its folders and drops their coordinators. If a region cannot be saved, the coordinator stays.

**The stop** flushes everything after the last chunk write, and then gives running flushes up to 30 seconds. At compression levels of 12 and above that may not be enough; see [limitations.md](limitations.md).

### Threads

| Thread | Work |
| --- | --- |
| Chunk I/O threads of the server | Compress the chunk with LZ4, change it in memory, open regions and buckets |
| `linear-flush-<n>` | Background saves, one task per folder. `flush-max-threads` sets how many |
| `linear-barrier-<n>` | Help a forced flush, 2 to 4 threads. The caller works too |
| `linear-pulse` | Every second: starts the saves that are due and drops unpacked chunks that nobody used for 10 seconds |
| `linear-coupled-save` | Writes player files after their chunks |
| `linear-save-<id>` | One `save-all flush` |
| `linear-save-lease` | Waits for the end of a `save-off` |
| `linear-convert-<id>`, `linear-convert-<n>` | One conversion job, and its 1 to 4 workers |

A forced flush on one of the first three `linear-` threads could wait for itself, so the core throws an error there. Idle threads of the two pools end after a minute.

## Coupled save and unloads

The rule: a player file is replaced only after the chunks of its capture are on disk. After a crash an item put in a chest can exist twice, but it is never gone.

1. A **capture** runs in the tick of a region (of the whole server on Paper). It saves the chunks of the region and then its players, whose files stay in memory.
2. `linear-coupled-save` waits for the chunk writes that were in flight, forces the storages, and writes the player files.
3. If a step fails, it tries again with growing pauses. A newer save of the same player replaces the one in memory.
4. A player who joins gets the save in memory, which is newer than the file.

The region thread never waits for this. Quitting, `Player#saveData`, `save-all`, leaving a region and the stop use captures too.

A chunk that was unloaded just before a capture is covered. Moonrise registers its write (`NewChunkHolder.unloadStage2` calls `saveChunk`, which calls `MoonriseRegionFileIO.scheduleSave`) as part of the unload, so the write is in flight when the capture looks.

## Reading and coexistence

**Lookup.** For each region the core looks for `.mca`, then `.linear`, then `.b_linear`, and uses the first that exists, whatever format is configured. The format setting only decides what a new region gets, so changing it hides nothing.

**New regions** get a small file without chunks as soon as they open, so no lookup takes them for missing.

**Repairs.** The first time a folder is used, unfinished `.tmp` files of Linear regions are deleted, and a `.b_linear.swp` without its `.b_linear` becomes a `.linear` file.

**From B_LINEAR.** The first save writes a `.linear` file, reads it back and compares it. Only then are the old files deleted; if a part of them was damaged, they stay. If a crash leaves both, `.linear` is in use, and the next start deletes the old one only when the new file has every chunk of it.

**One copy in memory.** The server has its own cache of open regions. A region that leaves the cache is saved but not closed. While anything still uses it, opening it again finds the same copy, so two copies never write to one file. A region whose save failed stays in memory.

**During a conversion** a region can change its file. So the name is looked up again right before the server checks that the file exists. If an open region was converted to `.mca`, only the server writes to that file from then on. An `.mca` that the server has opened is never replaced.

**One conversion per folder.** A job claims `region/`, `entities/` and `poi/` together or not at all. A second one on a busy folder fails with `conversion already running for <folder>`.

**`--forceUpgrade` and `--recreateRegionFiles`** see each region once, in the format it has.

## Server legs

<!-- TODO(E5): the live tests of the CanvasMC fork have not run again on the Kotlin adapter. -->

Every leg calls the adapter at the same points:

| Point | What the adapter does |
| --- | --- |
| Region lookup, open and eviction | Finds the file in any format, opens it, and saves what leaves the cache outside the lock of the server |
| Chunk write | Takes the chunk as NBT, before the server compresses it for `.mca` |
| Flush and close of a storage | Puts every region of the folder on disk |
| Player save and load | Holds files back during a capture, replaces them with one rename, and reads what is not written yet |
| `save-all`, `save-off`, periodic save | Barrier, time limit and captures |
| Before plugins load | Converts leftover `.mca` files of Linear worlds |
| Start and end of the stop | Holds player files until the last chunks are on disk |

- An `.mca` region uses the unchanged code of the server.
- Dependencies point inward: the legs call the adapter, and the adapter calls the core.
- Only the files of the settings differ per leg; see [configuration.md](configuration.md).
- The exact hooks are in [MIXIN-CONTRACT.md](../versions/plugins/horizon/1.0.0/MIXIN-CONTRACT.md) (Horizon), the [Folia README](../versions/servers/26.3/folia/README.md) and [OVERLAY.md](../versions/servers/26.3/canvasmc/OVERLAY.md) (CanvasMC).

A new server version tends to break these first: the region cache (`RegionFileStorage`), the chunk write of Moonrise and its private list of writes, `save-all`, the stop sequence, and the region classes that the adapter finds at run time.

## Concurrency rules

- A lock on the memory of a region is never held during disk or compression work.
- Two bounded pools serve the whole server. There is no thread per file and no pool per folder.
- Work buffers and zstd contexts are reused. A chunk write keeps only the compressed chunk, and a save only the new frames. Everything is on the Java heap.
- Statistics change only when a file is saved or refused, apart from the lock-free counters for cache hits, misses and oversized chunks.
