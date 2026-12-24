package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.model.FlowJob;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.model.GetFlowOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.NodeKeyParts;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Unit tests for {@link FlowProducer} parent linkage, validation and flow retrieval. */
class FlowProducerUnitTest {

  private static final class Stub {
    final List<FlowNode> addedFlows = new ArrayList<>();
    List<String> dependencyKeys = List.of("bull:q:missing");
    FlowJobNode addFlowResult = new FlowJobNode("added", "q", "bull");
    List<FlowJobNode> childFlowResult = List.of();
    final IQueueBackend backend;

    Stub() {
      backend =
          (IQueueBackend)
              Proxy.newProxyInstance(
                  IQueueBackend.class.getClassLoader(),
                  new Class<?>[] {IQueueBackend.class},
                  (proxy, method, args) -> {
                    return switch (method.getName()) {
                      case "forQueue" -> proxy;
                      case "addFlow" -> {
                        addedFlows.add((FlowNode) args[0]);
                        yield CompletableFuture.completedFuture(addFlowResult);
                      }
                      case "addChildrenFlow" -> CompletableFuture.completedFuture(childFlowResult);
                      case "getJob" -> {
                        String id = (String) args[0];
                        if ("root".equals(id)) {
                          yield CompletableFuture.completedFuture(
                              JobData.builder()
                                  .id("root")
                                  .name("root")
                                  .data("{}")
                                  .opts("{}")
                                  .build());
                        }
                        yield CompletableFuture.completedFuture(null);
                      }
                      case "getDependencyKeys" -> CompletableFuture.completedFuture(dependencyKeys);
                      case "parseNodeKey" -> new NodeKeyParts("bull", "q", "missing");
                      case "getQueueName" -> "q";
                      default -> {
                        if (method.getReturnType() == void.class) yield null;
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
  void addFlowClonesBackoffOptionsAndAppliesParentDescriptor() {
    Stub stub = new Stub();
    FlowProducer producer = new FlowProducer(stub.backend, "bull");
    var parent =
        ParentOptions.builder()
            .id("external-parent")
            .queue("external-queue")
            .failParentOnFailure(true)
            .continueParentOnFailure(true)
            .ignoreDependencyOnFailure(true)
            .removeDependencyOnFailure(true)
            .build();
    var opts =
        JobsOptions.builder()
            .jobId("root-with-parent")
            .parent(parent)
            .backoff(BackoffOptions.fixed(25))
            .build();

    FlowJobNode node =
        producer
            .addFlow(new FlowJob("root", "jobs", "{\"a\":1}", opts))
            .toCompletableFuture()
            .join();

    assertThat(stub.addedFlows).hasSize(1);
    FlowNode built = stub.addedFlows.get(0);
    assertThat(built.queueName()).isEqualTo("jobs");
    assertThat(built.opts().backoff).isEqualTo(BackoffOptions.fixed(25));
    assertThat(built.opts().parent).isNotNull();
    assertThat(built.opts().jobId).isEqualTo("root-with-parent");

    assertThat(node.job()).isNotNull();
    assertThat(node.job().getParentKey()).isEqualTo("external-queue:external-parent");
    assertThat(node.job().getParent())
        .containsEntry("id", "external-parent")
        .containsEntry("queueKey", "external-queue")
        .containsEntry("fpof", true)
        .containsEntry("cpof", true)
        .containsEntry("idof", true)
        .containsEntry("rdof", true);
  }

  @Test
  void getFlowAsyncOmitsMissingChildrenAndFiltersEmptyChildList() {
    Stub stub = new Stub();
    FlowProducer producer = new FlowProducer(stub.backend, "bull");

    FlowJobNode tree =
        producer.getFlowAsync(new GetFlowOptions("root", "q")).toCompletableFuture().join();

    assertThat(tree).isNotNull();
    assertThat(tree.id()).isEqualTo("root");
    assertThat(tree.children()).isEmpty();
  }

  @Test
  void defaultPrefixDelegatesLegacyOperationsAndAddFlowNode() {
    Stub stub = new Stub();
    FlowProducer producer = new FlowProducer(stub.backend);
    AddJobOptions options = AddJobOptions.builder().name("n").data("{}").build();

    producer.addJob(options).toCompletableFuture().join();
    producer.addJobs(List.of(options)).toCompletableFuture().join();
    producer.addParentJob(null).toCompletableFuture().join();
    producer.removeChildDependency(null).toCompletableFuture().join();
    producer.releaseParentIfNoPendingDependencies("p", "q").toCompletableFuture().join();
    producer.getDependencyCounts("job").toCompletableFuture().join();
    producer.reprocessJob((ReprocessJobOptions) null).toCompletableFuture().join();
    producer.reprocessJob("job", "q", "new-job").toCompletableFuture().join();

    FlowJobNode node =
        producer.addFlow(new FlowNode("root", "q", "{}")).toCompletableFuture().join();
    assertThat(node.id()).isEqualTo("added");
    assertThat(stub.addedFlows).hasSize(1);
  }

  @Test
  void getFlowValidatesNullOrZeroChildrenAndAppliesDefaultPrefixAndDepth() {
    Stub stub = new Stub();
    stub.dependencyKeys = List.of();
    FlowProducer producer = new FlowProducer(stub.backend, "prefix");

    assertThatThrownBy(() -> producer.getFlow(null).toCompletableFuture().join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("options must not be null");
    assertThatThrownBy(
            () ->
                producer
                    .getFlow(new GetFlowOptions("root", "q", null, 0, 0))
                    .toCompletableFuture()
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("maxChildren must be positive");

    FlowJobNode node =
        producer.getFlow(new GetFlowOptions("root", "q", null, 0, 20)).toCompletableFuture().join();
    assertThat(node.id()).isEqualTo("root");
    assertThat(node.prefix()).isEqualTo("prefix");
  }

  @Test
  void addFlowRejectsNullAndDeduplicationMisuse() {
    Stub stub = new Stub();
    FlowProducer producer = new FlowProducer(stub.backend, "bull");

    assertThatThrownBy(() -> producer.addFlow((FlowJob) null).toCompletableFuture().join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("flow must not be null");

    FlowJob child = new FlowJob("child", "q", "{}", JobsOptions.builder().build());
    var dedup = DeduplicationOptions.builder().id("dedup").build();

    FlowJob withChildren =
        new FlowJob(
            "root",
            "q",
            "{}",
            JobsOptions.builder().deduplication(dedup).build(),
            null,
            List.of(child));
    assertThatThrownBy(() -> producer.addFlow(withChildren).toCompletableFuture().join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("Deduplication cannot be used on flow nodes with children");

    FlowJob withReplace =
        new FlowJob(
            "root",
            "q",
            "{}",
            JobsOptions.builder()
                .deduplication(DeduplicationOptions.builder().id("d").replace(true).build())
                .build());
    assertThatThrownBy(() -> producer.addFlow(withReplace).toCompletableFuture().join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("Replace deduplication cannot be used in flows");

    FlowJob childWithDedup =
        new FlowJob("child", "q", "{}", JobsOptions.builder().deduplication(dedup).build());
    FlowJob rootWithChildDedup =
        new FlowJob(
            "root", "q", "{}", JobsOptions.builder().build(), null, List.of(childWithDedup));
    assertThatThrownBy(() -> producer.addFlow(rootWithChildDedup).toCompletableFuture().join())
        .isInstanceOf(CompletionException.class)
        .hasRootCauseMessage("Deduplication cannot be used on flow nodes with a parent");
  }

  @Test
  void buildFlowHydratesNestedChildrenAndNullDataDefaults() {
    Stub stub = new Stub();
    stub.dependencyKeys = List.of();
    FlowProducer producer = new FlowProducer(stub.backend, "bull");
    FlowJob child =
        new FlowJob(
            "child",
            "child-queue",
            "{\"c\":1}",
            JobsOptions.builder().jobId("child-id").attempts(2).build(),
            "custom");
    FlowJob root =
        new FlowJob(
            "root",
            "root-queue",
            null,
            JobsOptions.builder()
                .jobId("root-id")
                .backoff(BackoffOptions.fixed(10))
                .lifo(true)
                .removeOnComplete(true)
                .removeOnFail(false)
                .keepLogs(3)
                .stackTraceLimit(4)
                .sizeLimit(5L)
                .repeatJobKey("repeat-key")
                .prevMillis(6L)
                .timestamp(7L)
                .priority(8)
                .delay(9L)
                .failParentOnFailure(false)
                .continueParentOnFailure(false)
                .ignoreDependencyOnFailure(false)
                .removeDependencyOnFailure(false)
                .build(),
            "custom",
            List.of(child));

    FlowJobNode node = producer.addFlow(root).toCompletableFuture().join();

    assertThat(node.id()).isEqualTo("root-id");
    assertThat(node.prefix()).isEqualTo("custom");
    assertThat(node.job().getDataString()).isEqualTo("{}");
    assertThat(node.job().getOpts().backoff).isEqualTo(BackoffOptions.fixed(10));
    assertThat(node.children()).hasSize(1);
    assertThat(node.children().get(0).id()).isEqualTo("child-id");
    assertThat(node.children().get(0).job().getDataString()).isEqualTo("{\"c\":1}");
    FlowNode builtRoot = stub.addedFlows.get(0);
    assertThat(builtRoot.data()).isEqualTo("{}");
    assertThat(builtRoot.children()).hasSize(1);
    assertThat(builtRoot.children().get(0).name()).isEqualTo("child");
    assertThat(node.children().get(0).job().getParentKey()).contains("root-id");
  }

  @Test
  void legacyFlowListFanOutAndFanInBuildTreeAndIds() {
    Stub stub = new Stub();
    FlowProducer producer = new FlowProducer(stub.backend, "bull");

    assertThat(producer.addFlow((List<AddJobOptions>) null).toCompletableFuture().join()).isEmpty();
    assertThat(producer.addFlow(List.of()).toCompletableFuture().join()).isEmpty();

    stub.addFlowResult =
        new FlowJobNode("root", "q", "bull", List.of(new FlowJobNode("child", "q", "bull")));
    AddJobOptions parentJob =
        AddJobOptions.builder()
            .queueName("q1")
            .prefix("p")
            .name("root")
            .data("{\"r\":1}")
            .jobId("root-id")
            .timestamp(1L)
            .priority(2)
            .delay(3L)
            .attempts(4)
            .backoff(BackoffOptions.exponential(5))
            .lifo(true)
            .removeOnComplete(true)
            .removeOnFail(false)
            .keepLogs(6)
            .stackTraceLimit(7)
            .sizeLimit(8L)
            .parent(ParentOptions.builder().id("parent").queue("parent-q").build())
            .deduplication(DeduplicationOptions.builder().id("dedup").build())
            .repeatJobKey("repeat")
            .prevMillis(9L)
            .build();
    AddJobOptions childJob = AddJobOptions.builder().name("child").data("{}").build();

    List<String> ids = producer.addFlow(List.of(parentJob, childJob)).toCompletableFuture().join();
    assertThat(ids).containsExactly("root", "child");
    FlowNode built = stub.addedFlows.get(stub.addedFlows.size() - 1);
    assertThat(built.opts().jobId).isEqualTo("root-id");
    assertThat(built.opts().parent).isNotNull();
    assertThat(built.children()).hasSize(1);
    assertThat(built.children().get(0).opts().jobId).isNotBlank();

    stub.childFlowResult =
        List.of(
            new FlowJobNode("fan-child-1", "q", "bull"),
            new FlowJobNode("fan-child-2", "q", "bull"));
    List<String> fanOutIds =
        producer
            .addFanOutFlow("parent-id", "parent-q", List.of(childJob, parentJob))
            .toCompletableFuture()
            .join();
    assertThat(fanOutIds).containsExactly("fan-child-1", "fan-child-2");

    stub.addFlowResult = new FlowJobNode("fan-in-id", "q", "bull");
    String fanInId =
        producer
            .addFanInFlow(List.of("pre-1", "pre-2"), List.of("queue-1"), childJob)
            .toCompletableFuture()
            .join();
    assertThat(fanInId).isEqualTo("fan-in-id");
    FlowNode fanInRoot = stub.addedFlows.get(stub.addedFlows.size() - 1);
    assertThat(fanInRoot.children()).hasSize(2);
    assertThat(fanInRoot.children().get(0).queueName()).isEqualTo("queue-1");
    assertThat(fanInRoot.children().get(1).queueName()).isEqualTo("q");
  }
}
