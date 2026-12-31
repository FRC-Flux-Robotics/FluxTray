package frc.flux.tray;

import frc.flux.tray.DriveWatcher.ActionType;
import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxContracts;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Unified apply step for {@link DriveWatcher} owning the single guard &rarr; reachability backoff
 * &rarr; identity resolution &rarr; operation backoff &rarr; busy signal &rarr; pre-mutation log
 * pull &rarr; execute &rarr; failure handling sequence across package deploys and config pushes.
 */
final class DriveWatcherApplyStep {

  static final long INITIAL_BACKOFF_MS = 2_000L;
  static final long MAX_BACKOFF_MS = 60_000L;
  static final String BOOTSTRAP_ROBOT_KEY = "BOOTSTRAP";
  static final String UNIDENTIFIED_ROBOT_ERROR_MESSAGE =
      "Robot identity is unknown — write the robot name (e.g. CHASSIS_3, FUEL, CORAL) to"
          + " /home/lvuser/robot-identity.txt before FluxTray can deploy or sync configs.";

  @FunctionalInterface
  interface RobotAction {
    PollOutcome run(
        String robotId, CompletedRunBundle preDeployLogs, AttemptJournal.AttemptHandle attempt)
        throws IOException;
  }

  private final RobotFileOps robot;
  private final RunPullPipeline pullPipeline;
  private final RobotSafetyLockout lockout;
  private final Path localDsLogDir;
  private final Path logsDir;
  private final NotificationSink notifications;
  private final Consumer<Boolean> transferBusyCallback;

  private String connectedRobotId = null;
  private long nextReachableProbeAllowedMs = 0L;
  private long currentUnreachableBackoffMs = INITIAL_BACKOFF_MS;
  private long nextOperationRetryAllowedMs = 0L;
  private long currentOperationFailureBackoffMs = INITIAL_BACKOFF_MS;
  private String failedOperationKey = null;
  private String lastErrorToastKey = null;
  private volatile AttemptJournal attemptJournal = null;

  DriveWatcherApplyStep(
      RobotFileOps robot,
      RunPullPipeline pullPipeline,
      RobotSafetyLockout lockout,
      Path localDsLogDir,
      Path logsDir,
      NotificationSink notifications,
      Consumer<Boolean> transferBusyCallback) {
    this.robot = Objects.requireNonNull(robot, "robot must not be null");
    this.pullPipeline = Objects.requireNonNull(pullPipeline, "pullPipeline must not be null");
    this.lockout = Objects.requireNonNull(lockout, "lockout must not be null");
    this.localDsLogDir = localDsLogDir;
    this.logsDir = logsDir;
    this.notifications = notifications != null ? notifications : (lvl, title, msg) -> {};
    this.transferBusyCallback = transferBusyCallback != null ? transferBusyCallback : ignored -> {};
  }

  void setAttemptJournal(AttemptJournal attemptJournal) {
    this.attemptJournal = attemptJournal;
  }

  String connectedRobotId() {
    return connectedRobotId;
  }

  boolean isLockedOut() {
    return lockout.isEnabled() || lockout.isFmsAttached();
  }

  /**
   * Resolves the connected robot's identity if reachable (respecting reachability backoff) without
   * triggering error toasts for unidentified robots. Used before checking or latching per-robot
   * applied/rejected state across restarts or robot swaps.
   */
  String tryResolveConnectedRobotIdQuietly(long nowMs) {
    if (connectedRobotId != null) {
      return connectedRobotId;
    }
    if (!checkRobotReachableWithBackoff(nowMs)) {
      return null;
    }
    try {
      String resolved = normalizeRobotKey(robot.detectRobotIdentity());
      if (resolved != null) {
        connectedRobotId = resolved;
      }
      return resolved;
    } catch (IOException ioEx) {
      connectedRobotId = null;
      nextReachableProbeAllowedMs = nowMs + currentUnreachableBackoffMs;
      currentUnreachableBackoffMs = Math.min(MAX_BACKOFF_MS, currentUnreachableBackoffMs * 2L);
      return null;
    }
  }

