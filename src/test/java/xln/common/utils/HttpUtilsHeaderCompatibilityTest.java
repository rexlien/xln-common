package xln.common.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpMethod;
import org.springframework.util.LinkedMultiValueMap;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Timeout(15)
public class HttpUtilsHeaderCompatibilityTest {

    @Test
    public void stringBodyKeepsDefaultAndCaseInsensitiveExplicitContentType() {
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.header("Observed-Content-Type", request.requestHeaders().get("Content-Type", "absent"))
                        .sendString(Mono.just("{}"))).bindNow(Duration.ofSeconds(3));
        try {
            String url = "http://127.0.0.1:" + server.port() + "/synthetic";
            var defaults = HttpUtils.httpCallMono(url, null, HttpMethod.POST, Map.of(), "{}")
                    .toEntity(String.class).block(Duration.ofSeconds(3));
            var explicit = HttpUtils.httpCallMono(url, null, HttpMethod.POST,
                            Map.of("content-type", "application/synthetic+json"), "{}")
                    .toEntity(String.class).block(Duration.ofSeconds(3));

            assertNotNull(defaults);
            assertNotNull(explicit);
            assertEquals("application/json", defaults.getHeaders().getFirst("Observed-Content-Type"));
            assertEquals("application/synthetic+json", explicit.getHeaders().getFirst("Observed-Content-Type"));
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }

    @Test
    public void formBodyKeepsDefaultAndCaseInsensitiveExplicitContentType() {
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.header("Observed-Content-Type", request.requestHeaders().get("Content-Type", "absent"))
                        .sendString(Mono.just("{}"))).bindNow(Duration.ofSeconds(3));
        try {
            String url = "http://127.0.0.1:" + server.port() + "/synthetic";
            var form = new LinkedMultiValueMap<String, String>();
            form.add("synthetic", "value");
            var defaults = HttpUtils.httpCallMonoForm(url, null, HttpMethod.POST, Map.of(), form)
                    .toEntity(String.class).block(Duration.ofSeconds(3));
            var explicit = HttpUtils.httpCallMonoForm(url, null, HttpMethod.POST,
                            Map.of("content-type", "application/x-www-form-urlencoded;charset=UTF-8"), form)
                    .toEntity(String.class).block(Duration.ofSeconds(3));

            assertNotNull(defaults);
            assertNotNull(explicit);
            assertEquals("application/x-www-form-urlencoded", defaults.getHeaders().getFirst("Observed-Content-Type"));
            assertEquals("application/x-www-form-urlencoded;charset=UTF-8",
                    explicit.getHeaders().getFirst("Observed-Content-Type"));
        } finally {
            server.disposeNow(Duration.ofSeconds(3));
        }
    }
}
