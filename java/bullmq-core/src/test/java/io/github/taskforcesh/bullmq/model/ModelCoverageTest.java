package io.github.taskforcesh.bullmq.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.MetricsData;
import io.github.taskforcesh.bullmq.opts.JobsOptions;

/** Unit coverage for the model records/builders and their branches. */
class ModelCoverageTest {

  @Test
  void backendCapabilitiesCoversConstructorBuilderAndToString() {
    BackendCapabilities direct = new BackendCapabilities(true, false, true, false, true);
    assertThat(direct.scripts).isTrue();
    assertThat(direct.lua52).isFalse();
    assertThat(direct.cluster).isTrue();
    assertThat(direct.streams).isFalse();
    assertThat(direct.functions).isTrue();

    BackendCapabilities built =
        BackendCapabilities.builder()
            .scripts(false)
            .lua52(false)
            .cluster(true)
            .streams(false)
            .functions(true)
            .build();
    assertThat(built.scripts).isFalse();
    assertThat(built.lua52).isFalse();
    assertThat(built.cluster).isTrue();
    assertThat(built.streams).isFalse();
    assertThat(built.functions).isTrue();
    assertThat(built.toString()).contains("BackendCapabilities{", "functions=true");

    BackendCapabilities defaults = BackendCapabilities.builder().build();
    assertThat(defaults.scripts).isTrue();
    assertThat(defaults.lua52).isTrue();
    assertThat(defaults.cluster).isFalse();
    assertThat(defaults.streams).isTrue();
    assertThat(defaults.functions).isFalse();
  }

  @Test
  void moveToFinishedResultCoversBuilderConstructorAndToString() {
    NextJobData next = NextJobData.builder().id("n1").build();
    MoveToFinishedResult result =
        MoveToFinishedResult.builder()
            .finished(true)
            .removedOnComplete(2L)
            .removedOnFail(3L)
            .parentFailed(true)
            .parentCompleted(false)
            .next(next)
            .finishedOn(1234L)
            .build();
    assertThat(result.finished).isTrue();
    assertThat(result.removedOnComplete).isEqualTo(2L);
    assertThat(result.removedOnFail).isEqualTo(3L);
    assertThat(result.parentFailed).isTrue();
    assertThat(result.parentCompleted).isFalse();
    assertThat(result.next).isSameAs(next);
    assertThat(result.finishedOn).isEqualTo(1234L);
    assertThat(result.toString())
        .contains("MoveToFinishedResult{", "finished=true", "removedOnComplete=2");

    MoveToFinishedResult direct = new MoveToFinishedResult(false, 0, 0, false, true, null, 0);
    assertThat(direct.parentCompleted).isTrue();
    assertThat(direct.toString()).contains("parentCompleted=true");
  }

  @Test
  void jobLogsCoversConstructorBuilderAndToString() {
    JobLogs direct = new JobLogs(List.of("a", "b"), 2L);
    assertThat(direct.logs).containsExactly("a", "b");
    assertThat(direct.count).isEqualTo(2L);
    assertThat(direct.toString()).contains("logs=2", "count=2");

    JobLogs built = JobLogs.builder().logs(List.of("x")).count(7L).build();
    assertThat(built.logs).containsExactly("x");
    assertThat(built.count).isEqualTo(7L);

    JobLogs empty = JobLogs.builder().build();
    assertThat(empty.logs).isNull();
    assertThat(empty.count).isZero();
    assertThat(empty.toString()).contains("logs=0");
  }

  @Test
  void flowNodeCoversAllConstructorsAndWithChildren() {
    JobsOptions opts = JobsOptions.builder().attempts(3).build();
    FlowNode withOpts = new FlowNode("n", "q", "{}", opts);
    assertThat(withOpts.opts()).isSameAs(opts);
    assertThat(withOpts.children()).isEmpty();

    FlowNode withDefaults = new FlowNode("n", "q", "{}");
    assertThat(withDefaults.opts()).isNotNull();

    FlowNode withPrefix = new FlowNode("n", "q", "{}", opts, "p");
    assertThat(withPrefix.prefix()).isEqualTo("p");

    FlowNode child = new FlowNode("c", "q", "{}");
    FlowNode parent = withPrefix.withChildren(List.of(child));
    assertThat(parent.children()).containsExactly(child);
    assertThat(parent.prefix()).isEqualTo("p");
  }

  @Test
  void flowJobAndFlowJobNodeCoverAllConstructorsAndBranches() {
    FlowJob f1 = new FlowJob("n", "q");
    assertThat(f1.data()).isEqualTo("{}");
    FlowJob f2 = new FlowJob("n", "q", "{\"a\":1}");
    assertThat(f2.data()).isEqualTo("{\"a\":1}");
    FlowJob f3 = new FlowJob("n", "q", "{}", JobsOptions.builder().build());
    assertThat(f3.opts()).isNotNull();
    FlowJob f4 = new FlowJob("n", "q", "{}", null, "p");
    assertThat(f4.prefix()).isEqualTo("p");
    FlowJob built =
        FlowJob.builder()
            .name("n")
            .queueName("q")
            .data("{\"x\":2}")
            .opts(null)
            .prefix("pre")
            .children(List.of(f1))
            .build();
    assertThat(built.children()).containsExactly(f1);
    assertThat(built.withChildren(null).children()).isEmpty();

    FlowJobNode leaf = new FlowJobNode("id", "q", "p");
    assertThat(leaf.job()).isNull();
    assertThat(leaf.children()).isEmpty();

    FlowJobNode withChildren = new FlowJobNode("id", "q", "p", List.of(leaf));
    assertThat(withChildren.children()).containsExactly(leaf);

    FlowJobNode nullJob = new FlowJobNode((io.github.taskforcesh.bullmq.Job) null);
    assertThat(nullJob.id()).isNull();
    assertThat(nullJob.queueName()).isNull();
    assertThat(nullJob.children()).isEmpty();

    var backend = (io.github.taskforcesh.bullmq.backend.IQueueBackend) null;
    io.github.taskforcesh.bullmq.Job job =
        io.github.taskforcesh.bullmq.Job.fromJson(
            backend, "q", JobData.builder().id("j1").name("n").data("{}").opts("{}").build());
    FlowJobNode jobNode = new FlowJobNode(job, List.of(leaf));
    assertThat(jobNode.id()).isEqualTo("j1");
    assertThat(jobNode.queueName()).isEqualTo("q");
    assertThat(jobNode.job()).isSameAs(job);
    assertThat(jobNode.children()).containsExactly(leaf);
  }

