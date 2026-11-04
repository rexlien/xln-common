package xln.common.controller

import io.grpc.ConnectivityState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.boot.health.contributor.Status
import xln.common.service.EtcdClient
import java.time.Duration

@Timeout(5)
class EtcdHealthIndicatorCompatibilityTest {
    @Test
    fun connectedAndIdleStatesStayUpAndOtherStatesStayDown() {
        val client = mock(EtcdClient::class.java)
        val indicator = EtcdHealthIndicator(client)
        ConnectivityState.values().forEach { state ->
            `when`(client.getConnectivityState(false)).thenReturn(state)
            val expected = if (state == ConnectivityState.IDLE || state == ConnectivityState.READY) Status.UP else Status.DOWN
            assertEquals(expected, indicator.health().block(Duration.ofSeconds(1))?.status, state.name)
        }
    }
}
