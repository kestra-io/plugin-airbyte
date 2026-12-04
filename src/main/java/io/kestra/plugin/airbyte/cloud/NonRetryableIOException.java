package io.kestra.plugin.airbyte.cloud;

import java.io.IOException;

/** A failure that repeating the request cannot fix (rejected credentials, a host the worker forbids...): the retry loop must not replay it. */
public class NonRetryableIOException extends IOException {
    public NonRetryableIOException(String message) {
        super(message);
    }

    public NonRetryableIOException(String message, Throwable cause) {
        super(message, cause);
    }
}
