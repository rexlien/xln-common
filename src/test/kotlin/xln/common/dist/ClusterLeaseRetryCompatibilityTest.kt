package xln.common.dist

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.*
import io.grpc.Server
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import reactor.core.Disposable
import reactor.core.Disposables
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import xln.common.config.ClusterConfig
import xln.common.etcd.LeaseManager
import xln.common.etcd.WatchManager
import xln.common.service.EtcdClient
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

@Timeout(10)
class ClusterLeaseRetryCompatibilityTest {
    @Test
    fun leaseErrorsKeepRetryingWithBoundedBackoffUntilCancelled() {
        val attempts = AtomicInteger()
        val failure = IllegalStateException("synthetic lease failure")
        val leases = mock(LeaseManager::class.java)
        `when`(leases.eventSource).thenReturn(Flux.never())
        `when`(leases.createOrGetLease(0, 20, true, 5000)).thenReturn(Mono.defer {
            attempts.incrementAndGet()
            Mono.error(failure)
        })
        val watches = mock(WatchManager::class.java)
        `when`(watches.eventSource).thenReturn(Flux.never())
        val client = mock(EtcdClient::class.java)
        `when`(client.leaseManager).thenReturn(leases)
        `when`(client.watchManager).thenReturn(watches)
        val property = mock(ClusterProperty::class.java)
        `when`(property.nodeKey).thenReturn("fixture-node")
        var server: Server? = null
        var executor: ExecutorService? = null
        val context = GenericApplicationContext()
        try {
            context.registerBean(CommonAnnotationBeanPostProcessor::class.java,
                Supplier { CommonAnnotationBeanPostProcessor() })
            context.registerBean(Cluster::class.java, Supplier {
                Cluster(ClusterConfig().apply { port = 0 }, property, client, emptyList())
            })
            context.refresh()
            val cluster = context.getBean(Cluster::class.java)
            assertSame(cluster, context.getBean(Cluster::class.java))
            server = Cluster::class.java.getDeclaredField("server").apply { isAccessible = true }.get(cluster) as Server
            executor = Cluster::class.java.getDeclaredField("serializeExecutor").apply { isAccessible = true }
                .get(cluster) as ExecutorService
            val clock = ManualScheduler()
            mockStatic(Schedulers::class.java).use { schedulers ->
                schedulers.`when`<Scheduler> { Schedulers.parallel() }.thenReturn(clock)
                val method = Cluster::class.java.getDeclaredMethod("createSelfLease").apply { isAccessible = true }
                val source = method.invoke(cluster) as Mono<*>
                val errors = mutableListOf<Throwable>()
                val subscription = source.subscribe({}, { errors.add(it) })
                try {
                    assertEquals(1, attempts.get())
                    repeat(3) { retry ->
                        val task = clock.pending.removeFirst()
                        val maximum = if (retry == 0) 15000L else 20000L
                        assertTrue(task.delayMillis in 10000L..maximum, "retry delay: ${task.delayMillis}")
                        assertEquals(retry + 1, attempts.get(), "no retry before scheduled delay")
                        task.action.run()
                        assertEquals(retry + 2, attempts.get())
                    }
                    assertTrue(errors.isEmpty(), "lease errors must remain retryable")
                    val pending = clock.pending.removeFirst()
                    subscription.dispose()
                    assertTrue(pending.cancellation.isDisposed)
                    assertEquals(4, attempts.get())
                } finally {
                    subscription.dispose()
                }
            }
        } finally {
            try {
                context.close()
                assertTrue(server?.isShutdown ?: true, "context must shut down its gRPC server")
                assertTrue(executor?.isShutdown ?: true, "context must shut down its cluster executor")
            } finally {
                server?.shutdownNow()
                executor?.shutdownNow()
                assertTrue(server?.awaitTermination(2, TimeUnit.SECONDS) ?: true, "gRPC server must terminate")
                assertTrue(executor?.awaitTermination(2, TimeUnit.SECONDS) ?: true, "cluster executor must terminate")
            }
        }
        verify(watches).stopWatch(0L)
    }

    private class ManualScheduler : Scheduler {
        data class Pending(val action: Runnable, val delayMillis: Long, val cancellation: Disposable)
        val pending = ArrayDeque<Pending>()
        override fun schedule(task: Runnable): Disposable = schedule(task, 0, TimeUnit.MILLISECONDS)
        override fun schedule(task: Runnable, delay: Long, unit: TimeUnit): Disposable {
            val cancellation = Disposables.single()
            pending.add(Pending(task, unit.toMillis(delay), cancellation))
            return cancellation
        }
        override fun createWorker(): Scheduler.Worker = throw UnsupportedOperationException("Unexpected worker")
        override fun dispose() {}
    }
}
