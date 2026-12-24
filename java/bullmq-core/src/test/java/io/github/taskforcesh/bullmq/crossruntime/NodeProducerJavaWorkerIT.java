package io.github.taskforcesh.bullmq.crossruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** SA6-02: jobs produced by Node.js bullmq are processed by a Java Worker. */
class NodeProducerJavaWorkerIT extends CrossRuntimeTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  private RedisBackend backend;
  private Queue queue;
  private String queueName;
  private String prefix;

  @BeforeEach
  void setUp() {
    requireCrossRuntimePrerequisites();
    String id = uniqueId();
    queueName = "node-producer-" + id;
    prefix = "cr" + id;
    backend = createBackend(queueName, prefix);
    queue = new Queue(backend, queueName, prefix);
  }

  @AfterEach
  void tearDown() {
    if (queue != null) {
      try {
        await(queue.obliterate());
      } catch (Exception ignored) {
        // Best effort cleanup of this test's unique queue.
      }
      try {
        queue.close();
      } catch (Exception ignored) {
        // Already closed.
      }
    } else if (backend != null) {
      backend.close();
    }
  }

  @Test
  void javaWorkerProcessesJobsProducedByNode() throws Exception {
    int count = 4;
    Map<String, String> env = baseEnv(queueName, prefix);
    env.put("COUNT", String.valueOf(count));
    env.put("JOB_NAME", "node-produced");

    String output = runNode("producer-node.js", env, Duration.ofSeconds(60));
    JsonNode idsNode = JSON.readTree(lastNonBlankLine(output));
    assertThat(idsNode.isArray()).as("producer output: %s", output).isTrue();
    List<String> jobIds = new ArrayList<>();
    idsNode.forEach(node -> jobIds.add(node.asText()));
    assertThat(jobIds).hasSize(count).doesNotHaveDuplicates();

    Set<String> processed = ConcurrentHashMap.newKeySet();
    CountDownLatch processedLatch = new CountDownLatch(count);
    AtomicReference<Throwable> workerErrors = new AtomicReference<>();
    Worker worker =
        Worker.create(
            queue,
            job -> {
              processed.add(job.getId());
              processedLatch.countDown();
              return CompletableFuture.completedFuture("java-ok:" + job.getId());
            },
            WorkerOptions.builder().concurrency(2).skipStalledCheck(true).build());
    worker.setErrorHandler(workerErrors::set);
    worker.start();
    try {
      assertThat(processedLatch.await(30, TimeUnit.SECONDS))
          .as("Java worker should process all Node jobs; errors=%s", workerErrors.get())
          .isTrue();
      awaitCondition(
          () -> await(queue.getCompletedCount()) >= count,
          20_000,
          "Java worker to complete " + count + " jobs");
      assertThat(processed).containsExactlyInAnyOrderElementsOf(jobIds);
      assertThat(await(queue.getCompletedCount())).isEqualTo(count);
      assertThat(await(queue.getFailedCount())).isZero();

      for (int i = 0; i < count; i++) {
        String jobId = jobIds.get(i);
        assertThat(await(queue.getState(jobId))).isEqualTo(JobState.COMPLETED);
        JobData data = await(queue.getJob(jobId));
        assertThat(data).isNotNull();
        assertThat(data.name).isEqualTo("node-produced");
        assertThat(data.attempts).isEqualTo(3);
        assertThat(data.returnValue).isEqualTo("java-ok:" + jobId);

        JsonNode payload = JSON.readTree(data.data);
        assertThat(payload.get("source").asText()).isEqualTo("node");
        assertThat(payload.get("index").asInt()).isEqualTo(i);

        JsonNode opts = JSON.readTree(data.opts);
        assertThat(opts.get("attempts").asInt()).isEqualTo(3);
        assertThat(opts.get("priority").asInt()).isEqualTo(10 + i);
        assertThat(opts.get("backoff").get("type").asText()).isEqualTo("fixed");
        assertThat(opts.get("backoff").get("delay").asInt()).isEqualTo(50);
      }
    } finally {
      await(worker.close(true));
    }
  }
}
