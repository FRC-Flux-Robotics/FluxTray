package frc.flux.tray;

import frc.flux.tray.FluxTrayCli.CliUsageException;
import frc.flux.tray.FluxTrayCli.ParsedCommand;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.FmsSyncResult;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import frc.lib.fluxfig.FluxSystemSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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

    if (cmd.verb() != FluxTrayCli.Verb.HELP
        && cmd.verb() != FluxTrayCli.Verb.VERSION
        && cmd.verb() != FluxTrayCli.Verb.PRINT_SSH_CAPTURE_CMD
        && cmd.verb() != FluxTrayCli.Verb.PRINT_UI_LABELS
        && cmd.verb() != FluxTrayCli.Verb.SELF_TEST
        && cmd.verb() != FluxTrayCli.Verb.ROBOT_STATUS
        && cmd.verb() != FluxTrayCli.Verb.TRAY) {
      new AttemptJournal(
              resolveStateDir(cmd), clockMs, null, ReleaseVersionHelper.detectCurrentVersion())
          .reconcileInterruptedOnStartup();
    }

    switch (cmd.verb()) {
      case HELP -> {
        System.out.print(FluxTrayCli.usageText());
        return 0;
      }
      case TRAY -> {
        return TrayUi.launch(cmd, args != null ? args : new String[0], clockMs);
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
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(cmd), clockMs);
        AttemptJournal.AttemptHandle attempt =
            startCliAttempt(cmd, clockMs, AttemptJournal.AttemptKind.RESTORE_STABLE, "", robot, "");
        try {
          PackageDeployer.DeployStamp expectedStamp = null;
          try {
            expectedStamp =
                PackageDeployer.DeployStamp.fromJson(
                    robot
                        .forRecoveryRestore()
                        .readRemoteText(
                            "jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
          } catch (Exception ignored) {
          }
          deployer.restoreStable(robot);
          PostRestartVerifier.VerificationResult v =
              PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forRestore(null, expectedStamp),
                  PostRestartVerifier.DEFAULT_TIMEOUT_MS,
                  PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS,
                  deployer.getLastPreRestartSample(),
                  deployer.getLastPreRestartClockMs());
          attempt.setObservedRobot(v.observedRobot());
          attempt.setObservedVersion(v.observedVersion());
          if (!v.isVerified()) {
            System.err.println("WARNING: " + v.summary());
            attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "3", v.summary());
            return 3;
          }
          String msg =
              "Restored jars/prev_stable.jar + deploy/ and restarted robot on "
                  + robot.controllerPlatform();
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
          System.out.println(msg);
          return 0;
        } catch (Exception ex) {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", ex.getMessage());
          throw ex;
        }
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
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(cmd), clockMs);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.ROLLBACK,
            robot,
            "slot-" + slot,
            () -> {
              PackageDeployer.DeployStamp expectedStamp =
                  PackageDeployer.DeployStamp.fromJson(
                      robot.readRemoteText(
                          "jars/prev_" + slot + "_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
              deployer.rollbackToSlot(slot, robot);
              return new CliMutationResult(
                  "Rolled back to jars/prev_"
                      + slot
                      + ".jar + deploy/ and restarted robot on "
                      + robot.controllerPlatform(),
                  PostRestartVerifier.Expectation.forPackage(expectedStamp, null));
            });
      }
      case DEPLOY -> {
        Path pkg = Path.of(cmd.verbArg());
        boolean force = cmd.hasFlag("--force");
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(cmd), clockMs);
        AttemptJournal.AttemptHandle attempt =
            startCliAttempt(
                cmd,
                clockMs,
                AttemptJournal.AttemptKind.ROBOT_DEPLOY,
                "",
                robot,
                pkg.getFileName().toString());
        try {
          PackageDeployer.DeployStamp stamp = deployer.deployPackage(pkg, robot, force);
          String restartWarn = deployer.getLastDeployRestartWarning();
          if (restartWarn != null && !restartWarn.isBlank()) {
            String unv = PostRestartVerifier.UNVERIFIED_PREFIX + ": " + restartWarn;
            System.err.println("WARNING: " + unv);
            attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "3", unv);
            return 3;
          }
          PostRestartVerifier.VerificationResult v =
              PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(stamp, null),
                  PostRestartVerifier.DEFAULT_TIMEOUT_MS,
                  PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS,
                  deployer.getLastPreRestartSample(),
                  deployer.getLastPreRestartClockMs());
          attempt.setObservedRobot(v.observedRobot());
          attempt.setObservedVersion(v.observedVersion());
          if (!v.isVerified()) {
            System.err.println("WARNING: " + v.summary());
            attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "3", v.summary());
            return 3;
          }
          String msg =
              "Deployed "
                  + stamp.packageName()
                  + " ["
                  + stamp.channel()
                  + "] (git="
                  + stamp.gitSha()
                  + ", config="
                  + stamp.configSha()
                  + ") and restarted robot";
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
          System.out.println(msg);
          return 0;
        } catch (PackageDeployer.BackupFailedException bfe) {
          attempt.finish(AttemptJournal.AttemptResult.HELD, "1", bfe.getMessage());
          throw bfe;
        } catch (Exception ex) {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", ex.getMessage());
          throw ex;
        }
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
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            mode.name(),
            () -> {
              FluxFig.ActiveProfileDirective directive =
                  switcher.switchActiveMode(profile, mode, configSha, robot);
              return new CliMutationResult(
                  "Switched robot to mode="
                      + directive.mode()
                      + ", profile="
                      + directive.profile()
                      + ", config="
                      + directive.expectedConfigSha256(),
                  PostRestartVerifier.Expectation.forConfig(
                      null,
                      directive.expectedConfigSha256(),
                      directive.channel(),
                      directive.preset(),
                      directive.mode()));
            });
      }
      case PUSH_CONFIGS -> {
        Path configDir = Path.of(cmd.verbArg());
        String profile = cmd.optionOrNull("--profile");
        FluxFig.Mode mode = parseModeOrThrow(cmd.optionOrDefault("--mode", "PRODUCTION"));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            "configs:" + mode,
            () -> {
              String sha = switcher.pushFluxFigConfigs(configDir, profile, mode, robot);
              String ch = mode == FluxFig.Mode.TUNING ? "EXPERIMENTAL" : "STABLE";
              String pr = mode == FluxFig.Mode.TUNING ? "live-tuning" : "STABLE";
              return new CliMutationResult(
                  "Pushed FluxFig configs ("
                      + sha
                      + ") with mode="
                      + mode
                      + " and restarted robot on "
                      + robot.controllerPlatform(),
                  PostRestartVerifier.Expectation.forConfig(null, sha, ch, pr, mode));
            });
      }
      case SWITCH_STABLE_CONFIG -> {
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            "STABLE",
            () -> {
              ConfigSwitcher.ConfigSwitchResult res = switcher.switchToStableConfig(robot);
              return new CliMutationResult(
                  "Switched "
                      + res.robotId()
                      + " to STABLE locked base (sha="
                      + res.configSha256()
                      + ", mode="
                      + res.mode()
                      + ") and restarted robot",
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(),
                      res.configSha256(),
                      "STABLE",
                      "STABLE",
                      FluxFig.Mode.PRODUCTION));
            });
      }
      case SWITCH_PRESET -> {
        Path presetCsv = Path.of(cmd.verbArg());
        FluxFig.Mode mode = parseModeOrThrow(cmd.optionOrDefault("--mode", "PRODUCTION"));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            presetCsv.getFileName().toString(),
            () -> {
              ConfigSwitcher.ConfigSwitchResult res =
                  switcher.switchToBehavioralPreset(presetCsv, mode, robot);
              return new CliMutationResult(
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
                      + ") and restarted robot",
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(), res.configSha256(), res.channel(), res.preset(), res.mode()));
            });
      }
      case SWITCH_LIVE_TUNING -> {
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            "live-tuning",
            () -> {
              ConfigSwitcher.ConfigSwitchResult res = switcher.switchToLiveTuning(robot);
              return new CliMutationResult(
                  "Switched "
                      + res.robotId()
                      + " to Live Tuning ("
                      + res.preset()
                      + ") ["
                      + res.channel()
                      + "] (sha="
                      + res.configSha256()
                      + ") and restarted robot",
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(), res.configSha256(), res.channel(), res.preset(), res.mode()));
            });
      }
      case PROMOTE_TUNING -> {
        Path configDir = Path.of(cmd.verbArg());
        String author = cmd.optionOrDefault("--author", "pit-crew");
        String notes = cmd.optionOrDefault("--notes", "");
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        ConfigSwitcher switcher = new ConfigSwitcher(lockout);
        return runCliMutation(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.CONFIG_CHANGE,
            robot,
            "promote-tuning",
            () -> {
              FluxFig.ReleaseEntry release =
                  switcher.promoteRemoteTuningSnapshot(configDir, author, notes, robot);
              return new CliMutationResult(
                  "Promoted remote tuning snapshot -> "
                      + release.version()
                      + " (config="
                      + release.configSha256()
                      + ", author="
                      + release.author()
                      + ", notes="
                      + release.notes()
                      + ")",
                  PostRestartVerifier.Expectation.forConfig(
                      null, release.configSha256(), "STABLE", "STABLE", FluxFig.Mode.PRODUCTION));
            });
      }
      case PULL_LOGS -> {
        Path stateDir = resolveStateDir(cmd);
        AttemptJournal journal =
            new AttemptJournal(
                stateDir, clockMs, null, ReleaseVersionHelper.detectCurrentVersion());
        AttemptJournal.AttemptHandle attempt =
            journal.startAttempt(
                AttemptJournal.AttemptKind.LOG_PULL,
                cmd.optionOrDefault("--robot", ""),
                cmd.hasFlag("--systemcore") ? "systemcore-2027" : "roborio-2026",
                "",
                "CLI --pull-logs");
        try {
          executePullAndPackageLogs(cmd, clockMs, attempt.attemptId());
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "CLI log pull complete.");
          return 0;
        } catch (Exception ex) {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", ex.getMessage());
          throw ex;
        }
      }
      case SYNC_PENDING -> {
        Path logsDir = resolveSyncPendingLogsDir(cmd);
        Path hubDir =
            cmd.verbArg() != null
                ? Path.of(cmd.verbArg())
                : Path.of(cmd.optionOrDefault("--hub", resolveDefaultHubDirString()));
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
        MultiMicAudioRecorder audio = new MultiMicAudioRecorder(clockMs);
        DriveWatcher.NotificationSink cliNotify =
            (lvl, title, msg) -> System.err.println(lvl + ": " + title + ": " + msg);
        RunPullPipeline pipeline =
            new RunPullPipeline(
                hubDir,
                resolveStateDir(cmd),
                lockout,
                audio,
                clockMs,
                ZoneId.systemDefault(),
                cliNotify);
        FmsSyncResult res;
        AttemptJournal.AttemptHandle attempt =
            startCliAttempt(cmd, clockMs, AttemptJournal.AttemptKind.FMS_PIT_SYNC, "", robot, "");
        try {
          pipeline.setReceiptStore(new RunReceiptStore(resolveStateDir(cmd), clockMs));
          RunPullPipeline.OutboxFlushResult outboxRes =
              pipeline.flushPendingLogsOutbox(logsDir, hubDir.resolve("code"));
          if (outboxRes.copiedCount() > 0) {
            System.out.println(
                "Copied "
                    + outboxRes.copiedCount()
                    + " queued local-outbox archive(s) to team folder (not yet mentor confirmed).");
          }
          res = pipeline.syncPendingFmsRunsDetailed(robot, logsDir);
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Synced "
                  + res.synced().size()
                  + " pending FMS run(s); "
                  + res.remainingPending()
                  + " remaining.");
        } catch (Exception ex) {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", ex.getMessage());
          throw ex;
        }
        System.out.println("Synced " + res.synced().size() + " pending FMS run bundle(s).");
        for (CompletedRunBundle b : res.synced()) {
          System.out.println("Synced logs    -> " + b.runDir().toAbsolutePath());
          System.out.println("Packaged ZIP   -> " + b.zipArchive().toAbsolutePath());
          printSnapshotAudit(b.runId(), b.systemSnapshot());
        }
        if (res.remainingPending() > 0) {
          System.err.println("Remaining pending FMS run(s): " + res.remainingPending());
          for (String reason : res.skippedReasons()) {
            System.err.println("  - " + reason);
          }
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
      case INSTALL_SSH_KEY -> {
        return executeInstallSshKey(cmd, clockMs);
      }
      case BOOTSTRAP_ROBORIO -> {
        return executeBootstrapRoboRio(cmd, clockMs);
      }
      case VERSION -> {
        String ver = ReleaseVersionHelper.detectCurrentVersion();
        Path runningJar = ReleaseVersionHelper.resolveRunningJarPath().orElse(null);
        verifyPendingCliRelaunchIfPresent(resolveStateDir(cmd), ver, runningJar, clockMs);
        System.out.println("FluxTray " + ver);
        return 0;
      }
      case PRINT_UI_LABELS -> {
        System.out.print(TrayLabels.toCatalogJson());
        return 0;
      }
      case HARDWARE_CLEARANCE -> {
        return executeHardwareClearance(cmd, clockMs);
      }
      case CHECK_UPDATE -> {
        String repo =
            cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
        GitHubReleaseUpdater updater =
            new GitHubReleaseUpdater(repo, ReleaseVersionHelper.detectCurrentVersion());
        return executeCheckUpdateWith(updater, resolveStateDir(cmd), clockMs);
      }
      case SELF_UPDATE -> {
        String repo =
            cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
        GitHubReleaseUpdater updater =
            new GitHubReleaseUpdater(repo, ReleaseVersionHelper.detectCurrentVersion());
        Path runningJar = ReleaseVersionHelper.resolveRunningJarPath().orElse(null);
        return executeSelfUpdateWith(updater, runningJar, resolveStateDir(cmd), clockMs);
      }
    }
    return 0;
  }

  static void verifyPendingCliRelaunchIfPresent(
      Path stateDir, String runningVersion, Path runningJar, LongSupplier clockMs) {
    if (stateDir == null
        || !Files.isRegularFile(stateDir.resolve(LaptopUpdateStateStore.STATE_FILE_NAME))) {
      return;
    }
    LaptopUpdateStateStore store = new LaptopUpdateStateStore(stateDir, clockMs);
    java.util.Optional<LaptopUpdateStateStore.LaptopUpdateState> existing = store.load();
    if (existing.isEmpty() || existing.get().pendingSwap() == null) {
      return;
    }
    String sha = "";
    if (runningJar != null && Files.isRegularFile(runningJar)) {
      try {
        sha = ReleaseVersionHelper.sha256Hex(Files.readAllBytes(runningJar));
      } catch (IOException ignored) {
      }
    }
    store.verifyRelaunchOnStartup(runningVersion, sha, existing.get().sourceRepo());
  }

  static int executeSelfUpdateWith(
      GitHubReleaseUpdater updater, Path runningJar, Path stateDir, LongSupplier clockMs)
      throws IOException {
    AttemptJournal journal = new AttemptJournal(stateDir, clockMs, null, updater.currentVersion());
    AttemptJournal.AttemptHandle attempt =
        journal.startAttempt(
            AttemptJournal.AttemptKind.APP_UPDATE,
            "laptop",
            updater.repoSlug(),
            "",
            "CLI --self-update");
    if (runningJar == null || !Files.isRegularFile(runningJar)) {
      String msg = "Cannot --self-update when not running from a packaged FluxTray.jar";
      attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", msg, false);
      throw new IllegalStateException(msg);
    }
    LaptopUpdateStateStore store = new LaptopUpdateStateStore(stateDir, clockMs);
    boolean[] pendingRecorded = {false};
    String prevSha = "";
    try {
      prevSha = ReleaseVersionHelper.sha256Hex(Files.readAllBytes(runningJar));
      GitHubReleaseUpdater.StageOutcome staged = updater.downloadAndStageVerified(runningJar);
      attempt.setTargetVersion(staged.latestVersion());
      if (!staged.staged()) {
        store.recordOnlineCheck(
            updater.currentVersion(),
            prevSha,
            updater.repoSlug(),
            staged.checkStatus(),
            staged.latestVersion(),
            staged.tagName());
        attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", staged.message(), false);
        System.out.println(staged.message());
        return 0;
      }
      store.recordStaged(
          updater.currentVersion(),
          prevSha,
          updater.repoSlug(),
          new LaptopUpdateStateStore.StagedRelease(
              staged.latestVersion(),
              staged.tagName(),
              staged.sha256(),
              staged.stagedJar().toAbsolutePath().normalize().toString(),
              clockMs.getAsLong(),
              updater.repoSlug()));
      String capturedPrevSha = prevSha;
      updater.installStagedUpdate(
          runningJar,
          staged.stagedJar(),
          staged.sha256(),
          List.of("--version", "--state-dir", stateDir.toAbsolutePath().normalize().toString()),
          false,
          () -> true,
          null,
          () -> {
            store.recordPendingSwap(
                updater.currentVersion(),
                capturedPrevSha,
                updater.repoSlug(),
                new LaptopUpdateStateStore.PendingSwap(
                    updater.currentVersion(),
                    capturedPrevSha,
                    staged.latestVersion(),
                    staged.tagName(),
                    staged.sha256(),
                    runningJar.toAbsolutePath().normalize().toString(),
                    staged.stagedJar().toAbsolutePath().normalize().toString(),
                    GitHubReleaseUpdater.backupJarPathFor(runningJar).toString(),
                    clockMs.getAsLong(),
                    false));
            pendingRecorded[0] = true;
          });
      String msg =
          "Verified "
              + staged.tagName()
              + " and scheduled restart (pending relaunch verification).";
      attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg, false);
      System.out.println(msg);
      return 0;
    } catch (Exception ex) {
      boolean offline = GitHubReleaseUpdater.isOfflineFailure(ex);
      String msg =
          LaptopUpdateStateStore.sanitize(
              ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
      if (pendingRecorded[0]) {
        store.clearPendingSwapOnLaunchFailure(
            updater.currentVersion(), prevSha, updater.repoSlug(), false, msg);
      } else {
        store.recordCheckFailure(
            updater.currentVersion(), prevSha, updater.repoSlug(), offline, msg);
      }
      attempt.finish(
          offline ? AttemptJournal.AttemptResult.CANCELLED : AttemptJournal.AttemptResult.FAILED,
          offline ? "OFFLINE" : "1",
          msg,
          false);
      throw ex;
    }
  }

  static int executeCheckUpdateWith(
      GitHubReleaseUpdater updater, Path stateDir, LongSupplier clockMs) throws IOException {
    verifyPendingCliRelaunchIfPresent(
        stateDir,
        updater.currentVersion(),
        ReleaseVersionHelper.resolveRunningJarPath().orElse(null),
        clockMs);
    LaptopUpdateStateStore store = new LaptopUpdateStateStore(stateDir, clockMs);
    AttemptJournal journal = new AttemptJournal(stateDir, clockMs, null, updater.currentVersion());
    AttemptJournal.AttemptHandle attempt =
        journal.startAttempt(
            AttemptJournal.AttemptKind.APP_UPDATE,
            "laptop",
            updater.repoSlug(),
            "",
            "CLI --check-update");
    try {
      java.util.Optional<GitHubReleaseUpdater.ReleaseInfo> latestOpt = updater.fetchLatestRelease();
      String message;
      if (latestOpt.isEmpty() || latestOpt.get().draft() || latestOpt.get().prerelease()) {
        String tag = latestOpt.map(GitHubReleaseUpdater.ReleaseInfo::tagName).orElse("");
        String lver = latestOpt.map(GitHubReleaseUpdater.ReleaseInfo::version).orElse("");
        store.recordOnlineCheck(
            updater.currentVersion(),
            "",
            updater.repoSlug(),
            LaptopUpdateStateStore.CheckStatus.NO_RELEASE_PUBLISHED,
            lver,
            tag);
        message = "No stable GitHub Release published yet — cannot confirm current.";
      } else {
        GitHubReleaseUpdater.ReleaseInfo latest = latestOpt.get();
        attempt.setTargetVersion(latest.version());
        boolean newer =
            ReleaseVersionHelper.isNewerVersion(updater.currentVersion(), latest.version());
        store.recordOnlineCheck(
            updater.currentVersion(),
            "",
            updater.repoSlug(),
            newer
                ? LaptopUpdateStateStore.CheckStatus.UPDATE_AVAILABLE
                : LaptopUpdateStateStore.CheckStatus.UP_TO_DATE,
            latest.version(),
            latest.tagName());
        message =
            newer
                ? "Update available: "
                    + updater.currentVersion()
                    + " -> "
                    + latest.version()
                    + " ("
                    + latest.tagName()
                    + ")"
                : "FluxTray "
                    + updater.currentVersion()
                    + " is up to date (latest: "
                    + latest.version()
                    + ").";
      }
      attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", message, false);
      System.out.println(message);
      return 0;
    } catch (Exception ex) {
      boolean offline = GitHubReleaseUpdater.isOfflineFailure(ex);
      String msg =
          LaptopUpdateStateStore.sanitize(
              ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
      store.recordCheckFailure(updater.currentVersion(), "", updater.repoSlug(), offline, msg);
      attempt.finish(
          offline ? AttemptJournal.AttemptResult.CANCELLED : AttemptJournal.AttemptResult.FAILED,
          offline ? "OFFLINE" : "1",
          msg,
          false);
      System.err.println(
          (offline
                  ? "Offline or unreachable — cannot confirm current: "
                  : "Check failed — cannot confirm current: ")
              + msg);
      throw ex;
    }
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

  static Path resolveSyncPendingLogsDir(ParsedCommand cmd) {
    String logsOpt = cmd.optionOrNull("--logs-dir");
    if (logsOpt != null && !logsOpt.isBlank()) {
      return Path.of(logsOpt.trim());
    }
    if (cmd.verbArg() != null && !cmd.verbArg().isBlank()) {
      return Path.of(cmd.verbArg().trim()).resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME);
    }
    String hubOpt = cmd.optionOrNull("--hub");
    if (hubOpt != null && !hubOpt.isBlank()) {
      return Path.of(hubOpt.trim()).resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME);
    }
    String logsProp = System.getProperty("flux.logs.dir");
    if (logsProp != null && !logsProp.isBlank()) {
      return Path.of(logsProp.trim());
    }
    Path defaultHub = Path.of(resolveDefaultHubDirString());
    return defaultHub.resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME);
  }

  static String resolveDefaultHubDirString() {
    String prop = System.getProperty("flux.hub.dir");
    if (prop != null && !prop.isBlank()) {
      return prop.trim();
    }
    String env = System.getenv("FLUX_HUB_DIR");
    if (env != null && !env.isBlank()) {
      return env.trim();
    }
    return RunPullPipeline.DEFAULT_HUB_DIR_NAME;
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
    String stateEnv = System.getenv("FLUX_STATE_DIR");
    if (stateEnv != null && !stateEnv.isBlank()) {
      return Path.of(stateEnv.trim());
    }
    return Path.of(System.getProperty("user.home"), ".fluxtray");
  }

  static RobotFileOps buildRobotFileOps(
      ParsedCommand cmd, RobotSafetyLockout lockout, LongSupplier clockMs) {
    String host = cmd.optionOrNull("--host");
    boolean isSystemCore = cmd.hasFlag("--systemcore");
    boolean allowMissingHeartbeat = cmd.hasFlag("--allow-missing-heartbeat");
    String trimmedHost = host != null ? host.trim() : "";
    List<String> hosts =
        (!trimmedHost.isEmpty() && !"auto".equalsIgnoreCase(trimmedHost))
            ? List.of(trimmedHost)
            : (isSystemCore
                ? SshRobotTransport.SYSTEMCORE_CANDIDATE_HOSTS
                : SshRobotTransport.ROBORIO_CANDIDATE_HOSTS);
    SshRobotTransport transport = new SshRobotTransport(hosts, isSystemCore);
    return new RobotFileOps(transport, lockout, clockMs, allowMissingHeartbeat);
  }

  static String resolveLaptopId(ParsedCommand cmd) {
    return resolveLaptopId(cmd, null);
  }

  static String resolveLaptopId(ParsedCommand cmd, Path installDirHint) {
    if (cmd != null) {
      String cliLaptop = cmd.optionOrNull("--laptop-id");
      if (cliLaptop != null && !cliLaptop.isBlank()) {
        return cliLaptop.trim();
      }
    }
    String prop = System.getProperty("flux.laptop.id");
    if (prop != null && !prop.isBlank()) {
      return prop.trim();
    }
    String fromHint = readLaptopIdFile(installDirHint);
    if (!fromHint.isEmpty()) {
      return fromHint;
    }
    String envInstall = System.getenv("FLUX_INSTALL_DIR");
    if (envInstall != null && !envInstall.isBlank()) {
      String fromEnvInstall = readLaptopIdFile(Path.of(envInstall.trim()));
      if (!fromEnvInstall.isEmpty()) {
        return fromEnvInstall;
      }
    }
    try {
      var src = FluxTrayMain.class.getProtectionDomain().getCodeSource();
      if (src != null && src.getLocation() != null) {
        Path loc = Path.of(src.getLocation().toURI());
        Path jarDir = Files.isRegularFile(loc) ? loc.getParent() : null;
        String fromJar = readLaptopIdFile(jarDir);
        if (!fromJar.isEmpty()) {
          return fromJar;
        }
      }
    } catch (Exception ignored) {
    }
    String env = System.getenv("FLUX_LAPTOP_ID");
    if (env != null && !env.isBlank()) {
      return env.trim();
    }
    try {
      String h = java.net.InetAddress.getLocalHost().getHostName();
      if (h != null && !h.isBlank()) {
        return h;
      }
    } catch (Exception ignored) {
    }
    return "ds-laptop";
  }

  private static String readLaptopIdFile(Path dir) {
    if (dir == null) {
      return "";
    }
    Path file = dir.resolve("laptop-id.txt");
    if (!Files.isRegularFile(file)) {
      return "";
    }
    try {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        if (line != null && !line.isBlank()) {
          String trimmed = line.trim().toLowerCase(Locale.ROOT);
          if (!"unassigned".equals(trimmed) && trimmed.matches("[a-z0-9][a-z0-9-]{0,30}[a-z0-9]")) {
            return trimmed;
          }
        }
      }
    } catch (IOException ignored) {
    }
    return "";
  }

  static String resolveLaptopId() {
    return resolveLaptopId(null, null);
  }

  private static FluxFig.Mode parseModeOrThrow(String raw) {
    try {
      return FluxFig.Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new CliUsageException("Invalid --mode '" + raw + "' (expected PRODUCTION or TUNING)");
    }
  }

  private record CliMutationResult(String message, PostRestartVerifier.Expectation expectation) {}

  @FunctionalInterface
  private interface CliMutationAction {
    CliMutationResult run() throws Exception;
  }

  private static int runCliMutation(
      ParsedCommand cmd,
      LongSupplier clockMs,
      AttemptJournal.AttemptKind kind,
      RobotFileOps robot,
      String targetVersion,
      CliMutationAction action)
      throws Exception {
    AttemptJournal.AttemptHandle attempt =
        startCliAttempt(cmd, clockMs, kind, "", robot, targetVersion);
    try {
      RobotHeartbeatGuard.HeartbeatSample preSample = null;
      long preClockMs = robot.clockMs().getAsLong();
      try {
        preSample = robot.readRobotStateHeartbeatSample();
      } catch (IOException ignored) {
      }
      CliMutationResult res = action.run();
      PostRestartVerifier.VerificationResult v =
          PostRestartVerifier.verify(
              robot,
              res.expectation(),
              PostRestartVerifier.DEFAULT_TIMEOUT_MS,
              PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS,
              preSample,
              preClockMs);
      attempt.setObservedRobot(v.observedRobot());
      attempt.setObservedVersion(v.observedVersion());
      if (!v.isVerified()) {
        System.err.println("WARNING: " + v.summary());
        attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "3", v.summary());
        return 3;
      }
      attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", res.message());
      System.out.println(res.message());
      return 0;
    } catch (PackageDeployer.BackupFailedException bfe) {
      attempt.finish(AttemptJournal.AttemptResult.HELD, "1", bfe.getMessage());
      throw bfe;
    } catch (Exception ex) {
      attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", ex.getMessage());
      throw ex;
    }
  }

  private static AttemptJournal.AttemptHandle startCliAttempt(
      ParsedCommand cmd,
      LongSupplier clockMs,
      AttemptJournal.AttemptKind kind,
      String intendedRobot,
      RobotFileOps robot,
      String targetVersion) {
    return startCliAttempt(cmd, clockMs, kind, intendedRobot, robot, targetVersion, "");
  }

  private static AttemptJournal.AttemptHandle startCliAttempt(
      ParsedCommand cmd,
      LongSupplier clockMs,
      AttemptJournal.AttemptKind kind,
      String intendedRobot,
      RobotFileOps robot,
      String targetVersion,
      String parentAttemptId) {
    AttemptJournal journal =
        new AttemptJournal(
            resolveStateDir(cmd), clockMs, null, ReleaseVersionHelper.detectCurrentVersion());
    return journal.startAttempt(
        kind,
        intendedRobot,
        robot.controllerPlatform(),
        targetVersion,
        "CLI " + cmd.verb().flag(),
        parentAttemptId);
  }

  private static int executeInstallSshKey(ParsedCommand cmd, LongSupplier clockMs)
      throws IOException {
    String sshKeyOpt = cmd.optionOrNull("--ssh-key");
    Path sshKey = (sshKeyOpt != null && !sshKeyOpt.isBlank()) ? Path.of(sshKeyOpt.trim()) : null;
    String requestedAttemptId = cmd.optionOrNull("--attempt-id");
    if (requestedAttemptId != null
        && !requestedAttemptId.isBlank()
        && !AttemptJournal.isSafeAttemptId(requestedAttemptId)) {
      System.err.println("ERROR: Invalid --attempt-id: '" + requestedAttemptId + "'");
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    String cleanParent = requestedAttemptId != null ? requestedAttemptId.trim() : "";
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    Path stateDir = resolveStateDir(cmd);
    AttemptJournal.AttemptHandle attempt =
        startCliAttempt(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.INITIALIZE,
            cmd.optionOrDefault("--robot", ""),
            robot,
            "",
            cleanParent);
    if (!attempt.saveStatus().saved()) {
      System.err.println(
          "ERROR: Robot check blocked — Local attempt record is not writable ("
              + attempt.saveStatus().warning()
              + "). No SSH key changes were made.");
      return 1;
    }
    AttemptJournal linkJournal =
        !cleanParent.isEmpty()
            ? new AttemptJournal(
                stateDir, clockMs, null, ReleaseVersionHelper.detectCurrentVersion())
            : null;
    try {
      boolean usedInteractive =
          new RobotBootstrapper()
              .installSshAccessPrerequisite(
                  robot,
                  sshKey,
                  line -> {
                    attempt.recordOutput(line);
                    System.out.println(line);
                    System.out.flush();
                  });
      String msg =
          usedInteractive
              ? "Mentor SSH key installed and verified for " + robot.activeHost() + "."
              : "Passwordless SSH already verified for " + robot.activeHost() + ".";
      String next = "Re-run Check Target (and then Initialize Robot) before making setup writes.";
      attempt.setNextAction(next);
      attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(
            cleanParent, "ssh-prerequisite", "SSH_ACCESS_VERIFIED", next, msg);
      }
      return 0;
    } catch (Exception ex) {
      String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      String next = "Verify controller connection/password and retry --install-ssh-key.";
      attempt.setNextAction(next);
      attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", msg);
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(
            cleanParent, "ssh-prerequisite", "SSH_ACCESS_FAILED", next, msg);
      }
      throw ex;
    }
  }

  private static int executeHardwareClearance(ParsedCommand cmd, LongSupplier clockMs)
      throws IOException {
    boolean setCleared = cmd.hasFlag("--cleared");
    boolean setHold = cmd.hasFlag("--hold");
    if (!setCleared && !setHold) {
      System.err.println("ERROR: --hardware-clearance requires either --cleared or --hold.");
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    String robotId = cmd.verbArg();
    String serial = cmd.optionOrDefault("--serial", "");
    String mentor = cmd.optionOrDefault("--mentor", "");
    String reason = cmd.optionOrDefault("--reason", "");
    Path stateDir = resolveStateDir(cmd);
    RobotSetupStateStore store = new RobotSetupStateStore(stateDir, clockMs);
    try {
      RobotSetupStateStore.HardwareClearance rec =
          store.recordMentorHardwareClearance(robotId, serial, setCleared, reason, mentor);
      System.out.println(
          "Hardware clearance recorded for "
              + rec.robotId()
              + " (serial="
              + (rec.hardwareSerial().isEmpty() ? "NONE" : rec.hardwareSerial())
              + "): "
              + rec.status()
              + " by "
              + rec.mentorName()
              + " — "
              + rec.reason());
      return 0;
    } catch (IllegalArgumentException ex) {
      System.err.println("ERROR: " + ex.getMessage());
      return FluxTrayCli.USAGE_EXIT_CODE;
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
    boolean identityOnly = cmd.hasFlag("--identity-only");
    boolean allowSerialReplacement = cmd.hasFlag("--allow-serial-replacement");
    boolean mentorApproved = cmd.hasFlag("--mentor-approved");
    boolean mentorCommissioning = cmd.hasFlag("--mentor-commissioning");
    String expectedSerial = cmd.optionOrNull("--expected-serial");
    String requestedAttemptId = cmd.optionOrNull("--attempt-id");
    if (requestedAttemptId != null
        && !requestedAttemptId.isBlank()
        && !AttemptJournal.isSafeAttemptId(requestedAttemptId)) {
      System.err.println("ERROR: Invalid --attempt-id: '" + requestedAttemptId + "'");
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    if (identityOnly && stablePkg != null) {
      System.err.println("ERROR: Cannot combine --identity-only with --package.");
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    if (!identityOnly && stablePkg == null) {
      System.err.println(
          "ERROR: --bootstrap-roborio requires --package <clean STABLE.fluxpkg.zip> (or pass"
              + " --identity-only for identity/SSH setup without STABLE seeding).");
      return FluxTrayCli.USAGE_EXIT_CODE;
    }
    RobotSetupStateStore.SetupMode setupMode =
        identityOnly
            ? RobotSetupStateStore.SetupMode.IDENTITY_ONLY
            : RobotSetupStateStore.SetupMode.FULL_STABLE;

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(cmd), clockMs);
    RobotBootstrapper bootstrapper = new RobotBootstrapper();
    Path stateDir = resolveStateDir(cmd);
    RobotSetupStateStore clearanceStore = new RobotSetupStateStore(stateDir, clockMs);
    RobotSetupStateStore.SetupGuardPolicy guardPolicy =
        RobotSetupStateStore.SetupGuardPolicy.strict(
            clearanceStore, mentorApproved, mentorCommissioning, allowSerialReplacement);
    String hubOpt = cmd.optionOrNull("--hub");
    String logsOpt = cmd.optionOrNull("--logs-dir");
    String configuredHub =
        (hubOpt != null && !hubOpt.isBlank())
            ? hubOpt.trim()
            : (!resolveDefaultHubDirString().equals(RunPullPipeline.DEFAULT_HUB_DIR_NAME)
                ? resolveDefaultHubDirString()
                : "");
    Path hubDir;
    Path logsDir;
    if (configuredHub.isEmpty() && (logsOpt == null || logsOpt.isBlank())) {
      Path cwd = Path.of("").toAbsolutePath().normalize();
      String tmpProp = System.getProperty("java.io.tmpdir", "");
      boolean cwdInTemp =
          !tmpProp.isBlank()
              && LocalFileSupport.isInsideDirectory(cwd, Path.of(tmpProp).toAbsolutePath());
      if (cwdInTemp) {
        // Avoid writing pre-init backups under %TEMP%\fluxtray-init-*; route to durable outbox.
        hubDir = stateDir;
        logsDir = null;
      } else {
        hubDir = Path.of(RunPullPipeline.DEFAULT_HUB_DIR_NAME);
        logsDir = hubDir.resolve("logs");
      }
    } else {
      hubDir =
          Path.of(!configuredHub.isEmpty() ? configuredHub : RunPullPipeline.DEFAULT_HUB_DIR_NAME);
      logsDir =
          Path.of(
              logsOpt != null && !logsOpt.isBlank()
                  ? logsOpt.trim()
                  : hubDir.resolve("logs").toString());
    }
    Path dsLogDir = Path.of(cmd.optionOrDefault("--ds-logs", DEFAULT_DS_LOGS_DIR));
    AttemptJournal.AttemptHandle attempt =
        startCliAttempt(
            cmd,
            clockMs,
            AttemptJournal.AttemptKind.INITIALIZE,
            robotId,
            robot,
            stablePkg != null ? stablePkg.getFileName().toString() : "",
            requestedAttemptId != null ? requestedAttemptId.trim() : "");
    return executeBootstrapWith(
        robotId,
        stablePkg,
        sshKey,
        skipSshKey,
        force,
        setupMode,
        allowSerialReplacement,
        expectedSerial,
        requestedAttemptId,
        robot,
        deployer,
        bootstrapper,
        stateDir,
        hubDir,
        logsDir,
        dsLogDir,
        attempt,
        clockMs,
        guardPolicy);
  }

  static int executeBootstrapWith(
      String robotId,
      Path stablePkg,
      Path sshKey,
      boolean skipSshKey,
      boolean force,
      RobotFileOps robot,
      PackageDeployer deployer,
      RobotBootstrapper bootstrapper,
      Path stateDir,
      AttemptJournal.AttemptHandle attempt,
      LongSupplier clockMs)
      throws IOException {
    RobotSetupStateStore.SetupMode mode =
        stablePkg != null
            ? RobotSetupStateStore.SetupMode.FULL_STABLE
            : RobotSetupStateStore.SetupMode.IDENTITY_ONLY;
    return executeBootstrapWith(
        robotId,
        stablePkg,
        sshKey,
        skipSshKey,
        force,
        mode,
        false,
        robot,
        deployer,
        bootstrapper,
        stateDir,
        null,
        null,
        null,
        attempt,
        clockMs);
  }

  static int executeBootstrapWith(
      String robotId,
      Path stablePkg,
      Path sshKey,
      boolean skipSshKey,
      boolean force,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      RobotFileOps robot,
      PackageDeployer deployer,
      RobotBootstrapper bootstrapper,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      AttemptJournal.AttemptHandle attempt,
      LongSupplier clockMs)
      throws IOException {
    return executeBootstrapWith(
        robotId,
        stablePkg,
        sshKey,
        skipSshKey,
        force,
        setupMode,
        allowSerialReplacement,
        null,
        attempt != null ? attempt.parentAttemptId() : null,
        robot,
        deployer,
        bootstrapper,
        stateDir,
        hubDir,
        logsDir,
        dsLogDir,
        attempt,
        clockMs);
  }

  static int executeBootstrapWith(
      String robotId,
      Path stablePkg,
      Path sshKey,
      boolean skipSshKey,
      boolean force,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedSerial,
      String parentAttemptId,
      RobotFileOps robot,
      PackageDeployer deployer,
      RobotBootstrapper bootstrapper,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      AttemptJournal.AttemptHandle attempt,
      LongSupplier clockMs)
      throws IOException {
    RobotSetupStateStore clearanceStore =
        stateDir != null ? new RobotSetupStateStore(stateDir, clockMs) : null;
    return executeBootstrapWith(
        robotId,
        stablePkg,
        sshKey,
        skipSshKey,
        force,
        setupMode,
        allowSerialReplacement,
        expectedSerial,
        parentAttemptId,
        robot,
        deployer,
        bootstrapper,
        stateDir,
        hubDir,
        logsDir,
        dsLogDir,
        attempt,
        clockMs,
        RobotSetupStateStore.SetupGuardPolicy.strictUnapproved(clearanceStore));
  }

  static int executeBootstrapWith(
      String robotId,
      Path stablePkg,
      Path sshKey,
      boolean skipSshKey,
      boolean force,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedSerial,
      String parentAttemptId,
      RobotFileOps robot,
      PackageDeployer deployer,
      RobotBootstrapper bootstrapper,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      AttemptJournal.AttemptHandle attempt,
      LongSupplier clockMs,
      RobotSetupStateStore.SetupGuardPolicy guardPolicy)
      throws IOException {
    if (attempt != null && !attempt.saveStatus().saved()) {
      String msg =
          "Robot check blocked — Local attempt record is not writable ("
              + attempt.saveStatus().warning()
              + "). No controller changes were made.";
      System.err.println("ERROR: " + msg);
      return 1;
    }
    String cleanParent =
        AttemptJournal.isSafeAttemptId(parentAttemptId)
            ? parentAttemptId.trim()
            : (attempt != null ? attempt.parentAttemptId() : "");
    String effectiveAttemptId =
        !cleanParent.isEmpty() ? cleanParent : (attempt != null ? attempt.attemptId() : "");
    AttemptJournal linkJournal =
        !cleanParent.isEmpty()
            ? new AttemptJournal(
                stateDir, clockMs, null, ReleaseVersionHelper.detectCurrentVersion())
            : null;
    RobotSetupStateStore setupStore = new RobotSetupStateStore(stateDir, clockMs);
    RobotSetupStateStore.SetupMode mode =
        setupMode != null ? setupMode : RobotSetupStateStore.SetupMode.FULL_STABLE;
    RobotSetupStateStore.SetupSession[] setupSession = {
      setupStore.startOrResume(
          robotId,
          robot.activeHost(),
          robot.controllerPlatform(),
          stablePkg != null ? stablePkg.toAbsolutePath().toString() : "",
          RobotSetupStateStore.SessionStatus.IN_PROGRESS,
          "Running --bootstrap-roborio in console.",
          false,
          false,
          effectiveAttemptId)
    };
    if (!setupStore.lastSaveSucceeded()) {
      String msg =
          "Robot check blocked — Could not write setup session record under "
              + stateDir
              + ". Free disk space or fix permissions and retry.";
      System.err.println("ERROR: " + msg);
      if (attempt != null) {
        attempt.setNextAction("Free disk space or fix write permissions on " + stateDir + ".");
        attempt.finish(AttemptJournal.AttemptResult.HELD, "RECORD_UNWRITABLE", msg);
      }
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(
            cleanParent,
            "initialize-blocked",
            "HELD",
            "Free disk space or fix write permissions on " + stateDir + ".",
            msg);
      }
      return 1;
    }
    Path effectiveHub = hubDir != null ? hubDir : stateDir;
    boolean preferOutboxOnly = (logsDir == null);
    RobotBootstrapper.BootstrapResult res;
    boolean verifiedReadbackOk = false;
    try {
      RobotBootstrapper.PreWriteAction backupPendingLogs =
          recoveryOps -> {
            if (attempt != null) {
              attempt.recordPhase("backup-logs", "Checking pending robot logs before changes");
            }
            System.out.println("Checking pending robot logs before initialization...");
            System.out.flush();
            long nowMs = clockMs.getAsLong();
            RunReceiptStore receiptStore = new RunReceiptStore(stateDir, clockMs);
            try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(fmt -> null, clockMs)) {
              RunPullPipeline pipe =
                  new RunPullPipeline(
                      effectiveHub,
                      stateDir,
                      new RobotSafetyLockout(),
                      mic,
                      clockMs,
                      ZoneId.systemDefault(),
                      null);
              pipe.setReceiptStore(receiptStore);
              RunPullPipeline.PreMutationBackupResult backupRes =
                  pipe.pullPreMutationLogs(
                      new PullOptions(
                          "preinit_" + nowMs,
                          null,
                          "",
                          "",
                          dsLogDir != null ? dsLogDir : Path.of(DEFAULT_DS_LOGS_DIR),
                          logsDir,
                          null,
                          null,
                          nowMs,
                          false,
                          true,
                          true),
                      recoveryOps,
                      "PRE_MUTATION_PULL",
                      effectiveAttemptId,
                      effectiveHub.resolve("code"),
                      preferOutboxOnly);
              System.out.println("    Log backup        : " + backupRes.message());
              System.out.flush();
              if (attempt != null) {
                attempt.recordPhase("backup-logs", backupRes.message());
              }
            } catch (IllegalStateException lockoutEx) {
              String m = lockoutEx.getMessage() != null ? lockoutEx.getMessage() : "";
              if (m.toUpperCase(Locale.ROOT).contains("LOCKOUT")) {
                throw lockoutEx;
              }
              throw new PackageDeployer.BackupFailedException("Backup blocked — " + m, lockoutEx);
            } catch (IOException ioEx) {
              throw new PackageDeployer.BackupFailedException(
                  "Backup blocked — "
                      + (ioEx.getMessage() != null ? ioEx.getMessage() : ioEx.toString()),
                  ioEx);
            }
          };
      res =
          bootstrapper.bootstrap(
              robotId,
              robot,
              deployer,
              sshKey,
              skipSshKey,
              stablePkg,
              force,
              mode,
              allowSerialReplacement,
              expectedSerial,
              backupPendingLogs,
              line -> {
                if (attempt != null) {
                  attempt.recordOutput(line);
                }
                System.out.println(line);
                System.out.flush();
              },
              (reached, detail) ->
                  setupSession[0] =
                      setupStore.advanceVerifiedStep(
                          setupSession[0],
                          reached,
                          RobotSetupStateStore.SessionStatus.IN_PROGRESS,
                          detail,
                          robotId,
                          "",
                          ""),
              guardPolicy != null
                  ? guardPolicy
                  : RobotSetupStateStore.SetupGuardPolicy.strictUnapproved(setupStore));
      if (attempt != null) {
        attempt.setObservedRobot(res.robotId());
      }
      String seededVer = "";
      if (res.stablePromoted() && res.seededStableStamp() != null) {
        seededVer =
            res.seededStableStamp().packageName() + " git=" + res.seededStableStamp().gitSha();
        if (attempt != null) {
          attempt.setObservedVersion(seededVer);
        }
      }
      String checkedIso = Instant.ofEpochMilli(clockMs.getAsLong()).toString();
      boolean fullVerified =
          res.heartbeatConfirmed()
              && (mode == RobotSetupStateStore.SetupMode.IDENTITY_ONLY || res.stablePromoted());
      String effectiveCfg = "";
      PackageDeployer.RecoveryCopyStatus recoveryCopy = null;
      String readbackFailure = "";
      if (fullVerified && mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
        effectiveCfg = RobotSetupStateStore.readEffectiveConfigSummary(robot);
        recoveryCopy = PackageDeployer.inspectRecoveryCopy(robot);
        boolean cfgKnown = RobotSetupStateStore.isEffectiveConfigKnown(effectiveCfg);
        boolean recOk = recoveryCopy != null && recoveryCopy.isReadable();
        if (!cfgKnown || !recOk || res.seededStableStamp() == null) {
          fullVerified = false;
          readbackFailure =
              !cfgKnown
                  ? "effective settings unreadable after install (" + effectiveCfg + ")"
                  : (!recOk
                      ? "recovery copy is "
                          + (recoveryCopy == null
                              ? "UNKNOWN"
                              : recoveryCopy.state() + " (" + recoveryCopy.summary() + ")")
                      : "deploy stamp missing after install");
        }
      }
      if (fullVerified && mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
        verifiedReadbackOk = true;
        String laptopId = deployer != null ? deployer.laptopId() : resolveLaptopId();
        String baselineWarn =
            trySaveVerifiedBaseline(
                setupStore,
                laptopId,
                res.robotId(),
                res.hardwareSerial(),
                robot,
                stablePkg,
                res.seededStableStamp(),
                effectiveCfg,
                clockMs.getAsLong());
        String serialPart = res.hardwareSerial().isBlank() ? "UNKNOWN" : res.hardwareSerial();
        String nextAction =
            RobotSetupStateStore.RUN_GET_READY_NOTICE + " " + RobotSetupStateStore.ENABLE_NOTICE;
        String msg =
            "Robot setup verified for "
                + res.robotId()
                + " (serial="
                + serialPart
                + ", build="
                + seededVer
                + ", settings="
                + effectiveCfg
                + ", recovery="
                + recoveryCopy.state()
                + ": "
                + recoveryCopy.summary()
                + (res.installedOrRestarted()
                    ? ""
                    : "; already up to date — no reinstall or restart")
                + (baselineWarn.isEmpty() ? "" : "; baseline note: " + baselineWarn)
                + ") [checked "
                + checkedIso
                + "]. "
                + nextAction;
        setupSession[0] =
            setupStore.advanceVerifiedStep(
                setupSession[0],
                RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
                RobotSetupStateStore.SessionStatus.COMPLETE,
                msg,
                res.robotId(),
                res.hardwareSerial(),
                seededVer);
        if (attempt != null) {
          attempt.setNextAction(nextAction);
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
        }
        if (linkJournal != null) {
          linkJournal.recordLinkedOutcome(
              cleanParent, "initialize-complete", "ROBOT_SETUP_VERIFIED", nextAction, msg);
        }
      } else if (fullVerified) {
        verifiedReadbackOk = true;
        String msg =
            "Identity only for "
                + res.robotId()
                + " (no STABLE package seeded) [checked "
                + checkedIso
                + "].";
        String next = "Run full Initialize Robot with a clean STABLE package to complete setup.";
        setupSession[0] =
            setupStore.advanceVerifiedStep(
                setupSession[0],
                RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
                RobotSetupStateStore.SessionStatus.IDENTITY_ONLY_COMPLETE,
                msg,
                res.robotId(),
                res.hardwareSerial(),
                "");
        if (attempt != null) {
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
        }
        if (linkJournal != null) {
          linkJournal.recordLinkedOutcome(
              cleanParent, "initialize-identity-only", "IDENTITY_ONLY", next, msg);
        }
      } else if (res.installedOrRestarted()) {
        String detail =
            !readbackFailure.isBlank()
                ? readbackFailure
                : ((res.verificationDetail() != null && !res.verificationDetail().isBlank())
                    ? res.verificationDetail()
                    : "heartbeat and recovery copy are still unverified");
        String unv =
            PostRestartVerifier.UNVERIFIED_PREFIX
                + ": did not verify "
                + res.robotId()
                + " ("
                + detail
                + ") [checked "
                + checkedIso
                + "].";
        String next = "Keep robot Disabled, check robot connection/status, and retry.";
        setupSession[0] =
            setupStore.advanceVerifiedStep(
                setupSession[0],
                setupSession[0].lastVerifiedStep(),
                RobotSetupStateStore.SessionStatus.COMPLETE_UNVERIFIED,
                unv,
                res.robotId(),
                res.hardwareSerial(),
                seededVer);
        if (attempt != null) {
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "3", unv);
        }
        if (linkJournal != null) {
          linkJournal.recordLinkedOutcome(
              cleanParent, "initialize-unverified", "INSTALLED_NOT_VERIFIED", next, unv);
        }
      } else {
        String detail =
            !readbackFailure.isBlank()
                ? readbackFailure
                : ((res.verificationDetail() != null && !res.verificationDetail().isBlank())
                    ? res.verificationDetail()
                    : "verification did not pass");
        String blocked = "Robot check blocked — " + detail + " [checked " + checkedIso + "].";
        setupSession[0] =
            setupStore.advanceVerifiedStep(
                setupSession[0],
                setupSession[0].lastVerifiedStep(),
                RobotSetupStateStore.SessionStatus.FAILED,
                blocked,
                res.robotId(),
                res.hardwareSerial(),
                seededVer);
        if (attempt != null) {
          attempt.setNextAction("Fix the reported issue and re-run Initialize Robot.");
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", blocked);
        }
        if (linkJournal != null) {
          linkJournal.recordLinkedOutcome(
              cleanParent,
              "initialize-blocked",
              "ROBOT_CHECK_BLOCKED",
              "Fix the reported issue and re-run Initialize Robot.",
              blocked);
        }
      }
    } catch (RobotBootstrapper.SshAccessRequiredException sshEx) {
      String msg =
          "Robot check blocked — "
              + (sshEx.getMessage() != null ? sshEx.getMessage() : "SSH access required");
      String next =
          "Run the separate mentor --install-ssh-key prerequisite, then re-run Check Target and"
              + " Initialize Robot.";
      System.err.println("ERROR: " + msg);
      System.err.println("Next Action: " + next);
      setupStore.advanceVerifiedStep(
          setupSession[0],
          setupSession[0].lastVerifiedStep(),
          RobotSetupStateStore.SessionStatus.PAUSED_CANCELLED,
          msg,
          "",
          "",
          "");
      if (attempt != null) {
        attempt.setNextAction(next);
        attempt.finish(AttemptJournal.AttemptResult.HELD, "NEEDS_SSH_ACCESS", msg);
      }
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(
            cleanParent, "initialize-needs-ssh", "NEEDS_SSH_ACCESS", next, msg);
      }
      return 1;
    } catch (PackageDeployer.BackupFailedException bfe) {
      String msg =
          bfe.getMessage() != null && bfe.getMessage().startsWith("Backup blocked")
              ? bfe.getMessage()
              : "Backup blocked — " + bfe.getMessage();
      String next =
          "Connect a writable destination (or check robot logs) and retry; no robot changes were"
              + " made.";
      System.err.println("ERROR: " + msg);
      System.err.println("Next Action: " + next);
      setupStore.advanceVerifiedStep(
          setupSession[0],
          setupSession[0].lastVerifiedStep(),
          RobotSetupStateStore.SessionStatus.FAILED,
          msg,
          "",
          "",
          "");
      if (attempt != null) {
        attempt.setNextAction(next);
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
      }
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(cleanParent, "backup-blocked", "BACKUP_BLOCKED", next, msg);
      }
      return 1;
    } catch (Exception ex) {
      String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      setupStore.advanceVerifiedStep(
          setupSession[0],
          setupSession[0].lastVerifiedStep(),
          RobotSetupStateStore.SessionStatus.FAILED,
          msg,
          "",
          "",
          "");
      if (attempt != null) {
        attempt.setNextAction("Review the error and re-run Initialize Robot.");
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "1", msg);
      }
      if (linkJournal != null) {
        linkJournal.recordLinkedOutcome(
            cleanParent,
            "initialize-failed",
            "FAILED",
            "Review the error and re-run Initialize Robot.",
            msg);
      }
      throw ex;
    }

    boolean ok = verifiedReadbackOk;
    if (ok && mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
      System.out.println(
          "Setup Verdict     : Robot setup verified ("
              + res.robotId()
              + " @ "
              + res.host()
              + (res.installedOrRestarted() ? ")" : "; no reinstall or restart)"));
      System.out.println("Next Action       : " + RobotSetupStateStore.RUN_GET_READY_NOTICE);
      System.out.println("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE);
    } else if (ok) {
      System.out.println(
          "Setup Verdict     : Identity only (" + res.robotId() + " @ " + res.host() + ")");
    } else if (res.installedOrRestarted()) {
      System.out.println(
          "Setup Verdict     : "
              + PostRestartVerifier.UNVERIFIED_PREFIX
              + " ("
              + res.robotId()
              + " @ "
              + res.host()
              + ")");
    } else {
      System.out.println(
          "Setup Verdict     : Robot check blocked — "
              + (res.verificationDetail().isBlank()
                  ? "verification did not pass"
                  : res.verificationDetail()));
    }
    if (!effectiveAttemptId.isEmpty()) {
      System.out.println("Attempt ID        : " + effectiveAttemptId);
    }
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
    if (res.stablePromoted() && res.seededStableStamp() != null) {
      System.out.println(
          "Seeded STABLE     : "
              + res.seededStableStamp().packageName()
              + " ["
              + res.seededStableStamp().channel()
              + "] git="
              + res.seededStableStamp().gitSha()
              + " config="
              + res.seededStableStamp().configSha());
      System.out.println(
          "Effective Config  : " + RobotSetupStateStore.readEffectiveConfigSummary(robot));
      PackageDeployer.RecoveryCopyStatus recStatus = PackageDeployer.inspectRecoveryCopy(robot);
      System.out.println(
          "Recovery Copy     : " + recStatus.state() + " (" + recStatus.summary() + ")");
      String cfgWarn = deployer.getLastDeployConfigWarning();
      if (cfgWarn != null && !cfgWarn.isBlank()) {
        System.out.println("Config Warning    : " + cfgWarn);
      }
    }
    printStatusRecord(res.status());
    return ok ? 0 : (res.installedOrRestarted() ? 3 : 1);
  }

  static final int TIMEOUT_EXIT_CODE = 4;

  /** Options controlling read-only {@link #printRobotStatus(RobotFileOps, StatusCheckOptions)}. */
  record StatusCheckOptions(
      String expectedRobot,
      Path expectedPackageZip,
      boolean quick,
      Path stateDir,
      String laptopId,
      String attemptId,
      long deadlineMs,
      Path resultFile,
      boolean jsonOutput,
      boolean recordBaseline) {}

  /** Structured machine-readable readiness verdict emitted to launchers and the tray. */
  record ReadinessResult(
      String attemptId,
      String laptopStatus,
      String robotStatus,
      String verificationMode,
      String verificationDepth,
      String verificationDepthNote,
      boolean overallPass,
      boolean timedOut,
      String hardwareClearanceStatus,
      String expectedClearanceStatus,
      boolean hardwareClearanceMatches,
      boolean hardwareHold,
      String reason,
      String nextAction,
      String robotId,
      String expectedRobotId,
      String observedRobotId,
      String hardwareSerial,
      String expectedHardwareSerial,
      String host,
      String activeSettings,
      String recoveryStatus,
      String recoverySummary,
      long elapsedMs,
      long robotReadMs,
      String checkedAt) {

    String toJson() {
      StringBuilder sb = new StringBuilder(768);
      sb.append("{\n");
      sb.append("  \"schemaVersion\": 1,\n");
      jsonStr(sb, "attemptId", attemptId, true);
      jsonStr(sb, "laptopStatus", laptopStatus, true);
      jsonStr(sb, "robotStatus", robotStatus, true);
      jsonStr(sb, "verificationMode", verificationMode, true);
      jsonStr(sb, "verificationDepth", verificationDepth, true);
      jsonStr(sb, "verificationDepthNote", verificationDepthNote, true);
      sb.append("  \"overallPass\": ").append(overallPass).append(",\n");
      sb.append("  \"timedOut\": ").append(timedOut).append(",\n");
      jsonStr(sb, "hardwareClearanceStatus", hardwareClearanceStatus, true);
      jsonStr(sb, "expectedClearanceStatus", expectedClearanceStatus, true);
      sb.append("  \"hardwareClearanceMatches\": ").append(hardwareClearanceMatches).append(",\n");
      sb.append("  \"hardwareHold\": ").append(hardwareHold).append(",\n");
      jsonStr(sb, "activeSettings", activeSettings, true);
      jsonStr(sb, "recoveryStatus", recoveryStatus, true);
      jsonStr(sb, "recoverySummary", recoverySummary, true);
      jsonStr(sb, "reason", reason, true);
      jsonStr(sb, "nextAction", nextAction, true);
      jsonStr(sb, "robotId", robotId, true);
      jsonStr(sb, "expectedRobotId", expectedRobotId, true);
      jsonStr(sb, "observedRobotId", observedRobotId, true);
      jsonStr(sb, "hardwareSerial", hardwareSerial, true);
      jsonStr(sb, "expectedHardwareSerial", expectedHardwareSerial, true);
      jsonStr(sb, "host", host, true);
      sb.append("  \"elapsedMs\": ").append(elapsedMs).append(",\n");
      sb.append("  \"robotReadMs\": ").append(robotReadMs).append(",\n");
      jsonStr(sb, "checkedAt", checkedAt, false);
      sb.append("}\n");
      return sb.toString();
    }

    private static void jsonStr(StringBuilder sb, String key, String value, boolean comma) {
      sb.append("  \"")
          .append(key)
          .append("\": \"")
          .append(FluxJson.escape(value == null ? "" : value))
          .append(comma ? "\",\n" : "\"\n");
    }
  }

  private record StatusRunOutcome(int exitCode, String stdout, ReadinessResult result) {}

  static String trySaveVerifiedBaseline(
      RobotSetupStateStore setupStore,
      String laptopId,
      String robotId,
      String hardwareSerial,
      RobotFileOps robot,
      Path stablePkg,
      PackageDeployer.DeployStamp stamp,
      String effectiveCfg,
      long verifiedAtEpochMs) {
    return trySaveVerifiedBaseline(
        setupStore,
        laptopId,
        robotId,
        hardwareSerial,
        robot,
        stablePkg,
        stamp,
        effectiveCfg,
        verifiedAtEpochMs,
        null,
        Long.MAX_VALUE,
        null);
  }

  static String trySaveVerifiedBaseline(
      RobotSetupStateStore setupStore,
      String laptopId,
      String robotId,
      String hardwareSerial,
      RobotFileOps robot,
      Path stablePkg,
      PackageDeployer.DeployStamp stamp,
      String effectiveCfg,
      long verifiedAtEpochMs,
      RemoteStatusProbe.MetadataSnapshot preCapturedMeta,
      long deadlineNs,
      AtomicBoolean discarded) {
    if (setupStore == null
        || stablePkg == null
        || stamp == null
        || !Files.isRegularFile(stablePkg)
        || isDeadlineExpired(deadlineNs, discarded)) {
      return "";
    }
    String cleanLaptop =
        (laptopId != null && !laptopId.isBlank()) ? laptopId.trim() : resolveLaptopId();
    if (cleanLaptop.isBlank() || "unassigned".equalsIgnoreCase(cleanLaptop)) {
      return "baseline skipped (laptop ID unassigned)";
    }
    String normSerial = RobotSetupStateStore.normalizeHardwareSerial(hardwareSerial);
    if (normSerial.isEmpty()) {
      return "baseline skipped (hardware serial unreadable)";
    }
    try {
      String pkgDigest = DriveWatcher.sha256File(stablePkg);
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return "";
      }
      RemoteStatusProbe.MetadataSnapshot meta = preCapturedMeta;
      if (meta == null) {
        meta =
            deadlineNs != Long.MAX_VALUE
                ? RemoteStatusProbe.captureMetadata(
                        robot,
                        remainingBudget(
                            deadlineNs, Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC)))
                    .orElse(null)
                : RemoteStatusProbe.captureMetadata(robot).orElse(null);
      }
      PackageDeployer.DeployStamp prevStamp = meta != null ? meta.prevStableStamp() : null;
      String lastStableSha = meta != null ? meta.lastStableConfigSha() : "";
      boolean prevParamsOk = meta != null && meta.prevStableParamsReadable();
      if (meta == null) {
        String rawPrev =
            robot.readRemoteText("jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME);
        prevStamp = PackageDeployer.DeployStamp.fromJson(rawPrev);
        String rawSha = robot.readRemoteText(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE);
        lastStableSha = rawSha != null ? rawSha.trim() : "";
        String rawParams = robot.readRemoteText("jars/prev_stable_deploy/configs/parameters.csv");
        prevParamsOk = rawParams != null && !rawParams.isBlank();
      }
      String recoveryId =
          PackageDeployer.buildRecoveryIdentity(prevStamp, lastStableSha, prevParamsOk);
      if (recoveryId.isEmpty()) {
        return "baseline skipped (recovery metadata unreadable)";
      }
      String effSummary =
          (effectiveCfg != null && !effectiveCfg.isBlank())
              ? effectiveCfg
              : (meta != null ? RobotSetupStateStore.formatEffectiveConfigSummary(meta) : "");
      RobotSetupStateStore.VerifiedBaseline baseline =
          new RobotSetupStateStore.VerifiedBaseline(
              cleanLaptop,
              robotId,
              normSerial,
              robot.controllerPlatform(),
              pkgDigest,
              stamp.packageName(),
              stamp.gitSha(),
              stamp.configSha(),
              effSummary,
              recoveryId,
              verifiedAtEpochMs);
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return "";
      }
      setupStore.saveVerifiedBaseline(baseline);
      return "";
    } catch (IOException | RuntimeException ex) {
      return "could not save baseline ("
          + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName())
          + ")";
    }
  }

  private static int printRobotStatus(ParsedCommand cmd, LongSupplier clockMs) throws IOException {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    String pkgOpt = cmd.optionOrNull("--package");
    Path expectedPkg = (pkgOpt != null && !pkgOpt.isBlank()) ? Path.of(pkgOpt.trim()) : null;
    Path stateDir = resolveStateDir(cmd);
    String resultOpt = cmd.optionOrNull("--result-file");
    Path resultFile =
        (resultOpt != null && !resultOpt.isBlank()) ? Path.of(resultOpt.trim()) : null;
    long deadlineMs = 0L;
    String deadlineOpt = cmd.optionOrNull("--deadline-ms");
    if (deadlineOpt != null && !deadlineOpt.isBlank()) {
      try {
        deadlineMs = Long.parseLong(deadlineOpt.trim());
        if (deadlineMs <= 0L) {
          throw new NumberFormatException("must be positive");
        }
      } catch (NumberFormatException ex) {
        System.err.println("ERROR: Invalid --deadline-ms: '" + deadlineOpt + "'");
        return FluxTrayCli.USAGE_EXIT_CODE;
      }
    }
    StatusCheckOptions opts =
        new StatusCheckOptions(
            cmd.optionOrNull("--robot"),
            expectedPkg,
            cmd.hasFlag("--quick"),
            stateDir,
            resolveLaptopId(cmd),
            cmd.optionOrDefault("--attempt-id", ""),
            deadlineMs,
            resultFile,
            cmd.hasFlag("--json"),
            cmd.hasFlag("--record-baseline"));
    return printRobotStatusWithOptions(robot, opts);
  }

  static int printRobotStatus(RobotFileOps robot, String expectedRobot) throws IOException {
    return printRobotStatus(robot, expectedRobot, null, false);
  }

  static int printRobotStatus(RobotFileOps robot, String expectedRobot, Path expectedPackageZip)
      throws IOException {
    return printRobotStatus(robot, expectedRobot, expectedPackageZip, false);
  }

  static int printRobotStatus(
      RobotFileOps robot, String expectedRobot, Path expectedPackageZip, boolean quick)
      throws IOException {
    return printRobotStatusWithOptions(
        robot,
        new StatusCheckOptions(
            expectedRobot,
            expectedPackageZip,
            quick,
            null,
            resolveLaptopId(),
            "",
            0L,
            null,
            false,
            false));
  }

  static int printRobotStatusWithOptions(RobotFileOps robot, StatusCheckOptions options)
      throws IOException {
    long startNs = System.nanoTime();
    long deadlineMs = options.deadlineMs();
    long deadlineNs =
        deadlineMs > 0L ? startNs + TimeUnit.MILLISECONDS.toNanos(deadlineMs) : Long.MAX_VALUE;
    AtomicBoolean discarded = new AtomicBoolean(false);
    StatusRunOutcome outcome;
    if (deadlineMs > 0L) {
      ExecutorService exec =
          Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fluxtray-robot-status");
            t.setDaemon(true);
            return t;
          });
      try {
        CompletableFuture<StatusRunOutcome> fut =
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    return executeRobotStatusCheck(robot, options, startNs, deadlineNs, discarded);
                  } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                  }
                },
                exec);
        try {
          outcome = fut.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
          discarded.set(true);
          robot.transport().abortActiveOperations();
          fut.cancel(true);
          outcome = buildTimeoutOutcome(robot, options, startNs);
        } catch (InterruptedException ie) {
          discarded.set(true);
          robot.transport().abortActiveOperations();
          fut.cancel(true);
          Thread.currentThread().interrupt();
          outcome = buildTimeoutOutcome(robot, options, startNs);
        } catch (ExecutionException ee) {
          Throwable cause = ee.getCause();
          if (cause instanceof java.io.UncheckedIOException uio) {
            throw uio.getCause();
          }
          if (cause instanceof IOException io) {
            throw io;
          }
          if (cause instanceof RuntimeException re) {
            throw re;
          }
          throw new IOException("Robot status check failed", cause);
        }
      } finally {
        exec.shutdownNow();
      }
      if (outcome.exitCode() != TIMEOUT_EXIT_CODE && System.nanoTime() > deadlineNs) {
        discarded.set(true);
        outcome = buildTimeoutOutcome(robot, options, startNs);
      }
    } else {
      outcome = executeRobotStatusCheck(robot, options, startNs, deadlineNs, discarded);
    }

    if (options.resultFile() != null) {
      LocalFileSupport.writeStringAtomic(options.resultFile(), outcome.result().toJson(), true);
    }
    if (options.jsonOutput()) {
      System.out.print(outcome.result().toJson());
    } else {
      System.out.print(outcome.stdout());
    }
    return outcome.exitCode();
  }

  private static Duration remainingBudget(long deadlineNs, Duration fallback) {
    if (deadlineNs == Long.MAX_VALUE) {
      return fallback;
    }
    long remNs = deadlineNs - System.nanoTime();
    if (remNs <= 0L) {
      return Duration.ZERO;
    }
    long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs));
    return fallback != null && fallback.toMillis() < remMs ? fallback : Duration.ofMillis(remMs);
  }

  private static boolean isDeadlineExpired(long deadlineNs, AtomicBoolean discarded) {
    return (discarded != null && discarded.get())
        || (deadlineNs != Long.MAX_VALUE && System.nanoTime() >= deadlineNs);
  }

  private static StatusRunOutcome buildTimeoutOutcome(
      RobotFileOps robot, StatusCheckOptions options, long startNs) {
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
    String checkedAt = Instant.ofEpochMilli(robot.clockMs().getAsLong()).toString();
    String expectedRobot =
        (options.expectedRobot() != null
                && !options.expectedRobot().isBlank()
                && !RobotFileOps.isUnknownRobotIdentity(options.expectedRobot()))
            ? options.expectedRobot().trim().toUpperCase(Locale.ROOT)
            : "";
    String expectedSerial = RobotSetupStateStore.registeredSerialForRobot(expectedRobot).orElse("");
    String reason =
        "Robot check exceeded deadline (" + options.deadlineMs() + " ms); late results discarded.";
    String next = "Reconnect and retry Get Ready (do not run repair on timeout).";
    String activeSettings = "UNKNOWN (timed out)";
    String recoveryStatus = "UNKNOWN";
    String recoverySummary = "timed out before recovery copy was read";
    ReadinessResult rr =
        new ReadinessResult(
            options.attemptId(),
            "NOT_CHECKED",
            "NOT_VERIFIED",
            "TIMED_OUT",
            "NONE",
            "",
            false,
            true,
            "UNRESOLVED",
            "UNRESOLVED",
            false,
            true,
            reason,
            next,
            "",
            expectedRobot,
            "",
            "",
            expectedSerial,
            robot.activeHost(),
            activeSettings,
            recoveryStatus,
            recoverySummary,
            elapsedMs,
            elapsedMs,
            checkedAt);
    StringBuilder sb = new StringBuilder(384);
    sb.append("Effective Config  : ").append(activeSettings).append('\n');
    sb.append("Recovery Copy     : ")
        .append(recoveryStatus)
        .append(" (")
        .append(recoverySummary)
        .append(")\n");
    sb.append("Hardware Clearance: HOLD [UNRESOLVED] — robot check timed out\n");
    sb.append("Verification Mode : TIMED_OUT\n");
    sb.append("Verification Depth: NONE\n");
    sb.append("Setup Verdict     : Not verified — ").append(reason).append('\n');
    sb.append("Next Action       : ").append(next).append('\n');
    sb.append("Enable Notice     : ").append(RobotSetupStateStore.ENABLE_NOTICE).append('\n');
    sb.append("Elapsed Ms        : ").append(elapsedMs).append('\n');
    return new StatusRunOutcome(TIMEOUT_EXIT_CODE, sb.toString(), rr);
  }

  private static StatusRunOutcome buildUnreachableOutcome(
      RobotFileOps robot, StatusCheckOptions options, long startNs, long readMs) {
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
    String checkedAt = Instant.ofEpochMilli(robot.clockMs().getAsLong()).toString();
    String expectedRobot =
        (options.expectedRobot() != null
                && !options.expectedRobot().isBlank()
                && !RobotFileOps.isUnknownRobotIdentity(options.expectedRobot()))
            ? options.expectedRobot().trim().toUpperCase(Locale.ROOT)
            : "";
    String expectedSerial = RobotSetupStateStore.registeredSerialForRobot(expectedRobot).orElse("");
    PackageDeployer.RobotCodeStatus unreachable =
        new PackageDeployer.RobotCodeStatus(
            PackageDeployer.CodeGeneration.UNREACHABLE,
            robot.controllerPlatform(),
            "",
            RobotFileOps.HeartbeatStatus.absent(),
            null,
            false,
            RobotFileOps.RobotDiagnostics.empty());
    String reason = "Robot controller did not respond over USB or robot radio.";
    String next =
        "Reconnect and retry Get Ready (do not run Initialize/Repair for a disconnected robot).";
    String activeSettings = "UNKNOWN (robot unreachable)";
    String recoveryStatus = "UNKNOWN";
    String recoverySummary = "robot unreachable";
    ReadinessResult rr =
        new ReadinessResult(
            options.attemptId(),
            "NOT_CHECKED",
            "UNREACHABLE",
            "UNREACHABLE",
            "NONE",
            "",
            false,
            false,
            "UNRESOLVED",
            "UNRESOLVED",
            false,
            true,
            reason,
            next,
            "",
            expectedRobot,
            "",
            "",
            expectedSerial,
            robot.activeHost(),
            activeSettings,
            recoveryStatus,
            recoverySummary,
            elapsedMs,
            readMs,
            checkedAt);
    StringBuilder sb = new StringBuilder(384);
    sb.append(formatStatusRecord(unreachable));
    sb.append("Effective Config  : ").append(activeSettings).append('\n');
    sb.append("Recovery Copy     : ")
        .append(recoveryStatus)
        .append(" (")
        .append(recoverySummary)
        .append(")\n");
    sb.append("Hardware Clearance: HOLD [UNRESOLVED] — robot unreachable\n");
    sb.append("Verification Mode : UNREACHABLE\n");
    sb.append("Setup Verdict     : Robot unreachable — ").append(reason).append('\n');
    sb.append("Next Action       : ").append(next).append('\n');
    sb.append("Enable Notice     : ").append(RobotSetupStateStore.ENABLE_NOTICE).append('\n');
    sb.append("Elapsed Ms        : ").append(elapsedMs).append('\n');
    return new StatusRunOutcome(2, sb.toString(), rr);
  }

  private static StatusRunOutcome executeRobotStatusCheck(
      RobotFileOps robot,
      StatusCheckOptions options,
      long startNs,
      long deadlineNs,
      AtomicBoolean discarded)
      throws IOException {
    String expectedRobot = options.expectedRobot();
    Path expectedPackageZip = options.expectedPackageZip();
    boolean quick = options.quick();
    boolean acquiredPin = (robot.transport().pinnedHost() == null);
    long readStartNs = System.nanoTime();
    try {
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return buildTimeoutOutcome(robot, options, startNs);
      }
      boolean isSsh = (robot.transport() instanceof SshRobotTransport);
      if (acquiredPin) {
        Duration pinBudget = remainingBudget(deadlineNs, RobotFileOps.COMMAND_TIMEOUT);
        if (!robot.pinDiscoveredHost(pinBudget)) {
          if (isDeadlineExpired(deadlineNs, discarded)) {
            return buildTimeoutOutcome(robot, options, startNs);
          }
          long readMs =
              TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - readStartNs));
          return buildUnreachableOutcome(robot, options, startNs, readMs);
        }
      }
      if (!isSsh) {
        Duration reachBudget = remainingBudget(deadlineNs, RobotFileOps.COMMAND_TIMEOUT);
        if (!robot.isReachable(reachBudget)) {
          if (isDeadlineExpired(deadlineNs, discarded)) {
            return buildTimeoutOutcome(robot, options, startNs);
          }
          long readMs =
              TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - readStartNs));
          return buildUnreachableOutcome(robot, options, startNs, readMs);
        }
      }
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return buildTimeoutOutcome(robot, options, startNs);
      }
      RemoteStatusProbe.MetadataSnapshot meta;
      try {
        meta =
            RemoteStatusProbe.captureMetadata(
                    robot, remainingBudget(deadlineNs, RobotFileOps.COMMAND_TIMEOUT))
                .orElse(null);
      } catch (IOException ioEx) {
        if (isDeadlineExpired(deadlineNs, discarded)) {
          return buildTimeoutOutcome(robot, options, startNs);
        }
        if (isSsh) {
          long readMs =
              TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - readStartNs));
          return buildUnreachableOutcome(robot, options, startNs, readMs);
        }
        throw ioEx;
      }
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return buildTimeoutOutcome(robot, options, startNs);
      }
      ByteArrayOutputStream outBytes = new ByteArrayOutputStream(2048);
      PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
      PackageDeployer.RobotCodeStatus status =
          meta != null
              ? meta.toRobotCodeStatus(robot.controllerPlatform())
              : PackageDeployer.inspectRobotCode(robot);
      out.print(formatStatusRecord(status));
      if (status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE) {
        long readMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - readStartNs));
        return buildUnreachableOutcome(robot, options, startNs, readMs);
      }
      String identity = "";
      String identityError = "";
      String serial = "";
      if (meta != null) {
        RobotFileOps.IdentityResolution idRes = meta.toIdentityResolution();
        identity = idRes.robotId();
        identityError = idRes.error();
        serial = meta.hardwareSerial();
      } else {
        try {
          RobotFileOps.IdentityResolution idRes = robot.inspectRobotIdentity();
          identity = idRes.robotId();
          identityError = idRes.error();
        } catch (IOException ignored) {
        }
        try {
          serial = robot.readHardwareSerial();
        } catch (IOException ignored) {
        }
      }
      String actualRobot =
          (identity == null || RobotFileOps.isUnknownRobotIdentity(identity))
              ? ""
              : identity.trim().toUpperCase(Locale.ROOT);
      String explicitExpected =
          (expectedRobot != null
                  && !expectedRobot.isBlank()
                  && !RobotFileOps.isUnknownRobotIdentity(expectedRobot))
              ? expectedRobot.trim().toUpperCase(Locale.ROOT)
              : "";
      String rawExpected =
          (expectedRobot != null && !expectedRobot.isBlank())
              ? expectedRobot.trim()
              : (identity != null ? identity.trim() : "");
      String robotForSerial =
          RobotFileOps.isUnknownRobotIdentity(rawExpected)
              ? ""
              : rawExpected.toUpperCase(Locale.ROOT);
      var regSerial = RobotSetupStateStore.registeredSerialForRobot(robotForSerial);
      out.println(
          "Expected Robot    : " + (explicitExpected.isEmpty() ? "NONE" : explicitExpected));
      out.println(
          "Robot Identity    : "
              + (identity != null && !identity.isBlank() ? identity : "UNKNOWN"));
      out.println(
          "Hardware Serial   : " + (serial != null && !serial.isBlank() ? serial : "UNKNOWN"));
      out.println(
          "Expected Serial   : "
              + (regSerial.isPresent()
                  ? regSerial.get() + " (" + robotForSerial + ")"
                  : "UNREGISTERED"));
      String serialMatch = RobotSetupStateStore.formatSerialMatchStatus(robotForSerial, serial);
      out.println("Serial Match      : " + serialMatch);
      String hbTag = "UNKNOWN";
      try {
        RobotHeartbeatGuard.HeartbeatSample sample;
        if (meta != null) {
          if (!meta.heartbeatError().isEmpty()) {
            throw new IOException(meta.heartbeatError());
          }
          sample = meta.heartbeatSample();
        } else {
          sample = robot.readRobotStateHeartbeatSample();
        }
        RobotFileOps.HeartbeatStatus hb = sample != null ? sample.status() : null;
        long staleRefMs =
            (sample != null && sample.remoteEpochSec() > 0L)
                ? sample.remoteEpochSec() * 1_000L
                : robot.clockMs().getAsLong();
        String liveSummary;
        if (sample == null || !sample.present()) {
          hbTag = "ABSENT";
          liveSummary = "ABSENT (jvmRunning=" + (sample != null && sample.robotJvmRunning()) + ")";
        } else if (hb == null || !hb.valid()) {
          hbTag = "CORRUPT";
          liveSummary = "CORRUPT (jvmRunning=" + sample.robotJvmRunning() + ")";
        } else {
          long ageSec = Math.abs(staleRefMs - hb.epochMs()) / 1_000L;
          boolean fresh = !hb.isStale(staleRefMs, RobotFileOps.HEARTBEAT_MAX_AGE_MS);
          String tag;
          if (!fresh || !sample.robotJvmRunning()) {
            tag = "STALE_OR_STOPPED";
          } else if (hb.fmsAttached()) {
            tag = "FRESH_FMS";
          } else if (hb.enabled()) {
            tag = "FRESH_ENABLED";
          } else {
            tag = "FRESH_DISABLED";
          }
          hbTag = tag;
          liveSummary =
              tag
                  + " (jvmRunning="
                  + sample.robotJvmRunning()
                  + ", age="
                  + ageSec
                  + "s, pid="
                  + sample.heartbeatPid()
                  + ")";
        }
        out.println("Heartbeat Live    : " + liveSummary);
      } catch (IOException ignored) {
        out.println("Heartbeat Live    : UNKNOWN");
      }
      boolean runMetaPresent = false;
      String metaRobot = "UNKNOWN";
      String metaGit = "UNKNOWN";
      String metaCfg = "UNKNOWN";
      String metaCh = "UNKNOWN";
      RobotFileOps.RemoteFileWithMtime metaFile = null;
      try {
        metaFile =
            meta != null ? meta.newestRunMeta() : PostRestartVerifier.readNewestRunMeta(robot);
        if (metaFile.exists() && metaFile.content() != null && !metaFile.content().isBlank()) {
          var parsedMeta = FluxJson.parseFlatObject(metaFile.content());
          runMetaPresent = !parsedMeta.isEmpty();
          metaRobot = FluxJson.optionalString(parsedMeta, "robotId", "UNKNOWN");
          metaGit = FluxJson.optionalString(parsedMeta, "gitSha", "UNKNOWN");
          metaCfg = FluxJson.optionalString(parsedMeta, FluxContracts.CONFIG_SHA256_KEY, "UNKNOWN");
          metaCh = FluxJson.optionalString(parsedMeta, "configChannel", "UNKNOWN");
          String metaPreset = FluxJson.optionalString(parsedMeta, "configPreset", "default");
          out.println(
              "Run Metadata      : robot="
                  + metaRobot
                  + " git="
                  + metaGit
                  + " cfg="
                  + metaCfg
                  + " ch="
                  + metaCh
                  + " preset="
                  + metaPreset);
        } else {
          out.println("Run Metadata      : UNKNOWN (absent)");
        }
      } catch (IOException | IllegalArgumentException ex) {
        out.println("Run Metadata      : UNKNOWN (unreadable)");
      }
      boolean activeProfileUnreadable = meta != null && meta.activeProfileUnreadable();
      String effectiveConfig =
          activeProfileUnreadable
              ? "UNKNOWN (active-profile.txt unreadable)"
              : (meta != null
                  ? RobotSetupStateStore.formatEffectiveConfigSummary(
                      meta.activeProfileRaw(), metaFile)
                  : RobotSetupStateStore.readEffectiveConfigSummary(robot));
      FluxFig.ActiveProfileDirective activeDir = null;
      String directiveError = activeProfileUnreadable ? "active-profile.txt is unreadable" : null;
      if (directiveError == null) {
        try {
          String rawDir =
              meta != null
                  ? meta.activeProfileRaw()
                  : robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
          if (rawDir != null && !rawDir.isBlank()) {
            activeDir = FluxFig.parseActiveProfileDirective(rawDir);
          }
        } catch (IOException | IllegalArgumentException ex) {
          directiveError =
              ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        }
      }
      RobotSetupStateStore setupStore =
          options.stateDir() != null
              ? new RobotSetupStateStore(options.stateDir(), robot.clockMs())
              : null;
      Optional<String> interruptedOpt =
          setupStore != null ? setupStore.findInterruptedSetup(robotForSerial) : Optional.empty();
      RobotSetupStateStore.HardwareClearance clearance =
          setupStore != null
              ? setupStore.loadHardwareClearance(robotForSerial)
              : RobotSetupStateStore.HardwareClearance.unresolved(
                  robotForSerial, "No state directory provided; hardware clearance unresolved.");
      boolean robotMatchesExpected =
          explicitExpected.isEmpty()
              ? !actualRobot.isEmpty()
              : explicitExpected.equals(actualRobot);
      boolean hwCleared =
          robotMatchesExpected
              && !actualRobot.isEmpty()
              && clearance.isClearedFor(actualRobot, serial);
      String effectiveClearanceStatus;
      if (actualRobot.isEmpty()) {
        effectiveClearanceStatus = "UNRESOLVED";
      } else if (!robotMatchesExpected) {
        effectiveClearanceStatus = "NOT_MATCHED";
      } else if (hwCleared) {
        effectiveClearanceStatus = "CLEARED";
      } else if ("CLEARED".equals(clearance.status())) {
        effectiveClearanceStatus = "NOT_MATCHED";
      } else {
        effectiveClearanceStatus = clearance.status();
      }

      RemoteStatusProbe.HashSnapshot hashes = null;
      PackageDeployer.RecoveryCopyStatus recoveryCopy;
      String hashErr = null;
      if (quick && meta != null) {
        recoveryCopy = meta.toQuickRecoveryCopyStatus();
      } else {
        if (meta != null) {
          if (isDeadlineExpired(deadlineNs, discarded)) {
            return buildTimeoutOutcome(robot, options, startNs);
          }
          try {
            hashes =
                RemoteStatusProbe.captureHashes(
                        robot,
                        meta.activeJarPath(),
                        remainingBudget(deadlineNs, RemoteStatusProbe.HASH_TIMEOUT))
                    .orElse(null);
          } catch (IOException ex) {
            if (isDeadlineExpired(deadlineNs, discarded)) {
              return buildTimeoutOutcome(robot, options, startNs);
            }
            hashErr = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
          }
        }
        if (hashErr != null) {
          recoveryCopy =
              new PackageDeployer.RecoveryCopyStatus("UNKNOWN", "hash probe failed: " + hashErr);
        } else {
          recoveryCopy =
              (meta != null && hashes != null)
                  ? meta.toFullRecoveryCopyStatus(hashes)
                  : PackageDeployer.inspectRecoveryCopy(robot);
        }
      }
      if (isDeadlineExpired(deadlineNs, discarded)) {
        return buildTimeoutOutcome(robot, options, startNs);
      }
      String checkedAt = Instant.ofEpochMilli(robot.clockMs().getAsLong()).toString();
      out.println("Effective Config  : " + effectiveConfig);
      out.println(
          "Recovery Copy     : " + recoveryCopy.state() + " (" + recoveryCopy.summary() + ")");
      out.println("Checked At        : " + checkedAt);
      RobotFileOps.LogErrorScanResult scan =
          meta != null ? meta.logScan() : robot.readRecentRobotLogErrorsDetailed(5);
      boolean hasFwMismatch = false;
      if (scan.isOk()) {
        out.println("Recent Log Errors : " + scan.lines().size());
        for (String err : scan.lines()) {
          if (err.contains("FirmwareVersNotCompatible")) {
            hasFwMismatch = true;
          }
          out.println("  ! " + err);
        }
      } else {
        out.println("Recent Log Errors : UNKNOWN (" + scan.status() + ": " + scan.detail() + ")");
      }
      String consistencyVerdict =
          computeReadOnlySetupVerdict(
              rawExpected,
              identity,
              identityError,
              serialMatch,
              hbTag,
              status.deployStamp(),
              meta != null && meta.deployStampUnreadable(),
              runMetaPresent,
              metaRobot,
              metaGit,
              metaCfg,
              metaCh,
              effectiveConfig,
              activeDir,
              directiveError,
              recoveryCopy,
              scan,
              hasFwMismatch);
      String verificationMode;
      String verificationDepth = quick ? "QUICK_METADATA" : "FULL_READBACK";
      String verificationDepthNote =
          quick ? "metadata match, not proof of every byte" : "full read-back hash check";
      String verdict;
      String reason = "";
      String robotStatus = "BLOCKED";
      boolean bundleMatched = false;
      if (expectedPackageZip != null) {
        String pkgFileName = expectedPackageZip.getFileName().toString();
        if (!Files.isRegularFile(expectedPackageZip)) {
          out.println("Approved Bundle   : MISSING (" + pkgFileName + ")");
          verificationMode = "APPROVED_BUNDLE_INVALID";
          verificationDepth = "NONE";
          verificationDepthNote = "";
          verdict =
              "Robot check blocked — Selected approved bundle not found ("
                  + pkgFileName
                  + "); stage a clean STABLE package and retry.";
          robotStatus = "NEEDS_REPAIR";
        } else {
          try {
            FluxContracts.PackageManifest manifest =
                PackageDeployer.validatePackageArchiveLocally(
                    expectedPackageZip, robot.controllerPlatform());
            String pkgDigest = DriveWatcher.sha256File(expectedPackageZip);
            out.println(
                "Approved Bundle   : "
                    + pkgFileName
                    + " ("
                    + manifest.packageName()
                    + " ["
                    + manifest.channel()
                    + "] git="
                    + manifest.gitSha()
                    + " cfg="
                    + manifest.configSha()
                    + ")");
            if (!"STABLE".equalsIgnoreCase(manifest.channel()) || manifest.gitDirty()) {
              verificationMode = "APPROVED_BUNDLE_INVALID";
              verificationDepth = "NONE";
              verificationDepthNote = "";
              verdict =
                  "Robot check blocked — Selected bundle "
                      + pkgFileName
                      + " is not a clean STABLE package.";
              robotStatus = "NEEDS_REPAIR";
            } else if (!"CONSISTENCY_OK".equals(consistencyVerdict)) {
              verificationMode = "APPROVED_BUNDLE_CHECK_BLOCKED";
              verificationDepth = "NONE";
              verificationDepthNote = "blocked before verification";
              verdict = consistencyVerdict;
              robotStatus = classifyBlockedRobotStatus(hbTag, serialMatch, consistencyVerdict);
            } else if (quick) {
              String effLaptop =
                  (options.laptopId() != null && !options.laptopId().isBlank())
                      ? options.laptopId().trim()
                      : resolveLaptopId();
              RobotSetupStateStore.VerifiedBaseline baseline =
                  (setupStore != null
                          && !effLaptop.isBlank()
                          && !"unassigned".equalsIgnoreCase(effLaptop))
                      ? setupStore.loadVerifiedBaseline(effLaptop, robotForSerial).orElse(null)
                      : null;
              boolean needsFullFirst =
                  meta == null
                      || interruptedOpt.isPresent()
                      || effLaptop.isBlank()
                      || "unassigned".equalsIgnoreCase(effLaptop)
                      || baseline == null
                      || !baseline.approvedPackageDigest().equalsIgnoreCase(pkgDigest);
              if (needsFullFirst) {
                String cause;
                if (interruptedOpt.isPresent()) {
                  cause = interruptedOpt.get();
                  verificationMode = "INTERRUPTED_SETUP";
                  robotStatus = "INTERRUPTED_SETUP";
                } else if (meta == null) {
                  cause = "Batched robot metadata probe was unavailable for quick verification.";
                  verificationMode = "BASELINE_MISSING";
                  robotStatus = "MISSING_BASELINE";
                } else if (effLaptop.isBlank() || "unassigned".equalsIgnoreCase(effLaptop)) {
                  cause =
                      "Laptop identity is unassigned; run Initialize/Repair to establish a"
                          + " baseline.";
                  verificationMode = "BASELINE_MISSING";
                  robotStatus = "MISSING_BASELINE";
                } else if (baseline == null) {
                  cause = "No verified baseline for this laptop and robot.";
                  verificationMode = "BASELINE_MISSING";
                  robotStatus = "MISSING_BASELINE";
                } else {
                  cause = "Pinned approved package changed since last full verification.";
                  verificationMode = "BASELINE_MISSING";
                  robotStatus = "MISSING_BASELINE";
                }
                out.println("Baseline Check    : " + verificationMode + " (" + cause + ")");
                verificationDepth = "NONE";
                verificationDepthNote = "full verification required in Initialize/Repair";
                verdict = "Robot check blocked — " + cause;
              } else {
                PackageDeployer.QuickMatchResult quickRes =
                    PackageDeployer.checkAlreadyVerifiedStableQuickWithBaseline(
                        expectedPackageZip, robot, robotForSerial, meta, baseline, pkgDigest);
                if (quickRes.matched()) {
                  verificationMode = "QUICK_STAMP_MATCH";
                  verificationDepth = "QUICK_METADATA";
                  verificationDepthNote = "metadata match, not proof of every byte";
                  bundleMatched = true;
                  verdict = "Robot setup verified (quick metadata match — not proof of every byte)";
                } else {
                  verificationMode = "APPROVED_BUNDLE_MISMATCH";
                  verdict =
                      "Robot check blocked — Quick metadata check failed ("
                          + quickRes.reason()
                          + "); run full check or Initialize/Repair.";
                  robotStatus = "NEEDS_REPAIR";
                }
              }
            } else {
              Optional<PackageDeployer.DeployStamp> matched =
                  PackageDeployer.checkAlreadyVerifiedStable(
                      expectedPackageZip, robot, robotForSerial, meta, hashes);
              if (matched.isPresent()) {
                verificationMode = "APPROVED_BUNDLE_MATCH";
                verificationDepth = "FULL_READBACK";
                verificationDepthNote = "full read-back hash check";
                bundleMatched = true;
                verdict = "Robot setup verified";
                if (options.recordBaseline()
                    && setupStore != null
                    && interruptedOpt.isEmpty()
                    && !serial.isBlank()
                    && !isDeadlineExpired(deadlineNs, discarded)) {
                  String effLaptop =
                      (options.laptopId() != null && !options.laptopId().isBlank())
                          ? options.laptopId()
                          : resolveLaptopId();
                  trySaveVerifiedBaseline(
                      setupStore,
                      effLaptop,
                      robotForSerial,
                      serial,
                      robot,
                      expectedPackageZip,
                      matched.get(),
                      effectiveConfig,
                      robot.clockMs().getAsLong(),
                      meta,
                      deadlineNs,
                      discarded);
                }
              } else {
                verificationMode = "APPROVED_BUNDLE_MISMATCH";
                verdict =
                    "Robot check blocked — Controller does not match selected approved bundle "
                        + pkgFileName
                        + " ("
                        + manifest.packageName()
                        + " git="
                        + manifest.gitSha()
                        + "); run guided Initialize Robot.";
                robotStatus = "NEEDS_REPAIR";
              }
            }
          } catch (IOException | RuntimeException pkgEx) {
            out.println("Approved Bundle   : INVALID (" + pkgFileName + ")");
            verificationMode = "APPROVED_BUNDLE_INVALID";
            verificationDepth = "NONE";
            verificationDepthNote = "";
            verdict =
                "Robot check blocked — Selected approved bundle is invalid ("
                    + pkgEx.getMessage()
                    + ").";
            robotStatus = "NEEDS_REPAIR";
          }
        }
      } else {
        out.println(
            "Approved Bundle   : NONE (pass --package <STABLE.fluxpkg.zip> to verify against an"
                + " approved bundle)");
        verificationMode = "CONSISTENCY_CHECK_ONLY";
        verificationDepth = "NONE";
        verificationDepthNote = "";
        if ("CONSISTENCY_OK".equals(consistencyVerdict)) {
          verdict =
              "Robot check blocked — Consistency check passed, but no approved bundle was supplied"
                  + " (pass --package <STABLE.fluxpkg.zip> to verify).";
          robotStatus = "BLOCKED";
        } else {
          verdict = consistencyVerdict;
          robotStatus = classifyBlockedRobotStatus(hbTag, serialMatch, consistencyVerdict);
        }
      }

      boolean overallPass = false;
      int exitCode = 1;
      String nextAction;
      if (bundleMatched && interruptedOpt.isPresent()) {
        robotStatus = "INTERRUPTED_SETUP";
        reason =
            interruptedOpt.get()
                + " Full read-only check matched; finish verification in Initialize/Repair (no"
                + " reinstall expected).";
        verdict = "Robot check blocked — " + reason;
        nextAction = "Open Initialize/Repair (full check first, not reinstall).";
        exitCode = 1;
      } else if (bundleMatched && hwCleared) {
        robotStatus = "PASS";
        overallPass = true;
        exitCode = 0;
        reason =
            quick && "QUICK_METADATA".equals(verificationDepth)
                ? "Quick metadata match against verified baseline (not proof of every byte)."
                : "Full read-back verification matched approved STABLE package.";
        nextAction = "Start pre-drive checks (never permission to enable).";
      } else if (bundleMatched) {
        robotStatus = "HARDWARE_HOLD";
        reason =
            "NOT_MATCHED".equals(effectiveClearanceStatus)
                ? "Hardware hold (NOT_MATCHED): clearance record for "
                    + robotForSerial
                    + " ("
                    + (clearance.hardwareSerial().isEmpty() ? "none" : clearance.hardwareSerial())
                    + ", status="
                    + clearance.status()
                    + ") does not match observed "
                    + actualRobot
                    + " ("
                    + (serial == null || serial.isBlank() ? "UNKNOWN" : serial)
                    + ")."
                : "Hardware hold (" + effectiveClearanceStatus + "): " + clearance.reason();
        String swNote =
            quick && "QUICK_METADATA".equals(verificationDepth)
                ? "software matched quick metadata check"
                : "software matched approved bundle";
        verdict = "Hardware hold — not cleared for practice (" + swNote + "; stay Disabled)";
        nextAction =
            "Stay Disabled and ask a mentor to record hardware clearance (software repair cannot"
                + " clear a hardware hold).";
        exitCode = 1;
      } else {
        reason = verdict;
        if ("MISSING_BASELINE".equals(robotStatus) || "INTERRUPTED_SETUP".equals(robotStatus)) {
          nextAction =
              "Open Initialize/Repair to run full verification first (no reinstall expected if"
                  + " unchanged).";
        } else if ("NEEDS_REPAIR".equals(robotStatus)) {
          nextAction = "Open Initialize/Repair.";
        } else if ("NOT_VERIFIED".equals(robotStatus)) {
          nextAction = "Reconnect and retry Get Ready (do not run repair yet).";
        } else {
          nextAction = "Stop and ask a mentor (do not reinstall).";
        }
        exitCode = 1;
      }

      String clearanceLine;
      if (hwCleared) {
        clearanceLine = "CLEARED (by " + clearance.mentorName() + ")";
      } else if ("NOT_MATCHED".equals(effectiveClearanceStatus)) {
        clearanceLine =
            "HOLD [NOT_MATCHED] — observed "
                + (actualRobot.isEmpty() ? "UNKNOWN" : actualRobot)
                + " ("
                + (serial == null || serial.isBlank() ? "UNKNOWN" : serial)
                + ") does not match clearance for "
                + robotForSerial
                + " ("
                + (clearance.hardwareSerial().isEmpty() ? "none" : clearance.hardwareSerial())
                + ", status="
                + clearance.status()
                + ")";
      } else {
        clearanceLine = "HOLD [" + effectiveClearanceStatus + "] — " + clearance.reason();
      }
      out.println("Hardware Clearance: " + clearanceLine);
      out.println("Verification Mode : " + verificationMode);
      out.println(
          "Verification Depth: "
              + verificationDepth
              + (verificationDepthNote.isEmpty() ? "" : " (" + verificationDepthNote + ")"));
      out.println("Setup Verdict     : " + verdict);
      out.println("Next Action       : " + nextAction);
      out.println("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE);
      out.println(
          "Not Checked Here  : battery condition, live config validity, all-device CAN firmware"
              + " (verify in Driver Station, Elastic, and Phoenix Tuner X)");
      long nowNs = System.nanoTime();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNs - startNs));
      long readMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNs - readStartNs));
      out.println("Elapsed Ms        : " + elapsedMs);
      ReadinessResult rr =
          new ReadinessResult(
              options.attemptId(),
              "NOT_CHECKED",
              robotStatus,
              verificationMode,
              verificationDepth,
              verificationDepthNote,
              overallPass,
              false,
              effectiveClearanceStatus,
              clearance.status(),
              hwCleared,
              !hwCleared,
              reason,
              nextAction,
              actualRobot,
              explicitExpected,
              actualRobot,
              serial != null ? serial : "",
              regSerial.orElse(""),
              robot.activeHost(),
              effectiveConfig,
              recoveryCopy.state(),
              recoveryCopy.summary(),
              elapsedMs,
              readMs,
              checkedAt);
      return new StatusRunOutcome(exitCode, outBytes.toString(StandardCharsets.UTF_8), rr);
    } finally {
      if (acquiredPin) {
        robot.unpinHost();
      }
    }
  }

  private static String classifyBlockedRobotStatus(
      String hbTag, String serialMatch, String consistencyVerdict) {
    if ("FRESH_ENABLED".equals(hbTag)
        || "FRESH_FMS".equals(hbTag)
        || "STALE_OR_STOPPED".equals(hbTag)
        || "ABSENT".equals(hbTag)
        || "CORRUPT".equals(hbTag)
        || "UNKNOWN".equals(hbTag)
        || (serialMatch != null
            && (serialMatch.startsWith("MISMATCH")
                || serialMatch.startsWith("UNKNOWN")
                || serialMatch.startsWith("UNREGISTERED")))
        || (consistencyVerdict != null
            && (consistencyVerdict.contains("Expected robot")
                || consistencyVerdict.contains("robot-identity.txt")
                || consistencyVerdict.contains("Robot identity")
                || consistencyVerdict.contains("CAN device firmware")))) {
      return "BLOCKED";
    }
    return "NEEDS_REPAIR";
  }

  private static String computeReadOnlySetupVerdict(
      String expectedRobot,
      String observedIdentity,
      String identityError,
      String serialMatch,
      String hbTag,
      PackageDeployer.DeployStamp stamp,
      boolean deployStampUnreadable,
      boolean runMetaPresent,
      String metaRobot,
      String metaGit,
      String metaCfg,
      String metaCh,
      String effectiveConfig,
      FluxFig.ActiveProfileDirective activeDir,
      String directiveError,
      PackageDeployer.RecoveryCopyStatus recoveryCopy,
      RobotFileOps.LogErrorScanResult scan,
      boolean hasFwMismatch) {
    if ("FRESH_ENABLED".equals(hbTag)) {
      return "Robot check blocked — Robot is ENABLED; disable in Driver Station first.";
    }
    if ("FRESH_FMS".equals(hbTag)) {
      return "Robot check blocked — Robot is attached to FMS; disconnect from field first.";
    }
    if (serialMatch.startsWith("MISMATCH")) {
      return "Robot check blocked — Hardware serial mismatch ("
          + serialMatch
          + "); verify cables or call a mentor.";
    }
    if (serialMatch.startsWith("UNKNOWN") || serialMatch.startsWith("UNREGISTERED")) {
      return "Robot check blocked — Hardware serial not registered/readable ("
          + serialMatch
          + "); verify with a mentor.";
    }
    if (identityError != null && !identityError.isBlank()) {
      return "Robot check blocked — " + identityError;
    }
    if (RobotFileOps.isUnknownRobotIdentity(observedIdentity)
        || (!expectedRobot.isBlank() && !expectedRobot.equalsIgnoreCase(observedIdentity.trim()))) {
      return "Robot check blocked — Expected robot "
          + expectedRobot
          + " but saw "
          + (observedIdentity == null || observedIdentity.isBlank() ? "UNKNOWN" : observedIdentity)
          + ".";
    }
    if (hasFwMismatch) {
      return "Robot check blocked — Update mismatched CAN device firmware in Phoenix Tuner X.";
    }
    if (deployStampUnreadable) {
      return "Robot check blocked — Deploy stamp ("
          + FluxContracts.DEPLOY_STAMP_FILENAME
          + ") is unreadable; run guided Initialize Robot.";
    }
    if (stamp == null) {
      if ("FRESH_DISABLED".equals(hbTag) && scan.isOk() && scan.lines().isEmpty()) {
        return "Identity only";
      }
      return "Robot check blocked — No approved package stamp and heartbeat is "
          + hbTag
          + "; run guided Initialize Robot.";
    }
    if (!"STABLE".equalsIgnoreCase(stamp.channel())) {
      return "Robot check blocked — Running non-STABLE package ("
          + stamp.packageName()
          + " ["
          + stamp.channel()
          + "]); deploy an approved STABLE package.";
    }
    if (!"FRESH_DISABLED".equals(hbTag)) {
      return "Robot check blocked — Heartbeat is "
          + hbTag
          + "; wait for Disabled boot or check controller.";
    }
    if (!runMetaPresent) {
      return "Robot check blocked — Robot run-meta.json is missing or unreadable; wait for boot"
          + " or run guided Initialize Robot.";
    }
    if (metaRobot == null
        || metaRobot.isBlank()
        || "UNKNOWN".equalsIgnoreCase(metaRobot)
        || !metaRobot.trim().equalsIgnoreCase(observedIdentity.trim())) {
      return "Robot check blocked — Run metadata robot ("
          + (metaRobot == null || metaRobot.isBlank() ? "UNKNOWN" : metaRobot)
          + ") differs from observed robot ("
          + observedIdentity
          + "); restart or re-run guided Initialize Robot.";
    }
    if (!stamp.gitSha().isBlank() && !stamp.gitSha().equalsIgnoreCase(metaGit)) {
      return "Robot check blocked — Running build ("
          + metaGit
          + ") differs from deploy stamp ("
          + stamp.gitSha()
          + "); restart or re-run guided Initialize Robot.";
    }
    if (directiveError != null) {
      return "Robot check blocked — Active config directive unreadable or invalid ("
          + directiveError
          + "); reset settings to STABLE or run guided Initialize Robot.";
    }
    if (activeDir != null
        && (activeDir.mode() != FluxFig.Mode.PRODUCTION
            || !"STABLE".equalsIgnoreCase(activeDir.channel()))) {
      return "Robot check blocked — Active config directive is not STABLE/PRODUCTION (channel="
          + activeDir.channel()
          + ", mode="
          + activeDir.mode()
          + "); reset settings to STABLE or run guided Initialize Robot.";
    }
    if (metaCh != null
        && !metaCh.isBlank()
        && !"UNKNOWN".equalsIgnoreCase(metaCh)
        && !"STABLE".equalsIgnoreCase(metaCh)) {
      return "Robot check blocked — Running config channel ("
          + metaCh
          + ") is not STABLE; reset settings to STABLE in Initialize/Repair.";
    }
    if (!stamp.configSha().isBlank() && !stamp.configSha().equalsIgnoreCase(metaCfg)) {
      String dirSha = activeDir != null ? activeDir.expectedConfigSha256() : "";
      boolean matchesApprovedDirective =
          activeDir != null
              && activeDir.mode() == FluxFig.Mode.PRODUCTION
              && "STABLE".equalsIgnoreCase(activeDir.channel())
              && dirSha != null
              && !dirSha.isBlank()
              && !metaCfg.isBlank()
              && !"UNKNOWN".equalsIgnoreCase(metaCfg)
              && dirSha.trim().equalsIgnoreCase(metaCfg.trim());
      if (!matchesApprovedDirective) {
        return "Robot check blocked — Running config ("
            + metaCfg
            + ") differs from deploy stamp ("
            + stamp.configSha()
            + "); restart or re-run guided Initialize Robot.";
      }
    }
    if (activeDir != null
        && activeDir.expectedConfigSha256() != null
        && !activeDir.expectedConfigSha256().isBlank()
        && !activeDir.expectedConfigSha256().trim().equalsIgnoreCase(metaCfg.trim())) {
      return "Robot check blocked — Running config ("
          + metaCfg
          + ") differs from active-profile.txt ("
          + activeDir.expectedConfigSha256()
          + "); restart or re-run guided Initialize Robot.";
    }
    if (effectiveConfig.startsWith("UNKNOWN")) {
      return "Robot check blocked — Effective config could not be read (" + effectiveConfig + ").";
    }
    if (!recoveryCopy.isReadable()) {
      return "Robot check blocked — Recovery copy is "
          + recoveryCopy.state()
          + " ("
          + recoveryCopy.summary()
          + "); run guided Initialize Robot.";
    }
    if (!scan.isOk()) {
      return "Robot check blocked — Recent robot log is unreadable (" + scan.status() + ").";
    }
    if (!scan.lines().isEmpty()) {
      return "Robot check blocked — "
          + scan.lines().size()
          + " recent robot log error(s); inspect before enabling.";
    }
    return "CONSISTENCY_OK";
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

  private static void executePullAndPackageLogs(
      ParsedCommand cmd, LongSupplier clockMs, String attemptId) throws IOException {
    Path hubDir = Path.of(cmd.optionOrDefault("--hub", resolveDefaultHubDirString()));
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
    pipeline.setReceiptStore(new RunReceiptStore(resolveStateDir(cmd), clockMs));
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
    CompletedRunBundle bundle = pipeline.pullRun(opts, robot, "CLI_PULL", attemptId);
    System.out.println("Packaged ZIP   -> " + bundle.zipArchive().toAbsolutePath());
    printSnapshotAudit(bundle.runId(), bundle.systemSnapshot());
  }
}
