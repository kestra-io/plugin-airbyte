package io.kestra.plugin.airbyte.cloud;

import java.io.IOException;

/** The proxy rejected the configured credentials: retrying only repeats the rejection and can lock the proxy account. */
public class ProxyAuthenticationException extends IOException {
    public ProxyAuthenticationException(String message) {
        super(message);
    }

    public ProxyAuthenticationException(String message, Throwable cause) {
        super(message, cause);
    }
}
