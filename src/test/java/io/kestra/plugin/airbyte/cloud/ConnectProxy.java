package io.kestra.plugin.airbyte.cloud;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * In-process proxy (the JDK HttpServer cannot handle CONNECT): answers 407 until the right Proxy-Authorization arrives.
 * An authenticated CONNECT is recorded then dropped, an authenticated plain request is forwarded to its target.
 */
final class ConnectProxy implements AutoCloseable {
    static final String EXPECTED_AUTH = "Basic " + Base64.getEncoder().encodeToString("kestra:s3cret".getBytes(StandardCharsets.UTF_8));

    static ProxyConfiguration httpProxy(int port, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(port))
            .username(Property.ofValue("kestra"))
            .password(Property.ofValue(password))
            .build();
    }

    private final ServerSocket server;
    private final AtomicReference<String> connectTarget = new AtomicReference<>();
    private final AtomicReference<String> connectAuth = new AtomicReference<>();
    private final CountDownLatch connected = new CountDownLatch(1);
    private final AtomicInteger rejections = new AtomicInteger();
    private final List<String> forwarded = new CopyOnWriteArrayList<>();

    private final int[] connectStatuses;
    private final AtomicInteger connects = new AtomicInteger();

    ConnectProxy() throws IOException {
        this(0);
    }

    /** @param connectStatuses HTTP status answered to the 1st, 2nd... authenticated CONNECT (the last one repeats), 0 to drop the tunnel without an answer */
    ConnectProxy(int... connectStatuses) throws IOException {
        this.connectStatuses = connectStatuses;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var acceptor = new Thread(() ->
        {
            while (!server.isClosed()) {
                try {
                    var socket = server.accept();
                    var worker = new Thread(() -> serve(socket));
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    /** Authenticated CONNECTs received so far. */
    int connects() {
        return connects.get();
    }

    /** Requests answered with a 407 so far. */
    int rejections() {
        return rejections.get();
    }

    /** Authenticated plain requests forwarded so far, as "METHOD path". */
    List<String> forwarded() {
        return forwarded;
    }

    void assertAuthenticatedConnect(String expectedTarget) throws InterruptedException {
        assertThat(connected.await(10, TimeUnit.SECONDS), is(true));
        assertThat(connectTarget.get(), is(expectedTarget));
        assertThat(connectAuth.get(), is(EXPECTED_AUTH));
    }

    private void serve(Socket socket) {
        try (socket) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            var out = socket.getOutputStream();
            while (true) {
                var requestLine = in.readLine();
                if (requestLine == null) {
                    return;
                }
                var headers = new StringBuilder();
                String header;
                String proxyAuth = null;
                var contentLength = 0;
                while ((header = in.readLine()) != null && !header.isEmpty()) {
                    if (header.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                        proxyAuth = header.substring(20).trim();
                    } else if (!header.regionMatches(true, 0, "Proxy-", 0, 6) && !header.regionMatches(true, 0, "Connection:", 0, 11) && !header.regionMatches(true, 0, "Upgrade:", 0, 8)) {
                        headers.append(header).append("\r\n");
                    }
                    if (header.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                        contentLength = Integer.parseInt(header.substring(15).trim());
                    }
                }
                var body = new char[contentLength];
                for (var read = 0; read < contentLength;) {
                    var n = in.read(body, read, contentLength - read);
                    if (n < 0) {
                        return;
                    }
                    read += n;
                }

                if (!EXPECTED_AUTH.equals(proxyAuth)) {
                    rejections.incrementAndGet();
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    continue;
                }

                var parts = requestLine.split(" ");
                if ("CONNECT".equals(parts[0])) {
                    connectTarget.set(parts[1]);
                    connectAuth.set(proxyAuth);
                    connected.countDown();
                    var connectStatus = connectStatuses[Math.min(connects.getAndIncrement(), connectStatuses.length - 1)];
                    if (connectStatus != 0) {
                        out.write(("HTTP/1.1 " + connectStatus + " Refused\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                    }
                    return;
                }

                var target = URI.create(parts[1]);
                var path = target.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
                forwarded.add(parts[0] + " " + path);
                try (var upstream = new Socket(target.getHost(), target.getPort())) {
                    var upstreamOut = upstream.getOutputStream();
                    upstreamOut.write((parts[0] + " " + path + " HTTP/1.1\r\n" + headers + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    upstreamOut.write(new String(body).getBytes(StandardCharsets.ISO_8859_1));
                    upstreamOut.flush();
                    try (InputStream response = upstream.getInputStream()) {
                        response.transferTo(out);
                    }
                }
                out.flush();
                return;
            }
        } catch (IOException ignored) {
            // the client closes the tunnel once the test is done
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
