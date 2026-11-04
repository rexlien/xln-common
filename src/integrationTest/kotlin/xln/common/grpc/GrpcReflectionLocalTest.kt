package xln.common.grpc

import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import com.google.protobuf.util.JsonFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import io.grpc.Context
import io.grpc.Deadline
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.services.ProtoReflectionService
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import reactor.core.Disposable
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import xln.common.proto.service.RocksLogServiceGrpc
import xln.common.proto.service.Service

@Timeout(90)
class GrpcReflectionLocalTest {
    @Test
    fun owningReflectionDiscoversLocalUnaryServiceAndReturnsExactJson() = runBlocking {
        LocalGrpcFixture().use { fixture ->
            fixture.startAndProveGeneratedControl()
            logger.info { "GRPC_REFLECTION_PHASE discover descriptors and cached metadata" }
            val reflected = withTimeout(OPERATION_MILLIS) { fixture.reflection.createReflection(fixture.channel) }
            val expectedFiles = linkedMapOf<String, Descriptors.FileDescriptor>()
            fun collect(file: Descriptors.FileDescriptor) {
                if (expectedFiles.putIfAbsent(file.name, file) == null) file.dependencies.forEach(::collect)
            }
            collect(Service.getDescriptor())
            expectedFiles.forEach { (name, expected) ->
                // Reflection parses extension options as unknown fields; require identical wire data.
                assertEquals(expected.toProto().toByteString(), reflected.fileProtos[name]?.toByteString(),
                    "reflection must include exact descriptor bytes for $name")
                assertEquals(expected.toProto().toByteString(), reflected.fds[name]?.toProto()?.toByteString(),
                    "reflection must build exact descriptor bytes for $name")
            }
            val service = fixture.serviceDescriptor(reflected)
            assertEquals(listOf("GetLogs", "GetLogCount"), service.methods.map { it.name })
            assertTrue(reflected.types.map { it.fullName }.containsAll(Service.getDescriptor().messageTypes.map { it.fullName }))
            assertSame(reflected, withTimeout(OPERATION_MILLIS) { fixture.reflection.createReflection(fixture.channel) })

            logger.info { "GRPC_REFLECTION_PHASE controlled unary JSON response" }
            assertCountJson(reflectedCountJson(fixture, EXACT_COUNT), EXACT_COUNT)
            assertNull(withTimeout(OPERATION_MILLIS) {
                fixture.reflection.callMethodJson(fixture.channel, "AbsentService", "GetLogCount", "{}")
            })
            assertNull(withTimeout(OPERATION_MILLIS) {
                fixture.reflection.callMethodJson(fixture.channel, "RocksLogService", "AbsentMethod", "{}")
            })
            val malformed = runCatching {
                withTimeout(OPERATION_MILLIS) {
                    fixture.reflection.callMethodJson(fixture.channel, "RocksLogService", "GetLogCount", "{")
                }
            }.exceptionOrNull()
            assertInstanceOf(InvalidProtocolBufferException::class.java, malformed, "malformed JSON must be rejected by protobuf parsing")

            logger.info { "GRPC_REFLECTION_PHASE clear and rebuild cached metadata" }
            val countMethod = service.findMethodByName("GetLogCount")
            fixture.reflection.cleanReflection(fixture.channel)
            assertNull(withTimeout(OPERATION_MILLIS) {
                fixture.reflection.callMethodJson(fixture.channel, "RocksLogService", "GetLogCount", "{}")
            })
            assertNull(fixture.reflection.callMethod(fixture.channel, countMethod, "{}").block(Duration.ofMillis(OPERATION_MILLIS)))
            val recreated = withTimeout(OPERATION_MILLIS) { fixture.reflection.createReflection(fixture.channel) }
            assertNotSame(reflected, recreated)
            assertEquals(reflected.fileProtos, recreated.fileProtos)
            assertCountJson(reflectedCountJson(fixture, EXACT_COUNT + 1), EXACT_COUNT + 1)
        }
    }

