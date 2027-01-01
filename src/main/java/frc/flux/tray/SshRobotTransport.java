package frc.flux.tray;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Pure low-level OpenSSH transport adapter for roboRIO 2.0 ({@code lvuser@}, {@code /home/lvuser})
 * and SystemCore ({@code systemcore@}, {@code /home/systemcore}). Translates {@link RobotTransport}
 * primitives ({@code exec}, {@code put}, {@code get}, {@code isReachable}) into {@code ssh}
 * invocations via an injectable {@link ProcessRunner} port without embedding policy or clocks.
 */
public final class SshRobotTransport implements RobotTransport {

  public static final List<String> ROBORIO_CANDIDATE_HOSTS =
      List.of("10.104.13.2", "172.22.11.2", "roboRIO-10413-FRC.local");

  public static final List<String> SYSTEMCORE_CANDIDATE_HOSTS =
      List.of("10.104.13.2", "172.26.0.1", "172.27.0.1", "172.30.0.1", "robot.local");

  public static final long COMMAND_TIMEOUT_SEC = 15L;
  public static final long TRANSFER_TIMEOUT_SEC = 300L;
  private static final int TCP_PROBE_TIMEOUT_MS = 1_200;

  /** Captured result of one local {@code ssh} subprocess invocation (text + lossless raw bytes). */
  public record ProcessResult(int exitCode, String stdout, String stderr, byte[] stdoutBytes) {
    public ProcessResult {
      stdout = stdout != null ? stdout : "";
      stderr = stderr != null ? stderr : "";
      stdoutBytes = stdoutBytes != null ? stdoutBytes : stdout.getBytes(StandardCharsets.UTF_8);
    }

    public ProcessResult(int exitCode, String stdout, String stderr) {
      this(
          exitCode,
          stdout != null ? stdout : "",
          stderr != null ? stderr : "",
          stdout != null ? stdout.getBytes(StandardCharsets.UTF_8) : new byte[0]);
    }
  }

  /** Port executing {@code ssh} commands (backed by {@link ProcessBuilder} in production). */
  @FunctionalInterface
  public interface ProcessRunner {
    ProcessResult run(List<String> argv, byte[] stdin, Duration timeout) throws IOException;

    /** Streams process stdout directly to {@code stdoutTargetFile} without heap buffering. */
    default ProcessResult runToFile(
        List<String> argv, byte[] stdin, Path stdoutTargetFile, Duration timeout)
        throws IOException {
      ProcessResult res = run(argv, stdin, timeout);
      if (res.exitCode() == 0 && stdoutTargetFile != null) {
        byte[] bytes = res.stdoutBytes() != null ? res.stdoutBytes() : new byte[0];
        Files.write(stdoutTargetFile, bytes);
      }
      return res;
    }
  }

  private final List<String> candidateHosts;
  private volatile String activeHost;
  private volatile String pinnedHost;
  private final String user;
  private final String remoteHomeDir;
  private final String platform;
  private final ProcessRunner processRunner;
  private final Predicate<String> tcpProbe;
  private final boolean usesDefaultSocketProbe;
  private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();
  private volatile LongConsumer transferByteListener = null;

  public SshRobotTransport(String host, boolean isSystemCore) {
    this(
        (host != null && !host.isBlank())
            ? List.of(host.trim())
            : (isSystemCore ? SYSTEMCORE_CANDIDATE_HOSTS : ROBORIO_CANDIDATE_HOSTS),
        isSystemCore,
        null,
        null);
  }

  public SshRobotTransport(List<String> candidateHosts, boolean isSystemCore) {
    this(candidateHosts, isSystemCore, null, null);
  }

  public SshRobotTransport(
      List<String> candidateHosts, boolean isSystemCore, ProcessRunner processRunner) {
    this(candidateHosts, isSystemCore, processRunner, null);
  }

