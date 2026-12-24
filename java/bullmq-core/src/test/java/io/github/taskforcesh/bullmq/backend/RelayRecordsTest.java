package io.github.taskforcesh.bullmq.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/**
 * Unit coverage for backend option/result records, AddJobOptions builder and interface defaults.
 */
class RelayRecordsTest {

  @Test
  void relayAndBackendRecordsAreConstructedAndExposeValues() {
    assertThat(new RelayAckOptions("ns", "inbox", List.of("1", "2")).ids()).hasSize(2);
    assertThat(new RelayGetResult("data").data()).isEqualTo("data");
    assertThat(new RelayRegisterOptions("node", "ns", 30L).ttl()).isEqualTo(30L);
    assertThat(new RelayRegisterResult("node", 99L).timestamp()).isEqualTo(99L);
    assertThat(new RelayGetOptions("ns", "key").key()).isEqualTo("key");
    assertThat(new RelayTrimOptions("ns", "inbox", 4).count()).isEqualTo(4);
    assertThat(new RelaySweepOptions("ns", 100L).maxAge()).isEqualTo(100L);
    assertThat(new RelaySweepResult(3L).count()).isEqualTo(3L);
    assertThat(new RelayAckResult(2L).count()).isEqualTo(2L);
    assertThat(new RelayRemoveEndpointResult(true).success()).isTrue();
    assertThat(new RelayPublishOptions("ns", "ch", "msg").message()).isEqualTo("msg");
    assertThat(new RelayTouchOptions("ns", "key").key()).isEqualTo("key");
    assertThat(new RelayTrimResult(1L).count()).isEqualTo(1L);
    assertThat(new RelayGetNamespacesResult(List.of("a")).namespaces()).containsExactly("a");
    assertThat(new RelayTouchResult(5L).timestamp()).isEqualTo(5L);
    assertThat(new RelayHeartbeatOptions("node", "ns").namespace()).isEqualTo("ns");
    assertThat(new RelayDeleteRetainedResult(4L).count()).isEqualTo(4L);
    assertThat(new RelaySubscribeResult("sub").subscriptionId()).isEqualTo("sub");
    assertThat(new RelaySubscribeOptions("ns", "ch").channel()).isEqualTo("ch");
    assertThat(new RelayDeleteRetainedOptions("ns", "key").key()).isEqualTo("key");
    assertThat(new RelayRemoveEndpointOptions("ns", "ep").endpointId()).isEqualTo("ep");
    assertThat(new RelayReadInboxResult(List.of("m")).messages()).containsExactly("m");
    assertThat(new RelayPublishResult("id").messageId()).isEqualTo("id");
    assertThat(new RelayUnregisterResult(false).success()).isFalse();
    assertThat(new RelayHeartbeatResult(8L).timestamp()).isEqualTo(8L);
    assertThat(new RelayReadInboxOptions("ns", "inbox", 5).count()).isEqualTo(5);

    assertThat(new ChangeDelayOptions("j", 10L).delay()).isEqualTo(10L);
    assertThat(new RemoveJobsOptions("q", 3, "failed", 1L).state()).isEqualTo("failed");
    assertThat(new AddParentJobOptions("p", "pq", "c", "cq", "n", "{}", "o").childQueue())
        .isEqualTo("cq");
    assertThat(new RemoveChildDependencyOptions("p", "pq", "c", "cq").childQueue()).isEqualTo("cq");
    assertThat(new GetJobsPaginatedOptions(new String[] {"wait"}, 0, 10, true).count())
        .isEqualTo(10);
    assertThat(new MetricsData(1, 2, 3, 4, 5, 6).jobsAdded()).isEqualTo(1);
  }

  @Test
  void addJobOptionsBuilderCoversEverySetter() {
    ParentOptions parent = ParentOptions.builder().id("p").queue("pq").build();
    DeduplicationOptions dedup = DeduplicationOptions.builder().id("d").build();
    BackoffOptions backoff = BackoffOptions.fixed(15);
    AddJobOptions opts =
        AddJobOptions.builder()
            .queueName("q")
            .prefix("pre")
            .name("n")
            .data("{\"a\":1}")
            .opts("{\"b\":2}")
            .jobId("j1")
            .timestamp(100L)
            .priority(2)
            .delay(30L)
            .attempts(4)
            .backoff(backoff)
            .lifo(true)
            .removeOnComplete(true)
            .removeOnFail(5)
            .keepLogs(10)
            .stackTraceLimit(20)
            .sizeLimit(30L)
            .parent(parent)
            .deduplication(dedup)
            .repeatJobKey("rk")
            .prevMillis(40L)
            .build();
    assertThat(opts.queueName()).isEqualTo("q");
    assertThat(opts.prefix()).isEqualTo("pre");
    assertThat(opts.name()).isEqualTo("n");
    assertThat(opts.data()).isEqualTo("{\"a\":1}");
    assertThat(opts.opts()).isEqualTo("{\"b\":2}");
    assertThat(opts.jobId()).isEqualTo("j1");
    assertThat(opts.timestamp()).isEqualTo(100L);
    assertThat(opts.priority()).isEqualTo(2);
    assertThat(opts.delay()).isEqualTo(30L);
    assertThat(opts.attempts()).isEqualTo(4);
    assertThat(opts.backoff()).isSameAs(backoff);
    assertThat(opts.lifo()).isTrue();
    assertThat(opts.removeOnComplete()).isEqualTo(true);
    assertThat(opts.removeOnFail()).isEqualTo(5);
    assertThat(opts.keepLogs()).isEqualTo(10);
    assertThat(opts.stackTraceLimit()).isEqualTo(20);
    assertThat(opts.sizeLimit()).isEqualTo(30L);
    assertThat(opts.parent()).isSameAs(parent);
    assertThat(opts.deduplication()).isSameAs(dedup);
    assertThat(opts.repeatJobKey()).isEqualTo("rk");
    assertThat(opts.prevMillis()).isEqualTo(40L);
  }

  @Test
  void iQueueBackendDefaultsUseKeysAndLegacyMoveToDelayed() {
    QueueKeys keys = new QueueKeys("pre", "q");
    IQueueBackend backend = mock(IQueueBackend.class);
    when(backend.getKeys()).thenReturn(keys);
    when(backend.getQueueName()).thenCallRealMethod();
    when(backend.getPrefix()).thenCallRealMethod();
    assertThat(backend.getQueueName()).isEqualTo("q");
    assertThat(backend.getPrefix()).isEqualTo("pre");

    AtomicReference<MoveToDelayedOptions> captured = new AtomicReference<>();
    when(backend.moveToDelayed(any(MoveToDelayedOptions.class)))
        .thenAnswer(
            invocation -> {
              captured.set(invocation.getArgument(0));
              return CompletableFuture.completedFuture(
                  MoveToFinishedResult.builder().finished(true).build());
            });
    when(backend.moveToDelayed(any(String.class), any(Long.class), any(String.class)))
        .thenCallRealMethod();
    assertThat(backend.moveToDelayed("job1", 500L, "target").toCompletableFuture().join()).isTrue();
    MoveToDelayedOptions options = captured.get();
    assertThat(options.jobId()).isEqualTo("job1");
    assertThat(options.timestamp()).isEqualTo(500L);
    assertThat(options.token()).isEqualTo("0");
    assertThat(options.name()).isEqualTo("bull");
  }
}
