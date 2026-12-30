package io.kestra.plugin.airbyte.cloud;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.util.Map;

import javax.net.ssl.SSLHandshakeException;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class RetryPolicyTest {
    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void aRetryableStatusIsReplayedByThePlugin(WireMockRuntimeInfo wiremock) throws Exception {
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/1")).inScenario("status")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("ok")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/1")).inScenario("status")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}"))
        );

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var response = client.send(HttpRequest.newBuilder(URI.create("%s/v1/jobs/1".formatted(wiremock.getHttpBaseUrl()))).GET().build());

            assertThat(response.statusCode(), is(200));
            verify(2, getRequestedFor(urlPathEqualTo("/v1/jobs/1")));
        }
    }

    @Test
    void aNonRetryableStatusIsReturnedWithoutReplay(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(get(urlPathEqualTo("/v1/jobs/2")).willReturn(aResponse().withStatus(501)));

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var response = client.send(HttpRequest.newBuilder(URI.create("%s/v1/jobs/2".formatted(wiremock.getHttpBaseUrl()))).GET().build());

            assertThat(response.statusCode(), is(501));
            verify(1, getRequestedFor(urlPathEqualTo("/v1/jobs/2")));
        }
    }

    @Test
    void aTransportFailureIsRetriedForAReadMethod(WireMockRuntimeInfo wiremock) throws Exception {
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/3")).inScenario("reset")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
                .willSetStateTo("second")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/3")).inScenario("reset")
                .whenScenarioStateIs("second")
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
                .willSetStateTo("ok")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/3")).inScenario("reset")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}"))
        );

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var response = client.send(HttpRequest.newBuilder(URI.create("%s/v1/jobs/3".formatted(wiremock.getHttpBaseUrl()))).GET().build());

            assertThat(response.statusCode(), is(200));
            verify(3, getRequestedFor(urlPathEqualTo("/v1/jobs/3")));
        }
    }

    @Test
    void aReadClosedWithNoResponseIsRetried(WireMockRuntimeInfo wiremock) throws Exception {
        // the peer closes without answering, which core surfaces as a NoHttpResponseException it never retries
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/4")).inScenario("empty")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE))
                .willSetStateTo("second")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/4")).inScenario("empty")
                .whenScenarioStateIs("second")
                .willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE))
                .willSetStateTo("ok")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/4")).inScenario("empty")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}"))
        );

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var response = adapter.send(HttpRequest.newBuilder(URI.create("%s/v1/jobs/4".formatted(wiremock.getHttpBaseUrl()))).GET().build());

            assertThat(response.statusCode(), is(200));
            verify(3, getRequestedFor(urlPathEqualTo("/v1/jobs/4")));
        }
    }

    @Test
    void aReadCutMidBodyIsRetried(WireMockRuntimeInfo wiremock) throws Exception {
        // the body is read in core's consumer, so a cut mid-read skips core's retry and only the adapter can replay it
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/5")).inScenario("chunk")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
                .willSetStateTo("second")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/5")).inScenario("chunk")
                .whenScenarioStateIs("second")
                .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
                .willSetStateTo("ok")
        );
        wiremock.getWireMock().register(
            get(urlPathEqualTo("/v1/jobs/5")).inScenario("chunk")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}"))
        );

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var response = adapter.send(HttpRequest.newBuilder(URI.create("%s/v1/jobs/5".formatted(wiremock.getHttpBaseUrl()))).GET().build());

            assertThat(response.statusCode(), is(200));
            verify(3, getRequestedFor(urlPathEqualTo("/v1/jobs/5")));
        }
    }

    @Test
    void theTokenCallIsRetriedOnATransportFailure(WireMockRuntimeInfo wiremock) throws Exception {
        // the client-credentials token call is the only POST the SDK sends that is safe to repeat
        var tokenPath = "/v1/applications/token";
        wiremock.getWireMock().register(
            post(urlPathEqualTo(tokenPath)).inScenario("token")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
                .willSetStateTo("ok")
        );
        wiremock.getWireMock().register(
            post(urlPathEqualTo(tokenPath)).inScenario("token")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}"))
        );

        var runContext = runContextFactory.of(Map.of());
        var tokenUrl = "%s%s".formatted(wiremock.getHttpBaseUrl(), tokenPath);
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, tokenUrl)) {
            var request = HttpRequest.newBuilder(URI.create(tokenUrl))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json")
                .build();

            var response = adapter.send(request);

            assertThat(response.statusCode(), is(200));
            verify(2, postRequestedFor(urlPathEqualTo(tokenPath)));
        }
    }

    @Test
    void shouldRepeatAnyTransportFailureARetryCanFix() {
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new SocketTimeoutException("Read timed out")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new UnknownHostException("api.airbyte.com")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("wrapped", new SocketTimeoutException())), is(true));
        // a peer that closes the connection without answering, and a refused or reset connection
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("No response", new NoHttpResponseException("closed"))), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new ConnectException("Connection refused")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new SocketException("Connection reset")), is(true));
        // a body cut mid-read, as core's consumer surfaces it
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("body", new UncheckedIOException(new IOException("bad chunk")))), is(true));
        // a handshake or certificate failure never fixes itself
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new SSLHandshakeException("PKIX path building failed")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("wrapped", new SSLHandshakeException("bad certificate"))), is(false));
        // a rejected proxy login or a forbidden host is never retried
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new NonRetryableIOException("Proxy authentication failed (407)")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new ProxyAuthenticationException("Proxy authentication failed (407)")), is(false));
    }

    @Test
    void shouldResendAWriteOnlyWhenItWasNeverSent() {
        assertThat(KestraHttpClientAdapter.isNeverSent(new IOException("wrapped", new ConnectException("Connection refused"))), is(true));
        assertThat(KestraHttpClientAdapter.isNeverSent(new ConnectTimeoutException("Connect timed out")), is(true));
        assertThat(KestraHttpClientAdapter.isNeverSent(new UnknownHostException("api.airbyte.com")), is(true));
        assertThat(KestraHttpClientAdapter.isNeverSent(new SocketException("Connection reset")), is(false));
        assertThat(KestraHttpClientAdapter.isNeverSent(new SocketTimeoutException("Read timed out")), is(false));
        assertThat(KestraHttpClientAdapter.isNeverSent(new NonRetryableIOException("forbidden", new ConnectException("Connection refused"))), is(false));
    }

    @Test
    void aTransportFailureIsNotReplayedForAWriteMethod(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(post(urlPathEqualTo("/v1/jobs")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var request = HttpRequest.newBuilder(URI.create("%s/v1/jobs".formatted(wiremock.getHttpBaseUrl())))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json")
                .build();

            assertThrows(IOException.class, () -> client.send(request));
            verify(1, postRequestedFor(urlPathEqualTo("/v1/jobs")));
        }
    }
}
