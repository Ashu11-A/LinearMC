package net.linear;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import net.jpountz.lz4.LZ4Factory;
import net.linear.config.LinearFileConfig;
import net.linear.config.LinearPolicy;
import net.linear.versions.ChunkSlotTable;
import net.linear.versions.codecs.PumpkinLinear;
import net.linear.versions.RegionFormatDetector;
import net.linear.versions.codecs.V1Linear;
import net.linear.versions.codecs.V2Linear;
import net.linear.versions.codecs.V3Linear;
import net.linear.versions.Version;
import net.linear.versions.VersionWriteParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.linear.bucket.LinearBase;
import net.linear.bucket.LinearBucketReader;
import net.linear.bucket.LinearBucketWriter;
import net.linear.io.DirectoryFsync;
import net.linear.io.LinearDirect;
import net.linear.io.LinearDirectStreams;
import net.linear.probe.LinearBucketGrid;
import net.linear.probe.LinearStorageProbe;

/**
 * Xymb Linear region file (V1/V2/V3 reader, configurable V1/V2/V3 writer) for the Linear Folia fork.
 *
 * <h2>On-disk format (big-endian, identical to the reference {@code linear.py})</h2>
 * <pre>
 *   V1 (wire 1/2) header (32 B): int64 SUPERBLOCK, uint8 VERSION, int64 newestTimestamp,
 *                  int8 compressionLevel, int16 chunkCount, int32 compressedLength,
 *                  int64 reserved(0)
 *   V1 body:       zstd blob (integrity-checked) of [1024 x (int32 size, int32 timestamp)]
 *                  followed by the raw chunk payloads concatenated in slot order
 *   V1 footer (8 B): int64 SUPERBLOCK
 *   V2 (wire 3) / V3 (wire 4): DivineMC bucketed layout, one zstd frame per
 *                  grid bucket with per-bucket xxhash64 (see {@link LinearBucketReader}).
 *                  Read into the same slot tables; flushed in the configured
 *                  write implementation (see {@link #linear$writeImplementation()}).
 * </pre>
 * Chunk payloads are opaque bytes: whatever {@link #write} is given is returned
 * verbatim by {@link #getChunkDataInputStream}. No {@code .mcc} oversized sidecar
 * files are ever created; a single payload larger than {@link #MAX_CHUNK_SIZE} is
 * rejected with an {@link IOException}.
 *
 * <h2>Ownership / concurrency contract</h2>
 * <ul>
 *   <li>No thread-per-file, no background flusher. This class never spawns or
 *       parks threads; the single shared flush pool lives in
 *       {@code LinearFlushCoordinator} (server-wide, bounded
 *       by {@code flush-max-threads}) and calls {@link #flush()} from pool
 *       threads, serialised per-file by {@code flushGuard}.</li>
 *   <li>Two locks, always leaf-ordered, never held across file IO or zstd work:
 *       {@code slotLock} guards the slot tables and the dirty flag in short
 *       critical sections; {@code flushGuard} serialises concurrent
 *       {@link #flush()} calls. Lock order is {@code flushGuard} before
 *       {@code slotLock}; no other nesting exists, so no deadlock is possible.</li>
 *   <li>{@link #write} copies + LZ4-compresses <em>outside</em> the lock, then
 *       swaps the slot reference and marks dirty under the lock. {@link #flush}
 *       snapshots the tables and clears dirty under the lock, then does all
 *       decompress/compress/IO unlocked. A write racing a flush either lands in
 *       the snapshot or re-marks dirty, so no acknowledged write is ever lost.</li>
   *   <li>Durability is owned by the caller (the Moonrise-based storage
 *       layer): it polls {@link #isMarkedToSave()} from its per-world IO threads
 *       and calls {@link #flush()}, which persists via tmp-file + fsync +
 *       atomic move + directory fsync. {@link #clearMarkedToSave()} is an explicit reset for
 *       owner-driven lifecycle handling (e.g. discard after a failed flush and
 *       unload); {@link #flush()} itself clears the flag when it snapshots.</li>
 *   <li>Buffer ownership: {@link #write} copies the caller's remaining bytes
 *       immediately (the caller's buffer may be reused after return, but must
 *       not be mutated concurrently with the call). Reads return a fresh
 *       {@link DataInputStream} per call; the caller owns and must close it.</li>
 * </ul>
 *
 * <h2>GC posture (Spottedleaf rule)</h2>
 * Hot paths keep only the working set off-heap: per-slot LZ4 payloads and
 * file IO use {@link FileChannel} with direct buffers, while per-operation
 * staging (write copy, V1 flush assembly) is heap garbage the collector
 * reclaims without touching the direct-memory cap. Every transient direct
 * buffer has a deterministic free point (stream close, end of load, region
 * close via {@code net.linear.io.LinearDirect}) instead of relying on
 * GC-triggered Cleaner runs, which cannot keep up with generation-speed
 * chunk rates. Region load is a cold path and may allocate transient heap
 * arrays.
 */
public final class LinearRegionFile implements AbstractRegionFile {

    private static final Logger LOGGER = LoggerFactory.getLogger(LinearRegionFile.class);

    /** Magic opening/closing a region file. Also the signed form -4323716122432332390L. */
    private static final long SUPERBLOCK = 0xC3FF13183CCA9D9AL;
    /** Hard cap guarding the single direct load allocation against corrupt lengths. */
    private static final long MAX_REGION_FILE_BYTES = 1024L * 1024L * 1024L;
    /**
     * Hard cap on summed decompressed payloads per region, enforced identically
     * on every write path (V1 image, V2/V3 buckets, buffered master) and on
     * load: a flush must never emit a file its own reader rejects, and no
     * crafted table may turn a small file into a multi-gigabyte staging
     * allocation (decompression-bomb guard).
     *
     * <p>Public so the {@code net.linear.versions} codecs enforce the same
     * single bound.</p>
     */
    public static final long MAX_IMAGE_BYTES = MAX_REGION_FILE_BYTES - 65536L;

