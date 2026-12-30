package io.kestra.plugin.airbyte.cloud;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLException;

import org.apache.hc.client5.http.ConnectTimeoutException;

import com.airbyte.api.utils.HTTPClient;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContext;
import io.kestra.core.utils.RetryUtils;

/**
 * Sends the Airbyte SDK requests through the Kestra {@link HttpClient}, the only client that supports an authenticated
 * proxy for HTTPS targets (the JDK client blocks Basic proxy authentication on tunnels) and the system proxy setting.
 */
public class KestraHttpClientAdapter implements HTTPClient, Closeable {
    static final int MAX_BODY_BYTES = 10 * 1024 * 1024;

    private final HttpClient client;
    private final String proxyAddress;
    private final String repeatablePostUrl;
    private final RetryUtils.Instance<HttpResponse<InputStream>, Exception> retry;

    KestraHttpClientAdapter(RunContext runContext, ProxyConfiguration proxy, boolean retryTransportFailures, String repeatablePostUrl) throws IllegalVariableEvaluationException {
        var rProxy = renderProxy(runContext, proxy);
        this.proxyAddress = rProxy == null ? null : rProxy.address() + ":" + rProxy.port();
        this.repeatablePostUrl = repeatablePostUrl;
        this.client = HttpClient.builder()
            .runContext(runContext)
            .configuration(
                HttpConfiguration.builder()
                    .proxy(rProxy == null ? null : proxy)
                    .allowFailed(Property.ofValue(true))
                    // a single attempt: core misses read timeouts and empty responses, so the transport retry lives in send() alone
                    .retry(Exponential.builder().interval(Duration.ofSeconds(1)).maxInterval(Duration.ofSeconds(2)).maxAttempts(1).build())
                    // status codes stay in the plugin's own loop: with allowFailed set, the client does not raise them
                    .retryOnStatusCodes(Property.ofValue(List.of()))
                    .retryableTransportFailureMethods(Property.ofValue(List.of()))
                    .build()
            )
            .build();
        this.retry = retryTransportFailures ? RetryUtils.of(transportRetry(), runContext.logger()) : null;
    }

    /** The transport retry policy shared with {@link AbstractAirbyteCloud.CustomHttpClient}: 1s doubling to 15s, for the retry window. */
    static Exponential transportRetry() {
        return Exponential.builder()
            .interval(Duration.ofSeconds(1))
            .maxInterval(Duration.ofSeconds(15))
            .maxAttempts(-1)
            .maxDuration(Duration.ofMinutes(5))
            .build();
    }

    private record RenderedProxy(String address, int port) {
    }

    /** Returns null when no explicit proxy is configured, so the core client falls back to the system proxy. */
    private static RenderedProxy renderProxy(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return null;
        }

