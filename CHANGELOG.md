# Changelog

Headings are release tags. The older tags `v1.0.0` through `v1.1.3` stay
exactly as they were, with no aliases and no moves. From v1.1.4 on, releases use
the `vX.Y.Z-release.N` form, starting with `v1.1.4-release.1`. Each release
attaches one jar per matrix leg, named
`linearmc-<server>-<mcversion>-<project>+build.<N>.jar`
(e.g. `linearmc-folia-26.3-2.0.0+build.30.jar`). The Horizon plugin ships
one universal jar for Paper/Folia/CanvasMC 26.1-26.3 as
`linearmc-horizon-26.1-26.3-<project>+build.<N>.jar`, built against the
oldest bundle with `api-version: 26.1`.

## v2.0.0-release.1

<!-- Draft. TODO: set the date when the tag is made. TODO(E5): the CanvasMC fork does not use the adapter for storage and saving yet; every point about "every leg" needs it. -->

LinearMC is rewritten in Kotlin. One core and one adapter serve the three
legs, which keep only short calls inside the server classes. Worlds and
configuration files work as they are. `docs/upgrade-kotlin.md` says what is
rewritten, how to make a backup first and how to go back.

### Matrix
- Folia fork 26.3: `ver/26.3.x` at `4e39ccda`, build #30. Unchanged.
- CanvasMC 26.3: build #1060 (`7b8da22c`). Unchanged.
- Horizon 1.0.0: unchanged (stable #90, Paper/Folia/CanvasMC 26.1-26.3).

### Changed
- `.linear` files are always written as V3 with a grid of 8. V1, V2, V3,
  Pumpkin, B_LINEAR and `.mca` files are read. An older Linear file is
  rewritten as V3 the first time one of its chunks changes, and never by
  reading it.
- A save compresses only the groups of 16 chunks that changed, and opening a
  region unpacks only the group that is read. The whole file is still written
  each time, so a crash leaves the old file or the new one.
- The Horizon plugin takes a chunk before the server compresses it for `.mca`.
  It used to unpack that and compress it again.
- Open regions are kept in the Java heap instead of memory outside it. Check
  `-Xmx`.
- During `stop`, player files wait for the last chunks while
  `coupled-save.enabled` is on. They were written before.
- `save-all flush` keeps players behind their chunks also when
  `coupled-save.enabled` is off.
- `/linearstats` has a new, shorter panel.
- Without `--level`, `/linear convert` uses the level of the world.
- Horizon: an empty `format:` under `worlds:` means ANVIL with a warning, as
  everywhere else. It used to mean the format of the server.

### Removed
- Writing V1, V2, Pumpkin and B_LINEAR. `format: B_LINEAR` loads with a
  warning and means LINEAR.
- `/linear convert --to v1|v2|v3|blinear|pumpkin`, `--to-blinear` and
  `--grid` are refused with a message that names `--to linear`.
- `linear.implementation`, `linear.grid-size`, `linear.compression-workers`,
  `linear.long-distance-matching`, `-Dlinearmc.implementation` and
  `-Dlinearmc.grid-size` do nothing. One log line names the ones it found.

### Fixed
- A conversion never deletes a readable region file unless another file has
  the same chunks. It used to compare only the number of chunks.
- While anything uses a region, there is one copy of it in memory. A region
  dropped from the cache and opened again could be read from the old file, and
  a chunk write that met the closed region was lost.
  <!-- TODO(stoploss-smoke.sh, eviction-smoke.sh and newregion-smoke.sh with a cache of 4, on every host) -->
- A `.b_linear.swp` without its `.b_linear` is found and becomes a `.linear`
  file.
- When a chunk is in a `.b_linear` and in its `.swp`, the newer one is used. A
  damaged copy in the `.swp` is replaced by the one in the `.b_linear`.

### For plugin authors
- `getTotals()` of the flush events returns `LinearStats.FolderSnapshot`
  instead of a type of the old core.
- In `LinearStats`, the numbers of reads and writes and the averages are
  always 0.

### Dependencies
- The Horizon plugin jar has `at.yawk.lz4:lz4-java` 1.10.1 instead of
  `org.lz4:lz4-java` 1.8.0 (CVE-2025-12183, CVE-2025-66566). The forks use the
  LZ4 of Minecraft, as before.
- New: the Kotlin library 2.5.0, inside our jar under another package name.

## Unreleased

Fixes for paths that could lose or roll back chunks, on every leg unless
noted. No new command, permission or config key.

### B_LINEAR
- After a crash between the `.swp` write and the master write, the next open
  read the newer chunks but a clean close deleted them with the `.swp`. The
  open now marks the region for a flush.
- On open, the newer of the master and `.swp` copies of a chunk is used. An
  old `.swp` beside a newer master no longer rolls chunks back.
- A `.swp` sector whose payload hash is wrong is repaired from the master.
  If the master has no copy, the `.swp` is copied to `linear-conflicts/`
  before the open drops the chunk.
- A compacted `.swp` is moved into place with its final sector table. A crash
  right after the move could leave chunks at the wrong coordinates.
- A master flush writes its data in blocks instead of byte by byte.

### Conversion
- Reading a `.b_linear` no longer changes, flushes or deletes its files, so a
  conversion is safe beside a region the server has open.
- A file already at the target path is no longer deleted when it fails
  validation. An unreadable one moves to `linear-conflicts/` with its `.swp`
  and `.mcc` files. A readable one is deleted only when the source holds the
  same chunks; otherwise the pair is FAILED and both files stay.
- A `.b_linear.swp` without its master at the target path follows the same
  rule instead of being overwritten.
- A `.b_linear` source with a damaged chunk that has no other copy is FAILED
  and kept.
- A Linear or B_LINEAR source that changes while it is converted is SKIPPED
  and kept; the next run converts it.
- A zero-length `.b_linear` source is moved to `.corrupt-<ms>`, not deleted.

### Region cache
- A chunk write that had already picked its region failed with
  `LinearRegionFile is closed` when another thread evicted that region first.
  During `stop` the last save of that chunk was lost. The write now waits for
  the close, opens the region again and repeats. Reads and deletes do the same.
- A read that ran while its region closed could report a stored chunk as
  missing, or read memory the close had already freed. The close now waits
  for running reads, and later reads go to the reopened region.
- A background flush that met such a close was logged as failed although the
  close had saved everything. It now waits and reports nothing.
- Folia and CanvasMC forks: a region evicted from the cache and opened again
  before its close ended could load the old file and later overwrite the
  chunks of that close. The open now waits for the close of that region.
- Horizon: a new region evicted before its first flush has no file until its
  close ends. A chunk looked up in that window was taken for missing and
  generated again, and a delete was lost. The lookup now waits for the close.
- Folia and CanvasMC forks: a failed open no longer leaves the evicted region
  unclosed.

### Dependencies
- LZ4 is now `at.yawk.lz4:lz4-java` 1.10.1 instead of `org.lz4:lz4-java` 1.8.0
  (CVE-2025-12183, CVE-2025-66566). Existing files read as before.

### Upgrade notes (behaviour changes)
- Startup conversion now reports FAILED, which stops the server, when a
  `.b_linear.swp` without its master holds chunks that differ from the
  source. Both files stay. Compare them, then move one away and restart.

## v1.4.0-release.2

A companion build of the same patch set on newer upstream builds. No
LinearMC code changed; the patches apply unchanged on both forks.

### Matrix
- Folia fork 26.3: `ver/26.3.x` at `4e39ccda`, build #30 (was #28). Two Paper
  updates: map tracking and unused map data, merchant API fixes, and a crash
  fix for player kicks through the management API.
- CanvasMC 26.3: build #1060 (`7b8da22c`, was #1047). The same Paper updates
  and a Moonrise sync, plus CanvasMC work on packet writes, spawning and
  region ticking, and a fix that keeps scheduled tick priority when regions
  merge. The light engine version goes from 10 to 11, so existing chunks can
  be relit and saved again when they load.
- Horizon 1.0.0: unchanged (stable #90, Paper/Folia/CanvasMC 26.1-26.3).

## v1.4.0-release.1

### Matrix
- Folia fork 26.3: `ver/26.3.x` at `b5c78083`, build #28 (was #26).
- CanvasMC 26.3: build #1047 (`59357cb7`, was #1046).
- Horizon 1.0.0: unchanged (stable #90, Paper/Folia/CanvasMC 26.1-26.3).

### Crash consistency
- `save-all flush` is a real barrier on the Folia and CanvasMC forks and on
  Horizon on every host (Paper, Folia, CanvasMC): it waits for every chunk write still queued and
  every Linear flush already running, an eviction close included (renamed
  and directory synced) and writes
  `<world>/linear-checkpoint/save-all.done` (`id`, `startMs`, `endMs`,
  `regions`, `failed`) before reporting success. The Folia fork registers
  `save-all` again and saves region by region, chunks first, then that
  region's players. Horizon wires it on Paper hosts and, on Folia and
  CanvasMC hosts, runs the forks' region-scheduled barrier (reflective
  region API; on Folia it registers `save-all` too).
- `save-off` pauses the periodic player autosave too, and a `save-off` older
  than the new `linear.save-off-max-duration` (default 120 s, 0 disables)
  turns saving back on with a WARN and an operator broadcast.
- New `linear.durable-player-data` (default true): player `.dat` files are
  replaced with a `.dat_old` hard link and one atomic rename; stats and
  advancements are replaced atomically; no fsync on the tick thread (the
  coupled-save writes are forced and directory-synced off-thread); orphan
  temp files are quarantined at boot; every `.dat_old` fallback logs a WARN.
- New `linear.coupled-save.enabled` (default true) and
  `linear.coupled-save.interval` (default 20 s) on every leg: each region
  saves all its chunks and stages its players' `.dat`, stats and
  advancements in memory; a background thread writes them only after the
  chunk writes in flight have landed and the forced storage flush returned,
  and retries with backoff when that barrier fails. Logout,
  `Player#saveData` and `save-all` use the same order, the periodic player
  autosave is skipped, a player leaving a region (teleport, portal,
  respawn) triggers a capture of the region being left, and a login reads
  a staged save before the file. Within a region, for saves made by the
  periodic capture, logout and `save-all`, a player file is never newer
  than its region's chunks, so a place or deposit right before a crash
  becomes at worst a duplicate. Not covered: region splits, and direct
  writes (`stop`, `Server#savePlayers`, `save-off`, `saveData` called off
  the player's thread); it is not a cross-region transaction
  (`docs/limitations.md`). A failed chunk write withholds staged player
  files until it is retried successfully: WARN at first, ERROR once a
  capture is withheld for 60 s, and `/linear stats` shows
  `coupled-withheld=N` meanwhile.
- Region files: the parent directory is synced after every rename, a
  zero-length `.linear` (or `.b_linear` master) is moved to `.corrupt-<ms>`
  with an ERROR, an unreadable region (or `.b_linear` master, before its
  swap heals it) is copied to `<dimension>/linear-conflicts/` before it can
  regenerate (fixed location, not configurable), and `/linear stats` shows
  `quarantined=N` (zero-length files moved aside: their chunks regenerate)
  and `conflicts=N` (copies kept, original in place) when above 0.

- Coupled save: the barrier counts flush failures only in the folders it
  flushed (`LinearFlushCoordinator.FailureScope`), so a failing folder of
  another world no longer withholds unrelated player files; the per-region
  due check is lock-free (weak concurrent map, no global lock per tick).
- Coupled save covers ANVIL folders too (the forced flush fsyncs every open
  `.mca`); the scope and its ANVIL caveats are logged at enable.
- New `-Dlinearmc.coupled-save.debug=true` debug lines and
  `scripts/coupled-order-check.py`, a live order validator for a running
  local server.
- Smoke scripts: a relative `[work-root]` works, and a run that produced no
  report exits non-zero; `save-barrier-smoke.sh` runs the save-off lease
  phase on the forks too (and takes `JVM_EXTRA`).

### Upgrade notes (behaviour changes)
- `linear.coupled-save.enabled` is on by default: the periodic player
  autosave is replaced by the per-region capture. Set it to `false` to get
  the previous behaviour.
- Backup scripts that hold `save-off` for more than 120 s must raise
  `linear.save-off-max-duration` or set it to 0: the lease turns saving back
  on after 120 s by default.
- Player files are no longer written during `save-off` (the periodic player
  autosave pauses; there is no flag to turn that off). A logout during
  `save-off` still writes the player file.
- On Horizon on Paper, `save-all flush` can hold the tick for up to 20 s
  while it waits; on the forks with `coupled-save.enabled` off, each region
  waits for its own forced flush during `save-all flush`.

## v1.3.0-release.2

A companion build of the same patch set on newer upstream builds. No
LinearMC code changed; the patches apply unchanged on both forks.

### Matrix
- **Folia fork 26.3** moves to `ver/26.3.x` at `eca40f91`, build #26. That
  pulls in 20 upstream Folia fixes, among them region threading fixes, ender
  pearl teleport fixes, player and map autosave fixes, and thread-safe random
  sources.
- **CanvasMC 26.3** moves to build #1046 (`23ea235d`), a Paper upstream update.
- **Horizon 1.0.0** is unchanged and still covers Paper/Folia/CanvasMC 26.1-26.3.

### Docs
- The README and the docs were rewritten to read more plainly. No settings,
  commands or defaults changed.
- `LICENSE` now holds only the GPL-3.0 text, so GitHub detects the license. The
  copyright notice moved to `NOTICE`.

## v1.3.0-release.1

Folia and CanvasMC now ship on the same Minecraft line, 26.3, in one release.

### Matrix
- **Folia fork 26.3** (`ver/26.3.x` at `73378203`, build #8) replaces the
  Folia 26.1.2 fork. All Linear patches were rebased onto Paper `5184e9c0`
  (the same Paper commit as Canvas #1016).
- **CanvasMC 26.3** at build #1016 (`31a7f9ac`).
- **Horizon 1.0.0**: the 26.3 dev bundle moved from `26.3.build.140-beta` to
  `26.3.build.253-stable`. The universal jar still covers Paper/Folia/CanvasMC
  26.1-26.3.

### Fixed: Linear regions not on disk after chunk unload on the forks
The Folia and CanvasMC forks wrote Linear regions only on save or eviction,
so edits in unloaded chunks stayed in memory until the next save. The flush
heartbeat moved from the Horizon plugin into `linear-core`
(`FlushHeartbeat`, thread `linearmc-flush-heartbeat`): every leg now writes a
dirty region within `flush-frequency` + 1 s. No new config keys. Parity
capability `background-flush`.

### Removed
- The Folia 26.1.x fork leg is archived under `versions/servers/removed/26.1.x`.
  Folia 26.1.2 servers keep full Linear support through the Horizon plugin.

### Internal
- The shared flush-unlock patch (`common/minecraft-0011`) is folded into Folia
  `minecraft-0009`, because Paper 26.3 rewrote `RegionFileStorage`. The
  behaviour is unchanged: eviction and close run outside the monitor.

## v1.2.0-release.1

Every leg ships every capability. One approved host exemption: Paper 26.x
stubs `--forceUpgrade` / `--recreateRegionFiles` on every Horizon host, so
they work on the forks only (see `parity/capabilities.yml`).

### Fixed: data loss on the Horizon plugin

A world with existing `.mca` regions switched to LINEAR (or `.linear` regions
after a revert to ANVIL) read those regions as absent and regenerated them:
the host checks `Files.exists` on the region name before any open hook. Names
now resolve existing-first in the core (`LinearStorageProbe.resolveFileName`)
on every leg, and a region being converted keeps serving its source file.
Reproduced with the `v1.1.4-release.1` jar; `scripts/migration-smoke.sh` now
passes on Paper, Folia and Canvas hosts and on both fork jars.

### Fixed: live convert could delete an `.mca` the server held open

A live `/linear convert --execute` away from `.mca` deleted a source the
server's region cache still held open, so later writes to that region were
lost. Every leg now records each `.mca` a region storage opens
(`LinearStorageProbe.hostOpening`); the converter never deletes one and reports
it SKIPPED, and a region converted away between the host's probe and its open
opens the new file.

### Fixed: live `/linear convert` did nothing on the Folia fork

The Folia fork started each job before its quiesce gate, and the core runner
skipped any job that was not still queued, so `--execute` left the job at
`Working 0/0` and converted nothing. The runner now accepts a job its leg
already started. Found by the new live-convert phases of
`scripts/migration-smoke.sh`, which prove the job ran with a control region.

### Fixed: Canvas fork `/linear convert --to-blinear` wrote `.linear`

The Canvas fork ran its own copy of the convert loop, which sent every
forward job to `.linear`. It now runs the core `JobRunner` like Folia and
Horizon, so `--to-blinear` writes `.b_linear` on every leg.

### Leg parity: the Horizon plugin ships every fork feature

Startup auto-conversion before plugins load, LINEAR default, per-world format
and level (`worlds:` in `config.yml`), `/save-all` drain, final stop drain
after the last world save, flush-unlock, flush event
(`io.linearmc.horizon.event.LinearRegionFlushCompletedEvent`), cache/oversize
counters with the oversize gate, broken-symlink halt, and `/linear convert`
over `region/`, `entities/` and `poi/` honouring `-Dlinearmc.compression-level`.
A drop-in install now converts existing worlds on first boot; the boot log says
how to convert back before removing the plugin.

### All legs

- One permission rule (`LinearPermissions.allows`): `/linear` needs any Linear
  node; `/linear stats` accepts `linearstats` or `linear`.
- `implementation` / `grid-size` config keys take effect on the forks; bad
  values warn once and `-Dlinearmc.*` writer overrides are logged.
- A busy storage folder rejects a second `convert --execute` before any job is
  queued (core `FolderClaims`), Folia included.

### Maintenance

`linear-core` suites run in CI; `scripts/parity-check.sh` gates pushes and
tags; CI staging calls `scripts/stage.sh`; `scripts/validate-all.sh` reproduces
CI locally; `AGENTS.md` and `.claude/skills/linearmc-*` guide LLM agents.
`scripts/lint-java.py` (a preflight gate) keeps imports clean on every leg,
including Java files the Folia patches create; this release drops 99 unused
imports and 202 redundant qualified names.

## v1.1.4-release.1

### Supported matrix narrowed, Canvas 26.3 moved to upstream build #1010

The support matrix is now intentionally small: **Folia 26.1.2, CanvasMC 26.3,
and the Horizon plugin for every 26.x line (26.1-26.3)**. CanvasMC 26.1.2 and
26.2 are removed from the active build and test matrix. Their complete legs
and pins are archived byte-for-byte under `versions/servers/removed/`, so the
history remains available without implying support. The v1.1.3 jars for those
lines remain downloadable.

Canvas 26.3 moves from upstream build **#981** (`cc4e7611`) to **#1010**
(`a636063e`, 2026-11-05). The #1010 tree keeps `mcVersion=26.3` and channel
STABLE. Three overlay adapters needed a rebase: `RegionFile` now declares
`write(ChunkPos, ByteBuffer)` as `protected` (the public long-key bridge
remains the contract entry), `SimpleRegionStorage` no longer writes
`info.dfuType()[0]` in its 5-arg constructor, and `RegionFileStorage` moved
its chunk-recovery helpers to `RegionFileRecovery` and removed the
`isChunkData` field. The Linear dispatch follows that shape. Two synthetic
persistence tests now write modern chunk roots (`DataVersion`, `xPos`,
`zPos`) so the recovery coordinate check is exercised as in production.
Release notes and asset names now carry the verified upstream build number.

### XXH64 delegated to OpenHFT

The in-tree `LinearXxHash64` is gone. `LinearHash` delegates to
`net.openhft:zero-allocation-hashing:2026.0` (`LongHashFunction.xx()`, seed
0), which is byte-compatible with the removed implementation: the known
vectors and all bucketed wire-format tests are unchanged. The dependency is
wired into all three staging paths: Folia (`build-hunk.py`), Canvas
(`stage-overlay`), and the Horizon plugin (JiJ). The multi-MB buffers are
hashed through `ByteBufferAccess`, avoiding direct-buffer access failures.

### Horizon stays one generic jar

The shipped plugin compiles against the oldest supported bundle
(`26.1.2.build.74-stable`), declares `api-version: 26.1`, and is tested
against 26.1.2, 26.2 and 26.3 on every push. `HostPlatform` probes the host
family reflectively (Canvas/Folia/Paper) for the enable log; no optional
host class is required for boot. Paper, Folia, CanvasMC and compatible forks
use the same jar.

## v1.1.3

### Direct-memory exhaustion fix (all legs, V1/V2/V3)

Under sustained generation load (~500 chunk I/O/s) every chunk read and
write allocated fresh direct buffers with no deterministic free point, so
allocation outran GC-triggered Cleaner runs until the direct cap
(`MaxDirectMemorySize`, default = Xmx) and all chunk I/O threw
`OutOfMemoryError: Cannot reserve direct buffer memory` (TPS 9–17 at 28%
CPU: an I/O-memory stall, not worldgen math). One core fix heals all legs
(Canvas/Folia vendor core sources at stage time, Horizon embeds via JiJ).

- **Read:** the returned stream now frees its direct buffer on `close()`
  (`net.linear.io.LinearDirect`, `Unsafe.invokeCleaner`, best-effort with GC
  fallback); reads after close fail instead of touching freed memory.
- **Write:** the staging copy moved to the heap (LZ4 compresses heap source
  into a direct destination); only the retained per-slot packed image stays
  off-heap: one direct buffer per slot instead of two.
- **V1 flush:** streams slots into the zstd frame through per-slot heap
  scratch instead of assembling the whole region image in one multi-MB
  direct buffer. V2/V3/Pumpkin flush was already heap-only; all versions
  share the fixed read/write/load paths.
- **Load/close:** the whole-file load buffer and the master body are freed
  after parsing; region close frees the retained packed set (roots are kept
  alongside shared views because the Cleaner API rejects slices).
- **Proof:** new `DirectMemoryTest` (5 tests: close-frees, use-after-close
  guard, single retained buffer, close-frees-retained, 1200-cycle soak for
  V1/V2/V3); all 5 fail pre-fix, all pass post-fix; suite 363 green.

## v1.1.2

### Horizon plugin parity, one jar for 26.1–26.3

The Horizon plugin lagged the server legs: five `config.yml` keys existed
in its template but did nothing, and its internal version sat at `1.0.0`
under `v1.1.x` tags. This release closes the gap and proves every MC line.

- **Wired settings:** `flush-max-threads`, `flush-frequency` (coordinator
  age gate; the heartbeat already followed the file),
  `compression-workers` and `long-distance-matching` now register the same
  live core seams the Canvas leg registers, with the documented defaults
  (1 / 10 / 0 / 0). `crash-on-broken-symlink: false` is honored (forensic
  boot skips the guard); the default `true` still throws fail-closed.
  The flush-completion listener stays no-op: this leg has no event bridge
  to deliver to.
- **Version follows the tag:** the Gradle project version, `paper-plugin.yml`
  and `horizon.plugin.json` stamp `LINEARMC_PROJECT_VERSION` at build time
  (tag builds; local builds keep `1.0.0-SNAPSHOT`).
- **One jar for all MC lines:** the shipped jar builds against the oldest
  bundle (`26.1.2.build.74-stable`, `api-version: 26.1`) and loads on
  26.1–26.3, because the six NMS contact points are identical across those
  bundles (verified by `javap`), and the plugin only uses API present in
  the oldest one. No per-MC assets.
- **Per-bundle proof:** `test.yml` runs the full plugin build + unit suite
  against every pinned bundle (26.1.2, 26.2, 26.3), including a reflection
  patcher check that every mixin selector target exists in that bundle's
  NMS. The unit-test plugin harness is version-proofed too (no
  `JavaPlugin` ctor, whose 26.1/26.2 shape needs a live server).
- **Move-together rule:** new `CONTRIBUTING.md` section requires every
  surface change (commands, config keys, `linear$` seams) to land on all
  legs in the same change; `scripts/preflight.sh` gate `4b` enforces the
  config-key and seam halves mechanically.
- **Known limits:** the `v1.1.0`/`v1.1.1` Horizon assets are unchanged
  history; fork-leg jars in this release are behaviorally identical
  rebuilds (the only core delta is additive config API no fork leg calls).

## v1.1.1

### Sub-package reorganization, zero behavior change (2026-10-14)

Structural maintenance release: every source file is under 1,000 lines and
every `src` package holds at most 5 files. The 3,658-line converter,
1,293-line flush coordinator and 1,123-line buffered region file are now
thin delegating facades over extracted modules (converter 596, coordinator
598, buffered 972). Versions share one abstract base with identical hook
names, each version has its own public decoder and encoder classes, and the
save-format sinks (`LINEAR`/`B_LINEAR`/`ANVIL`) are separated from the
version codecs (`V1`/`V2`/`V3`/Pumpkin). Same wire bytes, same config
defaults, same gameplay as v1.1.0; two internal methods and one constant
widened from package-private to public, no signature changes. One internal
guard added: buffered masters fail fast instead of staging through the
plain-linear render path.

## v1.1.0

### B_LINEAR WAL-at-rest: swap pruned on clean close, staging swept on open

The buffered tier no longer carries a persistent duplicate: clean `close()`
deletes the `.b_linear.swp` sidecar (plus `.tmp`/`.swp.tmp` staging), so
steady state on disk is the master alone and the next open rebuilds swap
state from the master. Crash-window durability is unchanged (swap retained
while open/dirty; open still verifies every sector and repairs torn slots
from the master). Related hygiene: open sweeps killed-flush/compact
`.tmp` siblings (both tiers), the startup preamble sweeps `r.*.tmp` /
`r.*.swp.tmp` / `r.*.pumpkin-tmp`, and finished B_LINEAR converts ship
master-only. Coordinator `flushOne` no longer clears unconditionally: a
file still marked after `flush()` (write raced the snapshot) is requeued
instead of dropped.

Buffered (`B_LINEAR`) region tier, selectable V2/V3 bucketed writer, and a
durability fix for lines whose storage flush/close paths never fire (found
live on Horizon: writes reached the swap but no master was ever written).
Wire-compatible with DivineMC in both directions (their V2/V3 reader opens
our files; our reader opens theirs, verified chunk-for-chunk on real
server-generated regions).

### Five-format system: V1 / V2 / V3 / B_LINEAR / PUMPKIN (2026-10-02)

Pumpkin-server region files are backward compatible: same magic, version
byte and `.linear` extension as our V1, fully auto-detected by structural
try-parse (never byte-17 sniffing), readable, convertible, and writable.
Any-to-any migration (including direct V1→V3 and V1→B_LINEAR) runs only
via explicit `/linear convert --from X --to Y`; startup never rewrites
Pumpkin files. Proven against the real Pumpkin reader/writer, both
directions, chunk-for-chunk on real server bytes.

- **DivineMC-style per-version structure:** new `net.linear.versions`
  package: `Version` (`implementation()`/`version()`/`parse()`/`flush()`,
  stateless shared codecs; IO/locks/coordinator stay in the facade),
  `V1Linear`, `V2Linear`/`V3Linear` over abstract `V2LinearBase`, plus
  `LinearBase.getShared(byte)` as the single wire→implementation map
  (`1,2→V1`, `3→V2`, `4→V3`). `LinearRegionFile` is now a thin facade;
  V1 hot path allocation-identical, full suite green with zero behavior
  change at each step.
- **Pumpkin adapter:** new `PumpkinLinear` (wire 2, 26 B superblock, LSB-first
  bitmap, same features encoding, 13 B table with fixed level 1, raw-len
  slots, dense empty buckets, fixed zstd-1 writes, u64→int32 timestamp
  clamp, fail-high hashes). Transpose vs DivineMC bucket/slot order
  (`bz*grid+bx`, cz-outer) proven against `global_chunk_index`, including
  off-diagonal chunks. Live files stay Pumpkin on flush (preserve, never
  silent rewrite); no `LinearImplementation` member (shares wire 2, resolves
  via detector per R3).
- **Fail-closed auto-detect:** `RegionFormatDetector` fully validates every
  candidate without decompressing (xxhash over compressed bytes, filename
  coords for Pumpkin); zero matches → corrupt error with per-candidate
  reasons, two or more → ambiguous error naming both. No fall-through, ever.
- **Converter 5-format matrix:** explicit `--from/--to/--grid` (`linear` =
  any-`.linear`-layout wildcard, `b_linear` alias completed); Pumpkin
  targets via `tmp+fsync+atomic-move`; same-path `.linear` converts
  pre-swap-validate then atomic-swap (no delete); cross-extension shadows
  escalate FAILED both-kept; validate-then-delete, 3-attempt requeue and
  protection-halt semantics preserved; halt/skip messages name the explicit
  remedy. B_LINEAR startup skips Pumpkin sources (SKIPPED, never queued).
- **Legs:** explicit converts flow through the same quiesce-gated workers
  on Horizon/Canvas/Folia; per-folder single-flight (second `--execute`
  rejected, Folia serializes via singleton executor); counting aligned to
  collection semantics; `targetFormat()==ANVIL` override checks; probe,
  symlink guard, upgrader and DFU paths verified extension-uniform.
- **Proofs:** 342 core + 47 Horizon tests green; real Pumpkin fixture
  embedded (`GOLDEN_PUMPKIN_REAL`, 5 chunks incl. off-diagonal) plus DivineMC
  MSB-bitmap golden assertion; Pumpkin's own linear suite 10/10;
  end-to-end matrix PUMPKIN→V1→V3→V1→B_LINEAR→V1 payload-identical at every
  hop via production entrypoints. Known gap: no live server boot with the
  new core (Horizon/Folia/Canvas server builds unavailable locally).

- **B_LINEAR buffered tier:** new `BufferedLinearRegionFile` (codec):
  `.b_linear` master (18 B header + single checksummed zstd frame of 1024
  inner envelopes) fronted by a persistent `.b_linear.swp` swap (17,429 B
  header: magic, version, xxhash seed, allocator high-water, 1024 x 17 B
  sector entries; per-chunk `[len, timestamp, xxhash32, payload]` envelopes
  inside LZ4 outer frames). Divergences from DivineMC, all deliberate:
  the swap is never `DELETE_ON_CLOSE`, open verifies every sector and
  repairs torn slots from the master (fail-closed when neither copy is
  usable), a failed master replace never deletes the previous master, and
  per-write sync never blocks the caller. Auto-compact above 1 MiB spare
  at 60% fragmentation; tmp-file hygiene plus `Error` re-arm on every
  failure path; close drains until clean (retryable, channel stays open).
- **V2/V3 selectable writer:** new `LinearBucketWriter` plus
  `LinearImplementation` (`V1(2)`/`V2(3)`/`V3(4)`) and `LinearBucketGrid`
  (whitelist 1/2/4/8/16/32, shared index math). `LinearRegionFile` keeps
  its V1 default and reads all versions; `linear.implementation` /
  `linear.grid-size` (global, file then `-Dlinearmc.*` sysprop) select the
  writer. Readers preserve timestamps; V2/V3 files rewrite as V1 only if
  the implementation is set back. Decompression-bomb guard
  (`MAX_IMAGE_BYTES`) enforced identically on all three writers and load.
- **Core reliability:** every core mutation path self-reports to the folder
  coordinator (no write depends on caller-side reporting); flush failure
  re-arms dirty on `Error` as well as `IOException`/`RuntimeException`;
  failed flushes delete their tmp files; single direct load allocation
  capped at 1 GiB; `close()` drains until clean instead of dropping a
  racing write; `LinearFormatOverride` accepts `B_LINEAR`.
- **Converter, union-per-target:** six directions (`MCA/LINEAR/BLINEAR`
  pairs) with `--to-blinear`; each `--to-*` converts every convertible
  non-target file. Swap siblings travel with masters through staging
  moves, source deletes, orphan-shadow cleanup, and attempt cleanup;
  staging coordinator registrations are evicted so quiesce gates never
  trip on ghost folders. Same-coordinates mixed pairs escalate to
  FAILED with both sides kept (never silent drop); alerts name the
  actual source/target extensions. `B_LINEAR` validation (master
  magic/version, 24 B minimum); reverse accepts both linear-family
  sources; header sanity accepts wire 1-4.
- **Config surface:** `format` accepts `B_LINEAR` (exact, case-sensitive);
  new global `linear.implementation` (default V1) and `linear.grid-size`
  (default 8); new `-Dlinearmc.implementation` / `-Dlinearmc.grid-size`
  sysprops with override log lines; unknown-format message now lists all
  three formats. Templates and `docs/configuration.md` updated
  (`docs/concepts.md` gains B_LINEAR/bucket/heartbeat entries,
  `docs/architecture.md` documents V2/V3 read + rewrite semantics).
- **Legs:** triple-read probe (`.mca`, `.linear`, `.b_linear`) and
  linear-family symlink guard on Folia, Canvas (26.1.x, 26.2) and Horizon;
  `BufferedOpener` registered beside every `LinearOpener`; upgrader
  filters, format mappers, and startup conversion route to
  `convertFolderToBuffered` for `B_LINEAR` targets; deterministic
  `probeWriteFormat` (any `.b_linear` wins, else `.linear`); DFU recreate
  mirrors every master move/delete onto its `.swp` sibling.
- **Horizon durability (the live finding):** async Bukkit timers throw
  `UnsupportedOperationException` on region-threaded lines, so the plugin
  runs its flush heartbeat on one daemon thread and force-drains plus
  shuts the shared pool on disable, so clean stops lose nothing even though
  storage `flush()`/`close()` never fire there. Wrapper stream closes
  now normalize payloads (matching direct writes) and self-report;
  family-switch opens probe the other sibling instead of forking a new
  file; temp-asset directories are cleaned on close. Proven live:
  12-master B_LINEAR world, wire-3 grid-4 V2 world, and a 12/12
  `--to-blinear` convert, all chunk-verified with zero errors.
- **Validation:** 298 `linear-core` tests plus 42 Horizon tests green;
  golden V2/V3 fixtures (DivineMC-written) embedded in-repo; mixed-pair,
  truncated-swap, and quiesce-gate regressions covered.

- **Packaging (no behavior change):** the 47 shared Canvas overlay files
  now live once in `versions/servers/common/canvas/` and stage first
  (44 carried byte-identical; `CommandLinear.java`,
  `RegionFileFormat.java`, and the upgrader scan test carry the current
  B_LINEAR feature state, identical on both legs);
  Canvas 26.3 ships under this version (`linearmc-canvas-26.3-1.1.0.jar`,
  pinned to Canvas `main@cc4e7611`, legs keep only seam adapters with
  hub-shadow staging).
  each version leg keeps only its seam adapters (a drifted version shadows
  the hub copy with a loud staging note; see the hub README). Verified
  locally against Canvas main (`cc4e7611`, MC 26.3): full overlay stages,
  `compileJava`/`compileTestJava` clean, `LinearNmsTestSuite` 140/140, ANVIL
  boot → convert reboot (`Startup conversion done`, 12 `.linear` / 0 `.mca`)
  → LINEAR boot, plus a 5-minute B_LINEAR load run (297/297 `.b_linear`,
  81,992 chunks, zero errors, 35 s shutdown drain).

## v1.0.0 - 2026-10-01

Initial release: Linear-format region compression for Folia and Canvas
servers, plus the Horizon plugin for Paper-style servers. Linear is on by
default, leftover Anvil files convert automatically on boot, and live
compression figures are one command away. Built from `versions/26.1.x` at
Folia `62dc0f2` (MC 26.1.2), Java 25.

- **Linear by default:** new worlds default to `region-format.format: LINEAR`
  with `linear.compression-level: 6`. Worlds with an explicit `format: ANVIL`
  keep working untouched (dual-read, ANVIL fail-safes, and the `null → ANVIL`
  fallback are all preserved and tested).
- **Startup auto-conversion:** on boot, before any plugin code runs, worlds
  whose active format resolves to LINEAR convert leftover `.mca` files to
  level-6 `.linear`. Explicit-ANVIL worlds never convert.
- **Conversion pipeline:** per-file CONVERT → VALIDATE → DELETE stages run
  in parallel across files on a bounded pool; per-file order is strict (never
  delete unvalidated). Validation requires target existence, header sanity,
  chunk-count parity, and full payload decompression. Failures re-queue up
  to 3 attempts; exhaustion enters protection mode (descriptive terminal
  alert) and halts the server for inspection. Valid shadows and divergent
  pairs escalate, never auto-delete; crash orphans (`new_*` dirs) are
  cleaned on the next run.
- **Save-drain wiring:** unload passes (`ChunkMap.processUnloads`), explicit
  saves and shutdown (`RegionShutdownThread` post-`stopServer`) drain via
  `flushAllDirty`/`evictAll`, so dirty files at stop persist as `.linear`.
  Periodic drains submit to the shared flush pool without joining, so file
  flushes never stall chunk generation; forced and stop drains keep the
  synchronous barrier and join in-flight batches. Clean shutdown stays
  zero-loss and the crash window is unchanged (up to one `flush-frequency`).
- **Flush core:** shared bounded flush pool behind `flush-max-threads` with a
  caller-participates durability barrier (byte-identical serial path when
  `<= 1`); real age-based flush behind `flush-frequency` (first-dirty age,
  longest-unflushed first; eviction forces, bound pressure ignores age);
  zstd writer `setWorkers` / `setLong` and reader `setLongMax(27)` tuning.
  The level-6 default was chosen after flush-battery testing; the conclusions
  that hold live in `docs/performance.md`.
- **Observability:** `/linearstats` Adventure panel (per-world
  region/poi/entities, human units, dirty bar, level + millis-since, TOTALS)
  with `LinearRegionFlushCompletedEvent` bridge call site and `LinearStats`
  Paper API delegate for plugins. `FolderSnapshot` carries `rawBytes`,
  `compressedBytes`, `flushP50Micros`, `flushP99Micros`,
  `millisSinceLastFlush`.
- **Baseline:** `versions/26.1.x/` layout, `net.linear` namespace, CI matrix
  and scripts. Linear region format in Folia chunk I/O: `LinearRegionFile`
  (v2 writer, v1/v2 reader), LZ4 hot path, whole-region zstd flush,
  checksums, atomic tmp-force-move saves. Dual-read dispatch probes `.mca`
  first, then `.linear`, independently of the configured format.
  `LinearFlushCoordinator`: per-folder bounded dirty set, `MAX_DIRTY = 512`,
  eviction on unload. Config surface: `region-format.format`,
  `compression-level`, `crash-on-broken-symlink`, `flush-frequency`,
  `flush-max-threads`. Three Kaiiju defects fixed rather than ported: the
  `||` dual-read predicate, enum identity in the symlink guard, and the
  spaceless `(mca|linear)` regex (grep-gated against reintroduction).
  Lock-free timing instrumentation (`LongAdder`/`LongAccumulator` only, Anvil
  path byte-identical); `LinearFolderNames` helper. `--forceUpgrade` and
  `--recreateRegionFiles` honour the world format.
- **License:** `LICENSE` (GPL-3.0-only), matching the Paper/Folia/Kaiiju
  lineage.
- **CI:** `build.yml` (tags/releases/dispatch, paperclip + release assets)
  and `test.yml` (every push/PR: static gates, preflight, unit suites,
  config checks); `scripts/preflight.sh` local CI mirror. CI builds on `v*`
  tags and attaches the paperclip jar.
- **Release package:** revert procedure (flag flip, convert back, stock jar
  swap) behind backup, free-space and sha gates; operator notes; config
  templates.
- **Upgrading:** pin `format: ANVIL` on worlds you do NOT want converted
  before first boot, or they convert automatically. Downgrade after
  converting is one-way until re-conversion completes (do not run an older
  jar on converted worlds and expect the new files to be picked up).
