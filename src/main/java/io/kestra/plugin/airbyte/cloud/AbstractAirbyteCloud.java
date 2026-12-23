package io.kestra.plugin.airbyte.cloud;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.commons.io.IOUtils;

import com.airbyte.api.Airbyte;
import com.airbyte.api.models.shared.SchemeBasicAuth;
import com.airbyte.api.models.shared.SchemeClientCredentials;
import com.airbyte.api.models.shared.Security;
import com.airbyte.api.utils.HTTPClient;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.RetryUtils;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractAirbyteCloud extends Task {
    public static final String DEFAULT_TOKEN_URL = "https://api.airbyte.com/v1/applications/token";
    @Schema(
        title = "Bearer token",
        description = "Bearer token for the Airbyte Cloud API. If this is set, it is used before client credentials or basic auth"
    )
    @PluginProperty(secret = true, group = "connection")
    private Property<String> token;

    @Schema(
        title = "Client ID",
        description = "Airbyte application client ID used for client-credentials authentication"
    )
    @PluginProperty(group = "connection")
    private Property<String> clientId;

    @Schema(
        title = "Client secret",
        description = "Airbyte application client secret used for client-credentials authentication. Store this value in a Secret"
    )
    @PluginProperty(secret = true, group = "connection")
    private Property<String> clientSecret;

    @Schema(
        title = "Token URL",
        description = "Token endpoint used with client credentials. Defaults to `https://api.airbyte.com/v1/applications/token`. See: https://reference.airbyte.com/reference/createaccesstoken"
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<String> tokenURL = Property.ofValue(DEFAULT_TOKEN_URL);

    @Schema(
        title = "Basic auth username",
        description = "Username for Airbyte Cloud basic authentication. Basic auth is used only when no bearer token or client credentials are configured"
    )
    @PluginProperty(secret = true, group = "connection")
    private Property<String> username;

    @Schema(
        title = "Basic auth password",
        description = "Password for Airbyte Cloud basic authentication. Store this value in a Secret"
    )
    @PluginProperty(secret = true, group = "connection")
    private Property<String> password;

    @Schema(
        title = "Proxy",
        description = """
            Proxy used for every Airbyte Cloud call, including the client-credentials token call. Set `type: HTTP` with `address` and `port`; `username` and `password` are optional but must be set together. \
            `SOCKS` is not supported. Without this property the system proxy applies when `kestra.tasks.http.use-system-proxy` is enabled. \
            Calls are subject to `kestra.tasks.http.allowed-list` and `denied-list`: a restrictive allowed list must include `api.airbyte.com` and the token URL."""
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    /** An Airbyte SDK client with the HTTP adapter it owns, to close once the calls are done. */
    public record CloudClient(Airbyte airbyte, Closeable adapter) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (adapter != null) {
                adapter.close();
            }
        }
    }

    protected CloudClient client(RunContext runContext) throws Exception {
        return client(runContext, (adapter) -> new CustomHttpClient(runContext, adapter), true);
    }

    /**
     * Single-attempt client for best-effort calls that must not wait behind the 5-minute retry loop of {@link CustomHttpClient}.
     */
    protected CloudClient snapshotClient(RunContext runContext) throws Exception {
        return client(runContext, ConnectionCompatHttpClient::new, false);
    }

    private CloudClient client(RunContext runContext, Function<HTTPClient, HTTPClient> decorator, boolean retryTransportFailures) throws Exception {
        var adapter = new KestraHttpClientAdapter(runContext, this.proxy, retryTransportFailures, tokenCallUrl(runContext));
        try {
            return new CloudClient(build(runContext, decorator.apply(adapter)), adapter);
        } catch (Exception e) {
            adapter.close();
            throw e;
        }
    }

    /** The client-credentials token call is the only POST that is safe to repeat, so the adapter retries it on a transport failure. */
    private String tokenCallUrl(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.clientId == null || this.clientSecret == null) {
            return null;
        }
        return runContext.render(this.tokenURL).as(String.class).orElse(DEFAULT_TOKEN_URL);
    }

    private Airbyte build(RunContext runContext, HTTPClient httpClient) throws Exception {
        Security security = new Security();

        if (this.token != null) {
            security.withBearerAuth(runContext.render(this.token).as(String.class).orElseThrow());
        } else if (this.clientId != null && this.clientSecret != null) {
            security.withClientCredentials(
                new SchemeClientCredentials(
                    runContext.render(this.clientId).as(String.class).orElseThrow(),
                    runContext.render(this.clientSecret).as(String.class).orElseThrow(),
                    runContext.render(this.tokenURL).as(String.class).orElse(DEFAULT_TOKEN_URL)
                )
            );
        } else {
            security.withBasicAuth(
                new SchemeBasicAuth(
                    runContext.render(this.username).as(String.class).orElseThrow(),
                    runContext.render(this.password).as(String.class).orElseThrow()
                )
            );
        }

        return Airbyte.builder()
            .client(httpClient)
            .security(security)
            .build();
    }

    public static class CustomHttpClient implements HTTPClient {
        private final HTTPClient delegate;
        private final RetryUtils.Instance<HttpResponse<InputStream>, Exception> retry;

        public CustomHttpClient(RunContext runContext, HTTPClient delegate) {
            this.delegate = delegate;
            retry = RetryUtils
                .of(
                    KestraHttpClientAdapter.transportRetry(-1, KestraHttpClientAdapter.RETRY_WINDOW),
                    runContext.logger()
                );
        }

        @Override
        public HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException, URISyntaxException {
            try {
                return retry
                    .run(
                        // only status codes are replayed here: transport failures are retried by the Kestra HTTP client configuration
                        (httpResponse, error) -> error == null && isRetryableStatus(httpResponse.statusCode()),
                        () -> delegate.send(request)
                    );
            } catch (NonRetryableIOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        private static boolean isRetryableStatus(int statusCode) {
            return statusCode == 408
                || statusCode == 425
                || statusCode == 429
                || (statusCode >= 500 && statusCode != 501);
        }
    }

    /** com.airbyte:api 2.0.0 requires dataResidency, which Airbyte Cloud no longer returns: add a placeholder so the snapshot can be read. */
    public static class ConnectionCompatHttpClient implements HTTPClient {
        private static final Pattern CONNECTION_PATH = Pattern.compile(".*/connections/[^/]+");

        private final HTTPClient delegate;

        public ConnectionCompatHttpClient(HTTPClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException, URISyntaxException {
            var response = delegate.send(request);
            if (!"GET".equals(request.method()) || response.statusCode() >= 300 || !CONNECTION_PATH.matcher(request.uri().getPath()).matches()) {
                return response;
            }

            byte[] body;
            try (var in = response.body()) {
                body = in.readAllBytes();
            }
            try {
                if (JacksonMapper.ofJson().readTree(body) instanceof ObjectNode connection && !connection.hasNonNull("dataResidency")) {
                    body = JacksonMapper.ofJson().writeValueAsBytes(connection.put("dataResidency", "auto"));
                }
            } catch (IOException ignored) {
                // not JSON: leave the body untouched for the SDK to report
            }
            return new BufferedResponse(response.statusCode(), request, response.headers(), new ByteArrayInputStream(body));
        }
    }

    protected void validate(HttpResponse<InputStream> response) throws Exception {
        if (response.statusCode() >= 400) {
            throw new Exception(
                "Failed request with status " + response.statusCode() + " and body " +
                    IOUtils.toString(response.body(), StandardCharsets.UTF_8)
            );
        }
    }
}
