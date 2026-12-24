package io.linearmc.horizon;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import net.linear.ChunkKey;
import net.linear.ClosedRegionFileException;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;

/**
 * The storage that opened a Linear region. A host looks a region up under the
 * storage monitor and uses it outside, so another thread can evict and close
 * it in between; the wrapper then repeats the rejected operation on the region
 * this returns (fork {@code minecraft-0009} parity).
 */
public interface RegionReopener {

    /** A Linear wrapper that repeats a rejected operation on the region its storage reopens. */
    interface Client {
        void reopenWith(RegionReopener storage);
    }

    /**
     * Looks the chunk's region up again, after its pending eviction close.
     *
     * @param create open a region that has no file yet; otherwise {@code null} for it
     */
    RegionFile linear$reopen(int chunkX, int chunkZ, boolean create) throws IOException;

    /**
     * The region to repeat on, or {@code null} without a file. Rethrows
     * {@code rejection} when the storage still serves the same closed handle:
     * the storage itself is closed then, and a repeat would never end.
     */
    static RegionFile successorOf(final RegionFile closed, final RegionReopener storage, final long chunk,
        final boolean create, final ClosedRegionFileException rejection) throws IOException {
        final RegionFile reopened = storage == null ? closed
            : storage.linear$reopen(ChunkKey.x(chunk), ChunkKey.z(chunk), create);
        if (reopened == closed) {
            throw rejection;
        }
        return reopened;
    }

    /** Stores raw NBT through the host's streaming entry point, which every region type accepts; empty deletes. */
    static void writeRaw(final RegionFile region, final ChunkPos pos, final ByteBuffer raw) throws IOException {
        if (!raw.hasRemaining()) {
            region.clear(pos);
            return;
        }
        final byte[] bytes = new byte[raw.remaining()];
        raw.duplicate().get(bytes);
        try (DataOutputStream out = region.getChunkDataOutputStream(pos)) {
            out.write(bytes);
        }
    }
}