  void onRobotConnected() {
    connectedRobotId = null;
    resetUnreachableBackoff();
    clearOperationFailureState();
  }

  void onRobotDisconnected() {
    connectedRobotId = null;
    clearOperationFailureState();
  }

  void resetUnreachableBackoff() {
    connectedRobotId = null;
    nextReachableProbeAllowedMs = 0L;
    currentUnreachableBackoffMs = INITIAL_BACKOFF_MS;
  }

  void clearOperationFailureState() {
    nextOperationRetryAllowedMs = 0L;
    currentOperationFailureBackoffMs = INITIAL_BACKOFF_MS;
    failedOperationKey = null;
    lastErrorToastKey = null;
  }

  boolean isBackedOffForOperation(String opKey, long nowMs) {
    return opKey != null && opKey.equals(failedOperationKey) && nowMs < nextOperationRetryAllowedMs;
  }

  void recordOperationFailure(long nowMs, String opKey, String title, Throwable ex) {
    String detail =
        (ex.getMessage() != null && !ex.getMessage().isBlank())
            ? ex.getMessage().trim()
            : ex.getClass().getSimpleName();
    if (!opKey.equals(failedOperationKey)) {
      failedOperationKey = opKey;
      currentOperationFailureBackoffMs = INITIAL_BACKOFF_MS;
    }
    nextOperationRetryAllowedMs = nowMs + currentOperationFailureBackoffMs;
    currentOperationFailureBackoffMs =
        Math.min(MAX_BACKOFF_MS, currentOperationFailureBackoffMs * 2L);
    notifyErrorOnce(title + "|" + detail, title, detail);
  }

  void notifyErrorOnce(String toastKey, String title, String message) {
    if (!toastKey.equals(lastErrorToastKey)) {
      lastErrorToastKey = toastKey;
      notifications.notify("ERROR", title, message);
    }
  }

  /**
   * Executes the single guard &rarr; reach &rarr; identify &rarr; backoff &rarr; busy &rarr; pull
   * logs &rarr; action pipeline. If {@code skipCondition} returns a non-null outcome after robot
   * identification, no transfer is started.
   */
  PollOutcome runGuarded(
      long nowMs,
      String actionLabel,
      String failureToastTitle,
      java.util.function.Function<String, String> opKeyForRobot,
      java.util.function.Function<String, PollOutcome> preTransferCheck,
      RobotAction action) {
    return runGuarded(
        nowMs, null, "", actionLabel, failureToastTitle, opKeyForRobot, preTransferCheck, action);
  }

