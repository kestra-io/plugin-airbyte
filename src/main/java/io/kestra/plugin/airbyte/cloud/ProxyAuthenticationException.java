package io.kestra.plugin.airbyte.cloud;

/** The proxy rejected the configured credentials: retrying only repeats the rejection and can lock the proxy account. */
public class ProxyAuthenticationException extends NonRetryableIOException {
    public ProxyAuthenticationException(String message) {
        super(message);
    }

    public ProxyAuthenticationException(String message, Throwable cause) {
        super(message, cause);
    }
}
