package frc.flux.tray;

import frc.flux.tray.PackageDeployer.CodeGeneration;
import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Post-restart verification helper ({@code TRAY-UX-04}) that confirms the robot actually returned
 * with a healthy disabled heartbeat and the expected package version / config settings, or reports
 * {@code Installed, not verified} when contact is lost or observed state disagrees.
 */
public final class PostRestartVerifier {

  // roboRIO 2.0 lvrt/JVM restart measured ~36 s to first heartbeat on CHASSIS_3 (2026-12-31).
  public static final long DEFAULT_TIMEOUT_MS = 60_000L;
  public static final long DEFAULT_POLL_INTERVAL_MS = 250L;
  public static final String UNVERIFIED_PREFIX = "Installed, not verified";

  public enum Verdict {
    VERIFIED,
    INSTALLED_NOT_VERIFIED
  }

  public record Expectation(
      String robotId,
      String packageName,
      String gitSha,
      String configSha,
      String channel,
      String preset,
      FluxFig.Mode mode,
      boolean recoveryMode) {

    public static Expectation forPackage(DeployStamp stamp, String robotId) {
      return new Expectation(
          robotId,
          stamp != null ? stamp.packageName() : null,
          stamp != null ? stamp.gitSha() : null,
          stamp != null ? stamp.configSha() : null,
          stamp != null ? stamp.channel() : null,
          null,
          null,
          false);
    }

    public static Expectation forConfig(
        String robotId, String configSha, String channel, String preset, FluxFig.Mode mode) {
      return new Expectation(robotId, null, null, configSha, channel, preset, mode, false);
    }

    public static Expectation forRestore(String robotId, DeployStamp expectedStamp) {
      return new Expectation(
          robotId,
          expectedStamp != null ? expectedStamp.packageName() : null,
          expectedStamp != null ? expectedStamp.gitSha() : null,
          expectedStamp != null ? expectedStamp.configSha() : null,
          expectedStamp != null ? expectedStamp.channel() : null,
          null,
          null,
          true);
    }
  }

  public record VerificationResult(
      Verdict verdict,
      String summary,
      String observedRobot,
      String observedVersion,
      String observedConfigSha,
      boolean heartbeatConfirmed) {

    public boolean isVerified() {
      return verdict == Verdict.VERIFIED;
    }
  }

  private PostRestartVerifier() {}

  public static VerificationResult verify(
      RobotFileOps robot, Expectation expected, long timeoutMs, long pollIntervalMs) {
    Objects.requireNonNull(robot, "robot must not be null");
    Expectation exp =
        expected != null
            ? expected
            : new Expectation(null, null, null, null, null, null, null, false);
    RobotFileOps ops = exp.recoveryMode() ? robot.forRecoveryRestore() : robot;
    long clampedTimeout = Math.max(0L, timeoutMs);
    long clampedPoll = Math.max(10L, pollIntervalMs);
    long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clampedTimeout);

    String lastReason = "no response after restart";
    String lastRobot = "";
    String lastVersion = "";
    String lastConfigSha = "";
    boolean lastHbOk = false;

