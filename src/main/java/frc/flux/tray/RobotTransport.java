package frc.flux.tray;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * Pure low-level transport port to a robot controller (SSH to physical roboRIO/SystemCore or an
 * in-process test adapter). Owns zero safety policy, staging layout, or identity resolution.
 */
public interface RobotTransport {

  /**
   * Captured result of one remote command execution (exit status, text, and lossless raw bytes).
   */
  record ExecResult(int exitCode, String stdout, String stderr, byte[] stdoutBytes) {
    public ExecResult {
      stdout = stdout != null ? stdout : "";
      stderr = stderr != null ? stderr : "";
      stdoutBytes = stdoutBytes != null ? stdoutBytes : stdout.getBytes(StandardCharsets.UTF_8);
    }

    public ExecResult(int exitCode, String stdout, String stderr) {
      this(
          exitCode,
          stdout != null ? stdout : "",
          stderr != null ? stderr : "",
          stdout != null ? stdout.getBytes(StandardCharsets.UTF_8) : new byte[0]);
    }
  }

  /**
   * Target controller platform identifier ({@code "roborio-2026"} or {@code "systemcore-2027"}).
   */
  String platform();

  /** Remote controller home directory ({@code "/home/lvuser"} or {@code "/home/systemcore"}). */
  default String remoteHomeDir() {
    return "systemcore-2027".equalsIgnoreCase(platform()) ? "/home/systemcore" : "/home/lvuser";
  }

  /** Returns {@code true} if the controller responds to a transport reachability probe. */
  boolean isReachable();

  /**
   * Returns {@code true} if the controller responds within {@code timeout} (defaults to {@link
   * #isReachable()} for in-memory adapters).
   */
  default boolean isReachable(Duration timeout) {
    return isReachable();
  }

  /** Currently preferred or last-connected controller host address. */
  String activeHost();

  /** Ordered candidate controller hosts used for discovery and NT4 connection attempts. */
  default List<String> candidateHosts() {
    String host = activeHost();
    return (host == null || host.isBlank()) ? List.of() : List.of(host);
  }

  /** Hints the active host from an external discovery source (such as a live NT4 connection). */
  default void preferHost(String host) {}

  /**
   * Pins all subsequent transport operations to a single discovered or explicit controller host so
   * an in-flight check or repair never switches routes (e.g. USB to radio) mid-operation. Returns
   * {@code false} only when no candidate host was reachable within {@code timeout}.
   */
  default boolean pinDiscoveredHost(Duration timeout) {
    return true;
  }

  /** Pins all subsequent operations to {@code host} until {@link #unpinHost()} is called. */
  default void pinHost(String host) {}

  /** Releases any host pin set by {@link #pinDiscoveredHost} or {@link #pinHost}. */
  default void unpinHost() {}

  /** Returns the currently pinned host, or {@code null} when unpinned. */
  default String pinnedHost() {
    return null;
  }

  /** Forcibly terminates any in-flight transport subprocesses or I/O streams. */
  default void abortActiveOperations() {}

  /** Registers an optional byte-count callback updated during streaming {@code put}/{@code get}. */
  default void setTransferByteListener(LongConsumer listener) {}

  /** Executes a remote POSIX shell command with optional binary stdin and timeout. */
  ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout) throws IOException;

  /** Executes a remote POSIX shell command with no stdin. */
  default ExecResult exec(String remoteCommand, Duration timeout) throws IOException {
    return exec(remoteCommand, null, timeout);
  }

  /** Streams {@code localFile} to {@code remotePath}, optionally gated by {@code preCommand}. */
  ExecResult put(Path localFile, String remotePath, String preCommand, Duration timeout)
      throws IOException;

  /**
   * Streams {@code remotePath} directly to {@code localTargetFile}, optionally gated by {@code
   * preCommand}.
   */
  ExecResult get(String remotePath, Path localTargetFile, String preCommand, Duration timeout)
      throws IOException;
}
