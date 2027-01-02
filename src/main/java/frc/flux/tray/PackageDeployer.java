package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Atomic Package Deployer, 5-Slot Full-State Rollback Ring ({@code prev_1..5.jar} + {@code
 * prev_1..5_deploy/} + {@code prev_stable}), and Live JVM Restart Manager over {@link
 * RobotFileOps}.
 */
public final class PackageDeployer {

  public static final int ROLLBACK_RING_SLOTS = 5;
  public static final String DEFAULT_JAR_NAME = RobotFileOps.DEFAULT_JAR_NAME;
  private static final String ROLLBACK_STAGE_JAR = "jars/rollback_stage.jar";
  private static final String ROLLBACK_STAGE_DEPLOY = "jars/rollback_stage_deploy";
  private static final String REMOTE_DEPLOY_STAMP_PATH =
      "deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME;

  /** Metadata for one populated rollback slot ({@code jars/prev_<slot>.jar}). */
  public record RollbackSlotInfo(int slot, DeployStamp stamp) {
    public String label() {
      if (stamp == null || stamp.packageName().isBlank()) {
        return "Slot " + slot + ": (unstamped)";
      }
      StringBuilder sb = new StringBuilder();
      sb.append("Slot ").append(slot).append(": ").append(stamp.packageName());
      if (!stamp.channel().isBlank()) {
        sb.append(" [").append(stamp.channel()).append(']');
      }
      if (!stamp.gitSha().isBlank()) {
        sb.append(" git=").append(stamp.gitSha());
      }
      if (!stamp.configSha().isBlank()) {
        sb.append(" cfg=").append(stamp.configSha());
      }
      return sb.toString();
    }
  }

  /** Raised when backing up the robot's current code or config fails before a routine change. */
  public static final class BackupFailedException extends IOException {
    public BackupFailedException(String message) {
      super(message);
    }

    public BackupFailedException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Permanent package-validation verdict (distinct from transient local/Drive I/O failures). */
  public static class PackageValidationException extends IllegalStateException {
    public PackageValidationException(String message) {
      super(message);
    }

    public PackageValidationException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Permanent validation verdict indicating a package targets a different controller platform. */
  public static final class PlatformMismatchException extends PackageValidationException {
    private final String expectedPlatform;
    private final String actualPlatform;

    public PlatformMismatchException(
        String message, String expectedPlatform, String actualPlatform) {
      super(message);
      this.expectedPlatform = expectedPlatform;
      this.actualPlatform = actualPlatform;
    }

    public String expectedPlatform() {
      return expectedPlatform;
    }

    public String actualPlatform() {
      return actualPlatform;
    }
  }

  public record DeployStamp(
      String packageName,
      String channel,
      String gitSha,
      String configSha,
      String deployedByLaptop,
      long timestampEpochMs) {

    public String toJson() {
      return "{\n"
          + "  \"packageName\": "
          + FluxJson.quote(packageName != null ? packageName : "")
          + ",\n"
          + "  \"channel\": "
          + FluxJson.quote(channel != null ? channel : "")
          + ",\n"
          + "  \"gitSha\": "
          + FluxJson.quote(gitSha != null ? gitSha : "")
          + ",\n"
          + "  \"configSha\": "
          + FluxJson.quote(configSha != null ? configSha : "")
          + ",\n"
          + "  \"deployedByLaptop\": "
          + FluxJson.quote(deployedByLaptop != null ? deployedByLaptop : "")
          + ",\n"
          + "  \"timestampEpochMs\": "
          + timestampEpochMs
          + "\n}\n";
    }

    public static DeployStamp fromJson(String json) {
      if (json == null || json.isBlank()) {
        return null;
      }
      Map<String, String> m;
      try {
        m = FluxJson.parseFlatObject(json);
      } catch (IllegalArgumentException malformed) {
        return null;
      }
      if (m.isEmpty()) {
        return null;
      }
      long ts = 0L;
      try {
        ts = FluxJson.optionalLong(m, "timestampEpochMs", 0L);
      } catch (IllegalArgumentException ignored) {
      }
      return new DeployStamp(
          FluxJson.optionalString(m, "packageName", ""),
          FluxJson.optionalString(m, "channel", ""),
          FluxJson.optionalString(m, "gitSha", ""),
          FluxJson.optionalString(m, FluxContracts.CONFIG_SHA_KEY, ""),
          FluxJson.optionalString(m, "deployedByLaptop", ""),
          ts);
    }
  }

  /** Classification of what robot code is currently installed on the connected controller. */
  public enum CodeGeneration {
    FLUX_2027_PACKAGE,
    FLUX_2027_UNSTAMPED,
    LEGACY_OR_NON_FLUX,
    UNREACHABLE
  }

  /** Read-only snapshot of the robot controller's installed code, active JAR, and heartbeat. */
  public record RobotCodeStatus(
      CodeGeneration generation,
      String platform,
      String activeJar,
      RobotFileOps.HeartbeatStatus heartbeat,
      DeployStamp deployStamp,
      boolean hasPrevStable,
      RobotFileOps.RobotDiagnostics diagnostics) {

    public boolean isLegacyOrNonFlux() {
      return generation == CodeGeneration.LEGACY_OR_NON_FLUX;
    }

    public String summary() {
      String freePart =
          (diagnostics != null && diagnostics.internalFreeMb() >= 0L)
              ? " free=" + diagnostics.internalFreeMb() + "MB"
              : "";
      return switch (generation) {
        case UNREACHABLE -> "UNREACHABLE (" + platform + ")";
        case FLUX_2027_PACKAGE ->
            "FLUX 2027 package '"
                + deployStamp.packageName()
                + "' ["
                + deployStamp.channel()
                + "] git="
                + deployStamp.gitSha()
                + " jar="
                + activeJar
                + (heartbeat != null && heartbeat.present()
                    ? " heartbeat=" + heartbeat.state()
                    : " heartbeat=ABSENT")
                + freePart;
        case FLUX_2027_UNSTAMPED ->
            "FLUX 2027 (unstamped/Gradle deploy, no "
                + FluxContracts.DEPLOY_STAMP_FILENAME
                + ") jar="
                + activeJar
                + " heartbeat="
                + heartbeat.state()
                + freePart;
        case LEGACY_OR_NON_FLUX ->
            "LEGACY / NON-FLUX (e.g. New_Robot 2026: no "
                + FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH
                + ", no "
                + FluxContracts.DEPLOY_STAMP_FILENAME
                + ") jar="
                + activeJar
                + freePart;
      };
    }
  }

  /** Read-only controller inspection distinguishing 2027 FLUX code from legacy robot code. */
  public static RobotCodeStatus inspectRobotCode(RobotFileOps robot) throws IOException {
    String platform = robot.controllerPlatform();
    if (!robot.isReachable()) {
      return new RobotCodeStatus(
          CodeGeneration.UNREACHABLE,
          platform,
          "",
          RobotFileOps.HeartbeatStatus.absent(),
          null,
          false,
          RobotFileOps.RobotDiagnostics.empty());
    }
    String activeJar = robot.resolveActiveJarRemotePath();
    RobotFileOps.HeartbeatStatus hb = robot.readRobotStateHeartbeat();
    DeployStamp stamp = DeployStamp.fromJson(robot.readRemoteText(REMOTE_DEPLOY_STAMP_PATH));
    boolean hasPrevStable = robot.remoteFileExists("jars/prev_stable.jar");
    RobotFileOps.RobotDiagnostics diag = robot.readDiagnostics();
    CodeGeneration gen;
    if (stamp != null) {
      gen = CodeGeneration.FLUX_2027_PACKAGE;
    } else if (hb != null && hb.present()) {
      gen = CodeGeneration.FLUX_2027_UNSTAMPED;
    } else {
      gen = CodeGeneration.LEGACY_OR_NON_FLUX;
    }
    return new RobotCodeStatus(gen, platform, activeJar, hb, stamp, hasPrevStable, diag);
  }

  private static final class InProgressDeploy {
    final String packageSha256;
    final boolean hadPreviousJar;
    boolean ringRotated;
    boolean jarUploaded;
    boolean deploySwapped;
    boolean restarted;
    boolean stableSnapshotSaved;
    boolean preRestartCaptured;
    RobotHeartbeatGuard.HeartbeatSample preRestartSample;
    long preRestartClockMs;
    long preRestartRemoteEpochSec = -1L;
    String expectedDeploySha;
    String configWarning = "";
    List<String> differingCsvs = List.of();
    DeployStamp stamp;

    InProgressDeploy(String packageSha256, boolean hadPreviousJar) {
      this.packageSha256 = packageSha256;
      this.hadPreviousJar = hadPreviousJar;
    }
  }

  // Matches PostRestartVerifier; roboRIO 2.0 lvrt/JVM restart measured ~36 s on CHASSIS_3.
  private static final long DEFAULT_STABLE_PROMOTE_TIMEOUT_MS = 60_000L;

