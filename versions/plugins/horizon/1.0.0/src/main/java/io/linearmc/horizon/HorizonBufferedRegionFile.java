package io.linearmc.horizon;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import net.linear.AbstractRegionFile;
import net.linear.BufferedLinearRegionFile;
import net.linear.ChunkKey;
import net.linear.ClosedRegionFileException;
import net.linear.flush.FlushReports;
import net.linear.io.LinearWritePath;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/**
 * A {@link RegionFile} whose bytes live in a buffered-linear region file
 * ({@code .b_linear} master + {@code .b_linear.swp} swap).
 *
 * <p>Same IS-A discipline as {@link HorizonLinearRegionFile} (Horizon cannot
 * rebuild the server, so the vanilla {@code regionCache} type must keep
 * working): every behavior method delegates to the NMS-free core
 * ({@link BufferedLinearRegionFile}), including the temp-asset constructor
 * cost. Payload symmetry matches the linear wrapper (normalize on write,
 * tolerant serve on read), so both wrappers store raw NBT and read legacy
 * enveloped data without migration.</p>
 */
public class HorizonBufferedRegionFile extends RegionFile implements AbstractRegionFile, RegionReopener.Client {

    private final BufferedLinearRegionFile delegate;
    private final Path realPath;
    private volatile RegionReopener storage;

    /**
     * Opens (or creates) the buffered file at {@code realPath}.
     *
     * @param realPath destination {@code .b_linear} path (sibling of the region folder)
     * @param level zstd level, clamped by the core
     */
    public HorizonBufferedRegionFile(final Path realPath, final int level) throws IOException {
        this(realPath, level, newAsset());
    }

    private HorizonBufferedRegionFile(final Path realPath, final int level, final Path[] asset) throws IOException {
        super(
            new RegionStorageInfo("linearmc", Level.OVERWORLD, "chunk"),
            asset[0],
            asset[1],
            false
        );
        this.realPath = realPath;
        // Released here, not in close(): the 26.3 super.close() takes this
        // object's monitor, and a host reader holds that monitor while it waits
        // for this close to end (moonrise$readData, then linear$reopen).
        try {
            super.close();
        } finally {
            Files.deleteIfExists(asset[0]);
            Files.deleteIfExists(asset[1]);
        }
        this.delegate = new BufferedLinearRegionFile(realPath, level);
    }

    @Override
    public void reopenWith(final RegionReopener storage) {
        this.storage = storage;
    }

    private RegionFile successor(final long chunk, final boolean create, final ClosedRegionFileException rejection)
        throws IOException {
        return RegionReopener.successorOf(this, this.storage, chunk, create, rejection);
    }

    private static ChunkPos pos(final long chunk) {
        return new ChunkPos(ChunkKey.x(chunk), ChunkKey.z(chunk));
    }

    /** One temp dir holding one empty asset file (parsed harmlessly by super). */
    private static Path[] newAsset() throws IOException {
        final Path dir = Files.createTempDirectory("linearmc-asset");
        return new Path[] {Files.createTempFile(dir, "empty", ".mca"), dir};
    }

    @Override
    public Path getPath() {
        return this.realPath;
    }

    @Override
    public DataInputStream getChunkDataInputStream(final ChunkPos pos) throws IOException {
        return this.getChunkDataInputStream(ChunkPosCoords.toKey(pos));
    }

    @Override
    public DataInputStream getChunkDataInputStream(final long chunk) throws IOException {
        final DataInputStream stored;
        try {
            stored = this.delegate.getChunkDataInputStream(chunk);
        } catch (final ClosedRegionFileException evicted) {
            final RegionFile next = this.successor(chunk, false, evicted);
            return next == null ? null : next.getChunkDataInputStream(pos(chunk));
        }
        if (stored == null) {
            return null;
        }
        final byte[] raw;
        try (DataInputStream autoClose = stored) {
            raw = LinearWritePath.serveReadBytes(autoClose.readAllBytes());
        }
        return new DataInputStream(new ByteArrayInputStream(raw));
    }

