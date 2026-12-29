package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxFig;
import java.io.Closeable;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Headless tray controller owning the single robot-action worker thread, injected clock, status
 * state machine, and serialized execution of Drive polls, auto/manual log pulls, config switches,
 * restores, and update checks. Contains zero AWT imports so it runs and tests completely headless.
 */
public final class TrayController implements Closeable {

  /** Color-coded tray status independent of AWT classes. */
  public enum TrayStatus {
    READY(0x22C55E, "READY (Disabled)"),
    ENABLED(0xEF4444, "LOCKOUT (Robot Enabled / FMS)"),
    SYNCING(0xF59E0B, "SYNCING (Logs / Deploy)"),
    DISCONNECTED(0x6B7280, "DISCONNECTED");

    private final int rgb;
    private final String label;

    TrayStatus(int rgb, String label) {
      this.rgb = rgb;
      this.label = label;
    }

    public int rgb() {
      return rgb;
    }

    public String label() {
      return label;
    }
  }

  /** Observer notified whenever tray status or preferred controller host changes. */
  @FunctionalInterface
  public interface StatusSink {
    void onStatusChanged(TrayStatus status, String activeHost);
  }

  private final RobotFileOps robot;
  private final PackageDeployer deployer;
  private final ConfigSwitcher configSwitcher;
  private final RunPullPipeline pullPipeline;
  private final MultiMicAudioRecorder audio;
  private final RobotSafetyLockout lockout;
  private final Path dsLogDir;
  private final Path logsDir;
  private final Path logFile;
  private final LongSupplier clockMs;
  private final NotificationSink notify;
  private final StatusSink statusSink;

  private final AtomicBoolean ntConnected = new AtomicBoolean(false);
  private final AtomicBoolean displayedEnabled = new AtomicBoolean(false);
  private final AtomicBoolean displayedFms = new AtomicBoolean(false);
  private final AtomicBoolean busySyncing = new AtomicBoolean(false);
  private final AtomicBoolean drivePollQueued = new AtomicBoolean(false);
  private final AtomicBoolean updateCheckQueued = new AtomicBoolean(false);
  private final AtomicBoolean autoDeployPaused = new AtomicBoolean(false);
  private volatile DriveWatcher driveWatcher;
  private volatile String lastDrivePollErrorMsg = null;

  private final ExecutorService actionExecutor;
  private final ExecutorService audioStateExecutor;

