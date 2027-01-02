package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxSystemSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Test-only in-process {@link RobotTransport} adapter simulating a roboRIO 2.0 ({@code
 * roborio-2026}) or SystemCore ({@code systemcore-2027}) filesystem. Contains zero lockout policy;
 * all heartbeat validation, staging, atomic swap, log probing, and identity rules run through
 * {@link RobotFileOps}.
 */
public final class MockRobotServer implements RobotTransport {

  private final Path rootDir;
  private final String controllerPlatform;
  private final String remoteHomeDir;
  private volatile String activeHost = "127.0.0.1";
  private volatile String bootEpochId = "boot-epoch-1";
  private volatile String hardwareSerial = "032A1B4C";
  private volatile String archOverride = null;
  private volatile boolean reachable = true;
  private volatile boolean robotJvmRunning = true;
  private volatile boolean autoRefreshHeartbeat = true;
  private volatile boolean simulateRebootOnRestart = false;
  private volatile boolean robotLogReadable = true;
  private final AtomicInteger simulatedPid = new AtomicInteger(1234);
  private volatile LongSupplier clockMs = System::currentTimeMillis;
  private volatile FluxSystemSnapshot nextSnapshot = FluxSystemSnapshot.healthySystemCoreBaseline();
  private volatile String nextSnapshotRaw = null;
  private final AtomicInteger restartCount = new AtomicInteger(0);
  private volatile String lastRestartedJar = null;
  private final List<String> operationLog = new ArrayList<>();

  public MockRobotServer(Path rootDir, String controllerPlatform) throws IOException {
    this.rootDir = rootDir;
    this.controllerPlatform = controllerPlatform;
    this.remoteHomeDir =
        "systemcore-2027".equalsIgnoreCase(controllerPlatform)
            ? "/home/systemcore"
            : "/home/lvuser";
    Files.createDirectories(rootDir.resolve("jars"));
    Files.createDirectories(rootDir.resolve("deploy/configs"));
    Files.createDirectories(rootDir.resolve("logs/cam-snapshots"));
    if ("roborio-2026".equalsIgnoreCase(controllerPlatform)) {
      setRobotCommand(
          "/usr/local/frc/JRE/bin/java -XX:+UseSerialGC -jar"
              + " /home/lvuser/Flux-RoboRIO-2027.jar\n");
    }
    setRobotStateFile(
        false, false, "roborio-2026".equalsIgnoreCase(controllerPlatform) ? "FUEL" : "COMP_2027");
  }

  public RobotFileOps fileOps(RobotSafetyLockout lockout, LongSupplier clock) {
    return fileOps(lockout, clock, false);
  }

  public RobotFileOps fileOps(
      RobotSafetyLockout lockout, LongSupplier clock, boolean allowMissingHeartbeat) {
    this.clockMs = clock;
    return new RobotFileOps(this, lockout, clock, allowMissingHeartbeat);
  }

  public void setClock(LongSupplier clock) {
    this.clockMs = clock != null ? clock : System::currentTimeMillis;
  }

  public void simulatePowerCycle(String newBootEpochId) {
    this.bootEpochId = newBootEpochId;
  }

  public void setReachable(boolean reachable) {
    this.reachable = reachable;
  }

  public void setRobotJvmRunning(boolean running) {
    this.robotJvmRunning = running;
  }

  /**
   * When enabled, restart commands increment the simulated JVM PID, refresh {@code
   * /tmp/flux-robot-state}, and write {@code logs/run-meta.json} mirroring {@code
   * Robot.refreshRunMetaJson()}. Defaults to {@code false} so stuck/old-JVM failure tests keep the
   * prior PID untouched unless explicitly updated.
   */
  public void setSimulateRebootOnRestart(boolean simulate) {
    this.simulateRebootOnRestart = simulate;
  }

  /**
   * Immediately simulates a fresh robot JVM boot (new PID, heartbeat, and {@code run-meta.json}).
   */
  public void simulateBootNow() throws IOException {
    simulateRobotBootAfterRestart();
  }

  public void setRobotLogReadable(boolean readable) {
    this.robotLogReadable = readable;
  }

  public void setHardwareSerial(String serial) {
    this.hardwareSerial = serial != null ? serial : "";
  }

  public void setControllerArchitecture(String arch) {
    this.archOverride = arch;
  }

  public String authorizedKeysText() throws IOException {
    Path authKeys = rootDir.resolve(".ssh/authorized_keys");
    return Files.isRegularFile(authKeys) ? Files.readString(authKeys, StandardCharsets.UTF_8) : "";
  }

  public void setNextSnapshot(FluxSystemSnapshot snapshot) {
    this.nextSnapshot = snapshot;
    this.nextSnapshotRaw = null;
  }

  public void setNextSnapshotRaw(String rawSnapshotText) {
    this.nextSnapshotRaw = rawSnapshotText;
  }

  public void setRobotCommand(String commandText) throws IOException {
    Files.writeString(rootDir.resolve("robotCommand"), commandText, StandardCharsets.UTF_8);
  }

  public void setRobotIdentityFile(String robotId) throws IOException {
    Files.writeString(
        rootDir.resolve("robot-identity.txt"), robotId + "\n", StandardCharsets.UTF_8);
  }

