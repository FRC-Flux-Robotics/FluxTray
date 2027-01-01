package frc.flux.tray;

import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.lib.fluxfig.FluxContracts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Single-command virgin controller bootstrapper ({@code --bootstrap-roborio <ROBOT_ID>}). Ensures a
 * local Ed25519 SSH keypair, installs it into {@code authorized_keys}, writes {@code
 * robot-identity.txt}, restarts robot code, waits for a matching {@code DISABLED} heartbeat,
 * optionally seeds {@code jars/prev_stable.*}, and reports hardware serial + diagnostics.
 */
public final class RobotBootstrapper {

  public static final long DEFAULT_HEARTBEAT_WAIT_MS = PostRestartVerifier.DEFAULT_TIMEOUT_MS;
  public static final long DEFAULT_POLL_INTERVAL_MS = 500L;

  /**
   * Raised when guided bootstrap is invoked before passwordless SSH access is verified via the
   * separate mentor prerequisite ({@link #installSshAccessPrerequisite}).
   */
  public static final class SshAccessRequiredException extends IllegalStateException {
    public SshAccessRequiredException(String message) {
      super(message);
    }
  }

  /** Port isolating local {@code ssh-keygen} and interactive first-time key upload for testing. */
  public interface LocalKeyInstaller {
    /** Ensures {@code privateKeyPath} and {@code .pub} exist and returns the trimmed public key. */
    String ensureLocalEd25519PublicKey(Path privateKeyPath) throws IOException;

    /**
     * Installs {@code publicKeyLine} on {@code user@host} using interactive SSH auth when
     * passwordless {@code BatchMode=yes} has not been set up yet.
     */
    void installKeyInteractively(
        String host, String user, String remoteHomeDir, String publicKeyLine) throws IOException;
  }

  /** Immutable summary returned after bootstrapping a controller. */
  public record BootstrapResult(
      String robotId,
      String host,
      boolean sshKeyInstalled,
      boolean usedInteractiveKeyInstall,
      String hardwareSerial,
      boolean heartbeatConfirmed,
      DeployStamp seededStableStamp,
      RobotCodeStatus status,
      boolean stablePromoted,
      String verificationDetail,
      boolean installedOrRestarted) {
    public BootstrapResult(
        String robotId,
        String host,
        boolean sshKeyInstalled,
        boolean usedInteractiveKeyInstall,
        String hardwareSerial,
        boolean heartbeatConfirmed,
        DeployStamp seededStableStamp,
        RobotCodeStatus status,
        boolean stablePromoted,
        String verificationDetail) {
      this(
          robotId,
          host,
          sshKeyInstalled,
          usedInteractiveKeyInstall,
          hardwareSerial,
          heartbeatConfirmed,
          seededStableStamp,
          status,
          stablePromoted,
          verificationDetail,
          true);
    }

    public BootstrapResult(
        String robotId,
        String host,
        boolean sshKeyInstalled,
        boolean usedInteractiveKeyInstall,
        String hardwareSerial,
        boolean heartbeatConfirmed,
        DeployStamp seededStableStamp,
        RobotCodeStatus status) {
      this(
          robotId,
          host,
          sshKeyInstalled,
          usedInteractiveKeyInstall,
          hardwareSerial,
          heartbeatConfirmed,
          seededStableStamp,
          status,
          seededStableStamp != null && heartbeatConfirmed,
          "",
          true);
    }
  }

  private final LocalKeyInstaller keyInstaller;
  private final long heartbeatWaitMs;
  private final long pollIntervalMs;

  public RobotBootstrapper() {
    this(new DefaultLocalKeyInstaller(), DEFAULT_HEARTBEAT_WAIT_MS, DEFAULT_POLL_INTERVAL_MS);
  }

  RobotBootstrapper(LocalKeyInstaller keyInstaller, long heartbeatWaitMs, long pollIntervalMs) {
    this.keyInstaller = Objects.requireNonNull(keyInstaller, "keyInstaller must not be null");
    this.heartbeatWaitMs = Math.max(0L, heartbeatWaitMs);
    this.pollIntervalMs = Math.max(10L, pollIntervalMs);
  }

  /** Normalizes and validates a robot identity token against {@link FluxContracts}. */
  public static String normalizeAndValidateRobotId(String rawRobotId) {
    return FluxContracts.normalizeRobotId(rawRobotId);
  }

  public static Path defaultEd25519KeyPath() {
    return Path.of(System.getProperty("user.home"), ".ssh", "id_ed25519");
  }

