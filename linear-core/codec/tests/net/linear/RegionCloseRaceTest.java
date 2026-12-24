package net.linear;

import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * An evicting storage closes a region file while other threads still use it.
 * Each operation must either finish on the open file or be rejected with
 * {@link ClosedRegionFileException}, never report a stored chunk as absent,
 * touch freed memory or accept a write that no flush will persist.
 */
public class RegionCloseRaceTest {

    private static final long CHUNK = ChunkKey.of(1, 1);
    private static final long LATE_CHUNK = ChunkKey.of(2, 2);
    private static final byte[] PAYLOAD = "stored".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @After
    public void restoreSupplier() {
        LinearRegionFile.linear$setCompressionWorkersSupplier(() -> 0);
    }

    @Test(timeout = 60_000)
    public void linearReadThatLosesToCloseIsRejected() throws Exception {
        this.readThatLosesToCloseIsRejected(new LinearRegionFile(this.path("r.0.0.linear"), 1));
    }

    @Test(timeout = 60_000)
    public void bufferedReadThatLosesToCloseIsRejected() throws Exception {
        this.readThatLosesToCloseIsRejected(new BufferedLinearRegionFile(this.path("r.0.0.b_linear"), 1));
    }

    /** The reader waits for {@code slotLock} while the file closes, then finds it closed. */
    private void readThatLosesToCloseIsRejected(final AbstractRegionFile region) throws Exception {
        region.write(CHUNK, ByteBuffer.wrap(PAYLOAD));
        final ReentrantLock slotLock = field(region, "slotLock");
        final FutureTask<DataInputStream> reader = new FutureTask<>(() -> region.getChunkDataInputStream(CHUNK));
        slotLock.lock();
        try {
            final Thread thread = start(reader);
            while (!slotLock.hasQueuedThread(thread)) {
                Thread.sleep(1L);
            }
            region.close();
        } finally {
            slotLock.unlock();
        }
        assertRejected(reader);
    }

    @Test(timeout = 60_000)
    public void closeKeepsSlotsUntilRunningReadsEnd() throws Exception {
        final LinearRegionFile region = new LinearRegionFile(this.path("r.0.0.linear"), 1);
        region.write(CHUNK, ByteBuffer.wrap(PAYLOAD));
        final ReentrantLock slotLock = field(region, "slotLock");
        final Condition readsDone = field(region, "readsDone");
        final Field activeReads = LinearRegionFile.class.getDeclaredField("activeReads");
        activeReads.setAccessible(true);
        activeReads.setInt(region, 1); // a read that is still decompressing

        final FutureTask<Void> closer = closing(region);
        start(closer);
        final ByteBuffer[] roots = field(region, "packedRoots");
        boolean waiting = false;
        while (!waiting) {
            Thread.sleep(1L);
            slotLock.lock();
            try {
                waiting = slotLock.hasWaiters(readsDone);
                if (waiting) {
                    assertNotNull("freed under a running read", roots[ChunkKey.slotIndex(CHUNK)]);
                    activeReads.setInt(region, 0);
                    readsDone.signalAll();
                }
            } finally {
                slotLock.unlock();
            }
        }
        closer.get();
        assertNull(roots[ChunkKey.slotIndex(CHUNK)]);
    }

    /** The compression-workers supplier runs inside the flush, so it holds the close there. */
    @Test(timeout = 60_000)
    public void writeDuringCloseIsRejectedNotDropped() throws Exception {
        final Path file = this.path("r.0.0.linear");
        final LinearRegionFile region = new LinearRegionFile(file, 1);
        region.write(CHUNK, ByteBuffer.wrap(PAYLOAD));
        final CountDownLatch draining = new CountDownLatch(1);
        final CountDownLatch mayFinish = new CountDownLatch(1);
        final FutureTask<Void> closer = closing(region);
        final Thread closerThread = new Thread(closer, "closer");
        LinearRegionFile.linear$setCompressionWorkersSupplier(() -> {
            if (Thread.currentThread() == closerThread) {
                draining.countDown();
                try {
                    mayFinish.await();
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return 0;
        });
        closerThread.start();
        draining.await();

        assertThrows(ClosedRegionFileException.class, () -> region.write(LATE_CHUNK, ByteBuffer.wrap(PAYLOAD)));
        mayFinish.countDown();
        closer.get();

        try (LinearRegionFile reopened = new LinearRegionFile(file, 1);
             DataInputStream stored = reopened.getChunkDataInputStream(CHUNK)) {
            assertArrayEquals(PAYLOAD, stored.readAllBytes());
            assertNull(reopened.getChunkDataInputStream(LATE_CHUNK));
        }
    }

    /** The coordinator sees the file dirty, then an eviction closes (and saves) it before the flush. */
    @Test(timeout = 60_000)
    public void flushThatLosesToCloseIsNotAFailure() throws Exception {
        final Path file = this.path("r.0.0.linear");
        final LinearRegionFile region = new LinearRegionFile(file, 1);
        region.write(CHUNK, ByteBuffer.wrap(PAYLOAD));
        final AbstractRegionFile evictedAfterCheck = (AbstractRegionFile) Proxy.newProxyInstance(
            AbstractRegionFile.class.getClassLoader(), new Class<?>[] {AbstractRegionFile.class},
            (proxy, method, args) -> {
                try {
                    final Object result = method.invoke(region, args);
                    if (method.getName().equals("isMarkedToSave") && Boolean.TRUE.equals(result)) {
                        region.close();
                    }
                    return result;
                } catch (final InvocationTargetException failed) {
                    throw failed.getCause();
                }
            });
        final LinearFlushCoordinator coordinator = LinearFlushCoordinator.forFolder(file.getParent());
        final long before = coordinator.snapshot().failures();
        coordinator.linear$flushSnapshot(List.of(evictedAfterCheck), false);
        assertEquals(before, coordinator.snapshot().failures());
    }

    @Test
    public void bufferedCloseRejectsLaterOperations() throws Exception {
        final BufferedLinearRegionFile region = new BufferedLinearRegionFile(this.path("r.0.0.b_linear"), 1);
        region.write(CHUNK, ByteBuffer.wrap(PAYLOAD));
        region.close();
        assertThrows(ClosedRegionFileException.class, region::flush);
        assertThrows(ClosedRegionFileException.class, () -> region.write(LATE_CHUNK, ByteBuffer.wrap(PAYLOAD)));
        assertThrows(ClosedRegionFileException.class, () -> region.clear(CHUNK));
    }

    private Path path(final String name) {
        return this.folder.getRoot().toPath().resolve(name);
    }

    private static FutureTask<Void> closing(final AbstractRegionFile region) {
        final Callable<Void> close = () -> {
            region.close();
            return null;
        };
        return new FutureTask<>(close);
    }

    private static Thread start(final FutureTask<?> task) {
        final Thread thread = new Thread(task);
        thread.start();
        return thread;
    }

    private static void assertRejected(final FutureTask<DataInputStream> reader) throws Exception {
        try {
            final DataInputStream read = reader.get();
            throw new AssertionError("a stored chunk was read as " + (read == null ? "absent" : "present"));
        } catch (final ExecutionException failed) {
            assertTrue(String.valueOf(failed.getCause()), failed.getCause() instanceof ClosedRegionFileException);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(final Object owner, final String name) throws Exception {
        final Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(owner);
    }
}
