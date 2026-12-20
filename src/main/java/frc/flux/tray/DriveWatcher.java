package frc.flux.tray;

import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Watches the synced Google Drive {@code code/} folder (both platform-matched {@code .fluxpkg.zip}
 * bundles and {@code code/configs/*.csv}) with SHA-256 2-poll stabilization, per-robot persisted
 * applied/rejected state via {@link DriveWatcherStateStore}, transient I/O validation retry,
 * pull-pending-logs-FIRST via {@link DriveWatcherApplyStep}, and aligned {@code >= 25 s}
 * empty-{@code code/} rollback debounce.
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

  public enum ActionType {
    NONE,
    DEPLOYED_PACKAGE,
    PUSHED_CONFIGS,
    RESTORED_STABLE,
    RESTORE_UNAVAILABLE,
    REJECTED_INVALID_PACKAGE,
    REJECTED_INVALID_CONFIG,
    DEFERRED_LOCKOUT
  }

  public record PollOutcome(
      ActionType action, String summary, CompletedRunBundle preDeployLogsBundle) {}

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
  private final long emptyCodeRollbackDelayMs;
  private final PackageValidator packageValidator;
  private final DriveWatcherApplyStep applyStep;
  private final DriveWatcherStateStore store;

  private String pendingPackageHash = null;
  private int stablePackagePolls = 0;
  private CachedFileFingerprint cachedPkgFingerprint = null;
  private String lastValidatedPackageHash = null;
  private String lastValidatedPackagePlatform = null;
  private int packageValidationExtractCount = 0;

  private String pendingConfigsHash = null;
  private int stableConfigsPolls = 0;
  private String cachedConfigsMetadataSignature = null;
  private String cachedConfigsHash = null;
  private String lastValidatedConfigsHash = null;
  private String lastValidatedConfigsScope = null;

  private int emptyCodePolls = 0;
  private long emptyCodeSinceMs = -1L;
  private final Set<String> restoreUnavailableNotifiedRobots = new LinkedHashSet<>();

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
    this.emptyCodeRollbackDelayMs = Math.max(0L, emptyCodeRollbackDelayMs);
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
  }

  public Path stateFile() {
    return store.stateFile();
  }

  public synchronized void onRobotConnected() {
    applyStep.onRobotConnected();
    restoreUnavailableNotifiedRobots.clear();
  }

  public synchronized void onRobotDisconnected() {
    applyStep.onRobotDisconnected();
    restoreUnavailableNotifiedRobots.clear();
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
   */
  public synchronized PollOutcome pollOnce(long nowMs) throws IOException {
    if (codeDir == null || !Files.isDirectory(codeDir)) {
      return new PollOutcome(ActionType.NONE, "codeDir absent", null);
    }

    String platform = robot.controllerPlatform();
    Path latestPkg = findNewestFluxPkg(codeDir, platform);
    Path configsDir = codeDir.resolve("configs");
    boolean hasConfigs = Files.isDirectory(configsDir) && hasAnyCsvFile(configsDir);

    if (latestPkg != null || hasConfigs) {
      emptyCodePolls = 0;
      emptyCodeSinceMs = -1L;
      restoreUnavailableNotifiedRobots.clear();
    }

    if (latestPkg != null) {
      PollOutcome pkgOutcome = processPackageDrop(latestPkg, platform, hasConfigs, nowMs);
      if (pkgOutcome != null) {
        return pkgOutcome;
      }
    }

    if (hasConfigs) {
      PollOutcome cfgOutcome = processConfigsDrop(configsDir, platform, nowMs);
      if (cfgOutcome != null) {
        return cfgOutcome;
      }
    }

    if (latestPkg == null && !hasConfigs && store.hasAnyActiveDrop()) {
      PollOutcome emptyOutcome = processEmptyCodeRollback(nowMs);
      if (emptyOutcome != null) {
        return emptyOutcome;
      }
    }

    return new PollOutcome(ActionType.NONE, "Idle", null);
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
        packageValidator.validate(latestPkg, platform);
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

    PollOutcome result =
        applyStep.runGuarded(
            nowMs,
            "package deploy",
            "FluxTray Deploy Failed",
            robotId -> "pkg:" + robotId + ":" + pkgHash,
            robotId -> {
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
            (robotId, preLogs) -> {
              PackageDeployer.DeployStamp stamp;
              try {
                stamp = deployer.deployPackage(latestPkg, robot, true);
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
              String msg =
                  "Deployed "
                      + stamp.packageName()
                      + " to "
                      + robotId
                      + " (git="
                      + stamp.gitSha()
                      + ", cfg="
                      + stamp.configSha()
                      + ") and restarted robot.";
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
    return result.action() == ActionType.NONE && result.summary().startsWith("Already ")
        ? null
        : result;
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

    PollOutcome result =
        applyStep.runGuarded(
            nowMs,
            "config push",
            "FluxTray Config Push Failed",
            robotId -> "cfg:" + robotId + ":" + cfgHash,
            robotId -> {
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
            (robotId, preLogs) -> {
              String deployedSha =
                  configSwitcher.pushFluxFigConfigs(
                      configsDir, null, FluxFig.Mode.PRODUCTION, robot);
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
              String msg =
                  "Pushed code/configs/*.csv to "
                      + robotId
                      + " (sha="
                      + deployedSha
                      + ") and restarted robot.";
              notifications.notify("INFO", "FluxTray Configs Pushed", msg);
              return new PollOutcome(ActionType.PUSHED_CONFIGS, msg, preLogs);
            });
    return result.action() == ActionType.NONE && result.summary().startsWith("Already ")
        ? null
        : result;
  }

  private PollOutcome processEmptyCodeRollback(long nowMs) {
    pendingPackageHash = null;
    stablePackagePolls = 0;
    pendingConfigsHash = null;
    stableConfigsPolls = 0;

    String connectedId = applyStep.connectedRobotId();
    boolean connectedRobotNeverHadDrop =
        connectedId != null
            && !Boolean.TRUE.equals(store.hadActivePackageByRobot.get(connectedId))
            && !Boolean.TRUE.equals(store.hadActiveConfigsByRobot.get(connectedId));
    if (connectedRobotNeverHadDrop) {
      return null;
    }

    if (emptyCodeSinceMs < 0L) {
      emptyCodeSinceMs = nowMs;
    }
    emptyCodePolls++;
    long elapsedEmptyMs = nowMs - emptyCodeSinceMs;
    if (emptyCodePolls < REQUIRED_STABLE_POLLS || elapsedEmptyMs < emptyCodeRollbackDelayMs) {
      return null;
    }

    return applyStep.runGuarded(
        nowMs,
        "Restore STABLE",
        "FluxTray Restore STABLE Failed",
        robotId -> "restore:" + robotId,
        robotId -> {
          boolean hadPkg = Boolean.TRUE.equals(store.hadActivePackageByRobot.get(robotId));
          boolean hadCfg = Boolean.TRUE.equals(store.hadActiveConfigsByRobot.get(robotId));
          if (!hadPkg && !hadCfg) {
            return new PollOutcome(ActionType.NONE, "No active drop for " + robotId, null);
          }
          if (restoreUnavailableNotifiedRobots.contains(robotId)) {
            return new PollOutcome(
                ActionType.RESTORE_UNAVAILABLE,
                "Restore STABLE unavailable on " + robotId + " (already notified)",
                null);
          }
          return null;
        },
        (robotId, preLogs) -> {
          boolean hadPkg = Boolean.TRUE.equals(store.hadActivePackageByRobot.get(robotId));
          if (hadPkg) {
            if (robot.remoteFileExists("jars/prev_stable.jar")) {
              deployer.restoreStable(robot);
              store.hadActivePackageByRobot.remove(robotId);
              store.hadActiveConfigsByRobot.remove(robotId);
              store.appliedPackageHashByRobot.remove(robotId);
              store.appliedConfigsHashByRobot.remove(robotId);
              emptyCodePolls = 0;
              emptyCodeSinceMs = -1L;
              store.persist();
              String msg =
                  "code/ emptied — restored prev_stable.jar on "
                      + robotId
                      + " and restarted robot.";
              notifications.notify("INFO", "FluxTray Restored STABLE", msg);
              return new PollOutcome(ActionType.RESTORED_STABLE, msg, preLogs);
            }
            return handleRestoreUnavailable(robotId, "jars/prev_stable.jar", preLogs);
          }

          boolean hasStableConfigBase =
              robot.remoteFileExists("jars/prev_stable_deploy/configs/parameters.csv")
                  || robot.remoteFileExists(ConfigSwitcher.PRE_PRESET_BASE_DIR + "/parameters.csv");
          if (hasStableConfigBase) {
            configSwitcher.switchToStableConfig(robot);
            store.hadActiveConfigsByRobot.remove(robotId);
            store.appliedConfigsHashByRobot.remove(robotId);
            emptyCodePolls = 0;
            emptyCodeSinceMs = -1L;
            store.persist();
            String msg =
                "code/configs/ emptied — restored STABLE configs on "
                    + robotId
                    + " and restarted robot.";
            notifications.notify("INFO", "FluxTray Restored STABLE", msg);
            return new PollOutcome(ActionType.RESTORED_STABLE, msg, preLogs);
          }
          return handleRestoreUnavailable(robotId, "locked STABLE config base", preLogs);
        });
  }

  private PollOutcome handleRestoreUnavailable(
      String robotId, String missingArtifact, CompletedRunBundle preLogs) throws IOException {
    String runningLabel = resolveRunningPackageLabel();
    String msg =
        "code/ is empty for "
            + robotId
            + " (still running '"
            + runningLabel
            + "'), but "
            + missingArtifact
            + " is absent on robot — keeping active state unchanged.";
    if (restoreUnavailableNotifiedRobots.add(robotId)) {
      notifications.notify("ERROR", "FluxTray Restore STABLE Unavailable", msg);
    }
    return new PollOutcome(ActionType.RESTORE_UNAVAILABLE, msg, preLogs);
  }

  private String resolveRunningPackageLabel() throws IOException {
    PackageDeployer.DeployStamp stamp =
        PackageDeployer.DeployStamp.fromJson(
            robot.readRemoteText("deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
    if (stamp != null && !stamp.packageName().isBlank()) {
      return stamp.packageName();
    }
    return robot.resolveActiveJarRemotePath();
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
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(Files::isRegularFile)
          .anyMatch(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"));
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