  /**
   * Bootstraps a virgin or re-imaged controller: installs SSH key (unless {@code skipSshKey}),
   * writes {@code robot-identity.txt}, restarts robot code, waits for matching {@code DISABLED}
   * heartbeat, and optionally deploys {@code stablePackageZip} to seed {@code jars/prev_stable.*}.
   */
  public BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy)
      throws IOException {
    return bootstrap(
        rawRobotId,
        robot,
        deployer,
        sshPrivateKeyPath,
        skipSshKey,
        stablePackageZip,
        forceDeploy,
        msg -> {});
  }

  /**
   * Bootstraps a virgin or re-imaged controller while emitting live human-readable step updates to
   * {@code progress}.
   */
  public BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      Consumer<String> progress)
      throws IOException {
    return bootstrap(
        rawRobotId,
        robot,
        deployer,
        sshPrivateKeyPath,
        skipSshKey,
        stablePackageZip,
        forceDeploy,
        progress,
        null);
  }

  /**
   * Bootstraps a controller while emitting progress lines and structured verified-step callbacks
   * right after each milestone succeeds.
   */
  public BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      Consumer<String> progress,
      BiConsumer<RobotSetupStateStore.SetupStep, String> onStepVerified)
      throws IOException {
    RobotSetupStateStore.SetupMode mode =
        stablePackageZip != null
            ? RobotSetupStateStore.SetupMode.FULL_STABLE
            : RobotSetupStateStore.SetupMode.IDENTITY_ONLY;
    return bootstrap(
        rawRobotId,
        robot,
        deployer,
        sshPrivateKeyPath,
        skipSshKey,
        stablePackageZip,
        forceDeploy,
        mode,
        false,
        null,
        progress,
        onStepVerified);
  }

  /** Hook invoked after serial/ownership verification and before any remote write or restart. */
  @FunctionalInterface
  interface PreWriteAction {
    void run(RobotFileOps recoveryOps) throws IOException;
  }

  /**
   * Bootstraps a controller with explicit setup mode, serial-replacement override, and optional
   * expected hardware serial, checking serial and deploy ownership before any remote write.
   */
  public BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      Consumer<String> progress,
      BiConsumer<RobotSetupStateStore.SetupStep, String> onStepVerified)
      throws IOException {
    return bootstrap(
        rawRobotId,
        robot,
        deployer,
        sshPrivateKeyPath,
        skipSshKey,
        stablePackageZip,
        forceDeploy,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        null,
        progress,
        onStepVerified);
  }

  /**
   * Separate mentor-only prerequisite: ensures a local Ed25519 keypair and installs the public key
   * interactively when passwordless SSH is not yet configured. Performs no robot identity, package,
   * restart, or log-backup changes; returns {@code true} if interactive installation ran.
   */
  public boolean installSshAccessPrerequisite(
      RobotFileOps robot, Path sshPrivateKeyPath, Consumer<String> progress) throws IOException {
    Objects.requireNonNull(robot, "robot must not be null");
    Consumer<String> emit = progress != null ? progress : msg -> {};
    RobotFileOps recoveryOps = robot.forRecoveryRestore();
    Path keyPath = sshPrivateKeyPath != null ? sshPrivateKeyPath : defaultEd25519KeyPath();
    String pubKey =
        RobotFileOps.validateSshPublicKeyLine(keyInstaller.ensureLocalEd25519PublicKey(keyPath));
    String user =
        "systemcore-2027".equalsIgnoreCase(recoveryOps.controllerPlatform())
            ? "systemcore"
            : "lvuser";
    if (recoveryOps.isReachable()) {
      recoveryOps.assertRobotDisabledForTransfer("installSshAccessPrerequisite");
      recoveryOps.installSshPublicKey(pubKey);
      emit.accept(
          "Passwordless SSH is already active and verified for "
              + user
              + "@"
              + recoveryOps.activeHost()
              + ".");
      return false;
    }
    emit.accept(
        "Mentor prerequisite: ensure the robot is Disabled and off-field before entering the SSH"
            + " password.");
    emit.accept(
        "Installing Ed25519 key interactively for "
            + user
            + "@"
            + recoveryOps.activeHost()
            + "...");
    keyInstaller.installKeyInteractively(
        recoveryOps.activeHost(), user, recoveryOps.transport().remoteHomeDir(), pubKey);
    if (!recoveryOps.isReachable()) {
      throw new IOException(
          "Passwordless SSH verification failed for "
              + user
              + "@"
              + recoveryOps.activeHost()
              + " after installing "
              + keyPath.getFileName()
              + ".pub");
    }
    emit.accept(
        "SSH key installed and verified. Re-run Check Target and Initialize Robot — no identity,"
            + " package, or backup changes were made.");
    return true;
  }

  BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      PreWriteAction beforeWrite,
      Consumer<String> progress,
      BiConsumer<RobotSetupStateStore.SetupStep, String> onStepVerified)
      throws IOException {
    return bootstrap(
        rawRobotId,
        robot,
        deployer,
        sshPrivateKeyPath,
        skipSshKey,
        stablePackageZip,
        forceDeploy,
        setupMode,
        allowSerialReplacement,
        expectedHardwareSerial,
        beforeWrite,
        progress,
        onStepVerified,
        RobotSetupStateStore.SetupGuardPolicy.strictUnapproved(null));
  }

  BootstrapResult bootstrap(
      String rawRobotId,
      RobotFileOps robot,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      RobotSetupStateStore.SetupMode setupMode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      PreWriteAction beforeWrite,
      Consumer<String> progress,
      BiConsumer<RobotSetupStateStore.SetupStep, String> onStepVerified,
      RobotSetupStateStore.SetupGuardPolicy guardPolicy)
      throws IOException {
    Objects.requireNonNull(robot, "robot must not be null");
    Consumer<String> emit = progress != null ? progress : msg -> {};
    BiConsumer<RobotSetupStateStore.SetupStep, String> emitStep =
        onStepVerified != null ? onStepVerified : (s, m) -> {};
    RobotSetupStateStore.SetupGuardPolicy policy =
        guardPolicy != null
            ? guardPolicy
            : RobotSetupStateStore.SetupGuardPolicy.strictUnapproved(null);
    String robotId = normalizeAndValidateRobotId(rawRobotId);
    RobotSetupStateStore.SetupMode mode =
        setupMode != null ? setupMode : RobotSetupStateStore.SetupMode.FULL_STABLE;
    RobotFileOps recoveryOps = robot.forRecoveryRestore();
    RobotFileOps safetyOps =
        policy.allowBlankControllerCommissioning()
            ? recoveryOps
            : robot.withStrictLiveSafetySignal();

    boolean acquiredPin = (robot.transport().pinnedHost() == null);
    boolean pinnedReachable = true;
    if (acquiredPin) {
      pinnedReachable =
          robot.pinDiscoveredHost(Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC));
    }
    try {
      if (acquiredPin && !pinnedReachable) {
        throw new SshAccessRequiredException(
            "Controller did not respond on TCP port 22 ("
                + robot.candidateHosts()
                + "). Verify the USB/Ethernet or robot radio connection and complete the separate"
                + " mentor SSH prerequisite (--install-ssh-key) before initializing.");
      }
      return executePinnedBootstrap(
          robotId,
          recoveryOps,
          safetyOps,
          deployer,
          sshPrivateKeyPath,
          skipSshKey,
          stablePackageZip,
          forceDeploy,
          mode,
          allowSerialReplacement,
          expectedHardwareSerial,
          beforeWrite,
          emit,
          emitStep,
          policy);
    } finally {
      if (acquiredPin) {
        robot.unpinHost();
      }
    }
  }

  private BootstrapResult executePinnedBootstrap(
      String robotId,
      RobotFileOps recoveryOps,
      RobotFileOps safetyOps,
      PackageDeployer deployer,
      Path sshPrivateKeyPath,
      boolean skipSshKey,
      Path stablePackageZip,
      boolean forceDeploy,
      RobotSetupStateStore.SetupMode mode,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      PreWriteAction beforeWrite,
      Consumer<String> emit,
      BiConsumer<RobotSetupStateStore.SetupStep, String> emitStep,
      RobotSetupStateStore.SetupGuardPolicy policy)
      throws IOException {

    if (mode == RobotSetupStateStore.SetupMode.FULL_STABLE) {
      if (stablePackageZip == null) {
        throw new IllegalArgumentException(
            "Full initialization requires an approved clean STABLE .fluxpkg.zip (use"
                + " identity-only mode for identity/SSH setup alone).");
      }
      if (!Files.isRegularFile(stablePackageZip)) {
        throw new IOException("STABLE package not found: " + stablePackageZip);
      }
      FluxContracts.PackageManifest manifest =
          PackageDeployer.validatePackageArchiveLocally(
              stablePackageZip, recoveryOps.controllerPlatform());
      if (!"STABLE".equalsIgnoreCase(manifest.channel()) || manifest.gitDirty()) {
        throw new IllegalArgumentException(
            "Full initialization requires a clean STABLE package (got channel="
                + manifest.channel()
                + ", gitDirty="
                + manifest.gitDirty()
                + ").");
      }
    } else if (stablePackageZip != null) {
      throw new IllegalArgumentException(
          "Identity-only setup cannot be combined with a robot package.");
    }

    int totalSteps = (stablePackageZip != null) ? 6 : 5;
    int step = 0;

    boolean sshKeyInstalled = false;
    boolean usedInteractive = false;
    String preSerial = "";
    String preIdObserved = "";
    boolean beforeWriteRan = false;
    boolean alreadyVerifiedNoWrite = false;
    DeployStamp alreadyVerifiedStamp = null;
    boolean installedOrRestarted = false;
    boolean reachableBeforeKey = recoveryOps.isReachable();
    if (!reachableBeforeKey) {
      throw new SshAccessRequiredException(
          "Passwordless SSH access is not verified yet on "
              + recoveryOps.activeHost()
              + ". Complete the separate mentor SSH prerequisite (--install-ssh-key --host "
              + recoveryOps.activeHost()
              + ") first, then re-run Check Target so target, serial, Disabled/off-field, and"
              + " backup checks run before any write.");
    }
    {
      recoveryOps.assertRobotDisabledForTransfer("bootstrapRoboRio:" + robotId);
      preSerial = readSerialQuietly(recoveryOps);
      String preIdRaw = recoveryOps.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
      String preId =
          preIdRaw != null ? preIdRaw.replace("\uFEFF", "").replace("\0", "").trim() : "";
      preIdObserved = preId;
      boolean allowReplacement = allowSerialReplacement && policy.mentorApproved();
      assertSerialAndOwnershipBeforeWrite(
          robotId,
          preSerial,
          allowReplacement,
          expectedHardwareSerial,
          recoveryOps,
          deployer,
          forceDeploy,
          policy.allowUnregisteredSerial());
      if (robotId.equals(preId)) {
        if (stablePackageZip != null) {
          Optional<DeployStamp> matched =
              PackageDeployer.checkAlreadyVerifiedStable(stablePackageZip, recoveryOps, robotId);
          if (matched.isPresent()) {
            alreadyVerifiedNoWrite = true;
            alreadyVerifiedStamp = matched.get();
          }
        } else {
          RobotHeartbeatGuard.HeartbeatSample preHb = null;
          try {
            preHb = recoveryOps.readRobotStateHeartbeatSample();
          } catch (IOException ignored) {
          }
          if (new PostRestartVerifier.FreshnessTracker(null, 0L)
                      .checkFreshDisabled(preHb, recoveryOps.clockMs().getAsLong(), false)
                  == null
              && preHb != null
              && preHb.status() != null
              && robotId.equalsIgnoreCase(preHb.status().robotId())) {
            alreadyVerifiedNoWrite = true;
          }
        }
      }
      if (!alreadyVerifiedNoWrite) {
        if (!preId.isEmpty() && !robotId.equalsIgnoreCase(preId)) {
          throw new IllegalStateException(
              "STOP: Wrong robot identity on controller (expected "
                  + robotId
                  + ", saw "
                  + preId
                  + "). No writes performed.");
        }
        assertWriteAllowed(
            robotId,
            preSerial,
            preIdObserved,
            allowReplacement,
            expectedHardwareSerial,
            safetyOps,
            deployer,
            forceDeploy,
            policy);
      }
      if (beforeWrite != null && !alreadyVerifiedNoWrite) {
        beforeWrite.run(safetyOps);
        beforeWriteRan = true;
        String postBackupSerial = readSerialQuietly(safetyOps);
        String postBackupIdRaw = safetyOps.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
        String postBackupId =
            postBackupIdRaw != null
                ? postBackupIdRaw.replace("\uFEFF", "").replace("\0", "").trim()
                : "";
        if (!preIdObserved.equals(postBackupId)) {
          throw new IllegalStateException(
              "STOP: Controller identity changed during backup ("
                  + preIdObserved
                  + " -> "
                  + postBackupId
                  + "). No writes performed.");
        }
        String lockedSerial = !preSerial.isEmpty() ? preSerial : expectedHardwareSerial;
        assertWriteAllowed(
            robotId,
            postBackupSerial,
            postBackupId,
            allowReplacement,
            lockedSerial,
            safetyOps,
            deployer,
            forceDeploy,
            policy);
        preSerial = postBackupSerial;
      }
    }

    if (alreadyVerifiedNoWrite) {
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Passwordless SSH already active on "
              + recoveryOps.activeHost()
              + " (no writes needed).");
      if (!skipSshKey) {
        sshKeyInstalled = true;
        emitStep.accept(RobotSetupStateStore.SetupStep.SSH_KEY_VERIFIED, "SSH key already active.");
      }
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] "
              + FluxContracts.ROBOT_IDENTITY_FILENAME
              + " already matches "
              + robotId
              + ".");
      emitStep.accept(
          RobotSetupStateStore.SetupStep.IDENTITY_WRITTEN,
          FluxContracts.ROBOT_IDENTITY_FILENAME + " already set to " + robotId);
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Hardware serial verified: "
              + (!preSerial.isEmpty() ? preSerial : "(unregistered)")
              + ".");
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Already verified with unchanged inputs; skipping reinstall and restart.");
      emitStep.accept(
          RobotSetupStateStore.SetupStep.RESTARTED,
          "Skipped restart (already verified with unchanged inputs).");
      if (alreadyVerifiedStamp != null) {
        step++;
        emit.accept(
            "["
                + step
                + "/"
                + totalSteps
                + "] Running build, effective config, and recovery copy already match "
                + alreadyVerifiedStamp.packageName()
                + ".");
        emitStep.accept(
            RobotSetupStateStore.SetupStep.STABLE_SEEDED,
            "Already verified in jars/prev_stable ("
                + alreadyVerifiedStamp.packageName()
                + " git="
                + alreadyVerifiedStamp.gitSha()
                + "; no reinstall).");
      }
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Fresh DISABLED heartbeat already confirmed ("
              + robotId
              + ").");
      emitStep.accept(
          RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
          "Heartbeat already confirmed DISABLED for " + robotId + ".");
      RobotCodeStatus status = PackageDeployer.inspectRobotCode(recoveryOps);
      return new BootstrapResult(
          robotId,
          recoveryOps.activeHost(),
          sshKeyInstalled,
          false,
          preSerial,
          true,
          alreadyVerifiedStamp,
          status,
          alreadyVerifiedStamp != null,
          "already verified with unchanged inputs — no reinstall or restart",
          false);
    }

    step++;
    if (!skipSshKey) {
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Checking passwordless SSH on "
              + recoveryOps.activeHost()
              + "...");
      Path keyPath = sshPrivateKeyPath != null ? sshPrivateKeyPath : defaultEd25519KeyPath();
      String pubKey =
          RobotFileOps.validateSshPublicKeyLine(keyInstaller.ensureLocalEd25519PublicKey(keyPath));
      safetyOps.installSshPublicKey(pubKey);
      emit.accept("    SSH key verified.");
      sshKeyInstalled = true;
      emitStep.accept(RobotSetupStateStore.SetupStep.SSH_KEY_VERIFIED, "SSH key verified.");
    } else {
      emit.accept("[" + step + "/" + totalSteps + "] Skipping SSH key setup (--skip-ssh-key).");
    }

    boolean allowReplacement = allowSerialReplacement && policy.mentorApproved();
    if (beforeWrite != null && !beforeWriteRan) {
      beforeWrite.run(safetyOps);
      String postBackupSerial = readSerialQuietly(safetyOps);
      String lockedSerial = !preSerial.isEmpty() ? preSerial : expectedHardwareSerial;
      assertWriteAllowed(
          robotId,
          postBackupSerial,
          preIdObserved,
          allowReplacement,
          lockedSerial,
          safetyOps,
          deployer,
          forceDeploy,
          policy);
      preSerial = postBackupSerial;
    }

    step++;
    String existingIdRaw = safetyOps.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
    String existingId =
        existingIdRaw != null ? existingIdRaw.replace("\uFEFF", "").replace("\0", "").trim() : "";
    if (!preIdObserved.equals(existingId)) {
      throw new IllegalStateException(
          "STOP: Controller identity changed before write ("
              + preIdObserved
              + " -> "
              + existingId
              + "). No writes performed.");
    }
    boolean identityChanged = !robotId.equals(existingId);
    if (identityChanged) {
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Writing "
              + FluxContracts.ROBOT_IDENTITY_FILENAME
              + " = "
              + robotId
              + "...");
      String nowSerial = readSerialQuietly(safetyOps);
      String lockedSerial = !preSerial.isEmpty() ? preSerial : expectedHardwareSerial;
      assertWriteAllowed(
          robotId,
          nowSerial,
          existingId,
          allowReplacement,
          lockedSerial,
          safetyOps,
          deployer,
          forceDeploy,
          policy);
      safetyOps.writeRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME, robotId + "\n");
      preIdObserved = robotId;
      emitStep.accept(
          RobotSetupStateStore.SetupStep.IDENTITY_WRITTEN,
          "Wrote " + FluxContracts.ROBOT_IDENTITY_FILENAME + " = " + robotId);
    } else {
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] "
              + FluxContracts.ROBOT_IDENTITY_FILENAME
              + " already matches "
              + robotId
              + ".");
      emitStep.accept(
          RobotSetupStateStore.SetupStep.IDENTITY_WRITTEN,
          FluxContracts.ROBOT_IDENTITY_FILENAME + " already set to " + robotId);
    }

    boolean heartbeatConfirmed = false;
    String verificationDetail = "";
    DeployStamp seededStamp = null;
    boolean stablePromoted = false;

    if (stablePackageZip != null) {
      step++;
      emit.accept(
          "[" + step + "/" + totalSteps + "] Deferring restart to single STABLE package deploy...");
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Waiting for STABLE package install before verifying new robot instance...");
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Deploying & verifying STABLE package "
              + stablePackageZip.getFileName()
              + "...");
      Objects.requireNonNull(deployer, "deployer must not be null when --package is provided");
      String preDeploySerial = readSerialQuietly(safetyOps);
      String lockedSerial = !preSerial.isEmpty() ? preSerial : expectedHardwareSerial;
      assertWriteAllowed(
          robotId,
          preDeploySerial,
          preIdObserved,
          allowReplacement,
          lockedSerial,
          safetyOps,
          deployer,
          forceDeploy,
          policy);
      DeployStamp deployedStamp =
          deployer.deployPackage(stablePackageZip, safetyOps, forceDeploy, robotId);
      if (deployer.didLastDeployModifyController()) {
        installedOrRestarted = true;
      }
      emitStep.accept(
          RobotSetupStateStore.SetupStep.RESTARTED,
          "Deployed " + deployedStamp.packageName() + " and restarted robot code.");
      String restartWarn = deployer.getLastDeployRestartWarning();
      if (restartWarn != null && !restartWarn.isBlank()) {
        emit.accept("    WARNING: " + restartWarn);
        heartbeatConfirmed = false;
        verificationDetail = restartWarn;
      } else if (!deployer.didLastDeployPromoteStable()) {
        verificationDetail =
            "STABLE recovery copy (jars/prev_stable) was not verified and promoted.";
        emit.accept("    WARNING: " + verificationDetail);
        heartbeatConfirmed = false;
      } else {
        PostRestartVerifier.VerificationResult v =
            PostRestartVerifier.verify(
                recoveryOps,
                PostRestartVerifier.Expectation.forRestore(robotId, deployedStamp),
                Math.min(heartbeatWaitMs, 5_000L),
                pollIntervalMs,
                deployer.getLastPreRestartSample(),
                deployer.getLastPreRestartClockMs());
        if (v.isVerified()) {
          seededStamp = deployedStamp;
          stablePromoted = true;
          heartbeatConfirmed = true;
          emitStep.accept(
              RobotSetupStateStore.SetupStep.STABLE_SEEDED,
              "Verified & seeded "
                  + seededStamp.packageName()
                  + " git="
                  + seededStamp.gitSha()
                  + " into jars/prev_stable.");
          emit.accept("    " + v.summary());
        } else {
          heartbeatConfirmed = false;
          verificationDetail = v.summary();
          emit.accept("    WARNING: " + v.summary());
        }
      }
    } else {
      RobotHeartbeatGuard.HeartbeatSample preSample = null;
      try {
        preSample = recoveryOps.readRobotStateHeartbeatSample();
      } catch (IOException ignored) {
      }
      long preClockMs = recoveryOps.clockMs().getAsLong();
      boolean alreadyFreshMatch =
          !identityChanged
              && new PostRestartVerifier.FreshnessTracker(null, 0L)
                      .checkFreshDisabled(preSample, preClockMs, false)
                  == null
              && preSample != null
              && preSample.status() != null
              && robotId.equalsIgnoreCase(preSample.status().robotId());
      if (alreadyFreshMatch) {
        step++;
        emit.accept(
            "["
                + step
                + "/"
                + totalSteps
                + "] Identity and fresh DISABLED heartbeat already match; skipping restart.");
        emitStep.accept(
            RobotSetupStateStore.SetupStep.RESTARTED,
            "Skipped restart (identity and fresh DISABLED heartbeat already match).");
        step++;
        emit.accept(
            "["
                + step
                + "/"
                + totalSteps
                + "] Heartbeat already confirmed DISABLED ("
                + robotId
                + ").");
        heartbeatConfirmed = true;
      } else {
        step++;
        String preRestartSerial = readSerialQuietly(safetyOps);
        String lockedSerial = !preSerial.isEmpty() ? preSerial : expectedHardwareSerial;
        assertWriteAllowed(
            robotId,
            preRestartSerial,
            preIdObserved,
            allowReplacement,
            lockedSerial,
            safetyOps,
            deployer,
            forceDeploy,
            policy);
        emit.accept("[" + step + "/" + totalSteps + "] Restarting robot code...");
        safetyOps.restartRobotCode();
        installedOrRestarted = true;
        emitStep.accept(RobotSetupStateStore.SetupStep.RESTARTED, "Restarted robot code.");
        step++;
        emit.accept(
            "["
                + step
                + "/"
                + totalSteps
                + "] Waiting up to "
                + Math.max(1L, heartbeatWaitMs / 1_000L)
                + "s for new "
                + robotId
                + " DISABLED JVM heartbeat...");
        String waitErr =
            waitForMatchingDisabledHeartbeat(recoveryOps, robotId, preSample, preClockMs, emit);
        heartbeatConfirmed = waitErr == null;
        verificationDetail = waitErr != null ? waitErr : "";
        emit.accept(
            heartbeatConfirmed
                ? "    Heartbeat confirmed DISABLED (" + robotId + ")."
                : "    WARNING: " + verificationDetail);
      }
    }

    if (heartbeatConfirmed) {
      emitStep.accept(
          RobotSetupStateStore.SetupStep.HEARTBEAT_VERIFIED,
          "Heartbeat confirmed DISABLED for " + robotId + ".");
    }

    step++;
    emit.accept(
        "[" + step + "/" + totalSteps + "] Reading hardware serial and final robot status...");
    String hardwareSerial = readSerialQuietly(recoveryOps);
    if (hardwareSerial.isEmpty()) {
      hardwareSerial = preSerial;
    }
    RobotCodeStatus status = PackageDeployer.inspectRobotCode(recoveryOps);
    return new BootstrapResult(
        robotId,
        recoveryOps.activeHost(),
        sshKeyInstalled,
        usedInteractive,
        hardwareSerial,
        heartbeatConfirmed,
        seededStamp,
        status,
        stablePromoted,
        verificationDetail,
        installedOrRestarted);
  }

  private static String readSerialQuietly(RobotFileOps robot) {
    try {
      String s = robot.readHardwareSerial();
      return s != null ? s : "";
    } catch (IOException ignored) {
      return "";
    }
  }

  private static void assertWriteAllowed(
      String robotId,
      String observedSerial,
      String observedIdentity,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      RobotFileOps safetyOps,
      PackageDeployer deployer,
      boolean forceDeploy,
      RobotSetupStateStore.SetupGuardPolicy policy)
      throws IOException {
    safetyOps.assertRobotDisabledForTransfer("bootstrapRoboRio:" + robotId);
    if (observedIdentity != null
        && !observedIdentity.isBlank()
        && !robotId.equalsIgnoreCase(observedIdentity.trim())) {
      throw new IllegalStateException(
          "STOP: Wrong robot identity on controller (expected "
              + robotId
              + ", saw "
              + observedIdentity
              + "). No writes performed.");
    }
    assertSerialAndOwnershipBeforeWrite(
        robotId,
        observedSerial,
        allowSerialReplacement,
        expectedHardwareSerial,
        safetyOps,
        deployer,
        forceDeploy,
        policy.allowUnregisteredSerial());
    if (!policy.mentorApproved()) {
      throw new IllegalStateException(
          "STOP: Missing mentor approval. Have a mentor approve controller initialization/repair"
              + " before any robot write or restart.");
    }
    if (policy.requireHardwareClearance()) {
      RobotSetupStateStore.HardwareClearance clearance =
          policy.clearanceStore() != null
              ? policy.clearanceStore().loadHardwareClearance(robotId)
              : RobotSetupStateStore.HardwareClearance.unresolved(
                  robotId, "No hardware clearance store configured (default hold).");
      if (!clearance.isClearedFor(robotId, observedSerial)) {
        String serialText =
            (observedSerial == null || observedSerial.isBlank()) ? "unknown" : observedSerial;
        throw new IllegalStateException(
            "STOP: Hardware hold — "
                + robotId
                + " (serial "
                + serialText
                + ") is not cleared for robot writes ("
                + clearance.status()
                + ": "
                + clearance.reason()
                + "). Software repair cannot clear a hardware hold.");
      }
    }
  }

  private static void assertSerialAndOwnershipBeforeWrite(
      String robotId,
      String observedSerial,
      boolean allowSerialReplacement,
      String expectedHardwareSerial,
      RobotFileOps recoveryOps,
      PackageDeployer deployer,
      boolean forceDeploy,
      boolean allowUnregistered)
      throws IOException {
    String serialErr =
        RobotSetupStateStore.checkHardwareSerial(
            robotId,
            observedSerial,
            allowSerialReplacement,
            expectedHardwareSerial,
            allowUnregistered);
    if (serialErr != null) {
      throw new IllegalStateException(serialErr);
    }
    if (deployer != null) {
      var ownerErr =
          PackageDeployer.checkDeployOwnership(recoveryOps, deployer.laptopId(), forceDeploy);
      if (ownerErr.isPresent()) {
        throw new IllegalStateException(ownerErr.get());
      }
    }
  }

  private String waitForMatchingDisabledHeartbeat(
      RobotFileOps robot,
      String expectedRobotId,
      RobotHeartbeatGuard.HeartbeatSample preRestartSample,
      long preRestartClockMs,
      Consumer<String> emit) {
    long startNs = System.nanoTime();
    long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(heartbeatWaitMs);
    long nextReportMs = 2_000L;
    PostRestartVerifier.FreshnessTracker tracker =
        new PostRestartVerifier.FreshnessTracker(preRestartSample, preRestartClockMs);
    String lastReason = "no fresh DISABLED heartbeat after restart";
    while (true) {
      try {
        RobotHeartbeatGuard.HeartbeatSample sample = robot.readRobotStateHeartbeatSample();
        HeartbeatStatus hb = sample != null ? sample.status() : null;
        String err = tracker.checkFreshDisabled(sample, robot.clockMs().getAsLong(), true);
        if (err != null) {
          lastReason = err;
        } else if (hb == null || !expectedRobotId.equalsIgnoreCase(hb.robotId())) {
          lastReason =
              "expected robot "
                  + expectedRobotId
                  + " but saw "
                  + (hb != null ? hb.robotId() : "ABSENT");
        } else {
          return null;
        }
      } catch (IOException ioEx) {
        lastReason =
            ioEx.getMessage() != null ? ioEx.getMessage() : ioEx.getClass().getSimpleName();
      }
      long nowNs = System.nanoTime();
      if (nowNs >= deadlineNs) {
        return lastReason;
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(nowNs - startNs);
      if (elapsedMs >= nextReportMs) {
        emit.accept("    ...still waiting (" + (elapsedMs / 1_000L) + "s)");
        nextReportMs += 2_000L;
      }
      try {
        Thread.sleep(pollIntervalMs);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return "interrupted while waiting for heartbeat";
      }
    }
  }

  private static final class DefaultLocalKeyInstaller implements LocalKeyInstaller {

    @Override
    public String ensureLocalEd25519PublicKey(Path privateKeyPath) throws IOException {
      Path pubPath = Path.of(privateKeyPath.toString() + ".pub");
      if (!Files.isRegularFile(pubPath)) {
        if (privateKeyPath.getParent() != null) {
          Files.createDirectories(privateKeyPath.getParent());
        }
        List<String> argv =
            List.of("ssh-keygen", "-t", "ed25519", "-N", "", "-f", privateKeyPath.toString());
        Process p = new ProcessBuilder(argv).inheritIO().start();
        try {
          boolean finished = p.waitFor(30L, TimeUnit.SECONDS);
          if (!finished) {
            SshRobotTransport.destroyProcessTree(p);
            throw new IOException("ssh-keygen timed out generating " + privateKeyPath);
          }
          if (p.exitValue() != 0) {
            throw new IOException("ssh-keygen failed with exit code " + p.exitValue());
          }
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          SshRobotTransport.destroyProcessTree(p);
          throw new IOException("Interrupted running ssh-keygen", ie);
        }
      }
      return Files.readString(pubPath, StandardCharsets.UTF_8).trim();
    }

    @Override
    public void installKeyInteractively(
        String host, String user, String remoteHomeDir, String publicKeyLine) throws IOException {
      String remoteCmd =
          RobotFileOps.buildInstallAuthorizedKeyCommand(remoteHomeDir, publicKeyLine);
      List<String> argv = new ArrayList<>();
      argv.add("ssh");
      argv.add("-o");
      argv.add("ConnectTimeout=5");
      argv.add("-o");
      argv.add("StrictHostKeyChecking=no");
      argv.add("-o");
      argv.add("UserKnownHostsFile=" + SshRobotTransport.nullKnownHostsPath());
      argv.add(user + "@" + host);
      argv.add(
          SshRobotTransport.formatRemoteCommandForOs(remoteCmd, SshRobotTransport.isWindowsOs()));
      System.out.println(
          "Installing SSH key on "
              + user
              + "@"
              + host
              + " (if prompted for virgin roboRIO password, press Enter)...");
      Process p = new ProcessBuilder(argv).inheritIO().start();
      try {
        boolean finished = p.waitFor(60L, TimeUnit.SECONDS);
        if (!finished) {
          SshRobotTransport.destroyProcessTree(p);
          throw new IOException("Interactive SSH key install timed out for " + user + "@" + host);
        }
        if (p.exitValue() != 0) {
          throw new IOException(
              "Interactive SSH key install failed (exit " + p.exitValue() + ") for " + host);
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        SshRobotTransport.destroyProcessTree(p);
        throw new IOException("Interrupted during interactive SSH key install", ie);
      }
    }
  }
}
