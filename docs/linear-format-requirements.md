# Linear format requirements: read V1 / V2 / V3 / B_LINEAR / PUMPKIN, write V3

Status: normative for the Kotlin core (`core/`). Five layouts are read, and
only V3 is written. Sources: DivineMC
`region/linear/` (cloned 2026-10-02, sparse) and Pumpkin
`crates/pumpkin-world/src/chunk/format/linear.rs` (cloned 2026-10-02,
sparse). All integers big-endian everywhere.

Shared magic: `0xC3FF13183CCA9D9A` (`C3 FF 13 18 3C CA 9D 9A`), 8-byte footer
repeats the header magic on every `.linear` layout. B_LINEAR has its own.

A chunk has the index `x + z * 32` inside its region, with x and z from 0 to
31. This is the "slot order" below.

## 1. On-disk layouts (normative)

### 1.1 V1: single zstd blob. Header 32 B, wires 1 and 2 (alias), read only

| off | size | field |
|---|---|---|
| 0 | 8 | `long SUPERBLOCK` |
| 8 | 1 | `byte version` (1 or 2) |
| 9 | 8 | `long timestamp` (seconds, widened) |
| 17 | 1 | `byte compressionLevel` (ignored on read) |
| 18 | 2 | `short chunkCount` (non-empty, <= 1024) |
| 20 | 4 | `int dataCount` = compressed length |
| 24 | 8 | `long 0` reserved |
| 32 | dataCount | one zstd frame (checksum) |
| 32+dataCount | 8 | `SUPERBLOCK` footer |

Payload: table `1024 x (int uncompressedSize + int timestamp)`, then
concatenated raw chunk bytes in slot order (absent slots contribute 0
bytes). No bytes may follow the last chunk. Hash: none (zstd checksum
only). DivineMC `parse` does NOT validate the footer value and resets
timestamps to now; we preserve stored timestamps (documented divergence)
and validate the footer.

### 1.2 V2: bucketed, wire 3, read only. Header 155 B + features

`8 magic + 1 ver(3) + 8 timestamp + 1 grid + 4 regionX + 4 regionZ +
128 bitmap + features`, where features = repeats of
`[u8 nameLen][name][u32 value]`, terminated by `0x00` (empty = 1 byte).
Bitmap is MSB-first: `bit j of byte i = (b >> (7-j)) & 1`. No hash covers
it, so it is skipped on read: a wrong bit would make a stored chunk look
absent. Whether a chunk is there is decided by its bucket. Timestamp and
region position are not used either.

Table: `grid x grid` entries of 13 B: `int bucketSize` (0 = absent) +
`byte bucketCompressionLevel` + `long bucketHash` (XXH64 seed 0 over the
**compressed** bucket bytes, 0 when absent).

Bucket body: one zstd frame per bucket; decompressed stream is a
sequence over the bucket's slots: present =
`int (len+8)` + `long timestamp` + `len` NBT bytes; absent =
`int 0` + `long timestamp` (12 B slot header; the reader must consume
the timestamp even for absent slots).

Bucket and slot order run along z first. With `side = 32 / grid`, slot `s`
of bucket `b` is the chunk `x = b / grid * side + s / side`,
`z = b % grid * side + s % side`.

Footer 8 B `SUPERBLOCK`, validated. Hash mismatch aborts (fail high).

### 1.3 V3: bucketed, wire 4, read and write. Header 10 B

`8 magic + 1 ver(4) + 1 grid`. No timestamp, coords, bitmap, or
features. Table: `grid x grid` entries of 12 B: `int bucketSize` +
`long bucketHash` (same XXH64). Bucket bodies and footer identical to
V2, and so is the order of buckets and slots. The level is a write-time
choice only and is not stored.

How the core writes it:

- A new region, and one that comes from V1, Pumpkin or B_LINEAR, gets a
  grid of 8x8 buckets with 4x4 chunks each. Header and table take 778 B.
- A region read from V2 or V3 keeps its grid, whichever it is.
- A bucket without chunks has size 0, hash 0 and no frame, so the times of
  its slots are lost. An absent slot in any other bucket keeps its time.
- Frames are compressed at the configured level, with the zstd checksum on.
- A frame that did not change is written again byte for byte, also when it
  came from a V2 file.
- The same chunks, times, level and library versions give the same bytes:
  the header has no clock value.
- A region that never had a chunk gets no file. One whose chunks were all
  deleted keeps a file without frames.

### 1.4 PUMPKIN: bucketed, wire 2, `.linear` extension, read only

Superblock 26 B: `8 magic + 1 ver(2) + 8 newest-timestamp +
1 grid + 4 regionX + 4 regionZ`. Then 128 B bitmap (**LSB-first**:
`bit = i % 8`, the opposite of V2), features in the same
`[u8 len][key][u32 val] 0x00`-terminated encoding, both skipped on read, table
`grid x grid` of 13 B (`u32 size` + `i8 level`, always 1, ignored on
read + `u64 xxhash` seed 0), one `ruzstd Fastest` frame per bucket,
footer 8 B validated.

Bucket body differs from V2/V3 in one field: slots are
`u32 size` + `u64 timestamp` + `size` NBT bytes, i.e. the stored length
is the raw NBT length (**not** len+8). Absent slots are `u32 0` (+ 8 B
timestamp). Buckets and slots run along x first, the opposite of V2/V3:
with `side = 32 / grid`, slot `s` of bucket `b` is the chunk
`x = b % grid * side + s % side`, `z = b / grid * side + s / side`.
Hash mismatch skips the bucket and continues upstream; we fail high
instead (documented divergence). A time that does not fit in 31 bits is
read as the largest one that does.

