# Performance

What was measured, where there is no gain, and what was not measured.

- Opening a region and saving a few changed chunks take much less CPU than in v1.
- Saving a region where most chunks changed is only a little faster.
- All of this is the storage code alone. No server was running, and no players were connected.

"Old version" is the Java version, v1. "Kotlin version" is v2. V1 and V3 in the tables are the [layouts](concepts.md#formats) of the files.

## Speed of the storage core

Two things save work: only the groups of 16 chunks that changed are compressed, and only the group that is needed is opened.

### Real regions

Three real `.mca` regions with 1,024 chunks each. The table has the median **CPU** time of 9 rounds, in milliseconds: the old version with V1 (its default) → the Kotlin version. Both ran with the libraries that the release ships, on a computer that was busy with other work.

| Operation | Overworld (43.4 MiB unpacked) | Modpack dimension (23.3 MiB) | The End (4.5 MiB) |
| --- | --- | --- | --- |
| Open a region and read 1 chunk | 132.7 → 5.3 | 27.1 → 0.9 | 6.7 → 0.5 |
| Save after 1 changed chunk | 584.5 → 11.7 | 74.5 → 1.3 | 11.7 → 0.8 |
| Save after 32 changed chunks close together | 561.3 → 50.6 | 80.5 → 3.0 | 12.7 → 1.7 |
| Save after 32 changed chunks spread over the region | 531.7 → 163.5 | 77.7 → 25.3 | 14.9 → 6.0 |
| Save after every chunk changed | 578.8 → 411.0 | 81.6 → 65.2 | 11.7 → 11.9 |
| File size, old V1 → V3 | 5.71 → 5.80 MiB | 0.55 → 0.60 MiB | 0.05 → 0.08 MiB |
| Space that the chunks use in the `.mca` | 8.65 MiB | 4.34 MiB | 4.03 MiB |

- A "changed chunk" is a real chunk with 64 bytes changed.
- The last row is an estimate of the `.mca` without unused sectors. A chunk takes at least 4 KiB there, so nearly empty regions save the most.
- The old version here is the core of v1.4 with later data safety fixes that were never released on their own.

### Whole worlds

Two public worlds, converted with the converter of v2 at the default level 6. It read every chunk back and compared it: 843,410 chunks in 3,411 files, no failure. No server was running.

| Files | Hermitcraft 9: `.mca` → V3 | Smaller | CoffeeCraft season 0: `.mca` → V3 | Smaller |
| --- | ---: | ---: | ---: | ---: |
| Overworld | 1,518.5 → 883.6 MiB | 42% | 2,549.4 → 1,237.0 MiB | 51% |
| Nether | 263.2 → 164.3 MiB | 38% | 75.1 → 28.2 MiB | 62% |
| The End | 145.0 → 7.1 MiB | 95% | 380.2 → 18.9 MiB | 95% |
| Entities | 142.9 → 10.5 MiB | 93% | none | |
| Points of interest | 31.7 → 0.6 MiB | 98% | 5.4 → 0.3 MiB | 94% |
| **Total** | **2,101.3 → 1,066.0 MiB** | **49%** | **3,010.1 → 1,284.4 MiB** | **57%** |
| Total, without unused sectors in the `.mca` | 1,891.4 → 1,066.0 MiB | 44% | 2,965.8 → 1,284.4 MiB | 57% |

- Other files of the worlds, such as player data and maps, keep their size and are not counted. Empty `.mca` files are not counted either.
- The saving depends on the world: the denser the chunks, the smaller it is.

### A generated region

One generated region with 1,024 chunks (42.5 MiB before compression), at level 6. The table has the median of 9 rounds, in milliseconds of **elapsed** time, all from one run on one machine. A small test program with a 1 GiB heap used one region at a time, and the files were already in the disk cache.

| Operation | Old version, V1 (its default) | Old version, V3 | Kotlin version, V3 |
| --- | --- | --- | --- |
| Open a region and read 1 chunk | 65.1 | 62.7 | 2.6 |
| Save after 1 changed chunk | 269.1 | 233.9 | 10.3 |
| Save after 32 changed chunks close together | 270.0 | 236.0 | 23.8 |
| Save after 32 changed chunks spread over the region | 271.9 | 236.8 | 87.0 |
| Save after every chunk changed | 268.3 | 232.0 | 208.4 |
| Heap allocated by a full save | 63.5 MiB | 77.3 MiB | 3.8 MiB |
| File size | 3.695 MiB | 3.741 MiB | 3.741 MiB |

## Speed of a chunk write

The server now hands a chunk to the core as it is. Before, the Horizon plugin got it compressed for `.mca`, unpacked it and compressed it again.

The table shows the cost of that detour alone: both columns end in the Kotlin core. It is the median CPU time of 21 rounds on one thread, for 1,024 generated chunks (42.5 MiB) with the classes of Paper 26.1.2. Saving the file is not included.

| `.mca` compression of the server | With the detour | Without it |
| --- | --- | --- |
| deflate (the default) | 963.9 ms | 150.0 ms |
| lz4 | 237.4 ms | 158.7 ms |
| none | 170.7 ms | 152.6 ms |

## Where there is no gain

- **Files in an older layout.** V1, B_LINEAR and Pumpkin files are unpacked whole when they open, and their first save compresses every group. They gain only after that save, or after a conversion. The tables do not cover this case.
- **Full saves.** When most of a region changed, almost all of the time is compression.
- **Reading chunks of a region that is already open.** With the libraries that each version ships, reading all 1,024 chunks took between 20 and 24 ms in both. In the run with the generated region the old version took 49 ms, but that test gave it the newer LZ4 library too.
- **Reading a region again after a pause.** Unpacked chunks that nobody used for about 10 seconds are dropped to save memory. Reading all 1,024 chunks after that took 67.7 ms instead of 20.1 ms.
- **Data written to disk.** A save still writes the whole file, so the amount is the same as before.
- **Disk space.** V3 files are 1 to 2 percent larger than V1 files for full regions, and up to 60 percent larger for nearly empty ones. Those stay far smaller than their `.mca`.

## Memory

Also a generated region (3.74 MiB on disk), with 16 to 64 regions open at once:

| Situation, per open region | Old version | Kotlin version |
| --- | --- | --- |
| One chunk read | 8.1 MiB | 3.9 MiB |
| Every chunk read | 8.1 MiB | 11.8 MiB |
| The same, after the unused chunks were dropped | 8.1 MiB | 3.8 MiB |

The old version kept nearly all of this outside the Java heap. The Kotlin version keeps it **in the heap**, so it counts against `-Xmx`. A server that reads many full regions at the same moment needs more heap than before. How much on a real server was not measured.

## Disk space

These numbers are from before the Kotlin version and were not repeated with it. They compare with `.mca`:

- Typical savings are about thirty to forty-five percent.
- Sparse worlds save the most. The End reached about eighty-eight percent in the best case.
- Dense, heavily built overworld areas save the least, about twenty-eight percent.

## Level choice

- **Level 6 is the default.** It keeps most of the savings without the slow saves of higher levels. It is a compromise, not the smallest output.
- **Levels 12 and above are unsafe on a live server.** In testing with the old version, the shutdown ran out of time and chunks were lost. This was not tested again with the Kotlin version, and a full save costs about the same as before.
- Each step up saves less space than the step before and costs more time.
- Reading never needs the level, so changing it needs no conversion. [Configuration](configuration.md#compression-level) says when existing data gets the new level.

## What was not measured

- The Kotlin version on a running server, with or without players, and lag as players feel it.
- More than three real regions. The level and the grid of 8 were chosen with generated data.
- The time of a shutdown. There is one paired sample, in which Linear took slightly longer than `.mca`. One sample is not enough.
- Runs of several days above the default level. The highest level started cleanly and completed a manual save, no more than that.
- Shared disks, network filesystems and storage shared by several servers.

Judge LinearMC by normal play after the server is warm. The first minutes after a start and the time of a conversion look worse than normal play.
