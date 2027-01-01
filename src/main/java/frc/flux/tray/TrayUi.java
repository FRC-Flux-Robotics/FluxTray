package frc.flux.tray;

import frc.flux.tray.TrayController.TrayStatus;
import frc.lib.fluxfig.FluxFig;
import java.awt.AWTException;
import java.awt.CheckboxMenuItem;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.Menu;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.event.ItemEvent;
import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Desktop AWT SystemTray presentation adapter (status icon rendering, popup menu, toast
 * notifications, and single-instance OS file lock) delegating all robot logic to {@link
 * TrayController}.
 */
public final class TrayUi {

  private TrayUi() {}

  /**
   * Renders a 16x16 color-coded status icon (Green Connected · Disabled / Red Enabled or FMS /
   * Amber Saving or Stale / Gray Disconnected).
   */
  public static BufferedImage createStatusIcon(TrayStatus status) {
    BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = img.createGraphics();
    try {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setColor(new Color(status.rgb()));
      g.fillOval(1, 1, 14, 14);
      g.setColor(new Color(0x21, 0x20, 0x20));
      g.drawOval(1, 1, 13, 13);
      g.setColor(Color.WHITE);
      g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 10));
      g.drawString("F", 5, 12);
    } finally {
      g.dispose();
    }
    return img;
  }

  static void runOnEdt(Runnable action) {
    if (GraphicsEnvironment.isHeadless() || EventQueue.isDispatchThread()) {
      action.run();
    } else {
      EventQueue.invokeLater(action);
    }
  }

  static void removeTrayIconSynchronously(SystemTray tray, TrayIcon icon) {
    if (tray == null || icon == null) {
      return;
    }
    if (GraphicsEnvironment.isHeadless() || EventQueue.isDispatchThread()) {
      tray.remove(icon);
      return;
    }
    try {
      EventQueue.invokeAndWait(() -> tray.remove(icon));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (InvocationTargetException ignored) {
    }
  }

  /** Exclusive OS-level file lock preventing duplicate competing FluxTray tray daemons. */
  static final class SingleInstanceLock implements Closeable {
    public static final String LOCK_FILE_NAME = "fluxtray.lock";

    private final Path lockFile;
    private final FileChannel channel;
    private final FileLock lock;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private SingleInstanceLock(Path lockFile, FileChannel channel, FileLock lock) {
      this.lockFile = lockFile;
      this.channel = channel;
      this.lock = lock;
    }

    static Optional<SingleInstanceLock> tryAcquire(Path lockFile) throws IOException {
      if (lockFile.getParent() != null) {
        Files.createDirectories(lockFile.getParent());
      }
      FileChannel channel =
          FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      FileLock lock;
      try {
        lock = channel.tryLock();
      } catch (OverlappingFileLockException alreadyHeldInJvm) {
        channel.close();
        return Optional.empty();
      } catch (IOException | RuntimeException ex) {
        try {
          channel.close();
        } catch (IOException suppressed) {
          ex.addSuppressed(suppressed);
        }
        throw ex;
      }
      if (lock == null) {
        channel.close();
        return Optional.empty();
      }
      try {
        channel.truncate(0L);
        byte[] pidBytes =
            (ProcessHandle.current().pid() + System.lineSeparator())
                .getBytes(StandardCharsets.UTF_8);
        channel.write(ByteBuffer.wrap(pidBytes));
        channel.force(false);
      } catch (IOException ignored) {
      }
      return Optional.of(new SingleInstanceLock(lockFile, channel, lock));
    }

    Path lockFile() {
      return lockFile;
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      try {
        if (lock.isValid()) {
          lock.release();
        }
      } catch (IOException ignored) {
      }
      try {
        channel.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static String nonBlankOption(
      FluxTrayCli.ParsedCommand cmd, String flag, String fallback) {
    String raw = cmd.optionOrNull(flag);
    return (raw != null && !raw.isBlank()) ? raw.trim() : fallback;
  }

  static int launch(FluxTrayCli.ParsedCommand cmd, String[] rawArgs, LongSupplier clockMs)
      throws AWTException {
    Path stateDir = FluxTrayMain.resolveStateDir(cmd);
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
      System.out.println(
          "FluxTray: Headless environment detected (SystemTray UI not supported on this display)."
              + " Use explicit CLI verbs such as --pull-logs or --help.");
      if (cmd.hasFlag("--open-setup")) {
        String reqId = cmd.optionOrNull("--setup-request-id");
        String attId = cmd.optionOrNull("--attempt-id");
        RobotSetupStateStore.writeSetupAck(
            stateDir,
            new RobotSetupStateStore.SetupAck(
                reqId != null ? reqId : "",
                attId != null ? attId : "",
                "FAILED",
                ProcessHandle.current().pid(),
                clockMs.getAsLong(),
                "SystemTray/GUI is not supported on this display."));
        return 1;
      }
      return 0;
    }

    Path hubDir = Path.of(nonBlankOption(cmd, "--hub", FluxTrayMain.resolveDefaultHubDirString()));
    Path codeDir =
        Path.of(
            nonBlankOption(
                cmd,
                "--code-dir",
                System.getProperty("flux.code.dir", hubDir.resolve("code").toString())));
    Path logsDir =
        Path.of(
            nonBlankOption(
                cmd,
                "--logs-dir",
                System.getProperty("flux.logs.dir", hubDir.resolve("logs").toString())));
    Path dsLogDir = Path.of(cmd.optionOrDefault("--ds-logs", FluxTrayMain.DEFAULT_DS_LOGS_DIR));
    Path logFile =
        Path.of(cmd.optionOrDefault("--log-file", stateDir.resolve("fluxtray.log").toString()));
    Path lockFile = stateDir.resolve(SingleInstanceLock.LOCK_FILE_NAME);

    SingleInstanceLock instanceLock;
    try {
      Optional<SingleInstanceLock> acquired = SingleInstanceLock.tryAcquire(lockFile);
      if (acquired.isEmpty()) {
        if (cmd.hasFlag("--open-setup")) {
          RobotSetupStateStore.SetupRequest fwd =
              new RobotSetupStateStore.SetupRequest(
                  cmd.optionOrDefault("--setup-request-id", ""),
                  cmd.optionOrDefault("--attempt-id", ""),
                  cmd.optionOrDefault("--robot", ""),
                  cmd.optionOrDefault("--host", ""),
                  clockMs.getAsLong());
          try {
            RobotSetupStateStore.writeSetupRequest(stateDir, fwd);
          } catch (IOException fwdEx) {
            RobotSetupStateStore.writeSetupAck(
                stateDir,
                new RobotSetupStateStore.SetupAck(
                    fwd.requestId(),
                    fwd.attemptId(),
                    "FAILED",
                    ProcessHandle.current().pid(),
                    clockMs.getAsLong(),
                    "Could not forward open-setup request: " + fwdEx.getMessage()));
            String errMsg =
                "Another FluxTray instance is running and open-setup request could not be written: "
                    + fwdEx.getMessage();
            FluxTrayMain.appendTrayLog(logFile, "ERROR", errMsg);
            System.err.println("FluxTray ERROR: " + errMsg);
            return 1;
          }
        }
        String msg =
            "Another FluxTray instance is already running (lock held: " + lockFile + "); exiting.";
        FluxTrayMain.appendTrayLog(logFile, "WARN", msg);
        System.err.println("FluxTray: " + msg);
        return 0;
      }
      instanceLock = acquired.get();
    } catch (IOException lockEx) {
      String msg =
          "Failed to acquire single-instance lock " + lockFile + ": " + lockEx.getMessage();
      FluxTrayMain.appendTrayLog(logFile, "ERROR", msg);
      System.err.println("FluxTray: " + msg);
      if (cmd.hasFlag("--open-setup")) {
        RobotSetupStateStore.writeSetupAck(
            stateDir,
            new RobotSetupStateStore.SetupAck(
                cmd.optionOrDefault("--setup-request-id", ""),
                cmd.optionOrDefault("--attempt-id", ""),
                "FAILED",
                ProcessHandle.current().pid(),
                clockMs.getAsLong(),
                msg));
        return 1;
      }
      return 0;
    }

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = FluxTrayMain.buildRobotFileOps(cmd, lockout, clockMs);
    PackageDeployer deployer =
        new PackageDeployer(lockout, FluxTrayMain.resolveLaptopId(cmd), clockMs);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(clockMs);

    SystemTray tray = SystemTray.getSystemTray();
    Image iconDisconnected = createStatusIcon(TrayStatus.DISCONNECTED);
    Image iconReady = createStatusIcon(TrayStatus.READY);
    Image iconEnabled = createStatusIcon(TrayStatus.ENABLED);
    Image iconFms = createStatusIcon(TrayStatus.FMS_CONNECTED);
    Image iconStale = createStatusIcon(TrayStatus.STALE);
    Image iconSyncing = createStatusIcon(TrayStatus.SYNCING);
    PopupMenu menu = new PopupMenu(TrayLabels.MENU_ROOT_TITLE);
    TrayIcon icon =
        new TrayIcon(iconDisconnected, "FLUX 10413 — " + TrayStatus.DISCONNECTED.label(), menu);
    icon.setImageAutoSize(true);

    DriveWatcher.NotificationSink notify =
        (level, title, message) -> {
          FluxTrayMain.appendTrayLog(logFile, level, title + ": " + message);
          TrayIcon.MessageType type =
              "ERROR".equalsIgnoreCase(level)
                  ? TrayIcon.MessageType.ERROR
                  : ("WARN".equalsIgnoreCase(level)
                      ? TrayIcon.MessageType.WARNING
                      : TrayIcon.MessageType.INFO);
          runOnEdt(() -> icon.displayMessage(title, message, type));
        };

    RunPullPipeline pullPipeline =
        new RunPullPipeline(
            hubDir, stateDir, lockout, audio, clockMs, ZoneId.systemDefault(), notify);

    AtomicBoolean autoDeployPaused = new AtomicBoolean(false);
    AtomicReference<TrayController> controllerRef = new AtomicReference<>();
    AtomicReference<RobotStatusWindow> windowRef = new AtomicReference<>();
    MenuItem applyStagedItem = new MenuItem(TrayLabels.ITEM_REVIEW_STAGED_UPDATE);
    applyStagedItem.setEnabled(false);
    MenuItem syncPendingItem = new MenuItem(TrayLabels.ITEM_SYNC_PENDING_FMS);
    AtomicReference<String> lastSyncLabel = new AtomicReference<>(syncPendingItem.getLabel());
    AtomicReference<String> lastStagedLabel = new AtomicReference<>(applyStagedItem.getLabel());
    TrayController.StatusSink statusSink =
        (status, host) -> {
          Image target =
              switch (status) {
                case READY -> iconReady;
                case ENABLED -> iconEnabled;
                case FMS_CONNECTED -> iconFms;
                case STALE -> iconStale;
                case SYNCING -> iconSyncing;
                case DISCONNECTED -> iconDisconnected;
              };
          TrayController ctrl = controllerRef.get();
          int pendingFms = ctrl != null ? ctrl.pendingFmsRunCount() : 0;
          DriveWatcher.StagedChange staged = ctrl != null ? ctrl.stagedChange() : null;
          String hubTag =
              (hubDir != null
                      && hubDir.getFileName() != null
                      && !RunPullPipeline.DEFAULT_HUB_DIR_NAME.equalsIgnoreCase(
                          hubDir.getFileName().toString()))
                  ? " [Hub: " + hubDir.getFileName() + "]"
                  : "";
          String pausedTag = autoDeployPaused.get() ? " [Updates Paused]" : "";
          String pendingTag = pendingFms > 0 ? " [" + pendingFms + " Pending FMS]" : "";
          String stagedTag = staged != null ? " [Update Staged]" : "";
          String tooltip =
              "FLUX 10413"
                  + hubTag
                  + " — "
                  + status.label()
                  + " ("
                  + host
                  + ")"
                  + pausedTag
                  + pendingTag
                  + stagedTag;
          String syncLabel =
              pendingFms > 0
                  ? TrayLabels.ITEM_SYNC_PENDING_FMS + " (" + pendingFms + ")"
                  : TrayLabels.ITEM_SYNC_PENDING_FMS;
          String stagedLabel =
              staged != null
                  ? "Review & Apply Staged (" + truncate(staged.sourceName()) + ")..."
                  : TrayLabels.ITEM_REVIEW_STAGED_UPDATE;
          boolean labelChanged = !syncLabel.equals(lastSyncLabel.getAndSet(syncLabel));
          boolean stagedLabelChanged = !stagedLabel.equals(lastStagedLabel.getAndSet(stagedLabel));
          boolean hasStaged = staged != null;
          long now = clockMs.getAsLong();
          runOnEdt(() -> {
            icon.setImage(target);
            icon.setToolTip(tooltip);
            if (labelChanged) {
              syncPendingItem.setLabel(syncLabel);
            }
            if (stagedLabelChanged) {
              applyStagedItem.setLabel(stagedLabel);
            }
            applyStagedItem.setEnabled(hasStaged);
            RobotStatusWindow win = windowRef.get();
            if (win != null && win.isVisible()) {
              win.refreshNow(now);
            }
          });
        };

    TrayController controller =
        new TrayController(
            robot,
            deployer,
            pullPipeline,
            audio,
            lockout,
            dsLogDir,
            logsDir,
            logFile,
            clockMs,
            notify,
            statusSink);
    controllerRef.set(controller);
    try {
      Path safeReportsDir = ProblemReportStore.resolveSafeTeamReportsDir(hubDir, logsDir, codeDir);
      controller.configureProblemReportTarget(safeReportsDir, codeDir);
    } catch (IllegalArgumentException cfgEx) {
      notify.notify("WARN", "Problem Reports Folder", cfgEx.getMessage());
    }
    List<AttemptJournal.AttemptRecord> recovered =
        controller.attemptJournal().reconcileInterruptedOnStartup();
    long curStartMs =
        ProcessHandle.current()
            .info()
            .startInstant()
            .map(java.time.Instant::toEpochMilli)
            .orElse(0L);
    controller
        .setupStore()
        .reconcileInterruptedOnStartup(null, ProcessHandle.current().pid(), curStartMs);
    if (!recovered.isEmpty()) {
      notify.notify(
          "WARN",
          "Interrupted Attempt Recorded",
          recovered.size()
              + " prior attempt(s) ended before finishing and were saved as INTERRUPTED (not"
              + " resumed).");
    }
    if (controller.pendingFmsRunCount() > 0) {
      statusSink.onStatusChanged(controller.currentStatus(), controller.activeHost());
    }

    DriveWatcher driveWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsLogDir,
            robot,
            deployer,
            pullPipeline,
            lockout,
            controller::recordBackgroundAlert,
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            controller::setBusySyncing);
    if (cmd.hasFlag("--supervised-auto-apply")) {
      driveWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    }
    controller.setDriveWatcher(driveWatcher);

    Nt4RobotStateClient ntClient =
        new Nt4RobotStateClient(
            robot.candidateHosts(),
            Nt4RobotStateClient.DEFAULT_NT4_PORT,
            lockout,
            (enabled, fms, controlWord, host, nowMs) ->
                controller.onNt4StateUpdate(enabled, fms, host, nowMs),
            clockMs,
            Nt4RobotStateClient.DEFAULT_PING_INTERVAL_MS,
            Nt4RobotStateClient.DEFAULT_IDLE_TIMEOUT_MS,
            Nt4RobotStateClient.DEFAULT_RECONNECT_BACKOFF_MS,
            !robot.isAllowMissingHeartbeat());
    ntClient.setConnectionChangeListener(
        () -> controller.onNt4ConnectionChanged(ntClient.isConnected(), ntClient.connectedHost()));
    ntClient.setActivityListener(controller::onNt4Activity);
    ntClient.start();

    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  ntClient.close();
                  controller.close();
                  audio.close();
                  instanceLock.close();
                },
                "fluxtray-shutdown-cleanup"));

    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-watch-scheduler");
          t.setDaemon(true);
          return t;
        });

    Runnable confirmRestore =
        () ->
            runOnEdt(() -> {
              if (TrayDialogs.confirmAction(
                  TrayLabels.DIALOG_RESTORE_FULL_TITLE,
                  "FULL RESTORE: Replace BOTH robot code (prev_stable.jar) AND driving settings"
                      + " (deploy/configs), then restart robot code (~30-60 s)?\n\n"
                      + "To reset driving settings only while keeping current robot code, cancel"
                      + " and choose 'Reset Settings to STABLE'.\n\n"
                      + "Pending logs are backed up first. If backup fails during crash recovery,"
                      + " restore continues with an evidence warning. Enabled/FMS lockouts stay"
                      + " active.",
                  true)) {
                controller.submitManualRestoreStable();
              }
            });
    Runnable confirmResetSettings =
        () ->
            runOnEdt(() -> {
              ConfigSwitcher.DrivingSettingsSnapshot cur =
                  controller.liveStatusSnapshot(clockMs.getAsLong()).drivingSettings();
              if (TrayDialogs.confirmAction(
                  TrayLabels.DIALOG_RESET_SETTINGS_TITLE,
                  ConfigSwitcher.previewSettingsReset(cur),
                  false)) {
                controller.submitSwitchToStableConfig();
              }
            });
    Path runningJarPath = ReleaseVersionHelper.resolveRunningJarPath().orElse(null);
    CheckboxMenuItem pauseItem = new CheckboxMenuItem(TrayLabels.ITEM_PAUSE_UPDATES, false);
    java.util.function.Consumer<Boolean> setAutoDeployPausedUi =
        paused -> {
          autoDeployPaused.set(paused);
          pauseItem.setState(paused);
        };
    Path defaultBrowseDir =
        (runningJarPath != null && runningJarPath.getParent() != null)
            ? runningJarPath.getParent()
            : hubDir;
    AtomicReference<RobotSetupDialog> setupDialogRef = new AtomicReference<>();
    String initialSetupRobot = cmd.optionOrNull("--robot");
    String initialSetupHost = cmd.optionOrNull("--host");
    java.util.function.Consumer<RobotSetupStateStore.SetupRequest> openSetupWithRequest =
        req ->
            runOnEdt(() -> {
              String reqId = req != null ? req.requestId() : "";
              String attId = req != null ? req.attemptId() : "";
              String reqRobot =
                  (req != null && !req.robotId().isBlank()) ? req.robotId() : initialSetupRobot;
              String reqHost =
                  (req != null && !req.host().isBlank()) ? req.host() : initialSetupHost;
              try {
                RobotSetupDialog existing = setupDialogRef.get();
                boolean busy = false;
                boolean opened = false;
                if (existing != null && existing.isOpen()) {
                  if (existing.isBusy() || !existing.setActiveRequest(reqRobot, reqHost, attId)) {
                    busy = true;
                  } else {
                    existing.showAndPauseAutoDeploy();
                    opened = existing.isOpen();
                  }
                } else {
                  Path defaultStable = findDefaultStablePackage(defaultBrowseDir, hubDir);
                  RobotSetupDialog created =
                      new RobotSetupDialog(
                          controller,
                          runningJarPath,
                          stateDir,
                          defaultStable,
                          defaultBrowseDir,
                          reqRobot,
                          reqHost,
                          attId,
                          setAutoDeployPausedUi,
                          controller::recordUserAlert,
                          () ->
                              launchGetReadyFromTray(
                                  runningJarPath,
                                  (runningJarPath != null && runningJarPath.getParent() != null)
                                      ? runningJarPath.toAbsolutePath().getParent()
                                      : null,
                                  stateDir,
                                  hubDir,
                                  deployer.laptopId(),
                                  controller));
                  setupDialogRef.set(created);
                  created.showAndPauseAutoDeploy();
                  opened = created.isOpen();
                }
                if (!reqId.isBlank()) {
                  RobotSetupStateStore.writeSetupAck(
                      stateDir,
                      RobotSetupStateStore.resolveOpenSetupAck(
                          reqId,
                          attId,
                          busy,
                          opened,
                          ProcessHandle.current().pid(),
                          clockMs.getAsLong()));
                }
              } catch (RuntimeException ex) {
                if (!reqId.isBlank()) {
                  RobotSetupStateStore.writeSetupAck(
                      stateDir,
                      new RobotSetupStateStore.SetupAck(
                          reqId,
                          attId,
                          "FAILED",
                          ProcessHandle.current().pid(),
                          clockMs.getAsLong(),
                          ex.getMessage() != null ? ex.getMessage() : ex.toString()));
                }
                controller.recordUserAlert(
                    "ERROR",
                    "Initialize Robot Failed",
                    "Could not open wizard: " + ex.getMessage());
              }
            });
    Runnable openSetupDialog = () -> openSetupWithRequest.accept(null);
    Path installDir =
        (runningJarPath != null && runningJarPath.getParent() != null)
            ? runningJarPath.toAbsolutePath().getParent()
            : null;
    Runnable openGetReady =
        () ->
            runOnEdt(() ->
                launchGetReadyFromTray(
                    runningJarPath, installDir, stateDir, hubDir, deployer.laptopId(), controller));
    Runnable openCheckLaptop =
        () ->
            runOnEdt(() -> {
              var found =
                  TrayBootstrapConsole.findLaptopCheckLauncher(runningJarPath, hubDir, false);
              if (TrayBootstrapConsole.isWindows() && found.isPresent()) {
                try {
                  TrayBootstrapConsole.launchLaptopCheckInWindowsConsole(
                      found.get(),
                      "--init-repair",
                      installDir,
                      stateDir,
                      hubDir,
                      deployer.laptopId());
                  return;
                } catch (Exception ex) {
                  controller.recordUserAlert(
                      "ERROR",
                      "Initialize/Repair Failed",
                      "Could not launch Initialize/Repair: " + ex.getMessage());
                }
              }
              String loc =
                  found.isPresent()
                      ? found.get().toString()
                      : "C:\\Flux10413\\" + TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME;
              TrayDialogs.showCopyableText(
                  "Check or Repair This Laptop",
                  "Double-click "
                      + TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME
                      + " (with setup-ct-laptop.ps1 in the same folder) and choose"
                      + " Initialize/Repair, or run:\n\n\""
                      + loc
                      + "\" --init-repair\n");
            });
    Runnable openProblemReport =
        () -> runOnEdt(() -> RobotStatusWindow.showProblemReportDialog(controller, hubDir));
    runOnEdt(() ->
        windowRef.set(
            new RobotStatusWindow(
                controller,
                logFile,
                confirmResetSettings,
                confirmRestore,
                openProblemReport,
                openSetupDialog,
                openCheckLaptop)));

    scheduler.scheduleWithFixedDelay(
        () -> {
          long now = clockMs.getAsLong();
          controller.tick(now);
          RobotStatusWindow win = windowRef.get();
          if (win != null && win.isVisible()) {
            runOnEdt(() -> win.refreshNow(now));
          }
        },
        1L,
        1L,
        TimeUnit.SECONDS);

    boolean autoUpdateEnabled = FluxTrayMain.isAutoUpdateEnabled(cmd);
    String updateRepo =
        cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
    GitHubReleaseUpdater releaseUpdater;
    try {
      releaseUpdater =
          new GitHubReleaseUpdater(updateRepo, ReleaseVersionHelper.detectCurrentVersion());
    } catch (IllegalArgumentException badRepo) {
      FluxTrayMain.appendTrayLog(logFile, "WARN", badRepo.getMessage());
      releaseUpdater = new GitHubReleaseUpdater();
    }
    List<String> relaunchArgs = stripOneShotTrayArgs(rawArgs);
    Runnable restartTrayForUpdate =
        () -> {
          try {
            try {
              ntClient.close();
            } catch (Throwable ignored) {
            }
            try {
              scheduler.shutdownNow();
            } catch (Throwable ignored) {
            }
            try {
              audio.close();
            } catch (Throwable ignored) {
            }
            // Non-blocking icon removal avoids deadlocking if the EDT holds a modal dialog.
            try {
              EventQueue.invokeLater(() -> {
                try {
                  tray.remove(icon);
                } catch (Throwable ignored) {
                }
              });
            } catch (Throwable ignored) {
            }
          } finally {
            try {
              instanceLock.close();
            } catch (Throwable ignored) {
            }
            Thread failsafe =
                new Thread(
                    () -> {
                      try {
                        Thread.sleep(5_000L);
                      } catch (InterruptedException ignored) {
                      }
                      Runtime.getRuntime().halt(0);
                    },
                    "fluxtray-exit-failsafe");
            failsafe.setDaemon(true);
            failsafe.start();
            System.exit(0);
          }
        };
    controller.configureLaptopUpdater(
        releaseUpdater,
        runningJarPath,
        relaunchArgs,
        true,
        autoUpdateEnabled,
        restartTrayForUpdate);
    if (autoUpdateEnabled && runningJarPath != null) {
      scheduler.scheduleWithFixedDelay(
          controller::submitCheckAndStageLaptopUpdateIfIdle,
          GitHubReleaseUpdater.DEFAULT_INITIAL_DELAY_SECONDS,
          TimeUnit.MINUTES.toSeconds(GitHubReleaseUpdater.DEFAULT_CHECK_INTERVAL_MINUTES),
          TimeUnit.SECONDS);
    }

    MenuItem getReadyItem = new MenuItem(TrayLabels.ITEM_GET_READY);
    MenuItem openRobotItem = new MenuItem(TrayLabels.ITEM_OPEN_ROBOT_WINDOW);
    MenuItem reportProblemItem = new MenuItem(TrayLabels.ITEM_REPORT_PROBLEM);
    MenuItem checkCodeItem = new MenuItem(TrayLabels.ITEM_CHECK_ROBOT_STATUS);
    MenuItem pullLogsItem = new MenuItem(TrayLabels.ITEM_PULL_LOGS_NOW);
    Menu codeMenu =
        buildCodeMenu(
            codeDir,
            hubDir,
            runningJarPath,
            controller,
            autoDeployPaused,
            pauseItem,
            cmd.hasFlag("--supervised-auto-apply"),
            confirmRestore,
            openSetupDialog,
            openCheckLaptop,
            notify);
    Menu configMenu = new Menu(TrayLabels.MENU_CONFIG);
    AtomicReference<List<String>> cachedOverlays = new AtomicReference<>(List.of());
    AtomicReference<String> cachedOverlaysEmpty = new AtomicReference<>("(Click Refresh Overlays)");
    populateSwitchConfigMenu(
        configMenu,
        cachedOverlays,
        cachedOverlaysEmpty,
        codeDir,
        controller,
        confirmResetSettings,
        clockMs);
    MenuItem restoreTopItem = new MenuItem(TrayLabels.ITEM_RESTORE_STABLE_FULL);
    MenuItem openLogItem = new MenuItem(TrayLabels.ITEM_OPEN_LOG);
    MenuItem exitItem = new MenuItem(TrayLabels.ITEM_EXIT);

    Runnable showRobotWindow =
        () ->
            runOnEdt(() -> {
              RobotStatusWindow win = windowRef.get();
              if (win != null) {
                win.showWindow(clockMs.getAsLong());
              }
            });
    getReadyItem.addActionListener(e -> openGetReady.run());
    openRobotItem.addActionListener(e -> showRobotWindow.run());
    icon.addActionListener(e -> showRobotWindow.run());
    reportProblemItem.addActionListener(e -> openProblemReport.run());
    applyStagedItem.addActionListener(e ->
        runOnEdt(() -> {
          DriveWatcher.StagedChange sc = controller.stagedChange();
          if (sc != null) {
            RobotStatusWindow.showStagedChangeDialog(
                sc, controller::submitConfirmStagedChange, controller::dismissStagedChange);
          }
        }));
    restoreTopItem.addActionListener(e -> confirmRestore.run());
    checkCodeItem.addActionListener(e ->
        controller.submitRobotStatusCheck(status ->
            runOnEdt(() ->
                TrayDialogs.showCopyableText(
                    "Robot Code Status", FluxTrayMain.formatStatusRecord(status)))));
    pullLogsItem.addActionListener(e -> controller.submitManualPull());
    syncPendingItem.addActionListener(e -> controller.submitManualSyncPendingFms());
    openLogItem.addActionListener(e -> runOnEdt(() -> TrayDialogs.openLogFile(logFile)));
    exitItem.addActionListener(e -> {
      FluxTrayMain.appendTrayLog(logFile, "INFO", "FluxTray exiting by user request.");
      ntClient.close();
      scheduler.shutdownNow();
      controller.close();
      audio.close();
      RobotStatusWindow win = windowRef.get();
      if (win != null) {
        runOnEdt(win::dispose);
      }
      removeTrayIconSynchronously(tray, icon);
      instanceLock.close();
      System.exit(0);
    });

    menu.add(getReadyItem);
    menu.add(openRobotItem);
    menu.add(applyStagedItem);
    menu.add(pullLogsItem);
    menu.add(syncPendingItem);
    menu.add(reportProblemItem);
    menu.addSeparator();
    menu.add(restoreTopItem);
    menu.add(checkCodeItem);
    menu.add(codeMenu);
    menu.add(configMenu);
    menu.add(openLogItem);
    menu.addSeparator();
    menu.add(exitItem);

    tray.add(icon);
    controller.verifyAppUpdateRelaunchOnStartup();
    LaptopUpdateStateStore.writeRelaunchReadyMarker(
        stateDir, ReleaseVersionHelper.detectCurrentVersion());
    if (cmd.hasFlag("--open-setup")) {
      RobotSetupStateStore.consumeSetupRequest(stateDir);
      RobotSetupStateStore.SetupRequest startupReq =
          new RobotSetupStateStore.SetupRequest(
              cmd.optionOrDefault("--setup-request-id", ""),
              cmd.optionOrDefault("--attempt-id", ""),
              cmd.optionOrDefault("--robot", ""),
              cmd.optionOrDefault("--host", ""),
              clockMs.getAsLong());
      openSetupWithRequest.accept(startupReq);
    }
    scheduler.scheduleWithFixedDelay(
        () -> RobotSetupStateStore.consumeSetupRequest(stateDir).ifPresent(openSetupWithRequest),
        500L,
        500L,
        TimeUnit.MILLISECONDS);
    FluxTrayMain.appendTrayLog(
        logFile,
        "INFO",
        "FluxTray started (platform="
            + robot.controllerPlatform()
            + ", hosts="
            + robot.candidateHosts()
            + ", stateDir="
            + stateDir
            + ", codeDir="
            + codeDir
            + ", logsDir="
            + logsDir
            + ", pendingFms="
            + controller.pendingFmsRunCount()
            + ")");
    System.out.println("FluxTray running in system tray (log: " + logFile + ").");
    return 0;
  }

  private static void launchGetReadyFromTray(
      Path runningJarPath,
      Path installDir,
      Path stateDir,
      Path hubDir,
      String laptopId,
      TrayController controller) {
    var found = TrayBootstrapConsole.findLaptopCheckLauncher(runningJarPath, hubDir, true);
    if (TrayBootstrapConsole.isWindows() && found.isPresent()) {
      try {
        TrayBootstrapConsole.launchLaptopCheckInWindowsConsole(
            found.get(), "--get-ready", installDir, stateDir, hubDir, laptopId);
        return;
      } catch (Exception ex) {
        controller.recordUserAlert(
            "ERROR", "Get Ready Failed", "Could not launch Get Ready: " + ex.getMessage());
      }
    }
    String hintPath =
        installDir != null
            ? installDir.resolve(TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME).toString()
            : "C:\\Flux10413\\" + TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME;
    TrayDialogs.showCopyableText(
        "Get Ready (Local Only)",
        "Local launcher "
            + TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME
            + " was not found next to FluxTray.jar. Run Initialize/Repair from the practice kit"
            + " first, then run:\n\n"
            + hintPath
            + " --get-ready --interactive\n");
  }

  private static Menu buildCodeMenu(
      Path codeDir,
      Path hubDir,
      Path runningJarPath,
      TrayController controller,
      AtomicBoolean autoDeployPaused,
      CheckboxMenuItem pauseItem,
      boolean initialSupervisedAuto,
      Runnable confirmRestore,
      Runnable openSetupDialog,
      Runnable openCheckLaptop,
      DriveWatcher.NotificationSink notify) {
    Menu codeMenu = new Menu(TrayLabels.MENU_CODE);
    Path browseDir =
        (runningJarPath != null && runningJarPath.getParent() != null)
            ? runningJarPath.getParent()
            : codeDir;

    MenuItem deployItem = new MenuItem(TrayLabels.ITEM_DEPLOY_PACKAGE);
    deployItem.addActionListener(e ->
        runOnEdt(() ->
            TrayDialogs.chooseFluxPkg("Deploy FLUX Package", browseDir)
                .ifPresent(pkg ->
                    controller.submitDeployPackage(
                        pkg,
                        false,
                        guardMsg ->
                            runOnEdt(() -> {
                              if (TrayDialogs.confirmAction(
                                  "Overwrite Other Laptop's Deploy?",
                                  guardMsg + "\n\nDeploy anyway?",
                                  true)) {
                                controller.submitDeployPackage(pkg, true, null);
                              }
                            })))));

    MenuItem pullAllLogsItem = new MenuItem(TrayLabels.ITEM_PULL_ALL_LOGS);
    pullAllLogsItem.addActionListener(e -> controller.submitManualFullPull());

    Menu rollbackMenu = new Menu(TrayLabels.MENU_ROLLBACK);
    populateRollbackMenu(rollbackMenu, List.of(), "(Click Refresh Slots)", controller);

    MenuItem restoreItem = new MenuItem(TrayLabels.ITEM_RESTORE_STABLE_SHORT);
    restoreItem.addActionListener(e -> confirmRestore.run());

    pauseItem.addItemListener(e -> {
      boolean paused = e.getStateChange() == ItemEvent.SELECTED;
      autoDeployPaused.set(paused);
      controller.setAutoDeployPaused(paused);
    });

    CheckboxMenuItem autoApplyItem =
        new CheckboxMenuItem(TrayLabels.ITEM_SUPERVISED_AUTO_APPLY, initialSupervisedAuto);
    autoApplyItem.addItemListener(e -> {
      boolean wantAuto = e.getStateChange() == ItemEvent.SELECTED;
      if (wantAuto) {
        runOnEdt(() -> {
          if (TrayDialogs.confirmAction(
              "Enable Supervised Auto-Apply?",
              "Apply validated drops from code/ automatically during supervised practice?"
                  + "\n\nEmpty or partially synced folders still never apply or restore, and"
                  + " failed backups still hold changes. Leave OFF for mentor-free practice.",
              true)) {
            controller.setDriveApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
          } else {
            autoApplyItem.setState(false);
            controller.setDriveApplyMode(DriveWatcher.ApplyMode.STAGE_CONFIRM);
          }
        });
      } else {
        controller.setDriveApplyMode(DriveWatcher.ApplyMode.STAGE_CONFIRM);
      }
    });

    MenuItem initItem = new MenuItem(TrayLabels.ITEM_INITIALIZE_ROBOT);
    initItem.addActionListener(e -> openSetupDialog.run());

    MenuItem checkLaptopItem = new MenuItem(TrayLabels.ITEM_CHECK_LAPTOP);
    checkLaptopItem.addActionListener(e -> openCheckLaptop.run());

    MenuItem checkAppUpdateItem = new MenuItem(TrayLabels.ITEM_CHECK_APP_UPDATE);
    checkAppUpdateItem.addActionListener(e -> controller.submitCheckLaptopUpdate(true, st -> {}));

    codeMenu.add(deployItem);
    codeMenu.add(pullAllLogsItem);
    codeMenu.add(rollbackMenu);
    codeMenu.addSeparator();
    codeMenu.add(restoreItem);
    codeMenu.addSeparator();
    codeMenu.add(initItem);
    codeMenu.add(checkLaptopItem);
    codeMenu.add(checkAppUpdateItem);
    codeMenu.add(pauseItem);
    codeMenu.add(autoApplyItem);
    return codeMenu;
  }

  private static void populateRollbackMenu(
      Menu rollbackMenu,
      List<PackageDeployer.RollbackSlotInfo> slots,
      String emptyLabel,
      TrayController controller) {
    rollbackMenu.removeAll();
    if (slots.isEmpty()) {
      MenuItem empty = new MenuItem(emptyLabel);
      empty.setEnabled(false);
      rollbackMenu.add(empty);
    } else {
      for (PackageDeployer.RollbackSlotInfo slot : slots) {
        MenuItem item = new MenuItem(slot.label());
        item.addActionListener(e ->
            runOnEdt(() -> {
              if (TrayDialogs.confirmAction(
                  "Confirm Rollback",
                  "Restore "
                      + slot.label()
                      + "?\n\nThe currently active code and deploy/ will be saved to"
                      + " Slot 1, and robot code will restart (~30-60 s).",
                  true)) {
                controller.submitRollbackToSlot(slot.slot());
              }
            }));
        rollbackMenu.add(item);
      }
    }
    rollbackMenu.addSeparator();
    MenuItem refresh = new MenuItem(TrayLabels.ITEM_REFRESH_SLOTS);
    refresh.addActionListener(e ->
        controller.submitRefreshRollbackSlots(
            loaded ->
                runOnEdt(() ->
                    populateRollbackMenu(rollbackMenu, loaded, "(No rollback slots)", controller)),
            err ->
                runOnEdt(() ->
                    populateRollbackMenu(
                        rollbackMenu, List.of(), "(Error: " + truncate(err) + ")", controller))));
    rollbackMenu.add(refresh);
  }

  private static void populateOverlaysMenu(
      Menu overlaysMenu,
      AtomicReference<List<String>> cachedOverlays,
      AtomicReference<String> cachedEmptyLabel,
      TrayController controller) {
    overlaysMenu.removeAll();
    List<String> overlays = cachedOverlays.get();
    if (overlays.isEmpty()) {
      MenuItem empty = new MenuItem(cachedEmptyLabel.get());
      empty.setEnabled(false);
      overlaysMenu.add(empty);
    } else {
      for (String overlay : overlays) {
        MenuItem item = new MenuItem(overlay);
        item.addActionListener(
            e -> controller.submitSwitchProfileOverlay(overlay, FluxFig.Mode.PRODUCTION));
        overlaysMenu.add(item);
      }
    }
    overlaysMenu.addSeparator();
    MenuItem refresh = new MenuItem(TrayLabels.ITEM_REFRESH_OVERLAYS);
    refresh.addActionListener(e ->
        controller.submitRefreshProfileOverlays(
            loaded ->
                runOnEdt(() -> {
                  cachedOverlays.set(loaded);
                  cachedEmptyLabel.set("(No overlays in CSV)");
                  populateOverlaysMenu(overlaysMenu, cachedOverlays, cachedEmptyLabel, controller);
                }),
            err ->
                runOnEdt(() -> {
                  cachedOverlays.set(List.of());
                  cachedEmptyLabel.set("(Error: " + truncate(err) + ")");
                  populateOverlaysMenu(overlaysMenu, cachedOverlays, cachedEmptyLabel, controller);
                })));
    overlaysMenu.add(refresh);
  }

  private static void populateSwitchConfigMenu(
      Menu configMenu,
      AtomicReference<List<String>> cachedOverlays,
      AtomicReference<String> cachedEmptyLabel,
      Path codeDir,
      TrayController controller,
      Runnable confirmResetSettings,
      LongSupplier clockMs) {
    configMenu.removeAll();
    MenuItem stableItem = new MenuItem(TrayLabels.ITEM_RESET_SETTINGS_STABLE);
    stableItem.addActionListener(e -> confirmResetSettings.run());
    configMenu.add(stableItem);
    configMenu.addSeparator();

    List<ConfigSwitcher.ConfigPresetInfo> presets =
        ConfigSwitcher.discoverBehavioralPresets(codeDir);
    if (presets.isEmpty()) {
      MenuItem emptyItem = new MenuItem("(No presets in code/configs/presets/)");
      emptyItem.setEnabled(false);
      configMenu.add(emptyItem);
    } else {
      for (ConfigSwitcher.ConfigPresetInfo preset : presets) {
        MenuItem presetItem = new MenuItem(preset.displayName());
        if (!preset.valid()) {
          presetItem.setEnabled(false);
        } else {
          presetItem.addActionListener(e ->
              runOnEdt(() -> {
                ConfigSwitcher.DrivingSettingsSnapshot cur =
                    controller.liveStatusSnapshot(clockMs.getAsLong()).drivingSettings();
                if (TrayDialogs.confirmAction(
                    TrayLabels.DIALOG_SWITCH_PRESET_TITLE,
                    ConfigSwitcher.previewPresetSwitch(preset, cur),
                    false)) {
                  controller.submitSwitchToPreset(preset.filePath(), FluxFig.Mode.PRODUCTION);
                }
              }));
        }
        configMenu.add(presetItem);
      }
    }

    // Create a fresh submenu instead of re-adding a removed AWT Menu peer after removeAll().
    Menu overlaysMenu = new Menu(TrayLabels.MENU_OVERLAYS);
    populateOverlaysMenu(overlaysMenu, cachedOverlays, cachedEmptyLabel, controller);
    configMenu.addSeparator();
    configMenu.add(overlaysMenu);
    configMenu.addSeparator();

    MenuItem pushConfigsItem = new MenuItem(TrayLabels.ITEM_PUSH_CONFIG_FOLDER);
    pushConfigsItem.addActionListener(e ->
        runOnEdt(() ->
            TrayDialogs.chooseDirectory("Select Full Config Folder", codeDir.resolve("configs"))
                .ifPresent(dir ->
                    TrayDialogs.chooseConfigPushMode(dir)
                        .ifPresent(mode -> controller.submitPushConfigs(dir, mode)))));
    configMenu.add(pushConfigsItem);

    MenuItem liveTuningItem = new MenuItem(TrayLabels.ITEM_LIVE_TUNING);
    liveTuningItem.addActionListener(e -> controller.submitSwitchToLiveTuning());
    configMenu.add(liveTuningItem);

    MenuItem saveTuningItem = new MenuItem(TrayLabels.ITEM_SAVE_LIVE_TUNING);
    saveTuningItem.addActionListener(e ->
        runOnEdt(() ->
            TrayDialogs.promptPromoteTuning(codeDir.resolve("configs"))
                .ifPresent(in ->
                    controller.submitPromoteTuning(
                        in.targetConfigsDir(), in.author(), in.notes()))));
    configMenu.add(saveTuningItem);

    MenuItem refreshItem = new MenuItem(TrayLabels.ITEM_REFRESH_PRESETS);
    refreshItem.addActionListener(e ->
        runOnEdt(() ->
            populateSwitchConfigMenu(
                configMenu,
                cachedOverlays,
                cachedEmptyLabel,
                codeDir,
                controller,
                confirmResetSettings,
                clockMs)));
    configMenu.add(refreshItem);
  }

  private static Path findDefaultStablePackage(Path... dirs) {
    for (Path dir : dirs) {
      if (dir == null || !Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> s = Files.list(dir)) {
        Optional<Path> match =
            s.filter(Files::isRegularFile)
                .filter(p -> {
                  String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                  return n.startsWith("stable") && n.endsWith("fluxpkg.zip");
                })
                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                .findFirst();
        if (match.isPresent()) {
          return match.get();
        }
      } catch (IOException ignored) {
      }
    }
    return null;
  }

  static List<String> stripOneShotTrayArgs(String[] rawArgs) {
    if (rawArgs == null || rawArgs.length == 0) {
      return List.of();
    }
    java.util.ArrayList<String> out = new java.util.ArrayList<>(rawArgs.length);
    for (int i = 0; i < rawArgs.length; i++) {
      String tok = rawArgs[i];
      if ("--open-setup".equalsIgnoreCase(tok)) {
        continue;
      }
      if ("--robot".equalsIgnoreCase(tok)
          || "--setup-request-id".equalsIgnoreCase(tok)
          || "--attempt-id".equalsIgnoreCase(tok)) {
        i++;
        continue;
      }
      out.add(tok);
    }
    return List.copyOf(out);
  }

  private static String truncate(String text) {
    if (text == null || text.length() <= 48) {
      return text != null ? text : "unknown";
    }
    return text.substring(0, 45) + "...";
  }
}
