package xln.common.web.rest

import tools.jackson.databind.json.JsonMapper
import com.google.protobuf.StringValue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.*
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import xln.common.grpc.ProtobufService
import xln.common.service.EtcdClient
import xln.common.service.MongoService

@Timeout(5)
class RestControllerNullBodyCompatibilityTest {
    @Test
    fun mongoNullJsonAndMalformedJsonKeepStatusAndEmptyBody() = runBlocking {
        val protobuf = protobufService()
        val repository = mock(RestMongoRepository::class.java) as RestMongoRepository<Any>
        val controller = object : AdminRestController<Any>(repository, Any::class.java, mock(MongoService::class.java)) {
            suspend fun put(body: String): ResponseEntity<*> = putOne("fixture", body)
        }
        AdminRestController::class.java.getDeclaredField("protobufService").apply {
            isAccessible = true
            set(controller, protobuf)
        }
        val empty = controller.put("null")
        assertEquals(HttpStatus.OK, empty.statusCode)
        assertNull(empty.body)
        val malformed = controller.put("{")
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, malformed.statusCode)
        assertNull(malformed.body)
        verifyNoInteractions(repository)
    }

    @Test
    fun etcdNullJsonAndMalformedJsonKeepStatusAndEmptyBody() = runBlocking {
        val client = mock(EtcdClient::class.java)
        val controller = object : EtcdRestController<StringValue>(client, protobufService(), StringValue::class.java, "fixture/") {
            override suspend fun createEtcdDocument(key: String, msg: StringValue) = EtcdDocument<StringValue>()
            suspend fun put(body: String): ResponseEntity<*> = putOne("fixture", body)
        }
        val empty = controller.put("null")
        assertEquals(HttpStatus.OK, empty.statusCode)
        assertNull(empty.body)
        val malformed = controller.put("{")
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, malformed.statusCode)
        assertNull(malformed.body)
        verifyNoInteractions(client)
    }

    private fun protobufService(): ProtobufService {
        val service = mock(ProtobufService::class.java)
        `when`(service.createObjectMapper()).thenReturn(JsonMapper.builder().build())
        return service
    }
}