    @Override
    public boolean hasChunk(final ChunkPos pos) {
        return this.hasChunk(ChunkPosCoords.toKey(pos));
    }

    /**
     * Upgrader probe ({@code RegionStorageUpgrader.getAllChunkPositions})
     * asks the vanilla header; answer from the Linear store instead.
     */
    @Override
    public boolean doesChunkExist(final ChunkPos pos) {
        return this.hasChunk(pos);
    }

    @Override
    public boolean hasChunk(final long chunk) {
        return this.delegate.hasChunk(chunk);
    }

    @Override
    public void write(final ChunkPos pos, final ByteBuffer data) throws IOException {
        this.write(ChunkPosCoords.toKey(pos), data);
    }

    @Override
    public void write(final long chunk, final ByteBuffer data) throws IOException {
        final ByteBuffer normalized = LinearWritePath.normalizeWritePayload(data);
        try {
            OversizeGate.writeOrReject(this.delegate, this.realPath, chunk, normalized);
        } catch (final ClosedRegionFileException evicted) {
            RegionReopener.writeRaw(this.successor(chunk, true, evicted), pos(chunk), normalized);
            return;
        }
        this.markDirty();
    }

    @Override
    public void clear(final ChunkPos pos) throws IOException {
        this.clear(ChunkPosCoords.toKey(pos));
    }

    @Override
    public void clear(final long chunk) throws IOException {
        try {
            this.delegate.clear(chunk);
        } catch (final ClosedRegionFileException evicted) {
            final RegionFile next = this.successor(chunk, false, evicted);
            if (next != null) {
                next.clear(pos(chunk));
            }
            return;
        }
        this.markDirty();
    }

    private void markDirty() {
        FlushReports.markDirtyForFile(this.realPath.getParent(), this.delegate);
    }

    @Override
    public DataOutputStream getChunkDataOutputStream(final ChunkPos pos) throws IOException {
        return stagedStream(ChunkPosCoords.toKey(pos));
    }

    /**
     * ChunkBuffer entry point, mirroring {@link #write(long, ByteBuffer)}:
     * bytes accumulate in memory and persist (normalized, self-reported) on
     * close. Normalization here is load-bearing, not cosmetic: the direct
     * path strips the vanilla envelope before storing, so an unnormalized
     * streaming write would store a different byte shape for the same chunk.
     */
    private DataOutputStream stagedStream(final long chunk) {
        final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(8096);
        return new DataOutputStream(buffer) {
            private boolean closed;

            @Override
            public void close() throws IOException {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                try {
                    super.close();
                    final byte[] raw = buffer.toByteArray();
                    final ByteBuffer normalized = raw.length == 0
                        ? ByteBuffer.allocate(0)
                        : LinearWritePath.normalizeWritePayload(ByteBuffer.wrap(raw));
                    try {
                        OversizeGate.writeOrReject(delegate, realPath, chunk, normalized);
                    } catch (final ClosedRegionFileException evicted) {
                        RegionReopener.writeRaw(successor(chunk, true, evicted), pos(chunk), normalized);
                    }
                } finally {
                    markDirty();
                }
            }
        };
    }

    @Override
    public void flush() throws IOException {
        try {
            this.delegate.flush();
        } catch (final ClosedRegionFileException evicted) {
            // The rejected flush waited for the eviction close: clean means saved.
            if (this.delegate.isMarkedToSave()) {
                throw evicted;
            }
        }
    }

    @Override
    public void close() throws IOException {
        this.delegate.close();
    }

    @Override
    public boolean isMarkedToSave() {
        return this.delegate.isMarkedToSave();
    }

    @Override
    public void clearMarkedToSave() {
        this.delegate.clearMarkedToSave();
    }

    // No @Override: dropped from the region-file interface in later 26.3 bundles;
    // kept so older bundles (26.1.2 build pin) still see the implementation.
    public int getRecalculateCount() {
        return 0;
    }
}
