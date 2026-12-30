package frc.flux.tray;

import frc.flux.tray.FluxTrayCli.CliUsageException;
import frc.flux.tray.FluxTrayCli.ParsedCommand;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxSystemSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Entry point for {@code FluxTray.jar} — the Driver Station System Tray Agent, live NT4 safety
 * lockout &amp; auto-pull daemon, two-folder Google Drive watcher ({@code code/} + {@code logs/}),
 * PCM {@code .wav} audio recorder, and CLI tool for FRC Team 10413.
 */
public final class FluxTrayMain {

  public static final String DEFAULT_DS_LOGS_DIR = "C:\\Users\\Public\\Documents\\FRC\\Log Files";

  private FluxTrayMain() {}

  public static void main(String[] args) throws Exception {
    int exitCode = execute(args, System::currentTimeMillis);
    if (exitCode != 0) {
      System.exit(exitCode);
    }
  }

  /**
   * Runs CLI command dispatch returning a process exit code (testable without {@code System.exit}).
   */
  static int execute(String[] args, LongSupplier clockMs) throws Exception {
    ParsedCommand cmd;
    try {
      cmd = FluxTrayCli.parse(args);
    } catch (CliUsageException usageEx) {
      System.err.println("ERROR: " + usageEx.getMessage());
      System.err.print(FluxTrayCli.usageText());
      return FluxTrayCli.USAGE_EXIT_CODE;
    }

    switch (cmd.verb()) {
      case HELP -> {
        System.out.print(FluxTrayCli.usageText());
        return 0;
      }
      case TRAY -> {
        TrayUi.launch(cmd, args != null ? args : new String[0], clockMs);
        return 0;
      }
      case PRINT_SSH_CAPTURE_CMD -> {
        System.out.println(FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND);
        return 0;
      }
      case INSPECT_SNAPSHOT -> {
        Path snapPath = Path.of(cmd.verbArg());
        String raw = Files.readString(snapPath, StandardCharsets.UTF_8);
        FluxSystemSnapshot snap = FluxSystemSnapshot.parse(raw);
        printSnapshotAudit(snapPath.toString(), snap);
        return 0;
      }
      case RESTORE_STABLE -> {
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
        deployer.restoreStable(robot);
        System.out.println(
            "Restored jars/prev_stable.jar + deploy/ and restarted robot on "
                + robot.controllerPlatform());
        return 0;
      }
      case ROLLBACK -> {
        int slot;
        try {
          slot = Integer.parseInt(cmd.verbArg());
        } catch (NumberFormatException nfe) {
          System.err.println(
              "ERROR: --rollback requires an integer slot 1..5 (got '" + cmd.verbArg() + "')");
          System.err.print(FluxTrayCli.usageText());
          return FluxTrayCli.USAGE_EXIT_CODE;
        }
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
        deployer.rollbackToSlot(slot, robot);
        System.out.println(
            "Rolled back to jars/prev_"
                + slot
                + ".jar + deploy/ and restarted robot on "
                + robot.controllerPlatform());
        return 0;
      }
      case DEPLOY -> {
        Path pkg = Path.of(cmd.verbArg());
        boolean force = cmd.hasFlag("--force");
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
        PackageDeployer.DeployStamp stamp = deployer.deployPackage(pkg, robot, force);
        System.out.println(
            "Deployed "
                + stamp.packageName()
                + " ["
                + stamp.channel()
                + "] (git="
                + stamp.gitSha()
                + ", config="
                + stamp.configSha()
                + ") and restarted robot");
        return 0;
      }
      case SET_MODE -> {
        FluxFig.Mode mode;
        try {
          mode = FluxFig.Mode.valueOf(cmd.verbArg().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException badMode) {
          System.err.println(
              "ERROR: --set-mode requires PRODUCTION or TUNING (got '" + cmd.verbArg() + "')");
          System.err.print(FluxTrayCli.usageText());
          return FluxTrayCli.USAGE_EXIT_CODE;
        }
        String profile = cmd.optionOrNull("--profile");
        String configSha = cmd.optionOrNull("--config-sha");
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        FluxFig.ActiveProfileDirective directive =
            switcher.switchActiveMode(profile, mode, configSha, robot);
        System.out.println(
            "Switched robot to mode="
                + directive.mode()
                + ", profile="
                + directive.profile()
                + ", config="
                + directive.expectedConfigSha256());
        return 0;
      }
      case PUSH_CONFIGS -> {
        Path configDir = Path.of(cmd.verbArg());
        String profile = cmd.optionOrNull("--profile");
        FluxFig.Mode mode = parseModeOrThrow(cmd.optionOrDefault("--mode", "PRODUCTION"));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        String sha = switcher.pushFluxFigConfigs(configDir, profile, mode, robot);
        System.out.println(
            "Pushed FluxFig configs ("
                + sha
                + ") with mode="
                + mode
                + " and restarted robot on "
                + robot.controllerPlatform());
        return 0;
      }
      case SWITCH_STABLE_CONFIG -> {
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        ConfigSwitcher.ConfigSwitchResult res = switcher.switchToStableConfig(robot);
        System.out.println(
            "Switched "
                + res.robotId()
                + " to STABLE locked base (sha="
                + res.configSha256()
                + ", mode="
                + res.mode()
                + ") and restarted robot");
        return 0;
      }
      case SWITCH_PRESET -> {
        Path presetCsv = Path.of(cmd.verbArg());
        FluxFig.Mode mode = parseModeOrThrow(cmd.optionOrDefault("--mode", "PRODUCTION"));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        ConfigSwitcher.ConfigSwitchResult res =
            switcher.switchToBehavioralPreset(presetCsv, mode, robot);
        System.out.println(
            "Switched "
                + res.robotId()
                + " to preset '"
                + res.preset()
                + "' ["
                + res.channel()
                + "] (sha="
                + res.configSha256()
                + ", mode="
                + res.mode()
                + ") and restarted robot");
        return 0;
      }
      case SWITCH_LIVE_TUNING -> {
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        ConfigSwitcher.ConfigSwitchResult res = switcher.switchToLiveTuning(robot);
        System.out.println(
            "Switched "
                + res.robotId()
                + " to Live Tuning ("
                + res.preset()
                + ") ["
                + res.channel()
                + "] (sha="
                + res.configSha256()
                + ") and restarted robot");
        return 0;
      }
      case PROMOTE_TUNING -> {
        Path configDir = Path.of(cmd.verbArg());
        String author = cmd.optionOrDefault("--author", "pit-crew");
        String notes = cmd.optionOrDefault("--notes", "");
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        FluxFig.ReleaseEntry release =
            switcher.promoteRemoteTuningSnapshot(configDir, author, notes, robot);
        System.out.println(
            "Promoted remote tuning snapshot -> "
                + release.version()
                + " (config="
                + release.configSha256()
                + ", author="
                + release.author()
                + ", notes="
                + release.notes()
                + ")");
        return 0;
      }
      case PULL_LOGS -> {
        executePullAndPackageLogs(cmd, clockMs);
        return 0;
      }
      case SYNC_PENDING -> {
        Path hubDir =
            cmd.verbArg() != null
                ? Path.of(cmd.verbArg())
                : Path.of(cmd.optionOrDefault("--hub", RunPullPipeline.DEFAULT_HUB_DIR_NAME));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        MultiMicAudioRecorder audio = new MultiMicAudioRecorder(clockMs);
        RunPullPipeline pipeline =
            new RunPullPipeline(
                hubDir,
                resolveStateDir(cmd),
                lockout,
                audio,
                clockMs,
                ZoneId.systemDefault(),
                null);
        List<CompletedRunBundle> synced = pipeline.syncPendingFmsRuns(robot);
        System.out.println("Synced " + synced.size() + " pending FMS run bundle(s).");
        for (CompletedRunBundle b : synced) {
          System.out.println("Synced logs    -> " + b.runDir().toAbsolutePath());
          System.out.println("Packaged ZIP   -> " + b.zipArchive().toAbsolutePath());
          printSnapshotAudit(b.runId(), b.systemSnapshot());
        }
        return 0;
      }
      case SELF_TEST -> {
        runSelfTest(clockMs);
        return 0;
      }
      case ROBOT_STATUS -> {
        return printRobotStatus(cmd, clockMs);
      }
      case BOOTSTRAP_ROBORIO -> {
        return executeBootstrapRoboRio(cmd, clockMs);
      }
      case VERSION -> {
        System.out.println("FluxTray " + ReleaseVersionHelper.detectCurrentVersion());
        return 0;
      }
      case CHECK_UPDATE -> {
        String repo =
            cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
        GitHubReleaseUpdater updater =
            new GitHubReleaseUpdater(repo, ReleaseVersionHelper.detectCurrentVersion());
        var outcome = updater.checkForUpdate();
        System.out.println(outcome.message());
        return 0;
      }
      case SELF_UPDATE -> {
        String repo =
            cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
        GitHubReleaseUpdater updater =
            new GitHubReleaseUpdater(repo, ReleaseVersionHelper.detectCurrentVersion());
        Path runningJar =
            ReleaseVersionHelper.resolveRunningJarPath()
                .orElseThrow(() ->
                    new IllegalStateException(
                        "Cannot --self-update when not running from a packaged FluxTray.jar"));
        var outcome =
            updater.checkAndStageUpdate(runningJar, List.of("--version"), false, () -> true);
        System.out.println(outcome.message());
        return 0;
      }
    }
    return 0;
  }

  public static void printSnapshotAudit(String label, FluxSystemSnapshot snap) {
    SelfTestRunner.printSnapshotAudit(label, snap);
  }

  static void runSelfTest(LongSupplier clockMs) throws IOException {
    SelfTestRunner.runSelfTest(clockMs);
  }

  /** Appends a timestamped diagnostic entry to persistent {@code fluxtray.log}. */
  public static synchronized void appendTrayLog(Path logFile, String level, String message) {
    if (logFile == null) {
      return;
    }
    try {
      if (logFile.getParent() != null) {
        Files.createDirectories(logFile.getParent());
      }
      String line = Instant.now() + " [" + level + "] " + message + System.lineSeparator();
      Files.writeString(
          logFile,
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException ignored) {
    }
  }

  /**
   * Auto-update is opt-in ({@code --auto-update} or {@code -Dflux.autoupdate=true}); OFF by
   * default.
   */
  static boolean isAutoUpdateEnabled(ParsedCommand cmd) {
    if (cmd != null && cmd.hasFlag("--no-auto-update")) {
      return false;
    }
    if (cmd != null && cmd.hasFlag("--auto-update")) {
      return true;
    }
    return "true".equalsIgnoreCase(System.getProperty("flux.autoupdate", "false"));
  }

  static Path resolveStateDir(ParsedCommand cmd) {
    if (cmd != null) {
      String cliState = cmd.optionOrNull("--state-dir");
      if (cliState != null && !cliState.isBlank()) {
        return Path.of(cliState.trim());
      }
    }
    String stateProp = System.getProperty("flux.state.dir");
    if (stateProp != null && !stateProp.isBlank()) {
      return Path.of(stateProp.trim());
    }
    return Path.of(System.getProperty("user.home"), ".fluxtray");
  }

  static RobotFileOps buildRobotFileOps(
      ParsedCommand cmd, RobotSafetyLockout lockout, LongSupplier clockMs) {
    String host = cmd.optionOrNull("--host");
    boolean isSystemCore = cmd.hasFlag("--systemcore");
    boolean allowMissingHeartbeat = cmd.hasFlag("--allow-missing-heartbeat");
    List<String> hosts =
        (host != null && !host.isBlank())
            ? List.of(host.trim())
            : (isSystemCore
                ? SshRobotTransport.SYSTEMCORE_CANDIDATE_HOSTS
                : SshRobotTransport.ROBORIO_CANDIDATE_HOSTS);
    SshRobotTransport transport = new SshRobotTransport(hosts, isSystemCore);
    return new RobotFileOps(transport, lockout, clockMs, allowMissingHeartbeat);
  }

  static String resolveLaptopId() {
    try {
      String h = java.net.InetAddress.getLocalHost().getHostName();
      if (h != null && !h.isBlank()) {
        return h;
      }
    } catch (Exception ignored) {
    }
    return "ds-laptop";
  }

  private static FluxFig.Mode parseModeOrThrow(String raw) {
    try {
      return FluxFig.Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new CliUsageException("Invalid --mode '" + raw + "' (expected PRODUCTION or TUNING)");
    }
  }

  private static int executeBootstrapRoboRio(ParsedCommand cmd, LongSupplier clockMs)
      throws IOException {
    String robotId;
    try {
      robotId = RobotBootstrapper.normalizeAndValidateRobotId(cmd.verbArg());
    } catch (IllegalArgumentException badId) {
      System.err.println("ERROR: " + badId.getMessage());
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    String pkgOpt = cmd.optionOrNull("--package");
    Path stablePkg = (pkgOpt != null && !pkgOpt.isBlank()) ? Path.of(pkgOpt.trim()) : null;
    String keyOpt = cmd.optionOrNull("--ssh-key");
    Path sshKey = (keyOpt != null && !keyOpt.isBlank()) ? Path.of(keyOpt.trim()) : null;
    boolean skipSshKey = cmd.hasFlag("--skip-ssh-key");
    boolean force = cmd.hasFlag("--force");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
    RobotBootstrapper bootstrapper = new RobotBootstrapper();
    RobotBootstrapper.BootstrapResult res =
        bootstrapper.bootstrap(
            robotId,
            robot,
            deployer,
            sshKey,
            skipSshKey,
            stablePkg,
            force,
            line -> {
              System.out.println(line);
              System.out.flush();
            });

    System.out.println("Bootstrap Complete: " + res.robotId() + " (" + res.host() + ")");
    System.out.println(
        "SSH Key           : "
            + (res.sshKeyInstalled()
                ? (res.usedInteractiveKeyInstall() ? "INSTALLED (interactive)" : "VERIFIED")
                : "SKIPPED"));
    System.out.println(
        "Hardware Serial   : "
            + (!res.hardwareSerial().isEmpty()
                ? res.hardwareSerial()
                : "<unavailable via SSH; read from http://" + res.host() + ">"));
    System.out.println(
        "Heartbeat Confirm : " + (res.heartbeatConfirmed() ? "CONFIRMED DISABLED" : "PENDING"));
    if (res.seededStableStamp() != null) {
      System.out.println(
          "Seeded STABLE     : "
              + res.seededStableStamp().packageName()
              + " ["
              + res.seededStableStamp().channel()
              + "] git="
              + res.seededStableStamp().gitSha()
              + " config="
              + res.seededStableStamp().configSha());
      String cfgWarn = deployer.getLastDeployConfigWarning();
      if (cfgWarn != null && !cfgWarn.isBlank()) {
        System.out.println("Config Warning    : " + cfgWarn);
      }
    }
    printStatusRecord(res.status());
    return 0;
  }

  private static int printRobotStatus(ParsedCommand cmd, LongSupplier clockMs) throws IOException {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    PackageDeployer.RobotCodeStatus status = PackageDeployer.inspectRobotCode(robot);
    printStatusRecord(status);
    return status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE ? 2 : 0;
  }

  static String formatStatusRecord(PackageDeployer.RobotCodeStatus status) {
    StringBuilder sb = new StringBuilder(512);
    sb.append("Robot Code Status : ").append(status.summary()).append('\n');
    sb.append("Generation        : ").append(status.generation()).append('\n');
    sb.append("Platform          : ").append(status.platform()).append('\n');
    if (status.generation() != PackageDeployer.CodeGeneration.UNREACHABLE) {
      sb.append("Active JAR        : ").append(status.activeJar()).append('\n');
      sb.append("Heartbeat (")
          .append(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH)
          .append("): ")
          .append(
              status.heartbeat() != null && status.heartbeat().present()
                  ? status.heartbeat().state() + " (robotId=" + status.heartbeat().robotId() + ")"
                  : "ABSENT")
          .append('\n');
      sb.append("Deploy Stamp      : ");
      if (status.deployStamp() != null) {
        sb.append(status.deployStamp().packageName())
            .append(" [")
            .append(status.deployStamp().channel())
            .append("] git=")
            .append(status.deployStamp().gitSha());
        if (status.deployStamp().configSha() != null
            && !status.deployStamp().configSha().isBlank()) {
          sb.append(" config=").append(status.deployStamp().configSha());
        }
      } else {
        sb.append("ABSENT");
      }
      sb.append('\n');
      sb.append("prev_stable.jar   : ")
          .append(status.hasPrevStable() ? "PRESENT" : "ABSENT")
          .append('\n');
      RobotFileOps.RobotDiagnostics d = status.diagnostics();
      if (d != null) {
        sb.append("Internal Storage  : ")
            .append(
                d.internalFreeMb() >= 0L
                    ? d.internalFreeMb() + " MB free / " + d.internalTotalMb() + " MB total"
                    : "unknown")
            .append('\n');
        sb.append("USB Stick         : ")
            .append(
                d.usbMounted()
                    ? d.usbFreeMb() + " MB free / " + d.usbTotalMb() + " MB total"
                    : "not mounted")
            .append('\n');
        sb.append(
                String.format(
                    Locale.US,
                    "Logs on Robot     : %d .wpilog (%.1f MB), %d .hoot (%.1f MB)",
                    d.wpilogCount(),
                    d.wpilogBytes() / (1024.0 * 1024.0),
                    d.hootCount(),
                    d.hootBytes() / (1024.0 * 1024.0)))
            .append('\n');
        sb.append("Robot Java PID    : ")
            .append(d.javaPid() > 0L ? d.javaPid() : "not running")
            .append('\n');
        if (d.uptimeLine() != null && !d.uptimeLine().isBlank()) {
          sb.append("Uptime            : ").append(d.uptimeLine()).append('\n');
        }
      }
    }
    return sb.toString();
  }

  private static void printStatusRecord(PackageDeployer.RobotCodeStatus status) {
    System.out.print(formatStatusRecord(status));
  }

  private static void executePullAndPackageLogs(ParsedCommand cmd, LongSupplier clockMs)
      throws IOException {
    Path hubDir = Path.of(cmd.optionOrDefault("--hub", RunPullPipeline.DEFAULT_HUB_DIR_NAME));
    Path customOutputDir = null;
    String customZipFileName = null;

    if (cmd.verbArg() != null && !cmd.verbArg().isBlank()) {
      Path posPath = Path.of(cmd.verbArg());
      if (posPath.getFileName() != null
          && (RunPullPipeline.DEFAULT_HUB_DIR_NAME.equalsIgnoreCase(
                  posPath.getFileName().toString())
              || Files.isDirectory(posPath.resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME)))) {
        hubDir = posPath;
      } else {
        customOutputDir = posPath;
      }
    }

    String dirFlag = cmd.optionOrNull("--dir");
    if (dirFlag != null && !dirFlag.isBlank()) {
      customOutputDir = Path.of(dirFlag);
    }

    String fileFlag =
        cmd.optionOrNull("--file") != null ? cmd.optionOrNull("--file") : cmd.optionOrNull("--zip");
    if (fileFlag != null && !fileFlag.isBlank()) {
      Path fp = Path.of(fileFlag);
      if (fp.getParent() != null) {
        customOutputDir = fp.getParent();
        customZipFileName = fp.getFileName().toString();
      } else {
        customZipFileName = fileFlag;
      }
    }

    String outFlag =
        cmd.optionOrNull("--out") != null
            ? cmd.optionOrNull("--out")
            : cmd.optionOrNull("--output");
    if (outFlag != null && !outFlag.isBlank()) {
      Path op = Path.of(outFlag);
      if (outFlag.toLowerCase(Locale.ROOT).endsWith(".zip")) {
        if (op.getParent() != null) {
          customOutputDir = op.getParent();
        }
        customZipFileName = op.getFileName().toString();
      } else {
        customOutputDir = op;
      }
    }

    long nowMs = clockMs.getAsLong();
    String runId = cmd.optionOrDefault("--run-id", "run_" + nowMs);
    String robotName = cmd.optionOrNull("--robot");
    Path dsLogDir = Path.of(cmd.optionOrDefault("--ds-logs", DEFAULT_DS_LOGS_DIR));
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(clockMs);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            hubDir, resolveStateDir(cmd), lockout, audio, clockMs, ZoneId.systemDefault(), null);
    PullOptions opts =
        new PullOptions(
            runId,
            robotName,
            "",
            "",
            dsLogDir,
            customOutputDir,
            customZipFileName,
            null,
            nowMs,
            false,
            false,
            false);
    CompletedRunBundle bundle = pipeline.pullRun(opts, robot);
    System.out.println("Packaged ZIP   -> " + bundle.zipArchive().toAbsolutePath());
    printSnapshotAudit(bundle.runId(), bundle.systemSnapshot());
  }
}