  public TrayController(
      RobotFileOps robot,
      PackageDeployer deployer,
      RunPullPipeline pullPipeline,
      MultiMicAudioRecorder audio,
      RobotSafetyLockout lockout,
      Path dsLogDir,
      Path logsDir,
      Path logFile,
      LongSupplier clockMs,
      NotificationSink notify,
      StatusSink statusSink) {
    this.robot = Objects.requireNonNull(robot, "robot must not be null");
    this.deployer = Objects.requireNonNull(deployer, "deployer must not be null");
    this.configSwitcher = new ConfigSwitcher(lockout);
    this.pullPipeline = Objects.requireNonNull(pullPipeline, "pullPipeline must not be null");
    this.audio = Objects.requireNonNull(audio, "audio must not be null");
    this.lockout = Objects.requireNonNull(lockout, "lockout must not be null");
    this.dsLogDir = dsLogDir;
    this.logsDir = logsDir;
    this.logFile = logFile;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.notify = notify != null ? notify : (lvl, title, msg) -> {};
    this.statusSink = statusSink != null ? statusSink : (status, host) -> {};
    this.actionExecutor =
        Executors.newSingleThreadExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-action-worker");
          t.setDaemon(true);
          return t;
        });
    this.audioStateExecutor =
        Executors.newSingleThreadExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-audio-state");
          t.setDaemon(true);
          return t;
        });
  }

  public void setDriveWatcher(DriveWatcher driveWatcher) {
    this.driveWatcher = driveWatcher;
  }

  public boolean isAutoDeployPaused() {
    return autoDeployPaused.get();
  }

  public void setAutoDeployPaused(boolean paused) {
    if (autoDeployPaused.getAndSet(paused) != paused) {
      appendLog(
          "INFO", paused ? "Drive auto-deploy paused by user." : "Drive auto-deploy resumed.");
      emitStatus();
    }
  }

  public String robotPlatform() {
    return robot.controllerPlatform();
  }

  public String activeHost() {
    return robot.activeHost();
  }

  public Path logFile() {
    return logFile;
  }

  /** Computes the displayed tray icon state without leaving a disconnected robot stuck Red. */
  public static TrayStatus computeTrayStatus(
      boolean ntConnected, boolean displayedEnabled, boolean displayedFms, boolean busySyncing) {
    if (!ntConnected) {
      return busySyncing ? TrayStatus.SYNCING : TrayStatus.DISCONNECTED;
    }
    if (displayedEnabled || displayedFms) {
      return TrayStatus.ENABLED;
    }
    if (busySyncing) {
      return TrayStatus.SYNCING;
    }
    return TrayStatus.READY;
  }

  public TrayStatus currentStatus() {
    return computeTrayStatus(
        ntConnected.get(), displayedEnabled.get(), displayedFms.get(), busySyncing.get());
  }

  public boolean isBusySyncing() {
    return busySyncing.get();
  }

  /** Called exclusively from tasks serialized on the single action worker thread. */
  void setBusySyncing(boolean busy) {
    if (busySyncing.getAndSet(busy) != busy) {
      emitStatus();
    }
  }

  /** Periodic 1 Hz tick checking post-disable auto-pull readiness and queuing a Drive poll. */
  public void tick(long nowMs) {
    if (lockout.claimAutoLogPull(nowMs)) {
      submitAutoPull();
    }
    submitDrivePollIfIdle(nowMs);
  }

  /** Submits an arbitrary action onto the single serialized robot-action worker. */
  public Future<?> submit(Runnable action) {
    Objects.requireNonNull(action, "action must not be null");
    return actionExecutor.submit(action);
  }

  /** Handles live NT4 control-word updates without blocking the NT4 WebSocket reader thread. */
  public void onNt4StateUpdate(boolean enabled, boolean fms, String host, long nowMs) {
    robot.preferHost(host);
    audioStateExecutor.execute(() -> audio.onRobotStateChanged(enabled, nowMs));
    ntConnected.set(true);
    displayedEnabled.set(enabled);
    displayedFms.set(fms);
    emitStatus();
  }

  /** Handles NT4 connect/disconnect transitions, keeping SSH activeHost synchronized. */
  public void onNt4ConnectionChanged(boolean connected, String connectedHost) {
    ntConnected.set(connected);
    DriveWatcher dw = driveWatcher;
    if (connected) {
      robot.preferHost(connectedHost);
      if (dw != null) {
        dw.onRobotConnected();
      }
    } else {
      if (dw != null) {
        dw.onRobotDisconnected();
      }
      displayedEnabled.set(false);
      displayedFms.set(false);
      long disconnectNowMs = clockMs.getAsLong();
      audioStateExecutor.execute(() -> {
        if (audio.isRecording()) {
          audio.onRobotStateChanged(false, disconnectNowMs);
        }
      });
    }
    emitStatus();
  }

  public Future<?> submitAutoPull() {
    return actionExecutor.submit(() -> {
      try {
        while (audio.isRecording()
            && audio.isMicAvailable()
            && audio.remainingPostDisableMs(clockMs.getAsLong()) > 0L) {
          if (lockout.isEnabled() || lockout.isFmsAttached()) {
            appendLog("WARN", "Aborted post-disable debrief wait: robot re-enabled");
            return;
          }
          Thread.sleep(200L);
        }
        if (lockout.isEnabled() || lockout.isFmsAttached()) {
          appendLog("WARN", "Aborted auto-pull: robot re-enabled");
          return;
        }
        setBusySyncing(true);
        try {
          long pullNow = clockMs.getAsLong();
          PullOptions opts =
              new PullOptions(
                  "auto_" + pullNow,
                  null,
                  "",
                  "",
                  dsLogDir,
                  logsDir,
                  null,
                  null,
                  pullNow,
                  true,
                  true,
                  false);
          CompletedRunBundle bundle = pullPipeline.pullRun(opts, robot);
          if (bundle != null && bundle.zipArchive() != null) {
            notify.notify(
                "INFO",
                "FluxTray Auto-Pull Complete",
                "Saved " + bundle.zipArchive().getFileName() + " to " + logsDir);
          }
        } finally {
          setBusySyncing(false);
        }
      } catch (Exception ex) {
        notify.notify("ERROR", "FluxTray Auto-Pull Failed", ex.getMessage());
      }
    });
  }

  public Future<?> submitDrivePollIfIdle() {
    return submitDrivePollIfIdle(clockMs.getAsLong());
  }

  public Future<?> submitDrivePollIfIdle(long nowMs) {
    DriveWatcher dw = driveWatcher;
    if (dw == null || autoDeployPaused.get() || lockout.isEnabled() || lockout.isFmsAttached()) {
      return null;
    }
    if (!drivePollQueued.compareAndSet(false, true)) {
      return null;
    }
    return actionExecutor.submit(() -> {
      try {
        if (lockout.isEnabled() || lockout.isFmsAttached()) {
          return;
        }
        PollOutcome outcome = dw.pollOnce(nowMs);
        lastDrivePollErrorMsg = null;
        if (outcome.action() != DriveWatcher.ActionType.NONE) {
          appendLog("INFO", "DriveWatcher " + outcome.action() + ": " + outcome.summary());
        }
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        if (!msg.equals(lastDrivePollErrorMsg)) {
          lastDrivePollErrorMsg = msg;
          notify.notify("ERROR", "FluxTray Drive Sync Error", msg);
        }
      } finally {
        drivePollQueued.set(false);
      }
    });
  }

  public Future<?> submitManualPull() {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        long nowMs = clockMs.getAsLong();
        PullOptions opts =
            new PullOptions(
                "manual_" + nowMs,
                null,
                "",
                "",
                dsLogDir,
                logsDir,
                null,
                null,
                nowMs,
                false,
                false,
                false);
        CompletedRunBundle bundle = pullPipeline.pullRun(opts, robot);
        if (bundle != null && bundle.zipArchive() != null) {
          notify.notify(
              "INFO", "FluxTray Pull Complete", "Saved " + bundle.zipArchive().getFileName());
        }
      } catch (Exception ex) {
        notify.notify("ERROR", "Pull Logs Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitRobotStatusCheck() {
    return submitRobotStatusCheck(null);
  }

  public Future<?> submitRobotStatusCheck(Consumer<PackageDeployer.RobotCodeStatus> onResult) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        PackageDeployer.RobotCodeStatus status = PackageDeployer.inspectRobotCode(robot);
        String level =
            (status.generation() == PackageDeployer.CodeGeneration.LEGACY_OR_NON_FLUX
                    || status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE)
                ? "WARN"
                : "INFO";
        notify.notify(level, "Robot Code Status", status.summary());
        if (onResult != null) {
          onResult.accept(status);
        }
      } catch (Exception ex) {
        notify.notify("ERROR", "Robot Code Check Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitDeployPackage(
      Path fluxPkgZip, boolean forceOverwriteOtherLaptop, Consumer<String> onOverwriteGuard) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "predeploy", "Pre-Deploy Log Pull Skipped", "Deploy Package");
        PackageDeployer.DeployStamp stamp =
            deployer.deployPackage(fluxPkgZip, robot, forceOverwriteOtherLaptop);
        String suffix = formatLogSuffix(preLogs);
        String cfgWarn = deployer.getLastDeployConfigWarning();
        if (cfgWarn != null && !cfgWarn.isBlank()) {
          notify.notify("WARN", "FluxTray Deploy Config Warning", cfgWarn + suffix);
        } else {
          notify.notify(
              "INFO",
              "FluxTray Deploy Complete",
              "Deployed "
                  + stamp.packageName()
                  + " ["
                  + stamp.channel()
                  + "] git="
                  + stamp.gitSha()
                  + " and restarted robot"
                  + suffix
                  + ".");
        }
      } catch (IllegalStateException ex) {
        String msg = ex.getMessage();
        if (!forceOverwriteOtherLaptop
            && onOverwriteGuard != null
            && msg != null
            && msg.startsWith("OVERWRITE GUARD:")) {
          onOverwriteGuard.accept(msg);
        } else {
          notify.notify("ERROR", "Deploy Package Failed", msg);
        }
      } catch (Exception ex) {
        notify.notify("ERROR", "Deploy Package Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitPushConfigs(Path configDir, FluxFig.Mode mode) {
    FluxFig.Mode effective = mode != null ? mode : FluxFig.Mode.PRODUCTION;
    return runGuardedMutation(
        "prepush",
        "Pre-Push Log Pull Skipped",
        "Push Configs",
        "FluxTray Configs Pushed",
        "Push Configs Failed",
        false,
        () -> {
          String sha = configSwitcher.pushFluxFigConfigs(configDir, null, effective, robot);
          return "Pushed configs (sha=" + sha + ", mode=" + effective + ") and restarted robot";
        });
  }

  public Future<?> submitSwitchProfileOverlay(String profileOverlay, FluxFig.Mode mode) {
    FluxFig.Mode effective = mode != null ? mode : FluxFig.Mode.PRODUCTION;
    return runGuardedMutation(
        "preswitch",
        "Pre-Switch Log Pull Skipped",
        "Switch Profile Overlay",
        "FluxTray Profile Switched",
        "Switch Profile Failed",
        false,
        () -> {
          FluxFig.ActiveProfileDirective dir =
              configSwitcher.switchActiveMode(profileOverlay, effective, null, robot);
          return "Switched to " + dir.profile() + " (" + dir.mode() + ") and restarted robot";
        });
  }

  public Future<?> submitPromoteTuning(Path targetConfigsDir, String author, String notes) {
    return runGuardedMutation(
        "prepromote",
        "Pre-Promote Log Pull Skipped",
        "Save Live Tuning",
        "FluxTray Tuning Promoted",
        "Save Live Tuning Failed",
        false,
        () -> {
          FluxFig.ReleaseEntry entry =
              configSwitcher.promoteRemoteTuningSnapshot(targetConfigsDir, author, notes, robot);
          return "Saved "
              + entry.version()
              + " (sha="
              + entry.configSha256()
              + ") and restarted robot";
        });
  }

  public Future<?> submitRollbackToSlot(int slot) {
    return runGuardedMutation(
        "prerollback",
        "Pre-Rollback Log Pull Skipped",
        "Rollback Slot " + slot,
        "FluxTray Rollback Complete",
        "Rollback Failed",
        false,
        () -> {
          deployer.rollbackToSlot(slot, robot);
          return "Rolled back to slot " + slot + " (previous saved to slot 1) and restarted robot";
        });
  }

  public Future<?> submitRefreshRollbackSlots(
      Consumer<List<PackageDeployer.RollbackSlotInfo>> onLoaded, Consumer<String> onError) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        List<PackageDeployer.RollbackSlotInfo> slots = PackageDeployer.listRollbackSlots(robot);
        if (onLoaded != null) {
          onLoaded.accept(slots);
        }
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        appendLog("WARN", "Refresh rollback slots failed: " + msg);
        if (onError != null) {
          onError.accept(msg);
        }
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitRefreshProfileOverlays(
      Consumer<List<String>> onLoaded, Consumer<String> onError) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        List<String> overlays = configSwitcher.listRemoteProfileOverlays(robot);
        if (onLoaded != null) {
          onLoaded.accept(overlays);
        }
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        appendLog("WARN", "Refresh profile overlays failed: " + msg);
        if (onError != null) {
          onError.accept(msg);
        }
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitManualRestoreStable() {
    return runGuardedMutation(
        "prerestore",
        "Pre-Restore Log Pull Skipped",
        "Restore STABLE",
        "FluxTray Restore STABLE",
        "Restore STABLE Failed",
        true,
        () -> {
          deployer.restoreStable(robot);
          return "Restored prev_stable.jar + deploy/ and restarted robot";
        });
  }

  public Future<?> submitSwitchToStableConfig() {
    return runGuardedMutation(
        "preswitch",
        "Pre-Switch Log Pull Skipped",
        "Switch Config (STABLE)",
        "FluxTray Config Switched",
        "Switch Config Failed",
        false,
        () -> {
          ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToStableConfig(robot);
          return "Switched "
              + res.robotId()
              + " to STABLE (sha="
              + res.configSha256()
              + ") and restarted robot";
        });
  }

  public Future<?> submitSwitchToPreset(Path presetCsv, FluxFig.Mode mode) {
    return runGuardedMutation(
        "preswitch",
        "Pre-Switch Log Pull Skipped",
        "Switch Config preset",
        "FluxTray Preset Active",
        "Switch Config Failed",
        false,
        () -> {
          ConfigSwitcher.ConfigSwitchResult res =
              configSwitcher.switchToBehavioralPreset(presetCsv, mode, robot);
          return "Switched "
              + res.robotId()
              + " to "
              + res.preset()
              + " ["
              + res.channel()
              + "] (sha="
              + res.configSha256()
              + ") and restarted robot";
        });
  }

  public Future<?> submitSwitchToLiveTuning() {
    return runGuardedMutation(
        "preswitch",
        "Pre-Switch Log Pull Skipped",
        "Live Tuning",
        "FluxTray Live Tuning Enabled",
        "Live Tuning Switch Failed",
        false,
        () -> {
          ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToLiveTuning(robot);
          return "Switched "
              + res.robotId()
              + " to Live Tuning ("
              + res.preset()
              + ") ["
              + res.channel()
              + "] and restarted robot";
        });
  }

  public Future<?> submitUpdateCheckIfIdle(
      GitHubReleaseUpdater updater,
      Path runningJar,
      List<String> relaunchArgs,
      boolean preferJavaw,
      Runnable onRestartScheduled) {
    if (updater == null
        || runningJar == null
        || lockout.isEnabled()
        || lockout.isFmsAttached()
        || audio.isRecording()
        || isBusySyncing()) {
      return null;
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      return null;
    }
    return actionExecutor.submit(() -> {
      try {
        if (lockout.isEnabled() || lockout.isFmsAttached() || audio.isRecording()) {
          return;
        }
        var outcome =
            updater.checkAndStageUpdate(
                runningJar,
                relaunchArgs,
                preferJavaw,
                () -> !lockout.isEnabled() && !lockout.isFmsAttached() && !audio.isRecording());
        if (outcome.stagedForRestart()) {
          notify.notify(
              "INFO",
              "FluxTray Updating to " + outcome.latestVersion(),
              "Verified GitHub Release " + outcome.latestVersion() + "; restarting tray agent.");
          if (onRestartScheduled != null) {
            onRestartScheduled.run();
          }
        }
      } catch (Exception ex) {
        appendLog("INFO", "Auto-update check skipped: " + ex.getMessage());
      } finally {
        updateCheckQueued.set(false);
      }
    });
  }

  @Override
  public void close() {
    audioStateExecutor.shutdownNow();
    actionExecutor.shutdownNow();
  }

  @FunctionalInterface
  private interface MutationAction {
    String execute() throws Exception;
  }

  private Future<?> runGuardedMutation(
      String runPrefix,
      String warnTitle,
      String actionLabel,
      String okTitle,
      String failTitle,
      boolean allowRecoveryContinue,
      MutationAction action) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(runPrefix, warnTitle, actionLabel, allowRecoveryContinue);
        String message = action.execute();
        notify.notify("INFO", okTitle, message + formatLogSuffix(preLogs) + ".");
      } catch (Exception ex) {
        notify.notify("ERROR", failTitle, ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  private static String formatLogSuffix(CompletedRunBundle preLogs) {
    return (preLogs != null && preLogs.zipArchive() != null)
        ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
        : "";
  }

  private CompletedRunBundle pullPendingLogsBeforeMutation(
      String runPrefix, String warnTitle, String actionLabel) {
    return pullPendingLogsBeforeMutation(runPrefix, warnTitle, actionLabel, false);
  }

  private CompletedRunBundle pullPendingLogsBeforeMutation(
      String runPrefix, String warnTitle, String actionLabel, boolean allowRecoveryContinue) {
    long nowMs = clockMs.getAsLong();
    try {
      PullOptions opts =
          new PullOptions(
              runPrefix + "_" + nowMs,
              null,
              "",
              "",
              dsLogDir,
              logsDir,
              null,
              null,
              nowMs,
              false,
              true,
              true);
      return pullPipeline.pullRun(opts, robot);
    } catch (IllegalStateException lockoutEx) {
      String msg = lockoutEx.getMessage();
      String msgUpper = msg != null ? msg.toUpperCase(Locale.ROOT) : "";
      boolean isEnabledOrFmsLockout =
          lockout.isEnabled()
              || lockout.isFmsAttached()
              || (msgUpper.contains("LOCKOUT")
                  && (msgUpper.contains("ENABLED") || msgUpper.contains("FMS")));
      boolean isAnyLockout = isEnabledOrFmsLockout || msgUpper.contains("LOCKOUT");
      if (isEnabledOrFmsLockout || (!allowRecoveryContinue && isAnyLockout)) {
        throw lockoutEx;
      }
      notify.notify(
          "WARN", warnTitle, "Continuing " + actionLabel + " after log pull error: " + msg);
      return null;
    } catch (Exception pullEx) {
      notify.notify(
          "WARN",
          warnTitle,
          "Continuing " + actionLabel + " after log pull error: " + pullEx.getMessage());
      return null;
    }
  }

  private void emitStatus() {
    statusSink.onStatusChanged(currentStatus(), robot.activeHost());
  }

  private void appendLog(String level, String message) {
    FluxTrayMain.appendTrayLog(logFile, level, message);
  }
}
