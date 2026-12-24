package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/** Unit tests for {@link Job} option parsing, factories and helper delegation. */
class JobUnitTest {

  public static final class Unserializable {
    public String getValue() {
      throw new IllegalStateException("cannot serialize");
    }
  }

  private static final class Stub {
    final List<String> calls = new ArrayList<>();
    final List<Object> args = new ArrayList<>();
    Map<String, String> childrenValues = Map.of();
    final IQueueBackend backend;

    Stub() {
      backend =
          (IQueueBackend)
              Proxy.newProxyInstance(
                  IQueueBackend.class.getClassLoader(),
                  new Class<?>[] {IQueueBackend.class},
                  (proxy, method, values) -> {
                    calls.add(method.getName());
                    if (values != null) {
                      for (Object value : values) {
                        args.add(value);
                      }
                    }
                    return switch (method.getName()) {
                      case "addJob" -> CompletableFuture.completedFuture("created-id");
                      case "moveJobFromActiveToWait" -> CompletableFuture.completedFuture(4L);
                      case "getProcessedChildrenValues" ->
                          CompletableFuture.completedFuture(childrenValues);
                      case "removeDeduplicationKey" -> CompletableFuture.completedFuture(1L);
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
  void createForwardsParentFlagsAndBackoffVariants() {
    Stub stub = new Stub();
    var parent =
        ParentOptions.builder()
            .id("parent-id")
            .queue("parent-queue")
            .failParentOnFailure(true)
            .continueParentOnFailure(true)
            .ignoreDependencyOnFailure(true)
            .removeDependencyOnFailure(true)
            .build();
    var opts =
        JobsOptions.builder()
            .timestamp(1234L)
            .attempts(2)
            .delay(50L)
            .priority(3)
            .parent(parent)
            .failParentOnFailure(false)
            .backoff(BackoffOptions.fixed(75))
            .build();

    Job created =
        Job.create(stub.backend, "jobs", "name", "{\"a\":1}", opts).toCompletableFuture().join();

    assertThat(created.getId()).isEqualTo("created-id");
    AddJobOptions forwarded = (AddJobOptions) stub.args.get(0);
    assertThat(forwarded.timestamp()).isEqualTo(1234L);
    assertThat(forwarded.attempts()).isEqualTo(2);
    assertThat(forwarded.delay()).isEqualTo(50L);
    assertThat(forwarded.priority()).isEqualTo(3);
    assertThat(forwarded.backoff()).isEqualTo(BackoffOptions.fixed(75));
    assertThat(forwarded.parent()).isNotNull();
    assertThat(forwarded.parent().id()).isEqualTo("parent-id");
    assertThat(forwarded.parent().queue()).isEqualTo("parent-queue");
    assertThat(forwarded.parent().failParentOnFailure()).isFalse();
    assertThat(forwarded.parent().continueParentOnFailure()).isTrue();
    assertThat(forwarded.parent().ignoreDependencyOnFailure()).isTrue();
    assertThat(forwarded.parent().removeDependencyOnFailure()).isTrue();

    // Numeric backoff and map backoff are coerced into BackoffOptions.
    stub.args.clear();
    Job.create(stub.backend, "jobs", "n", "{}", JobsOptions.builder().backoff(200L).build())
        .toCompletableFuture()
        .join();
    assertThat(((AddJobOptions) stub.args.get(0)).backoff()).isEqualTo(BackoffOptions.fixed(200));

    stub.args.clear();
    var mapBackoff = new LinkedHashMap<String, Object>();
    mapBackoff.put("type", "exponential");
    mapBackoff.put("delay", 100);
    mapBackoff.put("jitter", 0.5d);
    Job.create(stub.backend, "jobs", "n", "{}", JobsOptions.builder().backoff(mapBackoff).build())
        .toCompletableFuture()
        .join();
    BackoffOptions parsedBackoff = ((AddJobOptions) stub.args.get(0)).backoff();
    assertThat(parsedBackoff.type).isEqualTo("exponential");
    assertThat(parsedBackoff.delay).isEqualTo(100L);
    assertThat(parsedBackoff.jitter).isEqualTo(0.5d);
  }

  @Test
  void createUsesDefaultsWhenOptionsAndDataAreMissing() {
    Stub stub = new Stub();
    Job created =
        Job.create(stub.backend, "jobs", "defaults", null, null).toCompletableFuture().join();

    assertThat(created.getDataString()).isEqualTo("{}");
    assertThat(created.attempts()).isEqualTo(1);
    assertThat(created.getData().priority).isZero();
    AddJobOptions forwarded = (AddJobOptions) stub.args.get(0);
    assertThat(forwarded.data()).isEqualTo("{}");
    assertThat(forwarded.attempts()).isEqualTo(1);
  }

  @Test
  void validateOptionsReportsContinueParentConflict() {
    var conflict =
        JobsOptions.builder().continueParentOnFailure(true).ignoreDependencyOnFailure(true).build();
    assertThatThrownBy(() -> Job.validateOptions(conflict, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "The following options cannot be used together: continueParentOnFailure, ignoreDependencyOnFailure");
  }

  @Test
  void fromFlowOptionsHandlesTimestampAndUnserializableParent() {
    Stub stub = new Stub();
    var opts =
        JobsOptions.builder()
            .timestamp(999L)
            .attempts(4)
            .delay(10L)
            .priority(2)
            .repeatJobKey("repeat-key")
            .build();
    Job withParent =
        Job.fromFlowOptions(
            stub.backend,
            "q",
            "id-1",
            "flow-job",
            "{\"x\":1}",
            opts,
            Map.of("id", "parent", "queueKey", "bull:q"),
            "bull:q:parent");
    assertThat(withParent.getData().timestamp).isEqualTo(999L);
    assertThat(withParent.getParentKey()).isEqualTo("bull:q:parent");
    assertThat(withParent.getRepeat()).isNull();
    assertThat(withParent.attempts()).isEqualTo(4);
    assertThat(withParent.getData().opts).contains("repeatJobKey");

    Map<String, Object> cyclic = new LinkedHashMap<>();
    cyclic.put("bad", new Unserializable());
    Job withoutParent =
        Job.fromFlowOptions(stub.backend, "q", "id-2", "flow-job", null, null, cyclic, "bull:q:p");
    assertThat(withoutParent.getParent()).isNull();
    assertThat(withoutParent.getDataString()).isEqualTo("{}");
    assertThat(withoutParent.getData().attempts).isEqualTo(1);
  }

  @Test
  void parsesCompressedOptionsParentAndRepeatFromStoredJson() {
    Stub stub = new Stub();
    String optsJson =
        "{\"de\":{\"id\":\"d1\",\"ttl\":100,\"extend\":true,\"replace\":true,"
            + "\"reschedule\":true,\"keepLastIfActive\":true},"
            + "\"attempts\":5,\"delay\":10,\"priority\":3,"
            + "\"backoff\":{\"type\":\"exponential\",\"delay\":100,\"jitter\":0.25},"
            + "\"lifo\":true,\"kl\":2,\"fpof\":true,\"cpof\":true,\"idof\":true,\"rdof\":true,"
            + "\"rjk\":\"rjk-1\",\"prevMillis\":42,\"jobId\":\"jid-1\","
            + "\"repeat\":{\"pattern\":\"0 * * * *\",\"every\":1000,\"limit\":2,"
            + "\"tz\":\"UTC\",\"startDate\":1,\"endDate\":2,\"immediately\":true,\"offset\":3}}";
    String parentJson =
        "{\"id\":\"p1\",\"queueKey\":\"bull:q\",\"flag\":true,\"count\":2,"
            + "\"nothing\":null,\"nested\":{\"a\":1}}";
    JobData raw =
        JobData.builder()
            .id("job-1")
            .name("parsed")
            .data("{}")
            .opts(optsJson)
            .parent(parentJson)
            .build();

    Job job = Job.fromJson(stub.backend, "q", raw, "job-1");

    assertThat(job.getDataJson()).isEqualTo("{}");
    assertThat(job.getOpts().attempts).isEqualTo(5);
    assertThat(job.getOpts().delay).isEqualTo(10L);
    assertThat(job.getOpts().priority).isEqualTo(3);
    assertThat(job.getOpts().lifo).isTrue();
    assertThat(job.getOpts().keepLogs).isEqualTo(2);
    assertThat(job.getOpts().failParentOnFailure).isTrue();
    assertThat(job.getOpts().continueParentOnFailure).isTrue();
    assertThat(job.getOpts().ignoreDependencyOnFailure).isTrue();
    assertThat(job.getOpts().removeDependencyOnFailure).isTrue();
    assertThat(job.getOpts().repeatJobKey).isEqualTo("rjk-1");
    assertThat(job.getOpts().prevMillis).isEqualTo(42L);
    assertThat(job.getOpts().jobId).isEqualTo("jid-1");
    var dedup = job.getOpts().deduplication;
    assertThat(dedup.id).isEqualTo("d1");
    assertThat(dedup.ttl).isEqualTo(100L);
    assertThat(dedup.extend).isTrue();
    assertThat(dedup.replace).isTrue();
    assertThat(dedup.reschedule).isTrue();
    assertThat(dedup.keepLastIfActive).isTrue();
    assertThat(job.getDeduplicationId()).isEqualTo("d1");
    var backoff = (BackoffOptions) job.getOpts().backoff;
    assertThat(backoff.type).isEqualTo("exponential");
    assertThat(backoff.delay).isEqualTo(100L);
    assertThat(backoff.jitter).isEqualTo(0.25d);

    assertThat(job.getParent()).containsEntry("id", "p1");
    assertThat(job.getParent()).containsEntry("queueKey", "bull:q");
    assertThat(job.getParent()).containsEntry("flag", true);
    assertThat(job.getParent()).containsEntry("count", 2);
    assertThat(job.getParent()).containsKey("nothing");
    assertThat(job.getParent().get("nothing")).isNull();
    assertThat(job.getParent()).containsEntry("nested", "{\"a\":1}");
    assertThat(job.getParentKey()).isEqualTo("bull:q:p1");

    RepeatOptions repeat = job.getRepeat();
    assertThat(repeat.getEvery()).isEqualTo(1000L);
    assertThat(repeat.getCron()).isEqualTo("0 * * * *");
    assertThat(repeat.getLimit()).isEqualTo(2);
    assertThat(repeat.getTz()).isEqualTo("UTC");
    assertThat(repeat.getStartDate()).isEqualTo(1L);
    assertThat(repeat.getEndDate()).isEqualTo(2L);
    assertThat(repeat.getImmediately()).isTrue();
    assertThat(repeat.getOffset()).isEqualTo(3L);
  }

  @Test
  void handlesMalformedOptsAndParentJson() {
    Stub stub = new Stub();

    Job nonObject =
        Job.fromJson(
            stub.backend,
            "q",
            JobData.builder().id("a").name("a").data("{}").opts("[]").parent("[]").build());
    assertThat(nonObject.getOpts().attempts).isNull();
    assertThat(nonObject.getRepeat()).isNull();
    assertThat(nonObject.getParent()).isNull();
    // A non-object parent JSON does not derive a parent key.
    assertThat(nonObject.getParentKey()).isNull();

    Job invalid =
        Job.fromJson(
            stub.backend,
            "q",
            JobData.builder().id("b").name("b").data("{}").opts("{bad").parent("{bad").build());
    assertThat(invalid.getOpts().attempts).isNull();
    assertThat(invalid.getRepeat()).isNull();
    assertThat(invalid.getParent()).isNull();
    assertThat(invalid.option("missing")).isNull();

    Job numericBackoff =
        Job.fromJson(
            stub.backend,
            "q",
            JobData.builder().id("c").name("c").data("{}").opts("{\"backoff\":250}").build());
    assertThat(numericBackoff.getOpts().backoff).isEqualTo(250L);
  }

  @Test
  void helperMethodsDelegateAndCoerceChildrenValues() {
    Stub stub = new Stub();
    Map<String, String> values = new LinkedHashMap<>();
    values.put("empty", "");
    values.put("missing", null);
    values.put("valid", "\"ok\"");
    values.put("broken", "{bad");
    stub.childrenValues = values;
    Job job =
        Job.fromJson(
            stub.backend,
            "q",
            JobData.builder().id("helper").name("helper").data("{}").opts("{}").build());

    Map<String, Object> children = job.getChildrenValues().toCompletableFuture().join();
    assertThat(children).containsEntry("empty", null);
    assertThat(children).containsEntry("missing", null);
    assertThat(children).containsEntry("valid", "ok");
    assertThat(children).containsEntry("broken", "{bad");

    assertThat(job.removeDeduplicationKey().toCompletableFuture().join()).isFalse();
    assertThat(job.moveToWait().toCompletableFuture().join()).isEqualTo(4L);
    assertThat(job.moveToWaitAsync("tok").toCompletableFuture().join()).isEqualTo(4L);
    assertThat(stub.args).contains("0", "tok");
    assertThat(job.toString()).contains("id='helper'", "queue='q'");
  }

  @Test
  void coversRemainingFactoriesOptionsAndDelegations() {
    Stub stub = new Stub();
    ParentOptions parent =
        ParentOptions.builder()
            .id("parent-id")
            .queue("parent-q")
            .failParentOnFailure(true)
            .continueParentOnFailure(true)
            .ignoreDependencyOnFailure(true)
            .removeDependencyOnFailure(true)
            .build();
    Job.create(stub.backend, "q", "n", "{}", JobsOptions.builder().parent(parent).build())
        .toCompletableFuture()
        .join();
    AddJobOptions forwarded = (AddJobOptions) stub.args.get(0);
    assertThat(forwarded.parent().failParentOnFailure()).isTrue();
    assertThat(forwarded.parent().continueParentOnFailure()).isTrue();
    assertThat(forwarded.parent().ignoreDependencyOnFailure()).isTrue();
    assertThat(forwarded.parent().removeDependencyOnFailure()).isTrue();

    String optsJson =
        "{\"flag\":true,\"num\":12,\"text\":\"hi\",\"nested\":{\"a\":1},"
            + "\"keepLogs\":\"5\",\"removeOnComplete\":true,\"removeOnFail\":false,"
            + "\"ignoreDependencyOnFailure\":\"true\",\"rdof\":true,"
            + "\"repeat\":{\"cron\":\"* * * * *\",\"startDate\":10,"
            + "\"endDate\":20,\"immediately\":true,\"limit\":3,\"offset\":4,"
            + "\"every\":1000,\"tz\":\"UTC\"}}";
    JobData raw =
        JobData.builder().id("job-1").name("name").data("{\"x\":1}").opts(optsJson).build();
    Job job = Job.fromJson(stub.backend, "q", raw, "job-1");

    assertThat(job.option("flag")).isEqualTo(true);
    assertThat(job.option("num")).isEqualTo(12);
    assertThat(job.option("text")).isEqualTo("hi");
    assertThat(job.option("nested")).isInstanceOf(Map.class);
    assertThat(job.option("missing")).isNull();
    RepeatOptions repeat = job.getRepeat();
    assertThat(repeat.getCron()).isEqualTo("* * * * *");
    assertThat(repeat.getStartDate()).isEqualTo(10L);
    assertThat(repeat.getEndDate()).isEqualTo(20L);
    assertThat(repeat.getImmediately()).isTrue();
    assertThat(repeat.getLimit()).isEqualTo(3);
    assertThat(repeat.getOffset()).isEqualTo(4L);
    assertThat(repeat.getEvery()).isEqualTo(1000L);
    assertThat(repeat.getTz()).isEqualTo("UTC");

    job.finish(null).toCompletableFuture().join();
    job.complete("rv").toCompletableFuture().join();
    job.complete("rv", "tok").toCompletableFuture().join();
    job.complete("rv", "tok", true).toCompletableFuture().join();
    job.complete("rv", "tok", true, true, 2, Map.of("field", "value")).toCompletableFuture().join();
    job.fail("reason", "trace").toCompletableFuture().join();
    job.fail("reason", "trace", "tok").toCompletableFuture().join();
    job.fail("reason", "trace", "tok", true).toCompletableFuture().join();
    job.fail("reason", "trace", "tok", true, false, 2, Map.of("field", "value"))
        .toCompletableFuture()
        .join();
    job.fail(null, null, null, false, null, 0, null).toCompletableFuture().join();
    job.moveToWaitingChildren(null).toCompletableFuture().join();
    job.moveToWaitingChildren("tok", "child-key").toCompletableFuture().join();
    job.retry(3).toCompletableFuture().join();
    job.retry("failed").toCompletableFuture().join();
    job.addLog("line").toCompletableFuture().join();
    job.log("line").toCompletableFuture().join();
    job.getLogs(0, -1).toCompletableFuture().join();
    job.saveStacktrace("trace").toCompletableFuture().join();
    job.getIgnoredChildrenFailures().toCompletableFuture().join();
    job.removeUnprocessedChildren().toCompletableFuture().join();
    job.remove().toCompletableFuture().join();
    job.remove(false).toCompletableFuture().join();
    job.extendLock("tok", 1000).toCompletableFuture().join();
    job.releaseLock("tok").toCompletableFuture().join();
    job.reprocess("new-id").toCompletableFuture().join();
    job.getDependencyCounts().toCompletableFuture().join();

    Job empty = new Job(stub.backend, "empty", "q", null);
    assertThat(empty.getName()).isNull();
    assertThat(empty.getDataString()).isNull();
    assertThat(empty.attempts()).isEqualTo(1);
    assertThat(empty.attemptsMade()).isZero();
    assertThat(empty.option("missing")).isNull();
  }
}
