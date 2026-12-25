# Linear format requirements: read V1 / V2 / V3 / B_LINEAR / PUMPKIN, write V3

This page is the normative specification of the region files. LinearMC reads
five layouts and writes only V3. The code is in
`core/src/main/kotlin/io/linearmc/layout/`.

The layouts come from two projects, both read on 2026-10-02: DivineMC
(`region/linear/`) and Pumpkin
(`crates/pumpkin-world/src/chunk/format/linear.rs`).

Terms used below:

- All integers are big-endian.
- A region has 32 x 32 chunks. The chunk at `x`, `z` (0 to 31 inside the
  region) has the index `x + z * 32`. **Slot order** is the order of this index.
- **Magic** is `0xC3FF13183CCA9D9A`, the bytes `C3 FF 13 18 3C CA 9D 9A`. Every
  `.linear` layout starts with it and repeats it in its last 8 bytes, the
  footer. B_LINEAR has other values.
- Times are in seconds, unless a table says milliseconds.

## 1. On-disk layouts (normative)

### 1.1 V1: single zstd blob. Header 32 B, wires 1 and 2 (alias), read only

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | magic |
| 8 | 1 | version, 1 or 2 |
| 9 | 8 | time, not used |
| 17 | 1 | compression level, not used |
| 18 | 2 | number of chunks that exist, at most 1024 |
| 20 | 4 | `dataCount`, the size of the compressed data |
| 24 | 8 | 0, reserved, not used |
| 32 | `dataCount` | one zstd frame with a checksum |
| 32 + `dataCount` | 8 | footer |

The frame holds a table of 1024 times `int size` + `int time`, and then the
bytes of every chunk in slot order. Size 0 means that the chunk is absent. No
bytes may follow the last chunk. The sizes add up to 1 GiB at most.

The only checksum is the one of zstd. The stored times are kept and the footer
is checked. DivineMC does neither: its `parse` sets every time to now.

### 1.2 V2: bucketed, wire 3, read only. Header 155 B + features

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | magic |
| 8 | 1 | version, 3 |
| 9 | 8 | time, not used |
| 17 | 1 | grid: 1, 2, 4, 8, 16 or 32 |
| 18 | 4 + 4 | region X and Z, not used |
| 26 | 128 | bitmap of the chunks, not used |
| 154 | 1 or more | features, not used |

**Bitmap.** Most significant bit first: bit `j` of byte `i` is
`(b >> (7 - j)) & 1`. No hash covers it, and one wrong bit would make a stored
chunk look absent. So a reader must skip it: the bucket decides whether a chunk
exists.

**Features.** Any number of `[u8 length][name][u32 value]`, ended by one byte
`0x00`. There may be at most 64, and their names and values may take at most
4096 bytes together.

**Table.** `grid x grid` entries of 13 bytes:

| Size | Field |
|---|---|
| 4 | size of the compressed bucket, 0 when it is absent |
| 1 | compression level, not used |
| 8 | XXH64 with seed 0 of the **compressed** bucket, 0 when it is absent |

**Buckets.** One zstd frame per bucket. It unpacks to one entry per slot:

- present: `int (length + 8)` + `long time` + `length` bytes of NBT;
- absent: `int 0` + `long time`. The reader must also consume this time.

A present chunk has at least 1 byte, and no bytes may follow the last slot.

Buckets and slots run along z first. With `side = 32 / grid`, slot `s` of bucket
`b` is the chunk `x = b / grid * side + s / side`,
`z = b % grid * side + s % side`.

**Footer.** The magic, which must be right. A wrong hash refuses the file.

### 1.3 V3: bucketed, wire 4, read and write. Header 10 B

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | magic |
| 8 | 1 | version, 4 |
| 9 | 1 | grid: 1, 2, 4, 8, 16 or 32 |

V3 has no time, position, bitmap or features in its header. Its table has
`grid x grid` entries of 12 bytes: `int size` + `long hash`, with the meaning
they have in V2. Buckets, their order, the order of slots and the footer are
those of V2. The compression level is not stored.

