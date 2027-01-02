package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Unit tests for the internal scheduler rescheduling logic of {@link Worker}. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkerRescheduleUnitTest {

  private static final class Stub {
    volatile boolean scheduler = true;
    volatile CountDownLatch latch = new CountDownLatch(0);
    final List<Object[]> updates = new ArrayList<>();
    final IQueueBackend backend;

    Stub() {
      backend =
          (IQueueBackend)
              Proxy.newProxyInstance(
                  IQueueBackend.class.getClassLoader(),
                  new Class<?>[] {IQueueBackend.class},
                  (proxy, method, args) -> {
                    switch (method.getName()) {
                      case "isJobScheduler" -> {
                        return CompletableFuture.completedFuture(scheduler);
                      }
                      case "updateJobSchedulerNextMillis" -> {
                        updates.add(args);
                        latch.countDown();
                        return CompletableFuture.completedFuture(null);
                      }
                      case "forQueue" -> {
                        return proxy;
                      }
                      default -> {}
                    }
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getReturnType() == int.class) return 0;
                    return CompletableFuture.completedFuture(null);
                  });
    }
  }

  private Stub stub;
  private Worker worker;
  private Method reschedule;
  private AtomicReference<Throwable> errors;

  @BeforeAll
  void setUp() throws Exception {
    stub = new Stub();
    Queue queue = new Queue(stub.backend, "q", "bull");
    errors = new AtomicReference<>();
    worker =
        Worker.create(
            queue,
            ignored -> CompletableFuture.completedFuture("ok"),
            WorkerOptions.builder().skipStalledCheck(true).build());
    worker.setErrorHandler(errors::set);
    reschedule = Worker.class.getDeclaredMethod("rescheduleIfNeeded", Job.class);
    reschedule.setAccessible(true);
  }

  @AfterAll
  void tearDown() throws Exception {
    Method shutdown = Worker.class.getDeclaredMethod("shutdown");
    shutdown.setAccessible(true);
    shutdown.invoke(worker);
  }

  @BeforeEach
  void resetState() {
    stub.scheduler = true;
    stub.updates.clear();
    stub.latch = new CountDownLatch(0);
    errors.set(null);
  }

  private Job jobWithOpts(String schedulerId, String optsJson) {
    return Job.fromJson(
        stub.backend,
        "q",
        JobData.builder()
            .id("job-1")
            .name("repeatable")
            .data("{\"v\":1}")
            .opts(optsJson)
            .repeatJobKey(schedulerId)
            .timestamp(1234L)
            .build(),
        "job-1");
  }

  private void invoke(Job job) throws Exception {
    reschedule.invoke(worker, job);
  }

  @Test
  void skipsWhenNotSchedulerOrNoSchedulerKey() throws Exception {
    stub.scheduler = false;
    stub.latch = new CountDownLatch(1);
    invoke(jobWithOpts("sid", "{\"repeat\":{\"every\":1000}}"));

    Thread.sleep(200);
    assertThat(stub.updates).isEmpty();
    assertThat(errors.get()).isNull();

    stub.scheduler = true;
    invoke(jobWithOpts(null, "{\"repeat\":{\"every\":1000}}"));
    assertThat(stub.updates).isEmpty();
  }

  @Test
  void updatesSchedulerUsingRepeatPrevMillisAndEvery() throws Exception {
    stub.scheduler = true;
    stub.updates.clear();
    stub.latch = new CountDownLatch(1);
    String opts =
        "{\"prevMillis\":777,\"repeat\":{\"every\":1000,\"endDate\":"
            + (System.currentTimeMillis() + 5_000_000L)
            + "}}";
    invoke(jobWithOpts("sid-every", opts));
    assertThat(stub.latch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(errors.get()).isNull();

    Object[] call = stub.updates.get(0);
    assertThat(call[0]).isEqualTo("sid-every");
    long next = (long) call[1];
    assertThat(next).isGreaterThanOrEqualTo(System.currentTimeMillis() - 1000);
    assertThat(call[2]).isEqualTo("{\"v\":1}");
    @SuppressWarnings("unchecked")
    Map<String, Object> updatedOpts = (Map<String, Object>) call[3];
    assertThat(updatedOpts).containsEntry("prevMillis", next);
    assertThat(updatedOpts).containsKey("repeat");
    assertThat(call[4]).isEqualTo("job-1");
  }

  @Test
  void parsesPatternTimezoneStartEndImmediatelyAndOffset() throws Exception {
    stub.scheduler = true;
    stub.updates.clear();
    stub.latch = new CountDownLatch(1);
    long start = System.currentTimeMillis() - 60_000L;
    long end = System.currentTimeMillis() + 86_400_000L;
    String opts =
        "{\"repeat\":{\"pattern\":\"*/1 * * * * *\",\"tz\":\"UTC\",\"startDate\":"
            + start
            + ",\"endDate\":"
            + end
            + ",\"immediately\":false,\"offset\":0,\"prevMillis\":"
            + start
            + "}}";
    invoke(jobWithOpts("sid-cron", opts));
    assertThat(stub.latch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(errors.get()).isNull();
    assertThat(stub.updates).hasSize(1);
    long next = (long) stub.updates.get(0)[1];
    assertThat(next).isGreaterThanOrEqualTo(start);
    assertThat(next).isLessThanOrEqualTo(end);
  }

  @Test
  void fallsBackToRepeatPrevMillisAndTimestamp() throws Exception {
    stub.scheduler = true;
    stub.updates.clear();
    stub.latch = new CountDownLatch(1);
    // No top-level prevMillis: repeat.prevMillis is used.
    String opts =
        "{\"repeat\":{\"every\":1000,\"prevMillis\":1000,\"endDate\":"
            + (System.currentTimeMillis() + 5_000_000L)
            + "}}";
    invoke(jobWithOpts("sid-fallback", opts));
    assertThat(stub.latch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(stub.updates).hasSize(1);

    // Neither prevMillis nor repeat.prevMillis: job timestamp is used.
    stub.updates.clear();
    stub.latch = new CountDownLatch(1);
    String optsNoPrev = "{\"repeat\":{\"every\":1000}}";
    invoke(jobWithOpts("sid-timestamp", optsNoPrev));
    assertThat(stub.latch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(stub.updates).hasSize(1);
  }

  @Test
  void skipsUpdateWhenNextIsNullOrBeyondEndDate() throws Exception {
    stub.scheduler = true;
    stub.updates.clear();
    invoke(jobWithOpts("sid-null", "{\"repeat\":{}}"));
    Thread.sleep(250);
    assertThat(stub.updates).isEmpty();
    assertThat(errors.get()).isNull();

    long now = System.currentTimeMillis();
    String bounded =
        "{\"prevMillis\":" + now + ",\"repeat\":{\"every\":1000,\"endDate\":" + (now + 1) + "}}";
    invoke(jobWithOpts("sid-bounded", bounded));
    Thread.sleep(250);
    assertThat(stub.updates).isEmpty();
    assertThat(errors.get()).isNull();
  }

  @Test
  void reportsErrorsToErrorHandler() throws Exception {
    stub.scheduler = true;
    stub.updates.clear();
    errors.set(null);
    invoke(jobWithOpts("sid-bad", "{\"repeat\":{\"pattern\":\"invalid-cron\"}}"));
    long deadline = System.currentTimeMillis() + 3000;
    while (errors.get() == null && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(errors.get()).isNotNull();
    assertThat(stub.updates).isEmpty();
  }
}
