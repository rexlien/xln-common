package xln.common.utils;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
public class HttpUtilsRequestCompatibilityTest {

    @Test
    public void successfulRequestPreservesMethodUriHeadersBodyAndResponseStatus() {
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.status(202).header("Synthetic-Response", "accepted")
                        .sendString(request.receive().aggregate().asString().map(body ->
                                request.method().name() + " " + request.uri() + " "
                                        + request.requestHeaders().get("Synthetic-Request") + " " + body)))
                .bindNow(Duration.ofSeconds(3));
        try {
            var result = HttpUtils.httpCallMonoResponseEntity(
                    "http://127.0.0.1:" + server.port() + "/synthetic/{id}", Map.of("id", "item-7"),
                    HttpMethod.POST, String.class, Map.of("Synthetic-Request", "probe"), "{\"value\":7}")
                    .block(Duration.ofSeconds(3));

            assertNotNull(result);
            assertEquals(202, result.getStatusCode().value());
            assertEquals("accepted", result.getHeaders().getFirst("Synthetic-Response"));
            assertEquals("POST /synthetic/item-7 probe {\"value\":7}", result.getBody());
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void serverErrorPreservesStatusAndResponseBody() {
        var requests = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            requests.incrementAndGet();
            return response.status(503).sendString(Mono.just("synthetic unavailable"));
        }).bindNow(Duration.ofSeconds(3));
        try {
            var failure = assertThrows(WebClientResponseException.class, () ->
                    HttpUtils.httpGetMono("http://127.0.0.1:" + server.port(), String.class)
                            .block(Duration.ofSeconds(3)));

            assertEquals(503, failure.getStatusCode().value());
            assertEquals("synthetic unavailable", failure.getResponseBodyAsString());
            assertEquals(1, requests.get());
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void retryOnceRepeatsServerFailureAndReturnsSuccessfulResponse() {
        var requests = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (requests.incrementAndGet() == 1) {
                return response.status(503).sendString(Mono.just("synthetic retry"));
            }
            return response.sendString(Mono.just("recovered"));
        }).bindNow(Duration.ofSeconds(3));
        try {
            Mono<String> request = HttpUtils.httpGetMono("http://127.0.0.1:" + server.port(), String.class);
            assertEquals("recovered", HttpUtils.httpRetry(request, 1, 1).block(Duration.ofSeconds(3)));
            assertEquals(2, requests.get());
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void retryDoesNotRepeatClientError() {
        for (int status : List.of(400, 404)) {
            var requests = new AtomicInteger();
            String body = status == 400 ? "synthetic invalid input" : "synthetic not found";
            var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
                requests.incrementAndGet();
                return response.status(status).sendString(Mono.just(body));
            }).bindNow(Duration.ofSeconds(3));
            Throwable testFailure = null;
            try {
                Mono<String> request = HttpUtils.httpGetMono("http://127.0.0.1:" + server.port(), String.class);
                var failure = assertThrows(WebClientResponseException.class, () ->
                        HttpUtils.httpRetry(request, 1, 1).block(Duration.ofSeconds(3)));
                assertEquals(status, failure.getStatusCode().value());
                assertEquals(body, failure.getResponseBodyAsString());
                assertEquals(1, requests.get());
            } catch (Throwable failure) {
                testFailure = failure;
                throw failure;
            } finally {
                cleanUp(testFailure, () -> server.disposeNow(Duration.ofSeconds(3)));
            }
        }
    }

    @Test
    public void timeoutCancelsPendingHttpExchange() throws InterruptedException {
        var received = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.sendString(Mono.defer(() -> {
                    received.countDown();
                    return Mono.<String>never().doOnCancel(cancelled::countDown);
                }))).bindNow(Duration.ofSeconds(3));
        try {
            Mono<String> request = HttpUtils.httpGetMono("http://127.0.0.1:" + server.port(), String.class);
            var failure = assertThrows(RuntimeException.class, () ->
                    new HttpUtils.RequestBuilder<>(request).setTimeoutMillis(1000).build()
                            .block(Duration.ofSeconds(3)));

            assertInstanceOf(TimeoutException.class, Exceptions.unwrap(failure));
            assertEquals(0, received.getCount(), "the timeout must cover an actual pending HTTP exchange");
            assertTrue(cancelled.await(2, TimeUnit.SECONDS), "timeout must cancel the pending server response");
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void subscriberCancellationCancelsPendingHttpExchange() throws InterruptedException {
        var received = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var values = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.sendString(Mono.defer(() -> {
                    received.countDown();
                    return Mono.<String>never().doOnCancel(cancelled::countDown);
                }))).bindNow(Duration.ofSeconds(3));
        var subscription = HttpUtils.httpGetMono("http://127.0.0.1:" + server.port(), String.class)
                .subscribe(value -> values.incrementAndGet(), failure::set);
        try {
            assertTrue(received.await(3, TimeUnit.SECONDS), "local server must receive the request before cancellation");
            subscription.dispose();
            assertTrue(cancelled.await(2, TimeUnit.SECONDS), "subscriber cancellation must reach the pending response");
            assertTrue(subscription.isDisposed());
            assertEquals(0, values.get());
            assertNull(failure.get());
        } finally {
            subscription.dispose();
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void configuredResponseTimeoutCancelsPendingHttpExchange() throws InterruptedException {
        var requests = new AtomicInteger();
        var received = new CountDownLatch(2);
        var cancelled = new CountDownLatch(2);
        var cancelledAttempts = new ConcurrentLinkedQueue<Integer>();
        var connections = ConnectionProvider.builder("response-timeout-" + UUID.randomUUID())
                .maxConnections(1).pendingAcquireTimeout(Duration.ofSeconds(1)).build();
        DisposableServer server = null;
        Throwable testFailure = null;
        try {
            server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
                int attempt = requests.incrementAndGet();
                return response.sendString(Mono.defer(() -> {
                    received.countDown();
                    return Mono.<String>never().doOnCancel(() -> {
                        cancelledAttempts.add(attempt);
                        cancelled.countDown();
                    });
                }));
            }).bindNow(Duration.ofSeconds(3));
            HttpClient transport = HttpClient.create(connections)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
                    .responseTimeout(Duration.ofMillis(500));
            WebClient client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(transport)).build();
            Mono<String> request = client.get().uri("http://127.0.0.1:" + server.port() + "/pending")
                    .retrieve().bodyToMono(String.class);

            RuntimeException failure = assertThrows(RuntimeException.class, () ->
                    HttpUtils.httpRetry(request, 1, 0).block(Duration.ofSeconds(3)));
            assertTrue(Exceptions.isRetryExhausted(failure), "The configured response timeout must exhaust one retry");
            WebClientRequestException requestFailure = assertInstanceOf(WebClientRequestException.class, failure.getCause());
            assertInstanceOf(ReadTimeoutException.class, requestFailure.getRootCause());
            assertEquals(0, received.getCount(), "Both attempts must reach an actual pending server response");
            assertEquals(2, requests.get());
            assertTrue(cancelled.await(2, TimeUnit.SECONDS), "Both timed-out exchanges must cancel their server response");
            assertEquals(List.of(1, 2), cancelledAttempts.stream().sorted().toList());
        } catch (Throwable failure) {
            testFailure = failure;
            throw failure;
        } finally {
            DisposableServer ownedServer = server;
            cleanUp(testFailure,
                    () -> connections.disposeLater().block(Duration.ofSeconds(3)),
                    () -> {
                        if (ownedServer != null) {
                            ownedServer.disposeNow(Duration.ofSeconds(3));
                        }
                    });
        }
    }

    private static void cleanUp(Throwable testFailure, Runnable... actions) {
        Throwable retainedFailure = testFailure;
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (Throwable cleanupFailure) {
                if (retainedFailure == null) {
                    retainedFailure = cleanupFailure;
                } else if (retainedFailure != cleanupFailure) {
                    retainedFailure.addSuppressed(cleanupFailure);
                }
            }
        }
        if (testFailure == null && retainedFailure != null) {
            throw Exceptions.propagate(retainedFailure);
        }
    }
}
