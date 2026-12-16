package com.notify.provider;

public class ProviderException extends Exception {
    private final boolean retryable;

    public ProviderException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    /** True for transient failures (timeouts, 5xx). False for permanent ones (invalid address, 4xx). */
    public boolean isRetryable() { return retryable; }
}
