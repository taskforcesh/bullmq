package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.FlowJob;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.GetFlowOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Integration tests for the M3 {@link FlowProducer} API against a real Redis. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FlowProducerIntegrationTest extends M3RedisTestSupport {

  private static final String QUEUE_NAME = "m3-flow-test";
  private static final String OTHER_QUEUE = "m3-flow-other";

  private RedisBackend backend;
  private FlowProducer producer;

  @BeforeAll
  void setup() {
    backend = createBackend(QUEUE_NAME);
    producer = new FlowProducer(backend, PREFIX);
  }

  @BeforeEach
  void flush() {
    backend.getConnection().flushAll();
  }

  @AfterAll
  void teardown() {
    if (backend != null) {
      backend.close();
    }
  }

  private MoveToActiveOptions moveOptions(String queue, String token) {
    return new MoveToActiveOptions(
        queue, PREFIX + ":" + queue, System.currentTimeMillis(), 0, 30_000L, token, null, 0, 0);
  }

  private FlowJob simpleFlow() {
    var child =
        new FlowJob(
            "child",
            QUEUE_NAME,
            "{\"c\":1}",
            JobsOptions.builder().jobId("flow-child").attempts(2).build());
    return FlowJob.builder()
        .name("parent")
        .queueName(QUEUE_NAME)
        .data("{\"p\":1}")
        .opts(JobsOptions.builder().jobId("flow-parent").build())
        .children(List.of(child))
        .build();
  }

  @Test
  void addFlowCreatesHydratedTreeAndChildrenReferenceParent() {
    FlowJobNode node = await(producer.addFlow(simpleFlow()));

    assertThat(node.id()).isEqualTo("flow-parent");
    assertThat(node.queueName()).isEqualTo(QUEUE_NAME);
    assertThat(node.job()).isNotNull();
    assertThat(node.job().getName()).isEqualTo("parent");
    assertThat(node.job().getDataString()).isEqualTo("{\"p\":1}");
    assertThat(node.children()).hasSize(1);

    FlowJobNode childNode = node.children().get(0);
    assertThat(childNode.id()).isEqualTo("flow-child");
    assertThat(childNode.job().getName()).isEqualTo("child");
    assertThat(childNode.job().attempts()).isEqualTo(2);
    assertThat(childNode.job().getParentKey())
        .isEqualTo(PREFIX + ":" + QUEUE_NAME + ":flow-parent");

    var queueKeys = new QueueKeys(PREFIX, QUEUE_NAME);
    assertThat(backend.getConnection().zsets().zcard(queueKeys.getWaitingChildrenKey().getBytes()))
        .isEqualTo(1L);
    assertThat(backend.getConnection().lists().llen(queueKeys.getWaitKey().getBytes()))
        .isEqualTo(1L);

    JobData parentData = await(backend.getJob("flow-parent"));
    assertThat(parentData.name).isEqualTo("parent");

    JobData childData = await(backend.getJob("flow-child"));
    assertThat(childData.parentKey).isEqualTo(PREFIX + ":" + QUEUE_NAME + ":flow-parent");
    assertThat(childData.parent).contains("\"queueKey\":\"" + PREFIX + ":" + QUEUE_NAME + "\"");
  }

  @Test
  void addFlowAliasBehavesLikeAddFlow() {
    FlowJobNode node = await(producer.add(new FlowJob("only", QUEUE_NAME)));
    assertThat(node.job()).isNotNull();
    assertThat(node.job().getName()).isEqualTo("only");
    assertThat(node.id()).isNotBlank();
  }

  @Test
  void addFlowSupportsCrossQueueChildrenAndPrefixOverrides() {
    var crossPrefix = "custom";
    var child =
        new FlowJob(
            "remote-child",
            OTHER_QUEUE,
            "{\"remote\":true}",
            JobsOptions.builder().jobId("remote-child").build(),
            crossPrefix,
            List.of());
    var root =
        FlowJob.builder()
            .name("root")
            .queueName(QUEUE_NAME)
            .opts(JobsOptions.builder().jobId("cross-root").build())
            .children(List.of(child))
            .build();

    FlowJobNode node = await(producer.addFlow(root));
    assertThat(node.children()).hasSize(1);
    assertThat(node.children().get(0).prefix()).isEqualTo(crossPrefix);
    assertThat(node.children().get(0).queueName()).isEqualTo(OTHER_QUEUE);

    FlowJobNode fetched = await(producer.getFlow(new GetFlowOptions("cross-root", QUEUE_NAME)));
    assertThat(fetched).isNotNull();
    assertThat(fetched.children()).hasSize(1);
    assertThat(fetched.children().get(0).id()).isEqualTo("remote-child");
    assertThat(fetched.children().get(0).queueName()).isEqualTo(OTHER_QUEUE);
    assertThat(fetched.children().get(0).prefix()).isEqualTo(crossPrefix);
  }

  @Test
  void completingChildReleasesParentAndPopulatesChildrenValues() {
    FlowJobNode tree = await(producer.addFlow(simpleFlow()));
    Job child = tree.children().get(0).job();
    Job parent = tree.job();

    await(backend.moveToActive(moveOptions(QUEUE_NAME, "child-token")));
    assertThat(await(child.getState())).isEqualTo(JobState.ACTIVE);
    await(child.complete("\"child-ok\"", "child-token"));

    var queueKeys = new QueueKeys(PREFIX, QUEUE_NAME);
    assertThat(backend.getConnection().zsets().zcard(queueKeys.getWaitingChildrenKey().getBytes()))
        .isZero();
    assertThat(await(parent.getState())).isEqualTo(JobState.WAITING);

    Map<String, Object> values = await(parent.getChildrenValues());
    assertThat(values).hasSize(1);
    assertThat(values.values()).containsExactly("child-ok");

    await(backend.moveToActive(moveOptions(QUEUE_NAME, "parent-token")));
    await(parent.complete("\"parent-ok\"", "parent-token"));
    assertThat(await(parent.getState())).isEqualTo(JobState.COMPLETED);
    assertThat(await(backend.getCompletedCount())).isEqualTo(2L);
  }

  @Test
  void failingChildMovesParentToFailedWhenFailParentOnFailure() throws Exception {
    var child =
        new FlowJob(
            "failing-child",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder().jobId("failing-child").failParentOnFailure(true).build());
    var root =
        FlowJob.builder()
            .name("fragile-parent")
            .queueName(QUEUE_NAME)
            .opts(JobsOptions.builder().jobId("fragile-parent").build())
            .children(List.of(child))
            .build();
    FlowJobNode tree = await(producer.addFlow(root));

    await(backend.moveToActive(moveOptions(QUEUE_NAME, "failing-token")));
    await(tree.children().get(0).job().fail("child-boom", null, "failing-token"));

    assertThat(await(tree.job().getState())).isEqualTo(JobState.WAITING);
    JobData parentData = await(backend.getJob("fragile-parent"));
    assertThat(parentData.deferredFailure).contains("failing-child");

    Queue queue = new Queue(backend, QUEUE_NAME, PREFIX);
    Worker worker =
        Worker.create(
            queue, ignored -> java.util.concurrent.CompletableFuture.completedFuture("ok"));
    worker.start();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        if (await(tree.job().getState()) == JobState.FAILED) {
          break;
        }
        Thread.sleep(50);
      }
    } finally {
      await(worker.close());
    }
    assertThat(await(tree.job().getState())).isEqualTo(JobState.FAILED);
    parentData = await(backend.getJob("fragile-parent"));
    assertThat(parentData.failedReason).contains("failing-child");
  }

  @Test
  void ignoringChildFailureReleasesParentAndRecordsIgnoredFailure() {
    var child =
        new FlowJob(
            "ignored-child",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder().jobId("ignored-child").ignoreDependencyOnFailure(true).build());
    var root =
        FlowJob.builder()
            .name("tolerant-parent")
            .queueName(QUEUE_NAME)
            .opts(JobsOptions.builder().jobId("tolerant-parent").build())
            .children(List.of(child))
            .build();
    FlowJobNode tree = await(producer.addFlow(root));

    await(backend.moveToActive(moveOptions(QUEUE_NAME, "ignored-token")));
    await(tree.children().get(0).job().fail("ignored-boom", null, "ignored-token"));

    assertThat(await(tree.job().getState())).isEqualTo(JobState.WAITING);
    Map<String, String> failures = await(tree.job().getIgnoredChildrenFailures());
    assertThat(failures).hasSize(1);
    assertThat(failures.values()).containsExactly("ignored-boom");
  }

  @Test
  void getFlowRespectsDepthMaxChildrenAndMissingRoot() {
    var child1 =
        new FlowJob("c1", QUEUE_NAME, "{\"n\":1}", JobsOptions.builder().jobId("c1").build());
    var child2 =
        new FlowJob("c2", QUEUE_NAME, "{\"n\":2}", JobsOptions.builder().jobId("c2").build());
    var root =
        FlowJob.builder()
            .name("r")
            .queueName(QUEUE_NAME)
            .data("{\"root\":true}")
            .opts(JobsOptions.builder().jobId("r").build())
            .children(List.of(child1, child2))
            .build();
    await(producer.addFlow(root));

    FlowJobNode full = await(producer.getFlow(new GetFlowOptions("r", QUEUE_NAME)));
    assertThat(full).isNotNull();
    assertThat(full.job().getName()).isEqualTo("r");
    assertThat(full.children()).extracting(FlowJobNode::id).containsExactlyInAnyOrder("c1", "c2");

    FlowJobNode shallow =
        await(
            producer.getFlow(
                GetFlowOptions.builder().id("r").queueName(QUEUE_NAME).depth(1).build()));
    assertThat(shallow.children()).isEmpty();

    FlowJobNode limited =
        await(
            producer.getFlow(
                GetFlowOptions.builder().id("r").queueName(QUEUE_NAME).maxChildren(1).build()));
    assertThat(limited.children()).hasSize(1);

    assertThat(await(producer.getFlow(new GetFlowOptions("missing", QUEUE_NAME)))).isNull();

    assertThatThrownBy(
            () ->
                await(
                    producer.getFlow(
                        GetFlowOptions.builder()
                            .id("r")
                            .queueName(QUEUE_NAME)
                            .maxChildren(0)
                            .build())))
        .hasRootCauseMessage("maxChildren must be positive");

    assertThatThrownBy(() -> await(producer.getFlow(null)))
        .hasRootCauseMessage("options must not be null");
  }

  @Test
  void addFlowRejectsInvalidDeduplicationAndJobIdsBeforeWriting() {
    var dedup = DeduplicationOptions.builder().id("dedup").build();

    var dedupWithChildren =
        new FlowJob(
            "parent",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder().jobId("dedup-parent").deduplication(dedup).build(),
            null,
            List.of(new FlowJob("child", QUEUE_NAME)));
    assertThatThrownBy(() -> await(producer.addFlow(dedupWithChildren)))
        .hasRootCauseMessage("Deduplication cannot be used on flow nodes with children");

    var replaceDedup =
        new FlowJob(
            "node",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder()
                .jobId("replace-node")
                .deduplication(
                    DeduplicationOptions.builder().id("dedup-replace").replace(true).build())
                .build());
    assertThatThrownBy(() -> await(producer.addFlow(replaceDedup)))
        .hasRootCauseMessage("Replace deduplication cannot be used in flows");

    var childDedup =
        new FlowJob(
            "bad-child",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder().jobId("bad-child").deduplication(dedup).build());
    var rootWithDedupChild =
        FlowJob.builder()
            .name("parent")
            .queueName(QUEUE_NAME)
            .opts(JobsOptions.builder().jobId("dedup-root").build())
            .children(List.of(childDedup))
            .build();
    assertThatThrownBy(() -> await(producer.addFlow(rootWithDedupChild)))
        .hasRootCauseMessage("Deduplication cannot be used on flow nodes with a parent");

    var rootWithParentOpt =
        new FlowJob(
            "parented",
            QUEUE_NAME,
            "{}",
            JobsOptions.builder()
                .jobId("parented-node")
                .deduplication(dedup)
                .parent(ParentOptions.builder().id("external").queue(QUEUE_NAME).build())
                .build());
    assertThatThrownBy(() -> await(producer.addFlow(rootWithParentOpt)))
        .hasRootCauseMessage("Deduplication cannot be used on flow nodes with a parent");

    var badId = new FlowJob("bad-id", QUEUE_NAME, "{}", JobsOptions.builder().jobId("a:b").build());
    assertThatThrownBy(() -> await(producer.addFlow(badId)))
        .hasRootCauseMessage("Custom Id cannot contain :");

    assertThatThrownBy(() -> await(producer.addFlow((FlowJob) null)))
        .hasRootCauseMessage("flow must not be null");

    var queueKeys = new QueueKeys(PREFIX, QUEUE_NAME);
    assertThat(backend.getConnection().lists().llen(queueKeys.getWaitKey().getBytes())).isZero();
    assertThat(backend.getConnection().zsets().zcard(queueKeys.getWaitingChildrenKey().getBytes()))
        .isZero();
  }

  @Test
  void addFlowAcceptsRootDeduplicationWithoutChildren() {
    var opts =
        JobsOptions.builder()
            .jobId("dedup-leaf")
            .deduplication(DeduplicationOptions.builder().id("leaf-dedup").build())
            .build();
    FlowJobNode node = await(producer.addFlow(new FlowJob("leaf", QUEUE_NAME, "{}", opts)));
    assertThat(node.id()).isEqualTo("dedup-leaf");
    assertThat(node.job().getDeduplicationId()).isEqualTo("leaf-dedup");
  }
}
