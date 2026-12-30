package io.kestra.plugin.airbyte.cloud;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.airbyte.api.Airbyte;
import com.airbyte.api.models.shared.Security;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.airbyte.cloud.jobs.Sync;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;

@KestraTest
@WireMockTest
class CloudProxySyncTest {
    private static final String CONNECTION_ID = "e3b1ce92-547c-436f-b1e8-23b6936c12cd";

    @Inject
    private RunContextFactory runContextFactory;

    private static String job(long id, String status) {
        return """
            { "jobId": %d, "status": "%s", "jobType": "sync", "connectionId": "%s", "startTime": "2024-01-15T10:00:00Z" }
            """.formatted(id, status, CONNECTION_ID);
    }

    @Test
    void syncRunsThroughTheAuthenticatedProxyWithATemplatedPassword(WireMockRuntimeInfo wiremock) throws Exception {
        stubFor(post(urlPathEqualTo("/v1/jobs")).willReturn(okJson(job(77, "pending"))));
        stubFor(get(urlPathEqualTo("/v1/jobs/77")).willReturn(okJson(job(77, "succeeded"))));
        stubFor(get(urlPathEqualTo("/v1/connections/" + CONNECTION_ID)).willReturn(aResponse().withStatus(404)));

        try (var proxy = new ConnectProxy()) {
            var proxyConfiguration = ConnectProxy.httpProxy(proxy.port(), "unused").toBuilder()
                .password(Property.ofExpression("{{ inputs.proxyPassword }}"))
                .build();
            var task = Mockito.spy(
                Sync.builder()
                    .id(IdUtils.create())
                    .type(Sync.class.getName())
                    .connectionId(Property.ofValue(CONNECTION_ID))
                    .proxy(proxyConfiguration)
                    .build()
            );
            Mockito.doAnswer(invocation -> cloudClient(invocation.getArgument(0), task, true, wiremock)).when(task).client(Mockito.any());
            Mockito.doAnswer(invocation -> cloudClient(invocation.getArgument(0), task, false, wiremock)).when(task).snapshotClient(Mockito.any());
            var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of("proxyPassword", "s3cret"));

            var output = task.run(runContext);

            assertThat(output.getJob().getJobId(), is(77L));
            assertThat(output.getJob().getStatus().value(), is("succeeded"));
            assertThat(proxy.forwarded(), hasItem("POST /v1/jobs"));
            assertThat(proxy.forwarded(), hasItem("GET /v1/jobs/77"));
            verify(postRequestedFor(urlPathEqualTo("/v1/jobs")).withHeader("Authorization", equalTo("Bearer token")));
        }
    }

    // keeps the real adapter and retry client of the task, only the SDK server URL points at WireMock
    private static AbstractAirbyteCloud.CloudClient cloudClient(RunContext runContext, Sync task, boolean retrying, WireMockRuntimeInfo wiremock) throws Exception {
        var adapter = new KestraHttpClientAdapter(runContext, task.getProxy(), true, null);
        var httpClient = retrying ? new AbstractAirbyteCloud.CustomHttpClient(runContext, adapter) : new AbstractAirbyteCloud.ConnectionCompatHttpClient(adapter);
        var airbyte = Airbyte.builder().client(httpClient).serverURL(wiremock.getHttpBaseUrl() + "/v1").security(new Security().withBearerAuth("token")).build();
        return new AbstractAirbyteCloud.CloudClient(airbyte, adapter);
    }
}