    private static final int SLOTS = 32 * 32;
    private static final int HEADER_SIZE = 8 + 1 + 8 + 1 + 2 + 4 + 8; // 32
    private static final int FOOTER_SIZE = 8;

    /** Same bound as vanilla RegionFile: oversized external (.mcc) files are unsupported, so fail loudly instead. */
    public static final int MAX_CHUNK_SIZE = 500 * 1024 * 1024;

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    // Linear: zstd worker/LDM resolution suppliers. The adapter registers live
    // config readers at startup; defaults are inert (0 = serial, LDM off),
    // matching the old null-config fallback. Test overrides win over suppliers.
    private static volatile Integer COMPRESSION_WORKERS_OVERRIDE_FOR_TESTS = null;
    private static volatile Integer LONG_DISTANCE_MATCHING_OVERRIDE_FOR_TESTS = null;
    private static volatile java.util.function.IntSupplier COMPRESSION_WORKERS_SUPPLIER = () -> 0;
    private static volatile java.util.function.IntSupplier LONG_DISTANCE_MATCHING_SUPPLIER = () -> 0;

    /** Adapter wiring: live {@code compression-workers} reader (registered once at startup). */
    public static void linear$setCompressionWorkersSupplier(java.util.function.IntSupplier supplier) {
        COMPRESSION_WORKERS_SUPPLIER = Objects.requireNonNull(supplier, "supplier");
    }

    /** Adapter wiring: live {@code long-distance-matching} reader (registered once at startup). */
    public static void linear$setLongDistanceMatchingSupplier(java.util.function.IntSupplier supplier) {
        LONG_DISTANCE_MATCHING_SUPPLIER = Objects.requireNonNull(supplier, "supplier");
    }

    private final Path file;
    private final int compressionLevel;
    /** Cached parent folder for coordinator reporting (avoids per-op getParent lookups). */
    private final Path parentDir;

    // Linear: lock-free per-file timing groups. Hot updates use
    // LongAdder/LongAccumulator only (no synchronized); add() calls run AFTER
    // unlock/exit in finally blocks and forward to forFolder(parent).
    private final LongAdder readCount = new LongAdder();
    private final LongAdder readTotalMicros = new LongAdder();
    private final LongAccumulator readMaxMicros = new LongAccumulator(Long::max, 0L);
    private final LongAdder writeCount = new LongAdder();
    private final LongAdder writeTotalMicros = new LongAdder();
    private final LongAccumulator writeMaxMicros = new LongAccumulator(Long::max, 0L);
    private final LongAdder flushCount = new LongAdder();
    private final LongAdder flushTotalMicros = new LongAdder();
    private final LongAccumulator flushMaxMicros = new LongAccumulator(Long::max, 0L);
    private final LongAdder loadCount = new LongAdder();
    private final LongAdder loadTotalMicros = new LongAdder();
    private final LongAccumulator loadMaxMicros = new LongAccumulator(Long::max, 0L);

    private final ReentrantLock slotLock = new ReentrantLock();
    private final ReentrantLock flushGuard = new ReentrantLock();

    /** LZ4-compressed payloads, read-only direct slices; null slot == absent chunk. Guarded by slotLock. */
    private final ByteBuffer[] compressed = new ByteBuffer[SLOTS];
    /**
     * Root allocations behind {@link #compressed} (same slot index); the only
     * handles deterministic release accepts (derived views are rejected by
     * the Cleaner API). Guarded by slotLock.
     */
    private final ByteBuffer[] packedRoots = new ByteBuffer[SLOTS];
    /** Uncompressed payload lengths. Guarded by slotLock. */
    private final int[] uncompressedSize = new int[SLOTS];
    /** Per-chunk epoch seconds, preserved across load/flush (never zeroed). Guarded by slotLock. */
    private final int[] timestamps = new int[SLOTS];

    private volatile boolean dirty;
    private volatile boolean closed;
    /** Reads that still decompress a slot outside {@code slotLock}. Guarded by slotLock. */
    private int activeReads;
    /** Signalled when {@link #activeReads} drops to zero. */
    private final Condition readsDone = this.slotLock.newCondition();

    /** On-disk implementation this file writes (read accepts V1/V2/V3 regardless). */
    private final LinearImplementation writeImplementation;
    /** Bucket grid size for V2/V3 writes (ignored for V1). */
    private final int gridSize;
    /**
     * Format detected at open (null when created empty: no file was loaded).
     * Pumpkin-loaded files flush back as Pumpkin (preserve-on-flush); every
     * other format flushes in the configured write implementation.
     */
    private volatile RegionFormatDetector.DetectedFormat detectedFormat;
    /** Bucket grid encoded in a Pumpkin-loaded file (0 unless detected as Pumpkin). */
    private volatile int detectedGrid;

    /**
     * Opens (or creates empty state for) the region file at {@code file}.
     *
     * @param file region file path ({@code r.<x>.<z>.linear})
     * @param compressionLevel zstd level used by {@link #flush()}; clamped to 1..22
     */
    public LinearRegionFile(final Path file, final int compressionLevel) throws IOException {
        this(file, compressionLevel, LinearFileConfig.resolveImplementation(), LinearFileConfig.resolveGridSize());
    }

    /**
     * Opens with an explicit write implementation and grid size.
     *
     * @param file region file path ({@code r.<x>.<z>.linear})
     * @param compressionLevel zstd level used by {@link #flush()}; clamped to 1..22
     * @param writeImplementation V1 (single blob), V2/V3 (bucketed); {@code null} yields V1
     * @param gridSize bucket grid for V2/V3; off-whitelist yields 8
     */
    public LinearRegionFile(final Path file, final int compressionLevel,
            final LinearImplementation writeImplementation, final int gridSize) throws IOException {
        this.file = Objects.requireNonNull(file, "file");
        this.compressionLevel = RegionFileFormat.clampCompressionLevel(compressionLevel);
        this.writeImplementation = writeImplementation != null ? writeImplementation : LinearImplementation.V1;
        this.gridSize = LinearBucketGrid.isValid(gridSize) ? gridSize : LinearPolicy.DEFAULT_GRID_SIZE;
        this.parentDir = file.toAbsolutePath().getParent();
        createParentDirs(file);
        if (Files.isRegularFile(file)) {
            if (Files.size(file) == 0L) {
                // An existing region is never treated as absent silently:
                // keep the empty file aside, say so loudly, count it.
                quarantineEmpty();
            } else {
                try {
                    this.load();
                } catch (final IOException | RuntimeException failed) {
                    preserveConflictCopy(failed);
                    throw failed;
                }
            }
        }
    }

