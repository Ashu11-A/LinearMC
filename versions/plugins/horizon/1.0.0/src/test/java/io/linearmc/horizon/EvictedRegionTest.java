package io.linearmc.horizon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import net.linear.AbstractRegionFile;
import net.linear.ChunkKey;
import net.linear.ClosedRegionFileException;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A host looks a region up under the storage monitor and uses it outside. When
 * the region is evicted in between, the wrapper repeats the operation on the
 * region its storage reopens.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class EvictedRegionTest {

    private static final int X = 1;
    private static final int Z = 2;
    private static ChunkPos pos; // ChunkPos needs the bootstrap below on 26.1.2
    /** Root compound tag, empty name, end: the shortest raw NBT. */
    private static final byte[] NBT = {10, 0, 0, 0};

    @TempDir
    private Path dir;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        pos = new ChunkPos(X, Z);
    }

    @ParameterizedTest
    @ValueSource(strings = {"linear", "b_linear"})
    void operationsMoveToTheReopenedRegion(final String extension) throws Exception {
        final RegionFile evicted = this.open(extension);
        write(evicted);
        evicted.close();
        evicted.flush(); // flush-regions-on-save may still hold the evicted handle
        final RegionFile reopened = this.open(extension);
        ((RegionReopener.Client) evicted).reopenWith((x, z, create) -> {
            assertEquals(ChunkKey.of(X, Z), ChunkKey.of(x, z));
            return reopened;
        });

        assertArrayEquals(NBT, read(evicted));
        evicted.clear(pos);
        assertNull(read(reopened));
        write(evicted);
        assertArrayEquals(NBT, read(reopened));
        reopened.clear(pos);
        try (DataOutputStream out = evicted.getChunkDataOutputStream(pos)) {
            out.write(NBT);
        }
        assertArrayEquals(NBT, read(reopened));
        reopened.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"linear", "b_linear"})
    void closedStorageRejects(final String extension) throws Exception {
        final RegionFile closed = this.open(extension);
        closed.close();
        assertThrows(ClosedRegionFileException.class, () -> write(closed));
        ((RegionReopener.Client) closed).reopenWith((x, z, create) -> closed);
        assertThrows(ClosedRegionFileException.class, () -> write(closed));
        assertThrows(ClosedRegionFileException.class, () -> read(closed));
    }

    /** 26.3 reads under the handle's monitor, so the close it waits for must not need that monitor. */
    @ParameterizedTest
    @ValueSource(strings = {"linear", "b_linear"})
    void closeEndsWhileAReaderHoldsTheHandle(final String extension) throws Exception {
        final RegionFile region = this.open(extension);
        final FutureTask<Void> closer = new FutureTask<>(() -> {
            region.close();
            return null;
        });
        synchronized (region) {
            new Thread(closer, "evictor").start();
            closer.get(20, TimeUnit.SECONDS);
        }
    }

    private RegionFile open(final String extension) throws IOException {
        final Path file = this.dir.resolve("r.0.0." + extension);
        return extension.equals("linear") ? new HorizonLinearRegionFile(file, 1) : new HorizonBufferedRegionFile(file, 1);
    }

    private static void write(final RegionFile region) throws IOException {
        ((AbstractRegionFile) region).write(ChunkKey.of(X, Z), ByteBuffer.wrap(NBT));
    }

    private static byte[] read(final RegionFile region) throws IOException {
        try (DataInputStream in = region.getChunkDataInputStream(pos)) {
            return in == null ? null : in.readAllBytes();
        }
    }
}
