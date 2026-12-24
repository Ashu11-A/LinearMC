package io.linearmc.horizon;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.linearmc.horizon.mixinhost.HostMixinLoader;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.linear.LinearRegionFile;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The host's own {@code RegionFileStorage} with the mixins applied: a region that
 * was never flushed has no file until its eviction close ends, and must not read
 * as absent before that.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class EvictedRegionHostTest {

    private static final String FORMAT = "linearmc.format";
    private static HostMixinLoader host;

    @TempDir
    private Path dir;

    @BeforeAll
    static void loadHost() throws ReflectiveOperationException {
        host = new HostMixinLoader();
    }

    @ParameterizedTest
    @ValueSource(strings = {"staleHandleReads", "freshLookupReads", "staleHandleClears"})
    void lookupWaitsForTheEvictionClose(final String scenario) throws Throwable {
        final Thread thread = Thread.currentThread();
        final ClassLoader loader = thread.getContextClassLoader();
        final String format = System.setProperty(FORMAT, "LINEAR");
        thread.setContextClassLoader(host);
        try {
            host.loadClass(Scenario.class.getName()).getMethod(scenario, Path.class).invoke(null, this.dir);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        } finally {
            thread.setContextClassLoader(loader);
            if (format == null) {
                System.clearProperty(FORMAT);
            } else {
                System.setProperty(FORMAT, format);
            }
        }
    }

    /** Runs inside {@link HostMixinLoader}. */
    public static final class Scenario {

        /** Moonrise's cache size while no Paper configuration is loaded. */
        private static final int CACHE_SIZE = 256;
        private static final int REGION_CHUNKS = 32;

        static {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
        }

        private Scenario() {
        }

        public static void staleHandleReads(final Path dir) throws Exception {
            whileTheCloseIsHeld(dir, (storage, stale) -> {
                assertNotNull(stale.getChunkDataInputStream(new ChunkPos(0, 0)), "stale handle");
                return null;
            });
            assertStored(dir, true);
        }

        public static void freshLookupReads(final Path dir) throws Exception {
            whileTheCloseIsHeld(dir, (storage, stale) -> {
                assertNotNull(storage.read(new ChunkPos(0, 0)), "fresh lookup");
                return null;
            });
            assertStored(dir, true);
        }

        public static void staleHandleClears(final Path dir) throws Exception {
            whileTheCloseIsHeld(dir, (storage, stale) -> {
                stale.clear(new ChunkPos(0, 0));
                return null;
            });
            assertStored(dir, false);
        }

        private interface Operation {
            Void run(RegionFileStorage storage, RegionFile stale) throws Exception;
        }

        private static void whileTheCloseIsHeld(final Path dir, final Operation operation) throws Exception {
            final RegionFileStorage storage = open(dir);
            storage.write(new ChunkPos(0, 0), chunk());
            final RegionFile stale = storage.moonrise$getRegionFileIfExists(0, 0);
            for (int region = 1; region < CACHE_SIZE; region++) {
                evictInto(storage, region);
            }

            final CountDownLatch closing = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            LinearRegionFile.linear$setCompressionWorkersSupplier(() -> {
                closing.countDown();
                try {
                    release.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            });
            final FutureTask<Void> evictor = new FutureTask<>(() -> evictInto(storage, CACHE_SIZE));
            start(evictor);
            try {
                assertTrue(closing.await(30, TimeUnit.SECONDS), "the eviction never closed the region");
                assertFalse(Files.exists(dir.resolve("r.0.0.linear")), "the region must exist only in memory");

                final FutureTask<Void> user = new FutureTask<>(() -> operation.run(storage, stale));
                start(user);
                try {
                    user.get(2, TimeUnit.SECONDS); // an operation that does not wait ends here
                } catch (final TimeoutException waiting) {
                    release.countDown();
                }
                user.get(30, TimeUnit.SECONDS);
                release.countDown();
                evictor.get(30, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                LinearRegionFile.linear$setCompressionWorkersSupplier(() -> 0);
            }
            assertFalse(storage.moonrise$doesRegionFileNotExistNoIO(0, 0), "region remembered as non-existing");
            storage.close();
        }

        private static void start(final FutureTask<Void> task) {
            final Thread thread = new Thread(task);
            thread.setDaemon(true);
            thread.start();
        }

        private static Void evictInto(final RegionFileStorage storage, final int region) throws IOException {
            assertNotNull(((RegionReopener) storage).linear$reopen(region * REGION_CHUNKS, 0, true));
            return null;
        }

        private static void assertStored(final Path dir, final boolean present) throws Exception {
            try (RegionFileStorage reopened = open(dir)) {
                final CompoundTag chunk = reopened.read(new ChunkPos(0, 0));
                if (present) {
                    assertNotNull(chunk, "after a restart");
                } else {
                    assertNull(chunk, "the clear was dropped");
                }
            }
        }

        private static CompoundTag chunk() {
            final CompoundTag chunk = new CompoundTag();
            chunk.putInt("marker", 1);
            return chunk;
        }

        private static RegionFileStorage open(final Path dir) throws ReflectiveOperationException {
            final Constructor<RegionFileStorage> constructor = RegionFileStorage.class
                .getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
            constructor.setAccessible(true);
            return constructor.newInstance(new RegionStorageInfo("world", Level.OVERWORLD, "poi"), dir, false);
        }
    }
}
