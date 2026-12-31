package frc.flux.tray;

import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.lib.fluxfig.FluxContracts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

  public static final long DEFAULT_HEARTBEAT_WAIT_MS = 10_000L;
  public static final long DEFAULT_POLL_INTERVAL_MS = 500L;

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
      RobotCodeStatus status) {}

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
    Objects.requireNonNull(robot, "robot must not be null");
    Consumer<String> emit = progress != null ? progress : msg -> {};
    BiConsumer<RobotSetupStateStore.SetupStep, String> emitStep =
        onStepVerified != null ? onStepVerified : (s, m) -> {};
    String robotId = normalizeAndValidateRobotId(rawRobotId);
    RobotFileOps recoveryOps = robot.forRecoveryRestore();
    int totalSteps = (stablePackageZip != null) ? 6 : 5;
    int step = 0;

    boolean sshKeyInstalled = false;
    boolean usedInteractive = false;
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
      if (recoveryOps.isReachable()) {
        recoveryOps.installSshPublicKey(pubKey);
        emit.accept("    SSH key verified.");
      } else {
        usedInteractive = true;
        String user =
            "systemcore-2027".equalsIgnoreCase(recoveryOps.controllerPlatform())
                ? "systemcore"
                : "lvuser";
        emit.accept(
            "    Installing Ed25519 key interactively for "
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
        emit.accept("    SSH key installed and verified.");
      }
      sshKeyInstalled = true;
      emitStep.accept(
          RobotSetupStateStore.SetupStep.SSH_KEY_VERIFIED,
          usedInteractive ? "SSH key installed interactively and verified." : "SSH key verified.");
    } else {
      emit.accept("[" + step + "/" + totalSteps + "] Skipping SSH key setup (--skip-ssh-key).");
    }

    step++;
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
    recoveryOps.assertRobotDisabledForTransfer("bootstrapRoboRio:" + robotId);
    recoveryOps.writeRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME, robotId + "\n");
    emitStep.accept(
        RobotSetupStateStore.SetupStep.IDENTITY_WRITTEN,
        "Wrote " + FluxContracts.ROBOT_IDENTITY_FILENAME + " = " + robotId);

    step++;
    emit.accept("[" + step + "/" + totalSteps + "] Restarting robot code...");
    recoveryOps.restartRobotCode();
    emitStep.accept(RobotSetupStateStore.SetupStep.RESTARTED, "Restarted robot code.");

    step++;
    emit.accept(
        "["
            + step
            + "/"
            + totalSteps
            + "] Waiting up to "
            + Math.max(1L, heartbeatWaitMs / 1_000L)
            + "s for "
            + robotId
            + " DISABLED heartbeat...");
    boolean heartbeatConfirmed = waitForMatchingDisabledHeartbeat(recoveryOps, robotId, emit);
    emit.accept(
        heartbeatConfirmed
            ? "    Heartbeat confirmed DISABLED (" + robotId + ")."
            : "    Heartbeat not confirmed yet"
                + (stablePackageZip != null ? " — continuing to deploy STABLE package." : "."));

    DeployStamp seededStamp = null;
    if (stablePackageZip != null) {
      step++;
      emit.accept(
          "["
              + step
              + "/"
              + totalSteps
              + "] Deploying & seeding STABLE package "
              + stablePackageZip.getFileName()
              + "...");
      Objects.requireNonNull(deployer, "deployer must not be null when --package is provided");
      seededStamp = deployer.deployPackage(stablePackageZip, recoveryOps, forceDeploy);
      emitStep.accept(
          RobotSetupStateStore.SetupStep.STABLE_SEEDED,
          "Seeded " + seededStamp.packageName() + " git=" + seededStamp.gitSha());
      String restartWarn = deployer.getLastDeployRestartWarning();
      if (restartWarn != null && !restartWarn.isBlank()) {
        emit.accept("    WARNING: " + restartWarn);
        heartbeatConfirmed = false;
      } else {
        emit.accept("    Waiting for " + robotId + " DISABLED heartbeat after package restart...");
        boolean hbOk =
            waitForMatchingDisabledHeartbeat(
                recoveryOps,
                robotId,
                deployer.getLastPreRestartSample(),
                deployer.getLastPreRestartClockMs(),
                emit);
        boolean needsStable = deployer.didLastDeployRequireStablePromotion();
        heartbeatConfirmed = hbOk && (!needsStable || deployer.didLastDeployPromoteStable());
        if (hbOk && needsStable && !deployer.didLastDeployPromoteStable()) {
          emit.accept("    WARNING: Heartbeat returned, but jars/prev_stable was not promoted.");
        }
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
    String hardwareSerial = "";
    try {
      hardwareSerial = recoveryOps.readHardwareSerial();
    } catch (IOException ignored) {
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
        status);
  }

  private boolean waitForMatchingDisabledHeartbeat(
      RobotFileOps robot, String expectedRobotId, Consumer<String> emit) {
    return waitForMatchingDisabledHeartbeat(robot, expectedRobotId, null, 0L, emit);
  }

  private boolean waitForMatchingDisabledHeartbeat(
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
    while (true) {
      try {
        RobotHeartbeatGuard.HeartbeatSample sample = robot.readRobotStateHeartbeatSample();
        HeartbeatStatus hb = sample != null ? sample.status() : null;
        if (tracker.checkFreshDisabled(sample, robot.clockMs().getAsLong(), true) == null
            && hb != null
            && expectedRobotId.equalsIgnoreCase(hb.robotId())) {
          return true;
        }
      } catch (IOException ignored) {
      }
      long nowNs = System.nanoTime();
      if (nowNs >= deadlineNs) {
        return false;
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
        return false;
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
