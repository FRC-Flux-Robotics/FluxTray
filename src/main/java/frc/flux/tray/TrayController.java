package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.RobotSafetyLockout.FmsRunWindow;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Headless tray controller owning the single robot-action worker thread, injected clock, status
 * state machine, and serialized execution of Drive polls, auto/manual log pulls, config switches,
 * restores, and update checks. Contains zero AWT imports so it runs and tests completely headless.
 */
public final class TrayController implements Closeable {

  /** Atomic runtime state file read by external repair scripts before stopping FluxTray. */
  public static final String RUNTIME_STATUS_FILENAME = "tray-runtime-status.txt";

  /** Color-coded tray status independent of AWT classes ({@code TRAY-UX-03}). */
  public enum TrayStatus {
    READY(0x22C55E, TrayLabels.STATUS_READY),
    ENABLED(0xEF4444, TrayLabels.STATUS_ENABLED),
    FMS_CONNECTED(0xDC2626, TrayLabels.STATUS_FMS),
    STALE(0xD97706, TrayLabels.STATUS_STALE),
    SYNCING(0xF59E0B, TrayLabels.STATUS_SYNCING),
    DISCONNECTED(0x6B7280, TrayLabels.STATUS_DISCONNECTED);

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

  public static final long DEFAULT_STALE_CONTACT_MS = 4_000L;

  public enum CapturePhase {
    IDLE,
    RECORDING,
    DEBRIEF_COUNTDOWN,
    SAVING,
    DONE,
    ATTENTION_NEEDED
  }

  /** Point-in-time snapshot rendered by the Robot window and embedded into problem reports. */
  public record LiveStatusSnapshot(
      TrayStatus status,
      String statusHeadline,
      String statusGuidance,
      String robotName,
      String host,
      long lastContactEpochMs,
      long lastContactAgeMs,
      boolean stale,
      CapturePhase capturePhase,
      long debriefRemainingMs,
      String savingDetail,
      boolean micAvailable,
      boolean micRecording,
      String runningCode,
      String drivingPreset,
      int pendingFmsCount,
      boolean autoDeployPaused,
      DriveWatcher.ApplyMode applyMode,
      DriveWatcher.StagedChange stagedChange,
      RunReceiptStore.RunReceipt latestReceipt,
      List<RunReceiptStore.RunReceipt> attentionReceipts,
      AttemptJournal.SaveStatus lastJournalSaveStatus,
      ConfigSwitcher.DrivingSettingsSnapshot drivingSettings,
      List<AlertGrouper.AlertGroup> unresolvedAlerts,
      MultiMicAudioRecorder.MicLevelResult lastMicCheck,
      boolean missingHeartbeat,
      RobotSetupStateStore.SetupSession setupSession,
      LaptopUpdateStateStore.LaptopUpdateView laptopUpdate,
      Path hubDir,
      DriveWatcher.WatcherDiagnostics driveDiagnostics,
      String drivePollStatusNote) {}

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
  private final AtomicBoolean fmsSyncQueued = new AtomicBoolean(false);
  private final AtomicBoolean ntConfirmedOffFmsDisabled = new AtomicBoolean(false);
  private final AtomicInteger pendingFmsCount = new AtomicInteger(0);
  private final AtomicBoolean updateCheckQueued = new AtomicBoolean(false);
  private final AtomicBoolean autoDeployPaused = new AtomicBoolean(false);
  private final AtomicBoolean reportFlushQueued = new AtomicBoolean(false);
  private final AtomicBoolean outboxFlushQueued = new AtomicBoolean(false);
  private final java.util.concurrent.atomic.AtomicLong lastContactEpochMs =
      new java.util.concurrent.atomic.AtomicLong(0L);
  private final FmsPitSync.SyncBackoff fmsSyncBackoff = new FmsPitSync.SyncBackoff();
  private final AttemptJournal attemptJournal;
  private final ProblemReportStore problemReports;
  private final RunReceiptStore receiptStore;
  private final RobotSetupStateStore setupStore;
  private final LaptopUpdateStateStore laptopUpdateStore;
  private final PhaseProgressTracker progressTracker;
  private final AlertGrouper alertGrouper = new AlertGrouper();
  private final AtomicBoolean micCheckQueued = new AtomicBoolean(false);
  private volatile boolean missingHeartbeatDetected = false;
  private volatile DriveWatcher driveWatcher;
  private final Object runtimeStatusLock = new Object();
  private volatile TrayStatus lastEmittedStatus = null;
  private String lastWrittenRuntimeStatusKey = "";
  private boolean runtimeStatusClosed = false;
  private volatile Path teamReportsDir;
  private volatile Path codeDirForReports;
  private volatile String lastDrivePollErrorMsg = null;
  private volatile String lastDrivePollStatusNote = "";
  private volatile String savingDetail = "";
  private volatile String knownRobotName = "unknown";
  private volatile String knownRunningCode = "unknown";
  private volatile String knownDrivingPreset = "unknown";
  private volatile String knownDrivingChannel = "";
  private volatile ConfigSwitcher.ValueVerification knownDrivingVerification =
      ConfigSwitcher.ValueVerification.UNKNOWN;
  private volatile ConfigSwitcher.SpeedCaps knownDrivingCaps = null;
  private volatile String knownDrivingDetail = "";
  private volatile String proposedDrivingPreset = null;
  private volatile ConfigSwitcher.SpeedCaps proposedDrivingCaps = null;
  private volatile String proposedDrivingDetail = "";
  private volatile MultiMicAudioRecorder.MicLevelResult lastMicCheck = null;
  private volatile GitHubReleaseUpdater laptopUpdater = null;
  private volatile Path laptopRunningJar = null;
  private volatile List<String> laptopRelaunchArgs = List.of();
  private volatile boolean laptopPreferJavaw = true;
  private volatile boolean laptopAutoUpdateEnabled = false;
  private volatile Runnable laptopOnRestartScheduled = null;
  private volatile String cachedRunningJarSha = "";
  private volatile LaptopUpdateStateStore.LaptopUpdateState cachedLaptopUpdateState = null;
  private volatile String lastNotifiedStagedTag = null;
  private volatile long staleContactMs = DEFAULT_STALE_CONTACT_MS;
  private volatile long verifyTimeoutMs = PostRestartVerifier.DEFAULT_TIMEOUT_MS;
  private volatile long verifyPollIntervalMs = PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS;

