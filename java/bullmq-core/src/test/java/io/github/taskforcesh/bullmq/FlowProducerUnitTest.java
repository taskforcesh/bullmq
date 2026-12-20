package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.model.FlowJob;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.model.GetFlowOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.NodeKeyParts;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Unit tests for {@link FlowProducer} parent linkage, backoff cloning and flow retrieval. */
class FlowProducerUnitTest {

  private static final class Stub {
    final List<FlowNode> addedFlows = new ArrayList<>();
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
                        yield CompletableFuture.completedFuture(
                            new FlowJobNode("added", "q", "bull"));
                      }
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
                      case "getDependencyKeys" ->
                          CompletableFuture.completedFuture(List.of("bull:q:missing"));
                      case "parseNodeKey" -> new NodeKeyParts("bull", "q", "missing");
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
}