    while (true) {
      try {
        RobotCodeStatus status = PackageDeployer.inspectRobotCode(ops);
        if (status.generation() == CodeGeneration.UNREACHABLE) {
          lastReason = "lost contact with robot after restart";
          lastHbOk = false;
        } else {
          HeartbeatStatus hb = status.heartbeat();
          DeployStamp stamp = status.deployStamp();
          lastRobot = hb != null && hb.present() ? hb.robotId() : "";
          lastVersion =
              stamp != null && !stamp.packageName().isBlank()
                  ? stamp.packageName() + " git=" + stamp.gitSha()
                  : status.activeJar();
          lastConfigSha = stamp != null ? stamp.configSha() : "";

          boolean hbHealthy = hb != null && hb.valid() && !hb.enabled() && !hb.fmsAttached();
          lastHbOk = hbHealthy;

          List<String> mismatches = new ArrayList<>();
          if (!hbHealthy) {
            String hbState = hb == null ? "ABSENT" : hb.state();
            mismatches.add("waiting for valid DISABLED heartbeat (saw " + hbState + ")");
          }
          if (nonBlank(exp.robotId())
              && FluxContracts.isKnownRobotId(exp.robotId())
              && nonBlank(lastRobot)
              && !exp.robotId().equalsIgnoreCase(lastRobot)) {
            mismatches.add("expected robot " + exp.robotId() + " but saw " + lastRobot);
          }
          if (nonBlank(exp.packageName())) {
            if (stamp == null || !exp.packageName().equals(stamp.packageName())) {
              mismatches.add(
                  "expected package "
                      + exp.packageName()
                      + " but saw "
                      + (stamp != null ? stamp.packageName() : "none"));
            }
          }
          if (nonBlank(exp.gitSha())) {
            if (stamp == null || !exp.gitSha().equalsIgnoreCase(stamp.gitSha())) {
              mismatches.add(
                  "expected git "
                      + exp.gitSha()
                      + " but saw "
                      + (stamp != null ? stamp.gitSha() : "none"));
            }
          }

          boolean checkDirective =
              nonBlank(exp.preset())
                  || exp.mode() != null
                  || (nonBlank(exp.configSha()) && !nonBlank(exp.packageName()));
          if (checkDirective) {
            String rawDir = ops.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
            if (rawDir == null || rawDir.isBlank()) {
              mismatches.add("active-profile.txt absent after restart");
            } else {
              FluxFig.ActiveProfileDirective dir = FluxFig.parseActiveProfileDirective(rawDir);
              if (nonBlank(dir.expectedConfigSha256())) {
                lastConfigSha = dir.expectedConfigSha256();
              }
              if (nonBlank(exp.configSha())
                  && !exp.configSha().equalsIgnoreCase(dir.expectedConfigSha256())) {
                mismatches.add(
                    "expected config "
                        + exp.configSha()
                        + " but saw "
                        + dir.expectedConfigSha256());
              }
              if (nonBlank(exp.channel()) && !exp.channel().equalsIgnoreCase(dir.channel())) {
                mismatches.add("expected channel " + exp.channel() + " but saw " + dir.channel());
              }
              if (nonBlank(exp.preset()) && !exp.preset().equalsIgnoreCase(dir.preset())) {
                mismatches.add("expected preset " + exp.preset() + " but saw " + dir.preset());
              }
              if (exp.mode() != null && exp.mode() != dir.mode()) {
                mismatches.add("expected mode " + exp.mode() + " but saw " + dir.mode());
              }
            }
          } else if (nonBlank(exp.configSha())) {
            if (stamp == null || !exp.configSha().equalsIgnoreCase(stamp.configSha())) {
              mismatches.add(
                  "expected config "
                      + exp.configSha()
                      + " but saw "
                      + (stamp != null ? stamp.configSha() : "none"));
            }
          }

          if (mismatches.isEmpty()) {
            return new VerificationResult(
                Verdict.VERIFIED,
                "Verified after restart ("
                    + (lastVersion.isEmpty() ? "active" : lastVersion)
                    + (lastConfigSha.isEmpty() ? "" : ", cfg=" + lastConfigSha)
                    + ", heartbeat DISABLED).",
                lastRobot,
                lastVersion,
                lastConfigSha,
                true);
          }
          lastReason = String.join("; ", mismatches);
        }
      } catch (IOException | RuntimeException ex) {
        String detail =
            (ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage().trim()
                : ex.getClass().getSimpleName();
        lastReason = "lost contact after restart (" + detail + ")";
        lastHbOk = false;
      }

      if (System.nanoTime() >= deadlineNs) {
        return new VerificationResult(
            Verdict.INSTALLED_NOT_VERIFIED,
            UNVERIFIED_PREFIX + ": " + lastReason + ". Check robot status once reconnected.",
            lastRobot,
            lastVersion,
            lastConfigSha,
            lastHbOk);
      }
      try {
        Thread.sleep(clampedPoll);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return new VerificationResult(
            Verdict.INSTALLED_NOT_VERIFIED,
            UNVERIFIED_PREFIX + ": interrupted while confirming restart.",
            lastRobot,
            lastVersion,
            lastConfigSha,
            lastHbOk);
      }
    }
  }

  private static boolean nonBlank(String s) {
    return s != null && !s.isBlank();
  }
}