  private final ExecutorService actionExecutor;
  private final ExecutorService audioStateExecutor;
  private final ExecutorService micCheckExecutor;
  private final ExecutorService updateExecutor;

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
    this.micCheckExecutor =
        Executors.newSingleThreadExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-mic-check");
          t.setDaemon(true);
          return t;
        });
    this.updateExecutor =
        Executors.newSingleThreadExecutor(r -> {
          Thread t = new Thread(r, "fluxtray-update-worker");
          t.setDaemon(true);
          return t;
        });
    this.audio.setErrorListener(
        msg -> recordBackgroundAlert("WARN", "FluxTray Audio Warning", msg));
    this.attemptJournal =
        new AttemptJournal(
            pullPipeline.stateDir(),
            this.clockMs,
            this.notify,
            ReleaseVersionHelper.detectCurrentVersion());
    this.problemReports =
        new ProblemReportStore(
            pullPipeline.stateDir(),
            this.clockMs,
            this.notify,
            System.getProperty("user.home", ""),
            FluxTrayMain.resolveLaptopId());
    this.receiptStore = new RunReceiptStore(pullPipeline.stateDir(), this.clockMs);
    this.setupStore = new RobotSetupStateStore(pullPipeline.stateDir(), this.clockMs);
    this.laptopUpdateStore = new LaptopUpdateStateStore(pullPipeline.stateDir(), this.clockMs);
    this.progressTracker = new PhaseProgressTracker(pullPipeline.stateDir(), this.clockMs);
    this.pullPipeline.setReceiptStore(this.receiptStore);
    this.attemptJournal.setTerminalListener(rec -> {
      if (rec.result() != AttemptJournal.AttemptResult.SUCCESS
          && rec.summary() != null
          && (rec.summary().toLowerCase(Locale.ROOT).contains("heartbeat file is absent")
              || rec.summary().toLowerCase(Locale.ROOT).contains("missing heartbeat"))) {
        missingHeartbeatDetected = true;
      }
      if (rec.result().shouldAutoSaveProblem()) {
        problemReports.autoSaveFailure(rec, buildReportContext(this.clockMs.getAsLong()));
      }
    });
    refreshPendingFmsCountQuietly();
  }

  public AttemptJournal attemptJournal() {
    return attemptJournal;
  }

  public ProblemReportStore problemReports() {
    return problemReports;
  }

  public RunReceiptStore receiptStore() {
    return receiptStore;
  }

  public RobotSetupStateStore setupStore() {
    return setupStore;
  }

  public LaptopUpdateStateStore laptopUpdateStore() {
    return laptopUpdateStore;
  }

  /** Returns the active transfer/setup progress snapshot, or {@code null} when idle. */
  public PhaseProgressTracker.ProgressSnapshot currentProgress() {
    return progressTracker.snapshot();
  }

  public boolean isMissingHeartbeatDetected() {
    return missingHeartbeatDetected;
  }

  public AlertGrouper alertGrouper() {
    return alertGrouper;
  }

  public Path logsDir() {
    return logsDir != null
        ? logsDir
        : pullPipeline.hubRootDir().resolve(RunPullPipeline.DEFAULT_LOGS_SUBDIR_NAME);
  }

  public Path hubDir() {
    return pullPipeline.hubRootDir();
  }

  public Path dsLogDir() {
    return dsLogDir;
  }

  public RunPullPipeline pullPipeline() {
    return pullPipeline;
  }

  public boolean isDriving() {
    return displayedEnabled.get()
        || displayedFms.get()
        || lockout.isEnabled()
        || lockout.isFmsAttached();
  }

  /**
   * Records a background alert (deduplicated by cause and suppressed from pop-ups while driving).
   */
  public void recordBackgroundAlert(String level, String title, String message) {
    recordAlert(level, title, message, false);
  }

  /** Records a user-initiated alert (retains grouping evidence while always surfacing feedback). */
  public void recordUserAlert(String level, String title, String message) {
    recordAlert(level, title, message, true);
  }

  void recordAlert(String level, String title, String message, boolean userInitiated) {
    AlertGrouper.RecordOutcome outcome =
        alertGrouper.record(level, title, message, clockMs.getAsLong(), isDriving(), userInitiated);
    if (outcome.shouldPopUp()) {
      notify.notify(level, title, outcome.group().latestMessage());
    } else if ("WARN".equalsIgnoreCase(level) || "ERROR".equalsIgnoreCase(level)) {
      appendLog(
          level,
          title
              + " (suppressed popup, x"
              + outcome.group().count()
              + "): "
              + outcome.group().latestMessage());
    }
    emitStatus();
  }

  public int dismissUnresolvedAlerts() {
    int cleared = alertGrouper.dismissAllUnresolved();
    if (cleared > 0) {
      emitStatus();
    }
    return cleared;
  }

  /** Resolves a verified local run archive path if present and free of path traversal. */
  public Optional<Path> resolveRunArchivePath(RunReceiptStore.RunReceipt receipt) {
    if (receipt == null || receipt.zipFileName() == null || receipt.zipFileName().isBlank()) {
      return Optional.empty();
    }
    String name = receipt.zipFileName().trim();
    if (name.contains("/") || name.contains("\\") || name.contains("..")) {
      return Optional.empty();
    }
    Path root = logsDir().toAbsolutePath().normalize();
    Path candidate = root.resolve(name).normalize();
    if (candidate.startsWith(root) && Files.isRegularFile(candidate)) {
      return Optional.of(candidate);
    }
    Path outboxRoot = pullPipeline.logsOutboxDir().toAbsolutePath().normalize();
    Path outboxCandidate = outboxRoot.resolve(name).normalize();
    return outboxCandidate.startsWith(outboxRoot) && Files.isRegularFile(outboxCandidate)
        ? Optional.of(outboxCandidate)
        : Optional.empty();
  }

  /** Runs a nonblocking headset level probe off both the Swing EDT and robot-action worker. */
  public Future<MultiMicAudioRecorder.MicLevelResult> submitHeadsetLevelCheck(
      Consumer<MultiMicAudioRecorder.MicLevelResult> onResult) {
    if (isDriving()) {
      MultiMicAudioRecorder.MicLevelResult skipped =
          new MultiMicAudioRecorder.MicLevelResult(
              MultiMicAudioRecorder.MicLevelStatus.CANCELLED,
              0.0,
              0.0,
              0,
              0,
              0L,
              "Headset check skipped while Enabled or on FMS.");
      lastMicCheck = skipped;
      if (onResult != null) {
        onResult.accept(skipped);
      }
      return CompletableFuture.completedFuture(skipped);
    }
    if (!micCheckQueued.compareAndSet(false, true)) {
      MultiMicAudioRecorder.MicLevelResult busy =
          new MultiMicAudioRecorder.MicLevelResult(
              MultiMicAudioRecorder.MicLevelStatus.BUSY_RECORDING,
              0.0,
              0.0,
              0,
              0,
              0L,
              "Headset check already running.");
      if (onResult != null) {
        onResult.accept(busy);
      }
      return CompletableFuture.completedFuture(busy);
    }
    return micCheckExecutor.submit(() -> {
      try {
        MultiMicAudioRecorder.MicLevelResult res =
            audio.sampleHeadsetLevel(
                MultiMicAudioRecorder.DEFAULT_LEVEL_CHECK_DURATION_MS, this::isDriving);
        lastMicCheck = res;
        if (res.status() == MultiMicAudioRecorder.MicLevelStatus.SIGNAL_OK) {
          alertGrouper.resolveByTitle("FluxTray Audio Warning");
        }
        emitStatus();
        if (onResult != null) {
          onResult.accept(res);
        }
        return res;
      } finally {
        micCheckQueued.set(false);
      }
    });
  }

  public void configureProblemReportTarget(Path teamReportsDir, Path codeDir) {
    this.teamReportsDir = teamReportsDir;
    this.codeDirForReports = codeDir;
  }

  void setStaleContactMs(long staleContactMs) {
    this.staleContactMs = Math.max(100L, staleContactMs);
  }

  void setVerificationTimings(long timeoutMs, long pollIntervalMs) {
    this.verifyTimeoutMs = Math.max(0L, timeoutMs);
    this.verifyPollIntervalMs = Math.max(10L, pollIntervalMs);
    DriveWatcher dw = this.driveWatcher;
    if (dw != null) {
      dw.setVerificationTimings(this.verifyTimeoutMs, this.verifyPollIntervalMs);
    }
  }

  public int pendingFmsRunCount() {
    return pendingFmsCount.get();
  }

  public void setDriveWatcher(DriveWatcher driveWatcher) {
    this.driveWatcher = driveWatcher;
    if (driveWatcher != null) {
      driveWatcher.setAttemptJournal(this.attemptJournal);
      driveWatcher.setVerificationTimings(this.verifyTimeoutMs, this.verifyPollIntervalMs);
      driveWatcher.setStagedChangeListener(ignored -> emitStatus());
    }
  }

  public DriveWatcher driveWatcher() {
    return driveWatcher;
  }

  public void setDriveApplyMode(DriveWatcher.ApplyMode mode) {
    DriveWatcher dw = this.driveWatcher;
    if (dw != null && mode != null) {
      dw.setApplyMode(mode);
      appendLog("INFO", "DriveWatcher apply mode set to " + mode + ".");
      emitStatus();
    }
  }

  public DriveWatcher.StagedChange stagedChange() {
    DriveWatcher dw = this.driveWatcher;
    return dw != null ? dw.stagedChange() : null;
  }

  public Future<?> submitConfirmStagedChange(String expectedHash) {
    return actionExecutor.submit(() -> {
      DriveWatcher dw = this.driveWatcher;
      if (dw == null) {
        return;
      }
      try {
        PollOutcome outcome = dw.confirmAndApplyStaged(expectedHash, clockMs.getAsLong());
        appendLog(
            "INFO", "Confirmed staged update: " + outcome.action() + " — " + outcome.summary());
        if (outcome.action() == DriveWatcher.ActionType.DEFERRED_LOCKOUT
            || outcome.action() == DriveWatcher.ActionType.NONE) {
          notify.notify("WARN", "Staged Update Not Applied", outcome.summary());
        }
      } catch (Exception ex) {
        notify.notify("ERROR", "Staged Update Failed", ex.getMessage());
      } finally {
        emitStatus();
      }
    });
  }

  public void dismissStagedChange(String expectedHash) {
    DriveWatcher dw = this.driveWatcher;
    if (dw != null) {
      dw.dismissStagedChange(expectedHash);
      appendLog("INFO", "Dismissed staged Drive update.");
      emitStatus();
    }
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
    return computeTrayStatus(ntConnected, displayedEnabled, displayedFms, busySyncing, false);
  }

  /**
   * Computes the displayed tray icon state, distinguishing {@code Connected · Disabled}, {@code
   * Enabled}, {@code Field-Connected (FMS)}, {@code Stale Contact}, {@code Saving / Transferring},
   * and {@code Disconnected}.
   */
  public static TrayStatus computeTrayStatus(
      boolean ntConnected,
      boolean displayedEnabled,
      boolean displayedFms,
      boolean busySyncing,
      boolean staleContact) {
    if (!ntConnected) {
      return busySyncing ? TrayStatus.SYNCING : TrayStatus.DISCONNECTED;
    }
    if (displayedFms) {
      return TrayStatus.FMS_CONNECTED;
    }
    if (displayedEnabled) {
      return TrayStatus.ENABLED;
    }
    if (busySyncing) {
      return TrayStatus.SYNCING;
    }
    if (staleContact) {
      return TrayStatus.STALE;
    }
    return TrayStatus.READY;
  }

  public TrayStatus currentStatus() {
    return currentStatus(clockMs.getAsLong());
  }

  public TrayStatus currentStatus(long nowMs) {
    return computeTrayStatus(
        ntConnected.get(),
        displayedEnabled.get(),
        displayedFms.get(),
        busySyncing.get(),
        isContactStale(nowMs));
  }

  private boolean isContactStale(long nowMs) {
    if (!ntConnected.get()) {
      return false;
    }
    long last = lastContactEpochMs.get();
    return last > 0L && (nowMs - last) >= staleContactMs;
  }

  public LiveStatusSnapshot liveStatusSnapshot(long nowMs) {
    boolean conn = ntConnected.get();
    boolean en = displayedEnabled.get();
    boolean fms = displayedFms.get();
    boolean busy = busySyncing.get();
    boolean stale = isContactStale(nowMs);
    TrayStatus status = computeTrayStatus(conn, en, fms, busy, stale);
    String headline =
        (status == TrayStatus.FMS_CONNECTED && en)
            ? "Field-Connected · Enabled (Locked)"
            : (status == TrayStatus.FMS_CONNECTED
                ? "Field-Connected · Disabled (Locked)"
                : status.label());
    String guidance =
        switch (status) {
          case READY -> TrayLabels.GUIDANCE_READY;
          case ENABLED -> TrayLabels.GUIDANCE_ENABLED;
          case FMS_CONNECTED -> TrayLabels.GUIDANCE_FMS;
          case STALE -> TrayLabels.GUIDANCE_STALE;
          case SYNCING -> savingDetail.isBlank() ? TrayLabels.GUIDANCE_SYNCING : savingDetail;
          case DISCONNECTED -> TrayLabels.GUIDANCE_DISCONNECTED;
        };
    boolean showMissingHb =
        missingHeartbeatDetected
            && !busy
            && status != TrayStatus.ENABLED
            && status != TrayStatus.FMS_CONNECTED;
    if (showMissingHb) {
      guidance +=
          " No robot heartbeat found — check cable or radio and retry, or ask a mentor (do not"
              + " reinstall for a crash or disconnect).";
    }
    long last = lastContactEpochMs.get();
    long age = last > 0L ? Math.max(0L, nowMs - last) : -1L;
    long debriefRem =
        (audio.isRecording() && !en) ? Math.max(0L, audio.remainingPostDisableMs(nowMs)) : 0L;
    List<RunReceiptStore.RunReceipt> attention = receiptStore.listAttentionReceipts();
    RunReceiptStore.RunReceipt latest = receiptStore.latestReceipt().orElse(null);
    CapturePhase phase;
    if (busy) {
      phase = CapturePhase.SAVING;
    } else if (en && audio.isRecording()) {
      phase = CapturePhase.RECORDING;
    } else if (debriefRem > 0L) {
      phase = CapturePhase.DEBRIEF_COUNTDOWN;
    } else if (!attention.isEmpty()) {
      phase = CapturePhase.ATTENTION_NEEDED;
    } else if (latest != null) {
      phase = CapturePhase.DONE;
    } else {
      phase = CapturePhase.IDLE;
    }
    DriveWatcher dw = this.driveWatcher;
    RobotSetupStateStore.SetupSession setupSession = setupStore.load().orElse(null);
    return new LiveStatusSnapshot(
        status,
        headline,
        guidance,
        knownRobotName,
        robot.activeHost(),
        last,
        age,
        stale,
        phase,
        debriefRem,
        savingDetail,
        audio.isMicAvailable(),
        audio.isRecording(),
        knownRunningCode,
        knownDrivingPreset,
        pendingFmsCount.get(),
        autoDeployPaused.get(),
        dw != null ? dw.applyMode() : DriveWatcher.ApplyMode.STAGE_CONFIRM,
        dw != null ? dw.stagedChange() : null,
        latest,
        attention,
        attemptJournal.lastSaveStatus(),
        buildDrivingSettingsSnapshot(dw != null ? dw.stagedChange() : null),
        alertGrouper.unresolvedAlerts(),
        lastMicCheck,
        showMissingHb,
        setupSession,
        buildLaptopUpdateView(setupSession),
        hubDir(),
        dw != null ? dw.diagnostics() : null,
        resolveDrivePollStatusNote(dw));
  }

  /** Configures the authoritative laptop-app updater, independent of robot-code Drive updates. */
  public void configureLaptopUpdater(
      GitHubReleaseUpdater updater,
      Path runningJar,
      List<String> relaunchArgs,
      boolean preferJavaw,
      boolean autoUpdateEnabled,
      Runnable onRestartScheduled) {
    this.laptopUpdater = updater;
    this.laptopRunningJar = runningJar != null ? runningJar.toAbsolutePath().normalize() : null;
    this.laptopRelaunchArgs = relaunchArgs != null ? List.copyOf(relaunchArgs) : List.of();
    this.laptopPreferJavaw = preferJavaw;
    this.laptopAutoUpdateEnabled = autoUpdateEnabled;
    this.laptopOnRestartScheduled = onRestartScheduled;
    this.cachedRunningJarSha = computeFileShaQuietly(this.laptopRunningJar);
    this.cachedLaptopUpdateState =
        laptopUpdateStore.loadOrInitial(currentAppVersion(), currentUpdateSourceRepo());
  }

  /** Returns an explanation if installing a laptop-app update is currently unsafe, else empty. */
  public Optional<String> appUpdateInstallBlockReason() {
    return appUpdateInstallBlockReason(false);
  }

  Optional<String> appUpdateInstallBlockReason(boolean ignoreSelfWorkerFlags) {
    return appUpdateInstallBlockReason(ignoreSelfWorkerFlags, setupStore.load().orElse(null));
  }

  private Optional<String> appUpdateInstallBlockReason(
      boolean ignoreSelfWorkerFlags, RobotSetupStateStore.SetupSession setup) {
    if (lockout.isEnabled() || displayedEnabled.get()) {
      return Optional.of("Robot is Enabled");
    }
    if (lockout.isFmsAttached() || displayedFms.get()) {
      return Optional.of("Robot is attached to FMS");
    }
    if (audio.isRecording()) {
      return Optional.of("Audio recording or post-disable debrief is active");
    }
    if (!ignoreSelfWorkerFlags && isBusySyncing()) {
      return Optional.of("A robot transfer, pull, or setup is in progress");
    }
    if (micCheckQueued.get()) {
      return Optional.of("Headset level check is in progress");
    }
    if (fmsSyncQueued.get()) {
      return Optional.of("FMS pit sync is in progress");
    }
    if (!ignoreSelfWorkerFlags && updateCheckQueued.get()) {
      return Optional.of("A laptop update operation is already in progress");
    }
    if (setup != null && setup.status() == RobotSetupStateStore.SessionStatus.IN_PROGRESS) {
      return Optional.of("Guided robot setup is in progress");
    }
    return Optional.empty();
  }

  /** Verifies any pending swap on startup and logs/alerts the verified outcome. */
  public LaptopUpdateStateStore.RelaunchVerification verifyAppUpdateRelaunchOnStartup() {
    Path jar = this.laptopRunningJar;
    String sha = computeFileShaQuietly(jar);
    this.cachedRunningJarSha = sha;
    String ver = currentAppVersion();
    String repo = currentUpdateSourceRepo();
    LaptopUpdateStateStore.RelaunchVerification res =
        laptopUpdateStore.verifyRelaunchOnStartup(ver, sha, repo);
    this.cachedLaptopUpdateState = res.updatedState();
    if (res.hadPendingSwap()) {
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.APP_UPDATE,
              "laptop",
              repo,
              res.expectedVersion(),
              "Verify FluxTray relaunch");
      attempt.setObservedVersion(res.runningVersion());
      switch (res.status()) {
        case VERIFIED -> {
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", res.message(), true);
          notify.notify("INFO", "FluxTray Updated", res.message());
        }
        case RECOVERED_FROM_BACKUP -> {
          boolean plannedRecovery = res.message().startsWith("Recovered and verified");
          if (plannedRecovery) {
            attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", res.message(), true);
            notify.notify("INFO", "FluxTray Backup Restored", res.message());
          } else {
            attempt.finish(AttemptJournal.AttemptResult.FAILED, "ROLLBACK", res.message(), false);
            notify.notify("WARN", "FluxTray Update Rolled Back", res.message());
          }
        }
        case FAILED_VERSION_MISMATCH -> {
          attempt.finish(
              AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED,
              "MISMATCH",
              res.message(),
              false);
          recordUserAlert("ERROR", "FluxTray Update Not Verified", res.message());
        }
        case RECOVERY_FAILED -> {
          attempt.finish(
              AttemptJournal.AttemptResult.FAILED, "RECOVERY_FAILED", res.message(), false);
          recordUserAlert("ERROR", "FluxTray Recovery Failed", res.message());
        }
        default ->
            attempt.finish(AttemptJournal.AttemptResult.CANCELLED, "NONE", res.message(), false);
      }
      emitStatus();
    }
    return res;
  }

  /** Checks the authoritative laptop-app release source on the background update worker. */
  public Future<LaptopUpdateStateStore.LaptopUpdateState> submitCheckLaptopUpdate(
      boolean userInitiated, Consumer<LaptopUpdateStateStore.LaptopUpdateState> onDone) {
    if (isDriving()) {
      String msg = "Blocked while robot is Enabled or attached to FMS.";
      if (userInitiated) {
        recordUserAlert("WARN", "Laptop Update Check Blocked", msg);
      }
      LaptopUpdateStateStore.LaptopUpdateState cur = currentLaptopUpdateState();
      if (onDone != null) {
        onDone.accept(cur);
      }
      return CompletableFuture.completedFuture(cur);
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      LaptopUpdateStateStore.LaptopUpdateState cur = currentLaptopUpdateState();
      if (onDone != null) {
        onDone.accept(cur);
      }
      return CompletableFuture.completedFuture(cur);
    }
    emitStatus();
    GitHubReleaseUpdater updater = resolveLaptopUpdater();
    try {
      return updateExecutor.submit(() -> {
        String ver = updater.currentVersion();
        String sha = currentRunningJarSha();
        String repo = updater.repoSlug();
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.APP_UPDATE,
                "laptop",
                repo,
                "",
                "Check authoritative laptop-app release");
        try {
          Optional<GitHubReleaseUpdater.ReleaseInfo> latestOpt = updater.fetchLatestRelease();
          LaptopUpdateStateStore.LaptopUpdateState updated;
          String summary;
          if (latestOpt.isEmpty() || latestOpt.get().draft() || latestOpt.get().prerelease()) {
            String tag = latestOpt.map(GitHubReleaseUpdater.ReleaseInfo::tagName).orElse("");
            String lver = latestOpt.map(GitHubReleaseUpdater.ReleaseInfo::version).orElse("");
            updated =
                laptopUpdateStore.recordOnlineCheck(
                    ver,
                    sha,
                    repo,
                    LaptopUpdateStateStore.CheckStatus.NO_RELEASE_PUBLISHED,
                    lver,
                    tag);
            summary = "No stable GitHub Release published yet — cannot confirm current.";
          } else {
            GitHubReleaseUpdater.ReleaseInfo latest = latestOpt.get();
            attempt.setTargetVersion(latest.version());
            boolean newer = ReleaseVersionHelper.isNewerVersion(ver, latest.version());
            LaptopUpdateStateStore.CheckStatus st =
                newer
                    ? LaptopUpdateStateStore.CheckStatus.UPDATE_AVAILABLE
                    : LaptopUpdateStateStore.CheckStatus.UP_TO_DATE;
            updated =
                laptopUpdateStore.recordOnlineCheck(
                    ver, sha, repo, st, latest.version(), latest.tagName());
            summary =
                newer
                    ? "FluxTray update available: " + ver + " -> " + latest.version() + "."
                    : "FluxTray " + ver + " is up to date (checked online).";
          }
          cachedLaptopUpdateState = updated;
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", summary, false);
          if (userInitiated) {
            notify.notify("INFO", "Laptop Update Check", summary);
          }
          return updated;
        } catch (Exception ex) {
          boolean offline = GitHubReleaseUpdater.isOfflineFailure(ex);
          String msg = sanitizeSetupError(ex);
          LaptopUpdateStateStore.LaptopUpdateState updated =
              laptopUpdateStore.recordCheckFailure(ver, sha, repo, offline, msg);
          cachedLaptopUpdateState = updated;
          if (offline) {
            attempt.finish(AttemptJournal.AttemptResult.CANCELLED, "OFFLINE", msg, false);
            if (userInitiated) {
              recordUserAlert(
                  "WARN",
                  "Laptop Update Check Offline",
                  "Offline or unreachable — cannot confirm FluxTray is current (" + msg + ").");
            }
          } else {
            attempt.finish(
                userInitiated
                    ? AttemptJournal.AttemptResult.FAILED
                    : AttemptJournal.AttemptResult.CANCELLED,
                "ERROR",
                msg,
                false);
            if (userInitiated) {
              recordUserAlert(
                  "WARN",
                  "Laptop Update Check Failed",
                  "Check failed — cannot confirm FluxTray is current (" + msg + ").");
            }
          }
          return updated;
        } finally {
          updateCheckQueued.set(false);
          emitStatus();
          if (onDone != null) {
            onDone.accept(currentLaptopUpdateState());
          }
        }
      });
    } catch (RuntimeException ex) {
      updateCheckQueued.set(false);
      emitStatus();
      throw ex;
    }
  }

  /** Background opt-in check that stages verified updates online without restarting the app. */
  public Future<LaptopUpdateStateStore.LaptopUpdateState> submitCheckAndStageLaptopUpdateIfIdle() {
    if (isDriving() || audio.isRecording() || isBusySyncing() || this.laptopRunningJar == null) {
      return CompletableFuture.completedFuture(currentLaptopUpdateState());
    }
    return submitStageLaptopUpdate(false, null);
  }

  /** Downloads and verifies the latest laptop-app release to {@code .new} without restarting. */
  public Future<LaptopUpdateStateStore.LaptopUpdateState> submitStageLaptopUpdate(
      boolean userInitiated, Consumer<LaptopUpdateStateStore.LaptopUpdateState> onDone) {
    if (isDriving()) {
      String msg = "Blocked while robot is Enabled or attached to FMS.";
      if (userInitiated) {
        recordUserAlert("WARN", "Laptop Update Stage Blocked", msg);
      }
      LaptopUpdateStateStore.LaptopUpdateState cur = currentLaptopUpdateState();
      if (onDone != null) {
        onDone.accept(cur);
      }
      return CompletableFuture.completedFuture(cur);
    }
    Path runningJar = this.laptopRunningJar;
    if (runningJar == null || !Files.isRegularFile(runningJar)) {
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Laptop Update Unavailable",
            "Not running from a packaged FluxTray.jar; cannot stage update.");
      }
      LaptopUpdateStateStore.LaptopUpdateState cur = currentLaptopUpdateState();
      if (onDone != null) {
        onDone.accept(cur);
      }
      return CompletableFuture.completedFuture(cur);
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      LaptopUpdateStateStore.LaptopUpdateState cur = currentLaptopUpdateState();
      if (onDone != null) {
        onDone.accept(cur);
      }
      return CompletableFuture.completedFuture(cur);
    }
    emitStatus();
    GitHubReleaseUpdater updater = resolveLaptopUpdater();
    try {
      return updateExecutor.submit(() -> {
        String ver = updater.currentVersion();
        String sha = currentRunningJarSha();
        String repo = updater.repoSlug();
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.APP_UPDATE,
                "laptop",
                repo,
                "",
                "Download and stage laptop-app update");
        try {
          GitHubReleaseUpdater.StageOutcome out = updater.downloadAndStageVerified(runningJar);
          attempt.setTargetVersion(out.latestVersion());
          LaptopUpdateStateStore.LaptopUpdateState updated;
          if (out.staged()) {
            LaptopUpdateStateStore.StagedRelease staged =
                new LaptopUpdateStateStore.StagedRelease(
                    out.latestVersion(),
                    out.tagName(),
                    out.sha256(),
                    out.stagedJar().toAbsolutePath().normalize().toString(),
                    clockMs.getAsLong(),
                    repo);
            updated = laptopUpdateStore.recordStaged(ver, sha, repo, staged);
            cachedLaptopUpdateState = updated;
            attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", out.message(), false);
            if (userInitiated || !out.tagName().equals(lastNotifiedStagedTag)) {
              lastNotifiedStagedTag = out.tagName();
              notify.notify(
                  "INFO",
                  "Laptop Update Staged",
                  "FluxTray "
                      + out.latestVersion()
                      + " verified and staged. Open Robot -> Updates -> This laptop to install when"
                      + " idle.");
            }
          } else {
            updated =
                laptopUpdateStore.recordOnlineCheck(
                    ver, sha, repo, out.checkStatus(), out.latestVersion(), out.tagName());
            cachedLaptopUpdateState = updated;
            attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", out.message(), false);
            if (userInitiated) {
              notify.notify("INFO", "Laptop Update Check", out.message());
            }
          }
          return updated;
        } catch (Exception ex) {
          boolean offline = GitHubReleaseUpdater.isOfflineFailure(ex);
          String msg = sanitizeSetupError(ex);
          LaptopUpdateStateStore.LaptopUpdateState updated =
              laptopUpdateStore.recordCheckFailure(ver, sha, repo, offline, msg);
          cachedLaptopUpdateState = updated;
          attempt.finish(
              offline || !userInitiated
                  ? AttemptJournal.AttemptResult.CANCELLED
                  : AttemptJournal.AttemptResult.FAILED,
              offline ? "OFFLINE" : "ERROR",
              msg,
              false);
          if (userInitiated) {
            recordUserAlert(
                "WARN",
                offline ? "Laptop Update Offline" : "Laptop Update Stage Failed",
                (offline ? "Offline or unreachable — cannot stage update (" : "Stage failed (")
                    + msg
                    + ").");
          }
          return updated;
        } finally {
          updateCheckQueued.set(false);
          emitStatus();
          if (onDone != null) {
            onDone.accept(currentLaptopUpdateState());
          }
        }
      });
    } catch (RuntimeException ex) {
      updateCheckQueued.set(false);
      emitStatus();
      throw ex;
    }
  }

  /**
   * Re-validates and installs a previously staged laptop-app update strictly when idle and safe.
   * Performs zero network calls and persists pending-swap state before spawning the helper.
   */
  public Future<Boolean> submitInstallStagedLaptopUpdate(boolean userInitiated) {
    Optional<String> blocked = appUpdateInstallBlockReason(false);
    if (blocked.isPresent()) {
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Laptop Update Deferred",
            "Cannot install right now: " + blocked.get() + ". Staged update was kept.");
      }
      return CompletableFuture.completedFuture(false);
    }
    Path runningJar = this.laptopRunningJar;
    if (runningJar == null || !Files.isRegularFile(runningJar)) {
      if (userInitiated) {
        recordUserAlert("WARN", "Laptop Update Unavailable", "Running FluxTray.jar not found.");
      }
      return CompletableFuture.completedFuture(false);
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      if (userInitiated) {
        recordUserAlert(
            "WARN", "Laptop Update Deferred", "A laptop update operation is already in progress.");
      }
      return CompletableFuture.completedFuture(false);
    }
    Optional<String> blockedAfterLock = appUpdateInstallBlockReason(true);
    if (blockedAfterLock.isPresent()) {
      updateCheckQueued.set(false);
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Laptop Update Deferred",
            "Cannot install right now: " + blockedAfterLock.get() + ". Staged update was kept.");
      }
      return CompletableFuture.completedFuture(false);
    }
    emitStatus();
    GitHubReleaseUpdater updater = resolveLaptopUpdater();
    List<String> args = this.laptopRelaunchArgs;
    boolean preferJavaw = this.laptopPreferJavaw;
    Runnable onRestart = this.laptopOnRestartScheduled;
    try {
      return actionExecutor.submit(() -> {
        setBusySyncing(true);
        savingDetail = "Installing FluxTray update...";
        String ver = updater.currentVersion();
        String prevSha = computeFileShaQuietly(runningJar);
        this.cachedRunningJarSha = prevSha;
        String repo = updater.repoSlug();
        LaptopUpdateStateStore.LaptopUpdateState state = laptopUpdateStore.loadOrInitial(ver, repo);
        LaptopUpdateStateStore.StagedRelease staged = state.staged();
        if (staged == null) {
          updateCheckQueued.set(false);
          savingDetail = "";
          setBusySyncing(false);
          emitStatus();
          if (userInitiated) {
            recordUserAlert(
                "WARN", "No Staged Laptop Update", "Download and stage a verified update first.");
          }
          return false;
        }
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.APP_UPDATE,
                "laptop",
                repo,
                staged.version(),
                "Install staged FluxTray " + staged.version());
        boolean[] pendingBox = {false};
        Path stagedPath = Path.of(staged.stagedJarPath());
        try {
          Optional<String> workerBlocked = appUpdateInstallBlockReason(true);
          if (workerBlocked.isPresent()) {
            String msg = "Deferred install: " + workerBlocked.get() + ". Staged update was kept.";
            attempt.finish(AttemptJournal.AttemptResult.HELD, "BUSY", msg, false);
            if (userInitiated) {
              recordUserAlert("WARN", "Laptop Update Deferred", msg);
            }
            return false;
          }
          Path marker =
              isTrayRelaunchArgs(args)
                  ? LaptopUpdateStateStore.relaunchMarkerPath(pullPipeline.stateDir())
                  : null;
          updater.installStagedUpdate(
              runningJar,
              stagedPath,
              staged.sha256(),
              args,
              preferJavaw,
              () -> appUpdateInstallBlockReason(true).isEmpty(),
              marker,
              () -> {
                LaptopUpdateStateStore.PendingSwap pending =
                    new LaptopUpdateStateStore.PendingSwap(
                        ver,
                        prevSha,
                        staged.version(),
                        staged.tagName(),
                        staged.sha256(),
                        runningJar.toAbsolutePath().normalize().toString(),
                        staged.stagedJarPath(),
                        GitHubReleaseUpdater.backupJarPathFor(runningJar).toString(),
                        clockMs.getAsLong(),
                        false);
                cachedLaptopUpdateState =
                    laptopUpdateStore.recordPendingSwap(ver, prevSha, repo, pending);
                pendingBox[0] = true;
              });
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Verified FluxTray "
                  + staged.version()
                  + " and scheduled restart (pending relaunch verification).",
              false);
          notify.notify(
              "INFO",
              "Restarting FluxTray",
              "Installing verified FluxTray "
                  + staged.version()
                  + " and verifying after relaunch.");
          if (onRestart != null) {
            onRestart.run();
          }
          return true;
        } catch (IllegalStateException busyEx) {
          String msg = sanitizeSetupError(busyEx);
          if (pendingBox[0]) {
            cachedLaptopUpdateState =
                laptopUpdateStore.clearPendingSwapOnLaunchFailure(ver, prevSha, repo, false, msg);
          }
          attempt.finish(AttemptJournal.AttemptResult.HELD, "BUSY", msg, false);
          if (userInitiated) {
            recordUserAlert("WARN", "Laptop Update Deferred", msg);
          }
          return false;
        } catch (Exception ex) {
          String msg = sanitizeSetupError(ex);
          if (!Files.isRegularFile(stagedPath)) {
            cachedLaptopUpdateState = laptopUpdateStore.clearStaged(ver, prevSha, repo, msg);
          } else if (!pendingBox[0]) {
            cachedLaptopUpdateState =
                laptopUpdateStore.recordCheckFailure(ver, prevSha, repo, false, msg);
          }
          if (pendingBox[0]) {
            cachedLaptopUpdateState =
                laptopUpdateStore.clearPendingSwapOnLaunchFailure(ver, prevSha, repo, false, msg);
          }
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", msg, false);
          if (userInitiated) {
            recordUserAlert("ERROR", "Laptop Update Install Failed", msg);
          }
          return false;
        } finally {
          updateCheckQueued.set(false);
          savingDetail = "";
          setBusySyncing(false);
          emitStatus();
        }
      });
    } catch (RuntimeException ex) {
      updateCheckQueued.set(false);
      emitStatus();
      throw ex;
    }
  }

  /**
   * Validates {@code FluxTray.jar.bak} and schedules a swap back to it strictly when idle and safe.
   * Performs zero network calls.
   */
  public Future<Boolean> submitRecoverLaptopUpdateBackup(boolean userInitiated) {
    Optional<String> blocked = appUpdateInstallBlockReason(false);
    if (blocked.isPresent()) {
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Backup Recovery Deferred",
            "Cannot recover backup right now: " + blocked.get() + ".");
      }
      return CompletableFuture.completedFuture(false);
    }
    Path runningJar = this.laptopRunningJar;
    if (runningJar == null || runningJar.getParent() == null) {
      if (userInitiated) {
        recordUserAlert("WARN", "Backup Recovery Unavailable", "Running FluxTray.jar not found.");
      }
      return CompletableFuture.completedFuture(false);
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Backup Recovery Deferred",
            "A laptop update operation is already in progress.");
      }
      return CompletableFuture.completedFuture(false);
    }
    Optional<String> blockedAfterLock = appUpdateInstallBlockReason(true);
    if (blockedAfterLock.isPresent()) {
      updateCheckQueued.set(false);
      if (userInitiated) {
        recordUserAlert(
            "WARN",
            "Backup Recovery Deferred",
            "Cannot recover backup right now: " + blockedAfterLock.get() + ".");
      }
      return CompletableFuture.completedFuture(false);
    }
    emitStatus();
    GitHubReleaseUpdater updater = resolveLaptopUpdater();
    List<String> args = this.laptopRelaunchArgs;
    boolean preferJavaw = this.laptopPreferJavaw;
    Runnable onRestart = this.laptopOnRestartScheduled;
    try {
      return actionExecutor.submit(() -> {
        setBusySyncing(true);
        savingDetail = "Recovering FluxTray backup...";
        String ver = updater.currentVersion();
        String prevSha = computeFileShaQuietly(runningJar);
        String repo = updater.repoSlug();
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.APP_UPDATE,
                "laptop",
                repo,
                "backup",
                "Recover FluxTray.jar from backup");
        boolean[] pendingBox = {false};
        try {
          Optional<String> workerBlocked = appUpdateInstallBlockReason(true);
          if (workerBlocked.isPresent()) {
            String msg = "Deferred backup recovery: " + workerBlocked.get() + ".";
            attempt.finish(AttemptJournal.AttemptResult.HELD, "BUSY", msg, false);
            if (userInitiated) {
              recordUserAlert("WARN", "Backup Recovery Deferred", msg);
            }
            return false;
          }
          Path absTarget = runningJar.toAbsolutePath().normalize();
          Path backupJar = GitHubReleaseUpdater.backupJarPathFor(absTarget);
          Path recoverStage = absTarget.getParent().resolve(absTarget.getFileName() + ".recover");
          updater.recoverFromBackup(
              absTarget,
              args,
              preferJavaw,
              () -> appUpdateInstallBlockReason(true).isEmpty(),
              (backupSha, backupVer) -> {
                if (!backupVer.isEmpty()) {
                  attempt.setTargetVersion(backupVer);
                }
                LaptopUpdateStateStore.PendingSwap pending =
                    new LaptopUpdateStateStore.PendingSwap(
                        ver,
                        prevSha,
                        backupVer,
                        "",
                        backupSha,
                        absTarget.toString(),
                        recoverStage.toString(),
                        backupJar.toString(),
                        clockMs.getAsLong(),
                        true);
                cachedLaptopUpdateState =
                    laptopUpdateStore.recordPendingSwap(ver, prevSha, repo, pending);
                pendingBox[0] = true;
              });
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Validated FluxTray.jar.bak and scheduled recovery restart (pending verification).",
              false);
          notify.notify(
              "INFO",
              "Recovering Previous FluxTray",
              "Validated backup JAR; restarting FluxTray and verifying after relaunch.");
          if (onRestart != null) {
            onRestart.run();
          }
          return true;
        } catch (IllegalStateException busyEx) {
          String msg = sanitizeSetupError(busyEx);
          if (pendingBox[0]) {
            cachedLaptopUpdateState =
                laptopUpdateStore.clearPendingSwapOnLaunchFailure(ver, prevSha, repo, true, msg);
          }
          attempt.finish(AttemptJournal.AttemptResult.HELD, "BUSY", msg, false);
          if (userInitiated) {
            recordUserAlert("WARN", "Backup Recovery Deferred", msg);
          }
          return false;
        } catch (Exception ex) {
          String msg = sanitizeSetupError(ex);
          cachedLaptopUpdateState =
              laptopUpdateStore.clearPendingSwapOnLaunchFailure(ver, prevSha, repo, true, msg);
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", msg, false);
          if (userInitiated) {
            recordUserAlert("ERROR", "Backup Recovery Failed", msg);
          }
          return false;
        } finally {
          updateCheckQueued.set(false);
          savingDetail = "";
          setBusySyncing(false);
          emitStatus();
        }
      });
    } catch (RuntimeException ex) {
      updateCheckQueued.set(false);
      emitStatus();
      throw ex;
    }
  }

  private LaptopUpdateStateStore.LaptopUpdateView buildLaptopUpdateView(
      RobotSetupStateStore.SetupSession setupSession) {
    // Strictly read-only: called from EDT/1 Hz ticks, so never mutate disk or cached state here.
    Path jar = this.laptopRunningJar;
    boolean runningFromJar = jar != null && Files.isRegularFile(jar);
    boolean backupPresent =
        runningFromJar && Files.isRegularFile(GitHubReleaseUpdater.backupJarPathFor(jar));
    LaptopUpdateStateStore.LaptopUpdateState st = currentLaptopUpdateState();
    if (st.staged() != null) {
      boolean exists = false;
      try {
        exists = Files.isRegularFile(Path.of(st.staged().stagedJarPath()));
      } catch (RuntimeException ignored) {
      }
      if (!exists) {
        st =
            new LaptopUpdateStateStore.LaptopUpdateState(
                st.installedVersion(),
                st.installedSha256(),
                st.sourceRepo(),
                st.checkStatus() == LaptopUpdateStateStore.CheckStatus.STAGED_READY
                    ? LaptopUpdateStateStore.CheckStatus.NEVER_CHECKED
                    : st.checkStatus(),
                st.availableVersion(),
                st.availableTag(),
                st.lastCheckEpochMs(),
                st.lastSuccessfulCheckEpochMs(),
                st.lastError(),
                null,
                st.pendingSwap(),
                st.relaunchStatus(),
                st.relaunchMessage(),
                st.relaunchVerifiedAtEpochMs());
      }
    }
    return new LaptopUpdateStateStore.LaptopUpdateView(
        st,
        runningFromJar,
        laptopAutoUpdateEnabled,
        backupPresent,
        updateCheckQueued.get(),
        appUpdateInstallBlockReason(false, setupSession).orElse(""));
  }

  private LaptopUpdateStateStore.LaptopUpdateState currentLaptopUpdateState() {
    LaptopUpdateStateStore.LaptopUpdateState st = cachedLaptopUpdateState;
    if (st == null) {
      st = laptopUpdateStore.loadOrInitial(currentAppVersion(), currentUpdateSourceRepo());
      cachedLaptopUpdateState = st;
    }
    return st;
  }

  private GitHubReleaseUpdater resolveLaptopUpdater() {
    GitHubReleaseUpdater u = this.laptopUpdater;
    return u != null ? u : new GitHubReleaseUpdater();
  }

  private String currentAppVersion() {
    GitHubReleaseUpdater u = this.laptopUpdater;
    return u != null ? u.currentVersion() : ReleaseVersionHelper.detectCurrentVersion();
  }

  private String currentUpdateSourceRepo() {
    GitHubReleaseUpdater u = this.laptopUpdater;
    return u != null ? u.repoSlug() : GitHubReleaseUpdater.resolveDefaultRepo();
  }

  private String currentRunningJarSha() {
    String sha = this.cachedRunningJarSha;
    if ((sha == null || sha.isEmpty()) && this.laptopRunningJar != null) {
      sha = computeFileShaQuietly(this.laptopRunningJar);
      this.cachedRunningJarSha = sha;
    }
    return sha != null ? sha : "";
  }

  private static String computeFileShaQuietly(Path path) {
    if (path == null || !Files.isRegularFile(path)) {
      return "";
    }
    try {
      return ReleaseVersionHelper.sha256Hex(Files.readAllBytes(path));
    } catch (Exception ignored) {
      return "";
    }
  }

  private static boolean isTrayRelaunchArgs(List<String> args) {
    if (args == null || args.isEmpty()) {
      return true;
    }
    return args.stream().anyMatch("--tray"::equals);
  }

  private ConfigSwitcher.DrivingSettingsSnapshot buildDrivingSettingsSnapshot(
      DriveWatcher.StagedChange staged) {
    String propPlain = proposedDrivingPreset;
    ConfigSwitcher.SpeedCaps propCaps = proposedDrivingCaps;
    String propDetail = proposedDrivingDetail;
    if ((propPlain == null || propPlain.isBlank()) && staged != null) {
      propPlain = staged.sourceName();
      propCaps = null;
      propDetail = "Staged Drive update awaiting confirmation (not active on robot yet).";
    }
    return new ConfigSwitcher.DrivingSettingsSnapshot(
        knownDrivingPreset,
        ConfigSwitcher.formatPlainPresetName(knownDrivingPreset),
        knownDrivingChannel,
        knownDrivingVerification,
        knownDrivingCaps,
        knownDrivingDetail,
        propPlain,
        propCaps,
        propDetail,
        "");
  }

  public ProblemReportStore.ReportContext buildReportContext(long nowMs) {
    LiveStatusSnapshot snap = liveStatusSnapshot(nowMs);
    java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
    for (RunReceiptStore.RunReceipt r : snap.attentionReceipts()) {
      for (String item : r.missingItems()) {
        missing.add(r.runId() + ": " + item);
      }
    }
    for (AlertGrouper.AlertGroup ag : snap.unresolvedAlerts()) {
      missing.add("Alert " + ag.formatLine(ZoneId.systemDefault()));
    }
    String reportPreset = snap.drivingPreset();
    if ((reportPreset == null || reportPreset.isBlank() || "unknown".equalsIgnoreCase(reportPreset))
        && knownDrivingChannel != null
        && !knownDrivingChannel.isBlank()) {
      reportPreset = knownDrivingChannel + " (default; unverified)";
    }
    return new ProblemReportStore.ReportContext(
        snap.robotName(),
        snap.statusHeadline(),
        snap.lastContactEpochMs(),
        snap.runningCode(),
        reportPreset,
        attemptJournal.readLastVerifiedChange(),
        List.copyOf(missing),
        attemptJournal.listRecentAttempts(10));
  }

  public ProblemReportStore.ReportPreview previewProblemReport(List<String> symptoms, String note) {
    long now = clockMs.getAsLong();
    return problemReports.buildPreview(symptoms, note, buildReportContext(now), now);
  }

  public ProblemReportStore.ProblemReport saveProblemReport(
      List<String> symptoms, String note, boolean queueForTeamFolder) throws java.io.IOException {
    ProblemReportStore.ReportContext ctx = buildReportContext(clockMs.getAsLong());
    ProblemReportStore.ProblemReport report =
        problemReports.createReport(symptoms, note, ctx, queueForTeamFolder, List.of());
    if (queueForTeamFolder) {
      submitProblemReportFlushIfNeeded();
    }
    return report;
  }

  public List<ProblemReportStore.ProblemReport> flushQueuedProblemReports() {
    if (teamReportsDir == null) {
      return List.of();
    }
    return problemReports.flushQueued(teamReportsDir, codeDirForReports);
  }

  public RunPullPipeline.OutboxFlushResult flushPendingLogsOutbox() {
    Path codeGuard =
        codeDirForReports != null ? codeDirForReports : pullPipeline.hubRootDir().resolve("code");
    return pullPipeline.flushPendingLogsOutbox(logsDir(), codeGuard);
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

  /** Periodic 1 Hz tick handling FMS capture, pit FMS sync, practice auto-pull, and Drive poll. */
  public void tick(long nowMs) {
    lockout.claimFmsFieldCapture(nowMs).ifPresent(w -> submitFmsFieldCapture(w, nowMs));
    submitPendingFmsSyncIfIdle(nowMs);
    if (lockout.claimAutoLogPull(nowMs)) {
      submitAutoPull();
    }
    submitDrivePollIfIdle(nowMs);
    submitProblemReportFlushIfNeeded();
    submitLogsOutboxFlushIfNeeded();
    if (currentStatus(nowMs) != lastEmittedStatus) {
      emitStatus(nowMs);
    }
  }

  private void submitProblemReportFlushIfNeeded() {
    Path target = this.teamReportsDir;
    if (target == null
        || !problemReports.hasPendingDelivery()
        || !reportFlushQueued.compareAndSet(false, true)) {
      return;
    }
    actionExecutor.submit(() -> {
      try {
        problemReports.flushQueued(target, codeDirForReports);
      } catch (RuntimeException ex) {
        appendLog("WARN", "Problem report flush skipped: " + ex.getMessage());
      } finally {
        reportFlushQueued.set(false);
      }
    });
  }

  private void submitLogsOutboxFlushIfNeeded() {
    if (isDriving()
        || !pullPipeline.hasPendingLogsOutbox()
        || !outboxFlushQueued.compareAndSet(false, true)) {
      return;
    }
    actionExecutor.submit(() -> {
      try {
        RunPullPipeline.OutboxFlushResult res = flushPendingLogsOutbox();
        if (res.copiedCount() > 0) {
          appendLog(
              "INFO",
              "Copied "
                  + res.copiedCount()
                  + " queued local-outbox log archive(s) to team folder (not yet mentor"
                  + " confirmed).");
          emitStatus();
        }
      } catch (RuntimeException ex) {
        appendLog("WARN", "Logs outbox flush skipped: " + ex.getMessage());
      } finally {
        outboxFlushQueued.set(false);
      }
    });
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
    boolean prevEnabled = displayedEnabled.getAndSet(enabled);
    boolean prevFms = displayedFms.getAndSet(fms);
    lastContactEpochMs.set(nowMs);
    ntConfirmedOffFmsDisabled.set(!enabled && !fms);
    if ((prevEnabled || prevFms) && !enabled && !fms) {
      surfaceGroupedAlertsOnDisable();
    }
    emitStatus();
  }

  /** Records NT4 WebSocket liveness (including pings/pongs) without requiring value changes. */
  public void onNt4Activity(long nowMs) {
    if (!ntConnected.get()) {
      return;
    }
    lastContactEpochMs.set(nowMs);
    if (lastEmittedStatus == TrayStatus.STALE) {
      emitStatus(nowMs);
    }
  }

  /** Handles NT4 connect/disconnect transitions, keeping SSH activeHost synchronized. */
  public void onNt4ConnectionChanged(boolean connected, String connectedHost) {
    ntConnected.set(connected);
    ntConfirmedOffFmsDisabled.set(false);
    DriveWatcher dw = driveWatcher;
    if (connected) {
      lastContactEpochMs.set(0L);
      robot.preferHost(connectedHost);
      fmsSyncBackoff.reset();
      if (dw != null) {
        dw.onRobotConnected();
      }
    } else {
      if (dw != null) {
        dw.onRobotDisconnected();
      }
      boolean prevEnabled = displayedEnabled.getAndSet(false);
      boolean prevFms = displayedFms.getAndSet(false);
      long disconnectNowMs = clockMs.getAsLong();
      lockout.markFmsConnectionLost(disconnectNowMs);
      audioStateExecutor.execute(() -> {
        if (audio.isRecording()) {
          audio.onRobotStateChanged(false, disconnectNowMs);
        }
      });
      lockout
          .claimFmsFieldCapture(disconnectNowMs)
          .ifPresent(w -> submitFmsFieldCapture(w, disconnectNowMs));
      if (knownDrivingVerification == ConfigSwitcher.ValueVerification.VERIFIED) {
        knownDrivingVerification = ConfigSwitcher.ValueVerification.UNVERIFIED;
        knownDrivingDetail = "Disconnected — connect robot to re-verify.";
      }
      if (prevEnabled || prevFms) {
        surfaceGroupedAlertsOnDisable();
      }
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
        savingDetail = "Saving automatic run logs...";
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.LOG_PULL,
                knownRobotName,
                robot.controllerPlatform(),
                "",
                "Automatic post-disable log pull");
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
          CompletedRunBundle bundle =
              pullPipeline.pullRun(opts, robot, "AUTO_PULL", attempt.attemptId());
          if (bundle != null && bundle.zipArchive() != null) {
            attempt.finish(
                AttemptJournal.AttemptResult.SUCCESS,
                "0",
                "Saved " + bundle.zipArchive().getFileName());
            notify.notify(
                "INFO",
                "FluxTray Auto-Pull Complete",
                "Saved " + bundle.zipArchive().getFileName() + " to " + logsDir);
          } else {
            attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "No new logs to pull.");
          }
        } catch (Exception ex) {
          refreshMetadataAfterNonDrivingFailure(attempt, ex);
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
          throw ex;
        } finally {
          savingDetail = "";
          setBusySyncing(false);
        }
      } catch (Exception ex) {
        recordBackgroundAlert("ERROR", "FluxTray Auto-Pull Failed", ex.getMessage());
      }
    });
  }

  public Future<?> submitDrivePollIfIdle() {
    return submitDrivePollIfIdle(clockMs.getAsLong());
  }

  private String resolveDrivePollStatusNote(DriveWatcher dw) {
    if (dw == null) {
      return "Drive watcher not active.";
    }
    if (autoDeployPaused.get()) {
      return "Update checking is paused (uncheck Code (Advanced) -> Pause Update Checking to"
          + " resume).";
    }
    if (lockout.isEnabled()) {
      return "Skipped while robot is Enabled.";
    }
    if (lockout.isFmsAttached()) {
      return "Skipped while connected to FMS.";
    }
    if (pendingFmsCount.get() > 0 && ntConnected.get() && !ntConfirmedOffFmsDisabled.get()) {
      return "Waiting for off-FMS Disabled confirmation before polling Drive.";
    }
    String err = lastDrivePollErrorMsg;
    if (err != null && !err.isBlank()) {
      return "Drive error: " + err;
    }
    String note = lastDrivePollStatusNote;
    return note != null ? note : "";
  }

  public Future<?> submitManualDriveCheckNow() {
    DriveWatcher dw = driveWatcher;
    if (dw == null) {
      lastDrivePollStatusNote = "Drive watcher not active.";
      emitStatus();
      return CompletableFuture.completedFuture(null);
    }
    if (autoDeployPaused.get()
        || lockout.isEnabled()
        || lockout.isFmsAttached()
        || (pendingFmsCount.get() > 0 && ntConnected.get() && !ntConfirmedOffFmsDisabled.get())) {
      lastDrivePollStatusNote = resolveDrivePollStatusNote(dw);
      emitStatus();
      return CompletableFuture.completedFuture(null);
    }
    return actionExecutor.submit(() -> {
      try {
        if (autoDeployPaused.get()
            || lockout.isEnabled()
            || lockout.isFmsAttached()
            || (pendingFmsCount.get() > 0
                && ntConnected.get()
                && !ntConfirmedOffFmsDisabled.get())) {
          lastDrivePollStatusNote = resolveDrivePollStatusNote(dw);
          return;
        }
        PollOutcome outcome = dw.pollOnceClearingBackoff(clockMs.getAsLong());
        lastDrivePollErrorMsg = null;
        lastDrivePollStatusNote = "";
        if (outcome.action() != DriveWatcher.ActionType.NONE) {
          appendLog("INFO", "DriveWatcher " + outcome.action() + ": " + outcome.summary());
        }
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        lastDrivePollErrorMsg = msg;
        recordUserAlert("ERROR", "FluxTray Drive Sync Error", msg);
      } finally {
        emitStatus();
      }
    });
  }

  public Future<?> submitDrivePollIfIdle(long nowMs) {
    DriveWatcher dw = driveWatcher;
    if (dw == null
        || autoDeployPaused.get()
        || lockout.isEnabled()
        || lockout.isFmsAttached()
        || (pendingFmsCount.get() > 0 && ntConnected.get() && !ntConfirmedOffFmsDisabled.get())) {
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
        lastDrivePollStatusNote = "";
        if (outcome.action() != DriveWatcher.ActionType.NONE) {
          appendLog("INFO", "DriveWatcher " + outcome.action() + ": " + outcome.summary());
        }
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        if (!msg.equals(lastDrivePollErrorMsg)) {
          lastDrivePollErrorMsg = msg;
        }
        recordBackgroundAlert("ERROR", "FluxTray Drive Sync Error", msg);
      } finally {
        drivePollQueued.set(false);
      }
    });
  }

  public Future<?> submitManualSyncPendingFms() {
    return actionExecutor.submit(() -> {
      fmsSyncBackoff.reset();
      executePendingFmsSync(true, clockMs.getAsLong());
    });
  }

  Future<?> submitPendingFmsSyncIfIdle(long nowMs) {
    if (pendingFmsCount.get() <= 0
        || !ntConnected.get()
        || !ntConfirmedOffFmsDisabled.get()
        || lockout.isEnabled()
        || lockout.isFmsAttached()
        || fmsSyncBackoff.isBackedOff(nowMs)
        || !fmsSyncQueued.compareAndSet(false, true)) {
      return null;
    }
    return actionExecutor.submit(() -> {
      try {
        if (lockout.isEnabled() || lockout.isFmsAttached() || !ntConfirmedOffFmsDisabled.get()) {
          return;
        }
        executePendingFmsSync(false, nowMs);
      } finally {
        fmsSyncQueued.set(false);
      }
    });
  }

  private Future<?> submitFmsFieldCapture(FmsRunWindow window, long triggerNowMs) {
    return actionExecutor.submit(() -> {
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.FMS_FIELD_CAPTURE,
              knownRobotName,
              robot.controllerPlatform(),
              "",
              "FMS field-side local capture");
      int before = pendingFmsCount.get();
      FmsPitSync.captureClaimedFieldRun(
          window,
          triggerNowMs,
          audioStateExecutor,
          audio,
          () -> ntConnected.get() && lockout.isEnabled(),
          pullPipeline,
          dsLogDir,
          clockMs,
          fmsSyncBackoff,
          this::refreshPendingFmsCountQuietly,
          notify,
          this::emitStatus,
          (lvl, msg) -> {
            attempt.recordOutput(msg);
            appendLog(lvl, msg);
          });
      int after = pendingFmsCount.get();
      if (after > before) {
        attempt.finish(
            AttemptJournal.AttemptResult.SUCCESS,
            "0",
            "Saved local FMS field run (" + after + " pending pit sync).");
      } else {
        attempt.finish(
            AttemptJournal.AttemptResult.FAILED,
            "ERROR",
            "FMS field-side capture did not increase pending run count.");
      }
    });
  }

  private void executePendingFmsSync(boolean manual, long nowMs) {
    setBusySyncing(true);
    savingDetail = "Syncing pending FMS match logs...";
    int before = pendingFmsCount.get();
    AttemptJournal.AttemptHandle attempt =
        (manual || before > 0)
            ? attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.FMS_PIT_SYNC,
                knownRobotName,
                robot.controllerPlatform(),
                "",
                (manual ? "Manual" : "Auto") + " FMS pit sync (" + before + " pending)")
            : null;
    AtomicBoolean sawError = new AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicReference<String> lastErrorMsg =
        new java.util.concurrent.atomic.AtomicReference<>("");
    NotificationSink wrappedNotify =
        (lvl, title, msg) -> {
          if ("ERROR".equalsIgnoreCase(lvl)) {
            sawError.set(true);
            lastErrorMsg.set(title + ": " + msg);
          }
          if (attempt != null) {
            attempt.recordOutput("[" + lvl + "] " + title + ": " + msg);
          }
          recordAlert(lvl, title, msg, manual);
        };
    try {
      FmsPitSync.runSyncAndNotify(
          pullPipeline,
          robot,
          logsDir,
          fmsSyncBackoff,
          manual,
          nowMs,
          pendingFmsCount::set,
          wrappedNotify,
          (lvl, msg) -> {
            if (attempt != null) {
              attempt.recordOutput(msg);
            }
            appendLog(lvl, msg);
          });
      int after = refreshPendingFmsCountQuietly();
      if (attempt != null) {
        if (sawError.get()) {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", lastErrorMsg.get(), false);
        } else {
          int synced = Math.max(0, before - after);
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Synced " + synced + " FMS run(s); " + after + " remaining pending.",
              false);
        }
      }
    } catch (Exception ex) {
      if (attempt != null) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage(), false);
      }
      throw ex;
    } finally {
      savingDetail = "";
      refreshPendingFmsCountQuietly();
      setBusySyncing(false);
      emitStatus();
    }
  }

  private int refreshPendingFmsCountQuietly() {
    try {
      int count = pullPipeline.countPendingFmsRuns(logsDir);
      pendingFmsCount.set(count);
      return count;
    } catch (Exception ex) {
      appendLog("WARN", "Failed to scan pending FMS runs: " + ex.getMessage());
      return pendingFmsCount.get();
    }
  }

  public Future<?> submitManualPull() {
    return submitManualPullAndResolve(null, true);
  }

  /** Downloads all robot logs regardless of prior sync history (mentor full pull). */
  public Future<?> submitManualFullPull() {
    return submitManualPullAndResolve(null, false);
  }

  public Future<?> submitManualPullAndResolve(String receiptIdToAck) {
    return submitManualPullAndResolve(receiptIdToAck, true);
  }

  private Future<?> submitManualPullAndResolve(String receiptIdToAck, boolean incrementalOnly) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      savingDetail = incrementalOnly ? "Pulling new robot logs..." : "Pulling all robot logs...";
      progressTracker.beginPhase("pull", savingDetail, 1, 1, 0L, 0L);
      robot.setTransferProgressListener(
          (done, total) -> progressTracker.updateBytes(done, total, savingDetail));
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.LOG_PULL,
              knownRobotName,
              robot.controllerPlatform(),
              "",
              incrementalOnly ? "Manual log pull (incremental)" : "Manual log pull (full)");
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
                incrementalOnly,
                false);
        CompletedRunBundle bundle =
            pullPipeline.pullRun(opts, robot, "MANUAL_PULL", attempt.attemptId());
        if (bundle != null && bundle.zipArchive() != null) {
          if (receiptIdToAck != null && !receiptIdToAck.isBlank()) {
            receiptStore.acknowledge(receiptIdToAck);
          }
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Saved " + bundle.zipArchive().getFileName());
          notify.notify(
              "INFO", "FluxTray Pull Complete", "Saved " + bundle.zipArchive().getFileName());
        } else {
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "No logs returned.");
        }
      } catch (Exception ex) {
        refreshMetadataAfterNonDrivingFailure(attempt, ex);
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
        notify.notify("ERROR", "Pull Logs Failed", ex.getMessage());
      } finally {
        robot.setTransferProgressListener(null);
        progressTracker.finishCurrentPhase(false);
        savingDetail = "";
        setBusySyncing(false);
      }
    });
  }

  /** Retries only missing or failed artifacts for one saved receipt (respects Enabled/FMS lock). */
  public Future<RunPullPipeline.RetryMissingResult> submitRetryMissingForReceipt(String receiptId) {
    return actionExecutor.submit(() -> {
      Optional<RunReceiptStore.RunReceipt> found = receiptStore.findById(receiptId);
      if (found.isEmpty()) {
        recordUserAlert("WARN", "Run Not Found", "Could not find receipt " + receiptId + ".");
        return new RunPullPipeline.RetryMissingResult(null, false, "Receipt not found.");
      }
      RunReceiptStore.RunReceipt receipt = found.get();
      setBusySyncing(true);
      savingDetail = "Retrying missing files for " + receipt.runId() + "...";
      progressTracker.beginPhase("pull", "Retrying missing files", 1, 1, 0L, 0L);
      robot.setTransferProgressListener(
          (done, total) -> progressTracker.updateBytes(done, total, "Retrying missing files"));
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.LOG_PULL,
              receipt.robotId().isBlank() ? knownRobotName : receipt.robotId(),
              robot.controllerPlatform(),
              receipt.runId(),
              "Retry missing files for " + receipt.runId());
      try {
        RunPullPipeline.RetryMissingResult res =
            pullPipeline.retryMissingForReceipt(receipt, dsLogDir, logsDir(), robot);
        refreshPendingFmsCountQuietly();
        attempt.finish(
            res.receipt().needsAttention()
                ? AttemptJournal.AttemptResult.FAILED
                : AttemptJournal.AttemptResult.SUCCESS,
            res.recoveredAny() ? "0" : "NO_CHANGE",
            res.summary());
        recordUserAlert(res.recoveredAny() ? "INFO" : "WARN", "Retry Missing Files", res.summary());
        return res;
      } catch (Exception ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", msg);
        recordUserAlert("ERROR", "Retry Missing Files Failed", msg);
        return new RunPullPipeline.RetryMissingResult(receipt, false, msg);
      } finally {
        robot.setTransferProgressListener(null);
        progressTracker.finishCurrentPhase(false);
        savingDetail = "";
        setBusySyncing(false);
      }
    });
  }

  public Future<RobotSetupStateStore.TargetProbeResult> submitProbeSetupTarget(
      String robotId, String host, Path stablePackageZip) {
    return submitProbeSetupTarget(robotId, host, stablePackageZip, null);
  }

  /** Probes a target controller for guided setup without performing any remote write. */
  public Future<RobotSetupStateStore.TargetProbeResult> submitProbeSetupTarget(
      String robotId,
      String host,
      Path stablePackageZip,
      Consumer<RobotSetupStateStore.TargetProbeResult> onResult) {
    return submitProbeSetupTarget(
        robotId,
        host,
        stablePackageZip,
        RobotSetupStateStore.SetupMode.FULL_STABLE,
        false,
        onResult);
  }

  /** Probes a target controller with explicit setup mode and replacement override flag. */
  public Future<RobotSetupStateStore.TargetProbeResult> submitProbeSetupTarget(
      String robotId,
      String host,
      Path stablePackageZip,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      Consumer<RobotSetupStateStore.TargetProbeResult> onResult) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      savingDetail = "Checking robot target...";
      progressTracker.beginPhase("probe", "Checking robot (read-only)", 1, 1, 0L, 15_000L);
      String prevHost = robot.activeHost();
      RobotSetupStateStore.TargetProbeResult result = null;
      boolean acquiredPin = false;
      try {
        if (host != null && !host.isBlank() && TrayBootstrapConsole.isSafeHostOrBlank(host)) {
          robot.preferHost(host.trim());
        }
        if (robot.transport().pinnedHost() == null) {
          robot.pinDiscoveredHost(
              java.time.Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC));
          acquiredPin = (robot.transport().pinnedHost() != null);
        }
        result =
            RobotSetupStateStore.probeTarget(
                robotId,
                host,
                robot,
                stablePackageZip,
                lockout,
                setupMode,
                deployer.laptopId(),
                false,
                allowSerialReplacement,
                null);
        if (result.reachable()) {
          missingHeartbeatDetected = result.heartbeatMissing();
        }
        if (!result.allowsProceed()
            && result.verdict() != RobotSetupStateStore.TargetMatchVerdict.INVALID_INPUT) {
          Optional<RobotSetupStateStore.SetupSession> existing = setupStore.load();
          boolean shouldRecord =
              existing.isEmpty()
                  || (existing
                          .get()
                          .sameTarget(
                              result.intendedRobotId(), result.host(), result.expectedPlatform())
                      && existing.get().status() != RobotSetupStateStore.SessionStatus.COMPLETE);
          if (shouldRecord) {
            setupStore.startOrResume(
                result.intendedRobotId(),
                result.host(),
                result.expectedPlatform(),
                stablePackageZip != null ? stablePackageZip.toAbsolutePath().toString() : "",
                RobotSetupStateStore.SessionStatus.BLOCKED_WRONG_TARGET,
                result.explanation(),
                autoDeployPaused.get(),
                existing
                    .map(RobotSetupStateStore.SetupSession::autoDeployWasPausedBefore)
                    .orElse(false));
          }
        }
        return result;
      } catch (Exception ex) {
        String msg = sanitizeSetupError(ex);
        result =
            new RobotSetupStateStore.TargetProbeResult(
                robotId != null ? robotId.trim() : "",
                host != null ? host.trim() : "",
                robot.controllerPlatform(),
                false,
                "",
                "",
                "Probe error",
                true,
                false,
                "",
                "",
                "",
                "",
                "",
                false,
                msg,
                RobotSetupStateStore.TargetMatchVerdict.INVALID_INPUT,
                "STOP: " + msg);
        return result;
      } finally {
        if (acquiredPin) {
          robot.unpinHost();
        }
        if (prevHost != null && !prevHost.isBlank()) {
          robot.preferHost(prevHost);
        }
        progressTracker.finishCurrentPhase(result != null && result.reachable());
        savingDetail = "";
        setBusySyncing(false);
        if (onResult != null && result != null) {
          onResult.accept(result);
        }
      }
    });
  }

  /** Runs guided robot setup after re-probing target match, persisting each verified step. */
  public Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        RobotSetupStateStore.SetupMode.FULL_STABLE,
        false,
        null,
        progressListener,
        onDone,
        new RobotBootstrapper(),
        null);
  }

  public Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        null,
        progressListener,
        onDone,
        new RobotBootstrapper(),
        null);
  }

  public Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      String parentAttemptId,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        parentAttemptId,
        progressListener,
        onDone,
        new RobotBootstrapper(),
        null);
  }

  Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone,
      RobotBootstrapper customBootstrapper,
      Path sshKeyPath) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        RobotSetupStateStore.SetupMode.FULL_STABLE,
        false,
        null,
        progressListener,
        onDone,
        customBootstrapper,
        sshKeyPath);
  }

  Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone,
      RobotBootstrapper customBootstrapper,
      Path sshKeyPath) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        null,
        progressListener,
        onDone,
        customBootstrapper,
        sshKeyPath);
  }

  Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      String parentAttemptId,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone,
      RobotBootstrapper customBootstrapper,
      Path sshKeyPath) {
    return submitRunGuidedRobotSetup(
        robotId,
        host,
        stablePackageZip,
        skipSshKey,
        forceDeploy,
        autoDeployWasPausedBefore,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        parentAttemptId,
        false,
        false,
        progressListener,
        onDone,
        customBootstrapper,
        sshKeyPath);
  }

  Future<RobotSetupStateStore.SetupSession> submitRunGuidedRobotSetup(
      String robotId,
      String host,
      Path stablePackageZip,
      boolean skipSshKey,
      boolean forceDeploy,
      boolean autoDeployWasPausedBefore,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      String parentAttemptId,
      boolean mentorApproved,
      boolean allowBlankControllerCommissioning,
      Consumer<String> progressListener,
      Consumer<RobotSetupStateStore.SetupSession> onDone,
      RobotBootstrapper customBootstrapper,
      Path sshKeyPath) {
    RobotSetupStateStore.SetupMode mode =
        setupMode != null ? setupMode : RobotSetupStateStore.SetupMode.FULL_STABLE;
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      savingDetail = "Initializing robot...";
      int totalSetupSteps = (stablePackageZip != null) ? 6 : 5;
      progressTracker.beginPhase("probe", "Checking robot target", 1, totalSetupSteps, 0L, 15_000L);
      robot.setTransferProgressListener(
          (done, total) -> progressTracker.updateBytes(done, total, null));
      deployer.setPhaseListener(phase -> {
        switch (phase) {
          case "upload" -> {
            savingDetail = "Uploading robot package...";
            progressTracker.beginPhase(
                "upload", "Uploading STABLE package", 4, totalSetupSteps, 0L, 0L);
          }
          case "deploy_swap" -> {
            savingDetail = "Installing robot settings...";
            progressTracker.finishCurrentPhase(false);
            progressTracker.beginPhase(
                "deploy_swap", "Installing robot settings", 4, totalSetupSteps, 0L, 0L);
          }
          case "restart" -> {
            savingDetail = "Restarting robot code...";
            progressTracker.finishCurrentPhase(true);
            progressTracker.beginPhase(
                "restart", "Waiting for robot restart", 5, totalSetupSteps, 0L, 60_000L);
          }
          case "verify_recovery" -> {
            savingDetail = "Saving and verifying recovery copy...";
            progressTracker.finishCurrentPhase(true);
            progressTracker.beginPhase(
                "verify", "Verifying recovery copy", 6, totalSetupSteps, 0L, 30_000L);
          }
          default -> {}
        }
      });
      Consumer<String> emit = progressListener != null ? progressListener : line -> {};
      String prevHost = robot.activeHost();
      boolean keepTargetHost = false;
      String pkgStr = stablePackageZip != null ? stablePackageZip.toAbsolutePath().toString() : "";
      String pkgName = stablePackageZip != null ? stablePackageZip.getFileName().toString() : "";
      RobotSetupStateStore.SetupSession session = null;
      String cleanParent =
          AttemptJournal.isSafeAttemptId(parentAttemptId) ? parentAttemptId.trim() : "";
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.INITIALIZE,
              robotId != null ? robotId.trim() : "",
              robot.controllerPlatform(),
              pkgName,
              mode == RobotSetupStateStore.SetupMode.IDENTITY_ONLY
                  ? "Guided Initialize Robot (Identity Only)"
                  : "Guided Initialize Robot",
              cleanParent);
      if (!attempt.saveStatus().saved()) {
        String msg =
            "Robot check blocked — Local attempt record is not writable ("
                + attempt.saveStatus().warning()
                + "). No controller changes were made.";
        emit.accept("ERROR: " + msg);
        if (!cleanParent.isEmpty()) {
          attemptJournal.recordLinkedOutcome(
              cleanParent,
              "initialize-blocked",
              "RECORD_UNWRITABLE",
              "Free disk space or fix write permissions on FluxTray state dir.",
              msg);
        }
        recordUserAlert("ERROR", "Initialize Robot Blocked", msg);
        session =
            new RobotSetupStateStore.SetupSession(
                robotId != null ? robotId.trim() : "",
                host != null ? host.trim() : "",
                robot.controllerPlatform(),
                pkgStr,
                RobotSetupStateStore.SetupStep.NOT_STARTED,
                RobotSetupStateStore.SessionStatus.FAILED,
                "",
                "",
                "",
                msg,
                clockMs.getAsLong(),
                autoDeployPaused.get(),
                autoDeployWasPausedBefore,
                attempt.effectiveAttemptId(),
                ProcessHandle.current().pid(),
                0L);
        return session;
      }
      boolean acquiredPin = false;
      try {
        if (host != null && !host.isBlank() && TrayBootstrapConsole.isSafeHostOrBlank(host)) {
          robot.preferHost(host.trim());
        }
        if (robot.transport().pinnedHost() == null) {
          robot.pinDiscoveredHost(
              java.time.Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC));
          acquiredPin = (robot.transport().pinnedHost() != null);
        }
        emit.accept(
            "Re-checking target controller, serial, package, and ownership before any write...");
        RobotSetupStateStore.TargetProbeResult probe =
            RobotSetupStateStore.probeTarget(
                robotId,
                host,
                robot,
                stablePackageZip,
                lockout,
                mode,
                deployer.laptopId(),
                forceDeploy,
                allowSerialReplacement,
                expectedHardwareSerial);
        if (!probe.allowsProceed()) {
          emit.accept(probe.explanation());
          session =
              setupStore.startOrResume(
                  probe.intendedRobotId(),
                  probe.host(),
                  probe.expectedPlatform(),
                  pkgStr,
                  RobotSetupStateStore.SessionStatus.BLOCKED_WRONG_TARGET,
                  probe.explanation(),
                  autoDeployPaused.get(),
                  autoDeployWasPausedBefore,
                  attempt.effectiveAttemptId());
          String reasonCode =
              probe.verdict() == RobotSetupStateStore.TargetMatchVerdict.BLOCKED_OTHER_LAPTOP
                  ? "OVERWRITE_GUARD"
                  : probe.verdict().name();
          String next = "Resolve the reported target/safety issue and click Check Target again.";
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.HELD, reasonCode, probe.explanation());
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-blocked", reasonCode, next, probe.explanation());
          }
          recordUserAlert("WARN", "Initialize Robot Blocked", probe.explanation());
          return session;
        }
        if (probe.requiresInteractiveSsh() && !skipSshKey) {
          String msg =
              "Passwordless SSH is not verified yet on "
                  + probe.host()
                  + ". Run the separate mentor SSH prerequisite ('"
                  + TrayLabels.BTN_OPEN_SSH_CONSOLE
                  + "'), then click 'Check Target' again before initializing.";
          String next =
              "Complete the separate mentor SSH prerequisite, then click Check Target again.";
          emit.accept(msg);
          session =
              setupStore.startOrResume(
                  probe.intendedRobotId(),
                  probe.host(),
                  probe.expectedPlatform(),
                  pkgStr,
                  RobotSetupStateStore.SessionStatus.PAUSED_CANCELLED,
                  msg,
                  autoDeployPaused.get(),
                  autoDeployWasPausedBefore,
                  attempt.effectiveAttemptId());
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.HELD, "NEEDS_SSH_ACCESS", msg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-needs-ssh", "NEEDS_SSH_ACCESS", next, msg);
          }
          return session;
        }

        final RobotSetupStateStore.SetupSession[] box = {
          setupStore.startOrResume(
              probe.intendedRobotId(),
              probe.host(),
              probe.expectedPlatform(),
              pkgStr,
              RobotSetupStateStore.SessionStatus.IN_PROGRESS,
              "Target confirmed; checking pending logs before any write.",
              autoDeployPaused.get(),
              autoDeployWasPausedBefore,
              attempt.effectiveAttemptId())
        };
        if (!setupStore.lastSaveSucceeded()) {
          String msg =
              "Robot check blocked — Setup session record is not writable. Free disk space or fix"
                  + " permissions and retry; no controller changes were made.";
          emit.accept("ERROR: " + msg);
          attempt.setNextAction("Free disk space or fix write permissions on FluxTray state dir.");
          attempt.finish(AttemptJournal.AttemptResult.HELD, "RECORD_UNWRITABLE", msg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-blocked", "HELD", "Fix local state dir permissions.", msg);
          }
          recordUserAlert("ERROR", "Initialize Robot Blocked", msg);
          session =
              new RobotSetupStateStore.SetupSession(
                  probe.intendedRobotId(),
                  probe.host(),
                  probe.expectedPlatform(),
                  pkgStr,
                  box[0].lastVerifiedStep(),
                  RobotSetupStateStore.SessionStatus.FAILED,
                  probe.detectedRobotId(),
                  probe.hardwareSerial(),
                  box[0].seededVersion(),
                  msg,
                  clockMs.getAsLong(),
                  autoDeployPaused.get(),
                  autoDeployWasPausedBefore,
                  attempt.effectiveAttemptId(),
                  box[0].pid(),
                  box[0].processStartEpochMs());
          return session;
        }
        box[0] =
            setupStore.advanceVerifiedStep(
                box[0],
                RobotSetupStateStore.SetupStep.TARGET_CONFIRMED,
                RobotSetupStateStore.SessionStatus.IN_PROGRESS,
                "Confirmed "
                    + probe.intendedRobotId()
                    + " ("
                    + probe.expectedPlatform()
                    + (probe.hardwareSerial().isBlank() ? "" : ", serial=" + probe.hardwareSerial())
                    + ").",
                probe.detectedRobotId(),
                probe.hardwareSerial(),
                "");
        emit.accept(
            "Target confirmed: "
                + probe.intendedRobotId()
                + " @ "
                + probe.host()
                + (probe.hardwareSerial().isBlank()
                    ? ""
                    : " (serial=" + probe.hardwareSerial() + ")"));

        RobotBootstrapper.PreWriteAction preWriteBackup =
            recoveryOps -> {
              savingDetail = "Backing up robot logs...";
              progressTracker.beginPhase(
                  "backup", "Backing up robot logs", 2, totalSetupSteps, 0L, 0L);
              emit.accept("Checking pending robot logs before writing or restarting...");
              attempt.recordPhase("backup-logs", "Checking pending logs before initialization");
              long nowMs = clockMs.getAsLong();
              Path codeGuard =
                  codeDirForReports != null
                      ? codeDirForReports
                      : pullPipeline.hubRootDir().resolve("code");
              try {
                RunPullPipeline.PreMutationBackupResult backupRes =
                    pullPipeline.pullPreMutationLogs(
                        new PullOptions(
                            "preinit_" + nowMs,
                            null,
                            "",
                            "",
                            dsLogDir,
                            logsDir(),
                            null,
                            null,
                            nowMs,
                            false,
                            true,
                            true),
                        recoveryOps,
                        "PRE_MUTATION_PULL",
                        attempt.effectiveAttemptId(),
                        codeGuard,
                        false);
                emit.accept("    " + backupRes.message());
                attempt.recordPhase("backup-logs", backupRes.message());
              } catch (IllegalStateException lockoutEx) {
                String msg = lockoutEx.getMessage() != null ? lockoutEx.getMessage() : "";
                if (lockout.isEnabled()
                    || lockout.isFmsAttached()
                    || msg.toUpperCase(Locale.ROOT).contains("LOCKOUT")) {
                  throw lockoutEx;
                }
                throw new PackageDeployer.BackupFailedException(
                    "Backup blocked — " + msg, lockoutEx);
              } catch (Exception pullEx) {
                throw new PackageDeployer.BackupFailedException(
                    "Backup blocked — "
                        + (pullEx.getMessage() != null ? pullEx.getMessage() : pullEx.toString()),
                    pullEx);
              }
            };

        String lockedSerial =
            !probe.hardwareSerial().isBlank() ? probe.hardwareSerial() : expectedHardwareSerial;
        RobotBootstrapper bootstrapper =
            customBootstrapper != null ? customBootstrapper : new RobotBootstrapper();
        RobotSetupStateStore.SetupGuardPolicy guardPolicy =
            RobotSetupStateStore.SetupGuardPolicy.strict(
                setupStore,
                mentorApproved,
                allowBlankControllerCommissioning,
                allowSerialReplacement);
        RobotBootstrapper.BootstrapResult res =
            bootstrapper.bootstrap(
                probe.intendedRobotId(),
                robot,
                deployer,
                sshKeyPath,
                skipSshKey,
                stablePackageZip,
                forceDeploy,
                mode,
                allowSerialReplacement,
                lockedSerial,
                preWriteBackup,
                line -> {
                  attempt.recordOutput(line);
                  emit.accept(line);
                },
                (reached, detail) -> {
                  box[0] =
                      setupStore.advanceVerifiedStep(
                          box[0],
                          reached,
                          RobotSetupStateStore.SessionStatus.IN_PROGRESS,
                          detail,
                          probe.intendedRobotId(),
                          "",
                          "");
                  if (reached == RobotSetupStateStore.SetupStep.SSH_KEY_VERIFIED) {
                    progressTracker.beginPhase(
                        "identity", "Writing robot identity", 3, totalSetupSteps, 0L, 15_000L);
                  } else if (reached == RobotSetupStateStore.SetupStep.IDENTITY_WRITTEN
                      && stablePackageZip == null) {
                    progressTracker.beginPhase(
                        "restart", "Waiting for robot restart", 4, totalSetupSteps, 0L, 60_000L);
                  } else if (reached == RobotSetupStateStore.SetupStep.RESTARTED) {
                    progressTracker.finishCurrentPhase(true);
                    progressTracker.beginPhase(
                        "verify", "Verifying setup", totalSetupSteps, totalSetupSteps, 0L, 30_000L);
                  }
                },
                guardPolicy);
        String seededVer =
            (res.stablePromoted() && res.seededStableStamp() != null)
                ? res.seededStableStamp().packageName() + " git=" + res.seededStableStamp().gitSha()
                : "";
        knownRobotName = res.robotId();
        attempt.setObservedRobot(res.robotId());
        if (!seededVer.isBlank()) {
          attempt.setObservedVersion(seededVer);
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
          keepTargetHost = true;
          missingHeartbeatDetected = false;
          String baselineWarn =
              FluxTrayMain.trySaveVerifiedBaseline(
                  setupStore,
                  deployer.laptopId(),
                  res.robotId(),
                  res.hardwareSerial(),
                  robot,
                  stablePackageZip,
                  res.seededStableStamp(),
                  effectiveCfg,
                  clockMs.getAsLong());
          String serialPart = res.hardwareSerial().isBlank() ? "UNKNOWN" : res.hardwareSerial();
          String nextAction =
              RobotSetupStateStore.RUN_GET_READY_NOTICE + " " + RobotSetupStateStore.ENABLE_NOTICE;
          String doneMsg =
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
          session =
              setupStore.advanceVerifiedStep(
                  box[0],
                  RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
                  RobotSetupStateStore.SessionStatus.COMPLETE,
                  doneMsg,
                  res.robotId(),
                  res.hardwareSerial(),
                  seededVer);
          String verifiedCfgSha =
              (res.seededStableStamp() != null && !res.seededStableStamp().configSha().isBlank())
                  ? res.seededStableStamp().configSha()
                  : "unknown";
          applyDrivingVerification(true, verifiedCfgSha, "STABLE", null);
          attempt.setNextAction(nextAction);
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", doneMsg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-complete", "ROBOT_SETUP_VERIFIED", nextAction, doneMsg);
          }
          emit.accept("Effective config : " + effectiveCfg);
          emit.accept(
              "Recovery copy    : " + recoveryCopy.state() + " (" + recoveryCopy.summary() + ")");
          emit.accept(doneMsg);
          recordUserAlert("INFO", "Robot setup verified", doneMsg);
        } else if (fullVerified) {
          keepTargetHost = true;
          missingHeartbeatDetected = false;
          String doneMsg =
              "Identity only for "
                  + res.robotId()
                  + " (no STABLE package seeded; run full Initialize Robot with a clean STABLE"
                  + " package) [checked "
                  + checkedIso
                  + "].";
          String next = "Run full Initialize Robot with a clean STABLE package.";
          session =
              setupStore.advanceVerifiedStep(
                  box[0],
                  RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
                  RobotSetupStateStore.SessionStatus.IDENTITY_ONLY_COMPLETE,
                  doneMsg,
                  res.robotId(),
                  res.hardwareSerial(),
                  "");
          applyDrivingVerification(true, "unknown", "", null);
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", doneMsg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-identity-only", "IDENTITY_ONLY", next, doneMsg);
          }
          emit.accept(doneMsg);
          recordUserAlert("INFO", "Identity only", doneMsg);
        } else if (res.installedOrRestarted()) {
          keepTargetHost = true;
          missingHeartbeatDetected = true;
          String detail =
              !readbackFailure.isBlank()
                  ? readbackFailure
                  : ((res.verificationDetail() != null && !res.verificationDetail().isBlank())
                      ? res.verificationDetail()
                      : "new program instance and recovery copy are still unverified");
          String unvMsg =
              PostRestartVerifier.UNVERIFIED_PREFIX
                  + ": setup did not verify "
                  + res.robotId()
                  + " ("
                  + detail
                  + ") [checked "
                  + checkedIso
                  + "].";
          String next = "Keep robot Disabled, check status once reconnected, and retry.";
          session =
              setupStore.advanceVerifiedStep(
                  box[0],
                  box[0].lastVerifiedStep(),
                  RobotSetupStateStore.SessionStatus.COMPLETE_UNVERIFIED,
                  unvMsg,
                  res.robotId(),
                  res.hardwareSerial(),
                  seededVer);
          applyDrivingVerification(false, "unknown", "", null);
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "UNVERIFIED", unvMsg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-unverified", "INSTALLED_NOT_VERIFIED", next, unvMsg);
          }
          emit.accept(unvMsg);
          recordUserAlert("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unvMsg);
        } else {
          keepTargetHost = true;
          missingHeartbeatDetected = true;
          String detail =
              (res.verificationDetail() != null && !res.verificationDetail().isBlank())
                  ? res.verificationDetail()
                  : "verification did not pass";
          String blockedMsg = "Robot check blocked — " + detail + " [checked " + checkedIso + "].";
          String next = "Fix the reported issue and re-run Initialize Robot.";
          session =
              setupStore.advanceVerifiedStep(
                  box[0],
                  box[0].lastVerifiedStep(),
                  RobotSetupStateStore.SessionStatus.FAILED,
                  blockedMsg,
                  res.robotId(),
                  res.hardwareSerial(),
                  seededVer);
          applyDrivingVerification(false, "unknown", "", null);
          attempt.setNextAction(next);
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "BLOCKED", blockedMsg);
          if (!cleanParent.isEmpty()) {
            attemptJournal.recordLinkedOutcome(
                cleanParent, "initialize-blocked", "ROBOT_CHECK_BLOCKED", next, blockedMsg);
          }
          emit.accept(blockedMsg);
          recordUserAlert("WARN", "Robot check blocked", blockedMsg);
        }
        return session;
      } catch (RobotBootstrapper.SshAccessRequiredException sshEx) {
        String msg = "Robot check blocked — " + sanitizeSetupError(sshEx);
        String next =
            "Complete the separate mentor SSH prerequisite, then click Check Target again.";
        emit.accept("ERROR: " + msg);
        session =
            setupStore.startOrResume(
                robotId != null ? robotId.trim() : "",
                host != null ? host.trim() : "",
                robot.controllerPlatform(),
                pkgStr,
                RobotSetupStateStore.SessionStatus.PAUSED_CANCELLED,
                msg,
                autoDeployPaused.get(),
                autoDeployWasPausedBefore,
                attempt.effectiveAttemptId());
        attempt.setNextAction(next);
        attempt.finish(AttemptJournal.AttemptResult.HELD, "NEEDS_SSH_ACCESS", msg);
        if (!cleanParent.isEmpty()) {
          attemptJournal.recordLinkedOutcome(
              cleanParent, "initialize-needs-ssh", "NEEDS_SSH_ACCESS", next, msg);
        }
        recordUserAlert("WARN", "Initialize Robot — SSH Prerequisite Required", msg);
        return session;
      } catch (PackageDeployer.BackupFailedException bfe) {
        String msg = sanitizeSetupError(bfe);
        emit.accept("ERROR: " + msg);
        Optional<RobotSetupStateStore.SetupSession> cur = setupStore.load();
        session =
            cur.isPresent()
                ? setupStore.advanceVerifiedStep(
                    cur.get(),
                    cur.get().lastVerifiedStep(),
                    RobotSetupStateStore.SessionStatus.FAILED,
                    msg,
                    "",
                    "",
                    "")
                : setupStore.startOrResume(
                    robotId != null ? robotId.trim() : "",
                    host != null ? host.trim() : "",
                    robot.controllerPlatform(),
                    pkgStr,
                    RobotSetupStateStore.SessionStatus.FAILED,
                    msg,
                    autoDeployPaused.get(),
                    autoDeployWasPausedBefore);
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
        if (!cleanParent.isEmpty()) {
          attemptJournal.recordLinkedOutcome(
              cleanParent,
              "backup-blocked",
              "BACKUP_BLOCKED",
              "Connect a writable destination and retry; no robot changes were made.",
              msg);
        }
        recordUserAlert("ERROR", "Initialize Robot Held — Backup Failed", msg);
        return session;
      } catch (Exception ex) {
        String msg = sanitizeSetupError(ex);
        emit.accept("ERROR: " + msg);
        Optional<RobotSetupStateStore.SetupSession> cur = setupStore.load();
        if (cur.isPresent()) {
          session =
              setupStore.advanceVerifiedStep(
                  cur.get(),
                  cur.get().lastVerifiedStep(),
                  RobotSetupStateStore.SessionStatus.FAILED,
                  msg,
                  "",
                  "",
                  "");
        } else {
          session =
              setupStore.startOrResume(
                  robotId != null ? robotId.trim() : "",
                  host != null ? host.trim() : "",
                  robot.controllerPlatform(),
                  pkgStr,
                  RobotSetupStateStore.SessionStatus.FAILED,
                  msg,
                  autoDeployPaused.get(),
                  autoDeployWasPausedBefore);
        }
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", msg);
        if (!cleanParent.isEmpty()) {
          attemptJournal.recordLinkedOutcome(
              cleanParent,
              "initialize-failed",
              "FAILED",
              "Review the error and retry Initialize Robot.",
              msg);
        }
        recordUserAlert("ERROR", "Initialize Robot Failed", msg);
        return session;
      } finally {
        if (acquiredPin) {
          robot.unpinHost();
        }
        if (!keepTargetHost && prevHost != null && !prevHost.isBlank()) {
          robot.preferHost(prevHost);
        }
        robot.setTransferProgressListener(null);
        deployer.setPhaseListener(null);
        progressTracker.finishCurrentPhase(
            session != null
                && (session.status() == RobotSetupStateStore.SessionStatus.COMPLETE
                    || session.status()
                        == RobotSetupStateStore.SessionStatus.IDENTITY_ONLY_COMPLETE));
        progressTracker.clear();
        savingDetail = "";
        setBusySyncing(false);
        if (onDone != null && session != null) {
          onDone.accept(session);
        }
      }
    });
  }

  private static String sanitizeSetupError(Exception ex) {
    String raw = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    return LocalFileSupport.sanitizeForSharing(
            raw.replace('\r', ' ').replace('\n', ' '), System.getProperty("user.home", ""), "")
        .trim();
  }

  /** Records setup cancellation without losing the last verified step; explains pause status. */
  public RobotSetupStateStore.SetupSession recordSetupCancelled(
      boolean pausedBefore, boolean stillPausedNow) {
    String note = RobotSetupStateStore.cancellationExplanation(pausedBefore, stillPausedNow);
    Optional<RobotSetupStateStore.SetupSession> existing = setupStore.load();
    if (existing.isPresent()
        && (existing.get().status() == RobotSetupStateStore.SessionStatus.COMPLETE
            || existing.get().status()
                == RobotSetupStateStore.SessionStatus.IDENTITY_ONLY_COMPLETE)) {
      return existing.get();
    }
    RobotSetupStateStore.SetupSession base =
        existing.orElse(
            new RobotSetupStateStore.SetupSession(
                "",
                activeHost(),
                robotPlatform(),
                "",
                RobotSetupStateStore.SetupStep.NOT_STARTED,
                RobotSetupStateStore.SessionStatus.PAUSED_CANCELLED,
                "",
                "",
                "",
                note,
                clockMs.getAsLong(),
                stillPausedNow,
                pausedBefore));
    RobotSetupStateStore.SetupSession saved =
        setupStore.save(
            new RobotSetupStateStore.SetupSession(
                base.intendedRobotId(),
                base.host(),
                base.platform(),
                base.stablePackagePath(),
                base.lastVerifiedStep(),
                RobotSetupStateStore.SessionStatus.PAUSED_CANCELLED,
                base.detectedRobotId(),
                base.hardwareSerial(),
                base.seededVersion(),
                note,
                clockMs.getAsLong(),
                stillPausedNow,
                pausedBefore));
    emitStatus();
    return saved;
  }

  private void surfaceGroupedAlertsOnDisable() {
    alertGrouper
        .drainDisableSummary(ZoneId.systemDefault())
        .ifPresent(summary -> notify.notify("WARN", "Unresolved Alerts", summary));
  }

  public Future<?> submitRobotStatusCheck() {
    return submitRobotStatusCheck(null);
  }

  public Future<?> submitRobotStatusCheck(Consumer<PackageDeployer.RobotCodeStatus> onResult) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      try {
        PackageDeployer.RobotCodeStatus status = PackageDeployer.inspectRobotCode(robot);
        updateKnownRobotMetadata(status);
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
      savingDetail = "Deploying " + fluxPkgZip.getFileName() + "...";
      progressTracker.beginPhase("backup", "Backing up robot logs", 1, 4, 0L, 0L);
      robot.setTransferProgressListener(
          (done, total) -> progressTracker.updateBytes(done, total, null));
      deployer.setPhaseListener(phase -> {
        switch (phase) {
          case "upload" -> progressTracker.beginPhase("upload", "Uploading package", 2, 4, 0L, 0L);
          case "deploy_swap" ->
              progressTracker.beginPhase("deploy_swap", "Installing settings", 2, 4, 0L, 0L);
          case "restart" ->
              progressTracker.beginPhase("restart", "Waiting for robot restart", 3, 4, 0L, 60_000L);
          case "verify_recovery" ->
              progressTracker.beginPhase("verify", "Verifying recovery copy", 4, 4, 0L, 30_000L);
          default -> {}
        }
      });
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.ROBOT_DEPLOY,
              knownRobotName,
              robot.controllerPlatform(),
              fluxPkgZip.getFileName().toString(),
              "Manual deploy of " + fluxPkgZip.getFileName());
      try {
        attempt.recordPhase("backup-logs", "Backing up pending logs before deploy");
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(
                "predeploy", "Pre-Deploy Log Pull Skipped", "Deploy Package", false);
        attempt.recordPhase("deploy", "Uploading package and restarting robot");
        PackageDeployer.DeployStamp stamp =
            deployer.deployPackage(fluxPkgZip, robot, forceOverwriteOtherLaptop);
        attempt.recordPhase("verify-restart", "Confirming version and heartbeat after restart");
        String suffix = formatLogSuffix(preLogs);
        String restartWarn = deployer.getLastDeployRestartWarning();
        if (restartWarn != null && !restartWarn.isBlank()) {
          knownRunningCode =
              stamp.packageName() + " [" + stamp.channel() + "] git=" + stamp.gitSha();
          applyDrivingVerification(false, "unknown", stamp.channel(), null);
          String unv = PostRestartVerifier.UNVERIFIED_PREFIX + ": " + restartWarn + suffix;
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "UNVERIFIED", unv);
          notify.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unv);
          return;
        }
        PostRestartVerifier.VerificationResult verify =
            PostRestartVerifier.verify(
                robot,
                PostRestartVerifier.Expectation.forPackage(stamp, null),
                verifyTimeoutMs,
                verifyPollIntervalMs,
                deployer.getLastPreRestartSample(),
                deployer.getLastPreRestartClockMs());
        if (!verify.observedRobot().isBlank()) {
          attempt.setObservedRobot(verify.observedRobot());
          knownRobotName = verify.observedRobot();
        }
        attempt.setObservedVersion(verify.observedVersion());
        knownRunningCode = stamp.packageName() + " [" + stamp.channel() + "] git=" + stamp.gitSha();
        if (!verify.isVerified()) {
          applyDrivingVerification(false, "unknown", stamp.channel(), null);
          String unv = verify.summary() + suffix;
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "UNVERIFIED", unv);
          notify.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unv);
          return;
        }
        applyDrivingVerification(true, "unknown", stamp.channel(), null);
        String cfgWarn = deployer.getLastDeployConfigWarning();
        if (cfgWarn != null && !cfgWarn.isBlank()) {
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", cfgWarn + suffix);
          notify.notify("WARN", "FluxTray Deploy Config Warning", cfgWarn + suffix);
        } else {
          String msg =
              "Deployed "
                  + stamp.packageName()
                  + " ["
                  + stamp.channel()
                  + "] git="
                  + stamp.gitSha()
                  + " and verified after restart"
                  + suffix
                  + ".";
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", msg);
          notify.notify("INFO", "FluxTray Deploy Complete", msg);
        }
      } catch (PackageDeployer.BackupFailedException backupEx) {
        String msg = "Deploy held because backup failed: " + backupEx.getMessage();
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
        notify.notify("ERROR", "Deploy Held — Backup Failed", msg);
      } catch (IllegalStateException ex) {
        String msg = ex.getMessage();
        if (!forceOverwriteOtherLaptop
            && onOverwriteGuard != null
            && msg != null
            && msg.startsWith("OVERWRITE GUARD:")) {
          attempt.finish(AttemptJournal.AttemptResult.HELD, "OVERWRITE_GUARD", msg);
          onOverwriteGuard.accept(msg);
        } else {
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", msg);
          notify.notify("ERROR", "Deploy Package Failed", msg);
        }
      } catch (Exception ex) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
        notify.notify("ERROR", "Deploy Package Failed", ex.getMessage());
      } finally {
        robot.setTransferProgressListener(null);
        deployer.setPhaseListener(null);
        progressTracker.clear();
        savingDetail = "";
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
          String targetPreset = effective == FluxFig.Mode.TUNING ? "live-tuning" : "STABLE";
          String targetChannel = effective == FluxFig.Mode.TUNING ? "EXPERIMENTAL" : "STABLE";
          setProposedDrivingSettings(
              ConfigSwitcher.formatPlainPresetName(targetPreset),
              null,
              "Pushing configs (~30-60 s)...");
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          String sha = configSwitcher.pushFluxFigConfigs(configDir, null, effective, robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      null, sha, targetChannel, targetPreset, effective),
                  "Pushed configs (sha=" + sha + ", mode=" + effective + ") and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(outcome.verified(), targetPreset, targetChannel, null);
          return outcome;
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
          setProposedDrivingSettings(
              ConfigSwitcher.formatPlainPresetName(profileOverlay),
              null,
              "Switching profile (~30-60 s)...");
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          FluxFig.ActiveProfileDirective dir =
              configSwitcher.switchActiveMode(profileOverlay, effective, null, robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      null, dir.expectedConfigSha256(), dir.channel(), dir.preset(), dir.mode()),
                  "Switched to " + dir.profile() + " (" + dir.mode() + ") and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(outcome.verified(), dir.preset(), dir.channel(), null);
          return outcome;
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
          setProposedDrivingSettings(
              "Stable (Locked Base)", null, "Saving live tuning (~30-60 s)...");
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          FluxFig.ReleaseEntry entry =
              configSwitcher.promoteRemoteTuningSnapshot(targetConfigsDir, author, notes, robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      null, entry.configSha256(), "STABLE", "STABLE", FluxFig.Mode.PRODUCTION),
                  "Saved "
                      + entry.version()
                      + " (sha="
                      + entry.configSha256()
                      + ") and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(outcome.verified(), "STABLE", "STABLE", null);
          return outcome;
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
          setProposedDrivingSettings(
              "Slot " + slot + " Backup", null, "Rolling back slot " + slot + " (~30-60 s)...");
          PackageDeployer.DeployStamp expectedStamp =
              PackageDeployer.DeployStamp.fromJson(
                  robot.readRemoteText(
                      "jars/prev_"
                          + slot
                          + "_deploy/"
                          + frc.lib.fluxfig.FluxContracts.DEPLOY_STAMP_FILENAME));
          deployer.rollbackToSlot(slot, robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forPackage(expectedStamp, null),
                  "Rolled back to slot " + slot + " (previous saved to slot 1) and restarted robot",
                  deployer.getLastPreRestartSample(),
                  deployer.getLastPreRestartClockMs());
          applyDrivingVerification(outcome.verified(), "unknown", "", null);
          return outcome;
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
          PackageDeployer.DeployStamp expectedStamp = null;
          try {
            expectedStamp =
                PackageDeployer.DeployStamp.fromJson(
                    robot
                        .forRecoveryRestore()
                        .readRemoteText(
                            "jars/prev_stable_deploy/"
                                + frc.lib.fluxfig.FluxContracts.DEPLOY_STAMP_FILENAME));
          } catch (Exception ignored) {
          }
          setProposedDrivingSettings(
              "Stable (Locked Base)", null, "Restoring stable code and settings (~30-60 s)...");
          deployer.restoreStable(robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forRestore(null, expectedStamp),
                  "Restored prev_stable.jar + deploy/ and restarted robot",
                  deployer.getLastPreRestartSample(),
                  deployer.getLastPreRestartClockMs());
          applyDrivingVerification(outcome.verified(), "STABLE", "STABLE", null);
          return outcome;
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
          setProposedDrivingSettings(
              "Stable (Locked Base)", null, "Resetting settings (keeps code)...");
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToStableConfig(robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(),
                      res.configSha256(),
                      "STABLE",
                      "STABLE",
                      FluxFig.Mode.PRODUCTION),
                  "Switched "
                      + res.robotId()
                      + " to STABLE (sha="
                      + res.configSha256()
                      + ") and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(outcome.verified(), "STABLE", "STABLE", null);
          return outcome;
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
          ConfigSwitcher.ConfigPresetInfo preview =
              presetCsv != null
                  ? ConfigSwitcher.inspectPresetFile(
                      presetCsv.getFileName().toString().replaceFirst("(?i)\\.csv$", ""), presetCsv)
                  : null;
          if (preview != null && preview.valid()) {
            setProposedDrivingSettings(
                preview.plainName(),
                preview.speedCaps(),
                "Applying preset (restarts robot ~30-60 s)...");
          }
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          ConfigSwitcher.ConfigSwitchResult res =
              configSwitcher.switchToBehavioralPreset(presetCsv, mode, robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(), res.configSha256(), res.channel(), res.preset(), res.mode()),
                  "Switched "
                      + res.robotId()
                      + " to "
                      + res.preset()
                      + " ["
                      + res.channel()
                      + "] (sha="
                      + res.configSha256()
                      + ") and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(
              outcome.verified(),
              res.preset(),
              res.channel(),
              preview != null ? preview.speedCaps() : null);
          return outcome;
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
          setProposedDrivingSettings("Live Tuning", null, "Enabling live tuning (~30-60 s)...");
          long preClock = robot.clockMs().getAsLong();
          RobotHeartbeatGuard.HeartbeatSample preSample = capturePreRestartSampleQuietly();
          ConfigSwitcher.ConfigSwitchResult res = configSwitcher.switchToLiveTuning(robot);
          MutationOutcome outcome =
              verifyAndFormat(
                  PostRestartVerifier.Expectation.forConfig(
                      res.robotId(), res.configSha256(), res.channel(), res.preset(), res.mode()),
                  "Switched "
                      + res.robotId()
                      + " to Live Tuning ("
                      + res.preset()
                      + ") ["
                      + res.channel()
                      + "] and restarted robot",
                  preSample,
                  preClock);
          applyDrivingVerification(outcome.verified(), res.preset(), res.channel(), null);
          return outcome;
        });
  }

  public Future<?> submitUpdateCheckIfIdle(
      GitHubReleaseUpdater updater,
      Path runningJar,
      List<String> relaunchArgs,
      boolean preferJavaw,
      Runnable onRestartScheduled) {
    if (updater == null || runningJar == null || appUpdateInstallBlockReason(false).isPresent()) {
      return null;
    }
    if (!updateCheckQueued.compareAndSet(false, true)) {
      return null;
    }
    emitStatus();
    try {
      return updateExecutor.submit(() -> {
        String ver = updater.currentVersion();
        String prevSha = computeFileShaQuietly(runningJar);
        String repo = updater.repoSlug();
        AttemptJournal.AttemptHandle attempt =
            attemptJournal.startAttempt(
                AttemptJournal.AttemptKind.APP_UPDATE,
                "laptop",
                repo,
                "",
                "Checking for FluxTray app update");
        boolean[] pendingBox = {false};
        try {
          if (appUpdateInstallBlockReason(true).isPresent()) {
            attempt.finish(
                AttemptJournal.AttemptResult.CANCELLED, "BUSY", "Skipped while busy.", false);
            return;
          }
          GitHubReleaseUpdater.StageOutcome staged = updater.downloadAndStageVerified(runningJar);
          attempt.setTargetVersion(staged.latestVersion());
          if (!staged.staged()) {
            cachedLaptopUpdateState =
                laptopUpdateStore.recordOnlineCheck(
                    ver,
                    prevSha,
                    repo,
                    staged.checkStatus(),
                    staged.latestVersion(),
                    staged.tagName());
            attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", staged.message(), false);
            return;
          }
          cachedLaptopUpdateState =
              laptopUpdateStore.recordStaged(
                  ver,
                  prevSha,
                  repo,
                  new LaptopUpdateStateStore.StagedRelease(
                      staged.latestVersion(),
                      staged.tagName(),
                      staged.sha256(),
                      staged.stagedJar().toAbsolutePath().normalize().toString(),
                      clockMs.getAsLong(),
                      repo));
          // Serialize install/swap on actionExecutor after downloading on updateExecutor.
          actionExecutor
              .submit(() -> {
                if (appUpdateInstallBlockReason(true).isPresent()) {
                  throw new IllegalStateException("Skipped install while robot or app is active.");
                }
                Path marker =
                    isTrayRelaunchArgs(relaunchArgs)
                        ? LaptopUpdateStateStore.relaunchMarkerPath(pullPipeline.stateDir())
                        : null;
                updater.installStagedUpdate(
                    runningJar,
                    staged.stagedJar(),
                    staged.sha256(),
                    relaunchArgs,
                    preferJavaw,
                    () -> appUpdateInstallBlockReason(true).isEmpty(),
                    marker,
                    () -> {
                      cachedLaptopUpdateState =
                          laptopUpdateStore.recordPendingSwap(
                              ver,
                              prevSha,
                              repo,
                              new LaptopUpdateStateStore.PendingSwap(
                                  ver,
                                  prevSha,
                                  staged.latestVersion(),
                                  staged.tagName(),
                                  staged.sha256(),
                                  runningJar.toAbsolutePath().normalize().toString(),
                                  staged.stagedJar().toAbsolutePath().normalize().toString(),
                                  GitHubReleaseUpdater.backupJarPathFor(runningJar).toString(),
                                  clockMs.getAsLong(),
                                  false));
                      pendingBox[0] = true;
                    });
                attempt.finish(
                    AttemptJournal.AttemptResult.SUCCESS,
                    "0",
                    "Verified FluxTray "
                        + staged.latestVersion()
                        + " and scheduled restart (pending relaunch verification).",
                    false);
                notify.notify(
                    "INFO",
                    "FluxTray Updating to " + staged.latestVersion(),
                    "Verified GitHub Release "
                        + staged.latestVersion()
                        + "; restarting tray agent.");
                if (onRestartScheduled != null) {
                  onRestartScheduled.run();
                }
                return null;
              })
              .get();
        } catch (Exception ex) {
          Throwable cause =
              (ex instanceof java.util.concurrent.ExecutionException && ex.getCause() != null)
                  ? ex.getCause()
                  : ex;
          Exception err =
              cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
          String msg = sanitizeSetupError(err);
          if (pendingBox[0]) {
            cachedLaptopUpdateState =
                laptopUpdateStore.clearPendingSwapOnLaunchFailure(ver, prevSha, repo, false, msg);
          } else {
            cachedLaptopUpdateState =
                laptopUpdateStore.recordCheckFailure(
                    ver, prevSha, repo, GitHubReleaseUpdater.isOfflineFailure(err), msg);
          }
          attempt.finish(
              err instanceof IllegalStateException
                  ? AttemptJournal.AttemptResult.HELD
                  : AttemptJournal.AttemptResult.FAILED,
              err instanceof IllegalStateException ? "BUSY" : "ERROR",
              msg,
              false);
          appendLog("INFO", "Auto-update check skipped: " + msg);
        } finally {
          updateCheckQueued.set(false);
          emitStatus();
        }
      });
    } catch (RuntimeException ex) {
      updateCheckQueued.set(false);
      emitStatus();
      throw ex;
    }
  }

  @Override
  public void close() {
    micCheckExecutor.shutdownNow();
    updateExecutor.shutdownNow();
    audioStateExecutor.shutdownNow();
    actionExecutor.shutdownNow();
    try {
      updateExecutor.awaitTermination(3L, TimeUnit.SECONDS);
      actionExecutor.awaitTermination(3L, TimeUnit.SECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
    }
    synchronized (runtimeStatusLock) {
      runtimeStatusClosed = true;
      try {
        Files.deleteIfExists(pullPipeline.stateDir().resolve(RUNTIME_STATUS_FILENAME));
      } catch (Exception ignored) {
      }
    }
  }

  private record MutationOutcome(
      String message, boolean verified, String observedRobot, String observedVersion) {}

  @FunctionalInterface
  private interface MutationAction {
    MutationOutcome execute() throws Exception;
  }

  private RobotHeartbeatGuard.HeartbeatSample capturePreRestartSampleQuietly() {
    try {
      return robot.readRobotStateHeartbeatSample();
    } catch (Exception ignored) {
      return null;
    }
  }

  private MutationOutcome verifyAndFormat(
      PostRestartVerifier.Expectation expectation, String verifiedMessage) {
    return verifyAndFormat(expectation, verifiedMessage, null, 0L);
  }

  private MutationOutcome verifyAndFormat(
      PostRestartVerifier.Expectation expectation,
      String verifiedMessage,
      RobotHeartbeatGuard.HeartbeatSample preRestartSample,
      long preRestartClockMs) {
    PostRestartVerifier.VerificationResult v =
        PostRestartVerifier.verify(
            robot,
            expectation,
            verifyTimeoutMs,
            verifyPollIntervalMs,
            preRestartSample,
            preRestartClockMs);
    if (!v.observedRobot().isBlank()) {
      knownRobotName = v.observedRobot();
    }
    String obsVer =
        !v.observedVersion().isBlank()
            ? v.observedVersion()
            : (!v.observedConfigSha().isBlank() ? "configs:" + v.observedConfigSha() : "");
    if (!v.isVerified()) {
      return new MutationOutcome(v.summary(), false, v.observedRobot(), obsVer);
    }
    return new MutationOutcome(verifiedMessage, true, v.observedRobot(), obsVer);
  }

  private Future<?> runGuardedMutation(
      String runPrefix,
      String warnTitle,
      String actionLabel,
      String okTitle,
      String failTitle,
      boolean allowRecoveryContinue,
      MutationAction action) {
    AttemptJournal.AttemptKind kind =
        "prerestore".equals(runPrefix)
            ? AttemptJournal.AttemptKind.RESTORE_STABLE
            : ("prerollback".equals(runPrefix)
                ? AttemptJournal.AttemptKind.ROLLBACK
                : AttemptJournal.AttemptKind.CONFIG_CHANGE);
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      savingDetail = actionLabel + "...";
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              kind, knownRobotName, robot.controllerPlatform(), actionLabel, actionLabel);
      try {
        attempt.recordPhase("backup-logs", "Backing up pending logs before " + actionLabel);
        CompletedRunBundle preLogs =
            pullPendingLogsBeforeMutation(runPrefix, warnTitle, actionLabel, allowRecoveryContinue);
        attempt.recordPhase("apply", "Executing " + actionLabel);
        MutationOutcome outcome = action.execute();
        if (outcome.observedRobot() != null && !outcome.observedRobot().isBlank()) {
          attempt.setObservedRobot(outcome.observedRobot());
        }
        if (outcome.observedVersion() != null && !outcome.observedVersion().isBlank()) {
          attempt.setObservedVersion(outcome.observedVersion());
        }
        String base = outcome.message() + formatLogSuffix(preLogs);
        String full = base.endsWith(".") ? base : base + ".";
        if (!outcome.verified()) {
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "UNVERIFIED", full);
          notify.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, full);
        } else {
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", full);
          notify.notify("INFO", okTitle, full);
        }
      } catch (PackageDeployer.BackupFailedException backupEx) {
        clearProposedDrivingSettings();
        String msg = "Held " + actionLabel + " because backup failed: " + backupEx.getMessage();
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
        recordUserAlert("ERROR", failTitle, msg);
      } catch (Exception ex) {
        clearProposedDrivingSettings();
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
        recordUserAlert("ERROR", failTitle, ex.getMessage());
      } finally {
        savingDetail = "";
        setBusySyncing(false);
      }
    });
  }

  private void refreshMetadataAfterNonDrivingFailure(
      AttemptJournal.AttemptHandle attempt, Exception ex) {
    String msg = (ex != null && ex.getMessage() != null) ? ex.getMessage() : "";
    if (isDriving() || msg.contains("ENABLED") || msg.contains("FMS")) {
      return;
    }
    boolean missingName = knownRobotName == null || "unknown".equalsIgnoreCase(knownRobotName);
    boolean missingCode = knownRunningCode == null || "unknown".equalsIgnoreCase(knownRunningCode);
    if (!missingName && !missingCode) {
      return;
    }
    try {
      PackageDeployer.RobotCodeStatus status = PackageDeployer.inspectRobotCode(robot);
      updateKnownRobotMetadata(status);
      if (knownRobotName != null && !"unknown".equalsIgnoreCase(knownRobotName)) {
        attempt.setObservedRobot(knownRobotName);
      }
      if (knownRunningCode != null && !"unknown".equalsIgnoreCase(knownRunningCode)) {
        attempt.setObservedVersion(knownRunningCode);
      }
    } catch (Exception ignored) {
    }
  }

  private void updateKnownRobotMetadata(PackageDeployer.RobotCodeStatus status) {
    if (status == null || status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE) {
      return;
    }
    missingHeartbeatDetected = status.heartbeat() == null || !status.heartbeat().present();
    if (status.heartbeat() != null
        && status.heartbeat().present()
        && !status.heartbeat().robotId().isBlank()) {
      knownRobotName = status.heartbeat().robotId();
    } else if ((knownRobotName == null
            || knownRobotName.isBlank()
            || "unknown".equalsIgnoreCase(knownRobotName))
        && !isDriving()) {
      try {
        String rawId = robot.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
        if (rawId != null && !rawId.isBlank()) {
          String firstLine = rawId.split("\\R")[0].trim();
          if (FluxContracts.isKnownRobotId(firstLine)) {
            knownRobotName = FluxContracts.normalizeRobotId(firstLine);
          }
        }
      } catch (Exception ignored) {
      }
    }
    if (status.deployStamp() != null) {
      knownRunningCode =
          status.deployStamp().packageName()
              + " ["
              + status.deployStamp().channel()
              + "] git="
              + status.deployStamp().gitSha();
      if (knownDrivingChannel == null || knownDrivingChannel.isBlank()) {
        knownDrivingChannel = status.deployStamp().channel();
      }
    } else if (!status.activeJar().isBlank()) {
      knownRunningCode = status.activeJar();
    }
    if (status.generation() == PackageDeployer.CodeGeneration.FLUX_2027_PACKAGE
        || status.generation() == PackageDeployer.CodeGeneration.FLUX_2027_UNSTAMPED) {
      refreshDrivingSettingsFromRobot(true);
    }
  }

  private void setProposedDrivingSettings(
      String plainName, ConfigSwitcher.SpeedCaps caps, String detail) {
    proposedDrivingPreset = plainName;
    proposedDrivingCaps = caps;
    proposedDrivingDetail = detail != null ? detail : "";
    emitStatus();
  }

  private void clearProposedDrivingSettings() {
    proposedDrivingPreset = null;
    proposedDrivingCaps = null;
    proposedDrivingDetail = "";
  }

  private void applyDrivingVerification(
      boolean verified, String presetRaw, String channel, ConfigSwitcher.SpeedCaps fallbackCaps) {
    if (verified) {
      clearProposedDrivingSettings();
      knownDrivingPreset = presetRaw;
      knownDrivingChannel = channel != null ? channel : "";
      knownDrivingCaps = fallbackCaps;
      knownDrivingVerification = ConfigSwitcher.ValueVerification.VERIFIED;
      knownDrivingDetail = "Confirmed after restart.";
      boolean shouldUpdatePreset = presetRaw == null || "unknown".equalsIgnoreCase(presetRaw);
      refreshDrivingSettingsFromRobot(shouldUpdatePreset);
    } else {
      clearProposedDrivingSettings();
      knownDrivingPreset = presetRaw != null ? presetRaw : "unknown";
      knownDrivingChannel = channel != null ? channel : "";
      knownDrivingCaps = fallbackCaps;
      knownDrivingVerification = ConfigSwitcher.ValueVerification.UNVERIFIED;
      knownDrivingDetail = "Sent to robot, but not yet confirmed after restart.";
    }
  }

  private void refreshDrivingSettingsFromRobot(boolean updatePreset) {
    if (isDriving()) {
      return;
    }
    try {
      RobotSafetyLockout.TransferLease lease =
          lockout.beginTransferLeaseOrThrow("refreshDrivingSettings");
      try (lease) {
        robot.assertRobotDisabledForTransfer("refreshDrivingSettings");
        String profile = knownRobotName;
        String rawDir = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
        if (rawDir != null && !rawDir.isBlank()) {
          FluxFig.ActiveProfileDirective dir = FluxFig.parseActiveProfileDirective(rawDir);
          if (dir.profile() != null && !dir.profile().isBlank()) {
            profile = dir.profile().trim();
          }
          if (updatePreset && dir.preset() != null && !dir.preset().isBlank()) {
            knownDrivingPreset = dir.preset().trim();
          }
          if (dir.channel() != null && !dir.channel().isBlank()) {
            knownDrivingChannel = dir.channel().trim();
          }
        }
        String params = robot.readRemoteText("deploy/configs/parameters.csv");
        ConfigSwitcher.SpeedCaps caps = ConfigSwitcher.parseEffectiveSpeedCaps(params, profile);
        if (caps != null) {
          knownDrivingCaps = caps;
          knownDrivingVerification = ConfigSwitcher.ValueVerification.VERIFIED;
          knownDrivingDetail = "Read from robot parameters.csv (" + profile + ").";
        } else if (knownDrivingVerification == ConfigSwitcher.ValueVerification.UNKNOWN
            && !"unknown".equalsIgnoreCase(knownDrivingPreset)) {
          knownDrivingVerification = ConfigSwitcher.ValueVerification.UNVERIFIED;
          knownDrivingDetail = "Could not read validated speed cap from robot.";
        }
      }
    } catch (Exception ignored) {
      if (knownDrivingVerification == ConfigSwitcher.ValueVerification.UNKNOWN
          && !"unknown".equalsIgnoreCase(knownDrivingPreset)) {
        knownDrivingVerification = ConfigSwitcher.ValueVerification.UNVERIFIED;
      }
    }
  }

  private static String formatLogSuffix(CompletedRunBundle preLogs) {
    return (preLogs != null && preLogs.zipArchive() != null)
        ? " (archived pending logs to " + preLogs.zipArchive().getFileName() + ")"
        : "";
  }

  private CompletedRunBundle pullPendingLogsBeforeMutation(
      String runPrefix, String warnTitle, String actionLabel, boolean allowRecoveryContinue)
      throws PackageDeployer.BackupFailedException {
    return pullPendingLogsBeforeMutation(
        runPrefix, warnTitle, actionLabel, allowRecoveryContinue, robot);
  }

  private CompletedRunBundle pullPendingLogsBeforeMutation(
      String runPrefix,
      String warnTitle,
      String actionLabel,
      boolean allowRecoveryContinue,
      RobotFileOps targetOps)
      throws PackageDeployer.BackupFailedException {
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
      return pullPipeline.pullRun(opts, targetOps, "PRE_MUTATION_PULL", "");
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
      if (!allowRecoveryContinue) {
        throw new PackageDeployer.BackupFailedException(
            "Pending log backup failed before " + actionLabel + ": " + msg, lockoutEx);
      }
      notify.notify(
          "WARN",
          warnTitle,
          "EVIDENCE WARNING: Continuing deliberate crash recovery ("
              + actionLabel
              + ") without backing up pending logs — logs may be lost: "
              + msg);
      return null;
    } catch (Exception pullEx) {
      if (!allowRecoveryContinue) {
        throw new PackageDeployer.BackupFailedException(
            "Pending log backup failed before " + actionLabel + ": " + pullEx.getMessage(), pullEx);
      }
      notify.notify(
          "WARN",
          warnTitle,
          "EVIDENCE WARNING: Continuing deliberate crash recovery ("
              + actionLabel
              + ") without backing up pending logs — logs may be lost: "
              + pullEx.getMessage());
      return null;
    }
  }

  private void emitStatus() {
    emitStatus(clockMs.getAsLong());
  }

  private void emitStatus(long nowMs) {
    TrayStatus status = currentStatus(nowMs);
    lastEmittedStatus = status;
    // Read lock-free before runtimeStatusLock so audio error callbacks can never AB-BA deadlock.
    boolean rec = audio.isRecording();
    synchronized (runtimeStatusLock) {
      if (!runtimeStatusClosed) {
        boolean en = displayedEnabled.get() || lockout.isEnabled();
        boolean fms = displayedFms.get() || lockout.isFmsAttached();
        boolean busy = busySyncing.get();
        TrayStatus lockedStatus = currentStatus(nowMs);
        String key = lockedStatus.name() + "|" + en + "|" + fms + "|" + busy + "|" + rec;
        if (!key.equals(lastWrittenRuntimeStatusKey)) {
          String body =
              "STATUS="
                  + lockedStatus.name()
                  + "\nENABLED="
                  + en
                  + "\nFMS="
                  + fms
                  + "\nBUSY="
                  + busy
                  + "\nRECORDING="
                  + rec
                  + "\nPID="
                  + ProcessHandle.current().pid()
                  + "\nUPDATED_EPOCH_MS="
                  + nowMs
                  + "\n";
          try {
            LocalFileSupport.DEFAULT_WRITER.writeStringAtomic(
                pullPipeline.stateDir().resolve(RUNTIME_STATUS_FILENAME), body, true);
            lastWrittenRuntimeStatusKey = key;
          } catch (Exception ignored) {
          }
        }
      }
    }
    statusSink.onStatusChanged(status, robot.activeHost());
  }

  private void appendLog(String level, String message) {
    FluxTrayMain.appendTrayLog(logFile, level, message);
  }
}
