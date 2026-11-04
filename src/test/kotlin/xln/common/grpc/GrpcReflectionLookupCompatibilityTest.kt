package xln.common.grpc

import com.google.protobuf.EmptyProto
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import xln.common.proto.service.Service

@Timeout(10)
class GrpcReflectionLookupCompatibilityTest {
    @Test
    fun methodLookupSurvivesUnrelatedDescriptorOrderAndKeepsAbsentResult() {
        val serviceFile = Service.getDescriptor()
        val unrelatedFile = EmptyProto.getDescriptor()
        val expected = requireNotNull(serviceFile.findServiceByName("RocksLogService").findMethodByName("GetLogCount"))
        val orders = listOf(
            "service before unrelated file" to linkedMapOf(
                serviceFile.name to serviceFile, unrelatedFile.name to unrelatedFile),
            "service after unrelated file" to linkedMapOf(
                unrelatedFile.name to unrelatedFile, serviceFile.name to serviceFile)
        )

        assertAll("lookup must not depend on descriptor insertion order", orders.map { (order, files) ->
            Executable {
                assertAll(order,
                    Executable { assertSame(expected, GrpcReflectionUtils.getMethod("RocksLogService", "GetLogCount", files)) },
                    Executable { assertNull(GrpcReflectionUtils.getMethod("AbsentService", "GetLogCount", files)) },
                    Executable { assertNull(GrpcReflectionUtils.getMethod("RocksLogService", "AbsentMethod", files)) })
            }
        })
    }
}
