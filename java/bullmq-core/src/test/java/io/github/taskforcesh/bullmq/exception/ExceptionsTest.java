package io.github.taskforcesh.bullmq.exception;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;

/** Unit coverage for the public exception hierarchy and factory methods. */
class ExceptionsTest {

  @Test
  void bullMqExceptionCoversConstructorsCodeAndFactories() {
    Throwable cause = new IOException("io");
    BullMQException plain = new BullMQException("plain");
    assertThat(plain.getMessage()).isEqualTo("plain");
    assertThat(plain.getCode()).isNull();

    BullMQException withCause = new BullMQException("withCause", cause);
    assertThat(withCause.getCause()).isSameAs(cause);
    assertThat(withCause.getCode()).isNull();

    BullMQException coded = new BullMQException("CODE", "coded");
    assertThat(coded.getCode()).isEqualTo("CODE");
    assertThat(coded.getMessage()).isEqualTo("coded");

    BullMQException codedCause = new BullMQException("CODE2", "coded2", cause);
    assertThat(codedCause.getCode()).isEqualTo("CODE2");
    assertThat(codedCause.getCause()).isSameAs(cause);

    assertThat(BullMQException.jobNotFound("j").getCode()).isEqualTo(FinishedErrors.JOB_NOT_FOUND);
    assertThat(BullMQException.jobNotFound("j").getMessage()).contains("j");
    assertThat(BullMQException.jobLocked("j").getCode()).isEqualTo(FinishedErrors.JOB_LOCKED);
    assertThat(BullMQException.jobNotActive("j").getCode())
        .isEqualTo(FinishedErrors.JOB_NOT_ACTIVE);
    assertThat(BullMQException.jobAlreadyFinished("j").getCode())
        .isEqualTo(FinishedErrors.JOB_ALREADY_FINISHED);
    assertThat(BullMQException.parentNotFound("p").getCode())
        .isEqualTo(FinishedErrors.PARENT_NOT_FOUND);
    assertThat(BullMQException.invalidJobState("j", "x").getCode())
        .isEqualTo(FinishedErrors.INVALID_JOB_STATE);
  }

  @Test
  void unrecoverableAndControlFlowExceptionsCoverAllConstructorsAndFactories() {
    Throwable cause = new IllegalStateException("cause");
    UnrecoverableException plain = new UnrecoverableException("msg");
    assertThat(plain.getMessage()).isEqualTo("msg");
    assertThat(plain.getCode()).isNull();

    UnrecoverableException withCause = new UnrecoverableException("msg", cause);
    assertThat(withCause.getCause()).isSameAs(cause);

    UnrecoverableException coded = new UnrecoverableException("CODE", "msg");
    assertThat(coded.getCode()).isEqualTo("CODE");

    UnrecoverableException codedCause = new UnrecoverableException("CODE", "msg", cause);
    assertThat(codedCause.getCode()).isEqualTo("CODE");
    assertThat(codedCause.getCause()).isSameAs(cause);

    assertThat(UnrecoverableException.scriptLoadFailed("s.lua", cause).getCode())
        .isEqualTo("SCRIPT_LOAD_FAILED");
    assertThat(UnrecoverableException.connectionFailed("conn", cause).getCode())
        .isEqualTo("CONNECTION_FAILED");
    assertThat(UnrecoverableException.serializationFailed("ser", cause).getCode())
        .isEqualTo("SERIALIZATION_FAILED");
    assertThat(UnrecoverableException.configurationError("cfg").getCode())
        .isEqualTo("CONFIGURATION_ERROR");

    assertThat(new DelayedException().getMessage()).isEqualTo(DelayedException.DEFAULT_MESSAGE);
    assertThat(new DelayedException("custom-delay").getMessage()).isEqualTo("custom-delay");
    assertThat(new RateLimitException().getMessage()).isEqualTo(RateLimitException.DEFAULT_MESSAGE);
    assertThat(new RateLimitException("custom-limit").getMessage()).isEqualTo("custom-limit");
    assertThat(new WorkerUnrecoverableWrapper().message()).isEqualTo("wrapped");
  }

  private static final class WorkerUnrecoverableWrapper {
    String message() {
      return new io.github.taskforcesh.bullmq.Worker.UnrecoverableException("wrapped").getMessage();
    }
  }
}
