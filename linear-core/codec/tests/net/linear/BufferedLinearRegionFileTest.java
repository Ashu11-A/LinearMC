package net.linear;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import net.linear.buffered.BufferedMaster;
import net.linear.buffered.BufferedRegionOutput;
import net.linear.buffered.BufferedSwapFile;

/**
 * Buffered-linear tier ({@code .b_linear} + {@code .b_linear.swp}):
 * round-trip, repair-on-open, master import, compaction, guards.
 */
public class BufferedLinearRegionFileTest {

    private static byte[] payload(String seed, int reps) {
        return seed.repeat(reps).getBytes(StandardCharsets.UTF_8);
    }

    private static Path master(Path dir, String name) {
        return dir.resolve(name + RegionFileFormat.B_LINEAR_EXTENSION);
    }

    private static byte[] readAll(BufferedLinearRegionFile region, long chunk) throws Exception {
        DataInputStream in = region.getChunkDataInputStream(chunk);
        assertNotNull(in);
        byte[] back = in.readAllBytes();
        in.close();
        return back;
    }

    @Test
    public void roundTrip() throws Exception {
        Path dir = Files.createTempDirectory("blinear-rt");
        Path file = master(dir, "r.0.0");
        byte[] a = payload("ba", 64);
        byte[] b = payload("bb", 64);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(0, 0), ByteBuffer.wrap(a));
            region.write(ChunkKey.of(31, 31), ByteBuffer.wrap(b));
            region.flush();
        }
        assertTrue(Files.isRegularFile(file));
        // WAL-at-rest prune: clean close leaves the master alone; the swap
        // is rebuilt from the master on the next open.
        assertFalse(Files.isRegularFile(Path.of(file + ".swp")));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(0, 0)));
            assertArrayEquals(b, readAll(region, ChunkKey.of(31, 31)));
            assertNull(region.getChunkDataInputStream(ChunkKey.of(1, 1)));
            assertTrue(region.hasChunk(ChunkKey.of(0, 0)));
        }
    }

    @Test
    public void closePrunesSwapAndStaging() throws Exception {
        Path dir = Files.createTempDirectory("blinear-prune");
        Path file = master(dir, "r.5.5");
        byte[] a = payload("prune-me", 48);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(7, 7), ByteBuffer.wrap(a));
            region.flush();
            // Swap exists while open (primary read store).
            assertTrue(Files.isRegularFile(Path.of(file + ".swp")));
        }
        // Clean close prunes the WAL sidecar and staging tmps: at-rest
        // state is the master alone.
        assertTrue(Files.isRegularFile(file));
        assertFalse(Files.isRegularFile(Path.of(file + ".swp")));
        assertFalse(Files.isRegularFile(Path.of(file + ".tmp")));
        assertFalse(Files.isRegularFile(Path.of(file + ".swp.tmp")));
    }

    @Test
    public void reopenAfterClosePruneServesMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-reopen");
        Path file = master(dir, "r.6.6");
        byte[] a = payload("reopen-me", 40);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(9, 9), ByteBuffer.wrap(a));
            region.flush();
        }
        assertFalse(Files.isRegularFile(Path.of(file + ".swp")));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(9, 9)));
        }
    }

    @Test
    public void swapOnlyStateMarksDirtyAndHeals() throws Exception {
        // Killed before the first master flush: swap holds the only copy, no
        // master exists. Open must report dirty (forcing materialization) and
        // close must NOT prune the sole copy; after flush+close the master
        // exists and the swap is pruned, with payloads intact.
        Path dir = Files.createTempDirectory("blinear-swaponly");
        Path file = master(dir, "r.8.8");
        byte[] a = payload("swap-only-heal", 40);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(11, 11), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        assertTrue(Files.isRegularFile(file));
        Files.delete(file);
        Files.write(Path.of(file + ".swp"), swapSnapshot);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertTrue("swap-only state must report dirty", region.isMarkedToSave());
            assertArrayEquals(a, readAll(region, ChunkKey.of(11, 11)));
            region.flush();
        }
        assertTrue("master must be materialized", Files.isRegularFile(file));
        assertFalse("swap pruned once master exists",
            Files.isRegularFile(Path.of(file + ".swp")));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(11, 11)));
        }
    }

    @Test
    public void swapOnlyHealsOnCloseWithoutExplicitFlush() throws Exception {
        // Same sole-copy setup, but rely on close()'s own drain instead of an
        // explicit flush: proves the auto-flush path preserves the sole copy.
        Path dir = Files.createTempDirectory("blinear-swaponly-close");
        Path file = master(dir, "r.10.10");
        byte[] a = payload("swap-only-close", 40);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(13, 13), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        Files.delete(file);
        Files.write(Path.of(file + ".swp"), swapSnapshot);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertTrue("swap-only state must report dirty", region.isMarkedToSave());
        }
        assertTrue("master must be materialized by close drain", Files.isRegularFile(file));
        assertFalse("swap pruned once master exists",
            Files.isRegularFile(Path.of(file + ".swp")));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(13, 13)));
        }
    }

    @Test
    public void emptyHuskLeavesNoFiles() throws Exception {
        // Neither master nor live data ever existed: open must not litter a
        // 17 KB swap husk, and clean close must leave zero files behind.
        Path dir = Files.createTempDirectory("blinear-husk");
        Path file = master(dir, "r.9.9");
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertNull(region.getChunkDataInputStream(ChunkKey.of(0, 0)));
        }
        assertFalse(Files.isRegularFile(file));
        assertFalse(Files.isRegularFile(Path.of(file + ".swp")));
        // Rewrite after zero-files: create-then-write still works (no crash
        // on the pruned channel; allocator restarts from the header end).
        byte[] a = payload("husk-rewrite", 32);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(5, 5), ByteBuffer.wrap(a));
        }
        assertTrue(Files.isRegularFile(file));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(5, 5)));
        }
    }

    @Test
    public void openSweepsStagingTmps() throws Exception {        Path dir = Files.createTempDirectory("blinear-sweep");
        Path file = master(dir, "r.7.7");
        byte[] a = payload("sweep-me", 40);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(3, 3), ByteBuffer.wrap(a));
            region.flush();
        }
        // Simulate killed-flush orphans: forced-but-unmoved master staging
        // and compact staging. Neither may survive the next open.
        Path masterTmp = Path.of(file + ".tmp");
        Path swapTmp = Path.of(file + ".swp.tmp");
        Files.write(masterTmp, new byte[32]);
        Files.write(swapTmp, new byte[32]);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(3, 3)));
        }
        assertFalse(Files.isRegularFile(masterTmp));
        assertFalse(Files.isRegularFile(swapTmp));
    }

    @Test
    public void closeFlushesWithoutExplicitFlush() throws Exception {
        Path dir = Files.createTempDirectory("blinear-close");
        Path file = master(dir, "r.1.2");
        byte[] a = payload("close", 32);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(33, 34), ByteBuffer.wrap(a));
        }
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(33, 34)));
        }
    }

    private static byte[] snapshotSwap(Path file) throws Exception {
        // Crash-window state must be captured while open: clean close prunes
        // the WAL sidecar, so tests reconstruct the pre-prune state by hand.
        Path swap = Path.of(file + ".swp");
        assertTrue(Files.isRegularFile(swap));
        return Files.readAllBytes(swap);
    }

    @Test
    public void tornSwapSectorRepairedFromMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-repair");
        Path file = master(dir, "r.0.0");
        byte[] a = payload("repair-me", 48);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(4, 4), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        Path swap = Path.of(file + ".swp");
        // Restore the crash-window WAL beside the closed master, then corrupt
        // the first sector payload byte (past the 17429-byte header).
        assertTrue(swapSnapshot.length > BufferedLinearRegionFile.SWAP_HEADER_SIZE + 20);
        swapSnapshot[BufferedLinearRegionFile.SWAP_HEADER_SIZE + 10] ^= 0xFF;
        Files.write(swap, swapSnapshot);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(4, 4)));
        }
    }

    @Test
    public void swapSectorWithBadPayloadHashRepairedFromMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-badhash");
        Path file = master(dir, "r.0.0");
        byte[] a = new byte[256];
        new java.util.Random(7).nextBytes(a);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(4, 4), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        // Random bytes are stored as LZ4 literals, so the last byte of the
        // only sector is the last payload byte and the sector still decodes.
        swapSnapshot[swapSnapshot.length - 1] ^= 0x01;
        byte[] sector = java.util.Arrays.copyOfRange(swapSnapshot,
            BufferedLinearRegionFile.SWAP_HEADER_SIZE, swapSnapshot.length);
        BufferedMaster.decodeOuterToEnvelope(sector, 0, file);
        Files.write(Path.of(file + ".swp"), swapSnapshot);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(4, 4)));
        }
    }

    @Test
    public void swapNewerThanMasterSurvivesOpenAndClose() throws Exception {
        Path dir = Files.createTempDirectory("blinear-swapahead");
        Path file = master(dir, "r.0.0");
        byte[] a = payload("in-master", 48);
        byte[] b = payload("only-in-swap", 48);
        byte[] oldMaster;
        byte[] newerSwap;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(4, 4), ByteBuffer.wrap(a));
            region.flush();
            oldMaster = Files.readAllBytes(file);
            region.write(ChunkKey.of(5, 5), ByteBuffer.wrap(b));
            region.flush();
            newerSwap = snapshotSwap(file);
        }
        // Crash state: the swap was synced, the master rename never happened.
        Files.write(file, oldMaster);
        Files.write(Path.of(file + ".swp"), newerSwap);
        new BufferedLinearRegionFile(file, 6).close();
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(4, 4)));
            assertArrayEquals(b, readAll(region, ChunkKey.of(5, 5)));
        }
    }

    @Test
    public void staleSwapBesideNewerMasterKeepsMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-staleswap");
        Path file = master(dir, "r.0.0");
        byte[] stale = payload("stale", 48);
        byte[] newer = payload("newer", 48);
        byte[] staleSwap;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(4, 4), ByteBuffer.wrap(stale));
            region.flush();
            staleSwap = snapshotSwap(file);
        }
        // Envelope timestamps have millisecond resolution.
        Thread.sleep(5L);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(4, 4), ByteBuffer.wrap(newer));
        }
        Files.write(Path.of(file + ".swp"), staleSwap);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertFalse("a losing swap must not report dirty", region.isMarkedToSave());
            assertArrayEquals(newer, readAll(region, ChunkKey.of(4, 4)));
        }
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(newer, readAll(region, ChunkKey.of(4, 4)));
        }
    }

    @Test
    public void twinPayloadInSwapBeatsOlderMaster() throws Exception {
        // Two chunks with the same bytes and millisecond; only slot 1 reached
        // the master before the crash.
        Path file = master(Files.createTempDirectory("blinear-twin"), "r.0.0");
        byte[] same = envelope("same", 2L);
        writeState(file, Map.of(1, same, 2, envelope("old", 1L)), Map.of(1, same, 2, same));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(payload("same", 16), readAll(region, ChunkKey.of(1, 0)));
            assertArrayEquals(payload("same", 16), readAll(region, ChunkKey.of(2, 0)));
        }
    }

    @Test
    public void misplacedSwapSectorsLoseToMaster() throws Exception {
        // Old compaction crash: the table points slots 0 and 5 at each other's sector.
        Path file = master(Files.createTempDirectory("blinear-misplaced"), "r.0.0");
        byte[] zero = envelope("zero", 1L);
        byte[] five = envelope("five", 1L);
        writeState(file, Map.of(0, zero, 5, five), Map.of(0, five, 5, zero));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(payload("zero", 16), readAll(region, ChunkKey.of(0, 0)));
            assertArrayEquals(payload("five", 16), readAll(region, ChunkKey.of(5, 0)));
        }
    }

    private static byte[] envelope(String seed, long timestampMs) {
        return BufferedMaster.encodeInner(payload(seed, 16), timestampMs, BufferedLinearRegionFile.DEFAULT_SEED);
    }

    /** Writes a master and a swap holding the given envelopes by slot. */
    private static void writeState(Path file, Map<Integer, byte[]> master, Map<Integer, byte[]> swap)
            throws Exception {
        try (java.io.OutputStream out = Files.newOutputStream(file)) {
            out.write(ByteBuffer.allocate(BufferedLinearRegionFile.MASTER_HEADER_SIZE)
                .putLong(BufferedLinearRegionFile.MASTER_SUPERBLOCK).put(BufferedLinearRegionFile.MASTER_VERSION)
                .putLong(1L).put((byte) 6).array());
            try (java.io.DataOutputStream frame =
                    new java.io.DataOutputStream(new com.github.luben.zstd.ZstdOutputStream(out, 6))) {
                for (int i = 0; i < 1024; i++) {
                    byte[] envelope = master.getOrDefault(i, new byte[0]);
                    frame.writeInt(envelope.length);
                    frame.write(envelope);
                }
            }
        }
        long[] offset = new long[1024];
        long[] length = new long[1024];
        boolean[] live = new boolean[1024];
        long end = BufferedLinearRegionFile.SWAP_HEADER_SIZE;
        java.io.ByteArrayOutputStream sectors = new java.io.ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> e : swap.entrySet()) {
            byte[] outer = BufferedMaster.lz4Outer(e.getValue());
            offset[e.getKey()] = end;
            length[e.getKey()] = outer.length;
            live[e.getKey()] = true;
            sectors.write(outer);
            end += outer.length;
        }
        try (java.io.OutputStream out = Files.newOutputStream(Path.of(file + ".swp"))) {
            out.write(BufferedSwapFile.encodeSwapHeader(end, BufferedLinearRegionFile.DEFAULT_SEED,
                offset, length, live).array());
            sectors.writeTo(out);
        }
    }

    @Test
    public void compactedSwapKeepsChunksInPlaceBeforeTheNextHeaderWrite() throws Exception {
        Path dir = Files.createTempDirectory("blinear-compactwindow");
        Path file = master(dir, "r.0.0");
        java.util.Random random = new java.util.Random(42);
        byte[] first = new byte[200];
        byte[] second = new byte[200];
        byte[] big = new byte[2 * 1024 * 1024];
        random.nextBytes(first);
        random.nextBytes(second);
        random.nextBytes(big);
        Path crashSwap = dir.resolve("crash.swp");
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            // Slot 5 is stored before slot 0, so compaction swaps their places.
            region.write(ChunkKey.of(5, 0), ByteBuffer.wrap(first));
            region.write(ChunkKey.of(0, 0), ByteBuffer.wrap(second));
            region.write(ChunkKey.of(9, 0), ByteBuffer.wrap(big));
            region.clear(ChunkKey.of(9, 0));
            // Compaction closes the old channel right after the rename: copy
            // the swap a crash at that point would leave behind.
            java.lang.reflect.Field channel = BufferedLinearRegionFile.class.getDeclaredField("swapChannel");
            channel.setAccessible(true);
            channel.set(region, new CloseHookChannel((FileChannel) channel.get(region),
                () -> Files.copy(Path.of(file + ".swp"), crashSwap)));
            region.flush();
            assertEquals(1, region.linear$compactCount());
        }
        Files.delete(file);
        Files.move(crashSwap, Path.of(file + ".swp"));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(first, readAll(region, ChunkKey.of(5, 0)));
            assertArrayEquals(second, readAll(region, ChunkKey.of(0, 0)));
        }
    }

    private interface IoAction {
        void run() throws java.io.IOException;
    }

    /** Runs an action when the wrapped channel closes. */
    private static final class CloseHookChannel extends FileChannel {
        private final FileChannel inner;
        private final IoAction onClose;

        CloseHookChannel(FileChannel inner, IoAction onClose) {
            this.inner = inner;
            this.onClose = onClose;
        }

        @Override public int read(ByteBuffer dst) throws java.io.IOException { return inner.read(dst); }
        @Override public long read(ByteBuffer[] d, int o, int l) throws java.io.IOException { return inner.read(d, o, l); }
        @Override public int write(ByteBuffer src) throws java.io.IOException { return inner.write(src); }
        @Override public long write(ByteBuffer[] s, int o, int l) throws java.io.IOException { return inner.write(s, o, l); }
        @Override public long position() throws java.io.IOException { return inner.position(); }
        @Override public FileChannel position(long p) throws java.io.IOException { inner.position(p); return this; }
        @Override public long size() throws java.io.IOException { return inner.size(); }
        @Override public FileChannel truncate(long s) throws java.io.IOException { inner.truncate(s); return this; }
        @Override public void force(boolean meta) throws java.io.IOException { inner.force(meta); }
        @Override public long transferTo(long p, long c, java.nio.channels.WritableByteChannel t)
            throws java.io.IOException { return inner.transferTo(p, c, t); }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel s, long p, long c)
            throws java.io.IOException { return inner.transferFrom(s, p, c); }
        @Override public int read(ByteBuffer dst, long p) throws java.io.IOException { return inner.read(dst, p); }
        @Override public int write(ByteBuffer src, long p) throws java.io.IOException { return inner.write(src, p); }
        @Override public java.nio.MappedByteBuffer map(MapMode m, long p, long s) throws java.io.IOException {
            return inner.map(m, p, s);
        }
        @Override public java.nio.channels.FileLock lock(long p, long s, boolean shared) throws java.io.IOException {
            return inner.lock(p, s, shared);
        }
        @Override public java.nio.channels.FileLock tryLock(long p, long s, boolean shared) throws java.io.IOException {
            return inner.tryLock(p, s, shared);
        }

        @Override
        protected void implCloseChannel() throws java.io.IOException {
            onClose.run();
            inner.close();
        }
    }

    @Test
    public void missingSwapReimportedFromMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-import");
        Path file = master(dir, "r.3.3");
        byte[] a = payload("import-me", 40);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(99, 99), ByteBuffer.wrap(a));
            region.flush();
        }
        // Clean close already pruned the WAL; the missing-swap state is the
        // steady state. deleteIfExists keeps the intent if a sidecar lingers.
        Files.deleteIfExists(Path.of(file + ".swp"));
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(99, 99)));
        }
    }

    @Test
    public void swapAloneServesReads() throws Exception {
        // The sector table must be forced to the swap file at flush: with
        // the master deleted, reopened reads may only use swap state.
        Path dir = Files.createTempDirectory("blinear-swapon");
        Path file = master(dir, "r.0.0");
        byte[] a = payload("swap-only", 40);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(2, 2), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        // Restore the crash-window WAL, then lose the master: only swap state
        // may serve the reopened read.
        Files.write(Path.of(file + ".swp"), swapSnapshot);
        Files.delete(file);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(2, 2)));
        }
    }

    @Test
    public void truncatedSwapRebuildsFromMaster() throws Exception {
        Path dir = Files.createTempDirectory("blinear-truncswap");
        Path file = master(dir, "r.0.0");
        byte[] a = payload("trunc-swap", 40);
        byte[] swapSnapshot;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(6, 6), ByteBuffer.wrap(a));
            region.flush();
            swapSnapshot = snapshotSwap(file);
        }
        Path swap = Path.of(file + ".swp");
        byte[] truncated = new byte[100];
        System.arraycopy(swapSnapshot, 0, truncated, 0, 100);
        Files.write(swap, truncated);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            assertArrayEquals(a, readAll(region, ChunkKey.of(6, 6)));
        }
    }

    @Test
    public void writesSelfReportToCoordinator() throws Exception {
        // Live-found gap: every mutation path must land in the coordinator
        // without caller-side reporting, or save-all never flushes it.
        Path dir = Files.createTempDirectory("blinear-selfreport");
        Path file = master(dir, "r.0.0");
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            region.write(ChunkKey.of(0, 0), ByteBuffer.wrap(payload("direct", 16)));
            assertTrue(LinearFlushCoordinator.isFolderDirty(dir));
        }
        // Stream-only path (what Moonrise ChunkBuffer drives): no explicit
        // markDirty anywhere on this path, yet the folder must read dirty.
        Path dir2 = Files.createTempDirectory("blinear-selfreport-stream");
        Path file2 = master(dir2, "r.0.0");
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file2, 6)) {
            try (java.io.OutputStream out =
                    BufferedRegionOutput.forFile(region, ChunkKey.of(1, 1))) {
                out.write(payload("streamed", 16));
            }
            assertTrue(LinearFlushCoordinator.isFolderDirty(dir2));
        }
    }

    @Test
    public void badMasterMagicRejected() throws Exception {
        Path dir = Files.createTempDirectory("blinear-badmaster");
        Path file = master(dir, "r.0.0");
        Files.write(file, new byte[64]);
        try {
            new BufferedLinearRegionFile(file, 6);
            fail("expected IOException");
        } catch (java.io.IOException expected) {
        }
    }

    @Test
    public void oversizeRejected() throws Exception {
        Path dir = Files.createTempDirectory("blinear-huge");
        Path file = master(dir, "r.0.0");
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            try {
                region.write(ChunkKey.of(0, 0), ByteBuffer.allocate(LinearRegionFile.MAX_CHUNK_SIZE + 1));
                fail("expected IOException");
            } catch (java.io.IOException expected) {
            }
        }
    }

    @Test
    public void compactionReclaimsSpare() throws Exception {
        Path dir = Files.createTempDirectory("blinear-compact");
        Path file = master(dir, "r.0.0");
        // Incompressible payloads (fixed seed): LZ4/zstd cannot hide the spare.
        java.util.Random random = new java.util.Random(42);
        byte[][] big = new byte[20][];
        for (int i = 0; i < 20; i++) {
            big[i] = new byte[60 * 1024];
            random.nextBytes(big[i]);
        }
        byte[] small = payload("s", 64);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(big[i]));
            }
            region.flush();
            long fragmented = Files.size(Path.of(file + ".swp"));
            assertTrue("setup should exceed 1MiB: " + fragmented, fragmented > 1024L * 1024L);
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(small));
            }
            region.flush();
            long compacted = Files.size(Path.of(file + ".swp"));
            assertTrue("swap should shrink after compact: " + fragmented + " -> " + compacted,
                compacted < fragmented / 2);
            for (int i = 0; i < 20; i++) {
                assertArrayEquals(small, readAll(region, ChunkKey.of(i, 0)));
            }
        }
    }

    @Test
    public void closeSkipsCompactWhenPruning() throws Exception {
        // Same fragmentation setup as compactionReclaimsSpare: after the
        // overwrite the swap is compact-eligible. close() must NOT compact
        // (the swap is pruned right after) but must still persist + prune.
        Path dir = Files.createTempDirectory("blinear-nocompact");
        Path file = master(dir, "r.4.4");
        java.util.Random random = new java.util.Random(42);
        byte[][] big = new byte[20][];
        for (int i = 0; i < 20; i++) {
            big[i] = new byte[60 * 1024];
            random.nextBytes(big[i]);
        }
        byte[] small = payload("s", 64);
        BufferedLinearRegionFile first;
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(big[i]));
            }
            region.flush();
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(small));
            }
            first = region;
            first.close();
            assertEquals("close-drain must skip the compact pass", 0, first.linear$compactCount());
        }
        assertFalse(Files.isRegularFile(Path.of(file + ".swp")));
        // Control: identical fragmentation + plain flush() DOES compact.
        Path dir2 = Files.createTempDirectory("blinear-yescompact");
        Path file2 = master(dir2, "r.4.4");
        random = new java.util.Random(42);
        for (int i = 0; i < 20; i++) {
            big[i] = new byte[60 * 1024];
            random.nextBytes(big[i]);
        }
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file2, 6)) {
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(big[i]));
            }
            region.flush();
            for (int i = 0; i < 20; i++) {
                region.write(ChunkKey.of(i, 0), ByteBuffer.wrap(small));
            }
            region.flush();
            assertEquals("plain flush must still compact", 1, region.linear$compactCount());
            for (int i = 0; i < 20; i++) {
                assertArrayEquals(small, readAll(region, ChunkKey.of(i, 0)));
            }
        }
        // And the close-pruned file reads back intact from the master.
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            for (int i = 0; i < 20; i++) {
                assertArrayEquals(small, readAll(region, ChunkKey.of(i, 0)));
            }
        }
    }

    @Test
    public void concurrentWritesAllSurviveFlush() throws Exception {
        Path dir = Files.createTempDirectory("blinear-conc");
        Path file = master(dir, "r.0.0");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, 6)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                final int slot = i;
                // Distinct slots: x cycles 0..31, z carries the high bits.
                final long chunk = ChunkKey.of(slot % 32, slot / 32);
                futures.add(pool.submit((Callable<Void>) () -> {
                    region.write(chunk, ByteBuffer.wrap(payload("c" + slot + "-", 32)));
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            region.flush();
            for (int i = 0; i < 64; i++) {
                assertArrayEquals(payload("c" + i + "-", 32), readAll(region, ChunkKey.of(i % 32, i / 32)));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
