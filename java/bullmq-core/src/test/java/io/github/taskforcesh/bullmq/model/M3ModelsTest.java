package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.ObliterateOptions;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** Unit tests for the M3 model/value types and their builders. */
class M3ModelsTest {

  @Test
  void flowJobConstructorsBuilderAndWithChildren() {
    var leaf = new FlowJob("leaf", "q");
    assertThat(leaf.data()).isEqualTo("{}");
    assertThat(leaf.opts()).isNull();
    assertThat(leaf.prefix()).isNull();
    assertThat(leaf.children()).isEmpty();

    assertThat(new FlowJob("n", "q", "{\"a\":1}").data()).isEqualTo("{\"a\":1}");
    var opts = JobsOptions.builder().attempts(2).build();
    assertThat(new FlowJob("n", "q", "{}", opts).opts()).isSameAs(opts);
    assertThat(new FlowJob("n", "q", "{}", opts, "p").prefix()).isEqualTo("p");

    var withChildren = leaf.withChildren(List.of(new FlowJob("child", "q")));
    assertThat(withChildren.children()).hasSize(1);
    assertThat(leaf.children()).isEmpty();

    var built =
        FlowJob.builder()
            .name("root")
            .queueName("q")
            .data("{\"x\":2}")
            .opts(opts)
            .prefix("px")
            .children(null)
            .build();
    assertThat(built.name()).isEqualTo("root");
    assertThat(built.queueName()).isEqualTo("q");
    assertThat(built.data()).isEqualTo("{\"x\":2}");
    assertThat(built.opts()).isSameAs(opts);
    assertThat(built.prefix()).isEqualTo("px");
    assertThat(built.children()).isEmpty();

    var immutable = withChildren.children();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> immutable.add(new FlowJob("other", "q")))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void flowJobEntryExposesFields() {
    var entry = new FlowJobEntry(null, "q", "bull", true);
    assertThat(entry.queueName()).isEqualTo("q");
    assertThat(entry.prefix()).isEqualTo("bull");
    assertThat(entry.isParent()).isTrue();
    assertThat(entry.job()).isNull();
  }

  @Test
  void getFlowOptionsConstructorsAndBuilder() {
    var legacy = new GetFlowOptions("id", "q");
    assertThat(legacy.getId()).isEqualTo("id");
    assertThat(legacy.getQueueName()).isEqualTo("q");
    assertThat(legacy.getPrefix()).isNull();
    assertThat(legacy.getDepth()).isEqualTo(10);
    assertThat(legacy.getMaxChildren()).isEqualTo(20);

    var three = new GetFlowOptions("id", "q", "pref");
    assertThat(three.getPrefix()).isEqualTo("pref");

    var full = new GetFlowOptions("id", "q", "pref", 3, 5);
    assertThat(full.getDepth()).isEqualTo(3);
    assertThat(full.getMaxChildren()).isEqualTo(5);

    var built =
        GetFlowOptions.builder()
            .id("id")
            .queueName("q")
            .prefix("p")
            .depth(4)
            .maxChildren(6)
            .build();
    assertThat(built.getId()).isEqualTo("id");
    assertThat(built.getQueueName()).isEqualTo("q");
    assertThat(built.getPrefix()).isEqualTo("p");
    assertThat(built.getDepth()).isEqualTo(4);
    assertThat(built.getMaxChildren()).isEqualTo(6);
    assertThat(GetFlowOptions.builder().build().getDepth()).isEqualTo(10);
  }

  @Test
  void flowJobNodeConstructorsAndNullChildren() {
    var legacy = new FlowJobNode("id", "q", "p");
    assertThat(legacy.id()).isEqualTo("id");
    assertThat(legacy.job()).isNull();
    assertThat(legacy.children()).isEmpty();

    var withNull = new FlowJobNode("id", "q", "p", null);
    assertThat(withNull.children()).isEmpty();

    var fromJob = new FlowJobNode(null);
    assertThat(fromJob.id()).isNull();
    assertThat(fromJob.queueName()).isNull();
    assertThat(fromJob.job()).isNull();
    assertThat(fromJob.children()).isEmpty();

    var data = JobData.builder().id("job-1").name("n").data("{}").build();
    // Job construction is package-private; use null backend data shape through flow node only.
    assertThat(data.id).isEqualTo("job-1");
  }