        var rAddress = runContext.render(proxy.getAddress()).as(String.class).filter(a -> !a.isBlank()).orElse(null);
        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);

        if (rType == Proxy.Type.SOCKS) {
            throw new IllegalArgumentException("proxy.type SOCKS is not supported for Airbyte Cloud tasks, use HTTP");
        }
        if (rAddress == null) {
            return null;
        }
        if (rType == Proxy.Type.DIRECT) {
            runContext.logger().warn("proxy.address is set but proxy.type is DIRECT: the proxy is ignored, set proxy.type to HTTP to use it");
            return null;
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        var rUsername = runContext.render(proxy.getUsername()).as(String.class).filter(u -> !u.isBlank()).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).filter(p -> !p.isEmpty()).orElse(null);
        if ((rUsername == null) != (rPassword == null)) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }

        return new RenderedProxy(rAddress, rPort);
    }

    @Override
    public HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException, URISyntaxException {
        if (retry == null) {
            return sendOnce(request);
        }

        var repeatable = isReadOnly(request.method()) || isTokenCall(request);
        try {
            return retry.run(
                (httpResponse, error) -> error != null && (repeatable ? isRepeatableTransportFailure(error) : isNeverSent(error)),
                () -> sendOnce(request)
            );
        } catch (Exception e) {
            if (e instanceof InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            if (e instanceof IOException io) {
                throw io;
            }
            if (e instanceof RetryUtils.RetryFailed && e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException(e);
        }
    }

    private static boolean isReadOnly(String method) {
        return "GET".equals(method) || "HEAD".equals(method);
    }

    /** The client-credentials token call, the only POST the SDK sends that is safe to repeat. */
    private boolean isTokenCall(HttpRequest request) {
        return repeatablePostUrl != null && request.uri().equals(request.uri().resolve(repeatablePostUrl));
    }

    // any IOException except a rejected proxy login, a forbidden host or a TLS failure, including a body cut mid-read
    static boolean isRepeatableTransportFailure(Throwable error) {
        var repeatable = false;
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NonRetryableIOException || cause instanceof SSLException) {
                return false;
            }
            repeatable |= cause instanceof IOException;
        }
        return repeatable;
    }

    // the connection was never established, so the server never saw the request and even a write is safe to send again
    static boolean isNeverSent(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NonRetryableIOException) {
                return false;
            }
            if (cause instanceof ConnectException || cause instanceof ConnectTimeoutException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException) {
                return true;
            }
        }
        return false;
    }

    private HttpResponse<InputStream> sendOnce(HttpRequest request) throws IOException, InterruptedException, URISyntaxException {
        var kestraRequest = toKestraRequest(request);
        var result = new AtomicReference<BufferedResponse>();

        try {
            client.request(
                kestraRequest, response ->
                {
                    try {
                        // bounded read: the endpoints (the token URL included) are flow-controlled, so the body size is not trusted, with or without a Content-Length
                        var body = response.getBody() == null ? new byte[0] : response.getBody().readNBytes(MAX_BODY_BYTES + 1);
                        if (body.length > MAX_BODY_BYTES) {
                            throw new UncheckedIOException(new NonRetryableIOException("Response from " + request.uri().getHost() + " exceeds " + MAX_BODY_BYTES / (1024 * 1024) + " MB"));
                        }
                        result.set(new BufferedResponse(response.getStatus().getCode(), request, response.getHeaders(), new ByteArrayInputStream(body)));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            );
        } catch (HttpClientException | IllegalVariableEvaluationException e) {
            throw new IOException(e.getMessage(), e);
        } catch (RuntimeException e) {
            throw asIOException(e);
        }

        if (result.get() == null) {
            throw new IOException("No response received from " + request.uri().getHost() + (proxyAddress == null ? "" : " through the proxy " + proxyAddress));
        }

        var response = result.get();
        // The core client returns a proxy's refusal of the CONNECT as a response. Only a proxy sends Proxy-Authenticate, so that 407 is a credentials problem a retry cannot fix
        if (response.statusCode() == 407 && response.headers().firstValue("Proxy-Authenticate").isPresent()) {
            throw new ProxyAuthenticationException(proxyAuthenticationMessage());
        }
        return response;
    }

    private String proxyAuthenticationMessage() {
        return proxyAddress == null
            ? "Proxy authentication failed (407) for the worker's system proxy, check its credentials in the JVM properties (http.proxyUser/http.proxyPassword, https.proxyUser/https.proxyPassword)"
            : "Proxy authentication failed (407) for " + proxyAddress + ", check proxy.username and proxy.password";
    }

    private IOException asIOException(RuntimeException e) {
        // the core rejects a host forbidden by kestra.tasks.http.allowed-list/denied-list with an IllegalArgumentException: it never succeeds on retry
        if (e instanceof IllegalArgumentException) {
            return new NonRetryableIOException(e.getMessage(), e);
        }
        return e.getCause() instanceof IOException io ? io : new IOException(e.getMessage(), e);
    }

    private static io.kestra.core.http.HttpRequest toKestraRequest(HttpRequest request) throws IOException, InterruptedException {
        var builder = io.kestra.core.http.HttpRequest.builder()
            .method(request.method())
            .uri(request.uri())
            .headers(request.headers());

        var body = drain(request);
        if (body != null) {
            var contentType = request.headers().firstValue("Content-Type").map(v -> v.split(";")[0].strip()).orElse("application/octet-stream");
            builder.body(io.kestra.core.http.HttpRequest.ByteArrayRequestBody.builder().contentType(contentType).content(body).build());
        }

        return builder.build();
    }

    private static byte[] drain(HttpRequest request) throws IOException, InterruptedException {
        var publisher = request.bodyPublisher().orElse(null);
        if (publisher == null || publisher.contentLength() == 0) {
            return null;
        }

        var out = new ByteArrayOutputStream();
        var done = new CompletableFuture<Void>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                var bytes = new byte[item.remaining()];
                item.get(bytes);
                out.write(bytes, 0, bytes.length);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });

        try {
            done.get();
        } catch (ExecutionException e) {
            throw new IOException("Unable to read the request body", e.getCause());
        }
        return out.toByteArray();
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