  private final RobotSafetyLockout lockout;
  private final String laptopId;
  private final LongSupplier clockMs;
  private final Map<String, InProgressDeploy> inProgressByTarget = new LinkedHashMap<>();
  private volatile String lastDeployConfigWarning = "";
  private volatile String lastDeployRestartWarning = "";
  private volatile List<String> lastDeployDifferingCsvs = List.of();
  private volatile boolean lastDeploySwapped = false;
  private volatile boolean lastDeployModifiedController = false;
  private volatile boolean lastStablePromoted = false;
  private volatile boolean lastDeployCleanStable = false;
  private volatile RobotHeartbeatGuard.HeartbeatSample lastPreRestartSample = null;
  private volatile long lastPreRestartClockMs = 0L;
  private volatile long stablePromoteTimeoutMs = DEFAULT_STABLE_PROMOTE_TIMEOUT_MS;
  private volatile long stablePromotePollMs = PostRestartVerifier.DEFAULT_POLL_INTERVAL_MS;
  private volatile Consumer<String> phaseListener = null;

  public PackageDeployer(RobotSafetyLockout lockout, String laptopId, LongSupplier clockMs) {
    this.lockout = Objects.requireNonNull(lockout, "lockout must not be null");
    this.laptopId = laptopId != null ? laptopId : "ds-laptop";
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
  }

  String laptopId() {
    return laptopId;
  }

  void setPhaseListener(Consumer<String> listener) {
    this.phaseListener = listener;
  }

  private void emitPhase(String phase) {
    Consumer<String> listener = this.phaseListener;
    if (listener != null) {
      listener.accept(phase);
    }
  }

  /**
   * Checks whether the connected controller's {@code deploy-stamp.json} belongs to a different
   * laptop without performing any remote write. Returns an {@code OVERWRITE GUARD} message on
   * conflict, or empty when clear (or when {@code forceOverwrite} is set).
   */
  static Optional<String> checkDeployOwnership(
      RobotFileOps robot, String laptopId, boolean forceOverwrite) throws IOException {
    if (forceOverwrite || laptopId == null || laptopId.isBlank()) {
      return Optional.empty();
    }
    DeployStamp existing = DeployStamp.fromJson(robot.readRemoteText(REMOTE_DEPLOY_STAMP_PATH));
    return checkDeployOwnership(existing, laptopId, forceOverwrite);
  }

  static Optional<String> checkDeployOwnership(
      DeployStamp existing, String laptopId, boolean forceOverwrite) {
    if (forceOverwrite || laptopId == null || laptopId.isBlank()) {
      return Optional.empty();
    }
    if (existing != null
        && !existing.deployedByLaptop().isEmpty()
        && !existing.deployedByLaptop().equalsIgnoreCase(laptopId)) {
      return Optional.of(
          "OVERWRITE GUARD: Robot currently holds package '"
              + existing.packageName()
              + "' (git="
              + existing.gitSha()
              + ") deployed by '"
              + existing.deployedByLaptop()
              + "'. Pass forceOverwrite=true to override.");
    }
    return Optional.empty();
  }

  public static String parseJarPathFromRobotCommand(String robotCommandContent) {
    return RobotFileOps.parseJarPathFromRobotCommand(robotCommandContent);
  }

  public static Path createFluxPkgZip(
      Path outputZip, PackageManifest manifest, Path jarFile, Path configDir) throws IOException {
    return PackageArchiveValidator.createFluxPkgZip(outputZip, manifest, jarFile, configDir);
  }

  public static PackageManifest validatePackageArchiveLocally(
      Path fluxPkgZip, String expectedControllerPlatform) throws IOException {
    return PackageArchiveValidator.validatePackageArchiveLocally(
        fluxPkgZip, expectedControllerPlatform);
  }

  static Optional<String> peekManifestTargetPlatform(Path fluxPkgZip) {
    return PackageArchiveValidator.peekManifestTargetPlatform(fluxPkgZip);
  }

  static PackageManifest parseStrictManifest(String rawJson, String sourceName) {
    return PackageArchiveValidator.parseStrictManifest(rawJson, sourceName);
  }

  static void deleteRecursively(Path dir) throws IOException {
    PackageArchiveValidator.deleteRecursively(dir);
  }

  public String getLastDeployConfigWarning() {
    return lastDeployConfigWarning;
  }

  public String getLastDeployRestartWarning() {
    return lastDeployRestartWarning;
  }

  RobotHeartbeatGuard.HeartbeatSample getLastPreRestartSample() {
    return lastPreRestartSample;
  }

  long getLastPreRestartClockMs() {
    return lastPreRestartClockMs;
  }

  public List<String> getLastDeployDifferingCsvs() {
    return lastDeployDifferingCsvs;
  }

  public boolean didLastDeploySwapConfigs() {
    return lastDeploySwapped;
  }

  public boolean didLastDeployModifyController() {
    return lastDeployModifiedController;
  }

  /** Read-only summary of whether both recovery code and recovery settings are readable. */
  public record RecoveryCopyStatus(String state, String summary) {
    public boolean isReadable() {
      return "READABLE".equals(state);
    }
  }