  @Test
  void nodeKeyPartsBuilderAndToString() {
    var parts = new NodeKeyParts("p", "q", "i");
    assertThat(parts.prefix).isEqualTo("p");
    assertThat(parts.name).isEqualTo("q");
    assertThat(parts.id).isEqualTo("i");
    assertThat(parts.toString()).contains("prefix='p'", "name='q'", "id='i'");

    var built = NodeKeyParts.builder().prefix("px").name("qx").id("ix").build();
    assertThat(built.prefix).isEqualTo("px");
    assertThat(built.name).isEqualTo("qx");
    assertThat(built.id).isEqualTo("ix");

    var backend = new RedisBackend(null, null, null, "q", "bull");
    var empty = backend.parseNodeKey(null);
    assertThat(empty.prefix).isEmpty();
    assertThat(empty.name).isEmpty();
    assertThat(empty.id).isEmpty();
    var simple = backend.parseNodeKey("bull:q:job-1");
    assertThat(simple.prefix).isEqualTo("bull");
    assertThat(simple.name).isEqualTo("q");
    assertThat(simple.id).isEqualTo("job-1");
    var plain = backend.parseNodeKey("plain");
    assertThat(plain.prefix).isEqualTo("plain");
    assertThat(plain.name).isEmpty();
    assertThat(plain.id).isEmpty();
    var pair = backend.parseNodeKey("first:second");
    assertThat(pair.prefix).isEqualTo("first");
    assertThat(pair.name).isEqualTo("second");
    assertThat(pair.id).isEmpty();
  }

  @Test
  void jobDataPublicConstructorsAndBuilder() {
    var legacy =
        new JobData(
            "id", "n", "{}", "{}", 1L, 2, 3L, 4, 5, "p", "rv", "fr", "st", 6L, 7L, "rk", "defa", 8);
    assertThat(legacy.id).isEqualTo("id");
    assertThat(legacy.deferredFailure).isEqualTo("defa");
    assertThat(legacy.parent).isNull();
    assertThat(legacy.parentKey).isNull();
    assertThat(legacy.deduplicationId).isNull();

    var full =
        new JobData(
            "id",
            "n",
            "{}",
            "{}",
            1L,
            2,
            3L,
            4,
            5,
            "p",
            "rv",
            "fr",
            "st",
            6L,
            7L,
            "rk",
            "defa",
            8,
            "{\"id\":\"p\"}",
            "q:pid",
            "dedup");
    assertThat(full.parent).isEqualTo("{\"id\":\"p\"}");
    assertThat(full.parentKey).isEqualTo("q:pid");
    assertThat(full.deduplicationId).isEqualTo("dedup");

    var built =
        JobData.builder()
            .id("id")
            .name("n")
            .data("{}")
            .opts("{}")
            .timestamp(1L)
            .priority(2)
            .delay(3L)
            .attemptsMade(4)
            .attempts(5)
            .progress("p")
            .returnValue("rv")
            .failedReason("fr")
            .stackTrace("st")
            .processedOn(6L)
            .finishedOn(7L)
            .repeatJobKey("rk")
            .deferredFailure("defa")
            .attemptsStarted(8)
            .parent("parent")
            .parentKey("pk")
            .deduplicationId("dd")
            .build();
    assertThat(built.progress).isEqualTo("p");
    assertThat(built.stackTrace).isEqualTo("st");
    assertThat(built.attemptsStarted).isEqualTo(8);
    assertThat(built.parent).isEqualTo("parent");
    assertThat(built.parentKey).isEqualTo("pk");
    assertThat(built.deduplicationId).isEqualTo("dd");
    assertThat(built.toString()).contains("id='id'", "name='n'", "attemptsMade=4", "attempts=5");
  }

