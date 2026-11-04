package xln.common.etcd

import com.google.protobuf.Any
import com.google.protobuf.StringValue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.function.Executable
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.quartz.JobKey
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import org.springframework.test.util.ReflectionTestUtils
import xln.common.dist.DTaskScheduler
import xln.common.dist.VersionedProto
import xln.common.proto.task.DTaskOuterClass.DTask
import xln.common.proto.task.DTaskOuterClass.DTaskProgress
import xln.common.proto.task.DTaskOuterClass.TaskStatus
import xln.common.service.SchedulerService
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Function
import java.util.function.Supplier

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DTaskServiceContainerTest {

    @Test
    fun owningTaskAllocationAndProgressPreserveStoredProtobufAcrossUpdates() = runBlocking {
        EtcdServiceContainerTest.EtcdFixture().use { fixture ->
            val scope = TaskNamespace(fixture)
            fixture.trackKey("${scope.root}.${scope.group}.${scope.service}.id")
            val firstKey = scope.registerTask("0")
            val secondKey = scope.registerTask("1")
            val siblingKey = scope.registerTask("sibling", "other")
            val input = mapOf("payload" to Any.pack(StringValue.of("input-測試")))
            val done = mapOf("finish" to Any.pack(StringValue.of("done")))
            val option = DTaskService.AllocateTaskParam(input, done)
            val before = System.currentTimeMillis()
            val first = withTimeout(5000) { scope.tasks.allocateTask(scope.group, scope.service, option) }
            val after = System.currentTimeMillis()
            assertEquals(0, first.result)
            assertEquals("0", first.taskId)
            assertEquals(firstKey, first.taskPath)
            val stored = checkNotNull(withTimeout(5000) { scope.tasks.getTask(firstKey) })
            assertEquals("0", stored.value.id)
            assertEquals(input, stored.value.inputsMap)
            assertEquals(done, stored.value.doneActionsMap)
            assertEquals(0, stored.value.curProgress)
            assertEquals(0, stored.value.targetProgress)
            assertEquals(0, stored.value.outputsCount)
            assertFalse(stored.value.hasScheduleConfig())
            assertTrue(stored.value.createTime in before..after)
            assertEquals(1L, stored.getVersion())
            assertEquals(stored.getCreateRevision(), stored.getModRevision())
            val rawFirst = fixture.controlRange(firstKey).getKvs(0)
            assertEquals(stored.value.toByteString(), rawFirst.value)
            assertEquals(rawFirst.modRevision, stored.getModRevision())
            val duplicate = withTimeout(5000) {
                scope.tasks.allocateTask(scope.group, scope.service, "0", DTaskService.AllocateTaskParam())
            }
            assertEquals(1, duplicate.result)
            assertEquals("", duplicate.taskId)
            assertEquals("", duplicate.taskPath)
            assertEquals(rawFirst, fixture.controlRange(firstKey).getKvs(0))
            val second = withTimeout(5000) { scope.tasks.allocateTask(scope.group, scope.service, option) }
            assertEquals(0, second.result)
            assertEquals("1", second.taskId)
            assertEquals(secondKey, second.taskPath)
            assertEquals(2L, fixture.controlRange("${scope.root}.${scope.group}.${scope.service}.id")
                .getKvs(0).version)
            val sibling = withTimeout(5000) { scope.tasks.allocateTask(scope.group, "other", "sibling", option) }
            assertEquals(0, sibling.result)
            val rawSibling = fixture.controlRange(siblingKey).getKvs(0)
            val listed = withTimeout(5000) { scope.tasks.listTasks(scope.group, scope.service) }
            assertEquals(setOf(firstKey, secondKey), listed.keys)
            assertEquals(stored.value, listed.getValue(firstKey).value)
            assertEquals(setOf(firstKey), withTimeout(5000) { scope.tasks.listTasks(scope.group, scope.service, 1) }.keys)
            assertNull(withTimeout(5000) { scope.tasks.getProgress(scope.group, scope.service, "0") })
            assertTrue(withTimeout(5000) { scope.tasks.progress(scope.group, scope.service, "0", 0, 17) }.succeeded)
            val progressZero = DTaskProgress.newBuilder().setTaskId("0").setCurProgress(0).build()
            assertEquals(progressZero, withTimeout(5000) { scope.tasks.getProgress(scope.group, scope.service, "0") })
            val rawProgress = fixture.controlRange(scope.progressKey("0")).getKvs(0)
            assertEquals(progressZero.toByteString(), rawProgress.value)
            assertEquals(1L, rawProgress.version)

            // Required behavior: a second binary progress update must not be replaced by a JSON workaround.
            assertTrue(withTimeout(5000) { scope.tasks.progress(scope.group, scope.service, "0", 1, 17) }.succeeded)
            val progressOne = progressZero.toBuilder().setCurProgress(1).build()
            assertEquals(progressOne, withTimeout(5000) { scope.tasks.getProgress(scope.group, scope.service, "0") })
            val updatedProgress = fixture.controlRange(scope.progressKey("0")).getKvs(0)
            assertEquals(progressOne.toByteString(), updatedProgress.value)
            assertEquals(2L, updatedProgress.version)
            assertEquals(rawProgress.createRevision, updatedProgress.createRevision)
            assertTrue(updatedProgress.modRevision > rawProgress.modRevision)
            assertEquals(rawFirst, fixture.controlRange(firstKey).getKvs(0))
            assertEquals(rawSibling, fixture.controlRange(siblingKey).getKvs(0))
        }
    }

    @Test
    fun owningScheduledTaskCancellationRemovesOnlyVersionedOwnedState() = runBlocking {
        EtcdServiceContainerTest.EtcdFixture().use { fixture ->
            val scope = TaskNamespace(fixture)
            val primaryKey = scope.registerTask("primary")
            val siblingKey = scope.registerTask("sibling")
            val parameters = DTaskService.AllocateTaskParam(
                mapOf("input" to Any.pack(StringValue.of("scheduled-測試"))),
                mapOf("finish" to Any.pack(StringValue.of("done"))))
            val schedule = DTaskService.ScheduleTaskParam(1000, Long.MAX_VALUE, parameters)
            val first = withTimeout(5000) { scope.tasks.scheduleTask(scope.group, scope.service, "primary", schedule) }
            assertEquals(0, first.result)
            assertEquals(primaryKey, first.taskPath)
            val firstTask = checkNotNull(first.task)
            assertEquals(1000L, firstTask.value.scheduleConfig.start)
            assertEquals(Long.MAX_VALUE, firstTask.value.scheduleConfig.end)
            assertEquals(parameters.input, firstTask.value.inputsMap)
            assertEquals(parameters.doneAction, firstTask.value.doneActionsMap)
            assertEquals(1L, firstTask.getVersion())
            assertEquals(firstTask.value.toByteString(), fixture.controlRange(primaryKey).getKvs(0).value)
            assertTrue(withTimeout(5000) { scope.tasks.progress(scope.group, scope.service, "primary", 0, 7) }.succeeded)
            val state = scope.tasks.createProgressStateBuilder(firstTask,
                mapOf("checkpoint" to StringValue.of("first-state"))).setTaskStatus(TaskStatus.RUNNING).build()
            withTimeout(5000) { scope.tasks.setProgressState(scope.group, scope.service, state) }
            val firstState = checkNotNull(withTimeout(5000) {
                scope.tasks.getProgressState(scope.group, scope.service, "primary")
            })
            assertEquals(state, firstState.value)
            assertEquals(1L, firstState.getVersion())
            assertEquals(firstTask.getModRevision(), state.taskVersion.revision)
            assertEquals(firstTask.getVersion(), state.taskVersion.taskVersion)
            assertEquals(firstTask.getCreateRevision(), state.taskVersion.taskCreateVersion)
            assertEquals(Any.pack(StringValue.of("first-state")), state.getStatesOrThrow("checkpoint"))
            assertEquals(state.toByteString(), fixture.controlRange(scope.stateKey("primary")).getKvs(0).value)
            val sibling = withTimeout(5000) { scope.tasks.scheduleTask(scope.group, scope.service, "sibling", schedule) }
            val siblingTask = checkNotNull(sibling.task)
            assertTrue(withTimeout(5000) { scope.tasks.progress(scope.group, scope.service, "sibling", 0, 7) }.succeeded)
            withTimeout(5000) { scope.tasks.setProgressState(scope.group, scope.service, siblingTask,
                "checkpoint", StringValue.of("sibling-state")) }
            val siblingBefore = listOf(siblingKey, scope.progressKey("sibling"), scope.stateKey("sibling"))
                .associateWith { fixture.controlRange(it).getKvs(0) }
            val rescheduled = withTimeout(5000) { scope.tasks.scheduleTask(scope.group, scope.service, "primary",
                schedule.copy(start = 2000)) }
            val current = checkNotNull(rescheduled.task)
            assertEquals(2L, current.getVersion())
            assertEquals(firstTask.getCreateRevision(), current.getCreateRevision())
            assertTrue(current.getModRevision() > firstTask.getModRevision())
            assertFalse(withTimeout(5000) {
                scope.tasks.versionDeleteTask(scope.group, scope.service, firstTask, includeSubResources = true)
            })
            assertEquals(current.value.toByteString(), fixture.controlRange(primaryKey).getKvs(0).value)
            assertEquals(state.toByteString(), fixture.controlRange(scope.stateKey("primary")).getKvs(0).value)
            assertEquals(0, checkNotNull(withTimeout(5000) {
                scope.tasks.getProgress(scope.group, scope.service, "primary")
            }).curProgress)
            val currentState = scope.tasks.createProgressStateBuilder(current,
                mapOf("checkpoint" to StringValue.of("current-state"))).setTaskStatus(TaskStatus.RUNNING).build()
            withTimeout(5000) { scope.tasks.setProgressState(scope.group, scope.service, currentState) }
            val stateVersion = checkNotNull(withTimeout(5000) {
                scope.tasks.getProgressState(scope.group, scope.service, "primary")
            })
            assertEquals(currentState, stateVersion.value)
            assertEquals(2L, stateVersion.getVersion())
            assertTrue(withTimeout(5000) { scope.tasks.cancelTask(scope.group, scope.service, "primary") })
            for (key in listOf(primaryKey, scope.progressKey("primary"), scope.stateKey("primary"))) {
                assertEquals(0L, fixture.controlRange(key).count)
            }
            assertNull(withTimeout(5000) { scope.tasks.getTask(primaryKey) })
            assertNull(withTimeout(5000) { scope.tasks.getProgress(scope.group, scope.service, "primary") })
            assertNull(withTimeout(5000) { scope.tasks.getProgressState(scope.group, scope.service, "primary") })
            assertEquals(setOf(siblingKey), withTimeout(5000) { scope.tasks.listTasks(scope.group, scope.service) }.keys)
            siblingBefore.forEach { (key, value) -> assertEquals(value, fixture.controlRange(key).getKvs(0)) }
        }
    }

    @Test
    fun controlledHandlerProcessesAndEndsOnlyItsOwnedScheduledTasks() = runBlocking {
        EtcdServiceContainerTest.EtcdFixture().use { fixture ->
            val scope = TaskNamespace(fixture)
            val removedKey = scope.registerTask("remove")
            val retainedKey = scope.registerTask("keep")
            val siblingKey = scope.registerTask("sibling", "other")
            assertEquals(0L, fixture.kv.getPrefix(scope.taskPrefix()).awaitEtcd().count)
            val handled = CopyOnWriteArrayList<DTask>()
            val ended = CopyOnWriteArrayList<DTask>()
            val handler = object : DTaskScheduler.Handler() {
                override fun serviceFilters() = listOf(scope.group to scope.service)
                override fun handleRate() = 0L
                override suspend fun handle(dTask: DTask): Boolean {
                    handled.add(dTask)
                    if (dTask.id == "remove") return false
                    val current = checkNotNull(withTimeout(5000) { scope.tasks.getTask(scope.group, scope.service, dTask.id) })
                    withTimeout(5000) { scope.tasks.setProgressState(scope.group, scope.service, current,
                        "handled", StringValue.of(dTask.id)) }
                    return true
                }
                override suspend fun handleEnd(dTask: DTask) { ended.add(dTask) }
            }
            val boundary = mock(SchedulerService::class.java)
            val jobKey = JobKey("controlled-${UUID.randomUUID()}", "private-fixture")
            val runner = AtomicReference<Function<SchedulerService.RunningState, Boolean>>()
            doAnswer { invocation ->
                assertEquals("xln-dTask-scheduler", invocation.getArgument<String>(0))
                assertEquals(-1L, invocation.getArgument<Long>(2))
                assertEquals(1000L, invocation.getArgument<Long>(3))
                runner.set(invocation.getArgument(4))
                jobKey
            }.`when`(boundary).schedule(anyString(), anyLong(), anyLong(), anyLong(),
                any<Function<SchedulerService.RunningState, Boolean>>())
            val context = GenericApplicationContext()
            var scheduler: DTaskScheduler? = null
            fixture.beforeClientClose(Executable {
                assertTimeoutPreemptively(Duration.ofSeconds(10), Executable { context.close() })
            })
            fixture.beforeClientClose(Executable { assertFalse(context.isActive) })
            fixture.beforeClientClose(Executable { scheduler?.let {
                verify(boundary).deleteJob(jobKey)
                assertTrue((ReflectionTestUtils.getField(it, "taskSchedulerMap") as Map<*, *>).isEmpty())
            } })
            context.registerBean(CommonAnnotationBeanPostProcessor::class.java,
                Supplier { CommonAnnotationBeanPostProcessor() })
            val responses = fixture.responses()
            context.registerBean(DTaskScheduler::class.java, Supplier {
                DTaskScheduler(scope.tasks, boundary, listOf(handler)).also { scheduler = it }
            })
            assertTimeoutPreemptively(Duration.ofSeconds(10), Executable { context.refresh() })
            val owningScheduler = checkNotNull(scheduler)
            assertNotNull(runner.get())
            val created = awaitEtcdValue("controlled handler service watch created before scheduling") {
                responses.firstOrNull { it.created }
            }
            fixture.trackWatch(created.watchId)
            val schedule = DTaskService.ScheduleTaskParam(0, Long.MAX_VALUE)
            val removed = checkNotNull(withTimeout(5000) {
                scope.tasks.scheduleTask(scope.group, scope.service, "remove", schedule)
            }.task)
            val retained = checkNotNull(withTimeout(5000) {
                scope.tasks.scheduleTask(scope.group, scope.service, "keep", schedule)
            }.task)
            withTimeout(5000) { scope.tasks.scheduleTask(scope.group, "other", "sibling", schedule) }
            val siblingBefore = fixture.controlRange(siblingKey).getKvs(0)
            assertTrue(withTimeout(5000) { scope.tasks.progress(scope.group, scope.service, "keep", 0, 5) }.succeeded)
            awaitEtcdValue("owning scheduler has exactly both acknowledged task events") {
                true.takeIf { schedulerTasks(owningScheduler).keys == setOf(removedKey, retainedKey) }
            }
            fun tick() {
                assertTimeoutPreemptively(Duration.ofSeconds(8), Executable {
                    assertFalse(checkNotNull(runner.get()).apply(SchedulerService.RunningState(
                        SchedulerService.JobState.SCHEDULED, SchedulerService.IntervalState.INTERVAL)))
                })
            }
            tick()
            assertEquals(2, handled.size)
            assertEquals(setOf(removed.value, retained.value), handled.toSet())
            assertTrue(ended.isEmpty())
            assertNull(withTimeout(5000) { scope.tasks.getTask(removedKey) })
            assertEquals(retained.value, checkNotNull(withTimeout(5000) { scope.tasks.getTask(retainedKey) }).value)
            val handledState = checkNotNull(withTimeout(5000) {
                scope.tasks.getProgressState(scope.group, scope.service, "keep")
            })
            val expectedState = scope.tasks.createProgressStateBuilder(retained,
                mapOf("handled" to StringValue.of("keep"))).build()
            assertEquals(expectedState, handledState.value)
            assertEquals(expectedState.toByteString(), fixture.controlRange(scope.stateKey("keep")).getKvs(0).value)
            assertTrue(withTimeout(5000) { scope.tasks.cancelTask(scope.group, scope.service, "keep") })
            awaitEtcdValue("owning scheduler queued the exact retained-task cancellation") {
                @Suppress("UNCHECKED_CAST")
                val queue = ReflectionTestUtils.getField(owningScheduler, "forceTaskEventsQueue")
                    as Collection<DTaskScheduler.TaskEvent>
                queue.firstOrNull { it.key == retainedKey && it.taskType == DTaskScheduler.TaskType.TASK_REMOVED }
            }
            tick()
            assertEquals(listOf(retained.value), ended.toList())
            assertEquals(2, handled.size)
            assertTrue(schedulerTasks(owningScheduler).isEmpty())
            assertNull(withTimeout(5000) { scope.tasks.getProgressState(scope.group, scope.service, "keep") })
            assertNull(withTimeout(5000) { scope.tasks.getProgress(scope.group, scope.service, "keep") })
            tick()
            assertEquals(listOf(retained.value), ended.toList())
            assertEquals(2, handled.size)
            assertEquals(siblingBefore, fixture.controlRange(siblingKey).getKvs(0))
            assertTimeoutPreemptively(Duration.ofSeconds(5), Executable { context.close() })
            verify(boundary).deleteJob(jobKey)
            assertTrue(schedulerTasks(owningScheduler).isEmpty())
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun schedulerTasks(scheduler: DTaskScheduler): Map<String, VersionedProto<DTask>> =
        ReflectionTestUtils.getField(scheduler, "taskSchedulerMap") as Map<String, VersionedProto<DTask>>

    private class TaskNamespace(private val fixture: EtcdServiceContainerTest.EtcdFixture) {
        val root = "task${UUID.randomUUID().toString().replace("-", "")}"
        val group = "group"
        val service = "service"
        val tasks = DTaskService(DTaskConfig().apply { this.root = this@TaskNamespace.root }, fixture.owningClient)

        fun taskPrefix() = "$root.$group.$service.tasks."
        fun progressKey(id: String, service: String = this.service) = "$root.$group.$service.progress.$id"
        fun stateKey(id: String, service: String = this.service) = "$root.$group.$service.state.$id"
        fun registerTask(id: String, service: String = this.service): String {
            fixture.trackKey(progressKey(id, service))
            fixture.trackKey(stateKey(id, service))
            return fixture.trackKey("$root.$group.$service.tasks.$id")
        }
    }
}