    /** Linear: maps a region file to the folder its conflict copies go to. */
    private static volatile java.util.function.Function<Path, Path> CONFLICTS_FOLDER_RESOLVER =
        LinearRegionFile::defaultConflictsFolder;

    /**
     * Adapter wiring: where copies of region files that failed to open go.
     * The resolver gets the region file path and returns the target folder;
     * {@code null} restores the default
     * ({@code <dimension>/linear-conflicts/<region|entities|poi>}).
     */
    public static void linear$setConflictsFolderResolver(final java.util.function.Function<Path, Path> resolver) {
        CONFLICTS_FOLDER_RESOLVER = resolver != null ? resolver : LinearRegionFile::defaultConflictsFolder;
    }

    /**
     * Default conflicts folder. For a world storage folder
     * ({@code region}, {@code entities}, {@code poi}) it is
     * {@code linear-conflicts/<folder name>} beside that folder, so
     * {@code world/dimensions/minecraft/overworld/region/r.0.0.linear} is
     * copied under {@code world/dimensions/minecraft/overworld/linear-conflicts/region/}:
     * it travels with the world (backups include it) and no region scanner
     * looks inside it. Any other folder (conversion staging, tools) keeps its
     * copies in its own {@code linear-conflicts} subfolder, never outside it.
     */
    public static Path defaultConflictsFolder(final Path regionFile) {
        final Path folder = regionFile.toAbsolutePath().getParent();
        if (folder == null) {
            return Path.of("linear-conflicts");
        }
        final Path dimension = folder.getParent();
        final Path name = folder.getFileName();
        if (dimension != null && name != null
                && net.linear.probe.LinearFolderNames.STORAGE_FOLDERS.contains(name.toString())) {
            return dimension.resolve("linear-conflicts").resolve(name.toString());
        }
        return folder.resolve("linear-conflicts");
    }

    /**
     * A zero-length {@code .linear} has no header, so it is not a valid
     * region of any version: it is the trace of a write that never reached
     * disk (or of an outside tool). Opening it as an empty region would let
     * the next flush replace it without a trace. Instead it is renamed to
     * {@code <name>.corrupt-<epochMs>} beside the original (moved, never
     * deleted), the event is logged at ERROR and counted in
     * {@code /linear stats}, and the region opens empty: the affected chunks
     * regenerate unless the file is restored from a backup.
     */
    private void quarantineEmpty() throws IOException {
        quarantineEmptyFile(this.file, this.parentDir);
    }

    /** Shared by LINEAR and B_LINEAR (master file): see {@link #quarantineEmpty()}. */
    public static void quarantineEmptyFile(final Path file, final Path parentDir) throws IOException {
        final Path target = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
        DirectoryFsync.syncQuietly(parentDir);
        LOGGER.error("Region file {} is empty (0 bytes), so it holds no region data. Moved it to {} and opened the"
            + " region empty: its chunks will regenerate. Restore the region from a backup if it mattered.",
            file, target.getFileName());
        recordQuarantine(parentDir);
    }

    /**
     * Copies the bytes of a region file that failed to open to the
     * conflicts folder, before the failure reaches the server (which may
     * regenerate the chunks and later overwrite the file). The copy name
     * carries the source's mtime and size, so retried opens of the same
     * broken file make one copy, not one per attempt. Best effort: a failed
     * copy is logged and never hides the original failure.
     */
    private void preserveConflictCopy(final Throwable cause) {
        preserveConflictCopyOf(this.file, this.parentDir, cause);
    }