  /**
   * Checks both recovery code ({@code jars/prev_stable.jar}) and recovery settings ({@code
   * jars/prev_stable_deploy/}, {@code deploy-stamp.json}, {@code configs/parameters.csv}) without
   * writing to the controller.
   */
  public static RecoveryCopyStatus inspectRecoveryCopy(RobotFileOps robot) {
    try {
      String jarSha = robot.remoteFileSha256("jars/prev_stable.jar");
      boolean jarReadable =
          jarSha != null
              && !jarSha.isBlank()
              && !RemoteStatusProbe.EMPTY_FILE_SHA256.equalsIgnoreCase(jarSha);
      String deploySha = robot.remoteDirectorySha256("jars/prev_stable_deploy");
      boolean deployReadable = deploySha != null && !deploySha.isBlank();
      String rawStamp =
          robot.readRemoteText("jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME);
      DeployStamp stamp = DeployStamp.fromJson(rawStamp);
      boolean stampValid =
          stamp != null
              && !stamp.packageName().isBlank()
              && !stamp.gitSha().isBlank()
              && "STABLE".equalsIgnoreCase(stamp.channel());
      String rawParams = robot.readRemoteText("jars/prev_stable_deploy/configs/parameters.csv");
      boolean paramsReadable = rawParams != null && !rawParams.isBlank();
      if (!jarReadable && !deployReadable) {
        return new RecoveryCopyStatus(
            "MISSING", "jars/prev_stable.jar and jars/prev_stable_deploy are absent or unreadable");
      }
      List<String> problems = new ArrayList<>();
      if (!jarReadable) {
        problems.add("jars/prev_stable.jar missing/unreadable");
      }
      if (!deployReadable) {
        problems.add("jars/prev_stable_deploy missing/unreadable");
      }
      if (!stampValid) {
        problems.add("prev_stable_deploy/deploy-stamp.json missing/invalid");
      }
      if (!paramsReadable) {
        problems.add("prev_stable_deploy/configs/parameters.csv missing/unreadable");
      }
      if (!problems.isEmpty()) {
        return new RecoveryCopyStatus("INCOMPLETE", String.join("; ", problems));
      }
      return new RecoveryCopyStatus(
          "READABLE",
          stamp.packageName()
              + " git="
              + stamp.gitSha()
              + (stamp.configSha().isBlank() ? "" : " cfg=" + stamp.configSha()));
    } catch (IOException | RuntimeException ex) {
      String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      return new RecoveryCopyStatus("UNKNOWN", msg);
    }
  }

  /**
   * Returns the live {@link DeployStamp} if the controller already runs the exact clean {@code
   * STABLE} package, matching deploy config, fresh {@code DISABLED} heartbeat, matching {@code
   * run-meta.json}, and readable matching {@code jars/prev_stable.*} recovery copy. Strictly
   * read-only on the controller.
   */
  static Optional<DeployStamp> checkAlreadyVerifiedStable(
      Path fluxPkgZip, RobotFileOps robot, String expectedRobotId) throws IOException {
    return checkAlreadyVerifiedStable(fluxPkgZip, robot, expectedRobotId, null, null);
  }

  static Optional<DeployStamp> checkAlreadyVerifiedStable(
      Path fluxPkgZip,
      RobotFileOps robot,
      String expectedRobotId,
      RemoteStatusProbe.MetadataSnapshot preMeta,
      RemoteStatusProbe.HashSnapshot preHashes)
      throws IOException {
    if (fluxPkgZip == null || !Files.isRegularFile(fluxPkgZip)) {
      return Optional.empty();
    }
    Path tempExtract = null;
    try {
      tempExtract = Files.createTempDirectory("fluxpkg-verify-");
      PackageArchiveValidator.extractZip(fluxPkgZip, tempExtract);
      PackageManifest manifest =
          PackageArchiveValidator.validateExtractedPackage(
              tempExtract, fluxPkgZip.getFileName().toString(), robot.controllerPlatform());
      if (!"STABLE".equalsIgnoreCase(manifest.channel()) || manifest.gitDirty()) {
        return Optional.empty();
      }
      if (preMeta == null) {
        preMeta = RemoteStatusProbe.captureMetadata(robot).orElse(null);
      }
      String remoteArch =
          preMeta != null ? preMeta.architecture() : robot.readControllerArchitecture();
      try {
        PackageArchiveValidator.validateRemoteArchitecture(manifest.targetPlatform(), remoteArch);
      } catch (PackageValidationException archMismatch) {
        return Optional.empty();
      }
      RobotHeartbeatGuard.HeartbeatSample sample;
      if (preMeta != null) {
        if (!preMeta.heartbeatError().isEmpty()) {
          return Optional.empty();
        }
        sample = preMeta.heartbeatSample();
      } else {
        sample = robot.readRobotStateHeartbeatSample();
      }
      long nowMs = robot.clockMs().getAsLong();
      if (new PostRestartVerifier.FreshnessTracker(null, 0L)
              .checkFreshDisabled(sample, nowMs, false)
          != null) {
        return Optional.empty();
      }
      RobotFileOps.HeartbeatStatus hb = sample != null ? sample.status() : null;
      if (expectedRobotId != null
          && FluxContracts.isKnownRobotId(expectedRobotId)
          && (hb == null || !expectedRobotId.equalsIgnoreCase(hb.robotId()))) {
        return Optional.empty();
      }
      String activeJarTarget =
          (preMeta != null && preMeta.activeJarPath() != null && !preMeta.activeJarPath().isBlank())
              ? preMeta.activeJarPath()
              : robot.resolveActiveJarRemotePath();
      String rawLiveStamp =
          preMeta != null
              ? preMeta.deployStampRaw()
              : robot.readRemoteText(REMOTE_DEPLOY_STAMP_PATH);
      DeployStamp liveStamp =
          preMeta != null ? preMeta.deployStamp() : DeployStamp.fromJson(rawLiveStamp);
      if (liveStamp == null
          || rawLiveStamp == null
          || !"STABLE".equalsIgnoreCase(liveStamp.channel())
          || !manifest.packageName().equals(liveStamp.packageName())
          || !manifest.gitSha().equalsIgnoreCase(liveStamp.gitSha())
          || !manifest.configSha().equalsIgnoreCase(liveStamp.configSha())) {
        return Optional.empty();
      }
      Path deployDir = tempExtract.resolve("deploy");
      Files.createDirectories(deployDir);
      Path pkgConfigsDir = deployDir.resolve("configs");
      boolean hasParams = Files.isRegularFile(pkgConfigsDir.resolve("parameters.csv"));
      String stableCfgSha = hasParams ? new FluxFig(pkgConfigsDir).getConfigSha256() : null;
      if (preMeta != null
          && (preMeta.identityUnreadable()
              || preMeta.deployStampUnreadable()
              || preMeta.activeProfileUnreadable())) {
        return Optional.empty();
      }
      String rawDirective =
          preMeta != null
              ? preMeta.activeProfileRaw()
              : robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
      Boolean dirMatch =
          isEquivalentStableDirective(
              rawDirective, expectedRobotId, stableCfgSha, manifest.configSha());
      if (dirMatch == null) {
        return Optional.empty();
      }
      boolean equivalentStableDirective = dirMatch;
      Files.writeString(
          deployDir.resolve(FluxContracts.DEPLOY_STAMP_FILENAME),
          rawLiveStamp,
          StandardCharsets.UTF_8);
      String baseDeploySha = RobotFileOps.localDirectorySha256(deployDir);
      String liveExpectedDeploySha = baseDeploySha;
      if (equivalentStableDirective) {
        Path directiveFile = pkgConfigsDir.resolve(FluxFig.ACTIVE_PROFILE_FILE);
        Files.createDirectories(pkgConfigsDir);
        Files.writeString(directiveFile, rawDirective, StandardCharsets.UTF_8);
        liveExpectedDeploySha = RobotFileOps.localDirectorySha256(deployDir);
      }
      String incomingJarSha = DriveWatcher.sha256File(tempExtract.resolve(DEFAULT_JAR_NAME));
      RemoteStatusProbe.HashSnapshot hashes = preHashes;
      if (hashes == null) {
        hashes = RemoteStatusProbe.captureHashes(robot, activeJarTarget).orElse(null);
      }
      String liveJarSha =
          hashes != null ? hashes.activeJarSha() : robot.remoteFileSha256(activeJarTarget);
      if (liveJarSha == null || !liveJarSha.equalsIgnoreCase(incomingJarSha)) {
        return Optional.empty();
      }
      String liveDeploySha =
          hashes != null ? hashes.liveDeploySha() : robot.remoteDirectorySha256("deploy");
      if (liveDeploySha == null || !liveExpectedDeploySha.equalsIgnoreCase(liveDeploySha)) {
        return Optional.empty();
      }
      PostRestartVerifier.Expectation exp =
          PostRestartVerifier.Expectation.forPackage(liveStamp, expectedRobotId);
      String metaErr =
          preMeta != null
              ? PostRestartVerifier.verifyBootRunMetaFromFile(preMeta.newestRunMeta(), exp, -1L)
              : PostRestartVerifier.verifyBootRunMeta(robot, exp, -1L);
      if (metaErr != null) {
        return Optional.empty();
      }
      String recErr;
      if (preMeta != null && hashes != null) {
        recErr =
            verifyRecoveryCopyFromSnapshots(
                preMeta,
                hashes,
                incomingJarSha,
                baseDeploySha,
                manifest.packageName(),
                manifest.gitSha(),
                manifest.configSha(),
                stableCfgSha,
                hasParams);
      } else {
        recErr =
            verifyRecoveryCopy(
                robot,
                incomingJarSha,
                baseDeploySha,
                manifest.packageName(),
                manifest.gitSha(),
                manifest.configSha(),
                stableCfgSha,
                hasParams);
      }
      if (recErr != null) {
        return Optional.empty();
      }
      return Optional.of(liveStamp);
    } finally {
      PackageArchiveValidator.deleteRecursively(tempExtract);
    }
  }

  /** Canonical identity token describing the controller's saved STABLE recovery copy metadata. */
  static String buildRecoveryIdentity(
      DeployStamp prevStamp, String lastStableConfigSha, boolean prevParamsReadable) {
    if (prevStamp == null) {
      return "";
    }
    return (prevStamp.packageName() != null ? prevStamp.packageName().trim() : "")
        + "|"
        + (prevStamp.gitSha() != null ? prevStamp.gitSha().trim() : "")
        + "|"
        + (prevStamp.configSha() != null ? prevStamp.configSha().trim() : "")
        + "|"
        + (lastStableConfigSha != null ? lastStableConfigSha.trim() : "")
        + "|"
        + (prevParamsReadable ? "params=ok" : "params=missing");
  }

  /** Outcome of a baseline-backed quick metadata match (never byte-level verification). */
  record QuickMatchResult(DeployStamp stamp, String reason) {
    boolean matched() {
      return stamp != null;
    }

    static QuickMatchResult match(DeployStamp stamp) {
      return new QuickMatchResult(stamp, "");
    }

    static QuickMatchResult fail(String reason) {
      return new QuickMatchResult(null, reason != null ? reason : "metadata mismatch");
    }
  }

  /**
   * L1 quick metadata match anchored to a prior {@link RobotSetupStateStore.VerifiedBaseline}.
   * Compares fresh Disabled state, hardware serial, platform, approved package digest, live and
   * recovery metadata, and effective settings without hashing remote JAR bytes.
   */
  static QuickMatchResult checkAlreadyVerifiedStableQuickWithBaseline(
      Path fluxPkgZip,
      RobotFileOps robot,
      String expectedRobotId,
      RemoteStatusProbe.MetadataSnapshot meta,
      RobotSetupStateStore.VerifiedBaseline baseline,
      String expectedPackageDigest)
      throws IOException {
    if (baseline == null || !baseline.isComplete()) {
      return QuickMatchResult.fail("missing verified baseline for this laptop and robot");
    }
    if (fluxPkgZip == null || !Files.isRegularFile(fluxPkgZip) || meta == null) {
      return QuickMatchResult.fail("missing approved package or robot metadata");
    }
    String digest =
        (expectedPackageDigest != null && !expectedPackageDigest.isBlank())
            ? expectedPackageDigest.trim().toLowerCase(Locale.ROOT)
            : DriveWatcher.sha256File(fluxPkgZip).toLowerCase(Locale.ROOT);
    if (!baseline.approvedPackageDigest().equalsIgnoreCase(digest)) {
      return QuickMatchResult.fail(
          "pinned package digest changed since last full verification (need full check)");
    }
    String normSerial = RobotSetupStateStore.normalizeHardwareSerial(meta.hardwareSerial());
    if (normSerial.isEmpty() || !baseline.hardwareSerial().equals(normSerial)) {
      return QuickMatchResult.fail(
          "hardware serial differs from last verified baseline ("
              + baseline.hardwareSerial()
              + " vs "
              + (normSerial.isEmpty() ? "unknown" : normSerial)
              + ")");
    }
    if (!baseline.platform().equalsIgnoreCase(robot.controllerPlatform())) {
      return QuickMatchResult.fail(
          "controller platform differs from last verified baseline ("
              + baseline.platform()
              + " vs "
              + robot.controllerPlatform()
              + ")");
    }
    if (expectedRobotId != null
        && !expectedRobotId.isBlank()
        && !baseline.robotId().equalsIgnoreCase(expectedRobotId.trim())) {
      return QuickMatchResult.fail("robot ID differs from last verified baseline");
    }
    Optional<DeployStamp> stampOpt =
        checkAlreadyVerifiedStableQuick(fluxPkgZip, robot, expectedRobotId, meta);
    if (stampOpt.isEmpty()) {
      return QuickMatchResult.fail("live or recovery metadata differs from approved bundle");
    }
    DeployStamp liveStamp = stampOpt.get();
    if (!baseline.approvedPackageName().equals(liveStamp.packageName())
        || !baseline.buildGitSha().equalsIgnoreCase(liveStamp.gitSha())) {
      return QuickMatchResult.fail("running build differs from last verified baseline");
    }
    if (!baseline.effectiveConfigSha().isBlank()
        && !baseline.effectiveConfigSha().equalsIgnoreCase(liveStamp.configSha())) {
      return QuickMatchResult.fail("effective config SHA differs from last verified baseline");
    }
    String observedEffective =
        RobotSetupStateStore.formatEffectiveConfigSummary(
            meta.activeProfileRaw(), meta.newestRunMeta());
    if (!baseline.effectiveSettingsSummary().isBlank()
        && !baseline.effectiveSettingsSummary().equals(observedEffective)) {
      return QuickMatchResult.fail(
          "effective settings changed since last verified baseline ("
              + observedEffective
              + " vs "
              + baseline.effectiveSettingsSummary()
              + ")");
    }
    String observedRecovery =
        buildRecoveryIdentity(
            meta.prevStableStamp(), meta.lastStableConfigSha(), meta.prevStableParamsReadable());
    if (!baseline.recoveryIdentity().equals(observedRecovery)) {
      return QuickMatchResult.fail("recovery copy metadata differs from last verified baseline");
    }
    return QuickMatchResult.match(liveStamp);
  }

  /**
   * L1 quick stamp-only match against a pre-fetched {@link RemoteStatusProbe.MetadataSnapshot}
   * (zero remote JAR or {@code deploy/} SHA-256 calls). Callers must emit {@code QUICK_STAMP_MATCH}
   * and never {@code APPROVED_BUNDLE_MATCH}.
   */
  static Optional<DeployStamp> checkAlreadyVerifiedStableQuick(
      Path fluxPkgZip,
      RobotFileOps robot,
      String expectedRobotId,
      RemoteStatusProbe.MetadataSnapshot meta)
      throws IOException {
    if (fluxPkgZip == null || !Files.isRegularFile(fluxPkgZip) || meta == null) {
      return Optional.empty();
    }
    Path tempExtract = null;
    try {
      tempExtract = Files.createTempDirectory("fluxpkg-quick-");
      PackageArchiveValidator.extractZip(fluxPkgZip, tempExtract);
      PackageManifest manifest =
          PackageArchiveValidator.validateExtractedPackage(
              tempExtract, fluxPkgZip.getFileName().toString(), robot.controllerPlatform());
      if (!"STABLE".equalsIgnoreCase(manifest.channel()) || manifest.gitDirty()) {
        return Optional.empty();
      }
      try {
        PackageArchiveValidator.validateRemoteArchitecture(
            manifest.targetPlatform(), meta.architecture());
      } catch (PackageValidationException archMismatch) {
        return Optional.empty();
      }
      if (meta.identityUnreadable()
          || meta.deployStampUnreadable()
          || meta.activeProfileUnreadable()
          || !meta.heartbeatError().isEmpty()) {
        return Optional.empty();
      }
      RobotHeartbeatGuard.HeartbeatSample sample = meta.heartbeatSample();
      if (new PostRestartVerifier.FreshnessTracker(null, 0L)
              .checkFreshDisabled(sample, robot.clockMs().getAsLong(), false)
          != null) {
        return Optional.empty();
      }
      RobotFileOps.HeartbeatStatus hb = sample != null ? sample.status() : null;
      if (expectedRobotId != null
          && FluxContracts.isKnownRobotId(expectedRobotId)
          && (hb == null || !expectedRobotId.equalsIgnoreCase(hb.robotId()))) {
        return Optional.empty();
      }
      DeployStamp liveStamp = meta.deployStamp();
      if (liveStamp == null
          || !"STABLE".equalsIgnoreCase(liveStamp.channel())
          || !manifest.packageName().equals(liveStamp.packageName())
          || !manifest.gitSha().equalsIgnoreCase(liveStamp.gitSha())
          || !manifest.configSha().equalsIgnoreCase(liveStamp.configSha())) {
        return Optional.empty();
      }
      Path pkgConfigsDir = tempExtract.resolve("deploy").resolve("configs");
      boolean hasParams = Files.isRegularFile(pkgConfigsDir.resolve("parameters.csv"));
      String stableCfgSha = hasParams ? new FluxFig(pkgConfigsDir).getConfigSha256() : null;
      if (isEquivalentStableDirective(
              meta.activeProfileRaw(), expectedRobotId, stableCfgSha, manifest.configSha())
          == null) {
        return Optional.empty();
      }
      if (PostRestartVerifier.verifyBootRunMetaFromFile(
              meta.newestRunMeta(),
              PostRestartVerifier.Expectation.forPackage(liveStamp, expectedRobotId),
              -1L)
          != null) {
        return Optional.empty();
      }
      DeployStamp prevStamp = meta.prevStableStamp();
      if (!meta.prevStableJarExists()
          || !meta.prevStableDirExists()
          || prevStamp == null
          || !"STABLE".equalsIgnoreCase(prevStamp.channel())
          || !manifest.packageName().equals(prevStamp.packageName())
          || !manifest.gitSha().equalsIgnoreCase(prevStamp.gitSha())
          || !manifest.configSha().equalsIgnoreCase(prevStamp.configSha())) {
        return Optional.empty();
      }
      if (hasParams && !meta.prevStableParamsReadable()) {
        return Optional.empty();
      }
      if (stableCfgSha != null
          && !stableCfgSha.isBlank()
          && !stableCfgSha.equalsIgnoreCase(meta.lastStableConfigSha())) {
        return Optional.empty();
      }
      return Optional.of(liveStamp);
    } finally {
      PackageArchiveValidator.deleteRecursively(tempExtract);
    }
  }

  /**
   * Returns {@code FALSE} when no directive exists, {@code TRUE} when it is an equivalent clean
   * {@code PRODUCTION}/{@code STABLE} directive, or {@code null} when incompatible/malformed.
   */
  private static Boolean isEquivalentStableDirective(
      String rawDirective, String expectedRobotId, String stableCfgSha, String manifestCfgSha) {
    if (rawDirective == null || rawDirective.isBlank()) {
      return Boolean.FALSE;
    }
    try {
      FluxFig.ActiveProfileDirective dir = FluxFig.parseActiveProfileDirective(rawDirective);
      String expectedDirSha =
          (stableCfgSha != null && !stableCfgSha.isBlank()) ? stableCfgSha : manifestCfgSha;
      boolean profileMatches =
          expectedRobotId == null
              || !FluxContracts.isKnownRobotId(expectedRobotId)
              || (dir.profile() != null && expectedRobotId.equalsIgnoreCase(dir.profile().trim()));
      boolean shaMatches =
          dir.expectedConfigSha256() != null
              && !dir.expectedConfigSha256().isBlank()
              && expectedDirSha != null
              && !expectedDirSha.isBlank()
              && dir.expectedConfigSha256().trim().equalsIgnoreCase(expectedDirSha.trim());
      if (dir.mode() != FluxFig.Mode.PRODUCTION
          || !"STABLE".equalsIgnoreCase(dir.channel())
          || (dir.preset() != null
              && !dir.preset().isBlank()
              && !"STABLE".equalsIgnoreCase(dir.preset()))
          || !profileMatches
          || !shaMatches) {
        return null;
      }
      return Boolean.TRUE;
    } catch (IllegalArgumentException badDir) {
      return null;
    }
  }

  /**
   * Returns {@code true} when the most recent {@link #deployPackage} promoted a clean {@code
   * STABLE} bundle into {@code jars/prev_stable.*} after observing a fresh {@code DISABLED}
   * heartbeat post-restart.
   */
  public boolean didLastDeployPromoteStable() {
    return lastStablePromoted;
  }

  public boolean didLastDeployRequireStablePromotion() {
    return lastDeployCleanStable;
  }

  /**
   * Promotes the currently active {@code deploy/} and JAR into {@code jars/prev_stable.*} when the
   * robot's {@code deploy-stamp.json} matches the expected clean {@code STABLE} deploy (used for
   * status-only reconciliation after an {@code Installed, not verified} restart completes).
   */
  public synchronized boolean promoteCurrentAsStableIfMatching(
      RobotFileOps robot,
      String expectedPackageName,
      String expectedGitSha,
      String expectedConfigSha)
      throws IOException {
    Objects.requireNonNull(robot, "robot must not be null");
    String label =
        expectedPackageName != null && !expectedPackageName.isBlank()
            ? expectedPackageName
            : "STABLE";
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("promoteStable:" + label);
    try (lease) {
      robot.assertRobotDisabledForTransfer("promoteStable");
      DeployStamp stamp = DeployStamp.fromJson(robot.readRemoteText(REMOTE_DEPLOY_STAMP_PATH));
      if (stamp == null || !"STABLE".equalsIgnoreCase(stamp.channel())) {
        return false;
      }
      if (expectedPackageName != null
          && !expectedPackageName.isBlank()
          && !expectedPackageName.equals(stamp.packageName())) {
        return false;
      }
      if (expectedGitSha != null
          && !expectedGitSha.isBlank()
          && !expectedGitSha.equalsIgnoreCase(stamp.gitSha())) {
        return false;
      }
      String activeJarTarget = robot.resolveActiveJarRemotePath();
      String activeJarSha = robot.remoteFileSha256(activeJarTarget);
      if (activeJarSha == null || activeJarSha.isBlank()) {
        return false;
      }
      String liveDeploySha = robot.remoteDirectorySha256("deploy");
      if (liveDeploySha == null || liveDeploySha.isBlank()) {
        return false;
      }
      String metaErr =
          PostRestartVerifier.verifyBootRunMeta(
              robot,
              new PostRestartVerifier.Expectation(
                  null,
                  stamp.packageName(),
                  stamp.gitSha(),
                  stamp.configSha(),
                  "STABLE",
                  null,
                  null,
                  false,
                  true),
              -1L);
      if (metaErr != null) {
        return false;
      }
      if (!robot.copyRemoteDirectory("deploy", "jars/prev_stable_deploy")) {
        throw new IOException("Failed to snapshot deploy/ into jars/prev_stable_deploy.");
      }
      String existingPrevStableSha = robot.remoteFileSha256("jars/prev_stable.jar");
      if (existingPrevStableSha == null || !existingPrevStableSha.equalsIgnoreCase(activeJarSha)) {
        if (!robot.copyRemoteFile(activeJarTarget, "jars/prev_stable.jar")) {
          throw new IOException(
              "Failed to snapshot " + activeJarTarget + " into jars/prev_stable.jar.");
        }
      }
      String cfgSha =
          (expectedConfigSha != null && !expectedConfigSha.isBlank())
              ? expectedConfigSha
              : stamp.configSha();
      if (cfgSha != null && !cfgSha.isBlank()) {
        robot.writeRemoteText(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE, cfgSha + "\n");
      }
      boolean hasParams = robot.remoteFileExists("deploy/configs/parameters.csv");
      String recErr =
          verifyRecoveryCopy(
              robot,
              activeJarSha,
              liveDeploySha,
              stamp.packageName(),
              stamp.gitSha(),
              stamp.configSha(),
              cfgSha,
              hasParams);
      if (recErr != null) {
        return false;
      }
      lastStablePromoted = true;
      return true;
    }
  }

  void setStablePromoteVerifyTiming(long timeoutMs, long pollMs) {
    this.stablePromoteTimeoutMs = Math.max(0L, timeoutMs);
    this.stablePromotePollMs = Math.max(5L, pollMs);
  }

  /**
   * Atomically deploys a {@code .fluxpkg.zip} bundle onto the active JAR executed by {@code
   * robotCommand}, stages and atomically swaps {@code deploy/}, rotates the 5-slot rollback ring
   * idempotently (even across tray restarts when {@code prev_1.jar} or the active JAR already
   * matches), rolls back the JAR if {@code deploy/} fails, avoids redundant {@code prev_stable.jar}
   * copies when remote SHA-256 matches, and restarts robot code.
   */
  public synchronized DeployStamp deployPackage(
      Path fluxPkgZip, RobotFileOps robot, boolean forceOverwriteOtherLaptop) throws IOException {
    return deployPackage(fluxPkgZip, robot, forceOverwriteOtherLaptop, null);
  }

  synchronized DeployStamp deployPackage(
      Path fluxPkgZip,
      RobotFileOps robot,
      boolean forceOverwriteOtherLaptop,
      String expectedRobotId)
      throws IOException {
    lastDeployConfigWarning = "";
    lastDeployRestartWarning = "";
    lastDeployDifferingCsvs = List.of();
    lastDeploySwapped = false;
    lastDeployModifiedController = false;
    lastStablePromoted = false;
    lastDeployCleanStable = false;
    lastPreRestartSample = null;
    lastPreRestartClockMs = 0L;
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("deployPackage:" + fluxPkgZip.getFileName());
    Path tempExtract = null;
    try (lease) {
      tempExtract = Files.createTempDirectory("fluxpkg-extract-");
      robot.assertRobotDisabledForTransfer("deployPackage:" + fluxPkgZip.getFileName());
      String pkgSha256 = DriveWatcher.sha256File(fluxPkgZip);
      PackageArchiveValidator.extractZip(fluxPkgZip, tempExtract);
      PackageManifest manifest =
          PackageArchiveValidator.validateExtractedPackage(
              tempExtract, fluxPkgZip.getFileName().toString(), robot.controllerPlatform());
      PackageArchiveValidator.validateRemoteArchitecture(
          manifest.targetPlatform(), robot.readControllerArchitecture());

      String activeJarTarget = robot.resolveActiveJarRemotePath();
      String resumeKey = buildDeployResumeKey(robot, activeJarTarget);
      InProgressDeploy progress = inProgressByTarget.get(resumeKey);
      boolean resumingSamePackage = progress != null && pkgSha256.equals(progress.packageSha256);

      if (!resumingSamePackage || (!progress.jarUploaded && !progress.deploySwapped)) {
        Optional<String> ownerErr =
            checkDeployOwnership(robot, laptopId, forceOverwriteOtherLaptop);
        if (ownerErr.isPresent()) {
          throw new IllegalStateException(ownerErr.get());
        }
      }

      if (!resumingSamePackage) {
        progress = new InProgressDeploy(pkgSha256, robot.remoteFileExists(activeJarTarget));
        inProgressByTarget.put(resumeKey, progress);
      }

      Path jarPath = tempExtract.resolve(DEFAULT_JAR_NAME);
      String incomingJarSha = DriveWatcher.sha256File(jarPath);
      String remoteActiveJarSha =
          progress.hadPreviousJar ? robot.remoteFileSha256(activeJarTarget) : null;

      if (!progress.ringRotated) {
        String prev1JarSha = robot.remoteFileSha256("jars/prev_1.jar");
        boolean jarBackedUpInPrev1 =
            remoteActiveJarSha != null && remoteActiveJarSha.equalsIgnoreCase(prev1JarSha);
        boolean activeAlreadyMatchesIncoming =
            remoteActiveJarSha != null && remoteActiveJarSha.equalsIgnoreCase(incomingJarSha);
        if (!activeAlreadyMatchesIncoming) {
          if (jarBackedUpInPrev1) {
            String liveDeploySha = robot.remoteDirectorySha256("deploy");
            String prev1DeploySha = robot.remoteDirectorySha256("jars/prev_1_deploy");
            if (!Objects.equals(liveDeploySha, prev1DeploySha)) {
              // Complete an interrupted cut between prev_1.jar and prev_1_deploy without shifting
              // slots 2..5 twice; rotate normally when prev_1 holds distinct uncopied config state.
              String prev2DeploySha = robot.remoteDirectorySha256("jars/prev_2_deploy");
              if (prev1DeploySha == null || prev1DeploySha.equals(prev2DeploySha)) {
                copyLiveDeployToPrev1(robot);
              } else {
                rotateRollbackRing(robot, activeJarTarget);
              }
            }
          } else {
            rotateRollbackRing(robot, activeJarTarget);
          }
        }
        progress.ringRotated = true;
      }

      if (!progress.jarUploaded) {
        if (remoteActiveJarSha == null || !remoteActiveJarSha.equalsIgnoreCase(incomingJarSha)) {
          emitPhase("upload");
          robot.uploadFileAtomic(jarPath, activeJarTarget);
          lastDeployModifiedController = true;
        }
        progress.jarUploaded = true;
      }

      DeployStamp newStamp =
          progress.stamp != null
              ? progress.stamp
              : new DeployStamp(
                  manifest.packageName(),
                  manifest.channel(),
                  manifest.gitSha(),
                  manifest.configSha(),
                  laptopId,
                  clockMs.getAsLong());
      progress.stamp = newStamp;

      if (!progress.deploySwapped) {
        Path deployDir = tempExtract.resolve("deploy");
        Files.createDirectories(deployDir);
        List<String> differingCsvs =
            detectPackageVsLiveConfigDiffs(deployDir.resolve("configs"), robot);
        if (!differingCsvs.isEmpty()) {
          String warning =
              "WARNING: Package '"
                  + manifest.packageName()
                  + "' deploy/configs differs from live robot deploy/configs ("
                  + String.join(", ", differingCsvs)
                  + "); overwriting live CSVs. Commit finalized robot CSVs and rebuild a clean"
                  + " STABLE package so prev_stable matches.";
          progress.configWarning = warning;
          progress.differingCsvs = List.copyOf(differingCsvs);
          lastDeployConfigWarning = warning;
          lastDeployDifferingCsvs = progress.differingCsvs;
          System.err.println(warning);
        } else {
          progress.configWarning = "";
          progress.differingCsvs = List.of();
        }
        Files.writeString(
            deployDir.resolve(FluxContracts.DEPLOY_STAMP_FILENAME),
            newStamp.toJson(),
            StandardCharsets.UTF_8);
        progress.expectedDeploySha = RobotFileOps.localDirectorySha256(deployDir);
        try {
          emitPhase("deploy_swap");
          robot.replaceRemoteDirectoryAtomic(deployDir, "deploy");
          progress.deploySwapped = true;
          lastDeploySwapped = true;
          lastDeployModifiedController = true;
        } catch (IOException | RuntimeException deployEx) {
          try {
            if (progress.hadPreviousJar && robot.remoteFileExists("jars/prev_1.jar")) {
              if (robot.copyRemoteFile("jars/prev_1.jar", activeJarTarget)) {
                progress.jarUploaded = false;
              }
            } else if (!progress.hadPreviousJar) {
              if (robot.deleteRemoteFile(activeJarTarget)) {
                progress.jarUploaded = false;
              }
            }
          } catch (Exception rollbackEx) {
            deployEx.addSuppressed(rollbackEx);
          }
          throw deployEx;
        }
      } else {
        lastDeploySwapped = true;
        lastDeployConfigWarning = progress.configWarning;
        lastDeployDifferingCsvs = progress.differingCsvs;
      }

      boolean cleanStable = "STABLE".equalsIgnoreCase(manifest.channel()) && !manifest.gitDirty();
      lastDeployCleanStable = cleanStable;
      if (!progress.restarted && !progress.preRestartCaptured) {
        progress.preRestartClockMs = clockMs.getAsLong();
        progress.preRestartSample = robot.readRobotStateHeartbeatSample();
        progress.preRestartRemoteEpochSec =
            (progress.preRestartSample != null && progress.preRestartSample.remoteEpochSec() > 0L)
                ? progress.preRestartSample.remoteEpochSec()
                : -1L;
        progress.preRestartCaptured = true;
      }
      lastPreRestartSample = progress.preRestartSample;
      lastPreRestartClockMs = progress.preRestartClockMs;

      if (!progress.restarted) {
        emitPhase("restart");
        robot.restartRobotCode();
        progress.restarted = true;
        lastDeployModifiedController = true;
      }

      // UT-05: promote jars/prev_stable.* only after a new JVM instance reports DISABLED with the
      // expected build/settings, and read back the recovery copy before marking promoted.
      if (cleanStable && !progress.stableSnapshotSaved) {
        String verifyErr =
            waitForFreshVerifiedPackage(
                robot, progress, activeJarTarget, incomingJarSha, expectedRobotId);
        if (verifyErr != null) {
          String warn =
              "Deployed STABLE package '"
                  + manifest.packageName()
                  + "' but did not observe a verified restart ("
                  + verifyErr
                  + "); jars/prev_stable was left untouched.";
          lastDeployRestartWarning = warn;
          System.err.println("WARNING: " + warn);
        } else {
          emitPhase("verify_recovery");
          if (!robot.copyRemoteDirectory("deploy", "jars/prev_stable_deploy")) {
            throw new IOException("Failed to snapshot deploy/ into jars/prev_stable_deploy.");
          }
          String existingPrevStableSha = robot.remoteFileSha256("jars/prev_stable.jar");
          if (existingPrevStableSha == null
              || !existingPrevStableSha.equalsIgnoreCase(incomingJarSha)) {
            if (!robot.copyRemoteFile(activeJarTarget, "jars/prev_stable.jar")) {
              throw new IOException(
                  "Failed to snapshot " + activeJarTarget + " into jars/prev_stable.jar.");
            }
          }
          Path pkgConfigsDir = tempExtract.resolve("deploy").resolve("configs");
          boolean hasParams = Files.isRegularFile(pkgConfigsDir.resolve("parameters.csv"));
          String stableCfgSha = null;
          if (hasParams) {
            stableCfgSha = new FluxFig(pkgConfigsDir).getConfigSha256();
            robot.writeRemoteText(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE, stableCfgSha + "\n");
          }
          String expectedDeploySha =
              progress.expectedDeploySha != null
                  ? progress.expectedDeploySha
                  : robot.remoteDirectorySha256("deploy");
          String recErr =
              verifyRecoveryCopy(
                  robot,
                  incomingJarSha,
                  expectedDeploySha,
                  manifest.packageName(),
                  manifest.gitSha(),
                  manifest.configSha(),
                  stableCfgSha,
                  hasParams);
          if (recErr != null) {
            String warn =
                "Deployed STABLE package '"
                    + manifest.packageName()
                    + "' but recovery copy verification failed ("
                    + recErr
                    + "); jars/prev_stable was not verified.";
            lastDeployRestartWarning = warn;
            System.err.println("WARNING: " + warn);
          } else {
            progress.stableSnapshotSaved = true;
            lastStablePromoted = true;
          }
        }
      }

      inProgressByTarget.remove(resumeKey);
      return newStamp;
    } finally {
      PackageArchiveValidator.deleteRecursively(tempExtract);
    }
  }

  private String waitForFreshVerifiedPackage(
      RobotFileOps robot,
      InProgressDeploy progress,
      String activeJarTarget,
      String expectedJarSha,
      String expectedRobotId)
      throws IOException {
    long timeoutMs = stablePromoteTimeoutMs;
    long pollMs = stablePromotePollMs;
    long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    PostRestartVerifier.FreshnessTracker tracker =
        new PostRestartVerifier.FreshnessTracker(
            progress.preRestartSample, progress.preRestartClockMs);
    PostRestartVerifier.Expectation exp =
        PostRestartVerifier.Expectation.forPackage(progress.stamp, expectedRobotId);
    IOException lastIoEx = null;
    String lastReason = "no fresh DISABLED heartbeat after restart";

    while (true) {
      long nowMs = clockMs.getAsLong();
      boolean shortPollNext = false;
      try {
        RobotHeartbeatGuard.HeartbeatSample sample = robot.readRobotStateHeartbeatSample();
        lastIoEx = null;
        String freshErr = tracker.checkFreshDisabled(sample, nowMs, true);
        if (freshErr != null) {
          lastReason = freshErr;
          shortPollNext = tracker.samePidPostFloorRecorded;
        } else {
          List<String> errs = new ArrayList<>();
          RobotFileOps.HeartbeatStatus hb = sample != null ? sample.status() : null;
          if (expectedRobotId != null && FluxContracts.isKnownRobotId(expectedRobotId)) {
            String obsId = hb != null && hb.robotId() != null ? hb.robotId().trim() : "";
            if (!expectedRobotId.equalsIgnoreCase(obsId)) {
              errs.add("heartbeat robotId is '" + obsId + "' (expected " + expectedRobotId + ")");
            }
          }
          String liveJarSha = robot.remoteFileSha256(activeJarTarget);
          if (liveJarSha == null || !liveJarSha.equalsIgnoreCase(expectedJarSha)) {
            errs.add("active JAR SHA-256 mismatch on controller");
          }
          if (progress.expectedDeploySha != null) {
            String liveDeploySha = robot.remoteDirectorySha256("deploy");
            if (!progress.expectedDeploySha.equalsIgnoreCase(liveDeploySha)) {
              errs.add("active deploy/ SHA-256 mismatch on controller");
            }
          }
          DeployStamp liveStamp =
              DeployStamp.fromJson(robot.readRemoteText(REMOTE_DEPLOY_STAMP_PATH));
          if (liveStamp == null
              || !progress.stamp.packageName().equals(liveStamp.packageName())
              || !progress.stamp.gitSha().equalsIgnoreCase(liveStamp.gitSha())
              || !progress.stamp.configSha().equalsIgnoreCase(liveStamp.configSha())
              || !"STABLE".equalsIgnoreCase(liveStamp.channel())) {
            errs.add("deploy-stamp.json mismatch after restart");
          }
          String metaErr =
              PostRestartVerifier.verifyBootRunMeta(robot, exp, progress.preRestartRemoteEpochSec);
          if (metaErr != null) {
            errs.add(metaErr);
          }
          if (errs.isEmpty()) {
            return null;
          }
          lastReason = String.join("; ", errs);
        }
      } catch (IOException ioEx) {
        lastIoEx = ioEx;
        lastReason =
            ioEx.getMessage() != null ? ioEx.getMessage() : ioEx.getClass().getSimpleName();
      } catch (RuntimeException ex) {
        lastReason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      }
      if (System.nanoTime() >= deadlineNs) {
        if (lastIoEx != null) {
          throw lastIoEx;
        }
        return lastReason;
      }
      try {
        Thread.sleep(shortPollNext ? Math.min(5L, pollMs) : pollMs);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return "interrupted while confirming restart";
      }
    }
  }

  private static String verifyRecoveryCopyFromSnapshots(
      RemoteStatusProbe.MetadataSnapshot meta,
      RemoteStatusProbe.HashSnapshot hashes,
      String expectedJarSha,
      String expectedDeploySha,
      String expectedPackageName,
      String expectedGitSha,
      String expectedConfigSha,
      String expectedStableCfgSha,
      boolean requireParametersCsv) {
    List<String> errs = new ArrayList<>();
    String prevJarSha = hashes.prevJarSha();
    if (prevJarSha == null || !prevJarSha.equalsIgnoreCase(expectedJarSha)) {
      errs.add("jars/prev_stable.jar missing or SHA-256 mismatch");
    }
    if (expectedDeploySha != null && !expectedDeploySha.isBlank()) {
      String prevDeploySha = hashes.prevDeploySha();
      if (prevDeploySha == null || !prevDeploySha.equalsIgnoreCase(expectedDeploySha)) {
        errs.add("jars/prev_stable_deploy SHA-256 mismatch");
      }
    }
    DeployStamp prevStamp = meta.prevStableStamp();
    if (prevStamp == null
        || !expectedPackageName.equals(prevStamp.packageName())
        || !expectedGitSha.equalsIgnoreCase(prevStamp.gitSha())
        || !expectedConfigSha.equalsIgnoreCase(prevStamp.configSha())
        || !"STABLE".equalsIgnoreCase(prevStamp.channel())) {
      errs.add("jars/prev_stable_deploy/deploy-stamp.json missing or mismatch");
    }
    if (requireParametersCsv && !meta.prevStableParamsReadable()) {
      errs.add("jars/prev_stable_deploy/configs/parameters.csv missing");
    }
    if (expectedStableCfgSha != null
        && !expectedStableCfgSha.isBlank()
        && !expectedStableCfgSha.equalsIgnoreCase(meta.lastStableConfigSha())) {
      errs.add(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE + " mismatch");
    }
    return errs.isEmpty() ? null : String.join("; ", errs);
  }

  /**
   * Reads back {@code jars/prev_stable.jar}, {@code jars/prev_stable_deploy/}, its deploy stamp,
   * {@code parameters.csv}, and {@code last_stable_config_sha.txt}. Returns {@code null} on match.
   */
  static String verifyRecoveryCopy(
      RobotFileOps robot,
      String expectedJarSha,
      String expectedDeploySha,
      String expectedPackageName,
      String expectedGitSha,
      String expectedConfigSha,
      String expectedStableCfgSha,
      boolean requireParametersCsv)
      throws IOException {
    List<String> errs = new ArrayList<>();
    String prevJarSha = robot.remoteFileSha256("jars/prev_stable.jar");
    if (prevJarSha == null || !prevJarSha.equalsIgnoreCase(expectedJarSha)) {
      errs.add("jars/prev_stable.jar missing or SHA-256 mismatch");
    }
    if (expectedDeploySha != null && !expectedDeploySha.isBlank()) {
      String prevDeploySha = robot.remoteDirectorySha256("jars/prev_stable_deploy");
      if (prevDeploySha == null || !prevDeploySha.equalsIgnoreCase(expectedDeploySha)) {
        errs.add("jars/prev_stable_deploy SHA-256 mismatch");
      }
    }
    DeployStamp prevStamp =
        DeployStamp.fromJson(
            robot.readRemoteText("jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
    if (prevStamp == null
        || !expectedPackageName.equals(prevStamp.packageName())
        || !expectedGitSha.equalsIgnoreCase(prevStamp.gitSha())
        || !expectedConfigSha.equalsIgnoreCase(prevStamp.configSha())
        || !"STABLE".equalsIgnoreCase(prevStamp.channel())) {
      errs.add("jars/prev_stable_deploy/deploy-stamp.json missing or mismatch");
    }
    if (requireParametersCsv
        && !robot.remoteFileExists("jars/prev_stable_deploy/configs/parameters.csv")) {
      errs.add("jars/prev_stable_deploy/configs/parameters.csv missing");
    }
    if (expectedStableCfgSha != null && !expectedStableCfgSha.isBlank()) {
      String rawSha = robot.readRemoteText(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE);
      String trimmed = rawSha != null ? rawSha.trim() : "";
      if (!expectedStableCfgSha.equalsIgnoreCase(trimmed)) {
        errs.add(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE + " mismatch");
      }
    }
    return errs.isEmpty() ? null : String.join("; ", errs);
  }

  public synchronized void restoreStable(RobotFileOps robot) throws IOException {
    RobotSafetyLockout.TransferLease lease = lockout.beginTransferLeaseOrThrow("restoreStable");
    try (lease) {
      RobotFileOps recoveryOps = robot.forRecoveryRestore();
      recoveryOps.assertRobotDisabledForTransfer("restoreStable");
      if (!recoveryOps.remoteFileExists("jars/prev_stable.jar")) {
        throw new IOException("No jars/prev_stable.jar found on robot to restore.");
      }
      String prevJarSha = recoveryOps.remoteFileSha256("jars/prev_stable.jar");
      if (prevJarSha == null || prevJarSha.isBlank()) {
        throw new IOException("jars/prev_stable.jar is unreadable; refusing restore.");
      }
      if (RemoteStatusProbe.EMPTY_FILE_SHA256.equalsIgnoreCase(prevJarSha)) {
        throw new IOException("jars/prev_stable.jar is empty (0 bytes); refusing restore.");
      }
      String activeJarTarget = recoveryOps.resolveActiveJarRemotePath();
      if (!recoveryOps.copyRemoteFile("jars/prev_stable.jar", activeJarTarget)) {
        throw new IOException("Failed to restore jars/prev_stable.jar onto " + activeJarTarget);
      }
      if (!recoveryOps.copyRemoteDirectory("jars/prev_stable_deploy", "deploy")) {
        throw new IOException("Failed to restore jars/prev_stable_deploy onto deploy/");
      }
      ConfigSwitcher.refreshLastStableHashFromRemoteDir(recoveryOps, "deploy/configs");
      recoveryOps.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
      inProgressByTarget.clear();
      try {
        lastPreRestartClockMs = clockMs.getAsLong();
        lastPreRestartSample = recoveryOps.readRobotStateHeartbeatSample();
      } catch (IOException ignored) {
        lastPreRestartSample = null;
      }
      recoveryOps.restartRobotCode();
    }
  }

  /** Lists populated rollback slots ({@code 1..5}) with their stored deploy stamp metadata. */
  public static List<RollbackSlotInfo> listRollbackSlots(RobotFileOps robot) throws IOException {
    if (!robot.isReachable()) {
      throw new IOException("Robot is unreachable (" + robot.controllerPlatform() + ").");
    }
    List<RollbackSlotInfo> slots = new ArrayList<>();
    for (int slot = 1; slot <= ROLLBACK_RING_SLOTS; slot++) {
      String jarPath = "jars/prev_" + slot + ".jar";
      if (!robot.remoteFileExists(jarPath)) {
        continue;
      }
      String stampPath = "jars/prev_" + slot + "_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME;
      DeployStamp stamp = DeployStamp.fromJson(robot.readRemoteText(stampPath));
      slots.add(new RollbackSlotInfo(slot, stamp));
    }
    return List.copyOf(slots);
  }

  /**
   * Restores rollback slot {@code 1..5} after staging it and rotating the currently active JAR and
   * {@code deploy/} into {@code prev_1} so a rollback can itself be undone.
   */
  public synchronized void rollbackToSlot(int slot, RobotFileOps robot) throws IOException {
    if (slot < 1 || slot > ROLLBACK_RING_SLOTS) {
      throw new IllegalArgumentException(
          "Rollback slot must be between 1 and " + ROLLBACK_RING_SLOTS);
    }
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("rollbackToSlot:" + slot);
    try (lease) {
      robot.assertRobotDisabledForTransfer("rollbackToSlot:" + slot);
      String slotPath = "jars/prev_" + slot + ".jar";
      if (!robot.remoteFileExists(slotPath)) {
        throw new IOException("Rollback slot " + slotPath + " does not exist on robot.");
      }
      String deploySlot = "jars/prev_" + slot + "_deploy";
      if (!robot.remoteFileExists(deploySlot + "/configs/parameters.csv")) {
        throw new IOException(
            "Rollback slot "
                + deploySlot
                + "/configs/parameters.csv is missing; refusing incomplete rollback.");
      }
      try {
        if (!robot.copyRemoteFile(slotPath, ROLLBACK_STAGE_JAR)) {
          throw new IOException("Failed to stage " + slotPath + " for rollback.");
        }
        if (!robot.copyRemoteDirectory(deploySlot, ROLLBACK_STAGE_DEPLOY)) {
          throw new IOException("Failed to stage " + deploySlot + " for rollback.");
        }
        String activeJarTarget = robot.resolveActiveJarRemotePath();
        boolean hadActiveJar = robot.remoteFileExists(activeJarTarget);
        rotateRollbackRing(robot, activeJarTarget);
        if (!robot.copyRemoteFile(ROLLBACK_STAGE_JAR, activeJarTarget)) {
          throw new IOException("Failed to restore " + slotPath + " onto " + activeJarTarget);
        }
        if (!robot.copyRemoteDirectory(ROLLBACK_STAGE_DEPLOY, "deploy")) {
          try {
            if (hadActiveJar) {
              robot.copyRemoteFile("jars/prev_1.jar", activeJarTarget);
            } else {
              robot.deleteRemoteFile(activeJarTarget);
            }
          } catch (Exception ignored) {
          }
          throw new IOException("Failed to restore " + deploySlot + " onto deploy/");
        }
      } finally {
        try {
          // Delete the ~8 MB staged JAR; the small deploy staging dir is overwritten in place on
          // the next rollback because RobotFileOps does not expose recursive directory delete.
          robot.deleteRemoteFile(ROLLBACK_STAGE_JAR);
        } catch (Exception ignored) {
        }
      }
      robot.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
      inProgressByTarget.clear();
      try {
        lastPreRestartClockMs = clockMs.getAsLong();
        lastPreRestartSample = robot.readRobotStateHeartbeatSample();
      } catch (IOException ignored) {
        lastPreRestartSample = null;
      }
      robot.restartRobotCode();
    }
  }

  static void snapshotRollbackRingForConfigChange(RobotFileOps robot) throws IOException {
    if (!robot.remoteFileExists("deploy/configs/parameters.csv")) {
      return;
    }
    rotateRollbackRing(robot, robot.resolveActiveJarRemotePath());
  }

  private static void rotateRollbackRing(RobotFileOps robot, String activeJarTarget)
      throws IOException {
    try {
      String[] jarShas = new String[ROLLBACK_RING_SLOTS + 1];
      for (int i = 1; i <= ROLLBACK_RING_SLOTS; i++) {
        jarShas[i] = robot.remoteFileSha256("jars/prev_" + i + ".jar");
      }
      int resumeSlot = ROLLBACK_RING_SLOTS - 1;
      boolean resumeDeployOnly = false;
      boolean skipSlotLoop = false;
      for (int k = 1; k < ROLLBACK_RING_SLOTS; k++) {
        if (jarShas[k] == null || !jarShas[k].equalsIgnoreCase(jarShas[k + 1])) {
          continue;
        }
        String srcDeploySha = robot.remoteDirectorySha256("jars/prev_" + k + "_deploy");
        String dstDeploySha = robot.remoteDirectorySha256("jars/prev_" + (k + 1) + "_deploy");
        if (Objects.equals(srcDeploySha, dstDeploySha)) {
          if (k == 1) {
            skipSlotLoop = true;
          } else {
            resumeSlot = k - 1;
          }
          break;
        }
        String nextDeploySha =
            (k + 2 <= ROLLBACK_RING_SLOTS)
                ? robot.remoteDirectorySha256("jars/prev_" + (k + 2) + "_deploy")
                : null;
        if (dstDeploySha == null || dstDeploySha.equals(nextDeploySha)) {
          resumeSlot = k;
          resumeDeployOnly = true;
          break;
        }
      }
      if (!skipSlotLoop) {
        for (int i = resumeSlot; i >= 1; i--) {
          String srcJar = "jars/prev_" + i + ".jar";
          String dstJar = "jars/prev_" + (i + 1) + ".jar";
          if (!(i == resumeSlot && resumeDeployOnly)
              && jarShas[i] != null
              && !robot.copyRemoteFile(srcJar, dstJar)) {
            throw new BackupFailedException(
                "Backup failed rotating " + srcJar + " to " + dstJar + "; no live files changed.");
          }
          copySlotDeploy(robot, "jars/prev_" + i + "_deploy", "jars/prev_" + (i + 1) + "_deploy");
        }
      }
      if (robot.remoteFileExists(activeJarTarget)
          && !robot.copyRemoteFile(activeJarTarget, "jars/prev_1.jar")) {
        throw new BackupFailedException(
            "Backup failed saving "
                + activeJarTarget
                + " to jars/prev_1.jar; no live files changed.");
      }
      copyLiveDeployToPrev1(robot);
    } catch (BackupFailedException bfe) {
      throw bfe;
    } catch (IOException ioEx) {
      throw new BackupFailedException(
          "Backup before write failed (" + ioEx.getMessage() + "); no live files changed.", ioEx);
    }
  }

  private static void copySlotDeploy(RobotFileOps robot, String srcDeploy, String dstDeploy)
      throws IOException {
    if (robot.remoteFileExists(srcDeploy + "/configs/parameters.csv")
        || robot.remoteFileExists(srcDeploy + "/" + FluxContracts.DEPLOY_STAMP_FILENAME)) {
      if (!robot.copyRemoteDirectory(srcDeploy, dstDeploy)) {
        throw new BackupFailedException(
            "Backup failed rotating "
                + srcDeploy
                + " to "
                + dstDeploy
                + "; no live files changed.");
      }
    } else {
      robot.copyRemoteDirectory(srcDeploy, dstDeploy);
    }
  }

  private static void copyLiveDeployToPrev1(RobotFileOps robot) throws IOException {
    try {
      boolean hasLiveDeploy =
          robot.remoteFileExists("deploy/configs/parameters.csv")
              || robot.remoteFileExists(REMOTE_DEPLOY_STAMP_PATH);
      if (hasLiveDeploy) {
        if (!robot.copyRemoteDirectory("deploy", "jars/prev_1_deploy")) {
          throw new BackupFailedException(
              "Backup failed saving deploy/ to jars/prev_1_deploy; no live files changed.");
        }
      } else {
        robot.copyRemoteDirectory("deploy", "jars/prev_1_deploy");
      }
    } catch (BackupFailedException bfe) {
      throw bfe;
    } catch (IOException ioEx) {
      throw new BackupFailedException(
          "Backup before write failed (" + ioEx.getMessage() + "); no live files changed.", ioEx);
    }
  }

  static List<String> detectPackageVsLiveConfigDiffs(Path pkgConfigsDir, RobotFileOps robot)
      throws IOException {
    if (!Files.isDirectory(pkgConfigsDir)
        || !robot.remoteFileExists("deploy/configs/parameters.csv")) {
      return List.of();
    }
    Map<String, String> pkgCsvs = new LinkedHashMap<>();
    try (Stream<Path> s = Files.list(pkgConfigsDir)) {
      for (Path p :
          s.filter(Files::isRegularFile)
              .filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
              .sorted()
              .toList()) {
        pkgCsvs.put(
            p.getFileName().toString(),
            normalizeCsvForDiff(Files.readString(p, StandardCharsets.UTF_8)));
      }
    }
    Set<String> allNames = new TreeSet<>(pkgCsvs.keySet());
    allNames.addAll(robot.listRemoteCsvFiles("deploy/configs"));
    List<String> diffs = new ArrayList<>();
    for (String name : allNames) {
      if (!name.toLowerCase(Locale.ROOT).endsWith(".csv")) {
        continue;
      }
      String liveRaw = robot.readRemoteText("deploy/configs/" + name);
      String liveNorm = (liveRaw == null) ? "" : normalizeCsvForDiff(liveRaw);
      String pkgNorm = pkgCsvs.getOrDefault(name, "");
      if (!liveNorm.equals(pkgNorm)) {
        diffs.add(name);
      }
    }
    return diffs;
  }

  private static String normalizeCsvForDiff(String raw) {
    return raw.replace("\r\n", "\n").replace('\r', '\n').trim();
  }

  private static String buildDeployResumeKey(RobotFileOps robot, String activeJarTarget) {
    String identity = RobotFileOps.UNKNOWN_ROBOT_IDENTITY;
    try {
      String detected = robot.detectRobotIdentity();
      if (detected != null && !detected.isBlank()) {
        identity = detected.trim();
      }
    } catch (IOException ignored) {
    }
    return identity + "|" + robot.controllerPlatform() + "|" + activeJarTarget;
  }
}
