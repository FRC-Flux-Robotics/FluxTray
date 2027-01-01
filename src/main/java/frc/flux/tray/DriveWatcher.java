package frc.flux.tray;

import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Watches the synced Google Drive {@code code/} folder (both platform-matched {@code .fluxpkg.zip}
 * bundles and {@code code/configs/*.csv}) with SHA-256 2-poll stabilization, per-robot persisted
 * applied/rejected state via {@link DriveWatcherStateStore}, transient I/O validation retry,
 * pull-pending-logs-FIRST via {@link DriveWatcherApplyStep}, and stage-and-confirm default ({@link
 * ApplyMode#STAGE_CONFIRM}). Empty or partially synced folders never deploy or restore.
 */
public final class DriveWatcher {

  public static final int REQUIRED_STABLE_POLLS = 2;
  public static final long DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS = 25_000L;
  public static final long INITIAL_UNREACHABLE_BACKOFF_MS =
      DriveWatcherApplyStep.INITIAL_BACKOFF_MS;
  public static final long MAX_UNREACHABLE_BACKOFF_MS = DriveWatcherApplyStep.MAX_BACKOFF_MS;
  public static final String STATE_FILE_NAME = DriveWatcherStateStore.STATE_FILE_NAME;
  public static final String BOOTSTRAP_ROBOT_KEY = DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY;
  public static final String PARTIAL_CONFIGS_ERROR_MESSAGE =
      "code/configs/ requires full config folder including parameters.csv";
  public static final String UNIDENTIFIED_ROBOT_ERROR_MESSAGE =
      DriveWatcherApplyStep.UNIDENTIFIED_ROBOT_ERROR_MESSAGE;

  public enum ApplyMode {
    /** Default: stabilize and validate drops automatically, then require explicit confirmation. */
    STAGE_CONFIRM,
    /** Explicit opt-in for supervised practice only; empty/partial folders still never write. */
    SUPERVISED_AUTO
  }

  public static final String UNKNOWN_TARGET_LABEL = "Connect robot to confirm target";

  public enum ChangeKind {
    PACKAGE,
    CONFIGS
  }

  public enum ActionType {
    NONE,
    STAGED_FOR_CONFIRMATION,
    HELD_BACKUP_FAILED,
    DEPLOYED_PACKAGE,
    DEPLOYED_UNVERIFIED,
    PUSHED_CONFIGS,
    PUSHED_CONFIGS_UNVERIFIED,
    RESTORED_STABLE,
    RESTORE_UNAVAILABLE,
    REJECTED_INVALID_PACKAGE,
    REJECTED_INVALID_CONFIG,
    DEFERRED_LOCKOUT
  }

  public record StagedChange(
      ChangeKind kind,
      Path sourcePath,
      String sourceName,
      String contentHash,
      String channel,
      String targetRobot,
      String targetPlatform,
      String changesSummary,
      List<String> differingCsvs,
      String restartEffect,
      String pendingLogsEffect,
      String rollbackEffect,
      String pauseResumeEffect,
      long stagedAtEpochMs) {

    public boolean hasConfirmedTarget() {
      return targetRobot != null
          && !targetRobot.isBlank()
          && !UNKNOWN_TARGET_LABEL.equals(targetRobot)
          && !RobotFileOps.isUnknownRobotIdentity(targetRobot);
    }

    public String formatPreview() {
      return DriveWatcherApplyStep.formatStagedPreview(this);
    }
  }

  public record PollOutcome(
      ActionType action, String summary, CompletedRunBundle preDeployLogsBundle) {}

  /** Read-only snapshot of the most recent Drive watch cycle for UI diagnostics. */
  public record WatcherDiagnostics(
      Path codeDir,
      long lastPollEpochMs,
      ActionType lastAction,
      String lastSummary,
      int packageCount,
      int configCsvCount) {}

  @FunctionalInterface
  public interface NotificationSink {
    void notify(String level, String title, String message);
  }

  @FunctionalInterface
  public interface PackageValidator {
    PackageManifest validate(Path fluxPkgZip, String expectedPlatform) throws IOException;
  }

  private record CachedFileFingerprint(
      Path path, long sizeBytes, long lastModifiedMs, String sha256) {}

  private final Path codeDir;
  private final RobotFileOps robot;
  private final PackageDeployer deployer;
  private final ConfigSwitcher configSwitcher;
  private final NotificationSink notifications;
  private final PackageValidator packageValidator;
  private final DriveWatcherApplyStep applyStep;
  private final DriveWatcherStateStore store;

  private String pendingPackageHash = null;
  private int stablePackagePolls = 0;
  private CachedFileFingerprint cachedPkgFingerprint = null;
  private String lastValidatedPackageHash = null;
  private String lastValidatedPackagePlatform = null;
  private PackageManifest lastValidatedPackageManifest = null;
  private int packageValidationExtractCount = 0;

  private String pendingConfigsHash = null;
  private int stableConfigsPolls = 0;
  private String cachedConfigsMetadataSignature = null;
  private String cachedConfigsHash = null;
  private String lastValidatedConfigsHash = null;
  private String lastValidatedConfigsScope = null;

  private boolean emptyCodeNotified = false;
  private ApplyMode applyMode = ApplyMode.STAGE_CONFIRM;
  private StagedChange stagedChange = null;
  private String lastStagedNotifiedHash = null;
  private String dismissedStagedHash = null;
  private Consumer<StagedChange> stagedChangeListener = ignored -> {};
  private long verifyTimeoutMs = PostRestartVerifier.DEFAULT_TIMEOUT_MS;
  private long verifyPollIntervalMs = PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS;
  private volatile WatcherDiagnostics lastDiagnostics;

  public DriveWatcher(
      Path codeDir,
      Path logsDir,
      Path localDsLogDir,
      RobotFileOps robot,
      PackageDeployer deployer,
      RunPullPipeline pullPipeline,
      RobotSafetyLockout lockout,
      NotificationSink notifications,
      Path stateDir,
      long emptyCodeRollbackDelayMs,
      Consumer<Boolean> transferBusyCallback) {
    this(
        codeDir,
        logsDir,
        localDsLogDir,
        robot,
        deployer,
        pullPipeline,
        lockout,
        notifications,
        stateDir,
        emptyCodeRollbackDelayMs,
        transferBusyCallback,
        PackageDeployer::validatePackageArchiveLocally);
  }

  DriveWatcher(
      Path codeDir,
      Path logsDir,
      Path localDsLogDir,
      RobotFileOps robot,
      PackageDeployer deployer,
      RunPullPipeline pullPipeline,
      RobotSafetyLockout lockout,
      NotificationSink notifications,
      Path stateDir,
      long emptyCodeRollbackDelayMs,
      Consumer<Boolean> transferBusyCallback,
      PackageValidator packageValidator) {
    this.codeDir = codeDir;
    this.robot = Objects.requireNonNull(robot, "robot must not be null");
    this.deployer = Objects.requireNonNull(deployer, "deployer must not be null");
    this.configSwitcher = new ConfigSwitcher(lockout);
    this.notifications = notifications != null ? notifications : (lvl, title, msg) -> {};
    Path resolvedStateDir =
        Objects.requireNonNull(
            stateDir != null ? stateDir : pullPipeline.stateDir(), "stateDir must not be null");
    this.packageValidator =
        packageValidator != null
            ? packageValidator
            : PackageDeployer::validatePackageArchiveLocally;
    this.applyStep =
        new DriveWatcherApplyStep(
            robot,
            pullPipeline,
            lockout,
            localDsLogDir,
            logsDir,
            this.notifications,
            transferBusyCallback);
    this.store =
        new DriveWatcherStateStore(resolvedStateDir.resolve(STATE_FILE_NAME), this.notifications);
    this.lastDiagnostics =
        new WatcherDiagnostics(codeDir, 0L, ActionType.NONE, "Not checked yet", 0, 0);
  }

  public Path stateFile() {
    return store.stateFile();
  }

  public Path codeDir() {
    return codeDir;
  }

  public WatcherDiagnostics diagnostics() {
    return lastDiagnostics;
  }

  /** Resets unreachable backoff and runs one immediate watch cycle for user-triggered checks. */
  public synchronized PollOutcome pollOnceClearingBackoff(long nowMs) throws IOException {
    applyStep.resetUnreachableBackoff();
    return pollOnce(nowMs);
  }

  public synchronized ApplyMode applyMode() {
    return applyMode;
  }

  public synchronized void setApplyMode(ApplyMode mode) {
    this.applyMode = Objects.requireNonNull(mode, "mode must not be null");
  }

  public synchronized StagedChange stagedChange() {
    return stagedChange;
  }

  public synchronized boolean hasUnverifiedDeploy() {
    return !store.unverifiedPackageByRobot.isEmpty();
  }

  public synchronized String unverifiedDeploySummary() {
    if (store.unverifiedPackageByRobot.isEmpty()) {
      return "";
    }
    List<String> parts = new ArrayList<>();
    for (Map.Entry<String, String> e : store.unverifiedPackageByRobot.entrySet()) {
      UnverifiedPackageRecord rec = UnverifiedPackageRecord.decode(e.getValue());
      parts.add(rec != null ? e.getKey() + ": " + rec.packageName() : e.getKey());
    }
    return PostRestartVerifier.UNVERIFIED_PREFIX + " (" + String.join(", ", parts) + ")";
  }

  public synchronized void setStagedChangeListener(Consumer<StagedChange> listener) {
    this.stagedChangeListener = listener != null ? listener : ignored -> {};
  }

  public void setAttemptJournal(AttemptJournal journal) {
    applyStep.setAttemptJournal(journal);
  }

  synchronized void setVerificationTimings(long timeoutMs, long pollIntervalMs) {
    this.verifyTimeoutMs = Math.max(0L, timeoutMs);
    this.verifyPollIntervalMs = Math.max(10L, pollIntervalMs);
  }

  public synchronized void onRobotConnected() {
    applyStep.onRobotConnected();
    emptyCodeNotified = false;
  }

  public synchronized void onRobotDisconnected() {
    applyStep.onRobotDisconnected();
    emptyCodeNotified = false;
    if (stagedChange != null && stagedChange.hasConfirmedTarget()) {
      stagedChange = withTargetRobot(stagedChange, UNKNOWN_TARGET_LABEL);
      stagedChangeListener.accept(stagedChange);
    }
  }

  public synchronized void resetUnreachableBackoff() {
    applyStep.resetUnreachableBackoff();
  }

  synchronized int packageValidationExtractCount() {
    return packageValidationExtractCount;
  }

  static String sha256File(Path file) throws IOException {
    return DriveWatcherStateStore.sha256File(file);
  }

  static String sha256CsvDirectory(Path dir) throws IOException {
    return DriveWatcherStateStore.sha256CsvDirectory(dir);
  }

  /**
   * Executes one deterministic watch cycle (serialized onto the tray action worker in tray mode).
   * Empty or partially synced folders never deploy or restore.
   */
  public synchronized PollOutcome pollOnce(long nowMs) throws IOException {
    reconcileUnverifiedDeploys(nowMs);
    if (codeDir == null || !Files.isDirectory(codeDir)) {
      clearStagedChange();
      return recordPoll(
          nowMs, new PollOutcome(ActionType.NONE, "Watched code/ folder not found", null), 0, 0);
    }
    Path configsDir = codeDir.resolve("configs");
    int pkgCount = countFluxPkgFiles(codeDir);
    int csvCount = countCsvFiles(configsDir);
    if (hasPartialSyncMarkers(codeDir)) {
      pendingPackageHash = null;
      stablePackagePolls = 0;
      pendingConfigsHash = null;
      stableConfigsPolls = 0;
      clearStagedChange();
      return recordPoll(
          nowMs,
          new PollOutcome(
              ActionType.NONE, "Waiting for code/ sync to finish (partial file present)", null),
          pkgCount,
          csvCount);
    }

    String platform = robot.controllerPlatform();
    Path latestPkg = findNewestFluxPkg(codeDir, platform);
    boolean configsPartial = hasPartialSyncMarkers(configsDir);
    boolean hasConfigs = !configsPartial && csvCount > 0;

    if (latestPkg != null || hasConfigs || configsPartial) {
      emptyCodeNotified = false;
    }

    String skippedNote = null;
    if (latestPkg != null) {
      PollOutcome pkgOutcome = processPackageDrop(latestPkg, platform, hasConfigs, nowMs);
      if (pkgOutcome != null) {
        return recordPoll(nowMs, pkgOutcome, pkgCount, csvCount);
      }
      skippedNote = "Package " + latestPkg.getFileName() + " already applied or rejected";
    }

    if (configsPartial) {
      pendingConfigsHash = null;
      stableConfigsPolls = 0;
      if (stagedChange != null && stagedChange.kind() == ChangeKind.CONFIGS) {
        clearStagedChange();
      }
      return recordPoll(
          nowMs,
          new PollOutcome(
              ActionType.NONE,
              "Waiting for code/configs/ sync to finish (partial file present)",
              null),
          pkgCount,
          csvCount);
    }

    if (hasConfigs) {
      PollOutcome cfgOutcome = processConfigsDrop(configsDir, platform, nowMs);
      if (cfgOutcome != null) {
        return recordPoll(nowMs, cfgOutcome, pkgCount, csvCount);
      }
      skippedNote =
          stableConfigsPolls > 0 && stableConfigsPolls < REQUIRED_STABLE_POLLS
              ? "Stabilizing code/configs/ ("
                  + stableConfigsPolls
                  + "/"
                  + REQUIRED_STABLE_POLLS
                  + " polls)"
              : "code/configs/ already applied or rejected";
    }

    if (latestPkg == null && !hasConfigs) {
      pendingPackageHash = null;
      stablePackagePolls = 0;
      pendingConfigsHash = null;
      stableConfigsPolls = 0;
      clearStagedChange();
      if (store.hasAnyActiveDrop() && !emptyCodeNotified) {
        emptyCodeNotified = true;
        notifications.notify(
            "WARN",
            "FluxTray Code Folder Empty",
            "code/ is empty — no automatic restore will run. Use Restore STABLE if you want to"
                + " roll back.");
      }
      return recordPoll(
          nowMs,
          new PollOutcome(ActionType.NONE, "code/ is empty — no automatic restore", null),
          pkgCount,
          csvCount);
    }

    clearStagedChange();
    return recordPoll(
        nowMs,
        new PollOutcome(ActionType.NONE, skippedNote != null ? skippedNote : "Idle", null),
        pkgCount,
        csvCount);
  }

  private PollOutcome recordPoll(long nowMs, PollOutcome outcome, int pkgCount, int csvCount) {
    lastDiagnostics =
        new WatcherDiagnostics(
            codeDir,
            nowMs,
            outcome.action(),
            outcome.summary() != null ? outcome.summary() : "Idle",
            pkgCount,
            csvCount);
    return outcome;
  }

  /**
   * Confirms and applies the currently staged drop (still enforcing lockouts and backup checks).
   */
  public synchronized PollOutcome confirmAndApplyStaged(String expectedHash, long nowMs)
      throws IOException {
    StagedChange current = this.stagedChange;
    if (current == null) {
      return new PollOutcome(ActionType.NONE, "No staged update waiting for confirmation.", null);
    }
    if (expectedHash != null
        && !expectedHash.isBlank()
        && !expectedHash.equals(current.contentHash())) {
      return new PollOutcome(
          ActionType.NONE,
          "Staged update changed before confirmation; review the newer update first.",
          null);
    }
    if (codeDir == null || !Files.isDirectory(codeDir) || hasPartialSyncMarkers(codeDir)) {
      clearStagedChange();
      return new PollOutcome(
          ActionType.NONE, "Staged update is no longer ready (folder missing or syncing).", null);
    }
    if (!current.hasConfirmedTarget()) {
      String resolved = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
      if (resolved == null) {
        return new PollOutcome(
            ActionType.NONE, "Connect and identify the target robot before applying.", null);
      }
      stagedChange = withTargetRobot(current, resolved);
      stagedChangeListener.accept(stagedChange);
      return new PollOutcome(
          ActionType.NONE,
          "Target robot identified as "
              + resolved
              + " — review the updated preview and confirm again.",
          null);
    }
    String expectedTargetRobot = current.targetRobot();
    String platform = robot.controllerPlatform();
    PollOutcome result;
    if (current.kind() == ChangeKind.PACKAGE) {
      if (!Files.isRegularFile(current.sourcePath())
          || !current
              .contentHash()
              .equals(DriveWatcherStateStore.sha256File(current.sourcePath()))) {
        clearStagedChange();
        return new PollOutcome(
            ActionType.NONE, "Staged package changed or was removed before apply.", null);
      }
      Path configsDir = codeDir.resolve("configs");
      boolean hasConfigs =
          !hasPartialSyncMarkers(configsDir)
              && Files.isDirectory(configsDir)
              && hasAnyCsvFile(configsDir);
      result =
          executePackageApply(
              current.sourcePath(),
              current.contentHash(),
              platform,
              hasConfigs,
              expectedTargetRobot,
              nowMs);
    } else {
      Path configsDir = current.sourcePath();
      if (!Files.isDirectory(configsDir)
          || hasPartialSyncMarkers(configsDir)
          || !hasAnyCsvFile(configsDir)
          || !current.contentHash().equals(DriveWatcherStateStore.sha256CsvDirectory(configsDir))) {
        clearStagedChange();
        return new PollOutcome(
            ActionType.NONE, "Staged configs changed or were removed before apply.", null);
      }
      result =
          executeConfigsApply(
              configsDir, current.contentHash(), platform, expectedTargetRobot, nowMs);
    }
    if (result.action() == ActionType.DEPLOYED_PACKAGE
        || result.action() == ActionType.DEPLOYED_UNVERIFIED
        || result.action() == ActionType.PUSHED_CONFIGS
        || result.action() == ActionType.PUSHED_CONFIGS_UNVERIFIED
        || (result.action() == ActionType.NONE && result.summary().startsWith("Already "))) {
      dismissedStagedHash = null;
      clearStagedChange();
    }
    return result;
  }

  /** Dismisses the currently staged preview until the drop changes or FluxTray restarts. */
  public synchronized void dismissStagedChange(String expectedHash) {
    if (stagedChange == null) {
      return;
    }
    if (expectedHash == null
        || expectedHash.isBlank()
        || expectedHash.equals(stagedChange.contentHash())) {
      dismissedStagedHash = stagedChange.contentHash();
      clearStagedChange();
    }
  }

  private PollOutcome processPackageDrop(
      Path latestPkg, String platform, boolean hasConfigs, long nowMs) throws IOException {
    String pkgHash = resolvePackageHashCached(latestPkg, platform);
    String connectedId = applyStep.connectedRobotId();
    if (connectedId == null
        && (store.appliedPackageHashByRobot.containsValue(pkgHash)
            || store.rejectedPackageHashByRobot.containsValue(pkgHash))) {
      connectedId = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
    }
    if (store.isPackageAlreadyApplied(pkgHash, connectedId)) {
      if (!Boolean.TRUE.equals(store.hadActivePackageByRobot.get(connectedId))) {
        store.hadActivePackageByRobot.put(connectedId, Boolean.TRUE);
        store.persist();
      }
      return null;
    }
    if (store.isPackageRejectedForScope(pkgHash, platform, connectedId)) {
      return null;
    }

    if (pkgHash.equals(pendingPackageHash)) {
      stablePackagePolls++;
    } else {
      pendingPackageHash = pkgHash;
      stablePackagePolls = 1;
    }
    if (stablePackagePolls < REQUIRED_STABLE_POLLS) {
      return new PollOutcome(
          ActionType.NONE, "Stabilizing package " + latestPkg.getFileName(), null);
    }

    String validateOpKey = "validate-pkg:" + platform + ":" + pkgHash;
    if (!pkgHash.equals(lastValidatedPackageHash)
        || !platform.equals(lastValidatedPackagePlatform)) {
      if (applyStep.isBackedOffForOperation(validateOpKey, nowMs)) {
        return new PollOutcome(
            ActionType.NONE,
            "Backing off transient validation I/O error for " + latestPkg.getFileName(),
            null);
      }
      try {
        packageValidationExtractCount++;
        lastValidatedPackageManifest = packageValidator.validate(latestPkg, platform);
        lastValidatedPackageHash = pkgHash;
        lastValidatedPackagePlatform = platform;
        applyStep.clearOperationFailureState();
      } catch (PackageDeployer.PlatformMismatchException mismatch) {
        store.rejectedPackageHashByPlatform.put(platform, pkgHash);
        pendingPackageHash = null;
        stablePackagePolls = 0;
        store.persist();
        String msg =
            "Rejected invalid package " + latestPkg.getFileName() + ": " + mismatch.getMessage();
        notifications.notify("ERROR", "FluxTray Package Rejected", msg);
        return new PollOutcome(ActionType.REJECTED_INVALID_PACKAGE, msg, null);
      } catch (PackageDeployer.PackageValidationException | IllegalArgumentException badPkg) {
        String rejectRobotId =
            connectedId != null ? connectedId : applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
        store.latchRejectedPackage(pkgHash, platform, rejectRobotId);
        pendingPackageHash = null;
        stablePackagePolls = 0;
        store.persist();
        String msg =
            "Rejected invalid package " + latestPkg.getFileName() + ": " + badPkg.getMessage();
        notifications.notify("ERROR", "FluxTray Package Rejected", msg);
        return new PollOutcome(ActionType.REJECTED_INVALID_PACKAGE, msg, null);
      } catch (IllegalStateException badPkg) {
        String rejectRobotId =
            connectedId != null ? connectedId : applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
        store.latchRejectedPackage(pkgHash, platform, rejectRobotId);
        pendingPackageHash = null;
        stablePackagePolls = 0;
        store.persist();
        String msg =
            "Rejected invalid package " + latestPkg.getFileName() + ": " + badPkg.getMessage();
        notifications.notify("ERROR", "FluxTray Package Rejected", msg);
        return new PollOutcome(ActionType.REJECTED_INVALID_PACKAGE, msg, null);
      } catch (IOException transientIo) {
        applyStep.recordOperationFailure(
            nowMs, validateOpKey, "FluxTray Package Read Error", transientIo);
        return new PollOutcome(
            ActionType.NONE,
            "Transient I/O error validating "
                + latestPkg.getFileName()
                + " (will retry): "
                + transientIo.getMessage(),
            null);
      }
    }

    if (connectedId == null) {
      connectedId = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
      if (store.isPackageAlreadyApplied(pkgHash, connectedId)) {
        if (!Boolean.TRUE.equals(store.hadActivePackageByRobot.get(connectedId))) {
          store.hadActivePackageByRobot.put(connectedId, Boolean.TRUE);
          store.persist();
        }
        return null;
      }
      if (store.isPackageRejectedForScope(pkgHash, platform, connectedId)) {
        pendingPackageHash = null;
        stablePackagePolls = 0;
        return null;
      }
    }

    if (applyMode == ApplyMode.STAGE_CONFIRM) {
      if (pkgHash.equals(dismissedStagedHash)) {
        return new PollOutcome(
            ActionType.NONE, "Staged package dismissed by user: " + latestPkg.getFileName(), null);
      }
      String expectedTarget = connectedId != null ? connectedId : UNKNOWN_TARGET_LABEL;
      if (stagedChange == null
          || stagedChange.kind() != ChangeKind.PACKAGE
          || !pkgHash.equals(stagedChange.contentHash())
          || !expectedTarget.equals(stagedChange.targetRobot())) {
        StagedChange preview =
            buildPackageStagedChange(latestPkg, pkgHash, platform, connectedId, nowMs);
        setStagedChange(preview);
      }
      return new PollOutcome(
          ActionType.STAGED_FOR_CONFIRMATION,
          "Staged " + latestPkg.getFileName() + " for confirmation (no changes written yet).",
          null);
    }

    PollOutcome result = executePackageApply(latestPkg, pkgHash, platform, hasConfigs, null, nowMs);
    return result.action() == ActionType.NONE && result.summary().startsWith("Already ")
        ? null
        : result;
  }

  private PollOutcome executePackageApply(
      Path latestPkg,
      String pkgHash,
      String platform,
      boolean hasConfigs,
      String expectedTargetRobot,
      long nowMs) {
    String targetVer = latestPkg.getFileName().toString();
    return applyStep.runGuarded(
        nowMs,
        AttemptJournal.AttemptKind.ROBOT_DEPLOY,
        targetVer,
        "package deploy",
        "FluxTray Deploy Failed",
        robotId -> "pkg:" + robotId + ":" + pkgHash,
        robotId -> {
          if (expectedTargetRobot != null && !expectedTargetRobot.equalsIgnoreCase(robotId)) {
            String nextTarget =
                BOOTSTRAP_ROBOT_KEY.equals(robotId) ? UNKNOWN_TARGET_LABEL : robotId;
            if (stagedChange != null && pkgHash.equals(stagedChange.contentHash())) {
              stagedChange = withTargetRobot(stagedChange, nextTarget);
              stagedChangeListener.accept(stagedChange);
            }
            return new PollOutcome(
                ActionType.NONE,
                "Connected robot changed to "
                    + nextTarget
                    + " — review updated preview before applying.",
                null);
          }
          if (pkgHash.equals(store.appliedPackageHashByRobot.get(robotId))) {
            pendingPackageHash = null;
            stablePackagePolls = 0;
            if (!BOOTSTRAP_ROBOT_KEY.equals(robotId)
                && !Boolean.TRUE.equals(store.hadActivePackageByRobot.get(robotId))) {
              store.hadActivePackageByRobot.put(robotId, Boolean.TRUE);
              store.persist();
            }
            return new PollOutcome(ActionType.NONE, "Already applied to " + robotId, null);
          }
          if (pkgHash.equals(store.rejectedPackageHashByRobot.get(robotId))) {
            return new PollOutcome(ActionType.NONE, "Already rejected for " + robotId, null);
          }
          return null;
        },
        (robotId, preLogs, attempt) -> {
          PackageDeployer.DeployStamp stamp;
          try {
            String deployRobotId = BOOTSTRAP_ROBOT_KEY.equals(robotId) ? null : robotId;
            stamp = deployer.deployPackage(latestPkg, robot, true, deployRobotId);
          } catch (IOException | RuntimeException deployEx) {
            if (deployer.didLastDeploySwapConfigs()) {
              String failWarn = deployer.getLastDeployConfigWarning();
              if (failWarn != null && !failWarn.isBlank()) {
                clearAppliedConfigsState(robotId, true);
                notifications.notify(
                    "WARN",
                    "FluxTray Deploy Config Warning",
                    formatConfigWarningToast(
                        latestPkg.getFileName().toString(),
                        robotId,
                        null,
                        deployer.getLastDeployDifferingCsvs(),
                        failWarn,
                        hasConfigs));
              }
            }
            throw deployEx;
          }
          String cfgWarning = deployer.getLastDeployConfigWarning();
          boolean hasCfgWarning = cfgWarning != null && !cfgWarning.isBlank();
          store.appliedPackageHashByRobot.put(robotId, pkgHash);
          store.rejectedPackageHashByRobot.remove(robotId);
          store.rejectedPackageHashByPlatform.remove(platform);
          if (hasCfgWarning) {
            // Clear only when package CSVs differed from live CSVs so matching packages avoid
            // a redundant rollback-ring rotation and second restart.
            clearAppliedConfigsState(robotId, false);
          }
          if (!BOOTSTRAP_ROBOT_KEY.equals(robotId)) {
            store.hadActivePackageByRobot.put(robotId, Boolean.TRUE);
            store.persist();
          }
          pendingPackageHash = null;
          stablePackagePolls = 0;
          String restartWarn = deployer.getLastDeployRestartWarning();
          boolean needsStable =
              deployer.didLastDeployRequireStablePromotion()
                  && !deployer.didLastDeployPromoteStable();
          if (restartWarn != null && !restartWarn.isBlank()) {
            persistUnverifiedPackage(robotId, pkgHash, stamp, needsStable);
            String unvMsg = PostRestartVerifier.UNVERIFIED_PREFIX + ": " + restartWarn;
            notifications.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unvMsg);
            return new PollOutcome(ActionType.DEPLOYED_UNVERIFIED, unvMsg, preLogs);
          }
          PostRestartVerifier.VerificationResult verify =
              PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(stamp, robotId),
                  verifyTimeoutMs,
                  verifyPollIntervalMs,
                  deployer.getLastPreRestartSample(),
                  deployer.getLastPreRestartClockMs());
          if (attempt != null) {
            attempt.setObservedVersion(verify.observedVersion());
          }
          if (!verify.isVerified()) {
            persistUnverifiedPackage(robotId, pkgHash, stamp, needsStable);
            String unvMsg =
                verify.summary()
                    + " ("
                    + stamp.packageName()
                    + ", git="
                    + stamp.gitSha()
                    + ", cfg="
                    + stamp.configSha()
                    + ")";
            notifications.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unvMsg);
            return new PollOutcome(ActionType.DEPLOYED_UNVERIFIED, unvMsg, preLogs);
          }
          if (store.unverifiedPackageByRobot.remove(robotId) != null) {
            store.persist();
          }
          String msg =
              "Deployed "
                  + stamp.packageName()
                  + " to "
                  + robotId
                  + " (git="
                  + stamp.gitSha()
                  + ", cfg="
                  + stamp.configSha()
                  + ") and verified after restart.";
          if (hasCfgWarning) {
            String warnMsg =
                formatConfigWarningToast(
                    stamp.packageName(),
                    robotId,
                    stamp.configSha(),
                    deployer.getLastDeployDifferingCsvs(),
                    cfgWarning,
                    hasConfigs);
            notifications.notify("WARN", "FluxTray Deploy Config Warning", warnMsg);
            return new PollOutcome(ActionType.DEPLOYED_PACKAGE, warnMsg, preLogs);
          }
          notifications.notify("INFO", "FluxTray Deploy Complete", msg);
          return new PollOutcome(ActionType.DEPLOYED_PACKAGE, msg, preLogs);
        });
  }

  private void clearAppliedConfigsState(String robotId, boolean persistNow) {
    store.appliedConfigsHashByRobot.remove(robotId);
    store.hadActiveConfigsByRobot.remove(robotId);
    pendingConfigsHash = null;
    stableConfigsPolls = 0;
    if (persistNow && !BOOTSTRAP_ROBOT_KEY.equals(robotId)) {
      store.persist();
    }
  }

  private static String formatConfigWarningToast(
      String pkgName,
      String robotId,
      String configSha,
      List<String> differingCsvs,
      String fallbackWarning,
      boolean hasConfigs) {
    // Put differing filenames first so Win32 NOTIFYICONDATAW.szInfo (255 chars) does not clip them.
    String tail =
        hasConfigs
            ? " code/configs/ re-pushes after 2 stable polls (unless rejected)."
            : " Commit live CSVs and rebuild STABLE.";
    if (differingCsvs == null || differingCsvs.isEmpty()) {
      return fallbackWarning + tail;
    }
    String cfgTag =
        (configSha != null && !configSha.isBlank()) ? " cfg=" + configSha : " (partial)";
    return "CSV diff ("
        + String.join(", ", differingCsvs)
        + ") overwritten by "
        + pkgName
        + " on "
        + robotId
        + cfgTag
        + "."
        + tail;
  }

  private PollOutcome processConfigsDrop(Path configsDir, String platform, long nowMs)
      throws IOException {
    String cfgHash = resolveConfigsHashCached(configsDir, platform);
    String connectedId = applyStep.connectedRobotId();
    if (connectedId == null
        && (store.appliedConfigsHashByRobot.containsValue(cfgHash)
            || store.rejectedConfigsHashByRobot.containsValue(cfgHash))) {
      connectedId = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
    }
    if (store.isConfigsAlreadyApplied(cfgHash, connectedId)) {
      if (!Boolean.TRUE.equals(store.hadActiveConfigsByRobot.get(connectedId))) {
        store.hadActiveConfigsByRobot.put(connectedId, Boolean.TRUE);
        store.persist();
      }
      return null;
    }
    String rejectionScope = DriveWatcherStateStore.configRejectionScope(connectedId, platform);
    if (cfgHash.equals(store.rejectedConfigsHashByRobot.get(rejectionScope))) {
      return null;
    }

    if (cfgHash.equals(pendingConfigsHash)) {
      stableConfigsPolls++;
    } else {
      pendingConfigsHash = cfgHash;
      stableConfigsPolls = 1;
    }
    if (stableConfigsPolls < REQUIRED_STABLE_POLLS) {
      return null;
    }

    if (connectedId == null) {
      connectedId = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
      rejectionScope = DriveWatcherStateStore.configRejectionScope(connectedId, platform);
      if (cfgHash.equals(store.rejectedConfigsHashByRobot.get(rejectionScope))) {
        pendingConfigsHash = null;
        stableConfigsPolls = 0;
        return null;
      }
    }

    if (!cfgHash.equals(lastValidatedConfigsHash)
        || !rejectionScope.equals(lastValidatedConfigsScope)) {
      if (!Files.isRegularFile(configsDir.resolve("parameters.csv"))) {
        store.rejectedConfigsHashByRobot.put(rejectionScope, cfgHash);
        pendingConfigsHash = null;
        stableConfigsPolls = 0;
        store.persist();
        notifications.notify(
            "ERROR", "FluxFig Config Folder Incomplete", PARTIAL_CONFIGS_ERROR_MESSAGE);
        return new PollOutcome(
            ActionType.REJECTED_INVALID_CONFIG, PARTIAL_CONFIGS_ERROR_MESSAGE, null);
      }
      List<String> violations;
      try {
        FluxFig localCheck = new FluxFig(configsDir);
        if (connectedId != null) {
          localCheck.setActiveProfile(connectedId);
        }
        violations = localCheck.validateStrict();
      } catch (RuntimeException parseEx) {
        store.rejectedConfigsHashByRobot.put(rejectionScope, cfgHash);
        pendingConfigsHash = null;
        stableConfigsPolls = 0;
        store.persist();
        String msg = "Blocked malformed code/configs/*.csv push: " + parseEx.getMessage();
        notifications.notify("ERROR", "FluxFig Validation Blocked", msg);
        return new PollOutcome(ActionType.REJECTED_INVALID_CONFIG, msg, null);
      }
      if (!violations.isEmpty()) {
        store.rejectedConfigsHashByRobot.put(rejectionScope, cfgHash);
        pendingConfigsHash = null;
        stableConfigsPolls = 0;
        store.persist();
        String msg = "Blocked unsafe code/configs/*.csv push: " + violations.get(0);
        notifications.notify("ERROR", "FluxFig Validation Blocked", msg);
        return new PollOutcome(ActionType.REJECTED_INVALID_CONFIG, msg, null);
      }
      lastValidatedConfigsHash = cfgHash;
      lastValidatedConfigsScope = rejectionScope;
    }

    if (applyMode == ApplyMode.STAGE_CONFIRM) {
      if (cfgHash.equals(dismissedStagedHash)) {
        return new PollOutcome(ActionType.NONE, "Staged configs dismissed by user.", null);
      }
      String expectedTarget = connectedId != null ? connectedId : UNKNOWN_TARGET_LABEL;
      if (stagedChange == null
          || stagedChange.kind() != ChangeKind.CONFIGS
          || !cfgHash.equals(stagedChange.contentHash())
          || !expectedTarget.equals(stagedChange.targetRobot())) {
        StagedChange preview =
            buildConfigsStagedChange(configsDir, cfgHash, platform, connectedId, nowMs);
        setStagedChange(preview);
      }
      return new PollOutcome(
          ActionType.STAGED_FOR_CONFIRMATION,
          "Staged code/configs/ for confirmation (no changes written yet).",
          null);
    }

    PollOutcome result = executeConfigsApply(configsDir, cfgHash, platform, null, nowMs);
    return result.action() == ActionType.NONE && result.summary().startsWith("Already ")
        ? null
        : result;
  }

  private PollOutcome executeConfigsApply(
      Path configsDir, String cfgHash, String platform, String expectedTargetRobot, long nowMs) {
    return applyStep.runGuarded(
        nowMs,
        AttemptJournal.AttemptKind.CONFIG_CHANGE,
        "configs:" + cfgHash.substring(0, Math.min(8, cfgHash.length())),
        "config push",
        "FluxTray Config Push Failed",
        robotId -> "cfg:" + robotId + ":" + cfgHash,
        robotId -> {
          if (expectedTargetRobot != null && !expectedTargetRobot.equalsIgnoreCase(robotId)) {
            String nextTarget =
                BOOTSTRAP_ROBOT_KEY.equals(robotId) ? UNKNOWN_TARGET_LABEL : robotId;
            if (stagedChange != null && cfgHash.equals(stagedChange.contentHash())) {
              stagedChange = withTargetRobot(stagedChange, nextTarget);
              stagedChangeListener.accept(stagedChange);
            }
            return new PollOutcome(
                ActionType.NONE,
                "Connected robot changed to "
                    + nextTarget
                    + " — review updated preview before applying.",
                null);
          }
          if (cfgHash.equals(store.appliedConfigsHashByRobot.get(robotId))) {
            pendingConfigsHash = null;
            stableConfigsPolls = 0;
            if (!BOOTSTRAP_ROBOT_KEY.equals(robotId)
                && !Boolean.TRUE.equals(store.hadActiveConfigsByRobot.get(robotId))) {
              store.hadActiveConfigsByRobot.put(robotId, Boolean.TRUE);
              store.persist();
            }
            return new PollOutcome(ActionType.NONE, "Already applied to " + robotId, null);
          }
          if (cfgHash.equals(store.rejectedConfigsHashByRobot.get(robotId))) {
            return new PollOutcome(ActionType.NONE, "Already rejected for " + robotId, null);
          }
          return null;
        },
        (robotId, preLogs, attempt) -> {
          RobotHeartbeatGuard.HeartbeatSample preSample = null;
          long preClockMs = robot.clockMs().getAsLong();
          try {
            preSample = robot.readRobotStateHeartbeatSample();
          } catch (IOException ignored) {
          }
          String deployedSha =
              configSwitcher.pushFluxFigConfigs(configsDir, null, FluxFig.Mode.PRODUCTION, robot);
          store.appliedConfigsHashByRobot.put(robotId, cfgHash);
          store.rejectedConfigsHashByRobot.remove(robotId);
          store.rejectedConfigsHashByRobot.remove(
              DriveWatcherStateStore.platformScopeKey(platform));
          if (!BOOTSTRAP_ROBOT_KEY.equals(robotId)) {
            store.hadActiveConfigsByRobot.put(robotId, Boolean.TRUE);
            store.persist();
          }
          pendingConfigsHash = null;
          stableConfigsPolls = 0;
          PostRestartVerifier.VerificationResult verify =
              PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forConfig(
                      robotId, deployedSha, "STABLE", "STABLE", FluxFig.Mode.PRODUCTION),
                  verifyTimeoutMs,
                  verifyPollIntervalMs,
                  preSample,
                  preClockMs);
          if (attempt != null) {
            attempt.setObservedVersion(
                verify.observedConfigSha().isBlank()
                    ? verify.observedVersion()
                    : "configs:" + verify.observedConfigSha());
          }
          if (!verify.isVerified()) {
            String unvMsg = verify.summary() + " (configs sha=" + deployedSha + ")";
            notifications.notify("WARN", PostRestartVerifier.UNVERIFIED_PREFIX, unvMsg);
            return new PollOutcome(ActionType.PUSHED_CONFIGS_UNVERIFIED, unvMsg, preLogs);
          }
          String msg =
              "Pushed code/configs/*.csv to "
                  + robotId
                  + " (sha="
                  + deployedSha
                  + ") and verified after restart.";
          notifications.notify("INFO", "FluxTray Configs Pushed", msg);
          return new PollOutcome(ActionType.PUSHED_CONFIGS, msg, preLogs);
        });
  }

  private StagedChange buildPackageStagedChange(
      Path latestPkg, String pkgHash, String platform, String connectedId, long nowMs) {
    PackageManifest m = lastValidatedPackageManifest;
    String channel = m != null && m.channel() != null ? m.channel() : "UNKNOWN";
    String target = connectedId != null ? connectedId : UNKNOWN_TARGET_LABEL;
    String changes =
        m != null
            ? "Replace robot JAR and deploy/configs with "
                + m.packageName()
                + " (git="
                + m.gitSha()
                + ", cfg="
                + m.configSha()
                + ")"
            : "Replace robot JAR and deploy/configs with " + latestPkg.getFileName();
    boolean hasPrevStable = false;
    try {
      if (robot.isReachable()) {
        hasPrevStable = robot.remoteFileExists("jars/prev_stable.jar");
      }
    } catch (IOException ignored) {
    }
    boolean updatesStable = m != null && "STABLE".equalsIgnoreCase(m.channel()) && !m.gitDirty();
    String rollback =
        "Current code + configs are backed up to rollback slot 1 first (if backup fails, apply is"
            + " held). "
            + (updatesStable
                ? "Clean STABLE also updates Restore STABLE."
                : (hasPrevStable
                    ? "Restore STABLE stays available."
                    : "No prev_stable.jar on robot yet — use rollback slot 1 if needed."));
    return new StagedChange(
        ChangeKind.PACKAGE,
        latestPkg,
        latestPkg.getFileName().toString(),
        pkgHash,
        channel,
        target,
        platform,
        changes,
        List.of(),
        "Restarts robot code (~30-60 s). Confirm version after restart; press Y to reset heading.",
        "Pending robot logs are backed up before writing; if backup fails, deploy is held.",
        rollback,
        "Pausing stops checking code/ until resumed; resuming stages drops for confirmation.",
        nowMs);
  }

  private StagedChange buildConfigsStagedChange(
      Path configsDir, String cfgHash, String platform, String connectedId, long nowMs) {
    String target = connectedId != null ? connectedId : UNKNOWN_TARGET_LABEL;
    List<String> diffs = List.of();
    try {
      if (robot.isReachable()) {
        diffs = PackageDeployer.detectPackageVsLiveConfigDiffs(configsDir, robot);
      }
    } catch (IOException ignored) {
    }
    String changes =
        diffs.isEmpty()
            ? "Replace deploy/configs/*.csv in STABLE (PRODUCTION) mode."
            : "Replace deploy/configs/*.csv in STABLE mode (" + diffs.size() + " file(s) differ).";
    return new StagedChange(
        ChangeKind.CONFIGS,
        configsDir,
        "code/configs/",
        cfgHash,
        "STABLE",
        target,
        platform,
        changes,
        List.copyOf(diffs),
        "Restarts robot code (~30-60 s) so boot-time settings reload.",
        "Pending robot logs are backed up before writing; if backup fails, push is held.",
        "Previous configs are saved to rollback slot 1 first; Restore STABLE base refreshes.",
        "Pausing stops checking code/ until resumed; resuming stages drops for confirmation.",
        nowMs);
  }

  private record UnverifiedPackageRecord(
      String pkgHash,
      String packageName,
      String gitSha,
      String configSha,
      String channel,
      boolean needsStablePromotion,
      boolean hadPreValid,
      long prePid,
      long preEpochMs,
      long preMonoMs) {
    String encode() {
      return String.join(
          "|",
          safeToken(pkgHash),
          safeToken(packageName),
          safeToken(gitSha),
          safeToken(configSha),
          safeToken(channel),
          Boolean.toString(needsStablePromotion),
          Boolean.toString(hadPreValid),
          Long.toString(prePid),
          Long.toString(preEpochMs),
          Long.toString(preMonoMs));
    }

    static UnverifiedPackageRecord decode(String raw) {
      if (raw == null || raw.isBlank()) {
        return null;
      }
      String[] p = raw.split("\\|", -1);
      if (p.length != 10) {
        return null;
      }
      try {
        return new UnverifiedPackageRecord(
            p[0],
            p[1],
            p[2],
            p[3],
            p[4],
            Boolean.parseBoolean(p[5]),
            Boolean.parseBoolean(p[6]),
            Long.parseLong(p[7]),
            Long.parseLong(p[8]),
            Long.parseLong(p[9]));
      } catch (NumberFormatException nfe) {
        return null;
      }
    }

    private static String safeToken(String s) {
      return s == null ? "" : s.replace('|', '_');
    }
  }

  private void persistUnverifiedPackage(
      String robotId, String pkgHash, PackageDeployer.DeployStamp stamp, boolean needsStable) {
    if (robotId == null
        || BOOTSTRAP_ROBOT_KEY.equals(robotId)
        || RobotFileOps.isUnknownRobotIdentity(robotId)
        || stamp == null) {
      return;
    }
    RobotHeartbeatGuard.HeartbeatSample pre = deployer.getLastPreRestartSample();
    RobotFileOps.HeartbeatStatus preHb = pre != null ? pre.status() : null;
    boolean hadPreValid = preHb != null && preHb.valid() && preHb.heartbeat() != null;
    UnverifiedPackageRecord rec =
        new UnverifiedPackageRecord(
            pkgHash,
            stamp.packageName(),
            stamp.gitSha(),
            stamp.configSha(),
            stamp.channel(),
            needsStable,
            hadPreValid,
            hadPreValid ? pre.heartbeatPid() : -1L,
            hadPreValid ? preHb.epochMs() : Long.MIN_VALUE,
            hadPreValid ? preHb.heartbeat().monoMs() : -1L);
    store.unverifiedPackageByRobot.put(robotId, rec.encode());
    store.persist();
  }

  private void reconcileUnverifiedDeploys(long nowMs) {
    if (store.unverifiedPackageByRobot.isEmpty() || applyStep.isLockedOut()) {
      return;
    }
    String connectedId = applyStep.connectedRobotId();
    if (connectedId == null) {
      connectedId = applyStep.tryResolveConnectedRobotIdQuietly(nowMs);
    }
    if (connectedId == null) {
      return;
    }
    String raw = store.unverifiedPackageByRobot.get(connectedId);
    UnverifiedPackageRecord rec = UnverifiedPackageRecord.decode(raw);
    if (rec == null) {
      return;
    }
    PackageDeployer.DeployStamp expectedStamp =
        new PackageDeployer.DeployStamp(
            rec.packageName(), rec.channel(), rec.gitSha(), rec.configSha(), "", 0L);
    PostRestartVerifier.VerificationResult v =
        PostRestartVerifier.verifyOnceWithBaseline(
            robot,
            PostRestartVerifier.Expectation.forPackage(expectedStamp, connectedId),
            rec.hadPreValid(),
            rec.prePid(),
            rec.preEpochMs(),
            rec.preMonoMs());
    if (!v.isVerified()) {
      // If a fresh live JVM reports a different deployed package/gitSha (e.g. manual deploy or
      // restore superseded the pending deploy), drop the stale unverified entry.
      if (v.heartbeatConfirmed()
          && connectedId.equalsIgnoreCase(v.observedRobot())
          && v.observedVersion() != null
          && v.observedVersion().contains(" git=")
          && !(rec.packageName() + " git=" + rec.gitSha()).equals(v.observedVersion())) {
        store.unverifiedPackageByRobot.remove(connectedId);
        store.persist();
      }
      return;
    }
    if (rec.needsStablePromotion()) {
      try {
        if (!deployer.promoteCurrentAsStableIfMatching(
            robot, rec.packageName(), rec.gitSha(), rec.configSha())) {
          return;
        }
      } catch (IOException | IllegalStateException ignored) {
        return;
      }
    }
    store.unverifiedPackageByRobot.remove(connectedId);
    store.persist();
    notifications.notify(
        "INFO",
        "FluxTray Deploy Verified",
        "Verified "
            + rec.packageName()
            + " on "
            + connectedId
            + " after restart (no redeploy needed).");
  }

  private static StagedChange withTargetRobot(StagedChange base, String targetRobot) {
    return new StagedChange(
        base.kind(),
        base.sourcePath(),
        base.sourceName(),
        base.contentHash(),
        base.channel(),
        targetRobot,
        base.targetPlatform(),
        base.changesSummary(),
        base.differingCsvs(),
        base.restartEffect(),
        base.pendingLogsEffect(),
        base.rollbackEffect(),
        base.pauseResumeEffect(),
        base.stagedAtEpochMs());
  }

  private void setStagedChange(StagedChange change) {
    this.stagedChange = change;
    if (!change.contentHash().equals(lastStagedNotifiedHash)) {
      lastStagedNotifiedHash = change.contentHash();
      notifications.notify(
          "INFO",
          "FluxTray Update Staged",
          "Staged "
              + change.sourceName()
              + " ["
              + change.channel()
              + "] — review and confirm to apply.");
    }
    stagedChangeListener.accept(change);
  }

  private void clearStagedChange() {
    if (this.stagedChange != null) {
      this.stagedChange = null;
      this.lastStagedNotifiedHash = null;
      stagedChangeListener.accept(null);
    }
  }

  static boolean hasPartialSyncMarkers(Path dir) throws IOException {
    if (dir == null || !Files.isDirectory(dir)) {
      return false;
    }
    try (Stream<Path> s = Files.list(dir)) {
      return s.anyMatch(p -> {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".part")
            || n.endsWith(".tmp")
            || n.endsWith(".crdownload")
            || n.endsWith(".download")
            || n.endsWith(".gdownload")
            || n.endsWith(".partial")
            || n.endsWith(".syncthing")
            || n.startsWith("~$")
            || n.startsWith(".~");
      });
    }
  }

  private String resolvePackageHashCached(Path latestPkg, String platform) throws IOException {
    long size = Files.size(latestPkg);
    long mtime = DriveWatcherStateStore.lastModifiedSafe(latestPkg);
    String connectedId = applyStep.connectedRobotId();
    if (cachedPkgFingerprint != null
        && cachedPkgFingerprint.path().equals(latestPkg)
        && cachedPkgFingerprint.sizeBytes() == size
        && cachedPkgFingerprint.lastModifiedMs() == mtime) {
      String cachedHash = cachedPkgFingerprint.sha256();
      boolean settled =
          store.isPackageAlreadyApplied(cachedHash, connectedId)
              || store.isPackageRejectedForScope(cachedHash, platform, connectedId)
              || (cachedHash.equals(pendingPackageHash)
                  && stablePackagePolls >= REQUIRED_STABLE_POLLS);
      if (settled) {
        return cachedHash;
      }
    }
    String computed = DriveWatcherStateStore.sha256File(latestPkg);
    cachedPkgFingerprint = new CachedFileFingerprint(latestPkg, size, mtime, computed);
    return computed;
  }

  private String resolveConfigsHashCached(Path configsDir, String platform) throws IOException {
    String metaSig = DriveWatcherStateStore.csvDirectoryMetadataSignature(configsDir);
    String connectedId = applyStep.connectedRobotId();
    String rejectionScope = DriveWatcherStateStore.configRejectionScope(connectedId, platform);
    if (metaSig.equals(cachedConfigsMetadataSignature) && cachedConfigsHash != null) {
      boolean settled =
          store.isConfigsAlreadyApplied(cachedConfigsHash, connectedId)
              || cachedConfigsHash.equals(store.rejectedConfigsHashByRobot.get(rejectionScope))
              || (cachedConfigsHash.equals(pendingConfigsHash)
                  && stableConfigsPolls >= REQUIRED_STABLE_POLLS);
      if (settled) {
        return cachedConfigsHash;
      }
    }
    String computed = DriveWatcherStateStore.sha256CsvDirectory(configsDir);
    cachedConfigsMetadataSignature = metaSig;
    cachedConfigsHash = computed;
    return computed;
  }

  private static boolean hasAnyCsvFile(Path dir) throws IOException {
    return countCsvFiles(dir) > 0;
  }

  private static int countCsvFiles(Path dir) throws IOException {
    if (dir == null || !Files.isDirectory(dir)) {
      return 0;
    }
    try (Stream<Path> s = Files.list(dir)) {
      return (int)
          s.filter(Files::isRegularFile)
              .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
              .count();
    }
  }

  private static int countFluxPkgFiles(Path dir) throws IOException {
    if (dir == null || !Files.isDirectory(dir)) {
      return 0;
    }
    try (Stream<Path> s = Files.list(dir)) {
      return (int)
          s.filter(Files::isRegularFile)
              .filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return !n.startsWith(".")
                    && !n.endsWith(".part")
                    && !n.endsWith(".tmp")
                    && n.endsWith("fluxpkg.zip");
              })
              .count();
    }
  }

  private static Path findNewestFluxPkg(Path dir, String targetPlatform) throws IOException {
    List<Path> candidates;
    try (Stream<Path> s = Files.list(dir)) {
      candidates =
          s.filter(Files::isRegularFile)
              .filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return !n.startsWith(".")
                    && !n.endsWith(".part")
                    && !n.endsWith(".tmp")
                    && n.endsWith("fluxpkg.zip");
              })
              .sorted(
                  Comparator.comparingLong(DriveWatcherStateStore::lastModifiedSafe)
                      .reversed()
                      .thenComparing(
                          Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()))
              .toList();
    }
    if (candidates.isEmpty()) {
      return null;
    }
    if (targetPlatform != null && !targetPlatform.isBlank()) {
      for (Path candidate : candidates) {
        Optional<String> pkgPlatform = PackageDeployer.peekManifestTargetPlatform(candidate);
        if (pkgPlatform.isEmpty() || targetPlatform.equalsIgnoreCase(pkgPlatform.get())) {
          return candidate;
        }
      }
    }
    return candidates.get(0);
  }
}
