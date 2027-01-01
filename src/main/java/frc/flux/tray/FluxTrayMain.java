package frc.flux.tray;

import frc.flux.tray.FluxTrayCli.CliUsageException;
import frc.flux.tray.FluxTrayCli.ParsedCommand;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.FmsSyncResult;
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
import java.util.Optional;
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
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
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
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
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
        PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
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
                : Path.of(
                    cmd.optionOrDefault(
                        "--hub",
                        System.getProperty("flux.hub.dir", RunPullPipeline.DEFAULT_HUB_DIR_NAME)));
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
    Path defaultHub =
        Path.of(System.getProperty("flux.hub.dir", RunPullPipeline.DEFAULT_HUB_DIR_NAME));
    return defaultHub.resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME);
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
    PackageDeployer deployer = new PackageDeployer(lockout, resolveLaptopId(), clockMs);
    RobotBootstrapper bootstrapper = new RobotBootstrapper();
    Path stateDir = resolveStateDir(cmd);
    String hubOpt = cmd.optionOrNull("--hub");
    String logsOpt = cmd.optionOrNull("--logs-dir");
    Path hubDir;
    Path logsDir;
    if ((hubOpt == null || hubOpt.isBlank()) && (logsOpt == null || logsOpt.isBlank())) {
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
          Path.of(
              hubOpt != null && !hubOpt.isBlank()
                  ? hubOpt.trim()
                  : RunPullPipeline.DEFAULT_HUB_DIR_NAME);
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
        clockMs);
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
                          ""));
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
      if (fullVerified && mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
        String effectiveCfg = RobotSetupStateStore.readEffectiveConfigSummary(robot);
        PackageDeployer.RecoveryCopyStatus recoveryCopy =
            PackageDeployer.inspectRecoveryCopy(robot);
        String serialPart = res.hardwareSerial().isBlank() ? "UNKNOWN" : res.hardwareSerial();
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
                + ") [checked "
                + checkedIso
                + "]. "
                + RobotSetupStateStore.ENABLE_NOTICE;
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
          attempt.setNextAction(RobotSetupStateStore.ENABLE_NOTICE);
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
        }
        if (linkJournal != null) {
          linkJournal.recordLinkedOutcome(
              cleanParent,
              "initialize-complete",
              "ROBOT_SETUP_VERIFIED",
              RobotSetupStateStore.ENABLE_NOTICE,
              msg);
        }
      } else if (fullVerified) {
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
            (res.verificationDetail() != null && !res.verificationDetail().isBlank())
                ? res.verificationDetail()
                : "heartbeat and recovery copy are still unverified";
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
            (res.verificationDetail() != null && !res.verificationDetail().isBlank())
                ? res.verificationDetail()
                : "verification did not pass";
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

    boolean ok =
        res.heartbeatConfirmed()
            && (mode == RobotSetupStateStore.SetupMode.IDENTITY_ONLY || res.stablePromoted());
    if (ok && mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
      System.out.println(
          "Setup Verdict     : Robot setup verified ("
              + res.robotId()
              + " @ "
              + res.host()
              + (res.installedOrRestarted() ? ")" : "; no reinstall or restart)"));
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

  private static int printRobotStatus(ParsedCommand cmd, LongSupplier clockMs) throws IOException {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = buildRobotFileOps(cmd, lockout, clockMs);
    String pkgOpt = cmd.optionOrNull("--package");
    Path expectedPkg = (pkgOpt != null && !pkgOpt.isBlank()) ? Path.of(pkgOpt.trim()) : null;
    return printRobotStatus(
        robot, cmd.optionOrNull("--robot"), expectedPkg, cmd.hasFlag("--quick"));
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
    if (!robot.isReachable()) {
      PackageDeployer.RobotCodeStatus unreachable =
          new PackageDeployer.RobotCodeStatus(
              PackageDeployer.CodeGeneration.UNREACHABLE,
              robot.controllerPlatform(),
              "",
              RobotFileOps.HeartbeatStatus.absent(),
              null,
              false,
              RobotFileOps.RobotDiagnostics.empty());
      printStatusRecord(unreachable);
      return 2;
    }
    RemoteStatusProbe.MetadataSnapshot meta = RemoteStatusProbe.captureMetadata(robot).orElse(null);
    PackageDeployer.RobotCodeStatus status =
        meta != null
            ? meta.toRobotCodeStatus(robot.controllerPlatform())
            : PackageDeployer.inspectRobotCode(robot);
    printStatusRecord(status);
    if (status.generation() != PackageDeployer.CodeGeneration.UNREACHABLE) {
      String identity = "";
      String serial = "";
      if (meta != null) {
        identity = meta.toIdentityResolution().robotId();
        serial = meta.hardwareSerial();
      } else {
        try {
          identity = robot.detectRobotIdentity();
        } catch (IOException ignored) {
        }
        try {
          serial = robot.readHardwareSerial();
        } catch (IOException ignored) {
        }
      }
      String rawExpected =
          (expectedRobot != null && !expectedRobot.isBlank())
              ? expectedRobot.trim()
              : (identity != null ? identity.trim() : "");
      String robotForSerial =
          RobotFileOps.isUnknownRobotIdentity(rawExpected)
              ? ""
              : rawExpected.toUpperCase(Locale.ROOT);
      var regSerial = RobotSetupStateStore.registeredSerialForRobot(robotForSerial);
      System.out.println(
          "Robot Identity    : "
              + (identity != null && !identity.isBlank() ? identity : "UNKNOWN"));
      System.out.println(
          "Hardware Serial   : " + (serial != null && !serial.isBlank() ? serial : "UNKNOWN"));
      System.out.println(
          "Expected Serial   : "
              + (regSerial.isPresent()
                  ? regSerial.get() + " (" + robotForSerial + ")"
                  : "UNREGISTERED"));
      String serialMatch = RobotSetupStateStore.formatSerialMatchStatus(robotForSerial, serial);
      System.out.println("Serial Match      : " + serialMatch);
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
        System.out.println("Heartbeat Live    : " + liveSummary);
      } catch (IOException ignored) {
        System.out.println("Heartbeat Live    : UNKNOWN");
      }
      boolean runMetaPresent = false;
      String metaRobot = "UNKNOWN";
      String metaGit = "UNKNOWN";
      String metaCfg = "UNKNOWN";
      RobotFileOps.RemoteFileWithMtime metaFile = null;
      try {
        metaFile =
            meta != null ? meta.newestRunMeta() : PostRestartVerifier.readNewestRunMeta(robot);
        if (metaFile.exists() && metaFile.content() != null && !metaFile.content().isBlank()) {
          var parsedMeta = frc.lib.fluxfig.FluxJson.parseFlatObject(metaFile.content());
          runMetaPresent = !parsedMeta.isEmpty();
          metaRobot = frc.lib.fluxfig.FluxJson.optionalString(parsedMeta, "robotId", "UNKNOWN");
          metaGit = frc.lib.fluxfig.FluxJson.optionalString(parsedMeta, "gitSha", "UNKNOWN");
          metaCfg =
              frc.lib.fluxfig.FluxJson.optionalString(
                  parsedMeta, FluxContracts.CONFIG_SHA256_KEY, "UNKNOWN");
          String metaCh =
              frc.lib.fluxfig.FluxJson.optionalString(parsedMeta, "configChannel", "UNKNOWN");
          String metaPreset =
              frc.lib.fluxfig.FluxJson.optionalString(parsedMeta, "configPreset", "default");
          System.out.println(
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
          System.out.println("Run Metadata      : UNKNOWN (absent)");
        }
      } catch (IOException | IllegalArgumentException ex) {
        System.out.println("Run Metadata      : UNKNOWN (unreadable)");
      }
      String effectiveConfig =
          meta != null
              ? RobotSetupStateStore.formatEffectiveConfigSummary(meta.activeProfileRaw(), metaFile)
              : RobotSetupStateStore.readEffectiveConfigSummary(robot);
      FluxFig.ActiveProfileDirective activeDir = null;
      String directiveError = null;
      try {
        String rawDir =
            meta != null
                ? meta.activeProfileRaw()
                : robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
        if (rawDir != null && !rawDir.isBlank()) {
          activeDir = FluxFig.parseActiveProfileDirective(rawDir);
        }
      } catch (IOException | IllegalArgumentException ex) {
        directiveError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      }
      RemoteStatusProbe.HashSnapshot hashes = null;
      PackageDeployer.RecoveryCopyStatus recoveryCopy;
      if (quick && meta != null) {
        recoveryCopy = meta.toQuickRecoveryCopyStatus();
      } else {
        String hashErr = null;
        if (meta != null) {
          try {
            hashes = RemoteStatusProbe.captureHashes(robot, meta.activeJarPath()).orElse(null);
          } catch (IOException ex) {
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
      String checkedAt = Instant.ofEpochMilli(robot.clockMs().getAsLong()).toString();
      System.out.println("Effective Config  : " + effectiveConfig);
      System.out.println(
          "Recovery Copy     : " + recoveryCopy.state() + " (" + recoveryCopy.summary() + ")");
      System.out.println("Checked At        : " + checkedAt);
      RobotFileOps.LogErrorScanResult scan =
          meta != null ? meta.logScan() : robot.readRecentRobotLogErrorsDetailed(5);
      boolean hasFwMismatch = false;
      if (scan.isOk()) {
        System.out.println("Recent Log Errors : " + scan.lines().size());
        for (String err : scan.lines()) {
          if (err.contains("FirmwareVersNotCompatible")) {
            hasFwMismatch = true;
          }
          System.out.println("  ! " + err);
        }
      } else {
        System.out.println(
            "Recent Log Errors : UNKNOWN (" + scan.status() + ": " + scan.detail() + ")");
      }
      String consistencyVerdict =
          computeReadOnlySetupVerdict(
              rawExpected,
              identity,
              serialMatch,
              hbTag,
              status.deployStamp(),
              runMetaPresent,
              metaRobot,
              metaGit,
              metaCfg,
              effectiveConfig,
              activeDir,
              directiveError,
              recoveryCopy,
              scan,
              hasFwMismatch);
      String verificationMode;
      String verdict;
      if (expectedPackageZip != null) {
        String pkgFileName = expectedPackageZip.getFileName().toString();
        if (!Files.isRegularFile(expectedPackageZip)) {
          System.out.println("Approved Bundle   : MISSING (" + pkgFileName + ")");
          verificationMode = "APPROVED_BUNDLE_INVALID";
          verdict =
              "Robot check blocked — Selected approved bundle not found ("
                  + pkgFileName
                  + "); stage a clean STABLE package and retry.";
        } else {
          try {
            FluxContracts.PackageManifest manifest =
                PackageDeployer.validatePackageArchiveLocally(
                    expectedPackageZip, robot.controllerPlatform());
            System.out.println(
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
              verdict =
                  "Robot check blocked — Selected bundle "
                      + pkgFileName
                      + " is not a clean STABLE package.";
            } else if (!"CONSISTENCY_OK".equals(consistencyVerdict)) {
              verificationMode = "APPROVED_BUNDLE_CHECK_BLOCKED";
              verdict = consistencyVerdict;
            } else if (quick && meta != null) {
              Optional<PackageDeployer.DeployStamp> quickMatched =
                  PackageDeployer.checkAlreadyVerifiedStableQuick(
                      expectedPackageZip, robot, robotForSerial, meta);
              if (quickMatched.isPresent()) {
                verificationMode = "QUICK_STAMP_MATCH";
                verdict = "Robot setup verified (quick stamp check)";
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
              }
            } else {
              Optional<PackageDeployer.DeployStamp> matched =
                  PackageDeployer.checkAlreadyVerifiedStable(
                      expectedPackageZip, robot, robotForSerial, meta, hashes);
              if (matched.isPresent()) {
                verificationMode = "APPROVED_BUNDLE_MATCH";
                verdict = "Robot setup verified";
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
              }
            }
          } catch (IOException | RuntimeException pkgEx) {
            System.out.println("Approved Bundle   : INVALID (" + pkgFileName + ")");
            verificationMode = "APPROVED_BUNDLE_INVALID";
            verdict =
                "Robot check blocked — Selected approved bundle is invalid ("
                    + pkgEx.getMessage()
                    + ").";
          }
        }
      } else {
        System.out.println(
            "Approved Bundle   : NONE (pass --package <STABLE.fluxpkg.zip> to verify against an"
                + " approved bundle)");
        verificationMode = "CONSISTENCY_CHECK_ONLY";
        if ("CONSISTENCY_OK".equals(consistencyVerdict)) {
          verdict =
              "Robot check blocked — Consistency check passed, but no approved bundle was supplied"
                  + " (pass --package <STABLE.fluxpkg.zip> to verify).";
        } else {
          verdict = consistencyVerdict;
        }
      }
      System.out.println("Verification Mode : " + verificationMode);
      System.out.println("Setup Verdict     : " + verdict);
      System.out.println("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE);
      System.out.println(
          "Not Checked Here  : battery condition, live config validity, all-device CAN firmware"
              + " (verify in Driver Station, Elastic, and Phoenix Tuner X)");
    }
    return status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE ? 2 : 0;
  }

  private static String computeReadOnlySetupVerdict(
      String expectedRobot,
      String observedIdentity,
      String serialMatch,
      String hbTag,
      PackageDeployer.DeployStamp stamp,
      boolean runMetaPresent,
      String metaRobot,
      String metaGit,
      String metaCfg,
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
