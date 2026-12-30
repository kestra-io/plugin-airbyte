package io.kestra.plugin.airbyte.cloud;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.runners.RunContextFactory;

import io.micronaut.context.annotation.Property;
import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
@Property(name = "kestra.tasks.http.allowed-list", value = "https://api.airbyte.com")
class AllowListTest {
    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void aHostOutsideTheAllowedListFailsFastWithoutRetry(WireMockRuntimeInfo wiremock) throws Exception {
        var runContext = runContextFactory.of(Map.of());
        try (var adapter = new KestraHttpClientAdapter(runContext, null, true, null)) {
            var client = new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter);
            var request = HttpRequest.newBuilder(URI.create(wiremock.getHttpBaseUrl() + "/v1/jobs/1")).GET().build();

            var start = System.nanoTime();
            var e = assertThrows(NonRetryableIOException.class, () -> client.send(request));

            assertThat(e.getMessage().isBlank(), is(false));
            assertThat((System.nanoTime() - start) / 1_000_000_000 < 5, is(true));
            verify(0, getRequestedFor(anyUrl()));
        }
    }
}
