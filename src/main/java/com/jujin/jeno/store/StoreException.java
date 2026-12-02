package com.jujin.jeno.store;

/** A download or store write failed. The message names the URL and the reason. */
public final class StoreException extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public StoreException(String message) {
        this(message, 0);
    }

    public StoreException(String message, int httpStatus) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public StoreException(String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = 0;
    }

    /** HTTP status, or 0 when this was a local/store/network-transport failure. */
    public int httpStatus() {
        return httpStatus;
    }

    private final int httpStatus;
}
