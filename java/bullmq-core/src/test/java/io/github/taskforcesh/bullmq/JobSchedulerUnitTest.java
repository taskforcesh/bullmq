package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.model.MarkerResult;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/** Unit tests for {@link JobScheduler} helpers and request construction. */
class JobSchedulerUnitTest {

  private static final class Stub {
    final List<UpsertJobSchedulerOptions> upserts = new ArrayList<>();
    final IQueueBackend backend;

    Stub() {
      backend =
          (IQueueBackend)
              Proxy.newProxyInstance(
                  IQueueBackend.class.getClassLoader(),
                  new Class<?>[] {IQueueBackend.class},
                  (proxy, method, args) -> {
                    return switch (method.getName()) {
                      case "upsertJobScheduler" -> {
                        var options = (UpsertJobSchedulerOptions) args[0];
                        upserts.add(options);
                        yield CompletableFuture.completedFuture(
                            new SchedulerResult("job-" + options.schedulerId(), 123L));
                      }
                      case "getNextDelayedJobTimestamp" ->
                          CompletableFuture.completedFuture(List.of(new MarkerResult("m", 1.0)));
                      case "getJobSchedulers" ->
                          CompletableFuture.completedFuture(
                              List.of(new SchedulerData(List.of(), 0L)));
                      case "forQueue" -> proxy;
                      default -> {
                        if (method.getReturnType() == boolean.class) yield false;
                        if (method.getReturnType() == long.class) yield 0L;
                        if (method.getReturnType() == int.class) yield 0;
                        yield CompletableFuture.completedFuture(null);
                      }
                    };
                  });
    }
  }

  @Test
  void constructorsDelegatesAndConvenienceFactoryWork() {
    Stub stub = new Stub();
    JobScheduler defaultPrefix = new JobScheduler(stub.backend, "q");
    assertThat(defaultPrefix.getQueueName()).isEqualTo("q");
    assertThat(defaultPrefix.getSchedulersCount().toCompletableFuture().join()).isNull();
    assertThat(defaultPrefix.getNextDelayedJobTimestamp().toCompletableFuture().join()).hasSize(1);
    assertThat(defaultPrefix.getJobSchedulers(0, 10).toCompletableFuture().join()).hasSize(1);

    RepeatOptions.Builder builder = JobScheduler.repeatOptions();
    assertThat(builder.every(1000).build().getEvery()).isEqualTo(1000L);
  }

  @Test
  void addRepeatableJobBuildsRequestWithOffsetAndTimezone() {
    Stub stub = new Stub();
    JobScheduler scheduler = new JobScheduler(stub.backend, "emails", "custom");
    var options =
        RepeatOptions.builder()
            .tz("America/Sao_Paulo")
            .limit(4)
            .startDate(System.currentTimeMillis() + 60_000L)
            .endDate(System.currentTimeMillis() + 3_600_000L)
            .immediately(false)
            .offset(15L)
            .build();

    SchedulerResult result =
        scheduler.addRepeatableJob("send", "{}", 60_000L, options).toCompletableFuture().join();

    assertThat(result.jobId).startsWith("job-send:every:60000");
    assertThat(stub.upserts).hasSize(1);
    UpsertJobSchedulerOptions upsert = stub.upserts.get(0);
    assertThat(upsert.schedulerId()).isEqualTo("send:every:60000");
    assertThat(upsert.name()).isEqualTo("send");
    assertThat(upsert.data()).isEqualTo("{}");
    assertThat(upsert.opts()).isNull();
    RepeatOptions repeat = RepeatOptions.fromJson(upsert.repeat());
    assertThat(repeat.getEvery()).isEqualTo(60_000L);
    assertThat(repeat.getTz()).isEqualTo("America/Sao_Paulo");
    assertThat(repeat.getLimit()).isEqualTo(4);
    assertThat(repeat.getImmediately()).isFalse();
    assertThat(repeat.getOffset()).isEqualTo(15L);
    assertThat(upsert.tzOffset()).isEqualTo(-10800);
  }

  @Test
  void addRepeatableJobFailsWhenNoOccurrenceFitsBeforeEndDate() {
    Stub stub = new Stub();
    JobScheduler scheduler = new JobScheduler(stub.backend, "q");
    long start = System.currentTimeMillis() + 60_000L;
    var options = RepeatOptions.builder().startDate(start).endDate(start).build();

    assertThatThrownBy(
            () ->
                scheduler
                    .addRepeatableJob("n", "{}", 3_600_000L, options)
                    .toCompletableFuture()
                    .join())
        .hasRootCauseMessage("No repeat occurrence before endDate");
    assertThat(stub.upserts).isEmpty();
  }

  @Test
  void addCronJobBuildsRequestWithFutureStartAndTimezone() {
    Stub stub = new Stub();
    JobScheduler scheduler = new JobScheduler(stub.backend, "reports", "custom");
    long start = System.currentTimeMillis() + 86_400_000L;
    var options = RepeatOptions.builder().startDate(start).tz("Europe/Berlin").limit(2).build();

    scheduler.addCronJob("daily", "{\"ok\":1}", "0 0 * * *", options).toCompletableFuture().join();

    assertThat(stub.upserts).hasSize(1);
    UpsertJobSchedulerOptions upsert = stub.upserts.get(0);
    assertThat(upsert.schedulerId()).isEqualTo("daily:cron:0_0______");
    assertThat(upsert.nextMillis()).isGreaterThanOrEqualTo(start);
    assertThat(upsert.tzOffset()).isNotZero();
    RepeatOptions repeat = RepeatOptions.fromJson(upsert.repeat());
    assertThat(repeat.getCron()).isEqualTo("0 0 * * *");
    assertThat(repeat.getTz()).isEqualTo("Europe/Berlin");
    assertThat(repeat.getLimit()).isEqualTo(2);
    assertThat(repeat.getStartDate()).isEqualTo(start);
  }

  @Test
  void addDelayedJobToleratesInvalidTimezoneAndSanitizesSchedulerId() {
    Stub stub = new Stub();
    JobScheduler scheduler = new JobScheduler(stub.backend, "q");
    var options = RepeatOptions.builder().tz("Not/AZone").build();

    scheduler.addDelayedJob("bad id/name", "{}", -5L, options).toCompletableFuture().join();

    assertThat(stub.upserts).hasSize(1);
    UpsertJobSchedulerOptions upsert = stub.upserts.get(0);
    assertThat(upsert.schedulerId()).isEqualTo("bad_id_name:every:0");
    assertThat(upsert.tzOffset()).isZero();
    assertThat(RepeatOptions.fromJson(upsert.repeat()).getLimit()).isEqualTo(1);
  }

  @Test
  void nextCronMillisComputesAndValidatesEndExclusive() {
    long from = java.time.Instant.parse("2024-01-01T00:00:00Z").toEpochMilli();
    long next = JobScheduler.nextCronMillis("0 0 * * *", "UTC", from);
    assertThat(next).isEqualTo(java.time.Instant.parse("2024-01-02T00:00:00Z").toEpochMilli());
    assertThat(JobScheduler.nextCronMillis("0 0 * * *", "UTC", from, next)).isEqualTo(next);
    assertThatThrownBy(() -> JobScheduler.nextCronMillis("0 0 * * *", "UTC", from, next - 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("No cron occurrence before endDate: 0 0 * * *");
    assertThatThrownBy(() -> JobScheduler.nextCronMillis("0 0 31 2 *", "UTC", from, from + 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("No cron occurrence before endDate: 0 0 31 2 *");
  }
}
