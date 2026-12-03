package io.kestra.plugin.airbyte.cloud;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

import javax.net.ssl.SSLSession;

/** A fully read response, so callers can rewrite the body and the SDK still gets a plain {@code HttpResponse<InputStream>}. */
record BufferedResponse(int statusCode, HttpRequest request, HttpHeaders headers, InputStream body) implements HttpResponse<InputStream> {
    BufferedResponse withBody(InputStream newBody) {
        return new BufferedResponse(statusCode, request, headers, newBody);
    }

    @Override
    public Optional<HttpResponse<InputStream>> previousResponse() {
        return Optional.empty();
    }

    @Override
    public Optional<SSLSession> sslSession() {
        return Optional.empty();
    }

    @Override
    public URI uri() {
        return request.uri();
    }

    @Override
    public HttpClient.Version version() {
        return HttpClient.Version.HTTP_1_1;
    }
}
