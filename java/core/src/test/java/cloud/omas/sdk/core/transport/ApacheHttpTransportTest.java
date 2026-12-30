/**
 * Copyright (c) 2026 Omas Cloud
 *
 * SPDX-License-Identifier: MIT
 */

package cloud.omas.sdk.core.transport;

import cloud.omas.sdk.core.ClientOptions;
import cloud.omas.sdk.core.http.SdkHttpRequest;
import cloud.omas.sdk.core.http.SdkHttpResponse;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http2.H2Error;
import org.apache.hc.core5.http2.H2StreamResetException;
import org.testng.annotations.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class ApacheHttpTransportTest {

    @Test
    public void testRetryPolicyAllowsOnlySafeStaleConnectionRetries() {
        BasicHttpRequest get = new BasicHttpRequest("GET", "/v1/metrics");
        BasicHttpRequest post = new BasicHttpRequest("POST", "/v1/metrics");
        BasicHttpRequest put = new BasicHttpRequest("PUT", "/v1/metrics");
        BasicHttpRequest delete = new BasicHttpRequest("DELETE", "/v1/metrics");

        H2StreamResetException refusedStream = new H2StreamResetException(H2Error.REFUSED_STREAM, "refused");
        assertTrue(ApacheHttpTransport.shouldRetry(post, refusedStream, 1));
        assertTrue(ApacheHttpTransport.shouldRetry(get, refusedStream, 1));
        assertFalse(ApacheHttpTransport.shouldRetry(post, refusedStream, 2));

        H2StreamResetException internalError = new H2StreamResetException(H2Error.INTERNAL_ERROR, "internal");
        assertFalse(ApacheHttpTransport.shouldRetry(post, internalError, 1));
        assertFalse(ApacheHttpTransport.shouldRetry(get, internalError, 1));

        ConnectionClosedException closed = new ConnectionClosedException("Connection is closed");
        assertTrue(ApacheHttpTransport.shouldRetry(get, closed, 1));
        assertTrue(ApacheHttpTransport.shouldRetry(put, closed, 1));
        assertTrue(ApacheHttpTransport.shouldRetry(delete, closed, 1));
        assertFalse(ApacheHttpTransport.shouldRetry(post, closed, 1));
        assertFalse(ApacheHttpTransport.shouldRetry(get, closed, 2));

        NoHttpResponseException noResponse = new NoHttpResponseException("Server failed to respond");
        assertTrue(ApacheHttpTransport.shouldRetry(get, noResponse, 1));
        assertFalse(ApacheHttpTransport.shouldRetry(post, noResponse, 1));

        assertFalse(ApacheHttpTransport.shouldRetry(get, new SocketTimeoutException("timed out"), 1));
    }

    @Test(timeOut = 5000)
    public void testRecoversFromServerClosingPooledKeepAliveConnection() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        CountDownLatch firstClosed = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            executor.submit(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket socket = server.accept()) {
                        int connectionNumber = connections.incrementAndGet();
                        readHttpRequest(socket);
                        String body = "ok-" + connectionNumber;
                        String response = "HTTP/1.1 200 OK\r\n"
                                + "Content-Length: " + body.length() + "\r\n"
                                + "Connection: keep-alive\r\n\r\n"
                                + body;
                        OutputStream out = socket.getOutputStream();
                        out.write(response.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        if (connectionNumber == 1) {
                            // Wait briefly so the client returns the connection to the pool before we close it.
                            Thread.sleep(50);
                        }
                    } catch (Exception ignored) {
                        return;
                    } finally {
                        if (connections.get() == 1) {
                            firstClosed.countDown();
                        }
                    }
                }
            });

            URI endpoint = URI.create("http://127.0.0.1:" + server.getLocalPort() + "/ping");
            try (ApacheHttpTransport transport = new ApacheHttpTransport(ClientOptions.builder()
                    .maxConnections(1)
                    .requestTimeout(Duration.ofSeconds(2))
                    .build())) {
                SdkHttpResponse first = transport.execute(SdkHttpRequest.builder()
                        .method("GET")
                        .uri(endpoint)
                        .build()).get(2, TimeUnit.SECONDS);
                assertEquals(first.statusCode(), 200);
                assertEquals(new String(first.body(), StandardCharsets.UTF_8), "ok-1");

                assertTrue(firstClosed.await(2, TimeUnit.SECONDS));

                SdkHttpResponse second = transport.execute(SdkHttpRequest.builder()
                        .method("GET")
                        .uri(endpoint)
                        .build()).get(2, TimeUnit.SECONDS);
                assertEquals(second.statusCode(), 200);
                assertEquals(new String(second.body(), StandardCharsets.UTF_8), "ok-2");
                assertEquals(connections.get(), 2);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void readHttpRequest(Socket socket) throws IOException {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            // Drain request line and headers.
        }
    }
}
