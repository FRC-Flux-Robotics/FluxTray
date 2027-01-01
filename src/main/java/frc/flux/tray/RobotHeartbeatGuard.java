package frc.flux.tray;

import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.RobotStateHeartbeat;
import java.io.IOException;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Single canonical robot-side heartbeat lockout guard shared across live SSH and test transports.
 * Reads {@link FluxContracts#ROBOT_STATE_HEARTBEAT_REMOTE_PATH} alongside remote clock and JVM
 * process status, evaluates fail-closed lockout rules, and generates the BusyBox-safe inline shell
 * guard executed immediately before remote mutations.
 */
final class RobotHeartbeatGuard {

  static final long HEARTBEAT_MAX_AGE_MS = 5_000L;
  static final long HEARTBEAT_MAX_AGE_SEC = 5L;
  static final int LOCKOUT_EXIT_CODE = 42;

  private static final String PROC_JAVA_RUNNING_SNIPPET =
      "_jvm=0; for _c in /proc/[0-9]*/comm; do [ -r \"$_c\" ] && "
          + "case \"$(cat \"$_c\" 2>/dev/null)\" in java*) _jvm=1; break;; esac; done";

  private static final String PROC_JAVA_INFO_SNIPPET =
      "_jvm=0; _jpid=-1; _jstart=''; for _c in /proc/[0-9]*/comm; do [ -r \"$_c\" ] && "
          + "case \"$(cat \"$_c\" 2>/dev/null)\" in java*) _jvm=1; _d=${_c%/comm}; "
          + "_jpid=${_d#/proc/}; _stf=$(cat \"$_d/stat\" 2>/dev/null || true); "
          + "_stf=${_stf##*) }; _jstart=$(printf '%s' \"$_stf\" | awk '{print $20}' 2>/dev/null"
          + " || true); break;; esac; done";

  @FunctionalInterface
  interface CheckedCommandRunner {
    String run(String remoteCommand) throws IOException;
  }

  record HeartbeatSample(
      boolean present,
      long remoteEpochSec,
      HeartbeatStatus status,
      boolean robotJvmRunning,
      long heartbeatPid,
      String jvmStartTicks) {
    HeartbeatSample(
        boolean present,
        long remoteEpochSec,
        HeartbeatStatus status,
        boolean robotJvmRunning,
        long heartbeatPid) {
      this(present, remoteEpochSec, status, robotJvmRunning, heartbeatPid, "");
    }
  }

  private final RobotSafetyLockout lockout;
  private final LongSupplier clockMs;
  private final boolean allowMissingHeartbeat;
  private final boolean recoveryRestore;
  private final boolean requireLiveSignal;
  private final String heartbeatFilePath;
  private final CheckedCommandRunner commandRunner;

  RobotHeartbeatGuard(
      RobotSafetyLockout lockout,
      LongSupplier clockMs,
      boolean allowMissingHeartbeat,
      String heartbeatFilePath,
      CheckedCommandRunner commandRunner) {
    this(lockout, clockMs, allowMissingHeartbeat, false, false, heartbeatFilePath, commandRunner);
  }

  private RobotHeartbeatGuard(
      RobotSafetyLockout lockout,
      LongSupplier clockMs,
      boolean allowMissingHeartbeat,
      boolean recoveryRestore,
      boolean requireLiveSignal,
      String heartbeatFilePath,
      CheckedCommandRunner commandRunner) {
    this.lockout = lockout;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.allowMissingHeartbeat = allowMissingHeartbeat;
    this.recoveryRestore = recoveryRestore;
    this.requireLiveSignal = requireLiveSignal;
    this.heartbeatFilePath =
        (heartbeatFilePath != null && !heartbeatFilePath.isBlank())
            ? heartbeatFilePath
            : FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH;
    this.commandRunner = Objects.requireNonNull(commandRunner, "commandRunner must not be null");
  }

  boolean isAllowMissingHeartbeat() {
    return allowMissingHeartbeat;
  }

  boolean isRecoveryRestore() {
    return recoveryRestore;
  }

  boolean isRequireLiveSignal() {
    return requireLiveSignal;
  }

  RobotHeartbeatGuard withRecoveryRestore() {
    return recoveryRestore && !requireLiveSignal
        ? this
        : new RobotHeartbeatGuard(
            lockout, clockMs, allowMissingHeartbeat, true, false, heartbeatFilePath, commandRunner);
  }

  /**
   * Returns a strict guard requiring a present, valid, fresh {@code DISABLED} heartbeat from a
   * running robot JVM (used by Initialize/Repair when blank-controller mentor commissioning is not
   * enabled).
   */
  RobotHeartbeatGuard withStrictLiveSignal() {
    return requireLiveSignal && !recoveryRestore && !allowMissingHeartbeat
        ? this
        : new RobotHeartbeatGuard(
            lockout, clockMs, false, false, true, heartbeatFilePath, commandRunner);
  }

  LongSupplier clockMs() {
    return clockMs;
  }

  String heartbeatFilePath() {
    return heartbeatFilePath;
  }

  HeartbeatStatus readStatus() throws IOException {
    return readSample().status();
  }

  void assertDisabledForTransfer(String operationName) throws IOException {
    if (lockout != null) {
      lockout.assertSafeForTransfer(operationName);
    }
    HeartbeatSample sample = readSample();
    if (!sample.present()) {
      if (!requireLiveSignal
          && (allowMissingHeartbeat || recoveryRestore || !sample.robotJvmRunning())) {
        return;
      }
      throw new IllegalStateException(
          "LOCKOUT ["
              + heartbeatFilePath
              + "]: "
              + (requireLiveSignal
                  ? "No live robot safety heartbeat (blank or stopped controller requires separate"
                      + " mentor commissioning, not a student override)"
                  : "Heartbeat file is ABSENT while robot JVM is running (fail-closed; pass"
                      + " --allow-missing-heartbeat only for initial bootstrap)")
              + "; blocked "
              + operationName);
    }
    HeartbeatStatus status = sample.status();
    if (!status.valid()) {
      if (!requireLiveSignal && (recoveryRestore || !sample.robotJvmRunning())) {
        return;
      }
      throw new IllegalStateException(
          "LOCKOUT ["
              + heartbeatFilePath
              + "]: Heartbeat file is CORRUPT ("
              + status.parseError()
              + "); blocked "
              + operationName);
    }
    if (status.enabled() || status.fmsAttached()) {
      if (!requireLiveSignal
          && !sample.robotJvmRunning()
          && sample.remoteEpochSec() > 0L
          && status.isStale(sample.remoteEpochSec() * 1_000L, HEARTBEAT_MAX_AGE_MS)) {
        return;
      }
      if (lockout != null) {
        lockout.updateState(status.enabled(), status.fmsAttached(), clockMs.getAsLong());
      }
      String reason = status.fmsAttached() ? "FMS-attached" : "ENABLED";
      throw new IllegalStateException(
          "LOCKOUT [" + heartbeatFilePath + "]: Robot is " + reason + "; blocked " + operationName);
    }
    if (sample.remoteEpochSec() <= 0L) {
      if (!requireLiveSignal && recoveryRestore) {
        return;
      }
      throw new IllegalStateException(
          "LOCKOUT ["
              + heartbeatFilePath
              + "]: Unable to read remote clock for staleness check; blocked "
              + operationName);
    }
    long remoteNowMs = sample.remoteEpochSec() * 1_000L;
    if (status.isStale(remoteNowMs, HEARTBEAT_MAX_AGE_MS)) {
      if (!requireLiveSignal && (recoveryRestore || !sample.robotJvmRunning())) {
        return;
      }
      long ageMs = remoteNowMs - status.epochMs();
      throw new IllegalStateException(
          "LOCKOUT ["
              + heartbeatFilePath
              + "]: Heartbeat is STALE (age="
              + ageMs
              + " ms, max="
              + HEARTBEAT_MAX_AGE_MS
              + " ms); blocked "
              + operationName);
    }
    if (requireLiveSignal && !sample.robotJvmRunning()) {
      throw new IllegalStateException(
          "LOCKOUT ["
              + heartbeatFilePath
              + "]: Robot program is not running (no live safety signal; blank or stopped"
              + " controller requires separate mentor commissioning); blocked "
              + operationName);
    }
  }

  /**
   * Builds a BusyBox-safe POSIX shell guard checking the robot heartbeat atomically right before a
   * remote mutation. Uses {@code ${_ep%???}} to avoid 32-bit shell overflow on ARMv7 roboRIO 2.0.
   */
  String buildInlineShellGuard() {
    String quotedHb = RobotFileOps.shQuote(heartbeatFilePath);
    String verifyBody =
        "_st=''; _en=''; _fm=''; _ep=''; "
            + "while IFS='=' read -r _k _v || [ -n \"$_k\" ]; do "
            + "case \"$_k\" in "
            + "STATE) _st=\"$_v\";; "
            + "ENABLED) _en=\"$_v\";; "
            + "FMS) _fm=\"$_v\";; "
            + "EPOCH_MS) _ep=\"$_v\";; "
            + "esac; done < "
            + quotedHb
            + "; "
            + "_hb_valid=1; _hb_stale=0; "
            + "case \"$_ep\" in ''|0*|*[!0-9]*) _hb_valid=0 ;; esac; "
            + "if [ \"$_hb_valid\" -eq 1 ]; then "
            + "_hb=${_ep%???}; [ -n \"$_hb\" ] || _hb=0; _now=$(date +%s); _age=$((_now - _hb)); "
            + "if [ \"$_age\" -gt "
            + HEARTBEAT_MAX_AGE_SEC
            + " ] || [ \"$_age\" -lt -"
            + HEARTBEAT_MAX_AGE_SEC
            + " ]; then _hb_stale=1; fi; "
            + "fi; "
            + "if [ \"$_hb_valid\" -eq 0 ]; then "
            + PROC_JAVA_RUNNING_SNIPPET
            + "; [ \"$_jvm\" -eq 0 ] || { echo 'LOCKOUT: corrupt EPOCH_MS' >&2; exit "
            + LOCKOUT_EXIT_CODE
            + "; }; "
            + "elif [ \"$_hb_stale\" -eq 1 ]; then "
            + PROC_JAVA_RUNNING_SNIPPET
            + "; [ \"$_jvm\" -eq 0 ] || { echo \"LOCKOUT: stale heartbeat age=${_age}s\" >&2; exit "
            + LOCKOUT_EXIT_CODE
            + "; }; "
            + "else "
            + "[ \"$_st\" = 'DISABLED' ] && [ \"$_en\" = 'false' ] && [ \"$_fm\" = 'false' ] "
            + "|| { echo \"LOCKOUT: state=$_st enabled=$_en fms=$_fm\" >&2; exit "
            + LOCKOUT_EXIT_CODE
            + "; }; "
            + "fi";
    if (recoveryRestore) {
      String recoveryVerifyBody =
          "_st=''; _en=''; _fm=''; _ep=''; "
              + "while IFS='=' read -r _k _v || [ -n \"$_k\" ]; do "
              + "case \"$_k\" in "
              + "STATE) _st=\"$_v\";; "
              + "ENABLED) _en=\"$_v\";; "
              + "FMS) _fm=\"$_v\";; "
              + "EPOCH_MS) _ep=\"$_v\";; "
              + "esac; done < "
              + quotedHb
              + "; "
              + "_hb_valid=1; _hb_stale=0; "
              + "case \"$_ep\" in ''|0*|*[!0-9]*) _hb_valid=0 ;; esac; "
              + "if [ \"$_hb_valid\" -eq 1 ]; then "
              + "_hb=${_ep%???}; [ -n \"$_hb\" ] || _hb=0; _now=$(date +%s); _age=$((_now - _hb)); "
              + "if [ \"$_age\" -gt "
              + HEARTBEAT_MAX_AGE_SEC
              + " ] || [ \"$_age\" -lt -"
              + HEARTBEAT_MAX_AGE_SEC
              + " ]; then _hb_stale=1; fi; "
              + "fi; "
              + "if [ \"$_hb_valid\" -eq 0 ]; then "
              + "true; "
              + "elif [ \"$_hb_stale\" -eq 1 ]; then "
              + "if [ \"$_st\" = 'DISABLED' ] && [ \"$_en\" = 'false' ] && [ \"$_fm\" = 'false'"
              + " ]; then true; else "
              + PROC_JAVA_RUNNING_SNIPPET
              + "; [ \"$_jvm\" -eq 0 ] || { echo \"LOCKOUT: stale non-disabled heartbeat"
              + " state=$_st enabled=$_en fms=$_fm\" >&2; exit "
              + LOCKOUT_EXIT_CODE
              + "; }; fi; "
              + "else "
              + "[ \"$_st\" = 'DISABLED' ] && [ \"$_en\" = 'false' ] && [ \"$_fm\" = 'false' ] "
              + "|| { echo \"LOCKOUT: state=$_st enabled=$_en fms=$_fm\" >&2; exit "
              + LOCKOUT_EXIT_CODE
              + "; }; "
              + "fi";
      return "( if [ -f " + quotedHb + " ]; then " + recoveryVerifyBody + "; fi )";
    }
    if (requireLiveSignal) {
      String strictBody =
          "_st=''; _en=''; _fm=''; _ep=''; "
              + "while IFS='=' read -r _k _v || [ -n \"$_k\" ]; do "
              + "case \"$_k\" in "
              + "STATE) _st=\"$_v\";; "
              + "ENABLED) _en=\"$_v\";; "
              + "FMS) _fm=\"$_v\";; "
              + "EPOCH_MS) _ep=\"$_v\";; "
              + "esac; done < "
              + quotedHb
              + "; "
              + "case \"$_ep\" in ''|0*|*[!0-9]*) echo 'LOCKOUT: corrupt EPOCH_MS' >&2; exit "
              + LOCKOUT_EXIT_CODE
              + " ;; esac; "
              + "_hb=${_ep%???}; [ -n \"$_hb\" ] || _hb=0; _now=$(date +%s); _age=$((_now - _hb)); "
              + "if [ \"$_age\" -gt "
              + HEARTBEAT_MAX_AGE_SEC
              + " ] || [ \"$_age\" -lt -"
              + HEARTBEAT_MAX_AGE_SEC
              + " ]; then echo \"LOCKOUT: stale heartbeat age=${_age}s\" >&2; exit "
              + LOCKOUT_EXIT_CODE
              + "; fi; "
              + "[ \"$_st\" = 'DISABLED' ] && [ \"$_en\" = 'false' ] && [ \"$_fm\" = 'false' ] "
              + "|| { echo \"LOCKOUT: state=$_st enabled=$_en fms=$_fm\" >&2; exit "
              + LOCKOUT_EXIT_CODE
              + "; }";
      return "( [ -f "
          + quotedHb
          + " ] || { echo 'LOCKOUT: heartbeat file absent' >&2; exit "
          + LOCKOUT_EXIT_CODE
          + "; }; "
          + PROC_JAVA_RUNNING_SNIPPET
          + "; [ \"$_jvm\" -eq 1 ] || { echo 'LOCKOUT: robot JVM not running' >&2; exit "
          + LOCKOUT_EXIT_CODE
          + "; }; "
          + strictBody
          + " )";
    }
    if (allowMissingHeartbeat) {
      return "( if [ -f " + quotedHb + " ]; then " + verifyBody + "; fi )";
    }
    return "( if [ ! -f "
        + quotedHb
        + " ]; then "
        + PROC_JAVA_RUNNING_SNIPPET
        + "; [ \"$_jvm\" -eq 0 ] || { echo 'LOCKOUT: heartbeat file absent' >&2; exit "
        + LOCKOUT_EXIT_CODE
        + "; }; "
        + "else "
        + verifyBody
        + "; fi )";
  }

  HeartbeatSample readSample() throws IOException {
    return parseSampleOutput(commandRunner.run(buildReadSampleCommand(heartbeatFilePath)));
  }

  static String buildReadSampleCommand(String hbPath) {
    String quotedHb = RobotFileOps.shQuote(hbPath);
    return "printf 'REMOTE_EPOCH_SEC=%s\\n' \"$(date +%s)\" && "
        + PROC_JAVA_INFO_SNIPPET
        + "; printf 'ROBOT_JVM_RUNNING=%s\\nROBOT_JVM_PID=%s\\nROBOT_JVM_START=%s\\n'"
        + " \"$_jvm\" \"$_jpid\" \"$_jstart\" && "
        + "if [ -f "
        + quotedHb
        + " ]; then printf 'HEARTBEAT_PRESENT=1\\n'; cat "
        + quotedHb
        + "; "
        + "else printf 'HEARTBEAT_PRESENT=0\\n'; fi";
  }

  static HeartbeatSample parseSampleOutput(String out) throws IOException {
    long remoteEpochSec = -1L;
    boolean sawHeartbeatMarker = false;
    boolean present = false;
    boolean robotJvmRunning = true;
    long heartbeatPid = -1L;
    long robotJvmPid = -1L;
    String jvmStartTicks = "";
    StringBuilder body = new StringBuilder();
    for (String line : out.split("\\R")) {
      if (line.startsWith("REMOTE_EPOCH_SEC=")) {
        remoteEpochSec =
            RemoteDiagnosticsParser.parseLongSafe(
                line.substring("REMOTE_EPOCH_SEC=".length()), -1L);
      } else if (line.startsWith("ROBOT_JVM_RUNNING=")) {
        robotJvmRunning = !"0".equals(line.substring("ROBOT_JVM_RUNNING=".length()).trim());
      } else if (line.startsWith("ROBOT_JVM_PID=")) {
        robotJvmPid =
            RemoteDiagnosticsParser.parseLongSafe(line.substring("ROBOT_JVM_PID=".length()), -1L);
      } else if (line.startsWith("ROBOT_JVM_START=")) {
        String rawStart = line.substring("ROBOT_JVM_START=".length()).trim();
        jvmStartTicks = rawStart.matches("[0-9]+") ? rawStart : "";
      } else if (line.startsWith("HEARTBEAT_PRESENT=")) {
        sawHeartbeatMarker = true;
        present = "1".equals(line.substring("HEARTBEAT_PRESENT=".length()).trim());
      } else {
        if (line.startsWith("PID=")) {
          heartbeatPid = RemoteDiagnosticsParser.parseLongSafe(line.substring(4), -1L);
        }
        body.append(line).append('\n');
      }
    }
    if (!sawHeartbeatMarker) {
      String snippet = out.trim().replaceAll("\\s+", " ");
      if (snippet.length() > 160) {
        snippet = snippet.substring(0, 160) + "...";
      }
      throw new IOException(
          "Heartbeat probe returned unexpected output (missing HEARTBEAT_PRESENT marker): '"
              + snippet
              + "'");
    }
    long fallbackPid = (robotJvmRunning && robotJvmPid > 0L) ? robotJvmPid : -1L;
    if (!present) {
      return new HeartbeatSample(
          false,
          remoteEpochSec,
          HeartbeatStatus.absent(),
          robotJvmRunning,
          fallbackPid,
          jvmStartTicks);
    }
    try {
      RobotStateHeartbeat parsed = RobotStateHeartbeat.parse(body.toString());
      long effectivePid = heartbeatPid > 0L ? heartbeatPid : fallbackPid;
      String startForPid =
          (heartbeatPid > 0L && robotJvmPid > 0L && heartbeatPid != robotJvmPid)
              ? ""
              : jvmStartTicks;
      return new HeartbeatSample(
          true,
          remoteEpochSec,
          HeartbeatStatus.valid(parsed),
          robotJvmRunning,
          effectivePid,
          startForPid);
    } catch (IllegalArgumentException corrupt) {
      return new HeartbeatSample(
          true,
          remoteEpochSec,
          HeartbeatStatus.corrupt(corrupt.getMessage()),
          robotJvmRunning,
          fallbackPid,
          jvmStartTicks);
    }
  }
}