  SshRobotTransport(
      List<String> candidateHosts,
      boolean isSystemCore,
      ProcessRunner processRunner,
      Predicate<String> tcpProbe) {
    List<String> resolved =
        (candidateHosts == null || candidateHosts.isEmpty())
            ? (isSystemCore ? SYSTEMCORE_CANDIDATE_HOSTS : ROBORIO_CANDIDATE_HOSTS)
            : List.copyOf(candidateHosts);
    this.candidateHosts = resolved;
    this.activeHost = resolved.get(0);
    this.user = isSystemCore ? "systemcore" : "lvuser";
    this.remoteHomeDir = isSystemCore ? "/home/systemcore" : "/home/lvuser";
    this.platform = isSystemCore ? "systemcore-2027" : "roborio-2026";
    this.processRunner =
        processRunner != null
            ? processRunner
            : new ProcessRunner() {
              @Override
              public ProcessResult run(List<String> argv, byte[] stdin, Duration timeout)
                  throws IOException {
                return runLocalProcess(argv, stdin, timeout);
              }

              @Override
              public ProcessResult runToFile(
                  List<String> argv, byte[] stdin, Path stdoutTargetFile, Duration timeout)
                  throws IOException {
                return runLocalProcessToFile(argv, stdin, stdoutTargetFile, timeout);
              }
            };
    this.usesDefaultSocketProbe = (tcpProbe == null && processRunner == null);
    this.tcpProbe =
        tcpProbe != null
            ? tcpProbe
            : (processRunner == null
                ? host -> isTcp22Reachable(host, TCP_PROBE_TIMEOUT_MS)
                : ignoredHost -> true);
  }

  public static SshRobotTransport forRoboRioDiscovery() {
    return new SshRobotTransport(ROBORIO_CANDIDATE_HOSTS, false);
  }

  static boolean isWindowsOs() {
    return isWindowsOs(System.getProperty("os.name", ""));
  }

  static boolean isWindowsOs(String osName) {
    return osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
  }

  /**
   * Returns OS-appropriate null known-hosts sink ({@code NUL} on Windows, {@code /dev/null} on
   * POSIX).
   */
  public static String nullKnownHostsPath() {
    return isWindowsOs() ? "NUL" : "/dev/null";
  }

  /**
   * Formats a remote POSIX shell command for {@link ProcessBuilder} on the host OS. On Windows,
   * OpenJDK 17 {@code ProcessImpl.createCommandLine} wraps spaced arguments in double quotes
   * without escaping interior double quotes (JDK-8131908), causing {@code ssh.exe}'s Win32 {@code
   * CommandLineToArgvW} parser to strip quotes from remote shell commands.
   */
  static String formatRemoteCommandForOs(String remoteCmd, boolean isWindows) {
    if (!isWindows || remoteCmd == null || remoteCmd.isEmpty()) {
      return remoteCmd;
    }
    return escapeWindowsRemoteCommandForJdkProcessBuilder(remoteCmd);
  }

  static String escapeWindowsRemoteCommandForJdkProcessBuilder(String remoteCmd) {
    if (remoteCmd == null || remoteCmd.isEmpty()) {
      return remoteCmd;
    }
    StringBuilder out = new StringBuilder(remoteCmd.length() + 16);
    int backslashes = 0;
    for (int i = 0; i < remoteCmd.length(); i++) {
      char c = remoteCmd.charAt(i);
      if (c == '\\') {
        backslashes++;
      } else if (c == '"') {
        for (int b = 0; b < backslashes * 2 + 1; b++) {
          out.append('\\');
        }
        out.append('"');
        backslashes = 0;
      } else {
        for (int b = 0; b < backslashes; b++) {
          out.append('\\');
        }
        backslashes = 0;
        out.append(c);
      }
    }
    for (int b = 0; b < backslashes; b++) {
      out.append('\\');
    }
    String escaped = out.toString();
    // Avoid OpenJDK ProcessImpl appending a single '\' when a quoted arg ends with '\'.
    return escaped.endsWith("\\") ? escaped + " " : escaped;
  }

  /** Builds standard OpenSSH arguments without legacy {@code -O}. */
  public static List<String> buildSshOptions() {
    return buildSshOptions(3);
  }

  static List<String> buildSshOptions(int connectTimeoutSec) {
    int bounded = Math.max(1, Math.min(30, connectTimeoutSec));
    return List.of(
        "-o",
        "ConnectTimeout=" + bounded,
        "-o",
        "StrictHostKeyChecking=no",
        "-o",
        "UserKnownHostsFile=" + nullKnownHostsPath(),
        "-o",
        "LogLevel=ERROR",
        "-o",
        "BatchMode=yes");
  }

  static String shQuote(String s) {
    return "'" + s.replace("'", "'\\''") + "'";
  }

  @Override
  public String platform() {
    return platform;
  }

  @Override
  public String remoteHomeDir() {
    return remoteHomeDir;
  }

  @Override
  public List<String> candidateHosts() {
    return candidateHosts;
  }

  @Override
  public String activeHost() {
    return activeHost;
  }

  @Override
  public void preferHost(String host) {
    if (pinnedHost != null) {
      return;
    }
    if (host == null || host.isBlank()) {
      return;
    }
    String trimmed = host.trim();
    if (!candidateHosts.contains(trimmed)) {
      return;
    }
    if (!trimmed.equals(activeHost)) {
      activeHost = trimmed;
    }
  }