How the core writes it:

- A new region, and one that comes from V1, Pumpkin or B_LINEAR, gets a grid of
  8: 64 buckets of 4 x 4 chunks. Header and table take 778 B.
- A region that was read from V2 or V3 keeps its grid.
- A bucket without chunks has size 0, hash 0 and no frame, so the times of its
  slots are lost. In any other bucket an absent slot keeps its time.
- Frames are compressed at the configured level, with the zstd checksum on.
- A frame that did not change is written again byte for byte, also when it came
  from a V2 file.
- The same chunks, times, level and library versions give the same bytes. The
  header has no clock value.
- When the server opens a new region, it gets a file without frames at once
  (786 B), so no later lookup takes it for missing. A region whose chunks were
  all deleted keeps such a file too.

### 1.4 PUMPKIN: bucketed, wire 2, `.linear` extension, read only

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | magic |
| 8 | 1 | version, 2 |
| 9 | 8 | newest time, not used |
| 17 | 1 | grid: 1, 2, 4, 8, 16 or 32 |
| 18 | 4 + 4 | region X and Z, which must match the file name |
| 26 | 128 | bitmap, not used. **Least significant bit first** (`bit = i % 8`), the opposite of V2 |
| 154 | 1 or more | features, encoded and limited as in V2, not used |

The table is the one of V2. Its level byte is always 1 and is not used. The
frames come from the `Fastest` level of `ruzstd`. The footer must be right.

Buckets differ from V2 and V3 in two ways:

- The stored length is the length of the NBT, **not** `length + 8`. An absent
  slot is `u32 0` + 8 bytes of time.
- Buckets and slots run along x first. With `side = 32 / grid`, slot `s` of
  bucket `b` is the chunk `x = b % grid * side + s % side`,
  `z = b / grid * side + s / side`.

A time that does not fit in 31 bits is read as the largest one that does. A
wrong hash refuses the file; Pumpkin skips the bucket and goes on.

### 1.5 B_LINEAR: master and swap, read only

A region is a `.b_linear` file (the master), a `.b_linear.swp` file (the swap,
which a crash can leave behind), or both. Reading changes neither.

**Envelope.** Both files hold each chunk as `int payloadLength` +
`long timeMillis` + `int hash` + payload. The hash is xxHash32 of the payload
with the seed of the file. The time is divided by 1000 and rounded down. A valid
envelope with an empty payload means that there is no chunk.

**Master.**

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | `0xFFFFDFF7EDDAFD97` |
| 8 | 1 | version, 2 |
| 9 | 9 | not used |
| 18 | rest | one zstd stream |

The stream has 1024 times `int length` + envelope, in slot order. Length 0 means
absent. No bytes may follow the last one. The seed is `0x0721`. A master that a
crash left can have the seed of its swap, so both are tried.

**Swap.**

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | `0x0001145141919810` |
| 8 | 1 | version, 2 |
| 9 | 4 | seed |
| 13 | 8 | not used |
| 21 | 1024 x 17 | table in slot order: `long offset` + `long size` + `byte live` |

A sector is `int unpackedLength` + one LZ4 block that holds the envelope. It
starts after the table and ends inside the file. Only `live = 1` counts. Any
other value says nothing about the chunk, which was deleted or never saved, so
the copy in the master stays.

**Which copy is read.**

| Master | Sector in the swap | Chunk that is read |
|---|---|---|
| readable | none, or the swap header is unreadable | the one of the master |
| readable | valid block and hash | the one with the newer time; the swap when equal |
| readable | damaged | the one of the master; an error if it has none |
| unreadable | at least one valid in the file | the ones of the swap; the master is copied to `linear-conflicts/` |
| unreadable | no valid one | the region does not open |
| absent | at least one valid | the ones of the swap |
| absent | no valid one | the region is absent |

A valid sector counts as damaged when the master has the same chunk at another
position and the swap has it only once. Older versions could leave this after a
crash while the swap was being compacted.

