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
    if (dw == null || lockout.isEnabled() || lockout.isFmsAttached()) {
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
    return actionExecutor.submit(() -> {
      try {
        PackageDeployer.RobotCodeStatus status = PackageDeployer.inspectRobotCode(robot);
        String level =
            (status.generation() == PackageDeployer.CodeGeneration.LEGACY_OR_NON_FLUX
                    || status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE)
                ? "WARN"
                : "INFO";
        notify.notify(level, "Robot Code Status", status.summary());
      } catch (Exception ex) {
        notify.notify("ERROR", "Robot Code Check Failed", ex.getMessage());
      }
    });
  }

  public Future<?> submitManualRestoreStable() {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "prerestore", "Pre-Restore Log Pull Skipped", "Restore STABLE", true);
        deployer.restoreStable(robot);
        String suffix =
            (preLogs != null && preLogs.zipArchive() != null)
                ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
                : "";
        notify.notify(
            "INFO",
            "FluxTray Restore STABLE",
            "Restored prev_stable.jar + deploy/ and restarted robot" + suffix + ".");
      } catch (Exception ex) {
        notify.notify("ERROR", "Restore STABLE Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitSwitchToStableConfig() {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "preswitch", "Pre-Switch Log Pull Skipped", "Switch Config (STABLE)");
        ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToStableConfig(robot);
        String suffix =
            (preLogs != null && preLogs.zipArchive() != null)
                ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
                : "";
        notify.notify(
            "INFO",
            "FluxTray Config Switched",
            "Switched "
                + res.robotId()
                + " to STABLE (sha="
                + res.configSha256()
                + ") and restarted robot"
                + suffix
                + ".");
      } catch (Exception ex) {
        notify.notify("ERROR", "Switch Config Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitSwitchToPreset(Path presetCsv, FluxFig.Mode mode) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "preswitch", "Pre-Switch Log Pull Skipped", "Switch Config preset");
        ConfigSwitcher.ConfigSwitchResult res =
            configSwitcher.switchToBehavioralPreset(presetCsv, mode, robot);
        String suffix =
            (preLogs != null && preLogs.zipArchive() != null)
                ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
                : "";
        notify.notify(
            "INFO",
            "FluxTray Preset Active",
            "Switched "
                + res.robotId()
                + " to "
                + res.preset()
                + " ["
                + res.channel()
                + "] (sha="
                + res.configSha256()
                + ") and restarted robot"
                + suffix
                + ".");
      } catch (Exception ex) {
        notify.notify("ERROR", "Switch Config Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
    });
  }

  public Future<?> submitSwitchToLiveTuning() {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "preswitch", "Pre-Switch Log Pull Skipped", "Live Tuning");
        ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToLiveTuning(robot);
        String suffix =
            (preLogs != null && preLogs.zipArchive() != null)
                ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
                : "";
        notify.notify(
            "INFO",
            "FluxTray Live Tuning Enabled",
            "Switched "
                + res.robotId()
                + " to Live Tuning ("
                + res.preset()
                + ") ["
                + res.channel()
                + "] and restarted robot"
                + suffix
                + ".");
      } catch (Exception ex) {
        notify.notify("ERROR", "Live Tuning Switch Failed", ex.getMessage());
      } finally {
        setBusySyncing(false);
      }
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
