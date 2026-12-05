package frc.flux.tray;

import frc.flux.tray.TrayController.TrayStatus;
import frc.lib.fluxfig.FluxFig;
import java.awt.AWTException;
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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Desktop AWT SystemTray presentation adapter (status icon rendering, popup menu, toast
 * notifications, and single-instance OS file lock) delegating all robot logic to {@link
 * TrayController}.
 */
public final class TrayUi {

  private TrayUi() {}

  /**
   * Renders a 16x16 color-coded status icon (Green Ready / Red Enabled / Yellow Syncing / Gray
   * Disconnected).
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

  static void launch(FluxTrayCli.ParsedCommand cmd, String[] rawArgs, LongSupplier clockMs)
      throws AWTException {
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
      System.out.println(
          "FluxTray: Headless environment detected (SystemTray UI not supported on this display)."
              + " Use explicit CLI verbs such as --pull-logs or --help.");
      return;
    }

    Path hubDir =
        Path.of(
            cmd.optionOrDefault(
                "--hub", System.getProperty("flux.hub.dir", RunPullPipeline.DEFAULT_HUB_DIR_NAME)));
    Path codeDir =
        Path.of(
            cmd.optionOrDefault(
                "--code-dir",
                System.getProperty("flux.code.dir", hubDir.resolve("code").toString())));
    Path logsDir =
        Path.of(
            cmd.optionOrDefault(
                "--logs-dir",
                System.getProperty("flux.logs.dir", hubDir.resolve("logs").toString())));
    Path dsLogDir = Path.of(cmd.optionOrDefault("--ds-logs", FluxTrayMain.DEFAULT_DS_LOGS_DIR));
    Path stateDir = FluxTrayMain.resolveStateDir(cmd);
    Path logFile =
        Path.of(cmd.optionOrDefault("--log-file", stateDir.resolve("fluxtray.log").toString()));
    Path lockFile = stateDir.resolve(SingleInstanceLock.LOCK_FILE_NAME);

    SingleInstanceLock instanceLock;
    try {
      Optional<SingleInstanceLock> acquired = SingleInstanceLock.tryAcquire(lockFile);
      if (acquired.isEmpty()) {
        String msg =
            "Another FluxTray instance is already running (lock held: " + lockFile + "); exiting.";
        FluxTrayMain.appendTrayLog(logFile, "WARN", msg);
        System.err.println("FluxTray: " + msg);
        return;
      }
      instanceLock = acquired.get();
    } catch (IOException lockEx) {
      String msg =
          "Failed to acquire single-instance lock " + lockFile + ": " + lockEx.getMessage();
      FluxTrayMain.appendTrayLog(logFile, "ERROR", msg);
      System.err.println("FluxTray: " + msg);
      return;
    }

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = FluxTrayMain.buildRobotFileOps(cmd, lockout, clockMs);
    PackageDeployer deployer =
        new PackageDeployer(lockout, FluxTrayMain.resolveLaptopId(), clockMs);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(clockMs);

    SystemTray tray = SystemTray.getSystemTray();
    Image iconDisconnected = createStatusIcon(TrayStatus.DISCONNECTED);
    Image iconReady = createStatusIcon(TrayStatus.READY);
    Image iconEnabled = createStatusIcon(TrayStatus.ENABLED);
    Image iconSyncing = createStatusIcon(TrayStatus.SYNCING);
    PopupMenu menu = new PopupMenu("FLUX 10413 Tray");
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

    audio.setErrorListener(msg -> notify.notify("WARN", "FluxTray Audio Warning", msg));

    RunPullPipeline pullPipeline =
        new RunPullPipeline(
            hubDir, stateDir, lockout, audio, clockMs, ZoneId.systemDefault(), notify);

    TrayController.StatusSink statusSink =
        (status, host) -> {
          Image target =
              switch (status) {
                case READY -> iconReady;
                case ENABLED -> iconEnabled;
                case SYNCING -> iconSyncing;
                case DISCONNECTED -> iconDisconnected;
              };
          String tooltip = "FLUX 10413 — " + status.label() + " (" + host + ")";
          runOnEdt(() -> {
            icon.setImage(target);
            icon.setToolTip(tooltip);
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

    DriveWatcher driveWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsLogDir,
            robot,
            deployer,
            pullPipeline,
            lockout,
            notify,
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            controller::setBusySyncing);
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
    ntClient.start();

    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  ntClient.close();
                  audio.close();
                  controller.close();
                  instanceLock.close();
                },
                "fluxtray-shutdown-cleanup"));

    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-watch-scheduler");
          t.setDaemon(true);
          return t;
        });

    scheduler.scheduleWithFixedDelay(
        () -> controller.tick(clockMs.getAsLong()), 1L, 1L, TimeUnit.SECONDS);

    boolean autoUpdateEnabled = FluxTrayMain.isAutoUpdateEnabled(cmd);
    Path runningJarPath = ReleaseVersionHelper.resolveRunningJarPath().orElse(null);
    if (autoUpdateEnabled && runningJarPath != null) {
      String updateRepo =
          cmd.optionOrDefault("--update-repo", GitHubReleaseUpdater.resolveDefaultRepo());
      GitHubReleaseUpdater releaseUpdater =
          new GitHubReleaseUpdater(updateRepo, ReleaseVersionHelper.detectCurrentVersion());
      List<String> relaunchArgs = List.of(rawArgs);
      scheduler.scheduleWithFixedDelay(
          () ->
              controller.submitUpdateCheckIfIdle(
                  releaseUpdater,
                  runningJarPath,
                  relaunchArgs,
                  true,
                  () -> {
                    ntClient.close();
                    scheduler.shutdownNow();
                    audio.close();
                    removeTrayIconSynchronously(tray, icon);
                    instanceLock.close();
                    System.exit(0);
                  }),
          GitHubReleaseUpdater.DEFAULT_INITIAL_DELAY_SECONDS,
          TimeUnit.MINUTES.toSeconds(GitHubReleaseUpdater.DEFAULT_CHECK_INTERVAL_MINUTES),
          TimeUnit.SECONDS);
    }

    MenuItem pullLogsItem = new MenuItem("Pull Logs Now");
    Menu switchConfigMenu = new Menu("Switch Config");
    MenuItem checkCodeItem = new MenuItem("Check Robot Code");
    MenuItem restoreItem = new MenuItem("Restore STABLE");
    MenuItem exitItem = new MenuItem("Exit FluxTray");

    populateSwitchConfigMenu(switchConfigMenu, codeDir, controller);
    pullLogsItem.addActionListener(e -> controller.submitManualPull());
    checkCodeItem.addActionListener(e -> controller.submitRobotStatusCheck());
    restoreItem.addActionListener(e -> controller.submitManualRestoreStable());
    exitItem.addActionListener(e -> {
      FluxTrayMain.appendTrayLog(logFile, "INFO", "FluxTray exiting by user request.");
      ntClient.close();
      scheduler.shutdownNow();
      controller.close();
      audio.close();
      removeTrayIconSynchronously(tray, icon);
      instanceLock.close();
      System.exit(0);
    });

    menu.add(pullLogsItem);
    menu.add(switchConfigMenu);
    menu.add(checkCodeItem);
    menu.add(restoreItem);
    menu.addSeparator();
    menu.add(exitItem);

    tray.add(icon);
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
            + ")");
    System.out.println("FluxTray running in system tray (log: " + logFile + ").");
  }

  private static void populateSwitchConfigMenu(
      Menu switchConfigMenu, Path codeDir, TrayController controller) {
    switchConfigMenu.removeAll();
    MenuItem stableItem = new MenuItem("STABLE (Locked Base)");
    stableItem.addActionListener(e -> controller.submitSwitchToStableConfig());
    switchConfigMenu.add(stableItem);
    switchConfigMenu.addSeparator();

    List<ConfigSwitcher.ConfigPresetInfo> presets =
        ConfigSwitcher.discoverBehavioralPresets(codeDir);
    if (presets.isEmpty()) {
      MenuItem emptyItem = new MenuItem("(No presets in code/configs/presets/)");
      emptyItem.setEnabled(false);
      switchConfigMenu.add(emptyItem);
    } else {
      for (ConfigSwitcher.ConfigPresetInfo preset : presets) {
        MenuItem presetItem = new MenuItem(preset.displayName());
        presetItem.addActionListener(
            e -> controller.submitSwitchToPreset(preset.filePath(), FluxFig.Mode.PRODUCTION));
        switchConfigMenu.add(presetItem);
      }
    }

    switchConfigMenu.addSeparator();
    MenuItem liveTuningItem = new MenuItem("Live Tuning (EXPERIMENTAL)");
    liveTuningItem.addActionListener(e -> controller.submitSwitchToLiveTuning());
    switchConfigMenu.add(liveTuningItem);

    MenuItem refreshItem = new MenuItem("Refresh Presets");
    refreshItem.addActionListener(
        e -> runOnEdt(() -> populateSwitchConfigMenu(switchConfigMenu, codeDir, controller)));
    switchConfigMenu.add(refreshItem);
  }
}
