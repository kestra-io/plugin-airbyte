package io.kestra.plugin.airbyte.cloud;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.airbyte.api.Airbyte;
import com.airbyte.api.models.operations.GetJobRequest;
import com.airbyte.api.models.shared.SchemeClientCredentials;
import com.airbyte.api.models.shared.Security;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class ProxyTest {


    private static final String JOB = """
        { "jobId": 123, "status": "running", "jobType": "sync", "connectionId": "e3b1ce92-547c-436f-b1e8-23b6936c12cd", "startTime": "2024-01-15T10:00:00Z" }
        """;

    @Inject
    private RunContextFactory runContextFactory;

    private KestraHttpClientAdapter adapter(ProxyConfiguration proxy) throws Exception {
        return new KestraHttpClientAdapter(runContextFactory.of(Map.of()), proxy, true, null);
    }

    @Test
    void bearerTokenGoesThroughTheAuthenticatedProxy(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(get(urlPathEqualTo("/v1/jobs/123")).willReturn(okJson(JOB)));

        try (var proxy = new ConnectProxy(); var adapter = adapter(ConnectProxy.httpProxy(proxy.port(), "s3cret"))) {
            var airbyte = Airbyte.builder().client(adapter).serverURL(wiremock.getHttpBaseUrl() + "/v1").security(new Security().withBearerAuth("token")).build();

            var response = airbyte.jobs().getJob(new GetJobRequest(123L));

            assertThat(response.statusCode(), is(200));
            assertThat(proxy.forwarded(), hasItem("GET /v1/jobs/123"));
            verify(getRequestedFor(urlPathEqualTo("/v1/jobs/123")).withHeader("Authorization", equalTo("Bearer token")));
        }
    }

    @Test
    void clientCredentialsTokenCallGoesThroughTheProxyToo(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(post(urlPathEqualTo("/v1/applications/token")).willReturn(okJson("{\"access_token\": \"abc\", \"token_type\": \"Bearer\", \"expires_in\": 180}")));
        stubFor(get(urlPathEqualTo("/v1/jobs/123")).willReturn(okJson(JOB)));

        try (var proxy = new ConnectProxy(); var adapter = adapter(ConnectProxy.httpProxy(proxy.port(), "s3cret"))) {
            var security = new Security().withClientCredentials(new SchemeClientCredentials("id", "secret", wiremock.getHttpBaseUrl() + "/v1/applications/token"));
            var airbyte = Airbyte.builder().client(adapter).serverURL(wiremock.getHttpBaseUrl() + "/v1").security(security).build();

            var response = airbyte.jobs().getJob(new GetJobRequest(123L));

            assertThat(response.statusCode(), is(200));
            assertThat(proxy.forwarded(), hasItem("POST /v1/applications/token"));
            assertThat(proxy.forwarded(), hasItem("GET /v1/jobs/123"));
            verify(getRequestedFor(urlPathEqualTo("/v1/jobs/123")).withHeader("Authorization", equalTo("Bearer abc")));
        }
    }

    @Test
    void wrongProxyPasswordFailsReadably(WireMockRuntimeInfo wiremock) throws Exception {
        try (var proxy = new ConnectProxy(); var adapter = adapter(ConnectProxy.httpProxy(proxy.port(), "wrong"))) {
            var e = assertThrows(IOException.class, () -> adapter.send(HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/123")).GET().build()));

            assertThat(e.getMessage(), containsString("Proxy authentication failed (407)"));
            assertThat(proxy.forwarded(), is(List.of()));
        }
    }

    @Test
    void rejectedProxyLoginIsNotRetried(WireMockRuntimeInfo wiremock) throws Exception {
        var runContext = runContextFactory.of(Map.of());
        try (var proxy = new ConnectProxy(); var adapter = new KestraHttpClientAdapter(runContext, ConnectProxy.httpProxy(proxy.port(), "wrong"), true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var request = HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/123")).GET().build();

            var start = System.nanoTime();
            var e = assertThrows(ProxyAuthenticationException.class, () -> client.send(request));

            assertThat(e.getMessage(), containsString("Proxy authentication failed (407)"));
            assertThat(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0, is(true));
            // Apache's challenge round trip (no credentials, then credentials) is one attempt: a retry would add two more
            assertThat(proxy.rejections(), is(2));
        }
    }

    @Test
    void httpsTargetOpensAnAuthenticatedTunnel() throws Exception {
        try (var proxy = new ConnectProxy(); var adapter = adapter(ConnectProxy.httpProxy(proxy.port(), "s3cret"))) {
            // the proxy drops the tunnel once it has seen the credentials
            assertThrows(IOException.class, () -> adapter.send(HttpRequest.newBuilder(URI.create("https://api.airbyte.test/v1/jobs/1")).GET().build()));

            proxy.assertAuthenticatedConnect("api.airbyte.test:443");
        }
    }

    @Test
    void wrongProxyPasswordOnATunnelFailsReadably() throws Exception {
        try (var proxy = new ConnectProxy(); var adapter = adapter(ConnectProxy.httpProxy(proxy.port(), "wrong"))) {
            var e = assertThrows(IOException.class, () -> adapter.send(HttpRequest.newBuilder(URI.create("https://api.airbyte.test/v1/jobs/1")).GET().build()));

            assertThat(e.getMessage(), containsString("Proxy authentication failed"));
            assertThat(e.getMessage(), containsString("127.0.0.1:" + proxy.port()));
            assertThat(e.getMessage().contains("wrong"), is(false));
        }
    }

    @Test
    void mapsMethodHeadersAndBody(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(post(urlPathEqualTo("/v1/jobs")).willReturn(okJson(JOB)));

        try (var adapter = adapter(null)) {
            var response = adapter.send(
                HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs"))
                    .header("Content-Type", "application/json")
                    .header("X-Custom", "value")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"a\":1}"))
                    .build()
            );

            assertThat(response.statusCode(), is(200));
            assertThat(new String(response.body().readAllBytes(), StandardCharsets.UTF_8).contains("\"jobId\""), is(true));
            verify(postRequestedFor(urlPathEqualTo("/v1/jobs")).withHeader("X-Custom", equalTo("value")).withRequestBody(equalToJson("{\"a\":1}")));
        }
    }

    @Test
    void failedStatusIsPassedThroughAndNotRetried(WireMockRuntimeInfo wiremock) throws Exception {
        // not 503/429: Apache's own strategy replays those once on idempotent requests, whatever the Kestra retry settings
        stubFor(get(urlPathEqualTo("/v1/jobs/500")).willReturn(aResponse().withStatus(500).withBody("down")));

        try (var adapter = adapter(null)) {
            var response = adapter.send(HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/500")).GET().build());

            assertThat(response.statusCode(), is(500));
            assertThat(new String(response.body().readAllBytes(), StandardCharsets.UTF_8), is("down"));
            verify(1, getRequestedFor(urlPathEqualTo("/v1/jobs/500")));
        }
    }

    @Test
    void transportErrorIsAnIOException() throws Exception {
        // a closed port never recovers: the window is shortened so the test does not wait the production five minutes out
        KestraHttpClientAdapter.retryWindowForTests(Duration.ofSeconds(2));
        try (var adapter = adapter(null)) {
            assertThrows(IOException.class, () -> adapter.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/v1/jobs")).GET().build()));
        } finally {
            KestraHttpClientAdapter.retryWindowForTests(Duration.ofMinutes(5));
        }
    }

    @Test
    void rejectsInvalidProxyConfigurations() {
        var socks = ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.SOCKS)).address(Property.ofValue("h")).port(Property.ofValue(1)).build();
        assertThat(assertThrows(IllegalArgumentException.class, () -> adapter(socks)).getMessage(), containsString("SOCKS"));

        var noPort = ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.HTTP)).address(Property.ofValue("h")).build();
        assertThat(assertThrows(IllegalArgumentException.class, () -> adapter(noPort)).getMessage(), containsString("proxy.port"));

        var half = ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.HTTP)).address(Property.ofValue("h")).port(Property.ofValue(1)).username(Property.ofValue("u"))
            .build();
        assertThat(assertThrows(IllegalArgumentException.class, () -> adapter(half)).getMessage(), containsString("together"));
    }

    @Test
    void directTypeMeansNoExplicitProxy(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(get(urlPathEqualTo("/v1/jobs/123")).willReturn(okJson(JOB)));
        var direct = ProxyConfiguration.builder().address(Property.ofValue("127.0.0.1")).port(Property.ofValue(1)).build();

        try (var adapter = adapter(direct)) {
            assertThat(adapter.send(HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/123")).GET().build()).statusCode(), is(200));
        }
    }

    @Test
    void customHttpClientStillRetriesAServerError(WireMockRuntimeInfo wiremock) throws Exception {
        var runContext = runContextFactory.of(Map.of());
        stubFor(get(urlPathEqualTo("/v1/jobs/retry")).inScenario("retry").whenScenarioStateIs(STARTED).willReturn(aResponse().withStatus(500)).willSetStateTo("ok"));
        stubFor(get(urlPathEqualTo("/v1/jobs/retry")).inScenario("retry").whenScenarioStateIs("ok").willReturn(okJson(JOB)));

        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);

            var response = client.send(HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/retry")).GET().build());

            assertThat(response.statusCode(), is(200));
            verify(2, getRequestedFor(urlPathEqualTo("/v1/jobs/retry")));
        }
    }

    @Test
    void aTransientProxyRefusalIsRetriedButAForbiddenOneIsNot() throws Exception {
        var runContext = runContextFactory.of(Map.of());
        // the proxy refuses the first CONNECT with a 503 (retried), then with a 403 (an ACL: returned as is)
        try (var proxy = new ConnectProxy(503, 403); var adapter = new KestraHttpClientAdapter(runContext, ConnectProxy.httpProxy(proxy.port(), "s3cret"), true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);

            var response = client.send(HttpRequest.newBuilder(URI.create("https://api.airbyte.test/v1/jobs/1")).GET().build());

            assertThat(response.statusCode(), is(403));
            assertThat(proxy.connects(), is(2));
        }
    }

    @Test
    void oversizedBodyWithAContentLengthFailsWithoutRetry(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(get(urlPathEqualTo("/v1/jobs/big")).willReturn(aResponse().withStatus(200).withBody(new byte[KestraHttpClientAdapter.MAX_BODY_BYTES + 1])));

        assertOversizedBodyIsNotRetried(wiremock);
    }

    @Test
    void oversizedChunkedBodyFailsWithoutRetry(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(
            get(urlPathEqualTo("/v1/jobs/big")).willReturn(
                aResponse().withStatus(200).withBody(new byte[KestraHttpClientAdapter.MAX_BODY_BYTES + 1]).withChunkedDribbleDelay(4, 0)
            )
        );

        assertOversizedBodyIsNotRetried(wiremock);
    }

    private void assertOversizedBodyIsNotRetried(WireMockRuntimeInfo wiremock) throws Exception {
        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);

            var e = assertThrows(NonRetryableIOException.class, () -> client.send(HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/big")).GET().build()));

            assertThat(e.getMessage(), is("Response from localhost exceeds 10 MB"));
            verify(1, getRequestedFor(urlPathEqualTo("/v1/jobs/big")));
        }
    }
}
