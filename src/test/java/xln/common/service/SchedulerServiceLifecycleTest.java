package xln.common.service;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.quartz.CronTrigger;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.quartz.impl.matchers.KeyMatcher;
import org.quartz.listeners.JobListenerSupport;
import org.springframework.context.annotation.CommonAnnotationBeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import xln.common.config.SchedulerConfig;

import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Slf4j
@Timeout(10)
public class SchedulerServiceLifecycleTest {

    @Test
    public void contextCloseShutsDownStartedQuartzScheduler() throws Exception {
        Scheduler scheduler = null;
        var context = new GenericApplicationContext();
        try {
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(SchedulerService.class,
                    () -> new SchedulerService(new SchedulerConfig(), context.getBeanFactory()));
            context.refresh();
            scheduler = (Scheduler) ReflectionTestUtils.getField(context.getBean(SchedulerService.class), "scheduler");
            assertNotNull(scheduler);
            assertTrue(scheduler.isStarted(), "Jakarta initialization must start the owning scheduler");
            assertFalse(scheduler.isShutdown());

            context.close();

            assertTrue(scheduler.isShutdown(), "context close must release the started Quartz scheduler");
        } finally {
            context.close();
            if (scheduler != null && !scheduler.isShutdown()) {
                scheduler.shutdown(true);
            }
        }
    }

    @Test
    @Timeout(40)
    public void scheduledJobCanBeRescheduledAndDeleted() throws Exception {
        try (SchedulerFixture fixture = new SchedulerFixture(new SchedulerConfig())) {
            fixture.start();
            CompletableFuture<SchedulerService.RunningState> first = new CompletableFuture<>();
            CompletableFuture<SchedulerService.RunningState> last = new CompletableFuture<>();
            CompletableFuture<Throwable> callbackFailure = new CompletableFuture<>();
            long interval = 200;
            long initialStart = System.currentTimeMillis() + 100;
            JobKey key = fixture.service.schedule("interval-" + UUID.randomUUID(), initialStart,
                    initialStart + 60_000, interval, state -> {
                        fixture.recordWorker();
                        try {
                            var snapshot = new SchedulerService.RunningState(state.jobState, state.intervalState);
                            first.complete(snapshot);
                            if (state.intervalState == SchedulerService.IntervalState.LAST_INTERVAL) {
                                last.complete(snapshot);
                            }
                            return false;
                        } catch (Throwable failure) {
                            callbackFailure.complete(failure);
                            first.completeExceptionally(failure);
                            last.completeExceptionally(failure);
                            return true;
                        }
                    });
            log.info("SCHEDULER_COMPAT waiting for initial FIRST_INTERVAL");
            SchedulerService.RunningState firstState = first.get(5, TimeUnit.SECONDS);
            assertEquals(SchedulerService.JobState.SCHEDULED, firstState.jobState);
            assertEquals(SchedulerService.IntervalState.FIRST_INTERVAL, firstState.intervalState);
            assertTrue(fixture.scheduler.checkExists(key));
            fixture.scheduler.pauseJob(key);
            List<? extends Trigger> original = fixture.scheduler.getTriggersOfJob(key);
            assertEquals(1, original.size());
            TriggerKey triggerKey = original.get(0).getKey();
            long start = System.currentTimeMillis() + 1000;
            long end = start + 2 * interval + interval / 2;
            // reSchedule currently ignores its interval argument; passing the same value preserves that boundary.
            fixture.service.reSchedule(key, start, end, interval);
            List<? extends Trigger> rescheduled = fixture.scheduler.getTriggersOfJob(key);
            assertEquals(1, rescheduled.size());
            SimpleTrigger trigger = assertInstanceOf(SimpleTrigger.class, rescheduled.get(0));
            assertEquals(triggerKey, trigger.getKey());
            assertEquals(key, trigger.getJobKey());
            assertEquals(new Date(start), trigger.getStartTime());
            assertEquals(new Date(end), trigger.getEndTime());
            assertEquals(interval, trigger.getRepeatInterval());
            fixture.scheduler.resumeJob(key);
            log.info("SCHEDULER_COMPAT waiting for finite rescheduled LAST_INTERVAL");
            SchedulerService.RunningState lastState = last.get(5, TimeUnit.SECONDS);
            assertEquals(SchedulerService.JobState.SCHEDULED, lastState.jobState);
            assertEquals(SchedulerService.IntervalState.LAST_INTERVAL, lastState.intervalState);
            assertNull(callbackFailure.getNow(null), "worker callback failures must reach the owning test");

            long liveStart = System.currentTimeMillis() + 60_000;
            JobKey liveKey = fixture.service.schedule("delete-live-" + UUID.randomUUID(), liveStart,
                    liveStart + 60_000, interval, state -> false);
            assertTrue(fixture.scheduler.checkExists(liveKey), "the separately deleted job must still be live");
            List<? extends Trigger> liveTriggers = fixture.scheduler.getTriggersOfJob(liveKey);
            assertEquals(1, liveTriggers.size());
            fixture.service.deleteJob(liveKey);
            assertFalse(fixture.scheduler.checkExists(liveKey));
            assertTrue(fixture.scheduler.getTriggersOfJob(liveKey).isEmpty());
            for (Trigger liveTrigger : liveTriggers) {
                assertNull(fixture.scheduler.getTrigger(liveTrigger.getKey()), "explicit deletion must remove the live trigger");
            }
            SchedulerService.MySchedulerListener listener = fixture.scheduler.getListenerManager().getSchedulerListeners().stream()
                    .filter(SchedulerService.MySchedulerListener.class::isInstance)
                    .map(SchedulerService.MySchedulerListener.class::cast).findFirst().orElseThrow();
            for (Trigger liveTrigger : liveTriggers) {
                assertDoesNotThrow(() -> fixture.runBounded(() -> {
                    listener.jobUnscheduled(liveTrigger.getKey());
                    return null;
                }), "the owning listener must tolerate the actual already-deleted trigger");
            }
        }
    }

