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

  /** Tracks pre-restart heartbeat identity and post-restart monotonicity across polls. */
  static final class FreshnessTracker {
    final boolean hadPreValid;
    final long preEpochMs;
    final long preMonoMs;
    final long prePid;
    final long preRestartClockMs;
    boolean samePidPostFloorRecorded;
    long samePidPostFloorEpochMs = Long.MIN_VALUE;
    long samePidPostFloorMonoMs = -1L;
    long firstPostClockMs = Long.MIN_VALUE;

    FreshnessTracker(RobotHeartbeatGuard.HeartbeatSample preSample, long preRestartClockMs) {
      HeartbeatStatus preHb = preSample != null ? preSample.status() : null;
      this.hadPreValid = preHb != null && preHb.valid() && preHb.heartbeat() != null;
      this.preEpochMs = hadPreValid ? preHb.epochMs() : Long.MIN_VALUE;
      this.preMonoMs = hadPreValid ? preHb.heartbeat().monoMs() : -1L;
      this.prePid = hadPreValid ? preSample.heartbeatPid() : -1L;
      this.preRestartClockMs = preRestartClockMs;
    }

    FreshnessTracker(boolean hadPreValid, long prePid, long preEpochMs, long preMonoMs) {
      this.hadPreValid = hadPreValid;
      this.prePid = prePid;
      this.preEpochMs = preEpochMs;
      this.preMonoMs = preMonoMs;
      this.preRestartClockMs = Long.MIN_VALUE;
    }

    /** Returns {@code null} when {@code sample} proves a live, fresh, advancing DISABLED JVM. */
    String checkFreshDisabled(
        RobotHeartbeatGuard.HeartbeatSample sample, long nowMs, boolean requireTwoPollFloor) {
      if (sample == null || !sample.present()) {
        return "waiting for valid DISABLED heartbeat (saw ABSENT)";
      }
      if (!sample.robotJvmRunning()) {
        return "robot JVM is not running after restart";
      }
      HeartbeatStatus hb = sample.status();
      if (hb == null || !hb.valid() || hb.heartbeat() == null || hb.enabled() || hb.fmsAttached()) {
        String hbState = hb == null ? "ABSENT" : hb.state();
        return "waiting for valid DISABLED heartbeat (saw " + hbState + ")";
      }
      long staleRefMs = sample.remoteEpochSec() > 0L ? sample.remoteEpochSec() * 1_000L : nowMs;
      if (hb.isStale(staleRefMs, RobotFileOps.HEARTBEAT_MAX_AGE_MS)) {
        long ageSec = Math.abs(staleRefMs - hb.epochMs()) / 1_000L;
        return "heartbeat is stale (age=" + ageSec + " s)";
      }
      if (!hadPreValid) {
        return null;
      }
      long curPid = sample.heartbeatPid();
      if (prePid > 0L && curPid > 0L && curPid != prePid) {
        return null;
      }
      long curMonoMs = hb.heartbeat().monoMs();
      boolean advancedPastPre =
          hb.epochMs() > preEpochMs
              || (preMonoMs >= 0L && curMonoMs >= 0L && curMonoMs != preMonoMs);
      if (!requireTwoPollFloor) {
        return advancedPastPre ? null : "waiting for heartbeat to advance after restart";
      }
      // Record the first post-restart same-PID sample as a floor so a dying old JVM that wrote
      // once more before exiting cannot pass as a live post-restart heartbeat.
      if (!samePidPostFloorRecorded) {
        samePidPostFloorRecorded = true;
        samePidPostFloorEpochMs = Math.max(preEpochMs, hb.epochMs());
        samePidPostFloorMonoMs = curMonoMs;
        firstPostClockMs = nowMs;
        return "waiting for heartbeat to advance after restart";
      }
      boolean advancedPastPostFloor =
          hb.epochMs() > samePidPostFloorEpochMs
              || (samePidPostFloorMonoMs >= 0L
                  && curMonoMs >= 0L
                  && curMonoMs != samePidPostFloorMonoMs);
      if (advancedPastPostFloor) {
        return null;
      }
      if (firstPostClockMs == Long.MIN_VALUE) {
        firstPostClockMs = nowMs;
        return "waiting for heartbeat to advance after restart";
      }
      if (nowMs == firstPostClockMs && (nowMs == preRestartClockMs || advancedPastPre)) {
        // Injected frozen/step-once test clocks never advance inside the poll loop.
        return null;
      }
      return "waiting for heartbeat to advance after restart";
    }
  }

  public static VerificationResult verify(
      RobotFileOps robot, Expectation expected, long timeoutMs, long pollIntervalMs) {
    return verify(robot, expected, timeoutMs, pollIntervalMs, null, 0L);
  }

  static VerificationResult verify(
      RobotFileOps robot,
      Expectation expected,
      long timeoutMs,
      long pollIntervalMs,
      RobotHeartbeatGuard.HeartbeatSample preRestartSample,
      long preRestartClockMs) {
    FreshnessTracker tracker = new FreshnessTracker(preRestartSample, preRestartClockMs);
    return verifyLoop(robot, expected, timeoutMs, pollIntervalMs, tracker, true);
  }

  static VerificationResult verifyOnceWithBaseline(
      RobotFileOps robot,
      Expectation expected,
      boolean hadPreValid,
      long prePid,
      long preEpochMs,
      long preMonoMs) {
    FreshnessTracker tracker = new FreshnessTracker(hadPreValid, prePid, preEpochMs, preMonoMs);
    return verifyLoop(robot, expected, 0L, DEFAULT_POLL_INTERVAL_MS, tracker, false);
  }

  private static VerificationResult verifyLoop(
      RobotFileOps robot,
      Expectation expected,
      long timeoutMs,
      long pollIntervalMs,
      FreshnessTracker tracker,
      boolean requireTwoPollFloor) {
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
          RobotHeartbeatGuard.HeartbeatSample sample = ops.readRobotStateHeartbeatSample();
          HeartbeatStatus hb = sample != null ? sample.status() : status.heartbeat();
          DeployStamp stamp = status.deployStamp();
          lastRobot = hb != null && hb.present() ? hb.robotId() : "";
          lastVersion =
              stamp != null && !stamp.packageName().isBlank()
                  ? stamp.packageName() + " git=" + stamp.gitSha()
                  : status.activeJar();
          lastConfigSha = stamp != null ? stamp.configSha() : "";

          long nowMs = ops.clockMs().getAsLong();
          String freshErr = tracker.checkFreshDisabled(sample, nowMs, requireTwoPollFloor);
          boolean hbHealthy = freshErr == null;
          lastHbOk = hbHealthy;

          List<String> mismatches = new ArrayList<>();
          if (!hbHealthy) {
            mismatches.add(freshErr);
          }
          if (nonBlank(exp.robotId()) && FluxContracts.isKnownRobotId(exp.robotId())) {
            if (!nonBlank(lastRobot)) {
              mismatches.add(
                  "expected robot " + exp.robotId() + " but heartbeat reported no robot ID");
            } else if (!exp.robotId().equalsIgnoreCase(lastRobot)) {
              mismatches.add("expected robot " + exp.robotId() + " but saw " + lastRobot);
            }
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
        long sleepMs =
            (tracker.samePidPostFloorRecorded && clampedTimeout > 0L)
                ? Math.min(5L, clampedPoll)
                : clampedPoll;
        Thread.sleep(sleepMs);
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
