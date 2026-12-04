package io.kestra.plugin.airbyte.cloud;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import com.airbyte.api.utils.HTTPClient;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContext;

/**
 * Sends the Airbyte SDK requests through the Kestra {@link HttpClient}, the only client that supports an authenticated
 * proxy for HTTPS targets (the JDK client blocks Basic proxy authentication on tunnels) and the system proxy setting.
 * It does not retry: retries stay in {@link AbstractAirbyteCloud.CustomHttpClient}.
 */
public class KestraHttpClientAdapter implements HTTPClient, Closeable {
    private final HttpClient client;
    private final String proxyAddress;

    public KestraHttpClientAdapter(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        var rendered = renderProxy(runContext, proxy);
        this.proxyAddress = rendered == null ? null : rendered.address() + ":" + rendered.port();
        this.client = HttpClient.builder()
            .runContext(runContext)
            .configuration(
                HttpConfiguration.builder()
                    .proxy(rendered == null ? null : proxy)
                    .allowFailed(Property.ofValue(true))
                    // a single attempt, whatever the core defaults are: the SDK client owns the retry policy
                    .retry(Exponential.builder().interval(Duration.ofSeconds(1)).maxInterval(Duration.ofSeconds(2)).maxAttempts(1).build())
                    .retryOnStatusCodes(Property.ofValue(List.of()))
                    .retryableTransportFailureMethods(Property.ofValue(List.of()))
                    .build()
            )
            .build();
    }

    private record RenderedProxy(String address, int port) {
    }

    /** Returns null when no explicit proxy is configured, so the core client falls back to the system proxy. */
    private static RenderedProxy renderProxy(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return null;
        }

        var address = runContext.render(proxy.getAddress()).as(String.class).filter(a -> !a.isBlank()).orElse(null);
        var type = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);

        if (type == Proxy.Type.SOCKS) {
            throw new IllegalArgumentException("proxy.type SOCKS is not supported for Airbyte Cloud tasks, use HTTP");
        }
        if (address == null) {
            return null;
        }
        if (type == Proxy.Type.DIRECT) {
            runContext.logger().warn("proxy.address is set but proxy.type is DIRECT: the proxy is ignored, set proxy.type to HTTP to use it");
            return null;
        }

        var port = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        var username = runContext.render(proxy.getUsername()).as(String.class).filter(u -> !u.isBlank()).orElse(null);
        var password = runContext.render(proxy.getPassword()).as(String.class).filter(p -> !p.isEmpty()).orElse(null);
        if ((username == null) != (password == null)) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }

        return new RenderedProxy(address, port);
    }

    @Override
    public HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException, URISyntaxException {
        var kestraRequest = toKestraRequest(request);
        var result = new AtomicReference<BufferedResponse>();

        try {
            client.request(
                kestraRequest, response ->
                {
                    try {
                        var body = response.getBody() == null ? new byte[0] : response.getBody().readAllBytes();
                        result.set(new BufferedResponse(response.getStatus().getCode(), request, response.getHeaders(), new ByteArrayInputStream(body)));
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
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
        // Only a proxy sends Proxy-Authenticate: depending on the target and the core client, a refused CONNECT can surface as a 407 response instead of an exception
        if (proxyAddress != null && response.statusCode() == 407 && response.headers().firstValue("Proxy-Authenticate").isPresent()) {
            throw new ProxyAuthenticationException(proxyAuthenticationMessage());
        }
        return response;
    }

    private String proxyAuthenticationMessage() {
        return "Proxy authentication failed (407) for " + proxyAddress + ", check proxy.username and proxy.password";
    }

    private IOException asIOException(RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            // the proxy refused the CONNECT tunnel, typically a 407 because of wrong credentials
            if (cause.getClass().getSimpleName().equals("TunnelRefusedException")) {
                return new ProxyAuthenticationException(proxyAuthenticationMessage(), cause);
            }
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