    @Test
    fun owningReflectedUnaryCallPreservesApplicationStatusAndContextDeadline() = runBlocking {
        LocalGrpcFixture().use { fixture ->
            fixture.startAndProveGeneratedControl()
            val reflected = withTimeout(OPERATION_MILLIS) { fixture.reflection.createReflection(fixture.channel) }
            val method = fixture.serviceDescriptor(reflected).findMethodByName("GetLogs")

            logger.info { "GRPC_REFLECTION_PHASE controlled application status" }
            val applicationValues = AtomicInteger()
            val applicationError = CompletableFuture<Throwable>()
            fixture.own(fixture.reflection.callMethod(fixture.channel, method, """{"startTime":"101","endTime":"102"}""")
                .subscribe({ applicationValues.incrementAndGet() }, { applicationError.complete(it) }, {
                    applicationError.complete(AssertionError("application-error call completed without an error"))
                }))
            val rejected = fixture.nextLogCall()
            assertEquals(logRequest(101, 102), rejected.request)
            rejected.fail(Status.INVALID_ARGUMENT.withDescription(APPLICATION_ERROR))
            val failure = applicationError.get(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
            assertAll("application status is preserved",
                Executable { assertInstanceOf(StatusRuntimeException::class.java, failure) },
                Executable { assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(failure).code) },
                Executable { assertEquals(APPLICATION_ERROR, Status.fromThrowable(failure).description) },
                Executable { assertEquals(0, applicationValues.get()) })

            logger.info { "GRPC_REFLECTION_PHASE inherited Context deadline and remote cancellation" }
            val deadlineValues = AtomicInteger()
            val deadlineError = CompletableFuture<Throwable>()
            val deadlineContext = fixture.newDeadlineContext()
            val previous = deadlineContext.attach()
            try {
                fixture.own(fixture.reflection.callMethod(fixture.channel, method, """{"startTime":"201","endTime":"202"}""")
                    .subscribe({ deadlineValues.incrementAndGet() }, { deadlineError.complete(it) }, {
                        deadlineError.complete(AssertionError("deadline call completed without an error"))
                    }))
            } finally {
                deadlineContext.detach(previous)
            }
            val pending = fixture.nextLogCall()
            assertEquals(logRequest(201, 202), pending.request)
            assertNotNull(pending.deadline, "the server must inherit the gRPC Context deadline")
            val deadlineFailure = deadlineError.get(10, TimeUnit.SECONDS)
            val remotelyCancelled = pending.cancelled.await(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
            assertAll("inherited Context deadline cancels the actual RPC",
                Executable { assertInstanceOf(StatusRuntimeException::class.java, deadlineFailure) },
                Executable { assertEquals(Status.Code.DEADLINE_EXCEEDED, Status.fromThrowable(deadlineFailure).code) },
                Executable { assertTrue(remotelyCancelled, "server onCancel must observe deadline cancellation") },
                Executable { assertEquals(0, deadlineValues.get()) })
            fixture.proveGeneratedControl()
        }
    }

    @Test
    fun cancellingReflectedUnaryPublisherCancelsOnlyItsServerCall() = runBlocking {
        LocalGrpcFixture().use { fixture ->
            fixture.startAndProveGeneratedControl()
            val reflected = withTimeout(OPERATION_MILLIS) { fixture.reflection.createReflection(fixture.channel) }
            val service = fixture.serviceDescriptor(reflected)
            val cancelledValues = AtomicInteger()
            val cancelledTerminals = AtomicInteger()
            logger.info { "GRPC_REFLECTION_PHASE subscribe to selected and independent calls" }
            val subscription = fixture.own(fixture.reflection.callMethod(fixture.channel,
                service.findMethodByName("GetLogs"), """{"startTime":"301","endTime":"302"}""")
                .subscribe({ cancelledValues.incrementAndGet() }, { cancelledTerminals.incrementAndGet() }, {
                    cancelledTerminals.incrementAndGet()
                }))
            val selected = fixture.nextLogCall()
            assertEquals(logRequest(301, 302), selected.request)

            val independentResponse = CompletableFuture<DynamicMessage>()
            fixture.own(fixture.reflection.callMethod(fixture.channel, service.findMethodByName("GetLogCount"), "{}")
                .subscribe({ independentResponse.complete(it) }, { independentResponse.completeExceptionally(it) }, {
                    if (!independentResponse.isDone) independentResponse.completeExceptionally(
                        AssertionError("independent call completed without a response"))
                }))
            val independent = fixture.nextCountCall()
            assertEquals(Service.GetLogCountRequest.getDefaultInstance(), independent.request)
            logger.info { "GRPC_REFLECTION_PHASE dispose actual returned Mono and await server onCancel" }
            subscription.dispose()
            val remotelyCancelled = selected.cancelled.await(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
            val independentCancelled = independent.cancelled.count != 1L
            independent.reply(Service.GetLogCountResponse.newBuilder().setCount(EXACT_COUNT).build())
            val response = independentResponse.get(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
            fixture.proveGeneratedControl()
            assertAll("only the selected RPC is cancelled",
                Executable { assertTrue(subscription.isDisposed) },
                Executable { assertTrue(remotelyCancelled, "subscriber disposal must reach server onCancel before transport cleanup") },
                Executable { assertEquals(0, cancelledValues.get(), "cancelled publisher must deliver no value") },
                Executable { assertEquals(0, cancelledTerminals.get(), "subscriber cancellation must not emit a terminal signal") },
                Executable { assertFalse(independentCancelled, "the independent pending call must remain active") },
                Executable { assertEquals(EXACT_COUNT, response.getField(response.descriptorForType.findFieldByName("count"))) })
        }
    }

    private suspend fun reflectedCountJson(fixture: LocalGrpcFixture, count: Long): String? = coroutineScope {
        // UNDISPATCHED reaches awaitFirstOrNull's subscription before the test releases the server reply.
        // This controlled exchange deliberately leaves the eager fast-response race unqualified.
        val response = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(OPERATION_MILLIS) {
                fixture.reflection.callMethodJson(fixture.channel, "RocksLogService", "GetLogCount", "{}")
            }
        }
        val call = fixture.nextCountCall()
        assertEquals(Service.GetLogCountRequest.getDefaultInstance(), call.request)
        call.reply(Service.GetLogCountResponse.newBuilder().setCount(count).build())
        response.await()
    }

    private fun assertCountJson(json: String?, expected: Long) {
        assertEquals("{\n  \"count\": \"$expected\"\n}", json, "protobuf JSON must preserve the exact int64 string")
        val parsed = Service.GetLogCountResponse.newBuilder()
        JsonFormat.parser().merge(requireNotNull(json), parsed)
        assertEquals(Service.GetLogCountResponse.newBuilder().setCount(expected).build(), parsed.build())
    }

    private class PendingCall<R : Message>(
        val request: Message,
        private val observer: ServerCallStreamObserver<R>,
        val deadline: Deadline? = Context.current().deadline
    ) {
        val cancelled = CountDownLatch(1)

        init {
            observer.setOnCancelHandler { cancelled.countDown() }
        }

        fun reply(response: R) {
            observer.onNext(response)
            observer.onCompleted()
        }

        fun fail(status: Status) {
            observer.onError(status.asRuntimeException())
        }
    }

    private class LocalGrpcFixture : AutoCloseable {
        val reflection = GrpcReflection()
        private val logCalls = LinkedBlockingQueue<PendingCall<Service.GetLogsResponse>>()
        private val countCalls = LinkedBlockingQueue<PendingCall<Service.GetLogCountResponse>>()
        private val subscriptions = mutableListOf<Disposable>()
        private val contexts = mutableListOf<Context.CancellableContext>()
        private var rpcExecutor: ExecutorService? = null
        private var deadlineExecutor: ScheduledExecutorService? = null
        private var server: Server? = null
        private var ownedChannel: ManagedChannel? = null
        val channel: ManagedChannel get() = requireNotNull(ownedChannel)

        fun startAndProveGeneratedControl() {
            logger.info { "GRPC_REFLECTION_PHASE start private shaded-Netty endpoint" }
            val executor = Executors.newFixedThreadPool(4).also { rpcExecutor = it }
            deadlineExecutor = Executors.newSingleThreadScheduledExecutor()
            val service = object : RocksLogServiceGrpc.RocksLogServiceImplBase() {
                override fun getLogs(request: Service.GetLogRequest, response: StreamObserver<Service.GetLogsResponse>) {
                    if (request == logRequest(-7, -3)) {
                        response.onNext(Service.GetLogsResponse.newBuilder().setResult(17).build())
                        response.onCompleted()
                    } else {
                        logCalls.add(PendingCall(request, response as ServerCallStreamObserver<Service.GetLogsResponse>))
                    }
                }

                override fun getLogCount(request: Service.GetLogCountRequest, response: StreamObserver<Service.GetLogCountResponse>) {
                    countCalls.add(PendingCall(request, response as ServerCallStreamObserver<Service.GetLogCountResponse>))
                }
            }
            val endpoint = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
                .executor(executor)
                .addService(service)
                .addService(ProtoReflectionService.newInstance())
                .build().also { server = it }
            executor.submit<Server> { endpoint.start() }.get(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
            ownedChannel = NettyChannelBuilder.forAddress("127.0.0.1", endpoint.port)
                .executor(executor).usePlaintext().build()
            proveGeneratedControl()
        }

        fun proveGeneratedControl() {
            logger.info { "GRPC_REFLECTION_PHASE independent generated-stub health control" }
            assertEquals(Service.GetLogsResponse.newBuilder().setResult(17).build(),
                RocksLogServiceGrpc.newBlockingStub(channel).withDeadlineAfter(OPERATION_MILLIS, TimeUnit.MILLISECONDS)
                    .getLogs(logRequest(-7, -3)))
        }

        fun serviceDescriptor(reflected: GrpcReflection.Reflection): Descriptors.ServiceDescriptor {
            // Select this file directly to isolate callMethod probes from the separate descriptor-order test.
            val file = requireNotNull(reflected.fds[Service.getDescriptor().name]) { "missing reflected service file" }
            return requireNotNull(file.findServiceByName("RocksLogService")) { "missing reflected RocksLogService" }
        }

        fun nextLogCall(): PendingCall<Service.GetLogsResponse> =
            requireNotNull(logCalls.poll(OPERATION_MILLIS, TimeUnit.MILLISECONDS)) { "server did not receive the reflected GetLogs call" }

        fun nextCountCall(): PendingCall<Service.GetLogCountResponse> =
            requireNotNull(countCalls.poll(OPERATION_MILLIS, TimeUnit.MILLISECONDS)) { "server did not receive the reflected GetLogCount call" }

        fun own(subscription: Disposable): Disposable = subscription.also { subscriptions.add(it) }

        fun newDeadlineContext(): Context.CancellableContext = Context.current()
            .withDeadlineAfter(OPERATION_MILLIS, TimeUnit.MILLISECONDS, requireNotNull(deadlineExecutor))
            .also { contexts.add(it) }

        override fun close() {
            logger.info { "GRPC_REFLECTION_PHASE independently close metadata, subscriptions, contexts and transport resources" }
            val failures = mutableListOf<Throwable>()
            fun attempt(action: () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    failures.add(failure)
                }
            }
            ownedChannel?.let { attempt { reflection.cleanReflection(it) } }
            subscriptions.asReversed().forEach { attempt { it.dispose() } }
            contexts.asReversed().forEach { attempt { it.cancel(null) } }
            ownedChannel?.let { channel ->
                attempt { channel.shutdownNow() }
                attempt { assertTrue(channel.awaitTermination(OPERATION_MILLIS, TimeUnit.MILLISECONDS), "owned channel must terminate") }
            }
            server?.let { server ->
                attempt { server.shutdownNow() }
                attempt { assertTrue(server.awaitTermination(OPERATION_MILLIS, TimeUnit.MILLISECONDS), "owned server must terminate") }
            }
            deadlineExecutor?.let { executor ->
                attempt { executor.shutdownNow() }
                attempt { assertTrue(executor.awaitTermination(OPERATION_MILLIS, TimeUnit.MILLISECONDS), "owned deadline executor must terminate") }
            }
            rpcExecutor?.let { executor ->
                attempt { executor.shutdownNow() }
                attempt { assertTrue(executor.awaitTermination(OPERATION_MILLIS, TimeUnit.MILLISECONDS), "owned RPC executor must terminate") }
            }
            if (failures.isNotEmpty()) throw AssertionError("local gRPC resource cleanup failed").apply {
                failures.forEach { addSuppressed(it) }
            }
        }
    }

    companion object {
        private const val OPERATION_MILLIS = 5000L
        private const val EXACT_COUNT = 9007199254740993L
        private const val APPLICATION_ERROR = "synthetic reflected request rejected"
        private val logger = KotlinLogging.logger {}

        private fun logRequest(start: Long, end: Long): Service.GetLogRequest =
            Service.GetLogRequest.newBuilder().setStartTime(start).setEndTime(end).build()
    }
}
