package xln.common.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Harness smoke only; owning Redis configuration contracts are tested later. */
public class ContainerSmokeTest {

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    public void startsIsolatedRedisAndStopsIt() throws Exception {
        GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:8.2.2-alpine"))
                .withExposedPorts(6379)
                .withReuse(false)
                .waitingFor(Wait.forListeningPort())
                .withStartupTimeout(Duration.ofSeconds(30));
        try {
            redis.start();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(redis.getHost(), redis.getMappedPort(6379)), 2000);
                socket.setSoTimeout(2000);
                socket.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("+PONG", input.readLine());
            }
        } finally {
            redis.stop();
            assertFalse(redis.isRunning(), "The manually owned container must be stopped");
        }
    }
}
