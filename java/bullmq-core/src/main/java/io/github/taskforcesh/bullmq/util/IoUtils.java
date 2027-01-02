package io.github.taskforcesh.bullmq.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** I/O utilities. */
public final class IoUtils {

  private IoUtils() {
    // Utility class
  }

  /** Reads all bytes from an InputStream and returns as String. */
  public static String readFully(InputStream is) throws IOException {
    return new String(readFullyBytes(is), StandardCharsets.UTF_8);
  }

  /** Reads all bytes from an InputStream. */
  public static byte[] readFullyBytes(InputStream is) throws IOException {
    var buffer = new byte[8192];
    var baos = new java.io.ByteArrayOutputStream();
    int read;
    while ((read = is.read(buffer)) != -1) {
      baos.write(buffer, 0, read);
    }
    return baos.toByteArray();
  }

  /** Reads all bytes from an InputStream with a maximum size limit. */
  public static byte[] readFullyBytes(InputStream is, int maxSize) throws IOException {
    var buffer = new byte[8192];
    var baos = new java.io.ByteArrayOutputStream();
    int read;
    int total = 0;
    while ((read = is.read(buffer)) != -1) {
      total += read;
      if (total > maxSize) {
        throw new IOException("Input exceeds maximum size of " + maxSize + " bytes");
      }
      baos.write(buffer, 0, read);
    }
    return baos.toByteArray();
  }
}
