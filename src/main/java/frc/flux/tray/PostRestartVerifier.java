package frc.flux.tray;

import frc.flux.tray.PackageDeployer.CodeGeneration;
import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
      boolean recoveryMode,
      boolean requireRunMeta) {

    public Expectation(
        String robotId,
        String packageName,
        String gitSha,
        String configSha,
        String channel,
        String preset,
        FluxFig.Mode mode,
        boolean recoveryMode) {
      this(robotId, packageName, gitSha, configSha, channel, preset, mode, recoveryMode, false);
    }

    public static Expectation forPackage(DeployStamp stamp, String robotId) {
      return new Expectation(
          robotId,
          stamp != null ? stamp.packageName() : null,
          stamp != null ? stamp.gitSha() : null,
          stamp != null ? stamp.configSha() : null,
          stamp != null ? stamp.channel() : null,
          null,
          null,
          false,
          true);
    }

    public static Expectation forConfig(
        String robotId, String configSha, String channel, String preset, FluxFig.Mode mode) {
      return new Expectation(robotId, null, null, configSha, channel, preset, mode, false, false);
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
          true,
          expectedStamp != null);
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

  /** Tracks pre-restart JVM identity and post-restart monotonicity across polls. */
  static final class FreshnessTracker {
    final boolean hadPreValid;
    final long preEpochMs;
    final long preMonoMs;
    final long prePid;
    final String preJvmStart;
    final long preRestartClockMs;
    final long preRestartRemoteEpochSec;
    boolean samePidPostFloorRecorded;
    long samePidPostFloorEpochMs = Long.MIN_VALUE;
    long samePidPostFloorMonoMs = -1L;
    long firstPostClockMs = Long.MIN_VALUE;

    FreshnessTracker(RobotHeartbeatGuard.HeartbeatSample preSample, long preRestartClockMs) {
      HeartbeatStatus preHb = preSample != null ? preSample.status() : null;
      this.hadPreValid = preHb != null && preHb.valid() && preHb.heartbeat() != null;
      this.preEpochMs = hadPreValid ? preHb.epochMs() : Long.MIN_VALUE;
      this.preMonoMs = hadPreValid ? preHb.heartbeat().monoMs() : -1L;
      this.prePid =
          (preSample != null && preSample.heartbeatPid() > 0L) ? preSample.heartbeatPid() : -1L;
      this.preJvmStart =
          (preSample != null && preSample.jvmStartTicks() != null) ? preSample.jvmStartTicks() : "";
      this.preRestartClockMs = preRestartClockMs;
      this.preRestartRemoteEpochSec =
          (preSample != null && preSample.remoteEpochSec() > 0L) ? preSample.remoteEpochSec() : -1L;
    }

    FreshnessTracker(boolean hadPreValid, long prePid, long preEpochMs, long preMonoMs) {
      this(hadPreValid, prePid, preEpochMs, preMonoMs, "", -1L);
    }

    FreshnessTracker(
        boolean hadPreValid,
        long prePid,
        long preEpochMs,
        long preMonoMs,
        String preJvmStart,
        long preRestartRemoteEpochSec) {
      this.hadPreValid = hadPreValid;
      this.prePid = prePid;
      this.preEpochMs = preEpochMs;
      this.preMonoMs = preMonoMs;
      this.preJvmStart = preJvmStart != null ? preJvmStart : "";
      this.preRestartClockMs = Long.MIN_VALUE;
      this.preRestartRemoteEpochSec = preRestartRemoteEpochSec;
    }

    /** Returns {@code null} when {@code sample} proves a new, live, fresh DISABLED JVM. */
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
      long curPid = sample.heartbeatPid();
      if (prePid > 0L) {
        if (curPid <= 0L) {
          return "waiting for robot JVM PID after restart";
        }
        if (curPid != prePid) {
          return null;
        }
        String curStart = sample.jvmStartTicks() != null ? sample.jvmStartTicks() : "";
        if (!preJvmStart.isEmpty() && !curStart.isEmpty() && !preJvmStart.equals(curStart)) {
          return null;
        }
        return "old robot JVM PID "
            + prePid
            + " is still running (waiting for new program instance)";
      }
      if (!hadPreValid) {
        return null;
      }
      long curMonoMs = hb.heartbeat().monoMs();
      boolean advancedPastPre =
          hb.epochMs() > preEpochMs
              || (preMonoMs >= 0L && curMonoMs >= 0L && curMonoMs != preMonoMs);
      if (!requireTwoPollFloor) {
        return advancedPastPre ? null : "waiting for heartbeat to advance after restart";
      }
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
    return verifyOnceWithBaseline(robot, expected, hadPreValid, prePid, preEpochMs, preMonoMs, -1L);
  }

  static VerificationResult verifyOnceWithBaseline(
      RobotFileOps robot,
      Expectation expected,
      boolean hadPreValid,
      long prePid,
      long preEpochMs,
      long preMonoMs,
      long preRestartRemoteEpochSec) {
    FreshnessTracker tracker =
        new FreshnessTracker(
            hadPreValid, prePid, preEpochMs, preMonoMs, "", preRestartRemoteEpochSec);
    return verifyLoop(robot, expected, 0L, DEFAULT_POLL_INTERVAL_MS, tracker, false);
  }

  /**
   * Reads {@code logs/run-meta.json} and USB {@code /U/logs/run-meta.json}, returning the existing
   * file with the newer modification time (matching {@code LogFileManager.resolveLogPath}).
   */
  static RobotFileOps.RemoteFileWithMtime readNewestRunMeta(RobotFileOps robot) throws IOException {
    RobotFileOps.RemoteFileWithMtime internal =
        robot.readRemoteFileWithMtime("logs/" + FluxContracts.RUN_META_FILENAME);
    RobotFileOps.RemoteFileWithMtime usb =
        robot.readRemoteFileWithMtime("/U/logs/" + FluxContracts.RUN_META_FILENAME);
    if (usb.exists() && (!internal.exists() || usb.mtimeEpochSec() > internal.mtimeEpochSec())) {
      return usb;
    }
    return internal;
  }

  /**
   * Verifies robot-written {@code run-meta.json} (written at boot by the robot JVM when config is
   * valid) against expected build, settings, channel, and robot ID. Returns {@code null} on match.
   */
  static String verifyBootRunMeta(
      RobotFileOps robot, Expectation exp, long preRestartRemoteEpochSec) throws IOException {
    if (!hasExpectation(exp)) {
      return null;
    }
    return verifyBootRunMetaFromFile(readNewestRunMeta(robot), exp, preRestartRemoteEpochSec);
  }

  private static boolean hasExpectation(Expectation exp) {
    return exp != null
        && (nonBlank(exp.gitSha())
            || nonBlank(exp.configSha())
            || nonBlank(exp.channel())
            || nonBlank(exp.preset())
            || (nonBlank(exp.robotId()) && FluxContracts.isKnownRobotId(exp.robotId())));
  }

  static String verifyBootRunMetaFromFile(
      RobotFileOps.RemoteFileWithMtime rf, Expectation exp, long preRestartRemoteEpochSec) {
    if (!hasExpectation(exp)) {
      return null;
    }
    if (!rf.exists() || rf.content() == null || rf.content().isBlank()) {
      return "robot boot metadata (logs/run-meta.json) is absent";
    }
    if (preRestartRemoteEpochSec > 0L
        && rf.mtimeEpochSec() > 0L
        && rf.mtimeEpochSec() < preRestartRemoteEpochSec - 1L) {
      return "robot boot metadata (logs/run-meta.json) predates restart";
    }
    Map<String, String> meta;
    try {
      meta = FluxJson.parseFlatObject(rf.content());
    } catch (IllegalArgumentException malformed) {
      return "robot boot metadata (logs/run-meta.json) is corrupt";
    }
    if (meta.isEmpty()) {
      return "robot boot metadata (logs/run-meta.json) is empty";
    }
    List<String> errs = new ArrayList<>();
    String src = FluxJson.optionalString(meta, "source", "").trim();
    if (!src.isEmpty() && !FluxContracts.SOURCE_ROBOT.equalsIgnoreCase(src)) {
      errs.add("run-meta source is '" + src + "' (expected robot)");
    }
    if (nonBlank(exp.robotId()) && FluxContracts.isKnownRobotId(exp.robotId())) {
      String obsRobot = FluxJson.optionalString(meta, "robotId", "").trim();
      if (!exp.robotId().equalsIgnoreCase(obsRobot)) {
        errs.add("run-meta robotId is '" + obsRobot + "' (expected " + exp.robotId() + ")");
      }
    }
    if (nonBlank(exp.gitSha())) {
      String obsGit = FluxJson.optionalString(meta, "gitSha", "").trim();
      if (!exp.gitSha().equalsIgnoreCase(obsGit)) {
        errs.add("run-meta gitSha is '" + obsGit + "' (expected " + exp.gitSha() + ")");
      }
    }
    if (nonBlank(exp.configSha())) {
      String obsCfg = FluxJson.optionalString(meta, FluxContracts.CONFIG_SHA256_KEY, "").trim();
      if (!exp.configSha().equalsIgnoreCase(obsCfg)) {
        errs.add("run-meta configSha256 is '" + obsCfg + "' (expected " + exp.configSha() + ")");
      }
    }
    // Robot.java resolves run-meta configChannel from active-profile.txt / FluxFig.Mode (defaulting
    // to STABLE in PRODUCTION), never from deploy-stamp.json, so EXPERIMENTAL package deploys still
    // report configChannel=STABLE here (the package channel itself is verified via deploy-stamp).
    boolean checkConfigChannel =
        nonBlank(exp.channel())
            && ("STABLE".equalsIgnoreCase(exp.channel())
                || nonBlank(exp.preset())
                || exp.mode() != null);
    if (checkConfigChannel) {
      String obsCh = FluxJson.optionalString(meta, "configChannel", "").trim();
      if (!exp.channel().equalsIgnoreCase(obsCh)) {
        errs.add("run-meta configChannel is '" + obsCh + "' (expected " + exp.channel() + ")");
      }
    }
    if (nonBlank(exp.preset())) {
      String obsPreset = FluxJson.optionalString(meta, "configPreset", "").trim();
      if (!exp.preset().equalsIgnoreCase(obsPreset)) {
        errs.add("run-meta configPreset is '" + obsPreset + "' (expected " + exp.preset() + ")");
      }
    }
    return errs.isEmpty() ? null : String.join("; ", errs);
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

          if (exp.requireRunMeta() && hbHealthy) {
            String metaErr = verifyBootRunMeta(ops, exp, tracker.preRestartRemoteEpochSec);
            if (metaErr != null) {
              mismatches.add(metaErr);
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