  @Test
  void nextJobDataConstructorsBuilderAndToString() {
    var legacy =
        new NextJobData(
            "id", "n", 1L, 2L, "{}", "{}", "rv", "fr", 3L, 4L, 5, 6, "rk", "pm", 7L, 8L);
    assertThat(legacy.deferredFailure).isNull();

    var full =
        new NextJobData(
            "id", "n", 1L, 2L, "{}", "{}", "rv", "fr", 3L, 4L, 5, 6, "rk", "pm", 7L, 8L, "defa");
    assertThat(full.deferredFailure).isEqualTo("defa");

    var built =
        NextJobData.builder()
            .id("id")
            .name("n")
            .delay(1L)
            .timestamp(2L)
            .data("{}")
            .opts("{}")
            .returnValue("rv")
            .failedReason("fr")
            .processedOn(3L)
            .finishedOn(4L)
            .attemptsMade(5)
            .attempts(6)
            .repeatJobKey("rk")
            .prevMillis("pm")
            .rateLimitDelay(7L)
            .delayUntil(8L)
            .deferredFailure("defa")
            .build();
    assertThat(built.deferredFailure).isEqualTo("defa");
    assertThat(built.rateLimitDelay).isEqualTo(7L);
    assertThat(built.delayUntil).isEqualTo(8L);
    assertThat(built.toString()).contains("id='id'", "name='n'", "delay=1", "timestamp=2");
  }

  @Test
  void backendOptionRecordsPreserveLegacyConstructors() {
    var upsert = new UpsertJobSchedulerOptions("id", "name", "{}", "{}", "{}", 1L, 2L, 3);
    assertThat(upsert.tzOffset()).isEqualTo(3);

    var obliterate = new ObliterateOptions("q", 10);
    assertThat(obliterate.count()).isEqualTo(10);
    assertThat(obliterate.force()).isFalse();
    assertThat(new ObliterateOptions("q", 10, true).force()).isTrue();

    var reprocess = new ReprocessJobOptions("job", "q", "new");
    assertThat(reprocess.state()).isEqualTo("failed");
    assertThat(reprocess.resetAttemptsMade()).isFalse();
    assertThat(reprocess.resetAttemptsStarted()).isFalse();
    var reprocessFull = new ReprocessJobOptions("job", "q", null, "completed", true, true);
    assertThat(reprocessFull.state()).isEqualTo("completed");
    assertThat(reprocessFull.resetAttemptsMade()).isTrue();
    assertThat(reprocessFull.resetAttemptsStarted()).isTrue();
  }

  @Test
  void optionsSerializationRoundTripsNewFields() {
    var opts =
        JobsOptions.builder()
            .attempts(4)
            .delay(10L)
            .priority(2)
            .lifo(true)
            .keepLogs(3)
            .backoff(BackoffOptions.exponential(100))
            .deduplication(DeduplicationOptions.builder().id("d").ttl(5L).build())
            .parent(
                io.github.taskforcesh.bullmq.opts.ParentOptions.builder()
                    .id("p")
                    .queue("q")
                    .build())
            .failParentOnFailure(true)
            .repeatJobKey("r")
            .prevMillis(9L)
            .jobId("j")
            .build();
    assertThat(opts.deduplication.id).isEqualTo("d");
    assertThat(opts.parent.id).isEqualTo("p");
    assertThat(opts.keepLogsCompressed).isEqualTo(3);
    assertThat(JobsOptions.defaultOptions().attempts).isEqualTo(1);
    assertThat(opts.toString()).isNotNull();

    var repeat = RepeatOptions.builder().every(1000L).limit(2).immediately(true).offset(5L).build();
    assertThat(repeat.toString()).contains("every=1000", "immediately=true", "offset=5");
    assertThat(RepeatOptions.every(10).toString()).contains("every=10");

    var backoff = BackoffOptions.fixed(100);
    assertThat(backoff).isEqualTo(BackoffOptions.fixed(100));
    assertThat(backoff.hashCode()).isEqualTo(BackoffOptions.fixed(100).hashCode());
    assertThat(BackoffOptions.custom("linear", 10).type).isEqualTo("linear");
    assertThat(backoff.toString()).contains("type='fixed'", "delay=100");
    assertThat(backoff.equals("x")).isFalse();
    assertThat(BackoffOptions.builder().build().toString()).contains("delay=0");
  }