### 1.5 B_LINEAR: master and swap, read only

A region is a `.b_linear` master, a `.b_linear.swp` swap that a crash can
leave beside it, or both. Reading changes neither file.

Both hold each chunk in an **envelope**: `int payloadLength` +
`long timeMillis` + `int hash` + payload. The hash is xxHash32 of the
payload with the seed of the file. The time is divided by 1000, rounding
down.

Master: 18 B header (`8 magic 0xFFFFDFF7EDDAFD97` + `1 ver(2)` + 9 B that
are ignored), then one zstd stream with 1024 times `int length` + envelope
in slot order, where length 0 means absent. The seed is `0x0721`; a master
left by a crash can have the seed of its swap, so both are tried.

Swap: `8 magic 0x0001145141919810` + `1 ver(2)` + `int seed` at offset 9,
then from offset 21 a table of 1024 times `long offset` + `long size` +
`byte live`. A sector is `int unpackedLength` + one LZ4 block with the
envelope. A sector that is not live says nothing about its chunk: it was
deleted or never saved, so the copy in the master stays.

| Master | Sector in the swap | Chunk that is read |
|---|---|---|
| readable | none, or the swap header is unreadable | the one of the master |
| readable | valid block and hash | the one with the newer time; the swap when equal |
| readable | damaged | the one of the master; an error if it has none |
| unreadable | at least one valid in the file | the ones of the swap; the master is copied to `linear-conflicts/` |
| unreadable | no valid one | the region does not open |
| absent | at least one valid | the ones of the swap |

A valid sector equal to the chunk that the master has at another position,
and that the swap has only once, counts as damaged. Older versions could
leave this after a crash while the swap was being compacted.

## 2. Functional requirements

- FR1: read all five layouts on every supported leg (Folia 26.3,
  CanvasMC 26.3, Horizon 26.1-26.3).
- FR2: write only V3, with the rules of section 1.3, always as
  `tmp + fsync + atomic move + folder fsync`.
- FR3: opening and reading never change a file. The first save after a
  change rewrites an older layout as V3. `/linear convert` does it without
  a change, and its targets are V3 and `.mca` only.
- FR4: self-aware detection. The extension routes `.mca` and `.b_linear`;
  every `.linear` file is identified by full validation (section 4).
  Payload bytes are never reinterpreted across layouts.
- FR5: a rewrite preserves the payload bytes and the time of every chunk.
  Chunks over 500 MiB are rejected. `len+8` (V2, V3) and raw `len`
  (Pumpkin) are handled per layout, never guessed.
- FR6: a hash mismatch refuses the file in all bucketed layouts. No silent
  bucket skip.
- FR7: before a B_LINEAR region is replaced, the new `.linear` file is read
  back and must have every chunk with the same content. If any part of the
  old files was damaged, they stay.
- FR8: before a Pumpkin file is replaced, it is copied to
  `linear-legacy/<region|entities|poi>/` beside the storage folder. Nothing
  can write that layout any more, so the copy is the only way back.

## 3. Non-functional requirements

- NFR1 (perf): opening a V2 or V3 file unpacks no bucket. Reading a chunk
  unpacks only its bucket, and a save compresses only the buckets that
  changed.
- NFR2 (safety): the limits apply to all readers: 1 GiB per file and per
  unpacked bucket, 500 MiB per chunk. The size that a frame declares is only
  a hint.
- NFR3 (durability): after a crash at any point, a region file is the old
  one or the new one.
- NFR4 (compat): V3 output stays readable by the last Java version, with
  equal chunks and times. Bytes of compressed frames are not compared,
  because they change with the zstd version.

## 4. Detection algorithm (normative)

The version byte selects the candidates. Each one is validated, not guessed
from single fields:

| Version byte | Candidates |
|---|---|
| 1 | V1 |
| 2 | V1 and PUMPKIN, both always tried |
| 3 | V2 |
| 4 | V3 |
| other | none, error |

1. V1: magic + `chunkCount <= 1024` + `fileLength == 32 + dataCount + 8` +
   footer magic.
2. V2 and V3: magic + grid is 1, 2, 4, 8, 16 or 32 + features end within 64
   entries and 4 KiB (V2) + the frame sizes add up to the exact file length +
   footer magic + the hash of every frame.
3. PUMPKIN: the same as V2, and `regionX/Z` **equal the `r.X.Z` filename
   coordinates**.

Exactly one candidate must validate. Zero is a corrupt-file error with the
reason of each candidate. Two is an ambiguous-layout error. Neither case may
fall through into another reader.

A dry run and the choice of files for a conversion need only the layout.
They read the start and the end of the file, and read it whole only when it
may be Pumpkin.

## 5. Rules for the code

- R1: V2, V3 and PUMPKIN share one reader that is described by parameters:
  bytes added to the stored length, bucket order, long or short header,
  strict position and time. V1 and B_LINEAR have a reader each.
- R2: there is one writer.
- R3: the reader never uses the V2 or Pumpkin bitmap to decide whether a
  chunk exists.
- R4: every layout has golden files in `core/src/test/resources/golden/`,
  with the checksum of every chunk.
- R5: divergences from upstream are documented here, not just in code.

## 6. Divergences from upstream

- Features are capped at 64 entries and 4 KiB, their names are not
  validated, and bytes after the footer are rejected.
- Timestamps are preserved, a wrong hash refuses the file, and every write
  is synced.
- Empty buckets are left out of V3 files, as DivineMC does.
