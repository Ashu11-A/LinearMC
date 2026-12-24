package net.linear;

import java.io.IOException;

/**
 * The region file was already closed when the operation reached it, and the
 * operation changed nothing: a rejected write is in no buffer and in no flush.
 * A storage that evicts regions while other threads hold them can therefore
 * look the region up again and repeat the operation on the new handle.
 */
public final class ClosedRegionFileException extends IOException {

    private static final long serialVersionUID = 1L;

    public ClosedRegionFileException(final String message) {
        super(message);
    }
}