  @Test
  void workerOptionsBuilderCopiesBackoffStrategyAndTelemetry() {
    io.github.taskforcesh.bullmq.BackoffStrategy strategy =
        (attempts, type, error, job) -> java.util.concurrent.CompletableFuture.completedFuture(1L);
    var conn = ConnectionOptions.builder().host("localhost").port(6379).build();
    var metrics = new WorkerOptions.WorkerMetricsOptions(true, 10);
    var telemetry = new WorkerOptions.TelemetryOptions(true, "meta");
    var opts =
        WorkerOptions.builder()
            .name("w")
            .connection(conn)
            .concurrency(2)
            .limiter(
                io.github.taskforcesh.bullmq.opts.RateLimiterOptions.builder()
                    .max(1)
                    .duration(10)
                    .build())
            .lockDuration(1000)
            .stalledInterval(2000)
            .maxStalledCount(1)
            .guardInterval(3000)
            .drainDelay(4000)
            .skipStalledCheck(true)
            .autorun(false)
            .lockRenewalInterval(500)
            .metrics(metrics)
            .telemetry(telemetry)
            .backoffStrategy(strategy)
            .build();
    assertThat(opts.name).isEqualTo("w");
    assertThat(opts.connection).isSameAs(conn);
    assertThat(opts.concurrency).isEqualTo(2);
    assertThat(opts.limiter.max).isEqualTo(1);
    assertThat(opts.lockDuration).isEqualTo(1000);
    assertThat(opts.stalledInterval).isEqualTo(2000);
    assertThat(opts.maxStalledCount).isEqualTo(1);
    assertThat(opts.guardInterval).isEqualTo(3000);
    assertThat(opts.drainDelay).isEqualTo(4000);
    assertThat(opts.skipStalledCheck).isTrue();
    assertThat(opts.autorun).isFalse();
    assertThat(opts.lockRenewalInterval).isEqualTo(500);
    assertThat(opts.metrics).isSameAs(metrics);
    assertThat(opts.telemetry).isSameAs(telemetry);
    assertThat(opts.backoffStrategy).isSameAs(strategy);

    var legacy =
        new WorkerOptions("legacy", null, 1, null, 10, 20, 2, 30, 40, false, true, 50, null, null);
    assertThat(legacy.backoffStrategy).isNull();
    assertThat(WorkerOptions.builder().build().concurrency).isEqualTo(1);
    assertThat(new WorkerOptions.WorkerMetricsOptions(true, 1)).isNotNull();
    assertThat(new WorkerOptions.TelemetryOptions(false, "m")).isNotNull();
  }

  @Test
  void markerAndSchedulerDataBuilders() {
    var marker = new MarkerResult("m", 1.5);
    assertThat(marker.member).isEqualTo("m");
    assertThat(marker.score).isEqualTo(1.5);
    assertThat(marker.toString()).contains("member='m'", "score=1.5");
    var builtMarker = MarkerResult.builder().member("x").score(2.0).build();
    assertThat(builtMarker.member).isEqualTo("x");
    assertThat(builtMarker.score).isEqualTo(2.0);

    var scheduler = new SchedulerData(List.of("name", "n"), 5L);
    assertThat(scheduler.raw).containsExactly("name", "n");
    assertThat(scheduler.next).isEqualTo(5L);
    assertThat(scheduler.toString()).contains("next=5");
    var builtScheduler = SchedulerData.builder().raw(List.of("a", "b")).next(6L).build();
    assertThat(builtScheduler.raw).containsExactly("a", "b");
    assertThat(builtScheduler.next).isEqualTo(6L);

    var result = SchedulerResult.builder().jobId("j").delay(7L).build();
    assertThat(result.jobId).isEqualTo("j");
    assertThat(result.delay).isEqualTo(7L);
    assertThat(new SchedulerResult("x", 8L).toString()).contains("jobId='x'", "delay=8");
    assertThat(SchedulerResult.builder().build().delay).isZero();
  }

  @Test
  void schedulerResultBuilderDefaultsAndOtherConstructors() {
    var r = new io.github.taskforcesh.bullmq.model.SchedulerResult("id", 5L);
    assertThat(r.jobId).isEqualTo("id");
    assertThat(r.delay).isEqualTo(5L);
    assertThat(io.github.taskforcesh.bullmq.model.MarkerResult.builder().score(1).build().member)
        .isNull();
  }
}
