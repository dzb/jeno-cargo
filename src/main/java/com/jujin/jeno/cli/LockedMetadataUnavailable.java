package com.jujin.jeno.cli;

/** Metadata needed by verify's read-only resolution was never cached. */
final class LockedMetadataUnavailable extends RuntimeException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    LockedMetadataUnavailable(String message) {
        super(message);
    }
}
