---
name: linearmc-perf
description: Measure and improve LinearMC performance - flush CPU, compression ratio, allocation and GC on the chunk hot path, memory per open region. Use for benchmarks, profiling, compression-level questions, or any optimization claim.
---

# LinearMC performance

`docs/performance.md` has the results that hold today and what was never measured.

## Ground rules

- No optimization without a number before and after, on the same machine and the same
  world.
- Compare CPU time as well as elapsed time. Other work on the machine changes the
  second one.
- Say whether the data is synthetic. Generated chunks compress differently from real
  ones.
- The safety steps stay on while you measure: hashes on open, fsync, atomic rename.
- The level is 6 by default. Levels of 12 and above are unsafe on a live server.

## Where the time goes

- A full save is almost all zstd. A small save compresses only the dirty buckets, but
  still writes the whole file.
- V1, B_LINEAR and Pumpkin files are unpacked whole at open. Measure them apart from V3.
- Unpacked chunks are dropped after 10 seconds without use, so a benchmark that pauses
  measures another case.
- Open regions use the Java heap. Watch `-Xmx`.

## How to measure

- **Core:** the repository has no benchmark harness. Write one in `proof/` against
  `io.linearmc.region.LinearRegion`, with real region files. Take the median of several
  rounds after warm-up.
- **Allocation:** JFR, `-XX:StartFlightRecording=duration=120s,filename=proof/perf.jfr`.
  Look at the chunk I/O threads and `linear-flush-<n>`.
- **Server:** `scripts/server-smoke.sh <dir> loadgen 120 [horizon] LINEAR`, and the same
  with `ANVIL`. Compare `/linearstats`, disk size and tick time. `EXTRA_JAVA_OPTS` adds
  JVM flags.

`-Dlinearmc.implementation` and `-Dlinearmc.grid-size` do nothing now: only V3 is
written, with a grid of 8 for new files.

## Report

Workload, Minecraft version, leg, level and commit; the number before and after; the
spread over at least 3 runs. A result that holds goes in `docs/performance.md`.