    /** Shared by LINEAR and B_LINEAR (master file): see {@link #preserveConflictCopy(Throwable)}. */
    static void preserveConflictCopyOf(final Path file, final Path parentDir, final Throwable cause) {
        Path tmp = null;
        try {
            final long size = Files.size(file);
            final long mtime = Files.getLastModifiedTime(file).toMillis();
            final Path folder = CONFLICTS_FOLDER_RESOLVER.apply(file);
            final Path target = folder.resolve(file.getFileName() + ".conflict-" + mtime + "-" + size);
            if (Files.exists(target)) {
                return;
            }
            Files.createDirectories(folder);
            tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.copy(file, tmp, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            tmp = null;
            DirectoryFsync.syncQuietly(folder);
            LOGGER.error("Region file {} could not be opened ({}). Copied its bytes to {} before the server"
                + " continues, so they survive a regeneration.", file, cause.getMessage(), target);
            recordConflict(parentDir);
        } catch (IOException | RuntimeException copyFailed) {
            LOGGER.error("Region file {} could not be opened and could not be copied to the conflicts folder",
                file, copyFailed);
        } finally {
            deleteQuietly(tmp);
        }
    }

    /**
     * Moves an unreadable region file to the conflicts folder so a conversion
     * can write a new file in its place. Its {@code .swp} and, for an
     * {@code .mca}, the {@code c.<x>.<z>.mcc} files of its chunks move with it,
     * named {@code <new name>.swp} and {@code <new name>.c.<x>.<z>.mcc}. Same
     * naming as {@link #preserveConflictCopyOf}, plus {@code -<n>} when a name
     * is taken: nothing already in the folder is overwritten. When a move
     * fails, every file goes back to where it was; a file that cannot go back
     * is reported as a suppressed exception of the one thrown.
     *
     * @return the new path of the region file
     */
    public static Path linear$moveToConflicts(final Path file) throws IOException {
        final Path parentDir = file.toAbsolutePath().getParent();
        final Path folder = CONFLICTS_FOLDER_RESOLVER.apply(file);
        final String name = file.getFileName() + ".conflict-" + Files.getLastModifiedTime(file).toMillis()
            + "-" + Files.size(file);
        // Suffix of each moved file, region file last.
        final Map<Path, String> parts = new LinkedHashMap<>();
        final Path swap = file.resolveSibling(file.getFileName() + ".swp");
        if (Files.exists(swap)) {
            parts.put(swap, ".swp");
        }
        final int[] region = LinearStorageProbe.parseRegionCoords(file.getFileName().toString());
        if (region != null && file.getFileName().toString().endsWith(RegionFileFormat.ANVIL_EXTENSION)) {
            for (int i = 0; i < 1024; i++) {
                final String external = "c." + (region[0] * 32 + (i & 31)) + "." + (region[1] * 32 + (i >> 5)) + ".mcc";
                if (Files.exists(file.resolveSibling(external))) {
                    parts.put(file.resolveSibling(external), "." + external);
                }
            }
        }
        parts.put(file, "");
        Files.createDirectories(folder);
        // A failed open may already have copied (and counted) this same file.
        final boolean alreadyCounted = Files.exists(folder.resolve(name));
        String base = name;
        for (int n = 1; anyExists(folder, base, parts.values()); n++) {
            base = name + "-" + n;
        }
        final Deque<Path> moved = new ArrayDeque<>();
        try {
            for (final Map.Entry<Path, String> part : parts.entrySet()) {
                Files.move(part.getKey(), folder.resolve(base + part.getValue()));
                moved.push(part.getKey());
            }
        } catch (final IOException | RuntimeException moveFailed) {
            for (final Path original : moved) {
                try {
                    Files.move(folder.resolve(base + parts.get(original)), original);
                } catch (final IOException | RuntimeException rollbackFailed) {
                    moveFailed.addSuppressed(rollbackFailed);
                }
            }
            throw moveFailed;
        }
        DirectoryFsync.syncQuietly(folder);
        DirectoryFsync.syncQuietly(parentDir);
        final Path target = folder.resolve(base);
        LOGGER.error("Region file {} is unreadable. Moved it to {} ({} file(s)).", file, target, parts.size());
        if (!alreadyCounted) {
            recordConflict(parentDir);
        }
        return target;
    }

    private static boolean anyExists(final Path folder, final String base, final Collection<String> suffixes) {
        for (final String suffix : suffixes) {
            if (Files.exists(folder.resolve(base + suffix))) {
                return true;
            }
        }
        return false;
    }

    private static void recordConflict(final Path parentDir) {
        try {
            if (parentDir != null) {
                LinearFlushCoordinator.forFolder(parentDir).recordConflict();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void recordQuarantine(final Path parentDir) {
        try {
            if (parentDir != null) {
                LinearFlushCoordinator.forFolder(parentDir).recordQuarantine();
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** Write implementation selected at open (V1 unless configured). */
    public LinearImplementation linear$writeImplementation() {
        return this.writeImplementation;
    }

    /** Bucket grid size used for V2/V3 writes. */
    public int linear$gridSize() {
        return this.gridSize;
    }

    /**
     * Format detected at open ({@code null} when created empty and nothing
     * was loaded). Used by tests and the converter's per-file format checks.
     */
    public RegionFormatDetector.DetectedFormat linear$detectedFormat() {
        return this.detectedFormat;
    }

    /** Bucket grid encoded in a Pumpkin-loaded file (0 unless Pumpkin was detected). */
    public int linear$detectedGrid() {
        return this.detectedGrid;
    }

    /**
     * Linear: resolves zstd worker count via the registered supplier
     * (adapter: global {@code region-format.linear.compression-workers},
     * default 0 = serial). Test override wins.
     */
    public static int linear$resolveCompressionWorkers() {
        Integer override = COMPRESSION_WORKERS_OVERRIDE_FOR_TESTS;
        if (override != null) {
            return override;
        }
        try {
            return COMPRESSION_WORKERS_SUPPLIER.getAsInt();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Linear: resolves LDM windowLog via the registered supplier (adapter:
     * global {@code region-format.linear.long-distance-matching}, default
     * 0 = off). Valid 10..27; out-of-range yields 0 (off) without calling
     * setLong (JNI would silently disable anyway). Test override wins.
     */
    public static int linear$resolveLongDistanceMatching() {
        Integer override = LONG_DISTANCE_MATCHING_OVERRIDE_FOR_TESTS;
        if (override != null) {
            return override;
        }
        try {
            return LONG_DISTANCE_MATCHING_SUPPLIER.getAsInt();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Test-only: forces compression-workers (null clears). */
    static void linear$setCompressionWorkersForTests(Integer workers) {
        COMPRESSION_WORKERS_OVERRIDE_FOR_TESTS = workers;
    }

    /** Test-only: forces long-distance-matching windowLog (null clears). */
    static void linear$setLongDistanceMatchingForTests(Integer windowLog) {
        LONG_DISTANCE_MATCHING_OVERRIDE_FOR_TESTS = windowLog;
    }

    /** Test-only: clears both zstd overrides. */
    static void linear$resetZstdForTests() {
        COMPRESSION_WORKERS_OVERRIDE_FOR_TESTS = null;
        LONG_DISTANCE_MATCHING_OVERRIDE_FOR_TESTS = null;
    }

    /**
     * Returns a fresh {@link DataInputStream} over the chunk's payload, or null
     * if the chunk is absent. The stream reads from a direct buffer with no heap
     * copy of the payload; the caller owns it and must close it. Close
     * deterministically frees the direct buffer (no reliance on GC reclamation,
     * which cannot keep up with generation-speed read rates).
     */
    @Override
    public DataInputStream getChunkDataInputStream(final long chunk) throws IOException {
        // Linear: read timing, recorded AFTER unlock/exit.
        final long startNanos = System.nanoTime();
        try {
        final int index = slotIndex(chunk);

        final ByteBuffer src;
        final int size;
        this.slotLock.lock();
        try {
            // Under the lock: close() empties the slots, so a later check
            // would report a stored chunk as absent.
            ensureOpen();
            src = this.compressed[index];
            size = this.uncompressedSize[index];
            if (src == null || size <= 0) {
                return null;
            }
            this.activeReads++;
        } finally {
            this.slotLock.unlock();
        }

        try {
        final ByteBuffer out = ByteBuffer.allocateDirect(size);
        LinearDirect.recordAlloc(size);
        try {
        final ByteBuffer frame = src.duplicate();
        // NB: the fast decompressor returns the input frame length,
        // not dst bytes written; an over/under-run throws out of the call itself.
        final int consumed;
        try {
            consumed = LZ4.fastDecompressor().decompress(frame, frame.position(), out, 0, size);
        } catch (RuntimeException e) {
            throw new IOException("LZ4 decompress failed for chunk " + ChunkKey.format(chunk)
                + " in " + this.file + ": " + e.getMessage(), e);
        }
        if (consumed != frame.remaining()) {
            throw new IOException("LZ4 frame mismatch for chunk " + ChunkKey.format(chunk) + " in " + this.file
                + ": frame is " + frame.remaining() + " bytes, decompressor consumed " + consumed);
        }
        // Absolute-offset LZ4 calls leave positions untouched, so expose
        // exactly the decompressed range instead of flip()ing (which would empty it).
        out.position(size);
        out.flip();
        } catch (final IOException | RuntimeException failed) {
            // Error paths never reach the owning stream: free here so a
            // corrupt chunk cannot strand a direct buffer per failed read.
            LinearDirect.free(out);
            throw failed;
        }
            return new DataInputStream(LinearDirect.wrapOwned(out));
        } finally {
            this.endRead();
        }
        } finally {
            final long micros = (System.nanoTime() - startNanos) / 1000L;
            this.readCount.increment();
            this.readTotalMicros.add(micros);
            this.readMaxMicros.accumulate(micros);
            try {
                if (this.parentDir != null) {
                    LinearFlushCoordinator.forFolder(this.parentDir).recordRead(micros);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * Stages a chunk payload in RAM (LZ4-compressed) and marks the region dirty.
     * The payload is opaque and returned verbatim on read. A zero-length buffer
     * deletes the slot. Persisting is the owner's job via {@link #flush()}.
     *
     * @param chunk packed coordinates (must belong to this region's 32x32)
     * @param buf payload bytes (remaining); copied before return
     */
    @Override
    public void write(final long chunk, final ByteBuffer buf) throws IOException {
        // Linear: write timing, recorded AFTER unlock/exit.
        final long startNanos = System.nanoTime();
        try {
        ensureOpen();
                Objects.requireNonNull(buf, "buf");
        final int index = slotIndex(chunk);
        final int size = buf.remaining();

        if (size <= 0) {
            this.slotLock.lock();
            try {
                ensureOpen();
                this.compressed[index] = null;
                this.packedRoots[index] = null;
                this.uncompressedSize[index] = 0;
                this.timestamps[index] = nowSeconds();
                this.dirty = true;
            } finally {
                this.slotLock.unlock();
            }
            reportDirty();
            return;
        }
        if (size > MAX_CHUNK_SIZE) {
            // Linear: oversize-throw records then rethrows unchanged.
            try {
                if (this.parentDir != null) {
                    LinearFlushCoordinator.forFolder(this.parentDir).recordOversizeReject();
                }
            } catch (RuntimeException ignored) {
            }
            throw new IOException("Chunk " + ChunkKey.format(chunk) + " is " + size + " bytes, exceeds " + MAX_CHUNK_SIZE
                + " in " + this.file + "; oversized .mcc external files are unsupported");
        }

        // Copy + compress outside the lock so the critical section stays tiny.
        // Heap staging: only the compressed image lives off-heap (retained per
        // slot as the working set); the plain staging is heap garbage the
        // collector reclaims without touching the direct-memory cap. LZ4
        // accepts a heap source into a direct destination, so no direct
        // staging buffer is needed here at all.
        final byte[] staging = new byte[size];
        buf.duplicate().get(staging);
        final ByteBuffer plain = ByteBuffer.wrap(staging);
        // Single shared pack path (tight root + recorded): the slot retains
        // only the used prefix, never the worst-case staging.
        final ByteBuffer packed = net.linear.compression.Lz4SlotCodec.pack(plain);
        // View for shared readers; the root is retained alongside because
        // only it can be deterministically freed (slices are rejected).
        final ByteBuffer stored = packed.asReadOnlyBuffer();

        this.slotLock.lock();
        try {
            ensureOpen();
            this.compressed[index] = stored;
            this.packedRoots[index] = packed;
            this.uncompressedSize[index] = size;
            this.timestamps[index] = nowSeconds();
            this.dirty = true;
        } catch (final IOException | RuntimeException failed) {
            // Slot never took ownership (e.g. write racing close): free the
            // staging root here instead of stranding it.
            LinearDirect.free(packed);
            throw failed;
        } finally {
            this.slotLock.unlock();
        }
        reportDirty();
        } finally {
            final long micros = (System.nanoTime() - startNanos) / 1000L;
            this.writeCount.increment();
            this.writeTotalMicros.add(micros);
            this.writeMaxMicros.accumulate(micros);
            try {
                if (this.parentDir != null) {
                    LinearFlushCoordinator.forFolder(this.parentDir).recordWrite(micros);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Returns true if the chunk slot holds a payload. Fail-fast when closed. */
    @Override
    public boolean hasChunk(final long chunk) {
        this.slotLock.lock();
        try {
            if (this.closed) {
                throw new IllegalStateException("LinearRegionFile is closed: " + this.file);
            }
            return this.uncompressedSize[slotIndex(chunk)] > 0;
        } finally {
            this.slotLock.unlock();
        }
    }

    /**
     * Deletes the payload for {@code chunk} (matching {@code RegionFile.clear}).
     * Equivalent to {@code write(chunk, empty)}: slot becomes absent on re-read
     * ({@link #hasChunk} false, {@link #getChunkDataInputStream} null) and the
     * region is marked dirty. Satisfies {@link AbstractRegionFile#clear}.
     */
    @Override
    public void clear(final long chunk) throws IOException {
        this.write(chunk, ByteBuffer.allocate(0));
    }

    /**
     * Persists dirty state via tmp-file + fsync + atomic move (with a
     * non-atomic fallback). No-op when clean. On failure the dirty flag is
     * re-armed (RAM remains the truth) and the exception propagates.
     * A flush that races {@link #close()} waits for it and then throws; when
     * {@link #isMarkedToSave()} is false after that, the close saved everything.
     */
    @Override
    public void flush() throws IOException {
        this.flushGuard.lock();
        try {
            ensureOpen();
            this.doFlush();
        } finally {
            this.flushGuard.unlock();
        }
    }

    /**
     * Joins a flush running on another thread: every flush holds
     * {@code flushGuard} from its snapshot through the rename and the
     * directory fsync, so taking and releasing the guard returns only after
     * that flush is durable (or failed and re-armed dirty). Allocation-free;
     * returns at once when no flush runs. Safe on a closed file.
     */
    @Override
    public void awaitDurable() {
        this.flushGuard.lock();
        this.flushGuard.unlock();
    }

    /** Dirty check for the owning storage layer; leaves the flag set. */
    @Override
    public boolean isMarkedToSave() {
        return this.dirty;
    }

    /** Owner-driven reset of the dirty flag; does not touch slot data. */
    @Override
    public void clearMarkedToSave() {
        this.slotLock.lock();
        try {
            this.dirty = false;
        } finally {
            this.slotLock.unlock();
        }
    }

    /**
     * Linear linearstats: per-file timing view (pull-only, lock-free sums).
     * Zero new storage fields on the storage side; the command aggregates
     * these via the coordinator snapshots(). No Bukkit imports, no threads,
     * no synchronized on the hot path.
     */
    public LinearRegionTimings.LinearRegionStats linear$stats() {
        return new LinearRegionTimings.LinearRegionStats(
            LinearRegionTimings.LinearTimings.of(this.readCount, this.readTotalMicros, this.readMaxMicros),
            LinearRegionTimings.LinearTimings.of(this.writeCount, this.writeTotalMicros, this.writeMaxMicros),
            LinearRegionTimings.LinearTimings.of(this.flushCount, this.flushTotalMicros, this.flushMaxMicros),
            LinearRegionTimings.LinearTimings.of(this.loadCount, this.loadTotalMicros, this.loadMaxMicros));
    }

    /**
     * Flushes dirty state (if any) and closes. No threads are involved, so
     * close only does file IO when there is unsaved work.
     *
     * <p>{@code flushGuard} is held from before {@code closed} is set until the
     * drain ends, so a thread that sees the file closed and takes the guard
     * finds the drain finished. A write either stores its chunk before
     * {@code closed} is set, and the drain persists it, or is rejected with
     * {@link ClosedRegionFileException}.</p>
     */
    @Override
    public void close() throws IOException {
        this.flushGuard.lock();
        try {
            this.drainAndClose();
        } finally {
            this.flushGuard.unlock();
        }
    }

    /** Caller holds {@code flushGuard}. */
    private void drainAndClose() throws IOException {
        this.slotLock.lock();
        try {
            if (this.closed) {
                if (!this.dirty) {
                    return;
                }
                // Previous close() failed after setting closed: retry the drain below.
            } else {
                this.closed = true;
            }
        } finally {
            this.slotLock.unlock();
        }
        // A write that passed ensureOpen before closed was set may re-dirty
        // after the first snapshot; drain until clean so close never drops it.
        // A failed flush re-arms dirty (doFlush) and is retried once below;
        // a second failure propagates with dirty intact (caller inspects).
        // doFlush only throws IOException/RuntimeException; an Error
        // propagates immediately with dirty intact and buffers kept, so a
        // later close can still retry the drain.
        IOException firstIoFailure = null;
        RuntimeException firstRuntimeFailure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                this.doFlush();
            } catch (IOException e) {
                if (firstIoFailure == null) {
                    firstIoFailure = e;
                }
            } catch (RuntimeException e) {
                if (firstRuntimeFailure == null) {
                    firstRuntimeFailure = e;
                }
            }
            this.slotLock.lock();
            boolean stillDirty;
            try {
                stillDirty = this.dirty;
            } finally {
                this.slotLock.unlock();
            }
            if (!stillDirty) {
                freeRetained();
                return;
            }
        }
        this.slotLock.lock();
        try {
            if (this.dirty) {
                if (firstRuntimeFailure != null) {
                    throw firstRuntimeFailure;
                }
                throw firstIoFailure != null ? firstIoFailure
                    : new IOException("Unflushed writes remain on close of " + this.file);
            }
        } finally {
            this.slotLock.unlock();
        }
        if (firstRuntimeFailure != null) {
            throw firstRuntimeFailure;
        }
        if (firstIoFailure != null) {
            throw firstIoFailure;
        }
    }

    // internal

    /**
     * Deterministically frees the retained per-slot packed set. Only called
     * after a successful drain with {@code closed} set (new ops are blocked
     * by {@link #ensureOpen} and the drain held {@code flushGuard}, so no
     * flush snapshot can reference these buffers afterwards). Failed closes
     * keep the buffers so a retry still has the data.
     *
     * <p>Reads take slot views under {@code slotLock} but decompress outside
     * it, so this waits for the reads already past {@link #ensureOpen} (one
     * chunk decompression each; they need no other lock).
     */
    private void freeRetained() {
        this.slotLock.lock();
        try {
            while (this.activeReads > 0) {
                this.readsDone.awaitUninterruptibly();
            }
            for (int i = 0; i < SLOTS; i++) {
                // Only the root is releasable; the view shares its memory and
                // dies with it. Heap views (tests) and absent slots no-op.
                LinearDirect.free(this.packedRoots[i]);
                this.packedRoots[i] = null;
                this.compressed[i] = null;
                this.uncompressedSize[i] = 0;
            }
        } finally {
            this.slotLock.unlock();
        }
    }

    private void endRead() {
        this.slotLock.lock();
        try {
            if (--this.activeReads == 0) {
                this.readsDone.signalAll();
            }
        } finally {
            this.slotLock.unlock();
        }
    }

    private void doFlush() throws IOException {
        // Linear: flush timing, recorded AFTER guard unlock/exit.
        // Clean-no-op records nothing via didIo (close() needs no
        // special case; the guard covers it). The timer starts AFTER
        // flushGuard acquisition so lock contention is not billed as I/O,
        // and only successful flushes enter the coordinator p50/p99 buckets
        // (failures re-mark dirty and retry; see flushOk).
        boolean didIo = false;
        boolean flushOk = false;
        Path tmp = null;
        this.flushGuard.lock();
        final long startNanos = System.nanoTime();
        try {
        try {
            final ChunkSlotTable snapshot = new ChunkSlotTable();
            int chunkCount = 0;
            long newest = 0L;
            long totalRaw = 0L;

            this.slotLock.lock();
            try {
                if (!this.dirty) {
                    return;
                }
                for (int i = 0; i < SLOTS; i++) {
                    snapshot.lz4Payloads[i] = this.compressed[i];
                    snapshot.uncompressedSize[i] = this.uncompressedSize[i];
                    snapshot.timestamps[i] = this.timestamps[i];
                    if (snapshot.uncompressedSize[i] > 0) {
                        chunkCount++;
                        totalRaw += snapshot.uncompressedSize[i];
                        if ((snapshot.timestamps[i] & 0xFFFFFFFFL) > newest) {
                            newest = snapshot.timestamps[i] & 0xFFFFFFFFL;
                        }
                    }
                }
                this.dirty = false;
            } finally {
                this.slotLock.unlock();
            }

            if (chunkCount == 0 && !Files.isRegularFile(this.file)) {
                return; // never persisted and still empty: leave no file behind
            }

            final int[] coords =
                LinearBucketWriter.parseRegionCoordinates(this.file.getFileName().toString());
            // Pumpkin preserve-on-flush: no LinearImplementation exists for Pumpkin, so the
            // configured implementation cannot express it; rewriting Rust-generated files
            // unprompted is the dangerous direction, so a Pumpkin-loaded region keeps
            // round-tripping as Pumpkin (grid + coords preserved). Files created empty
            // (detectedFormat null) stay on the configured path.
            final boolean preservePumpkin =
                this.detectedFormat == RegionFormatDetector.DetectedFormat.PUMPKIN;
            final Version version;
            final VersionWriteParams params;
            if (preservePumpkin) {
                version = PumpkinLinear.shared();
                params = new VersionWriteParams(
                    this.compressionLevel, this.detectedGrid, coords[0], coords[1], newest,
                    linear$resolveCompressionWorkers(), linear$resolveLongDistanceMatching());
                LOGGER.debug("Preserving Pumpkin layout on flush of {} (grid {})",
                    this.file, this.detectedGrid);
            } else {
                version = LinearBase.getShared(this.writeImplementation.version());
                params = new VersionWriteParams(
                    this.compressionLevel, this.gridSize, coords[0], coords[1], newest,
                    linear$resolveCompressionWorkers(), linear$resolveLongDistanceMatching());
            }
            // Pure buffer transform: the version codec renders the whole file
            // image; tmp + fsync + atomic move below are unchanged. File
            // context is re-attached here (codecs carry no path).
            final ByteBuffer image;
            try {
                image = version.flush(snapshot, params);
            } catch (IOException e) {
                throw new IOException(e.getMessage() + " in " + this.file, e);
            }
            final int imageSize = image.remaining();

            tmp = this.file.resolveSibling(this.file.getFileName() + ".tmp");
            createParentDirs(tmp);
            didIo = true; // Past validation: IO follows (validation failures bill nothing).
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
                LinearDirectStreams.writeFully(channel, image);
                channel.force(true);
            }

            try {
                Files.move(tmp, this.file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, this.file, StandardCopyOption.REPLACE_EXISTING);
            }
            // The rename is a directory change: sync the directory so the new
            // name survives a host crash (never fails the flush; see
            // DirectoryFsync). Still under flushGuard, so awaitDurable()
            // returns only after it.
            DirectoryFsync.syncQuietly(this.parentDir);
            // Linear: byte counters (lock-free, no pool re-cut).
            // totalRaw is the summed payload bytes; packed is the compressed
            // body (table + bucket frames for V2/V3, zstd frame for V1),
            // derived from the rendered image. Recorded only on success
            // (after move); failures re-mark dirty and record nothing here.
            final int headerLength;
            if (preservePumpkin) {
                headerLength = PumpkinLinear.headerLength();
            } else if (version.implementation() == LinearImplementation.V2) {
                headerLength = V2Linear.headerLength();
            } else if (version.implementation() == LinearImplementation.V3) {
                headerLength = V3Linear.headerLength();
            } else {
                headerLength = V1Linear.headerLength();
            }
            final long packedForMetrics = (long) imageSize - headerLength - FOOTER_SIZE;
            try {
                if (this.parentDir != null) {
                    LinearFlushCoordinator.forFolder(this.parentDir).recordFlushBytes(totalRaw, packedForMetrics);
                }
            } catch (RuntimeException ignored) {
            }
            flushOk = true;
        } catch (final IOException e) {
            this.markDirty();
            deleteQuietly(tmp);
            throw e;
        } catch (final RuntimeException e) {
            this.markDirty();
            deleteQuietly(tmp);
            throw e;
        } catch (final Error e) {
            // OOM/zstd-native Error must not leave acknowledged writes clean.
            this.markDirty();
            deleteQuietly(tmp);
            throw e;
        } finally {
            this.flushGuard.unlock();
        }
        } finally {
            if (didIo) { // Linear: clean-no-op records nothing.
                final long micros = (System.nanoTime() - startNanos) / 1000L;
                this.flushCount.increment();
                this.flushTotalMicros.add(micros);
                this.flushMaxMicros.accumulate(micros);
                try {
                    if (this.parentDir != null) {
                        LinearFlushCoordinator.forFolder(this.parentDir).recordFlush(micros, flushOk);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private void load() throws IOException {
        // Linear: load timing, recorded AFTER publish unlock/exit.
        final long startNanos = System.nanoTime();
        try {
        // Killed-flush orphan (forced-but-unmoved image): the master is old
        // truth until the move lands, so a sibling .tmp is garbage. The
        // storage layer holds one handle per region file, so no live flush
        // can be authoring this path during open.
        deleteQuietly(this.file.resolveSibling(this.file.getFileName() + ".tmp"));
        final ChunkSlotTable staged = new ChunkSlotTable();
        staged.sourceName = this.file.toString();

        try (FileChannel channel = FileChannel.open(this.file, StandardOpenOption.READ)) {
            final long fileLength = channel.size();
            if (fileLength > MAX_REGION_FILE_BYTES) {
                throw new IOException("Region file too large: " + this.file + " (" + fileLength + " bytes)");
            }
            if (fileLength < (long) HEADER_SIZE + FOOTER_SIZE) {
                throw new IOException("Region file truncated: " + this.file + " (" + fileLength + " bytes)");
            }
            final ByteBuffer raw = ByteBuffer.allocateDirect((int) fileLength);
            LinearDirect.recordAlloc(fileLength);
            LinearDirectStreams.readFully(channel, raw);
            raw.flip();
            try {

            if (raw.getLong(0) != SUPERBLOCK) {
                throw new IOException("Invalid superblock in " + this.file);
            }
            final int[] fileCoords =
                LinearBucketWriter.parseRegionCoordinates(this.file.getFileName().toString());
            final RegionFormatDetector.DetectedFormat detected;
            try {
                detected = RegionFormatDetector.shared().detect(raw, fileCoords[0], fileCoords[1]);
            } catch (IOException e) {
                throw new IOException(e.getMessage() + " in " + this.file, e);
            }
            final Version version;
            switch (detected) {
                case V1:
                    version = V1Linear.shared();
                    break;
                case V2:
                    version = V2Linear.shared();
                    break;
                case V3:
                    version = V3Linear.shared();
                    break;
                case PUMPKIN:
                    version = PumpkinLinear.shared();
                    break;
                default:
                    throw new IOException("Unsupported linear layout " + detected + " in " + this.file);
            }
            // Pure buffer transform: the version codec validates its own
            // magic/version/footer and fills the staged tables. File context
            // is re-attached here (codecs carry no path).
            try {
                version.parse(raw, staged);
            } catch (IOException e) {
                throw new IOException(e.getMessage() + " in " + this.file, e);
            }
            try {
                this.detectedFormat = detected;
                this.detectedGrid = RegionFormatDetector.shared().gridOf(raw, detected);
            } catch (IOException e) {
                throw new IOException(e.getMessage() + " in " + this.file, e);
            }
            final byte wire = raw.get(8);
            final LinearImplementation impl = version.implementation();
            if (detected == RegionFormatDetector.DetectedFormat.PUMPKIN) {
                LOGGER.info("Loaded {} as PUMPKIN; preserving Pumpkin layout on flush (grid {})",
                    this.file, this.detectedGrid);
            } else if (impl == LinearImplementation.V2 || impl == LinearImplementation.V3) {
                // DivineMC bucketed layout: inflated into the V1 slot tables.
                // Next flush rewrites in the configured write implementation.
                LOGGER.info("Loaded {} as {} (wire {}); will rewrite as {} on next flush",
                    this.file, impl, wire & 0xFF, this.writeImplementation);
            }
            } finally {
                // Staged tables hold fresh per-chunk pack() buffers, never
                // slices of raw: the whole-file image is garbage past parse
                // and is freed deterministically (multi-MB per open).
                LinearDirect.free(raw);
            }
        }

        this.slotLock.lock();
        try {
            System.arraycopy(staged.lz4Payloads, 0, this.compressed, 0, SLOTS);
            System.arraycopy(staged.lz4Roots, 0, this.packedRoots, 0, SLOTS);
            System.arraycopy(staged.uncompressedSize, 0, this.uncompressedSize, 0, SLOTS);
            System.arraycopy(staged.timestamps, 0, this.timestamps, 0, SLOTS);
            this.dirty = false;
        } finally {
            this.slotLock.unlock();
        }
        } finally {
            final long micros = (System.nanoTime() - startNanos) / 1000L;
            this.loadCount.increment();
            this.loadTotalMicros.add(micros);
            this.loadMaxMicros.accumulate(micros);
            try {
                if (this.parentDir != null) {
                    LinearFlushCoordinator.forFolder(this.parentDir).recordLoad(micros);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void markDirty() {
        this.slotLock.lock();
        try {
            this.dirty = true;
        } finally {
            this.slotLock.unlock();
        }
    }

    /**
     * Self-reporting: every mutation path reports to the folder coordinator,
     * so no acknowledged write depends on the caller remembering to report.
     * Best-effort (bytes are already staged); idempotent coalescing in the
     * coordinator makes duplicate reports from leg-level call sites harmless.
     */
    private void reportDirty() {
        try {
            if (this.parentDir != null) {
                LinearFlushCoordinator.forFolder(this.parentDir).markDirty(this);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void deleteQuietly(Path tmp) {
        try {
            if (tmp != null) {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private void ensureOpen() throws IOException {
        if (this.closed) {
            throw new ClosedRegionFileException("LinearRegionFile is closed: " + this.file);
        }
    }

    private static int slotIndex(final long chunk) {
        return ChunkKey.slotIndex(chunk);
    }

    private static int nowSeconds() {
        return (int) (System.currentTimeMillis() / 1000L);
    }

    private static void createParentDirs(final Path path) throws IOException {
        final Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }
}
