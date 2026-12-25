# Performance conclusions

This page says what was measured, what was not, and where there is no gain.

## Speed of the storage core

The numbers in this first table are **synthetic**. One generated region with 1,024 chunks (42.5 MiB before compression) was opened, read and saved by a small test program with a 1 GiB heap. No server was running, no players were connected, the files were already in the disk cache, and only one region was used at a time. The table has the median of 9 rounds, in milliseconds of elapsed time, at level 6, all from one run on one machine.

| Operation | Old version, V1 (its default) | Old version, V3 | Kotlin version, V3 |
| --- | --- | --- | --- |
| Open a region and read 1 chunk | 65.1 | 62.7 | 2.6 |
| Save after 1 changed chunk | 269.1 | 233.9 | 10.3 |
| Save after 32 changed chunks close together | 270.0 | 236.0 | 23.8 |
| Save after 32 changed chunks spread over the region | 271.9 | 236.8 | 87.0 |
| Save after every chunk changed | 268.3 | 232.0 | 208.4 |
| Heap allocated by a full save | 63.5 MiB | 77.3 MiB | 3.8 MiB |
| File size | 3.695 MiB | 3.741 MiB | 3.741 MiB |

The gain comes from doing less work: only the buckets that changed are compressed, and only the bucket that is needed is opened.

### Real regions

The same test on three real `.mca` regions with 1,024 chunks each, with the libraries that the release ships, on a computer that was busy with other work. Median **CPU** time in milliseconds of 9 rounds, old version with V1 (its default) against the Kotlin version. The old version is the core of v1.4 with later data safety fixes that were never released on their own.

| Operation | Overworld (43.4 MiB unpacked) | Modpack dimension (23.3 MiB) | The End (4.5 MiB) |
| --- | --- | --- | --- |
| Open a region and read 1 chunk | 132.7 → 5.3 | 27.1 → 0.9 | 6.7 → 0.5 |
| Save after 1 changed chunk | 584.5 → 11.7 | 74.5 → 1.3 | 11.7 → 0.8 |
| Save after 32 changed chunks close together | 561.3 → 50.6 | 80.5 → 3.0 | 12.7 → 1.7 |
| Save after 32 changed chunks spread over the region | 531.7 → 163.5 | 77.7 → 25.3 | 14.9 → 6.0 |
| Save after every chunk changed | 578.8 → 411.0 | 81.6 → 65.2 | 11.7 → 11.9 |
| File size, old V1 → V3 | 5.71 → 5.80 MiB | 0.55 → 0.60 MiB | 0.05 → 0.08 MiB |
| Space that the chunks use in the `.mca` | 8.65 MiB | 4.34 MiB | 4.03 MiB |

A "changed chunk" here is a real chunk with 64 bytes changed. The last row is an estimate of the `.mca` without unused sectors. A chunk takes at least 4 KiB there, so nearly empty regions save the most.

## Speed of a chunk write

On every leg the server now hands a chunk to the core as it is. Before, the Horizon plugin got it compressed for `.mca`, unpacked it and compressed it again. Also synthetic: 1,024 generated chunks (42.5 MiB) with the classes of Paper 26.1.2, median CPU time of 21 rounds on one thread, without the save of the file. Both columns end in the Kotlin core, so the difference is that detour alone.

| `.mca` compression of the server | With the detour | Without it |
| --- | --- | --- |
| deflate (the default) | 963.9 ms | 150.0 ms |
| lz4 | 237.4 ms | 158.7 ms |
| none | 170.7 ms | 152.6 ms |

## Where there is no gain

- **Files in an older layout.** V1, B_LINEAR and Pumpkin files are unpacked whole when they open, and their first save compresses every bucket. They gain only after that first save, or after a conversion. The table does not cover this case.
- **Full saves.** When most of a region changed, almost all of the time is compression, so a full save is only a little faster than before.
- **Reading chunks of a region that is already open.** With the libraries that each version ships, reading all 1,024 chunks took between 20 and 24 ms in both. In the run of the table the old version took 49 ms, but that test gave it the newer LZ4 library too.
- **Reading a region again after a pause.** Unpacked chunks that nobody used for about 10 seconds are dropped to save memory. Reading all 1,024 chunks after that took 67.7 ms instead of 20.1 ms.
- **Data written to disk.** A save still writes the whole file, so that a crash leaves the old file or the new one. The amount written is the same as before.
- **Disk space.** V3 files are 1 to 2 percent larger than V1 files for full regions, and up to 60 percent larger for nearly empty ones, which stay far smaller than their `.mca`.

## Memory

Also synthetic, with the same kind of region (3.74 MiB on disk) and 16 to 64 regions open at once:

| Situation, per open region | Old version | Kotlin version |
| --- | --- | --- |
| One chunk read | 8.1 MiB | 3.9 MiB |
| Every chunk read | 8.1 MiB | 11.8 MiB |
| The same, after the unused chunks were dropped | 8.1 MiB | 3.8 MiB |

The old version kept nearly all of this outside the Java heap. The Kotlin version keeps it **in the heap**, so it counts against `-Xmx`. A server that reads many full regions at the same moment needs more heap than before; how much on a real server was not measured.

## Disk space

- Typical disk savings are about thirty to forty-five percent compared with `.mca`. This was measured before the Kotlin version and was not repeated with it.
- Sparse worlds save the most; the End reached about eighty-eight percent in the best case.
- Dense, heavily built overworld areas save the least, about twenty-eight percent.
- Higher compression levels save more space but take much longer to write. Each step up gains less space and costs more time.

## Level choice

- Level 6 is the shipped default because it keeps most of the savings without the heavy write cost of higher levels. It is a compromise, not the smallest output.
- Levels 12 and above are unsafe on a live server. In testing with the old version, shutdown ran out of time and chunks were lost. This was not tested again with the Kotlin version, and a full save costs about the same as before.
- Reading never needs the level, so changing it needs no conversion. `configuration.md` says when existing data gets the new level.

## What was not measured

- The Kotlin version on a running server, with or without players.
- More than three real regions. The level and the grid of 8 were chosen with synthetic data.
- Lag as players feel it.
- Multi-day runs at high compression levels.
- Shared disks, network filesystems and storage shared by several servers.

Judge a rollout by normal play after warm-up, not by one-time conversion or first-minute numbers.
