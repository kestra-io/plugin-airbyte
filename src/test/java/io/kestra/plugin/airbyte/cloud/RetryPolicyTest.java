package io.kestra.plugin.airbyte.cloud;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Map;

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
        // the peer closes the connection without answering: core surfaces Apache's NoHttpResponseException, and nothing
        // in the client retries it for a read method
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
        // core surfaces a read timeout as a SocketTimeoutException: core sends through Apache HttpClient, so java.net.http.HttpTimeoutException never appears
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new java.net.SocketTimeoutException("Read timed out")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new java.net.UnknownHostException("api.airbyte.com")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("wrapped", new java.net.SocketTimeoutException())), is(true));
        // a peer that closes the connection without answering
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("No response", new org.apache.hc.core5.http.NoHttpResponseException("closed"))), is(true));
        // a refused or reset connection is what the core client already retries for a read method
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new java.net.ConnectException("Connection refused")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new java.net.SocketException("Connection reset")), is(false));
        // a handshake or certificate failure never fixes itself
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new javax.net.ssl.SSLHandshakeException("PKIX path building failed")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new IOException("wrapped", new javax.net.ssl.SSLHandshakeException("bad certificate"))), is(false));
        // a rejected proxy login is never retried
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new NonRetryableIOException("Proxy authentication failed (407)")), is(false));
    }

    @Test
    void shouldRepeatARefusedOrResetConnectionOnTheTokenCall() {
        // the token call is a POST: core does not retry a transport failure there, and repeating it is safe
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new java.net.SocketException("Connection reset")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new java.net.ConnectException("Connection refused")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new IOException("wrapped", new java.net.SocketException("Connection reset"))), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new java.net.SocketTimeoutException("Read timed out")), is(true));
        // the same failures a retry cannot fix stay out
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new javax.net.ssl.SSLHandshakeException("PKIX path building failed")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTokenCallFailure(new NonRetryableIOException("Proxy authentication failed (407)")), is(false));
    }

    @Test
    void shouldNotRepeatAFailureThatARetryCannotFix() {
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new java.net.SocketTimeoutException("Read timed out")), is(true));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new NonRetryableIOException("Proxy authentication failed (407)")), is(false));
        assertThat(KestraHttpClientAdapter.isRepeatableTransportFailure(new ProxyAuthenticationException("Proxy authentication failed (407)")), is(false));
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