  public void setRobotStateFile(boolean enabled, boolean fmsAttached, String robotId)
      throws IOException {
    this.autoRefreshHeartbeat = true;
    writeRobotStatePayload(enabled, fmsAttached, robotId, clockMs.getAsLong());
  }

  public void setRobotStateFile(
      boolean enabled, boolean fmsAttached, String robotId, long explicitEpochMs)
      throws IOException {
    this.autoRefreshHeartbeat = false;
    writeRobotStatePayload(enabled, fmsAttached, robotId, explicitEpochMs);
  }

  public void setRobotStateRaw(String rawPayload) throws IOException {
    this.autoRefreshHeartbeat = false;
    Path stateFile = resolvePath(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
    Files.createDirectories(stateFile.getParent());
    Files.writeString(stateFile, rawPayload, StandardCharsets.UTF_8);
  }

  public void clearRobotStateFile() throws IOException {
    this.autoRefreshHeartbeat = false;
    Files.deleteIfExists(resolvePath(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH));
  }

  private void writeRobotStatePayload(
      boolean enabled, boolean fmsAttached, String robotId, long epochMs) throws IOException {
    String state = fmsAttached ? "FMS" : (enabled ? "ENABLED" : "DISABLED");
    String payload =
        "STATE="
            + state
            + "\nENABLED="
            + enabled
            + "\nFMS="
            + fmsAttached
            + "\nEPOCH_MS="
            + epochMs
            + "\nROBOT_ID="
            + (robotId != null ? robotId : "FUEL")
            + "\nPID=1234\n";
    Path stateFile = resolvePath(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
    Files.createDirectories(stateFile.getParent());
    Files.writeString(stateFile, payload, StandardCharsets.UTF_8);
  }

  public int restartCount() {
    return restartCount.get();
  }

  public String lastRestartedJar() {
    return lastRestartedJar;
  }

  public synchronized List<String> operationLog() {
    return List.copyOf(operationLog);
  }

  private synchronized void recordOp(String op) {
    operationLog.add(op);
  }

  public Path rootDir() {
    return rootDir;
  }

  public void seedSimulatedMatchLogs(String matchPrefix) throws IOException {
    seedSimulatedMatchLogs(
        matchPrefix,
        "roborio-2026".equalsIgnoreCase(controllerPlatform) ? "FUEL" : "COMP_2027",
        "a1b2c3d4");
  }

  public void seedSimulatedMatchLogs(String matchPrefix, String robotId, String configSha)
      throws IOException {
    Path logs = rootDir.resolve("logs");
    Files.createDirectories(logs.resolve("cam-snapshots"));
    Files.writeString(
        logs.resolve("akit_" + matchPrefix + ".wpilog"),
        "WPILOG_SIMULATED_" + matchPrefix,
        StandardCharsets.UTF_8);
    Files.writeString(
        logs.resolve("Drivetrain_" + matchPrefix + ".hoot"),
        "HOOT_SIMULATED_" + matchPrefix,
        StandardCharsets.UTF_8);
    Files.writeString(
        logs.resolve("FRC_UserProgram.log"),
        "[INFO] Robot match run completed: " + matchPrefix + "\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        logs.resolve("cam-snapshots/prematch_lock_cam0.jpg"),
        "JPEG_SNAPSHOT_" + matchPrefix,
        StandardCharsets.UTF_8);
    int loopMs = "systemcore-2027".equalsIgnoreCase(controllerPlatform) ? 5 : 20;
    Files.writeString(
        logs.resolve(FluxContracts.RUN_META_FILENAME),
        "{\n"
            + "  \"robotId\": \""
            + robotId
            + "\",\n"
            + "  \"profile\": \""
            + robotId
            + "\",\n"
            + "  \"configSha256\": \""
            + configSha
            + "\",\n"
            + "  \"gitSha\": \"abcdef12\",\n"
            + "  \"batteryName\": \"UNKNOWN_BATTERY\",\n"
            + "  \"loopPeriodMs\": "
            + loopMs
            + ",\n"
            + "  \"bootTimestampIso\": \"2027-02-18T16:08:00Z\"\n"
            + "}\n",
        StandardCharsets.UTF_8);
  }

  @Override
  public String platform() {
    return controllerPlatform;
  }

  @Override
  public String remoteHomeDir() {
    return remoteHomeDir;
  }

  @Override
  public boolean isReachable() {
    return reachable;
  }

  @Override
  public String activeHost() {
    return activeHost;
  }

  @Override
  public void preferHost(String host) {
    if (host != null && !host.isBlank()) {
      this.activeHost = host.trim();
    }
  }

  @Override
  public ExecResult put(Path localFile, String remotePath, String preCommand, Duration timeout)
      throws IOException {
    ensureReachable();
    Path target = resolvePath(remotePath);
    Files.createDirectories(target.getParent());
    Files.copy(localFile, target, StandardCopyOption.REPLACE_EXISTING);
    recordOp("put:" + displayRel(remotePath));
    return new ExecResult(0, "", "");
  }

  @Override
  public ExecResult get(
      String remotePath, Path localTargetFile, String preCommand, Duration timeout)
      throws IOException {
    ensureReachable();
    Path src = resolvePath(remotePath);
    if (!Files.isRegularFile(src)) {
      return new ExecResult(1, "", "No such file: " + remotePath);
    }
    Files.createDirectories(localTargetFile.getParent());
    Files.copy(src, localTargetFile, StandardCopyOption.REPLACE_EXISTING);
    recordOp("get:" + displayRel(remotePath));
    return new ExecResult(0, "", "");
  }

  @Override
  public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout) throws IOException {
    ensureReachable();
    String cmd = remoteCommand != null ? remoteCommand : "";

    if (cmd.equals("echo OK")) {
      return new ExecResult(0, "OK\n", "");
    }
    if (cmd.contains(RemoteStatusProbe.META_HEADER_PREFIX)) {
      return handleBatchMetadataProbe(cmd);
    }
    if (cmd.contains(RemoteStatusProbe.HASH_HEADER_PREFIX)) {
      return handleBatchHashProbe(cmd);
    }
    if (cmd.contains("HEARTBEAT_PRESENT=")) {
      return handleHeartbeatProbe(cmd);
    }
    if (cmd.contains("FILE_PRESENT=1") && cmd.contains("FILE_MTIME_SEC=")) {
      String p = extractSingleQuotedAfter(cmd, "if [ -f ");
      Path file = resolvePath(p);
      if (!Files.isRegularFile(file)) {
        return new ExecResult(0, "FILE_PRESENT=0\n", "");
      }
      long mtSec = Files.getLastModifiedTime(file).toMillis() / 1_000L;
      String body = Files.readString(file, StandardCharsets.UTF_8);
      return new ExecResult(0, "FILE_PRESENT=1\nFILE_MTIME_SEC=" + mtSec + "\n" + body, "");
    }
    if (cmd.contains("LOG_SCAN=MISSING")) {
      String p = extractSingleQuotedAfter(cmd, "if [ ! -e ");
      Path file = resolvePath(p);
      if (!Files.exists(file)) {
        return new ExecResult(0, "LOG_SCAN=MISSING\n", "");
      }
      if (!robotLogReadable) {
        return new ExecResult(0, "LOG_SCAN=UNREADABLE\n", "");
      }
      List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
      int start = Math.max(0, all.size() - 200);
      List<String> matched = new ArrayList<>();
      for (int i = start; i < all.size(); i++) {
        String ln = all.get(i);
        if (ln.contains("FirmwareVersNotCompatible")
            || ln.contains("CanConfigFailures")
            || ln.contains("failed to write heartbeat")
            || ln.contains("Unhandled exception")) {
          matched.add(ln);
        }
      }
      StringBuilder sb = new StringBuilder("LOG_SCAN=OK\n");
      for (String ln : matched) {
        sb.append(ln).append('\n');
      }
      return new ExecResult(0, sb.toString(), "");
    }
    if (cmd.equals(FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND)) {
      String raw =
          nextSnapshotRaw != null
              ? nextSnapshotRaw
              : (nextSnapshot != null ? nextSnapshot.serialize() : "");
      return new ExecResult(0, raw, "");
    }
    if (cmd.contains("seen_roots='|'")) {
      return handleLogProbe();
    }
    if (cmd.contains("printf 'INT=%s")) {
      return handleDiagnostics();
    }
    if (cmd.contains("/proc/sys/kernel/random/boot_id")) {
      return new ExecResult(0, bootEpochId + "\n", "");
    }
    if (cmd.contains("uname -m")) {
      String arch =
          archOverride != null
              ? archOverride
              : ("systemcore-2027".equalsIgnoreCase(controllerPlatform) ? "aarch64" : "armv7l");
      return new ExecResult(0, arch.isEmpty() ? "" : arch + "\n", "");
    }
    if (cmd.contains("/sys/firmware/devicetree/base/serial-number")) {
      return new ExecResult(0, hardwareSerial + "\n", "");
    }
    if (cmd.contains("authorized_keys") && cmd.contains("grep -qxF ")) {
      String pubKey = extractSingleQuotedAfter(cmd, "grep -qxF ");
      Path authKeys = rootDir.resolve(".ssh/authorized_keys");
      Files.createDirectories(authKeys.getParent());
      List<String> lines =
          Files.isRegularFile(authKeys)
              ? new ArrayList<>(Files.readAllLines(authKeys, StandardCharsets.UTF_8))
              : new ArrayList<>();
      if (!lines.contains(pubKey)) {
        lines.add(pubKey);
        Files.writeString(authKeys, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
      }
      recordOp("installSshKey");
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("find . -type f -exec sha256sum")) {
      String dirPath = extractSingleQuotedAfter(cmd, "if [ -d ");
      Path dir = resolvePath(dirPath);
      if (!Files.isDirectory(dir)) {
        return new ExecResult(0, "", "");
      }
      StringBuilder sb = new StringBuilder();
      try (Stream<Path> walk = Files.walk(dir)) {
        for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
          String rel = "./" + dir.relativize(p).toString().replace('\\', '/');
          sb.append(DriveWatcherStateStore.sha256File(p)).append("  ").append(rel).append('\n');
        }
      }
      return new ExecResult(0, sb.toString(), "");
    }
    if (cmd.contains("sha256sum ")) {
      String p = extractSingleQuotedAfter(cmd, "sha256sum ");
      Path file = resolvePath(p);
      if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
        return new ExecResult(0, "", "");
      }
      return new ExecResult(0, DriveWatcherStateStore.sha256File(file) + "\n", "");
    }
    if (cmd.contains("/*.csv; do")) {
      String dirPath = extractSingleQuotedAfter(cmd, "if [ -d ");
      Path dir = resolvePath(dirPath);
      if (!Files.isDirectory(dir)) {
        return new ExecResult(0, "", "");
      }
      StringBuilder sb = new StringBuilder();
      try (Stream<Path> s = Files.list(dir)) {
        for (Path f :
            s.filter(Files::isRegularFile)
                .filter(x -> x.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                .sorted(Comparator.comparing(x -> x.getFileName().toString()))
                .toList()) {
          sb.append(f.getFileName().toString()).append('\n');
        }
      }
      return new ExecResult(0, sb.toString(), "");
    }
    if (cmd.startsWith("if [ -f ") && cmd.contains("; then cat ")) {
      String p = extractSingleQuotedAfter(cmd, "; then cat ");
      Path file = resolvePath(p);
      if (!Files.isRegularFile(file)) {
        return new ExecResult(0, "", "");
      }
      return new ExecResult(0, Files.readString(file, StandardCharsets.UTF_8), "");
    }
    if (cmd.startsWith("if [ -f ") && cmd.contains("echo EXISTS")) {
      String p = extractSingleQuotedAfter(cmd, "if [ -f ");
      return new ExecResult(0, Files.isRegularFile(resolvePath(p)) ? "EXISTS\n" : "", "");
    }
    if (cmd.startsWith("mkdir -p ")) {
      String p = extractSingleQuotedAfter(cmd, "mkdir -p ");
      Files.createDirectories(resolvePath(p));
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("frcKillRobot.sh") || cmd.contains("systemctl restart frc-robot")) {
      Path rc = rootDir.resolve("robotCommand");
      String cmdText =
          Files.isRegularFile(rc) ? Files.readString(rc, StandardCharsets.UTF_8) : null;
      lastRestartedJar = RobotFileOps.parseJarPathFromRobotCommand(cmdText);
      restartCount.incrementAndGet();
      recordOp("restart:" + lastRestartedJar);
      if (simulateRebootOnRestart && robotJvmRunning) {
        simulateRobotBootAfterRestart();
      }
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("&& tar -xf - -C ")) {
      String staged = extractSingleQuotedAfter(cmd, "-C ");
      Path stagedDir = resolvePath(staged);
      deleteRecursively(stagedDir);
      Files.createDirectories(stagedDir);
      if (stdin != null && stdin.length > 0) {
        extractUstarTar(stdin, stagedDir);
      }
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("cp -r ") && cmd.contains("echo COPIED")) {
      String src = extractSingleQuotedAfter(cmd, "cp -r ");
      String afterCp = cmd.substring(cmd.indexOf("cp -r ") + 6);
      List<String> mvPaths = extractTwoSingleQuotedAfter(afterCp, "; fi) && mv ");
      String dst = mvPaths.get(1);
      Path srcDir = resolvePath(src);
      if (!Files.isDirectory(srcDir)) {
        return new ExecResult(0, "", "");
      }
      Path dstDir = resolvePath(dst);
      Path tmp = dstDir.resolveSibling(dstDir.getFileName() + ".fluxtray.tmp");
      deleteRecursively(tmp);
      Files.createDirectories(tmp);
      copyTree(srcDir, tmp);
      deleteRecursively(dstDir);
      Files.move(tmp, dstDir, StandardCopyOption.REPLACE_EXISTING);
      recordOp("copyDir:" + displayRel(src) + "->" + displayRel(dst));
      return new ExecResult(0, "COPIED\n", "");
    }
    if (cmd.contains("cp -f ") && cmd.contains("echo COPIED")) {
      String src = extractSingleQuotedAfter(cmd, "cp -f ");
      List<String> mvPaths = extractTwoSingleQuotedAfter(cmd, "&& mv -f ");
      String dst = mvPaths.get(1);
      Path srcFile = resolvePath(src);
      if (!Files.isRegularFile(srcFile)) {
        return new ExecResult(0, "", "");
      }
      Path dstFile = resolvePath(dst);
      Files.createDirectories(dstFile.getParent());
      Path tmp = dstFile.resolveSibling(dstFile.getFileName() + ".fluxtray.tmp");
      Files.copy(srcFile, tmp, StandardCopyOption.REPLACE_EXISTING);
      Files.move(tmp, dstFile, StandardCopyOption.REPLACE_EXISTING);
      recordOp("copyFile:" + displayRel(src) + "->" + displayRel(dst));
      return new ExecResult(0, "COPIED\n", "");
    }
    if (cmd.contains("; fi) && mv ")) {
      List<String> mvPaths = extractTwoSingleQuotedAfter(cmd, "; fi) && mv ");
      Path stagedDir = resolvePath(mvPaths.get(0));
      Path targetDir = resolvePath(mvPaths.get(1));
      deleteRecursively(targetDir);
      Files.createDirectories(targetDir.getParent());
      Files.move(stagedDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
      recordOp("replaceDirAtomic:" + displayRel(mvPaths.get(1)));
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("&& mv -f ")) {
      List<String> mvPaths = extractTwoSingleQuotedAfter(cmd, "&& mv -f ");
      Path src = resolvePath(mvPaths.get(0));
      Path dst = resolvePath(mvPaths.get(1));
      Files.createDirectories(dst.getParent());
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
      recordOp("uploadAtomic:" + displayRel(mvPaths.get(1)));
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("rm -rf ") && cmd.contains("&& mkdir -p ") && !cmd.contains("tar -xf")) {
      String staged = extractSingleQuotedAfter(cmd, "&& mkdir -p ");
      Path stagedDir = resolvePath(staged);
      deleteRecursively(stagedDir);
      Files.createDirectories(stagedDir);
      return new ExecResult(0, "", "");
    }
    if (cmd.contains("rm -f ") && cmd.contains("echo DELETED")) {
      String p = extractSingleQuotedAfter(cmd, "rm -f ");
      boolean deleted = Files.deleteIfExists(resolvePath(p));
      return new ExecResult(0, deleted ? "DELETED\n" : "", "");
    }

    throw new IOException("MockRobotServer unsupported command: " + cmd);
  }

  private void simulateRobotBootAfterRestart() throws IOException {
    int nextPid = simulatedPid.incrementAndGet();
    long nowMs = clockMs.getAsLong();
    String id = "roborio-2026".equalsIgnoreCase(controllerPlatform) ? "FUEL" : "COMP_2027";
    Path idFile = rootDir.resolve(FluxContracts.ROBOT_IDENTITY_FILENAME);
    if (Files.isRegularFile(idFile)) {
      String rawId = Files.readString(idFile, StandardCharsets.UTF_8).trim();
      if (!rawId.isEmpty()) {
        id = rawId;
      }
    } else {
      Path hbPath = resolvePath(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
      if (Files.isRegularFile(hbPath)) {
        for (String ln : Files.readAllLines(hbPath, StandardCharsets.UTF_8)) {
          if (ln.startsWith("ROBOT_ID=") && !ln.substring(9).trim().isEmpty()) {
            id = ln.substring(9).trim();
          }
        }
      }
    }
    Path stampPath = rootDir.resolve("deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME);
    if (Files.isRegularFile(stampPath)) {
      PackageDeployer.DeployStamp stamp =
          PackageDeployer.DeployStamp.fromJson(Files.readString(stampPath, StandardCharsets.UTF_8));
      if (stamp != null) {
        Path metaPath = rootDir.resolve("logs/" + FluxContracts.RUN_META_FILENAME);
        Files.createDirectories(metaPath.getParent());
        // Mirror ConfigChangeWatchdog.resolveBootConfigChannel: package deploys leave
        // configChannel as STABLE unless an explicit active-profile.txt directive overrides it.
        String ch = "STABLE";
        String preset = "STABLE";
        Path directivePath = rootDir.resolve("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
        if (Files.isRegularFile(directivePath)) {
          try {
            FluxFig.ActiveProfileDirective dir =
                FluxFig.parseActiveProfileDirective(
                    Files.readString(directivePath, StandardCharsets.UTF_8));
            if (dir != null && dir.channel() != null && !dir.channel().isBlank()) {
              ch = dir.channel().trim();
            }
            if (dir != null && dir.preset() != null && !dir.preset().isBlank()) {
              preset = dir.preset().trim();
            }
          } catch (IllegalArgumentException ignored) {
          }
        }
        int loopMs = 20;
        String metaJson =
            "{\n"
                + "  \"robotId\": \""
                + id
                + "\",\n"
                + "  \"profile\": \""
                + id
                + "\",\n"
                + "  \"configSha256\": \""
                + stamp.configSha()
                + "\",\n"
                + "  \"gitSha\": \""
                + stamp.gitSha()
                + "\",\n"
                + "  \"configChannel\": \""
                + ch
                + "\",\n"
                + "  \"configPreset\": \""
                + preset
                + "\",\n"
                + "  \"loopPeriodMs\": "
                + loopMs
                + ",\n"
                + "  \"source\": \"robot\",\n"
                + "  \"robotIdSource\": \"robot\"\n"
                + "}\n";
        Files.writeString(metaPath, metaJson, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(metaPath, java.nio.file.attribute.FileTime.fromMillis(nowMs));
      }
    }
    String payload =
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + nowMs
            + "\nROBOT_ID="
            + id
            + "\nPID="
            + nextPid
            + "\n";
    Path stateFile = resolvePath(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
    Files.createDirectories(stateFile.getParent());
    Files.writeString(stateFile, payload, StandardCharsets.UTF_8);
    this.autoRefreshHeartbeat = true;
  }

  private ExecResult handleHeartbeatProbe(String cmd) throws IOException {
    String hbPath = extractSingleQuotedAfter(cmd, "if [ -f ");
    Path hbFile = resolvePath(hbPath);
    long nowMs = clockMs.getAsLong();
    long nowSec = nowMs / 1_000L;
    StringBuilder out = new StringBuilder();
    out.append("REMOTE_EPOCH_SEC=").append(nowSec).append('\n');
    out.append("ROBOT_JVM_RUNNING=").append(robotJvmRunning ? "1" : "0").append('\n');
    if (Files.isRegularFile(hbFile)) {
      out.append("HEARTBEAT_PRESENT=1\n");
      String content = Files.readString(hbFile, StandardCharsets.UTF_8);
      if (autoRefreshHeartbeat) {
        content = content.replaceAll("(?m)^EPOCH_MS=.*$", "EPOCH_MS=" + nowMs);
      }
      out.append(content);
      if (!content.endsWith("\n")) {
        out.append('\n');
      }
    } else {
      out.append("HEARTBEAT_PRESENT=0\n");
    }
    return new ExecResult(0, out.toString(), "");
  }

  private ExecResult handleLogProbe() throws IOException {
    recordOp("listLogs");
    StringBuilder out = new StringBuilder();
    Path logsDir = rootDir.resolve("logs");
    if (Files.isDirectory(logsDir)) {
      String remoteRoot = remoteHomeDir + "/logs";
      try (Stream<Path> walk = Files.walk(logsDir)) {
        for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
          String rel = logsDir.relativize(p).toString().replace('\\', '/');
          long size = Files.size(p);
          long mtimeSec = Files.getLastModifiedTime(p).toMillis() / 1_000L;
          out.append(remoteRoot)
              .append('|')
              .append(remoteRoot)
              .append('|')
              .append(remoteRoot)
              .append('/')
              .append(rel)
              .append('|')
              .append(size)
              .append('|')
              .append(mtimeSec)
              .append('\n');
        }
      }
    }
    return new ExecResult(0, out.toString(), "");
  }

  private ExecResult handleDiagnostics() throws IOException {
    java.nio.file.FileStore store = Files.getFileStore(rootDir);
    long freeMb = store.getUsableSpace() / (1024L * 1024L);
    long totalMb = store.getTotalSpace() / (1024L * 1024L);
    int wpiCount = 0;
    long wpiBytes = 0L;
    int hootCount = 0;
    long hootBytes = 0L;
    Path logsDir = rootDir.resolve("logs");
    if (Files.isDirectory(logsDir)) {
      try (Stream<Path> walk = Files.walk(logsDir, 3)) {
        for (Path p : walk.filter(Files::isRegularFile).toList()) {
          String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
          long sz = Files.size(p);
          if (name.endsWith(".wpilog")) {
            wpiCount++;
            wpiBytes += sz;
          } else if (name.endsWith(".hoot")) {
            hootCount++;
            hootBytes += sz;
          }
        }
      }
    }
    long pid = robotJvmRunning ? 1234L : -1L;
    String out =
        "INT="
            + freeMb
            + "|"
            + totalMb
            + "\nUSB=0|-1|-1\nWPI="
            + wpiCount
            + "|"
            + wpiBytes
            + "\nHOOT="
            + hootCount
            + "|"
            + hootBytes
            + "\nPID="
            + pid
            + "\nUP=mock-up\n";
    return new ExecResult(0, out, "");
  }

  private ExecResult handleBatchMetadataProbe(String cmd) throws IOException {
    String nonce = extractSingleQuotedAfter(cmd, RemoteStatusProbe.META_HEADER_PREFIX + "%s\\n' ");
    String hbPath = FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH;
    int hbIdx = cmd.indexOf("HEARTBEAT@@\\n'; ");
    if (hbIdx >= 0) {
      int ifIdx = cmd.indexOf("&& if [ -f ", hbIdx);
      if (ifIdx >= 0) {
        hbPath = extractSingleQuotedAfter(cmd.substring(ifIdx), "&& if [ -f ");
      }
    }
    StringBuilder out = new StringBuilder(1024);
    out.append(RemoteStatusProbe.META_HEADER_PREFIX).append(nonce).append('\n');
    appendBatchSection(out, nonce, "ARCH", exec("uname -m", null, null).stdout());
    String marker = RemoteStatusProbe.unreadableMarker(nonce);
    appendBatchSection(
        out,
        nonce,
        "IDENTITY",
        readFileTextOrMarker(remoteHomeDir + "/" + FluxContracts.ROBOT_IDENTITY_FILENAME, marker));
    appendBatchSection(out, nonce, "SERIAL", hardwareSerial + "\n");
    appendBatchSection(
        out,
        nonce,
        "HEARTBEAT",
        handleHeartbeatProbe("if [ -f " + RobotFileOps.shQuote(hbPath) + " ]").stdout());
    appendBatchSection(
        out, nonce, "ROBOT_CMD", readFileTextOrMarker(remoteHomeDir + "/robotCommand", marker));
    appendBatchSection(
        out,
        nonce,
        "DEPLOY_STAMP",
        readFileTextOrMarker(
            remoteHomeDir + "/deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME, marker));
    appendBatchSection(
        out,
        nonce,
        "ACTIVE_PROFILE",
        readFileTextOrMarker(
            remoteHomeDir + "/deploy/configs/" + frc.lib.fluxfig.FluxFig.ACTIVE_PROFILE_FILE,
            marker));
    Path prevJarPath = resolvePath(remoteHomeDir + "/jars/prev_stable.jar");
    boolean prevJarOk =
        Files.isRegularFile(prevJarPath)
            && Files.isReadable(prevJarPath)
            && Files.size(prevJarPath) > 0L;
    appendBatchSection(out, nonce, "PREV_JAR_EXISTS", prevJarOk ? "EXISTS\n" : "");
    Path prevDirPath = resolvePath(remoteHomeDir + "/jars/prev_stable_deploy");
    boolean prevDirOk =
        Files.isDirectory(prevDirPath)
            && Files.isReadable(prevDirPath)
            && Files.isExecutable(prevDirPath);
    appendBatchSection(out, nonce, "PREV_DIR_EXISTS", prevDirOk ? "EXISTS\n" : "");
    appendBatchSection(
        out,
        nonce,
        "PREV_STAMP",
        readFileTextOrMarker(
            remoteHomeDir + "/jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME,
            marker));
    Path prevParamsPath =
        resolvePath(remoteHomeDir + "/jars/prev_stable_deploy/configs/parameters.csv");
    String prevParams =
        (Files.isRegularFile(prevParamsPath)
                && Files.isReadable(prevParamsPath)
                && Files.size(prevParamsPath) > 0L)
            ? Files.readString(prevParamsPath, StandardCharsets.UTF_8)
            : "";
    appendBatchSection(
        out,
        nonce,
        "PREV_PARAMS",
        prevParams.length() > 4096 ? prevParams.substring(0, 4096) : prevParams);
    appendBatchSection(
        out,
        nonce,
        "LAST_STABLE_CFG_SHA",
        readFileTextOrMarker(
            remoteHomeDir + "/" + ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE, marker));
    appendBatchSection(
        out,
        nonce,
        "RUN_META_INT",
        exec(
                RobotFileOps.buildReadFileWithMtimeCommand(
                    remoteHomeDir + "/logs/" + FluxContracts.RUN_META_FILENAME),
                null,
                null)
            .stdout());
    appendBatchSection(
        out,
        nonce,
        "RUN_META_USB",
        exec(
                RobotFileOps.buildReadFileWithMtimeCommand(
                    "/U/logs/" + FluxContracts.RUN_META_FILENAME),
                null,
                null)
            .stdout());
    appendBatchSection(out, nonce, "DIAG", handleDiagnostics().stdout());
    appendBatchSection(
        out,
        nonce,
        "LOG_SCAN",
        exec(RobotFileOps.buildRecentLogErrorsCommand(remoteHomeDir, 5), null, null).stdout());
    out.append('\n').append(RemoteStatusProbe.endMarker(nonce)).append('\n');
    return new ExecResult(0, out.toString(), "");
  }

  private ExecResult handleBatchHashProbe(String cmd) throws IOException {
    String nonce = extractSingleQuotedAfter(cmd, RemoteStatusProbe.HASH_HEADER_PREFIX + "%s\\n' ");
    String activeShaOut = "";
    if (cmd.contains("ACTIVE_JAR_SHA@@\\n'; if [ -f ")) {
      String activeJar = extractSingleQuotedAfter(cmd, "ACTIVE_JAR_SHA@@\\n'; if [ -f ");
      activeShaOut = exec("sha256sum " + RobotFileOps.shQuote(activeJar), null, null).stdout();
    }
    StringBuilder out = new StringBuilder(512);
    out.append(RemoteStatusProbe.HASH_HEADER_PREFIX).append(nonce).append('\n');
    appendBatchSection(out, nonce, "ACTIVE_JAR_SHA", activeShaOut);
    appendBatchSection(
        out,
        nonce,
        "DEPLOY_MANIFEST",
        exec(RobotFileOps.buildDirectoryManifestCommand(remoteHomeDir + "/deploy"), null, null)
            .stdout());
    appendBatchSection(
        out,
        nonce,
        "PREV_JAR_SHA",
        exec(
                "sha256sum " + RobotFileOps.shQuote(remoteHomeDir + "/jars/prev_stable.jar"),
                null,
                null)
            .stdout());
    appendBatchSection(
        out,
        nonce,
        "PREV_DEPLOY_MANIFEST",
        exec(
                RobotFileOps.buildDirectoryManifestCommand(
                    remoteHomeDir + "/jars/prev_stable_deploy"),
                null,
                null)
            .stdout());
    out.append('\n').append(RemoteStatusProbe.endMarker(nonce)).append('\n');
    return new ExecResult(0, out.toString(), "");
  }

  private String readFileTextOrMarker(String remoteFullPath, String unreadableMarker)
      throws IOException {
    Path file = resolvePath(remoteFullPath);
    if (!Files.exists(file) && !Files.isSymbolicLink(file)) {
      return "";
    }
    if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
      return unreadableMarker;
    }
    try {
      return Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException ex) {
      return unreadableMarker;
    }
  }

  private static void appendBatchSection(
      StringBuilder out, String nonce, String name, String body) {
    out.append('\n').append(RemoteStatusProbe.sectionMarker(nonce, name)).append('\n');
    if (body != null && !body.isEmpty()) {
      out.append(body);
    }
  }

  private static String extractSingleQuotedAfter(String cmd, String marker) throws IOException {
    int idx = cmd.indexOf(marker);
    if (idx < 0) {
      throw new IOException("Expected marker '" + marker + "' in command: " + cmd);
    }
    int start = cmd.indexOf('\'', idx + marker.length());
    if (start < 0) {
      throw new IOException("Missing opening quote after '" + marker + "' in command: " + cmd);
    }
    return readSingleQuoted(cmd, start).value();
  }

  private static List<String> extractTwoSingleQuotedAfter(String cmd, String marker)
      throws IOException {
    int idx = cmd.indexOf(marker);
    if (idx < 0) {
      throw new IOException("Expected marker '" + marker + "' in command: " + cmd);
    }
    int q1 = cmd.indexOf('\'', idx + marker.length());
    QuotedToken t1 = readSingleQuoted(cmd, q1);
    int q2 = cmd.indexOf('\'', t1.nextIndex());
    QuotedToken t2 = readSingleQuoted(cmd, q2);
    return List.of(t1.value(), t2.value());
  }

  private record QuotedToken(String value, int nextIndex) {}

  private static QuotedToken readSingleQuoted(String s, int openIdx) throws IOException {
    if (openIdx < 0 || openIdx >= s.length() || s.charAt(openIdx) != '\'') {
      throw new IOException("Expected single quote at index " + openIdx);
    }
    StringBuilder sb = new StringBuilder();
    int i = openIdx + 1;
    while (i < s.length()) {
      char c = s.charAt(i++);
      if (c == '\'') {
        if (i + 2 < s.length()
            && s.charAt(i) == '\\'
            && s.charAt(i + 1) == '\''
            && s.charAt(i + 2) == '\'') {
          sb.append('\'');
          i += 3;
        } else {
          return new QuotedToken(sb.toString(), i);
        }
      } else {
        sb.append(c);
      }
    }
    throw new IOException("Unterminated single-quoted token");
  }

  private static void extractUstarTar(byte[] tarBytes, Path destDir) throws IOException {
    int offset = 0;
    while (offset + 512 <= tarBytes.length) {
      boolean allZero = true;
      for (int i = 0; i < 512; i++) {
        if (tarBytes[offset + i] != 0) {
          allZero = false;
          break;
        }
      }
      if (allZero) {
        break;
      }
      String name = readNullTerminatedAscii(tarBytes, offset, 100);
      String prefix = readNullTerminatedAscii(tarBytes, offset + 345, 155);
      String relPath = prefix.isEmpty() ? name : (prefix + "/" + name);
      String sizeOct = readNullTerminatedAscii(tarBytes, offset + 124, 12).trim();
      long size = sizeOct.isEmpty() ? 0L : Long.parseLong(sizeOct, 8);
      byte typeFlag = tarBytes[offset + 156];
      offset += 512;

      Path out = destDir.resolve(relPath).normalize();
      if (!out.startsWith(destDir)) {
        throw new IOException("Blocked tar path traversal: " + relPath);
      }
      if (typeFlag == '5' || relPath.endsWith("/")) {
        Files.createDirectories(out);
      } else {
        Files.createDirectories(out.getParent());
        byte[] content = new byte[(int) size];
        System.arraycopy(tarBytes, offset, content, 0, (int) size);
        Files.write(out, content);
      }
      long padded = ((size + 511L) / 512L) * 512L;
      offset += (int) padded;
    }
  }

  private static String readNullTerminatedAscii(byte[] buf, int off, int maxLen) {
    int len = 0;
    while (len < maxLen && buf[off + len] != 0) {
      len++;
    }
    return new String(buf, off, len, StandardCharsets.UTF_8);
  }

  private Path resolvePath(String raw) {
    String clean = raw;
    if (clean.startsWith("/home/lvuser/")) {
      clean = clean.substring("/home/lvuser/".length());
    } else if (clean.startsWith("/home/systemcore/")) {
      clean = clean.substring("/home/systemcore/".length());
    } else if (clean.startsWith("/")) {
      clean = clean.substring(1);
    }
    return rootDir.resolve(clean);
  }

  private String displayRel(String raw) {
    if (raw.startsWith("/home/lvuser/")) {
      return raw.substring("/home/lvuser/".length());
    }
    if (raw.startsWith("/home/systemcore/")) {
      return raw.substring("/home/systemcore/".length());
    }
    return raw;
  }

  private void ensureReachable() throws IOException {
    if (!reachable) {
      throw new IOException("Robot is currently unreachable (FMS field VLAN or powered off).");
    }
  }

  private static void copyTree(Path src, Path dst) throws IOException {
    try (Stream<Path> walk = Files.walk(src)) {
      for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
        Path out = dst.resolve(src.relativize(p));
        Files.createDirectories(out.getParent());
        Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