  PollOutcome runGuarded(
      long nowMs,
      AttemptJournal.AttemptKind attemptKind,
      String targetVersion,
      String actionLabel,
      String failureToastTitle,
      java.util.function.Function<String, String> opKeyForRobot,
      java.util.function.Function<String, PollOutcome> preTransferCheck,
      RobotAction action) {
    if (lockout.isEnabled() || lockout.isFmsAttached()) {
      return new PollOutcome(
          ActionType.DEFERRED_LOCKOUT, "Deferred " + actionLabel + " while Enabled/FMS", null);
    }
    if (!checkRobotReachableWithBackoff(nowMs)) {
      return new PollOutcome(ActionType.NONE, "Robot unreachable for " + actionLabel, null);
    }
    String robotId = resolveConnectedRobotId(nowMs);
    if (robotId == null) {
      return new PollOutcome(
          ActionType.NONE, "Robot unreachable or identity unknown for " + actionLabel, null);
    }
    if (preTransferCheck != null) {
      PollOutcome early = preTransferCheck.apply(robotId);
      if (early != null) {
        return early;
      }
    }
    String opKey = opKeyForRobot.apply(robotId);
    if (isBackedOffForOperation(opKey, nowMs)) {
      return new PollOutcome(
          ActionType.NONE, "Backing off failed " + actionLabel + " for " + robotId, null);
    }
    AttemptJournal journal = this.attemptJournal;
    AttemptJournal.AttemptHandle attempt =
        (journal != null && attemptKind != null)
            ? journal.startAttempt(
                attemptKind,
                robotId,
                robot.controllerPlatform(),
                targetVersion,
                "Starting " + actionLabel + " on " + robotId)
            : null;
    if (attempt != null) {
      attempt.setObservedRobot(robotId);
    }
    transferBusyCallback.accept(true);
    try {
      if (attempt != null) {
        attempt.recordPhase("backup-logs", "Backing up pending robot logs before " + actionLabel);
      }
      CompletedRunBundle preLogs = pullPendingLogsBeforeRoutineChange(nowMs, actionLabel);
      if (attempt != null) {
        attempt.recordPhase("apply", "Executing " + actionLabel);
      }
      PollOutcome outcome = action.run(robotId, preLogs, attempt);
      clearOperationFailureState();
      if (attempt != null) {
        AttemptJournal.AttemptResult res =
            switch (outcome.action()) {
              case DEPLOYED_PACKAGE, PUSHED_CONFIGS, RESTORED_STABLE ->
                  AttemptJournal.AttemptResult.SUCCESS;
              case DEPLOYED_UNVERIFIED, PUSHED_CONFIGS_UNVERIFIED ->
                  AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED;
              case HELD_BACKUP_FAILED -> AttemptJournal.AttemptResult.HELD;
              default -> AttemptJournal.AttemptResult.FAILED;
            };
        String exitCode =
            res == AttemptJournal.AttemptResult.SUCCESS
                ? "0"
                : (res == AttemptJournal.AttemptResult.INSTALLED_NOT_VERIFIED ? "UNVERIFIED" : "1");
        attempt.finish(res, exitCode, outcome.summary());
      }
      return outcome;
    } catch (PackageDeployer.BackupFailedException backupEx) {
      String msg =
          "Held "
              + actionLabel
              + " because backup failed: "
              + backupEx.getMessage()
              + " No live robot files were changed.";
      if (attempt != null) {
        attempt.finish(AttemptJournal.AttemptResult.HELD, "BACKUP_FAILED", msg);
      }
      recordOperationFailure(nowMs, opKey, "FluxTray Change Held — Backup Failed", backupEx);
      return new PollOutcome(ActionType.HELD_BACKUP_FAILED, msg, null);
    } catch (IllegalStateException stateEx) {
      if (attempt != null) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "LOCKOUT", stateEx.getMessage());
      }
      if (isSafetyLockoutError(stateEx)) {
        recordOperationFailure(nowMs, opKey, "FluxTray Safety Lockout", stateEx);
        throw stateEx;
      }
      recordOperationFailure(nowMs, opKey, failureToastTitle, stateEx);
      return new PollOutcome(
          ActionType.NONE, actionLabel + " failed (backing off): " + stateEx.getMessage(), null);
    } catch (IOException | RuntimeException ex) {
      if (attempt != null) {
        attempt.finish(AttemptJournal.AttemptResult.FAILED, "ERROR", ex.getMessage());
      }
      recordOperationFailure(nowMs, opKey, failureToastTitle, ex);
      return new PollOutcome(
          ActionType.NONE, actionLabel + " failed (backing off): " + ex.getMessage(), null);
    } finally {
      transferBusyCallback.accept(false);
    }
  }

  private boolean checkRobotReachableWithBackoff(long nowMs) {
    if (nowMs < nextReachableProbeAllowedMs) {
      return false;
    }
    if (robot.isReachable()) {
      nextReachableProbeAllowedMs = 0L;
      currentUnreachableBackoffMs = INITIAL_BACKOFF_MS;
      return true;
    }
    connectedRobotId = null;
    nextReachableProbeAllowedMs = nowMs + currentUnreachableBackoffMs;
    currentUnreachableBackoffMs = Math.min(MAX_BACKOFF_MS, currentUnreachableBackoffMs * 2L);
    return false;
  }

  private String resolveConnectedRobotId(long nowMs) {
    if (connectedRobotId != null) {
      return connectedRobotId;
    }
    try {
      RobotFileOps.IdentityResolution res = robot.inspectRobotIdentity();
      if (!res.error().isEmpty()) {
        notifyErrorOnce(
            "invalid-robot-identity|" + res.error(),
            "FluxTray Robot Identity Rejected",
            res.error());
        return null;
      }
      String resolved = normalizeRobotKey(res.robotId());
      if (resolved == null) {
        if (robot.isBootstrapAllowed()) {
          return BOOTSTRAP_ROBOT_KEY;
        }
        notifyErrorOnce(
            "unidentified-robot",
            "FluxTray Robot Identity Unknown",
            UNIDENTIFIED_ROBOT_ERROR_MESSAGE);
        return null;
      }
      if ("unidentified-robot".equals(lastErrorToastKey)
          || (lastErrorToastKey != null
              && lastErrorToastKey.startsWith("invalid-robot-identity|"))) {
        lastErrorToastKey = null;
      }
      connectedRobotId = resolved;
      return resolved;
    } catch (IOException ioEx) {
      connectedRobotId = null;
      nextReachableProbeAllowedMs = nowMs + currentUnreachableBackoffMs;
      currentUnreachableBackoffMs = Math.min(MAX_BACKOFF_MS, currentUnreachableBackoffMs * 2L);
      return null;
    }
  }

  private CompletedRunBundle pullPendingLogsBeforeRoutineChange(long nowMs, String actionLabel)
      throws PackageDeployer.BackupFailedException {
    try {
      PullOptions opts =
          new PullOptions(
              "predeploy_" + nowMs,
              null,
              "",
              "",
              localDsLogDir,
              logsDir,
              null,
              null,
              nowMs,
              false,
              true,
              true);
      return pullPipeline.pullRun(opts, robot);
    } catch (IllegalStateException lockoutEx) {
      if (isSafetyLockoutError(lockoutEx)) {
        throw lockoutEx;
      }
      throw new PackageDeployer.BackupFailedException(
          "Pending log backup failed before " + actionLabel + ": " + lockoutEx.getMessage(),
          lockoutEx);
    } catch (IOException | RuntimeException ex) {
      throw new PackageDeployer.BackupFailedException(
          "Pending log backup failed before " + actionLabel + ": " + ex.getMessage(), ex);
    }
  }

  static String formatStagedPreview(DriveWatcher.StagedChange change) {
    StringBuilder sb = new StringBuilder(512);
    sb.append("Target         : ")
        .append(change.targetRobot())
        .append(" (")
        .append(change.targetPlatform())
        .append(")\n");
    sb.append("Source         : ")
        .append(change.sourceName())
        .append(" [")
        .append(change.channel())
        .append("]\n");
    sb.append("Source path    : ").append(change.sourcePath()).append('\n');
    sb.append("Changes        : ").append(change.changesSummary()).append('\n');
    if (change.differingCsvs() != null && !change.differingCsvs().isEmpty()) {
      sb.append("CSV diffs      : ").append(String.join(", ", change.differingCsvs())).append('\n');
    }
    sb.append("Restart effect : ").append(change.restartEffect()).append('\n');
    sb.append("Pending logs   : ").append(change.pendingLogsEffect()).append('\n');
    sb.append("Rollback       : ").append(change.rollbackEffect()).append('\n');
    sb.append("Pause / resume : ").append(change.pauseResumeEffect()).append('\n');
    return sb.toString();
  }

  boolean isSafetyLockoutError(IllegalStateException ex) {
    if (lockout.isEnabled() || lockout.isFmsAttached()) {
      return true;
    }
    String msg = ex.getMessage();
    return msg != null && msg.toUpperCase(Locale.ROOT).contains("LOCKOUT");
  }

  static String normalizeRobotKey(String raw) {
    return FluxContracts.isKnownRobotId(raw) ? FluxContracts.normalizeRobotId(raw) : null;
  }
}