## 2. Functional requirements

- **FR1.** Every supported leg reads all five layouts.
- **FR2.** Only V3 is written, with the rules of section 1.3, always as a
  temporary file, fsync, atomic rename and fsync of the folder.
- **FR3.** Opening and reading never rewrite a region. The first save after a
  change rewrites an older layout as V3. `/linear convert` does it without a
  change, and it writes only V3 and `.mca`. A file of 0 bytes holds no region:
  it is renamed to `<name>.corrupt-<time>`.
- **FR4.** The extension selects `.mca` and `.b_linear`. Every `.linear` file is
  identified by validating it (section 4). The bytes of one layout are never read
  as another.
- **FR5.** A rewrite keeps the bytes and the time of every chunk. A chunk over
  500 MiB is refused. Whether the stored length includes the 8 bytes of the time
  depends on the layout and is never guessed.
- **FR6.** In every bucketed layout a wrong hash refuses the file. No bucket is
  skipped in silence.
- **FR7.** Before a B_LINEAR region is replaced, the new `.linear` file is read
  back and must have every chunk with the same content. If any part of the old
  files was damaged, they stay.
- **FR8.** Before a Pumpkin file is replaced, it is copied to
  `linear-legacy/<region|entities|poi>/` beside the storage folder. Nothing writes
  that layout any more, so the copy is the only way back.

## 3. Non-functional requirements

- **NFR1, speed.** Opening a V2 or V3 file unpacks no bucket. Reading a chunk
  unpacks only its bucket. A save compresses only the buckets that changed.
- **NFR2, limits.** Every reader accepts at most 1 GiB per file, 1 GiB per
  unpacked bucket and 500 MiB per chunk. The size that a zstd frame declares is
  only a hint.
- **NFR3, durability.** After a crash at any point, a region file is the old one
  or the new one.
- **NFR4, compatibility.** The last Java version (v1.4.0) can read V3 files, with
  equal chunks and times. One case is excepted: it refuses a V3 file with grid 1
  and no chunks, because that file has only 30 bytes. Compressed bytes are not
  compared, because they change with the zstd version.

## 4. Detection algorithm (normative)

The version byte selects the candidates:

| Version byte | Candidates |
|---|---|
| 1 | V1 |
| 2 | V1 and PUMPKIN, both always tried |
| 3 | V2 |
| 4 | V3 |
| other | none, which is an error |

A candidate fits when all of its checks pass:

1. **V1:** the magic; at most 1024 chunks;
   `file length == 32 + dataCount + 8`; the footer.
2. **V2 and V3:** the magic; a valid grid; the features end within their limits
   (V2); the frame sizes add up to the exact length of the file; the footer; the
   hash of every frame, which must be 0 for an absent bucket.
3. **PUMPKIN:** the checks of V2, and the region X and Z are **those of the file
   name** `r.X.Z`.

Exactly one candidate must fit. None is a corrupt file, and the error has the
reason of each candidate. Two is an ambiguous file. Neither case may fall through
to another reader.

A dry run and the choice of files for a conversion need only the layout. They
read the start and the end of the file, and the whole file only when it may be
Pumpkin.

## 5. Rules for the code

- **R1.** V2, V3 and PUMPKIN share one reader, described by parameters: bytes
  added to the stored length, order of the buckets, long or short header, strict
  position and time. V1 and B_LINEAR have a reader each.
- **R2.** There is one writer.
- **R3.** No reader uses the bitmap of V2 or Pumpkin to decide whether a chunk
  exists.
- **R4.** Every layout has golden files in `core/src/test/resources/golden/`, with
  the checksum of every chunk.
- **R5.** A divergence from upstream is documented here, not only in the code.

## 6. Divergences from upstream

- The features have limits, their names are not validated, and bytes after the
  footer are refused.
- Times are kept, a wrong hash refuses the file, and every write is synced to
  disk.
- V3 files leave out empty buckets, as DivineMC does.