  @Override
  public boolean pinDiscoveredHost(Duration timeout) {
    String already = pinnedHost;
    if (already != null) {
      return probeTcpWithBudget(already, remainingMs(deadlineFrom(timeout)));
    }
    long deadlineNs = deadlineFrom(timeout);
    String found = findReachableHostOrNull(deadlineNs);
    if (found == null) {
      return false;
    }
    pinnedHost = found;
    activeHost = found;
    return true;
  }

  @Override
  public void pinHost(String host) {
    if (host == null || host.isBlank()) {
      return;
    }
    String trimmed = host.trim();
    if (candidateHosts.contains(trimmed)) {
      pinnedHost = trimmed;
      activeHost = trimmed;
    }
  }

  @Override
  public void unpinHost() {
    pinnedHost = null;
  }

  @Override
  public String pinnedHost() {
    return pinnedHost;
  }

  @Override
  public void abortActiveOperations() {
    abortActiveProcesses();
  }

  @Override
  public void setTransferByteListener(LongConsumer listener) {
    this.transferByteListener = listener;
  }

  /**
   * Forcibly terminates a process and any descendants before killing the parent (avoids orphan pipe
   * holds).
   */
  static void destroyProcessTree(Process p) {
    if (p == null) {
      return;
    }
    try {
      p.descendants().forEach(ProcessHandle::destroyForcibly);
    } catch (RuntimeException ignored) {
    }
    p.destroyForcibly();
  }

  /** Forcibly terminates any in-flight {@code ssh} OS subprocesses. */
  public void abortActiveProcesses() {
    for (Process p : activeProcesses) {
      destroyProcessTree(p);
    }
    activeProcesses.clear();
  }

  /** Probes candidate hosts on TCP port 22 and caches the first reachable controller address. */
  public String discoverReachableHost() {
    String pinned = pinnedHost;
    if (pinned != null) {
      return pinned;
    }
    String found = findReachableHostOrNull(Long.MAX_VALUE);
    return found != null ? found : activeHost;
  }

  private String findReachableHostOrNull(long deadlineNs) {
    String pinned = pinnedHost;
    if (pinned != null) {
      return probeTcpWithBudget(pinned, remainingMs(deadlineNs)) ? pinned : null;
    }
    String current = activeHost;
    if (current != null && probeTcpWithBudget(current, remainingMs(deadlineNs))) {
      return current;
    }
    for (String candidate : candidateHosts) {
      if (candidate.equals(current)) {
        continue;
      }
      long rem = remainingMs(deadlineNs);
      if (rem <= 0L) {
        return null;
      }
      if (probeTcpWithBudget(candidate, rem)) {
        activeHost = candidate;
        return candidate;
      }
    }
    return null;
  }

  private boolean probeTcpWithBudget(String host, long remainingMs) {
    if (remainingMs <= 0L) {
      return false;
    }
    if (!usesDefaultSocketProbe) {
      return tcpProbe.test(host);
    }
    int probeMs = (int) Math.max(1L, Math.min(TCP_PROBE_TIMEOUT_MS, remainingMs));
    return isTcp22Reachable(host, probeMs);
  }

  private static long deadlineFrom(Duration timeout) {
    if (timeout == null || timeout.isZero() || timeout.isNegative()) {
      return timeout == null ? Long.MAX_VALUE : System.nanoTime();
    }
    long nanos = timeout.toNanos();
    long now = System.nanoTime();
    return (Long.MAX_VALUE - now > nanos) ? (now + nanos) : Long.MAX_VALUE;
  }

