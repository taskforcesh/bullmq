package io.github.taskforcesh.bullmq.crossruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;

/** SA6-03: jobs produced by Java are processed by a Node.js bullmq Worker. */
class JavaProducerNodeWorkerIT extends CrossRuntimeTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  private RedisBackend backend;
  private Queue queue;
  private String queueName;
  private String prefix;

  @BeforeEach
  void setUp() {
    requireCrossRuntimePrerequisites();
    String id = uniqueId();
    queueName = "java-producer-" + id;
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
  void nodeWorkerProcessesJobsProducedByJava() throws Exception {
    int count = 3;
    String jobName = "java-produced";
    String token = "tok42";
    List<String> jobIds = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      Job job =
          await(
              queue.add(
                  jobName,
                  "{\"source\":\"java\",\"index\":" + i + "}",
                  JobsOptions.builder().attempts(2).priority(5 + i).build()));
      jobIds.add(job.getId());
    }

    Map<String, String> env = baseEnv(queueName, prefix);
    env.put("COUNT", String.valueOf(count));
    env.put("JOB_NAME", jobName);
    env.put("TOKEN", token);
    env.put("DONE_KEY", prefix + ":cross-runtime:done:" + queueName);

    String output = runNode("worker-node.js", env, Duration.ofSeconds(60));
    JsonNode summary = JSON.readTree(lastNonBlankLine(output));
    assertThat(summary.get("status").asText()).as("worker output: %s", output).isEqualTo("done");
    assertThat(summary.get("processed").asInt()).isEqualTo(count);
    List<String> reportedIds = new ArrayList<>();
    summary.get("results").forEach(r -> reportedIds.add(r.get("id").asText()));
    assertThat(reportedIds).containsExactlyInAnyOrderElementsOf(jobIds);

    for (int i = 0; i < count; i++) {
      String jobId = jobIds.get(i);
      assertThat(await(queue.getState(jobId))).isEqualTo(JobState.COMPLETED);
      JobData data = await(queue.getJob(jobId));
      assertThat(data).isNotNull();
      assertThat(data.name).isEqualTo(jobName);
      assertThat(data.attempts).isEqualTo(2);
      assertThat(decodeJsonString(data.returnValue))
          .isEqualTo("node-ok:" + token + ":" + jobName + ":" + jobId);

      JsonNode payload = JSON.readTree(data.data);
      assertThat(payload.get("source").asText()).isEqualTo("java");
      assertThat(payload.get("index").asInt()).isEqualTo(i);

      JsonNode opts = JSON.readTree(data.opts);
      assertThat(opts.get("attempts").asInt()).isEqualTo(2);
      assertThat(opts.get("priority").asInt()).isEqualTo(5 + i);
    }
    assertThat(await(queue.getCompletedCount())).isEqualTo(count);
    assertThat(await(queue.getFailedCount())).isZero();
  }

  private static String decodeJsonString(String raw) {
    if (raw == null) {
      return null;
    }
    try {
      JsonNode node = JSON.readTree(raw);
      if (node != null && node.isTextual()) {
        return node.asText();
      }
    } catch (Exception ignored) {
      // Fall back to the raw value when it is not JSON encoded.
    }
    return raw;
  }
}