  @Test
  void eventEntryCoversEveryBuilderSetterAndToString() {
    EventEntry entry =
        EventEntry.builder()
            .id("1-0")
            .event("completed")
            .jobId("j1")
            .jobName("name")
            .jobData("{\"a\":1}")
            .jobOpts("{}")
            .timestamp(100L)
            .attemptsMade(2)
            .returnValue("ok")
            .failedReason("bad")
            .stackTrace("trace")
            .prev("prev")
            .next("next")
            .progress("50")
            .delay(25L)
            .priority(3)
            .count(4)
            .deduplicationId("dd")
            .deduplicatedJobId("dj")
            .build();
    assertThat(entry.id).isEqualTo("1-0");
    assertThat(entry.event).isEqualTo("completed");
    assertThat(entry.jobData).isEqualTo("{\"a\":1}");
    assertThat(entry.jobOpts).isEqualTo("{}");
    assertThat(entry.stackTrace).isEqualTo("trace");
    assertThat(entry.next).isEqualTo("next");
    assertThat(entry.priority).isEqualTo(3);
    assertThat(entry.count).isEqualTo(4L);
    assertThat(entry.deduplicationId).isEqualTo("dd");
    assertThat(entry.deduplicatedJobId).isEqualTo("dj");
    assertThat(entry.toString()).contains("EventEntry{", "id='1-0'", "event='completed'");
    EventEntry legacy =
        new EventEntry(
            "2-0", "added", "j1", "name", "{}", "{}", 1L, 0, null, null, null, null, null, null, 0L,
            0);
    assertThat(legacy.count).isZero();
    assertThat(legacy.deduplicationId).isNull();
    assertThat(legacy.deduplicatedJobId).isNull();
  }

  @Test
  void jobStateCoversParsingAccessorsAndToString() {
    assertThat(JobState.fromString(null)).isEqualTo(JobState.UNKNOWN);
    assertThat(JobState.fromString("waiting")).isEqualTo(JobState.WAITING);
    assertThat(JobState.fromString("PRIORITIZED")).isEqualTo(JobState.WAITING);
    assertThat(JobState.fromString("waiting-children")).isEqualTo(JobState.WAITING);
    assertThat(JobState.fromString("nope")).isEqualTo(JobState.UNKNOWN);
    assertThat(JobState.ACTIVE.getValue()).isEqualTo("active");
    assertThat(JobState.ACTIVE.toString()).isEqualTo("active");
  }

  @Test
  void miscellaneousRecordsAndOptionsCoverConstructionAndToString() {
    GetFlowOptions g1 =
        GetFlowOptions.builder().id("i").queueName("q").prefix("p").depth(3).maxChildren(4).build();
    assertThat(g1.getId()).isEqualTo("i");
    assertThat(g1.getQueueName()).isEqualTo("q");
    assertThat(g1.getPrefix()).isEqualTo("p");
    assertThat(g1.getDepth()).isEqualTo(3);
    assertThat(g1.getMaxChildren()).isEqualTo(4);
    GetFlowOptions g2 = new GetFlowOptions("i", "q", "p");
    assertThat(g2.getDepth()).isEqualTo(10);
    GetFlowOptions g3 = new GetFlowOptions("i", "q", "p", 1, 2);
    assertThat(g3.getMaxChildren()).isEqualTo(2);
    new GetFlowOptions("i", "q");

    MarkerResult marker = MarkerResult.builder().member("m").score(1.5).build();
    assertThat(marker.toString()).contains("MarkerResult{", "member='m'", "score=1.5");
    new MarkerResult("m", 2.0);

    SchedulerData sd = SchedulerData.builder().raw(List.of("r")).next(5L).build();
    assertThat(sd.toString()).contains("SchedulerData{", "next=5");
    new SchedulerData(List.of(), 0L);

    SchedulerResult sr = SchedulerResult.builder().jobId("j").delay(2L).build();
    assertThat(sr.toString()).contains("SchedulerResult{", "jobId='j'");
    new SchedulerResult("j", 0L);

    NodeKeyParts nkp = NodeKeyParts.builder().prefix("p").name("n").id("i").build();
    assertThat(nkp.toString()).contains("NodeKeyParts{", "prefix='p'", "name='n'", "id='i'");
    new NodeKeyParts("p", "n", "i");

    MetricsData metrics = new MetricsData(1, 2, 3, 4, 5, 6);
    assertThat(metrics.jobsActive()).isEqualTo(6);
    assertThat(
            new AddJobOptions(
                    "n", "{}", null, null, 0, 0, 0, 1, null, false, null, null, 0, 0, 0, null, null,
                    null, 0)
                .name())
        .isEqualTo("n");
  }
}