  private static long remainingMs(long deadlineNs) {
    if (deadlineNs == Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    long diff = deadlineNs - System.nanoTime();
    return diff <= 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(diff);
  }

  private static boolean isTcp22Reachable(String host, int timeoutMs) {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(host, 22), Math.max(1, timeoutMs));
      return true;
    } catch (IOException ignored) {
      return false;
    }
  }

  @Override
  public boolean isReachable() {
    return isReachable(Duration.ofSeconds(COMMAND_TIMEOUT_SEC));
  }

  @Override
  public boolean isReachable(Duration timeout) {
    long deadlineNs = deadlineFrom(timeout);
    if (remainingMs(deadlineNs) <= 0L) {
      return false;
    }
    String pinned = pinnedHost;
    if (pinned != null) {
      if (!probeTcpWithBudget(pinned, remainingMs(deadlineNs))) {
        return false;
      }
      return probeSshEcho(pinned, deadlineNs);
    }
    String host = findReachableHostOrNull(deadlineNs);
    if (host == null) {
      return false;
    }
    if (probeSshEcho(host, deadlineNs)) {
      return true;
    }
    for (String candidate : candidateHosts) {
      long rem = remainingMs(deadlineNs);
      if (rem <= 0L) {
        return false;
      }
      if (candidate.equals(host) || !probeTcpWithBudget(candidate, rem)) {
        continue;
      }
      if (probeSshEcho(candidate, deadlineNs)) {
        activeHost = candidate;
        return true;
      }
    }
    return false;
  }

  private boolean probeSshEcho(String host, long deadlineNs) {
    long rem = remainingMs(deadlineNs);
    if (rem <= 0L) {
      return false;
    }
    Duration stepTimeout = Duration.ofMillis(Math.min(rem, COMMAND_TIMEOUT_SEC * 1_000L));
    try {
      ExecResult res = runSshOnHost(host, "echo OK", null, stepTimeout);
      return res.exitCode() == 0 && res.stdout().contains("OK");
    } catch (IOException ignored) {
      return false;
    }
  }

  @Override
  public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout) throws IOException {
    Duration effectiveTimeout = timeout != null ? timeout : Duration.ofSeconds(COMMAND_TIMEOUT_SEC);
    return runSshOnHost(discoverReachableHost(), remoteCommand, stdin, effectiveTimeout);
  }

  @Override
  public ExecResult put(Path localFile, String remotePath, String preCommand, Duration timeout)
      throws IOException {
    byte[] payload = Files.readAllBytes(localFile);
    String prefix = (preCommand != null && !preCommand.isBlank()) ? preCommand.trim() + " && " : "";
    String remoteCmd = prefix + "cat > " + shQuote(remotePath);
    Duration effectiveTimeout =
        timeout != null ? timeout : Duration.ofSeconds(TRANSFER_TIMEOUT_SEC);
    return runSshOnHost(discoverReachableHost(), remoteCmd, payload, effectiveTimeout);
  }

  @Override
  public ExecResult get(
      String remotePath, Path localTargetFile, String preCommand, Duration timeout)
      throws IOException {
    String prefix = (preCommand != null && !preCommand.isBlank()) ? preCommand.trim() + " && " : "";
    String remoteCmd = prefix + "cat " + shQuote(remotePath);
    Duration effectiveTimeout =
        timeout != null ? timeout : Duration.ofSeconds(TRANSFER_TIMEOUT_SEC);
    List<String> argv = buildSshInvocation(discoverReachableHost(), remoteCmd, effectiveTimeout);
    ProcessResult res =
        processRunner.runToFile(List.copyOf(argv), null, localTargetFile, effectiveTimeout);
    return toExecResult(res);
  }

  private ExecResult runSshOnHost(String host, String remoteCmd, byte[] stdin, Duration timeout)
      throws IOException {
    List<String> argv = buildSshInvocation(host, remoteCmd, timeout);
    return toExecResult(processRunner.run(List.copyOf(argv), stdin, timeout));
  }

  private List<String> buildSshInvocation(String host, String remoteCmd, Duration timeout) {
    int connectTimeoutSec = 3;
    if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
      long secs = (timeout.toMillis() + 999L) / 1_000L;
      connectTimeoutSec = (int) Math.max(1L, Math.min(3L, secs));
    }
    List<String> cmd = new ArrayList<>();
    cmd.add("ssh");
    cmd.addAll(buildSshOptions(connectTimeoutSec));
    cmd.add(user + "@" + host);
    cmd.add(formatRemoteCommandForOs(remoteCmd, isWindowsOs()));
    return cmd;
  }

  private static ExecResult toExecResult(ProcessResult res) {
    return new ExecResult(res.exitCode(), res.stdout(), res.stderr(), res.stdoutBytes());
  }

  ProcessResult runLocalProcess(List<String> argv, byte[] stdin, Duration timeout)
      throws IOException {
    return executeLocalProcess(argv, stdin, null, timeout);
  }

  ProcessResult runLocalProcessToFile(
      List<String> argv, byte[] stdin, Path stdoutTargetFile, Duration timeout) throws IOException {
    return executeLocalProcess(argv, stdin, stdoutTargetFile, timeout);
  }

  private ProcessResult executeLocalProcess(
      List<String> argv, byte[] stdin, Path stdoutTargetFile, Duration timeout) throws IOException {
    Process p = new ProcessBuilder(argv).start();
    activeProcesses.add(p);
    Thread inWriter = null;
    try {
      final byte[][] stdoutHolder = new byte[1][];
      final byte[][] stderrHolder = new byte[1][];
      final IOException[] stdoutError = new IOException[1];
      Thread outReader =
          new Thread(
              () -> {
                if (stdoutTargetFile != null) {
                  try (OutputStream out =
                      new BufferedOutputStream(
                          Files.newOutputStream(stdoutTargetFile), 64 * 1024)) {
                    byte[] buf = new byte[64 * 1024];
                    long totalRead = 0L;
                    long lastReported = 0L;
                    int n;
                    while ((n = p.getInputStream().read(buf)) >= 0) {
                      if (n > 0) {
                        out.write(buf, 0, n);
                        totalRead += n;
                        LongConsumer listener = transferByteListener;
                        if (listener != null && totalRead - lastReported >= 131_072L) {
                          lastReported = totalRead;
                          listener.accept(totalRead);
                        }
                      }
                    }
                    out.flush();
                    LongConsumer listener = transferByteListener;
                    if (listener != null && totalRead != lastReported) {
                      listener.accept(totalRead);
                    }
                  } catch (IOException ex) {
                    stdoutError[0] = ex;
                  }
                } else {
                  try {
                    stdoutHolder[0] = p.getInputStream().readAllBytes();
                  } catch (IOException ignored) {
                  }
                }
              },
              "fluxtray-ssh-stdout");
      Thread errReader =
          new Thread(
              () -> {
                try {
                  stderrHolder[0] = p.getErrorStream().readAllBytes();
                } catch (IOException ignored) {
                }
              },
              "fluxtray-ssh-stderr");
      outReader.setDaemon(true);
      errReader.setDaemon(true);
      outReader.start();
      errReader.start();

      if (stdin != null && stdin.length > 0) {
        inWriter =
            new Thread(
                () -> {
                  try (OutputStream procIn = p.getOutputStream()) {
                    int offset = 0;
                    int lastReported = 0;
                    while (offset < stdin.length && !Thread.currentThread().isInterrupted()) {
                      int chunk = Math.min(64 * 1024, stdin.length - offset);
                      procIn.write(stdin, offset, chunk);
                      offset += chunk;
                      LongConsumer listener = transferByteListener;
                      if (listener != null && offset - lastReported >= 131_072) {
                        lastReported = offset;
                        listener.accept(offset);
                      }
                    }
                    procIn.flush();
                    LongConsumer listener = transferByteListener;
                    if (listener != null && offset != lastReported) {
                      listener.accept(offset);
                    }
                  } catch (IOException ignored) {
                  }
                },
                "fluxtray-ssh-stdin");
        inWriter.setDaemon(true);
        inWriter.start();
      } else {
        try {
          p.getOutputStream().close();
        } catch (IOException ignored) {
        }
      }

      long timeoutMs = Math.max(1L, timeout.toMillis());
      boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
      if (!finished) {
        destroyProcessTree(p);
        if (stdoutTargetFile != null) {
          Files.deleteIfExists(stdoutTargetFile);
        }
        throw new IOException("SSH command timed out after " + timeout.toSeconds() + "s");
      }
      outReader.join(stdoutTargetFile != null ? 30_000L : 2_000L);
      errReader.join(2_000L);
      int exitCode = p.exitValue();
      String stderr =
          stderrHolder[0] != null ? new String(stderrHolder[0], StandardCharsets.UTF_8) : "";
      if (stdoutTargetFile != null) {
        if (exitCode != 0) {
          Files.deleteIfExists(stdoutTargetFile);
        } else if (stdoutError[0] != null) {
          Files.deleteIfExists(stdoutTargetFile);
          throw stdoutError[0];
        }
        return new ProcessResult(exitCode, "", stderr, new byte[0]);
      }
      byte[] rawStdout = stdoutHolder[0] != null ? stdoutHolder[0] : new byte[0];
      String stdout = new String(rawStdout, StandardCharsets.UTF_8);
      return new ProcessResult(exitCode, stdout, stderr, rawStdout);
    } catch (InterruptedException e) {
      destroyProcessTree(p);
      if (stdoutTargetFile != null) {
        try {
          Files.deleteIfExists(stdoutTargetFile);
        } catch (IOException ignored) {
        }
      }
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted waiting for SSH", e);
    } finally {
      activeProcesses.remove(p);
      destroyProcessTree(p);
      if (inWriter != null) {
        inWriter.interrupt();
        try {
          inWriter.join(1_000L);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }
}
