package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.RobotSafetyLockout.FmsRunWindow;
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

  /** Color-coded tray status independent of AWT classes ({@code TRAY-UX-03}). */
  public enum TrayStatus {
    READY(0x22C55E, "Connected · Disabled"),
    ENABLED(0xEF4444, "Enabled (Locked)"),
    FMS_CONNECTED(0xDC2626, "Field-Connected (FMS)"),
    STALE(0xD97706, "Stale Contact"),
    SYNCING(0xF59E0B, "Saving / Transferring"),
    DISCONNECTED(0x6B7280, "Disconnected");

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
      AttemptJournal.SaveStatus lastJournalSaveStatus) {}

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
  private final java.util.concurrent.atomic.AtomicLong lastContactEpochMs =
      new java.util.concurrent.atomic.AtomicLong(0L);
  private final FmsPitSync.SyncBackoff fmsSyncBackoff = new FmsPitSync.SyncBackoff();
  private final AttemptJournal attemptJournal;
  private final ProblemReportStore problemReports;
  private final RunReceiptStore receiptStore;
  private volatile DriveWatcher driveWatcher;
  private volatile TrayStatus lastEmittedStatus = null;
  private volatile Path teamReportsDir;
  private volatile Path codeDirForReports;
  private volatile String lastDrivePollErrorMsg = null;
  private volatile String savingDetail = "";
  private volatile String knownRobotName = "unknown";
  private volatile String knownRunningCode = "unknown";
  private volatile String knownDrivingPreset = "unknown";
  private volatile long staleContactMs = DEFAULT_STALE_CONTACT_MS;
  private volatile long verifyTimeoutMs = PostRestartVerifier.DEFAULT_TIMEOUT_MS;
  private volatile long verifyPollIntervalMs = PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS;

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
    this.pullPipeline.setReceiptStore(this.receiptStore);
    this.attemptJournal.setTerminalListener(rec -> {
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
          case READY -> "Connected and Disabled. Driver Station and crew checks govern enabling.";
          case ENABLED -> "Robot is Enabled. File transfers and updates are locked.";
          case FMS_CONNECTED ->
              "Attached to FMS. Robot transfers are locked; laptop logs capture locally for pit"
                  + " sync.";
          case STALE ->
              "Robot telemetry is stale. Wait for fresh contact before relying on status or"
                  + " transferring files.";
          case SYNCING ->
              savingDetail.isBlank()
                  ? "Saving logs or updating robot. Wait until finished."
                  : savingDetail;
          case DISCONNECTED -> "Not connected to robot. Connect over radio or USB.";
        };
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
        attemptJournal.lastSaveStatus());
  }

  public ProblemReportStore.ReportContext buildReportContext(long nowMs) {
    LiveStatusSnapshot snap = liveStatusSnapshot(nowMs);
    java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
    for (RunReceiptStore.RunReceipt r : snap.attentionReceipts()) {
      for (String item : r.missingItems()) {
        missing.add(r.runId() + ": " + item);
      }
    }
    return new ProblemReportStore.ReportContext(
        snap.robotName(),
        snap.statusHeadline(),
        snap.lastContactEpochMs(),
        snap.runningCode(),
        snap.drivingPreset(),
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
    lastContactEpochMs.set(nowMs);
    ntConfirmedOffFmsDisabled.set(!enabled && !fms);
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
      displayedEnabled.set(false);
      displayedFms.set(false);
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
          attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
          throw ex;
        } finally {
          savingDetail = "";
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
          notify.notify(lvl, title, msg);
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
    return submitManualPullAndResolve(null);
  }

  public Future<?> submitManualPullAndResolve(String receiptIdToAck) {
    return actionExecutor.submit(() -> {
      setBusySyncing(true);
      savingDetail = "Pulling robot logs...";
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.LOG_PULL,
              knownRobotName,
              robot.controllerPlatform(),
              "",
              "Manual log pull");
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
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
        notify.notify("ERROR", "Pull Logs Failed", ex.getMessage());
      } finally {
        savingDetail = "";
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
        PostRestartVerifier.VerificationResult verify =
            PostRestartVerifier.verify(
                robot,
                PostRestartVerifier.Expectation.forPackage(stamp, null),
                verifyTimeoutMs,
                verifyPollIntervalMs);
        if (!verify.observedRobot().isBlank()) {
          attempt.setObservedRobot(verify.observedRobot());
          knownRobotName = verify.observedRobot();
        }
        attempt.setObservedVersion(verify.observedVersion());
        knownRunningCode = stamp.packageName() + " [" + stamp.channel() + "] git=" + stamp.gitSha();
        String suffix = formatLogSuffix(preLogs);
        if (!verify.isVerified()) {
          String unv = verify.summary() + suffix;
          attempt.finish(AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED, "UNVERIFIED", unv);
          notify.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unv);
          return;
        }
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
          String sha = configSwitcher.pushFluxFigConfigs(configDir, null, effective, robot);
          knownDrivingPreset = effective == FluxFig.Mode.TUNING ? "live-tuning" : "STABLE";
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forConfig(
                  null,
                  sha,
                  effective == FluxFig.Mode.TUNING ? "EXPERIMENTAL" : "STABLE",
                  knownDrivingPreset,
                  effective),
              "Pushed configs (sha=" + sha + ", mode=" + effective + ") and restarted robot");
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
          knownDrivingPreset = dir.preset();
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forConfig(
                  null, dir.expectedConfigSha256(), dir.channel(), dir.preset(), dir.mode()),
              "Switched to " + dir.profile() + " (" + dir.mode() + ") and restarted robot");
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
          knownDrivingPreset = "STABLE";
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forConfig(
                  null, entry.configSha256(), "STABLE", "STABLE", FluxFig.Mode.PRODUCTION),
              "Saved "
                  + entry.version()
                  + " (sha="
                  + entry.configSha256()
                  + ") and restarted robot");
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
          PackageDeployer.DeployStamp expectedStamp =
              PackageDeployer.DeployStamp.fromJson(
                  robot.readRemoteText(
                      "jars/prev_"
                          + slot
                          + "_deploy/"
                          + frc.lib.fluxfig.FluxContracts.DEPLOY_STAMP_FILENAME));
          deployer.rollbackToSlot(slot, robot);
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forPackage(expectedStamp, null),
              "Rolled back to slot " + slot + " (previous saved to slot 1) and restarted robot");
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
          deployer.restoreStable(robot);
          knownDrivingPreset = "STABLE";
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forRestore(null, expectedStamp),
              "Restored prev_stable.jar + deploy/ and restarted robot");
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
          knownDrivingPreset = "STABLE";
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forConfig(
                  res.robotId(), res.configSha256(), "STABLE", "STABLE", FluxFig.Mode.PRODUCTION),
              "Switched "
                  + res.robotId()
                  + " to STABLE (sha="
                  + res.configSha256()
                  + ") and restarted robot");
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
          knownDrivingPreset = res.preset();
          return verifyAndFormat(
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
                  + ") and restarted robot");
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
          knownDrivingPreset = res.preset();
          return verifyAndFormat(
              PostRestartVerifier.Expectation.forConfig(
                  res.robotId(), res.configSha256(), res.channel(), res.preset(), res.mode()),
              "Switched "
                  + res.robotId()
                  + " to Live Tuning ("
                  + res.preset()
                  + ") ["
                  + res.channel()
                  + "] and restarted robot");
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
      AttemptJournal.AttemptHandle attempt =
          attemptJournal.startAttempt(
              AttemptJournal.AttemptKind.APP_UPDATE,
              "laptop",
              robot.controllerPlatform(),
              "",
              "Checking for FluxTray app update");
      try {
        if (lockout.isEnabled() || lockout.isFmsAttached() || audio.isRecording()) {
          attempt.finish(AttemptJournal.AttemptResult.CANCELLED, "BUSY", "Skipped while busy.");
          return;
        }
        var outcome =
            updater.checkAndStageUpdate(
                runningJar,
                relaunchArgs,
                preferJavaw,
                () -> !lockout.isEnabled() && !lockout.isFmsAttached() && !audio.isRecording());
        attempt.setTargetVersion(outcome.latestVersion());
        if (outcome.stagedForRestart()) {
          attempt.finish(
              AttemptJournal.AttemptResult.SUCCESS,
              "0",
              "Staged verified FluxTray " + outcome.latestVersion() + " for restart.");
          notify.notify(
              "INFO",
              "FluxTray Updating to " + outcome.latestVersion(),
              "Verified GitHub Release " + outcome.latestVersion() + "; restarting tray agent.");
          if (onRestartScheduled != null) {
            onRestartScheduled.run();
          }
        } else {
          attempt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", outcome.message(), false);
        }
      } catch (Exception ex) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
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
    try {
      actionExecutor.awaitTermination(3L, TimeUnit.SECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
    }
  }

  private record MutationOutcome(
      String message, boolean verified, String observedRobot, String observedVersion) {}

  @FunctionalInterface
  private interface MutationAction {
    MutationOutcome execute() throws Exception;
  }

  private MutationOutcome verifyAndFormat(
      PostRestartVerifier.Expectation expectation, String verifiedMessage) {
    PostRestartVerifier.VerificationResult v =
        PostRestartVerifier.verify(robot, expectation, verifyTimeoutMs, verifyPollIntervalMs);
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
        String msg = "Held " + actionLabel + " because backup failed: " + backupEx.getMessage();
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
        notify.notify("ERROR", failTitle, msg);
      } catch (Exception ex) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
        notify.notify("ERROR", failTitle, ex.getMessage());
      } finally {
        savingDetail = "";
        setBusySyncing(false);
      }
    });
  }

  private void updateKnownRobotMetadata(PackageDeployer.RobotCodeStatus status) {
    if (status == null || status.generation() == PackageDeployer.CodeGeneration.UNREACHABLE) {
      return;
    }
    if (status.heartbeat() != null
        && status.heartbeat().present()
        && !status.heartbeat().robotId().isBlank()) {
      knownRobotName = status.heartbeat().robotId();
    }
    if (status.deployStamp() != null) {
      knownRunningCode =
          status.deployStamp().packageName()
              + " ["
              + status.deployStamp().channel()
              + "] git="
              + status.deployStamp().gitSha();
    } else if (!status.activeJar().isBlank()) {
      knownRunningCode = status.activeJar();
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
      return pullPipeline.pullRun(opts, robot, "PRE_MUTATION_PULL", "");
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
    statusSink.onStatusChanged(status, robot.activeHost());
  }

  private void appendLog(String level, String message) {
    FluxTrayMain.appendTrayLog(logFile, level, message);
  }
}
