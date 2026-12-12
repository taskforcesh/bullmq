package io.github.taskforcesh.bullmq.exception;

/** Exception for unrecoverable errors that should not be retried. */
public class UnrecoverableException extends BullMQException {

  public UnrecoverableException(String message) {
    super(message);
  }

  public UnrecoverableException(String message, Throwable cause) {
    super(message, cause);
  }

  public UnrecoverableException(String code, String message) {
    super(code, message);
  }

  public UnrecoverableException(String code, String message, Throwable cause) {
    super(code, message, cause);
  }

  public static UnrecoverableException scriptLoadFailed(String scriptName, Throwable cause) {
    return new UnrecoverableException(
        "SCRIPT_LOAD_FAILED", "Failed to load script: " + scriptName, cause);
  }

  public static UnrecoverableException connectionFailed(String message, Throwable cause) {
    return new UnrecoverableException("CONNECTION_FAILED", message, cause);
  }

  public static UnrecoverableException serializationFailed(String message, Throwable cause) {
    return new UnrecoverableException("SERIALIZATION_FAILED", message, cause);
  }

  public static UnrecoverableException configurationError(String message) {
    return new UnrecoverableException("CONFIGURATION_ERROR", message);
  }
}
