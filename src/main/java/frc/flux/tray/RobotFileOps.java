package frc.flux.tray;

import frc.flux.tray.RobotTransport.ExecResult;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.RobotStateHeartbeat;
import frc.lib.fluxfig.FluxSystemSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared robot file operations and safety policy over any {@link RobotTransport} adapter.
 *
 * <p>Owns lockout guard-then-act via {@link RobotHeartbeatGuard}, {@code .fluxtray.tmp} staging and
 * atomic swaps, canonicalized USB log probing via {@link RemoteDiagnosticsParser}, fail-closed
 * identity resolution on mutating calls, and an injected clock.
 */
public final class RobotFileOps {

  public static final String UNKNOWN_ROBOT_IDENTITY = "unknown";
  public static final String DEFAULT_JAR_NAME = "frcUserProgram.jar";
  public static final long HEARTBEAT_MAX_AGE_MS = RobotHeartbeatGuard.HEARTBEAT_MAX_AGE_MS;
  public static final long HEARTBEAT_MAX_AGE_SEC = RobotHeartbeatGuard.HEARTBEAT_MAX_AGE_SEC;
  public static final int LOCKOUT_EXIT_CODE = RobotHeartbeatGuard.LOCKOUT_EXIT_CODE;
  public static final Duration COMMAND_TIMEOUT =
      Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC);
  public static final Duration TRANSFER_TIMEOUT =
      Duration.ofSeconds(SshRobotTransport.TRANSFER_TIMEOUT_SEC);

  private static final Pattern ROBOT_COMMAND_JAR_PATTERN =
      Pattern.compile("-jar\\s+(?:\"([^\"]+)\"|'([^']+)'|(\\S+))");

  /** Parsed presence/validity wrapper around {@link FluxContracts.RobotStateHeartbeat}. */
  public record HeartbeatStatus(
      boolean present, boolean valid, RobotStateHeartbeat heartbeat, String parseError) {
    public static HeartbeatStatus absent() {
      return new HeartbeatStatus(false, false, null, "absent");
    }

    public static HeartbeatStatus corrupt(String reason) {
      return new HeartbeatStatus(true, false, null, reason != null ? reason : "corrupt");
    }

    public static HeartbeatStatus valid(RobotStateHeartbeat hb) {
      return new HeartbeatStatus(true, true, hb, "");
    }

    public String state() {
      return valid && heartbeat != null ? heartbeat.state() : (present ? "CORRUPT" : "ABSENT");
    }

    public boolean enabled() {
      return valid && heartbeat != null && heartbeat.enabled();
    }

    public boolean fmsAttached() {
      return valid && heartbeat != null && heartbeat.fmsAttached();
    }

    public String robotId() {
      return valid && heartbeat != null ? heartbeat.robotId() : "";
    }

    public long epochMs() {
      return valid && heartbeat != null ? heartbeat.epochMs() : 0L;
    }

    public boolean isStale(long nowEpochMs, long maxAgeMs) {
      if (!present || !valid || heartbeat == null) {
        return true;
      }
      return heartbeat.isStale(nowEpochMs, maxAgeMs);
    }
  }

  /** Metadata for one remote log file discovered on the robot controller. */
  public record RemoteLogEntry(
      String remoteFullPath, String relativeKey, long sizeBytes, long mtimeEpochSec) {}

  /** Read-only controller storage, log count/size, and Java process summary. */
  public record RobotDiagnostics(
      long internalFreeMb,
      long internalTotalMb,
      boolean usbMounted,
      long usbFreeMb,
      long usbTotalMb,
      int wpilogCount,
      long wpilogBytes,
      int hootCount,
      long hootBytes,
      long javaPid,
      String uptimeLine) {
    public static RobotDiagnostics empty() {
      return new RobotDiagnostics(-1L, -1L, false, -1L, -1L, 0, 0L, 0, 0L, -1L, "");
    }
  }

  private final RobotTransport transport;
  private final RobotHeartbeatGuard heartbeatGuard;
  private final Set<String> createdRemoteDirs = ConcurrentHashMap.newKeySet();

  public RobotFileOps(
      RobotTransport transport,
      RobotSafetyLockout lockout,
      LongSupplier clockMs,
      boolean allowMissingHeartbeat) {
    this(
        transport,
        lockout,
        clockMs,
        allowMissingHeartbeat,
        FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
  }

  public RobotFileOps(
      RobotTransport transport,
      RobotSafetyLockout lockout,
      LongSupplier clockMs,
      boolean allowMissingHeartbeat,
      String heartbeatFilePath) {
    this.transport = Objects.requireNonNull(transport, "transport must not be null");
    this.heartbeatGuard =
        new RobotHeartbeatGuard(
            lockout,
            clockMs,
            allowMissingHeartbeat,
            heartbeatFilePath,
            cmd -> runCheckedExec(cmd, null, COMMAND_TIMEOUT));
    if (lockout != null) {
      lockout.addAbortListener(transport::abortActiveOperations);
    }
  }

  public static boolean isUnknownRobotIdentity(String robotId) {
    return robotId == null
        || robotId.isBlank()
        || UNKNOWN_ROBOT_IDENTITY.equalsIgnoreCase(robotId.trim());
  }

  /** POSIX single-quote escaping safe for spaces, metacharacters, and embedded single quotes. */
  public static String shQuote(String s) {
    return "'" + s.replace("'", "'\\''") + "'";
  }

  /** Extracts the active robot JAR path from {@code /home/lvuser/robotCommand}. */
  public static String parseJarPathFromRobotCommand(String robotCommandContent) {
    if (robotCommandContent == null || robotCommandContent.isBlank()) {
      return DEFAULT_JAR_NAME;
    }
    Matcher m = ROBOT_COMMAND_JAR_PATTERN.matcher(robotCommandContent);
    if (!m.find()) {
      return DEFAULT_JAR_NAME;
    }
    String raw = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
    if (raw == null || raw.isBlank()) {
      return DEFAULT_JAR_NAME;
    }
    String cleaned = raw.trim();
    if (cleaned.startsWith("/home/lvuser/")) {
      return cleaned.substring("/home/lvuser/".length());
    }
    if (cleaned.startsWith("/home/systemcore/")) {
      return cleaned.substring("/home/systemcore/".length());
    }
    return cleaned;
  }

  public RobotTransport transport() {
    return transport;
  }

  public String controllerPlatform() {
    return transport.platform();
  }

  public boolean isReachable() {
    return transport.isReachable();
  }

  public String activeHost() {
    return transport.activeHost();
  }

  public List<String> candidateHosts() {
    return transport.candidateHosts();
  }

  public void preferHost(String host) {
    transport.preferHost(host);
  }

  public boolean isAllowMissingHeartbeat() {
    return heartbeatGuard.isAllowMissingHeartbeat();
  }

  public boolean isBootstrapAllowed() {
    return heartbeatGuard.isAllowMissingHeartbeat();
  }

  public String heartbeatFilePath() {
    return heartbeatGuard.heartbeatFilePath();
  }

  public String currentBootEpochId() {
    try {
      String out =
          runCheckedExec(
              "cat /proc/sys/kernel/random/boot_id 2>/dev/null || echo unknown",
              null,
              COMMAND_TIMEOUT);
      return out.trim();
    } catch (IOException e) {
      return "unreachable";
    }
  }

  public HeartbeatStatus readRobotStateHeartbeat() throws IOException {
    return heartbeatGuard.readStatus();
  }

  public void assertRobotDisabledForTransfer(String operationName) throws IOException {
    heartbeatGuard.assertDisabledForTransfer(operationName);
  }

  public String buildInlineHeartbeatGuard() {
    return heartbeatGuard.buildInlineShellGuard();
  }

  /**
   * Resolves the connected robot's identity from {@code robot-identity.txt} or the heartbeat file.
   * Returns {@link #UNKNOWN_ROBOT_IDENTITY} rather than guessing when neither identifies the robot.
   */
  public String detectRobotIdentity() throws IOException {
    String idFile = readRemoteText("robot-identity.txt");
    if (idFile != null && !idFile.isBlank()) {
      String firstLine = idFile.trim().split("\\R")[0].trim();
      if (!isUnknownRobotIdentity(firstLine)) {
        return firstLine;
      }
    }
    HeartbeatStatus hb = readRobotStateHeartbeat();
    if (hb.valid() && !isUnknownRobotIdentity(hb.robotId())) {
      return hb.robotId().trim();
    }
    return UNKNOWN_ROBOT_IDENTITY;
  }

  /** Fail-closed identity resolution required before any mutating config operation. */
  public String resolveIdentifiedProfileOrThrow(String explicitProfile) throws IOException {
    if (explicitProfile != null && !explicitProfile.isBlank()) {
      return explicitProfile.trim();
    }
    String detected = detectRobotIdentity();
    if (isUnknownRobotIdentity(detected)) {
      if (isBootstrapAllowed()) {
        return "DEFAULT";
      }
      throw new IllegalStateException(
          "Robot identity is unknown — write the robot name (e.g. CHASSIS_3, FUEL, CORAL) to"
              + " /home/lvuser/robot-identity.txt first.");
    }
    return detected.trim();
  }

  public String resolveActiveJarRemotePath() throws IOException {
    return parseJarPathFromRobotCommand(readRemoteText("robotCommand"));
  }

  public String readRemoteText(String remoteRelativePath) throws IOException {
    String full = resolveRemote(remoteRelativePath);
    String out =
        runCheckedExec(
            "if [ -f " + shQuote(full) + " ]; then cat " + shQuote(full) + "; fi",
            null,
            COMMAND_TIMEOUT);
    return out.isEmpty() ? null : out;
  }

  public boolean remoteFileExists(String remoteRelativePath) throws IOException {
    String full = resolveRemote(remoteRelativePath);
    String out =
        runCheckedExec(
            "if [ -f " + shQuote(full) + " ]; then echo EXISTS; fi", null, COMMAND_TIMEOUT);
    return out.contains("EXISTS");
  }

  /** Computes the lowercase 64-hex SHA-256 of a remote file, or {@code null} when absent. */
  public String remoteFileSha256(String remoteRelativePath) throws IOException {
    String full = resolveRemote(remoteRelativePath);
    String out =
        runCheckedExec(
            "if [ -f "
                + shQuote(full)
                + " ]; then sha256sum "
                + shQuote(full)
                + " 2>/dev/null | awk '{print $1}'; fi",
            null,
            COMMAND_TIMEOUT);
    String trimmed = out.trim().toLowerCase(Locale.ROOT);
    return trimmed.matches("[0-9a-f]{64}") ? trimmed : null;
  }

  public List<String> listRemoteCsvFiles(String remoteRelativeDir) throws IOException {
    String full = resolveRemote(remoteRelativeDir);
    String out =
        runCheckedExec(
            "if [ -d "
                + shQuote(full)
                + " ]; then for f in "
                + shQuote(full)
                + "/*.csv; do [ -f \"$f\" ] && basename \"$f\"; done; fi",
            null,
            COMMAND_TIMEOUT);
    List<String> files = new ArrayList<>();
    for (String line : out.split("\\R")) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty() && trimmed.toLowerCase(Locale.ROOT).endsWith(".csv")) {
        files.add(trimmed);
      }
    }
    files.sort(String::compareTo);
    return files;
  }

  public void writeRemoteText(String remoteRelativePath, String content) throws IOException {
    assertRobotDisabledForTransfer("writeRemoteText:" + remoteRelativePath);
    Path tmp = Files.createTempFile("fluxtray-upload-", ".tmp");
    try {
      Files.writeString(tmp, content, StandardCharsets.UTF_8);
      uploadFileAtomic(tmp, remoteRelativePath);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  public void uploadFile(Path localFile, String remoteRelativePath) throws IOException {
    assertRobotDisabledForTransfer("uploadFile:" + remoteRelativePath);
    String full = resolveRemote(remoteRelativePath);
    ensureRemoteParentDir(full);
    checkExecResult(transport.put(localFile, full, buildInlineHeartbeatGuard(), TRANSFER_TIMEOUT));
  }

  public void uploadFileAtomic(Path localFile, String remoteRelativePath) throws IOException {
    assertRobotDisabledForTransfer("uploadFileAtomic:" + remoteRelativePath);
    String full = resolveRemote(remoteRelativePath);
    String staged = full + ".fluxtray.tmp";
    ensureRemoteParentDir(full);
    checkExecResult(
        transport.put(localFile, staged, buildInlineHeartbeatGuard(), TRANSFER_TIMEOUT));
    assertRobotDisabledForTransfer("commitAtomic:" + remoteRelativePath);
    runCheckedExec(
        buildInlineHeartbeatGuard() + " && mv -f " + shQuote(staged) + " " + shQuote(full),
        null,
        COMMAND_TIMEOUT);
  }

  public void replaceRemoteDirectoryAtomic(Path localDir, String remoteRelativeDir)
      throws IOException {
    assertRobotDisabledForTransfer("replaceRemoteDirectoryAtomic:" + remoteRelativeDir);
    String target = resolveRemote(remoteRelativeDir);
    String staged = target + ".fluxtray.tmp";
    String backupOld = target + ".fluxtray.old";
    byte[] tarBytes = UstarTarWriter.buildArchive(localDir);
    String guard = buildInlineHeartbeatGuard();
    if (tarBytes.length > 0) {
      runCheckedExec(
          guard
              + " && rm -rf "
              + shQuote(staged)
              + " && mkdir -p "
              + shQuote(staged)
              + " && tar -xf - -C "
              + shQuote(staged),
          tarBytes,
          TRANSFER_TIMEOUT);
    } else {
      runCheckedExec(
          guard + " && rm -rf " + shQuote(staged) + " && mkdir -p " + shQuote(staged),
          null,
          COMMAND_TIMEOUT);
    }
    assertRobotDisabledForTransfer("swapRemoteDirectory:" + remoteRelativeDir);
    runCheckedExec(
        buildInlineHeartbeatGuard()
            + " && rm -rf "
            + shQuote(backupOld)
            + " && (if [ -d "
            + shQuote(target)
            + " ]; then mv "
            + shQuote(target)
            + " "
            + shQuote(backupOld)
            + "; fi) && mv "
            + shQuote(staged)
            + " "
            + shQuote(target)
            + " && rm -rf "
            + shQuote(backupOld),
        null,
        COMMAND_TIMEOUT);
    createdRemoteDirs.clear();
  }

  public boolean copyRemoteFile(String fromRelativePath, String toRelativePath) throws IOException {
    assertRobotDisabledForTransfer("copyRemoteFile:" + toRelativePath);
    String src = resolveRemote(fromRelativePath);
    String dst = resolveRemote(toRelativePath);
    String dstTmp = dst + ".fluxtray.tmp";
    int slash = dst.lastIndexOf('/');
    String mkdir = slash > 0 ? "mkdir -p " + shQuote(dst.substring(0, slash)) + " && " : "";
    String out =
        runCheckedExec(
            buildInlineHeartbeatGuard()
                + " && if [ -f "
                + shQuote(src)
                + " ]; then "
                + mkdir
                + "cp -f "
                + shQuote(src)
                + " "
                + shQuote(dstTmp)
                + " && mv -f "
                + shQuote(dstTmp)
                + " "
                + shQuote(dst)
                + " && echo COPIED; fi",
            null,
            COMMAND_TIMEOUT);
    return out.contains("COPIED");
  }

  public boolean copyRemoteDirectory(String fromRelativeDir, String toRelativeDir)
      throws IOException {
    assertRobotDisabledForTransfer("copyRemoteDirectory:" + toRelativeDir);
    String src = resolveRemote(fromRelativeDir);
    String dst = resolveRemote(toRelativeDir);
    String dstTmp = dst + ".fluxtray.tmp";
    String dstOld = dst + ".fluxtray.old";
    int slash = dst.lastIndexOf('/');
    String mkdir = slash > 0 ? "mkdir -p " + shQuote(dst.substring(0, slash)) + " && " : "";
    String out =
        runCheckedExec(
            buildInlineHeartbeatGuard()
                + " && if [ -d "
                + shQuote(src)
                + " ]; then "
                + mkdir
                + "rm -rf "
                + shQuote(dstTmp)
                + " "
                + shQuote(dstOld)
                + " && cp -r "
                + shQuote(src)
                + " "
                + shQuote(dstTmp)
                + " && (if [ -d "
                + shQuote(dst)
                + " ]; then mv "
                + shQuote(dst)
                + " "
                + shQuote(dstOld)
                + "; fi) && mv "
                + shQuote(dstTmp)
                + " "
                + shQuote(dst)
                + " && rm -rf "
                + shQuote(dstOld)
                + " && echo COPIED; fi",
            null,
            COMMAND_TIMEOUT);
    return out.contains("COPIED");
  }

  public boolean deleteRemoteFile(String remoteRelativePath) throws IOException {
    assertRobotDisabledForTransfer("deleteRemoteFile:" + remoteRelativePath);
    String full = resolveRemote(remoteRelativePath);
    String out =
        runCheckedExec(
            buildInlineHeartbeatGuard()
                + " && if [ -f "
                + shQuote(full)
                + " ]; then rm -f "
                + shQuote(full)
                + " && echo DELETED; fi",
            null,
            COMMAND_TIMEOUT);
    return out.contains("DELETED");
  }

  public void restartRobotCode() throws IOException {
    assertRobotDisabledForTransfer("restartRobotCode");
    String guard = buildInlineHeartbeatGuard();
    boolean isSystemCore = "systemcore-2027".equalsIgnoreCase(transport.platform());
    if (isSystemCore) {
      runCheckedExec(
          guard
              + " && (if command -v systemctl >/dev/null 2>&1; then "
              + "(sudo -n systemctl restart frc-robot </dev/null >/dev/null 2>&1 "
              + "|| systemctl restart frc-robot </dev/null >/dev/null 2>&1); "
              + "elif [ -x /usr/local/frc/bin/frcKillRobot.sh ]; then "
              + "/usr/local/frc/bin/frcKillRobot.sh -t -r </dev/null >/dev/null 2>&1; "
              + "else echo 'No SystemCore robot restart mechanism found' >&2; exit 1; fi)",
          null,
          COMMAND_TIMEOUT);
    } else {
      runCheckedExec(
          guard + " && /usr/local/frc/bin/frcKillRobot.sh -t -r </dev/null >/dev/null 2>&1",
          null,
          COMMAND_TIMEOUT);
    }
  }

  public List<RemoteLogEntry> listRemoteLogEntries() throws IOException {
    assertRobotDisabledForTransfer("listRemoteLogEntries");
    String out =
        runCheckedExec(
            RemoteDiagnosticsParser.buildLogProbeScript(transport.remoteHomeDir()),
            null,
            COMMAND_TIMEOUT);
    return RemoteDiagnosticsParser.parseLogProbeOutput(out);
  }

  public Map<String, Path> downloadAllLogs(Path localDestinationDir) throws IOException {
    return downloadSelectedLogs(listRemoteLogEntries(), localDestinationDir);
  }

  public Map<String, Path> downloadSelectedLogs(
      List<RemoteLogEntry> entries, Path localDestinationDir) throws IOException {
    Files.createDirectories(localDestinationDir);
    Map<String, Path> downloaded = new LinkedHashMap<>();
    if (entries == null || entries.isEmpty()) {
      return downloaded;
    }
    for (RemoteLogEntry entry : entries) {
      assertRobotDisabledForTransfer("downloadLog:" + entry.relativeKey());
      Path target = localDestinationDir.resolve(entry.relativeKey()).normalize();
      if (!target.startsWith(localDestinationDir.normalize())) {
        throw new IOException("Blocked unsafe remote log path: " + entry.relativeKey());
      }
      Files.createDirectories(target.getParent());
      Path tempTarget = target.resolveSibling(target.getFileName().toString() + ".fluxtray.part");
      try {
        checkExecResult(
            transport.get(
                entry.remoteFullPath(), tempTarget, buildInlineHeartbeatGuard(), TRANSFER_TIMEOUT));
        try {
          Files.move(
              tempTarget,
              target,
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
          Files.move(tempTarget, target, StandardCopyOption.REPLACE_EXISTING);
        }
      } finally {
        Files.deleteIfExists(tempTarget);
      }
      if (entry.mtimeEpochSec() > 0L) {
        Files.setLastModifiedTime(
            target, FileTime.from(Instant.ofEpochSecond(entry.mtimeEpochSec())));
      }
      downloaded.put(entry.relativeKey(), target);
    }
    return downloaded;
  }

  public String captureSystemSnapshotRaw() throws IOException {
    assertRobotDisabledForTransfer("captureSystemSnapshotRaw");
    return runCheckedExec(FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND, null, COMMAND_TIMEOUT);
  }

  public FluxSystemSnapshot captureSystemSnapshot() throws IOException {
    return FluxSystemSnapshot.parse(captureSystemSnapshotRaw());
  }

  public RobotDiagnostics readDiagnostics() throws IOException {
    String out =
        runCheckedExec(
            RemoteDiagnosticsParser.buildDiagnosticsScript(transport.remoteHomeDir()),
            null,
            COMMAND_TIMEOUT);
    return RemoteDiagnosticsParser.parseDiagnosticsOutput(out);
  }

  private void ensureRemoteParentDir(String fullRemotePath) throws IOException {
    int slash = fullRemotePath.lastIndexOf('/');
    if (slash > 0) {
      String remoteParentDir = fullRemotePath.substring(0, slash);
      String cacheKey = transport.activeHost() + "|" + remoteParentDir;
      if (!createdRemoteDirs.contains(cacheKey)) {
        runCheckedExec("mkdir -p " + shQuote(remoteParentDir), null, COMMAND_TIMEOUT);
        createdRemoteDirs.add(cacheKey);
      }
    }
  }

  private String resolveRemote(String rel) {
    if (rel == null || rel.contains("..")) {
      throw new IllegalArgumentException("Invalid remote path: " + rel);
    }
    if (rel.startsWith("/")) {
      return rel;
    }
    return transport.remoteHomeDir() + "/" + rel;
  }

  private String runCheckedExec(String remoteCmd, byte[] stdin, Duration timeout)
      throws IOException {
    ExecResult res = transport.exec(remoteCmd, stdin, timeout);
    checkExecResult(res);
    return res.stdout();
  }

  private void checkExecResult(ExecResult result) throws IOException {
    if (result.exitCode() != 0) {
      String stderr = result.stderr();
      if (result.exitCode() == LOCKOUT_EXIT_CODE || stderr.contains("LOCKOUT:")) {
        throw new IllegalStateException(
            "LOCKOUT [" + heartbeatGuard.heartbeatFilePath() + " inline]: " + stderr.trim());
      }
      throw new IOException("Remote command exited with " + result.exitCode() + ": " + stderr);
    }
  }
}