    @Test
    @Timeout(40)
    public void configuredCronJobExecutesAfterInitialization() throws Exception {
        String name = "configured-cron-" + UUID.randomUUID();
        String cron = "0/1 * * * * ?";
        SchedulerConfig.CronSchedule configured = new SchedulerConfig.CronSchedule();
        configured.setJobName(name);
        configured.setJobClassName(HarmlessCronJob.class.getName());
        configured.setCron(cron);
        SchedulerConfig config = new SchedulerConfig();
        config.setCronSchedule(List.of(configured));
        try (SchedulerFixture fixture = new SchedulerFixture(config)) {
            fixture.start();
            JobKey key = new JobKey(name, "XLN");
            assertTrue(fixture.scheduler.checkExists(key));
            assertEquals(HarmlessCronJob.class, fixture.scheduler.getJobDetail(key).getJobClass());
            List<? extends Trigger> triggers = fixture.scheduler.getTriggersOfJob(key);
            assertEquals(1, triggers.size());
            CronTrigger trigger = assertInstanceOf(CronTrigger.class, triggers.get(0));
            assertEquals(cron, trigger.getCronExpression());
            assertEquals(key, trigger.getJobKey());
            CompletableFuture<JobExecutionContext> execution = new CompletableFuture<>();
            JobListenerSupport listener = new JobListenerSupport() {
                @Override
                public String getName() {
                    return "observe-" + name;
                }

                @Override
                public void jobWasExecuted(JobExecutionContext context, JobExecutionException failure) {
                    fixture.recordWorker();
                    try {
                        if (failure != null) {
                            execution.completeExceptionally(failure);
                        } else {
                            execution.complete(context);
                        }
                    } catch (Throwable callbackFailure) {
                        execution.completeExceptionally(callbackFailure);
                    }
                }
            };
            fixture.scheduler.getListenerManager().addJobListener(listener, KeyMatcher.keyEquals(key));
            log.info("SCHEDULER_COMPAT waiting for configured cron execution {}", key);
            JobExecutionContext observed = execution.get(5, TimeUnit.SECONDS);
            assertEquals(key, observed.getJobDetail().getKey());
            assertEquals(trigger.getKey(), observed.getTrigger().getKey());
            assertEquals(HarmlessCronJob.class, observed.getJobDetail().getJobClass());
            assertEquals("configured-cron-executed", observed.getResult());
            assertTrue(fixture.scheduler.getListenerManager().removeJobListener(listener.getName()));
        }
    }

    public static class HarmlessCronJob implements Job {
        @Override
        public void execute(JobExecutionContext context) {
            context.setResult("configured-cron-executed");
        }
    }

    private static final class SchedulerFixture implements AutoCloseable {
        private final GenericApplicationContext context = new GenericApplicationContext();
        private final ExecutorService lifecycle = Executors.newCachedThreadPool();
        private final Set<Thread> workers = ConcurrentHashMap.newKeySet();
        private final Thread ownerThread = Thread.currentThread();
        private final SchedulerService service;
        private Scheduler scheduler;

        private SchedulerFixture(SchedulerConfig config) {
            config.setEnable(true);
            config.setThreadCount(1);
            service = new SchedulerService(config, context.getBeanFactory());
            context.registerBean(CommonAnnotationBeanPostProcessor.class);
            context.registerBean(SchedulerService.class, () -> service);
        }

        private void start() throws Exception {
            log.info("SCHEDULER_COMPAT starting narrow owning context");
            runBounded(() -> {
                context.refresh();
                return null;
            });
            scheduler = (Scheduler) ReflectionTestUtils.getField(service, "scheduler");
            assertNotNull(scheduler);
            assertTrue(scheduler.isStarted());
            assertFalse(scheduler.isShutdown());
        }

        private void runBounded(Callable<Void> action) throws Exception {
            Future<Void> result = lifecycle.submit(action);
            try {
                result.get(5, TimeUnit.SECONDS);
            } finally {
                if (!result.isDone()) {
                    result.cancel(true);
                }
            }
        }

        private void recordWorker() {
            Thread callbackThread = Thread.currentThread();
            if (callbackThread != ownerThread) {
                workers.add(callbackThread);
            }
        }

        @Override
        public void close() {
            log.info("SCHEDULER_COMPAT independently closing context, Quartz and observed workers");
            assertAll("independent owning scheduler cleanup",
                    () -> runBounded(() -> {
                        context.close();
                        return null;
                    }),
                    () -> {
                        Scheduler owned = (Scheduler) ReflectionTestUtils.getField(service, "scheduler");
                        if (owned != null) {
                            assertTrue(owned.isShutdown(), "context close must shut down owning Quartz before fallback");
                        }
                    },
                    () -> {
                        Scheduler owned = (Scheduler) ReflectionTestUtils.getField(service, "scheduler");
                        if (owned != null) {
                            runBounded(() -> {
                                owned.shutdown(true);
                                return null;
                            });
                            assertTrue(owned.isShutdown(), "owned Quartz scheduler must shut down");
                        }
                    },
                    () -> assertAll(workers.stream().map(worker -> (Executable) () -> {
                        worker.join(TimeUnit.SECONDS.toMillis(5));
                        assertFalse(worker.isAlive(), "observed Quartz worker must terminate: " + worker.getName());
                    })),
                    () -> {
                        lifecycle.shutdownNow();
                        assertTrue(lifecycle.awaitTermination(5, TimeUnit.SECONDS), "bounded lifecycle executor must terminate");
                    });
        }
    }
}
