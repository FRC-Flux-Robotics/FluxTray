package frc.flux.tray;

import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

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

  /** Normalizes and validates a robot identity token (e.g. {@code CHASSIS_3}, {@code FUEL}). */
  public static String normalizeAndValidateRobotId(String rawRobotId) {
    if (rawRobotId == null || rawRobotId.isBlank()) {
      throw new IllegalArgumentException("Robot ID must not be blank (e.g. CHASSIS_3, FUEL)");
    }
    String normalized = rawRobotId.trim().toUpperCase(Locale.ROOT);
    if (RobotFileOps.isUnknownRobotIdentity(normalized)
        || !normalized.matches("[A-Z0-9][A-Z0-9_-]{1,31}")) {
      throw new IllegalArgumentException(
          "Invalid robot ID '"
              + rawRobotId
              + "' (expected 2..32 chars [A-Z0-9_-], e.g. CHASSIS_3, FUEL, CORAL)");
    }
    return normalized;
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
    Objects.requireNonNull(robot, "robot must not be null");
    String robotId = normalizeAndValidateRobotId(rawRobotId);
    RobotFileOps recoveryOps = robot.forRecoveryRestore();

    boolean sshKeyInstalled = false;
    boolean usedInteractive = false;
    if (!skipSshKey) {
      Path keyPath = sshPrivateKeyPath != null ? sshPrivateKeyPath : defaultEd25519KeyPath();
      String pubKey =
          RobotFileOps.validateSshPublicKeyLine(keyInstaller.ensureLocalEd25519PublicKey(keyPath));
      if (recoveryOps.isReachable()) {
        recoveryOps.installSshPublicKey(pubKey);
      } else {
        usedInteractive = true;
        String user =
            "systemcore-2027".equalsIgnoreCase(recoveryOps.controllerPlatform())
                ? "systemcore"
                : "lvuser";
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
      }
      sshKeyInstalled = true;
    }

    recoveryOps.assertRobotDisabledForTransfer("bootstrapRoboRio:" + robotId);
    recoveryOps.writeRemoteText("robot-identity.txt", robotId + "\n");
    recoveryOps.restartRobotCode();

    boolean heartbeatConfirmed = waitForMatchingDisabledHeartbeat(recoveryOps, robotId);

    DeployStamp seededStamp = null;
    if (stablePackageZip != null) {
      Objects.requireNonNull(deployer, "deployer must not be null when --package is provided");
      seededStamp = deployer.deployPackage(stablePackageZip, recoveryOps, forceDeploy);
      if (!heartbeatConfirmed) {
        heartbeatConfirmed = waitForMatchingDisabledHeartbeat(recoveryOps, robotId);
      }
    }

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

  private boolean waitForMatchingDisabledHeartbeat(RobotFileOps robot, String expectedRobotId) {
    long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(heartbeatWaitMs);
    while (true) {
      try {
        HeartbeatStatus hb = robot.readRobotStateHeartbeat();
        if (hb != null
            && hb.valid()
            && !hb.enabled()
            && !hb.fmsAttached()
            && expectedRobotId.equalsIgnoreCase(hb.robotId())) {
          return true;
        }
      } catch (IOException ignored) {
      }
      if (System.nanoTime() >= deadlineNs) {
        return false;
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
            p.destroyForcibly();
            throw new IOException("ssh-keygen timed out generating " + privateKeyPath);
          }
          if (p.exitValue() != 0) {
            throw new IOException("ssh-keygen failed with exit code " + p.exitValue());
          }
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          p.destroyForcibly();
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
      argv.add(remoteCmd);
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
          p.destroyForcibly();
          throw new IOException("Interactive SSH key install timed out for " + user + "@" + host);
        }
        if (p.exitValue() != 0) {
          throw new IOException(
              "Interactive SSH key install failed (exit " + p.exitValue() + ") for " + host);
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        p.destroyForcibly();
        throw new IOException("Interrupted during interactive SSH key install", ie);
      }
    }
  }
}
