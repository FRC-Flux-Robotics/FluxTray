package frc.flux.tray;

import frc.flux.tray.PackageDeployer.CodeGeneration;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.flux.tray.RobotFileOps.IdentityResolution;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Persistent headless state store and target-verification guard for guided robot setup and
 * controller replacement ({@code TRAY-UX-08}).
 *
 * <p>Stores the last verified step atomically under {@code <stateDir>/setup-session.json} so
 * closing FluxTray or cancelling mid-setup preserves progress and explains the auto-deploy pause
 * state. Strictly headless (zero AWT/Swing imports).
 */
public final class RobotSetupStateStore {

  public static final String SESSION_FILE_NAME = "setup-session.json";
  public static final String SETUP_HISTORY_DIR_NAME = "setup-history";
  public static final String VERIFIED_BASELINES_DIR_NAME = "verified-baselines";
  public static final String HARDWARE_CLEARANCE_DIR_NAME = "hardware-clearance";
  public static final String OPEN_SETUP_REQUEST_FILE = "open-setup.request";
  public static final String OPEN_SETUP_ACK_FILE = "open-setup.ack";
  public static final String ENABLE_NOTICE = "Robot setup verified is not permission to enable.";
  public static final String RUN_GET_READY_NOTICE =
      "Run Get Ready before starting pre-drive checks.";
  private static final DateTimeFormatter ARCHIVE_TS_FMT =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);

  /**
   * Registered physical controller hex serials mapped to canonical fleet robot IDs (mirrors {@code
   * Flux-RoboRIO-2027} {@code RobotIdentity.HARDWARE_SERIAL_MAP}; normalized uppercase hex without
   * {@code 0x}).
   */
  public static final Map<String, String> REGISTERED_HARDWARE_SERIALS =
      Map.of("025CDDCC", "CHASSIS_3");

  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT)
          .withZone(ZoneOffset.UTC);

  /** Whether guided setup must install & verify a clean STABLE package or only identity/SSH. */
  public enum SetupMode {
    FULL_STABLE,
    IDENTITY_ONLY
  }

  /** Ordered setup milestones; {@link #advanceVerifiedStep} never regresses for the same target. */
  public enum SetupStep {
    NOT_STARTED("Not started"),
    TARGET_CONFIRMED("Target and STABLE package confirmed"),
    SSH_KEY_VERIFIED("SSH key verified"),
    IDENTITY_WRITTEN("Robot identity written"),
    RESTARTED("Robot code restarted"),
    STABLE_SEEDED("STABLE package seeded"),
    HEARTBEAT_VERIFIED("Heartbeat verified (setup complete)");

    private final String label;

    SetupStep(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    public static SetupStep parseOrDefault(String raw, SetupStep fallback) {
      if (raw == null || raw.isBlank()) {
        return fallback;
      }
      try {
        return SetupStep.valueOf(raw.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException ignored) {
        return fallback;
      }
    }
  }

  /** Lifecycle status of the guided setup session. */
  public enum SessionStatus {
    IDLE,
    IN_PROGRESS,
    PAUSED_CANCELLED,
    INTERRUPTED,
    BLOCKED_WRONG_TARGET,
    FAILED,
    COMPLETE_UNVERIFIED,
    IDENTITY_ONLY_COMPLETE,
    COMPLETE;

    public String displayLabel() {
      return switch (this) {
        case COMPLETE -> "Robot setup verified";
        case IDENTITY_ONLY_COMPLETE -> "Identity only";
        case COMPLETE_UNVERIFIED -> PostRestartVerifier.UNVERIFIED_PREFIX;
        case BLOCKED_WRONG_TARGET, FAILED -> "Robot check blocked";
        case INTERRUPTED -> "Interrupted (last verified step preserved)";
        case PAUSED_CANCELLED -> "Paused / cancelled";
        case IN_PROGRESS -> "In progress";
        case IDLE -> "Not started";
      };
    }

    public static SessionStatus parseOrDefault(String raw, SessionStatus fallback) {
      if (raw == null || raw.isBlank()) {
        return fallback;
      }
      try {
        return SessionStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException ignored) {
        return fallback;
      }
    }
  }

  /** Outcome of comparing the user's physical robot label and package against the live target. */
  public enum TargetMatchVerdict {
    MATCH,
    UNIDENTIFIED_VIRGIN,
    UNREACHABLE_NEEDS_SSH,
    MISMATCH_ROBOT_ID,
    MISMATCH_CONFLICTING_IDENTITY,
    MISMATCH_HARDWARE_SERIAL,
    MISMATCH_PLATFORM,
    MISMATCH_PACKAGE_PLATFORM,
    MISSING_STABLE_PACKAGE,
    MISMATCH_PACKAGE_CHANNEL,
    BLOCKED_OTHER_LAPTOP,
    BLOCKED_DRIVING,
    INVALID_INPUT
  }

  /** Request sent from the Windows launcher/helper asking FluxTray to open the setup wizard. */
  public record SetupRequest(
      String requestId, String attemptId, String robotId, String host, long createdAtEpochMs) {

    public SetupRequest {
      requestId = safe(requestId);
      attemptId = AttemptJournal.isSafeAttemptId(attemptId) ? attemptId.trim() : "";
      robotId = safe(robotId);
      host = safe(host);
    }

    public String formatKeyValues() {
      return "REQUEST_ID="
          + requestId
          + "\nATTEMPT_ID="
          + attemptId
          + "\nROBOT_ID="
          + robotId
          + "\nHOST="
          + host
          + "\nCREATED_EPOCH_MS="
          + createdAtEpochMs
          + "\n";
    }

    public static SetupRequest parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return new SetupRequest("", "", "", "", 0L);
      }
      Map<String, String> kv = new LinkedHashMap<>();
      String firstNonBlank = "";
      for (String line : raw.split("\\R")) {
        String t = line.trim();
        if (t.isEmpty()) {
          continue;
        }
        if (firstNonBlank.isEmpty()) {
          firstNonBlank = t;
        }
        int eq = t.indexOf('=');
        if (eq > 0) {
          kv.put(t.substring(0, eq).trim().toUpperCase(Locale.ROOT), t.substring(eq + 1).trim());
        }
      }
      if (kv.isEmpty()) {
        return new SetupRequest("", "", firstNonBlank, "", 0L);
      }
      long created = 0L;
      try {
        created = Long.parseLong(kv.getOrDefault("CREATED_EPOCH_MS", "0"));
      } catch (NumberFormatException ignored) {
      }
      return new SetupRequest(
          kv.getOrDefault("REQUEST_ID", ""),
          kv.getOrDefault("ATTEMPT_ID", ""),
          kv.getOrDefault("ROBOT_ID", ""),
          kv.getOrDefault("HOST", ""),
          created);
    }
  }

  /** Acknowledgement written by FluxTray only after handling a specific {@link SetupRequest}. */
  public record SetupAck(
      String requestId,
      String attemptId,
      String status,
      long pid,
      long timestampEpochMs,
      String detail) {

    public SetupAck {
      requestId = safe(requestId);
      attemptId = AttemptJournal.isSafeAttemptId(attemptId) ? attemptId.trim() : "";
      status = safe(status).toUpperCase(Locale.ROOT);
      detail = sanitize(detail);
    }

    public boolean isOpenedFor(String expectedRequestId) {
      return expectedRequestId != null
          && !expectedRequestId.isBlank()
          && expectedRequestId.trim().equals(requestId)
          && "OPENED".equals(status);
    }

    public String formatKeyValues() {
      return "REQUEST_ID="
          + requestId
          + "\nATTEMPT_ID="
          + attemptId
          + "\nSTATUS="
          + status
          + "\nPID="
          + pid
          + "\nTIMESTAMP_EPOCH_MS="
          + timestampEpochMs
          + "\nDETAIL="
          + detail
          + "\n";
    }

    public static SetupAck parse(String raw) {
      Map<String, String> kv = new LinkedHashMap<>();
      if (raw != null) {
        for (String line : raw.split("\\R")) {
          String t = line.trim();
          int eq = t.indexOf('=');
          if (eq > 0) {
            kv.put(t.substring(0, eq).trim().toUpperCase(Locale.ROOT), t.substring(eq + 1).trim());
          }
        }
      }
      long pid = 0L;
      long ts = 0L;
      try {
        pid = Long.parseLong(kv.getOrDefault("PID", "0"));
      } catch (NumberFormatException ignored) {
      }
      try {
        ts = Long.parseLong(kv.getOrDefault("TIMESTAMP_EPOCH_MS", "0"));
      } catch (NumberFormatException ignored) {
      }
      return new SetupAck(
          kv.getOrDefault("REQUEST_ID", ""),
          kv.getOrDefault("ATTEMPT_ID", ""),
          kv.getOrDefault("STATUS", ""),
          pid,
          ts,
          kv.getOrDefault("DETAIL", ""));
    }
  }

  public static void writeSetupRequest(Path stateDir, SetupRequest req) throws IOException {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    Objects.requireNonNull(req, "req must not be null");
    LocalFileSupport.writeStringAtomic(
        stateDir.resolve(OPEN_SETUP_REQUEST_FILE), req.formatKeyValues(), true);
  }

  public static Optional<SetupRequest> consumeSetupRequest(Path stateDir) {
    if (stateDir == null) {
      return Optional.empty();
    }
    Path file = stateDir.resolve(OPEN_SETUP_REQUEST_FILE);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      String raw = Files.readString(file, StandardCharsets.UTF_8);
      Files.deleteIfExists(file);
      return Optional.of(SetupRequest.parse(raw));
    } catch (IOException ex) {
      return Optional.empty();
    }
  }

  public static SetupAck resolveOpenSetupAck(
      String requestId, String attemptId, boolean busy, boolean opened, long pid, long nowMs) {
    if (busy) {
      return new SetupAck(
          requestId,
          attemptId,
          "BUSY",
          pid,
          nowMs,
          "Guided Initialize Robot is busy with an active setup; wait for it to finish and retry.");
    }
    return new SetupAck(
        requestId,
        attemptId,
        opened ? "OPENED" : "FAILED",
        pid,
        nowMs,
        opened
            ? "Guided Initialize Robot window is open (read-only until confirmed)."
            : "Guided Initialize Robot window did not become visible.");
  }

  public static void writeSetupAck(Path stateDir, SetupAck ack) {
    if (stateDir == null || ack == null || ack.requestId().isBlank()) {
      return;
    }
    try {
      LocalFileSupport.writeStringAtomic(
          stateDir.resolve(OPEN_SETUP_ACK_FILE), ack.formatKeyValues(), true);
    } catch (IOException ex) {
      System.err.println(
          "FluxTray ERROR: could not write " + OPEN_SETUP_ACK_FILE + ": " + ex.getMessage());
    }
  }

  public static Optional<SetupAck> readSetupAck(Path stateDir) {
    if (stateDir == null) {
      return Optional.empty();
    }
    Path file = stateDir.resolve(OPEN_SETUP_ACK_FILE);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      return Optional.of(SetupAck.parse(Files.readString(file, StandardCharsets.UTF_8)));
    } catch (IOException ex) {
      return Optional.empty();
    }
  }

  /** Read-only summary of effective config/preset from {@code active-profile.txt} and run-meta. */
  static String readEffectiveConfigSummary(RobotFileOps robot) {
    String rawDir;
    try {
      rawDir = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
    } catch (IOException ex) {
      return "UNKNOWN (active-profile unreadable: " + sanitize(ex.getMessage()) + ")";
    }
    RobotFileOps.RemoteFileWithMtime rf = null;
    try {
      rf = PostRestartVerifier.readNewestRunMeta(robot);
    } catch (IOException ignored) {
    }
    return formatEffectiveConfigSummary(rawDir, rf);
  }

  static String formatEffectiveConfigSummary(RemoteStatusProbe.MetadataSnapshot meta) {
    if (meta == null) {
      return "UNKNOWN (no metadata snapshot)";
    }
    if (meta.activeProfileUnreadable()) {
      return "UNKNOWN (active-profile.txt unreadable)";
    }
    return formatEffectiveConfigSummary(meta.activeProfileRaw(), meta.newestRunMeta());
  }

  static String formatEffectiveConfigSummary(String rawDir, RobotFileOps.RemoteFileWithMtime rf) {
    String directivePart = "";
    try {
      if (rawDir != null && !rawDir.isBlank()) {
        FluxFig.ActiveProfileDirective dir = FluxFig.parseActiveProfileDirective(rawDir);
        String preset =
            (dir.preset() != null && !dir.preset().isBlank())
                ? ConfigSwitcher.formatPlainPresetName(dir.preset()) + " (" + dir.preset() + ")"
                : "default";
        directivePart =
            "channel="
                + dir.channel()
                + ", preset="
                + preset
                + ", mode="
                + dir.mode()
                + (dir.expectedConfigSha256().isBlank()
                    ? ""
                    : ", cfg=" + dir.expectedConfigSha256());
      }
    } catch (IllegalArgumentException ex) {
      return "UNKNOWN (active-profile unreadable: " + sanitize(ex.getMessage()) + ")";
    }
    String metaPart = "";
    try {
      if (rf != null && rf.exists() && rf.content() != null && !rf.content().isBlank()) {
        java.util.Map<String, String> meta = FluxJson.parseFlatObject(rf.content());
        String ch = FluxJson.optionalString(meta, "configChannel", "");
        String pr = FluxJson.optionalString(meta, "configPreset", "");
        String cfg = FluxJson.optionalString(meta, FluxContracts.CONFIG_SHA256_KEY, "");
        if (!ch.isBlank() || !pr.isBlank() || !cfg.isBlank()) {
          String presetLabel =
              pr.isBlank() ? "default" : ConfigSwitcher.formatPlainPresetName(pr) + " (" + pr + ")";
          metaPart =
              "channel="
                  + (ch.isBlank() ? "UNKNOWN" : ch)
                  + ", preset="
                  + presetLabel
                  + (cfg.isBlank() ? "" : ", cfg=" + cfg);
        }
      }
    } catch (IllegalArgumentException ignored) {
    }
    if (!directivePart.isEmpty() && !metaPart.isEmpty()) {
      return directivePart + " [boot run-meta: " + metaPart + "]";
    }
    if (!directivePart.isEmpty()) {
      return directivePart;
    }
    if (!metaPart.isEmpty()) {
      return metaPart + " [default STABLE base]";
    }
    return "UNKNOWN (no active-profile.txt or run-meta.json)";
  }

  /** Read-only result of probing a candidate controller and validating the optional STABLE ZIP. */
  public record TargetProbeResult(
      String intendedRobotId,
      String host,
      String expectedPlatform,
      boolean reachable,
      String detectedRobotId,
      String identityFileRaw,
      String heartbeatSummary,
      boolean heartbeatMissing,
      boolean heartbeatEnabledOrFms,
      String detectedPlatform,
      String hardwareSerial,
      String currentCodeSummary,
      String packageFileName,
      String packageSummary,
      boolean packageValid,
      String packageError,
      TargetMatchVerdict verdict,
      String explanation,
      long checkedAtEpochMs,
      String effectiveConfigSummary,
      String recoveryCopySummary,
      boolean alreadyVerifiedStable) {

    public TargetProbeResult(
        String intendedRobotId,
        String host,
        String expectedPlatform,
        boolean reachable,
        String detectedRobotId,
        String identityFileRaw,
        String heartbeatSummary,
        boolean heartbeatMissing,
        boolean heartbeatEnabledOrFms,
        String detectedPlatform,
        String hardwareSerial,
        String currentCodeSummary,
        String packageFileName,
        String packageSummary,
        boolean packageValid,
        String packageError,
        TargetMatchVerdict verdict,
        String explanation) {
      this(
          intendedRobotId,
          host,
          expectedPlatform,
          reachable,
          detectedRobotId,
          identityFileRaw,
          heartbeatSummary,
          heartbeatMissing,
          heartbeatEnabledOrFms,
          detectedPlatform,
          hardwareSerial,
          currentCodeSummary,
          packageFileName,
          packageSummary,
          packageValid,
          packageError,
          verdict,
          explanation,
          0L,
          "",
          "",
          false);
    }

    public TargetProbeResult {
      effectiveConfigSummary = safe(effectiveConfigSummary);
      recoveryCopySummary = safe(recoveryCopySummary);
    }

    public boolean allowsProceed() {
      boolean pkgOk = packageFileName == null || packageFileName.isBlank() || packageValid;
      if (!pkgOk) {
        return false;
      }
      return verdict == TargetMatchVerdict.MATCH
          || verdict == TargetMatchVerdict.UNIDENTIFIED_VIRGIN
          || verdict == TargetMatchVerdict.UNREACHABLE_NEEDS_SSH;
    }

    public boolean requiresInteractiveSsh() {
      return verdict == TargetMatchVerdict.UNREACHABLE_NEEDS_SSH;
    }

    /** Plain-English robot mode so {@code DISABLED} is not mistaken for a broken heartbeat. */
    public String plainRobotState() {
      String hb = safe(heartbeatSummary);
      if (hb.startsWith("FMS")) {
        return "Field-connected (FMS — locked)";
      }
      if (hb.startsWith("ENABLED")) {
        return "Enabled (locked — disable first)";
      }
      if (hb.startsWith("DISABLED")) {
        return "Disabled (safe)";
      }
      return "Unknown";
    }

    /** Plain-English heartbeat liveness label separate from robot enable mode. */
    public String plainHeartbeatState() {
      String hb = safe(heartbeatSummary);
      if (hb.startsWith("DISABLED") || hb.startsWith("ENABLED") || hb.startsWith("FMS")) {
        return "Live";
      }
      if (hb.startsWith("Corrupt")) {
        return "Corrupt";
      }
      if (hb.startsWith("Missing")) {
        return "Absent";
      }
      return hb.isBlank() ? "Unknown" : hb;
    }

    public String formatPlainSummary() {
      StringBuilder sb = new StringBuilder(384);
      sb.append("Physical label picked : ").append(intendedRobotId).append('\n');
      sb.append("Target host / platform: ")
          .append(host)
          .append(" (")
          .append(expectedPlatform)
          .append(")\n");
      sb.append("SSH reachability      : ")
          .append(reachable ? "Connected (passwordless SSH)" : "Not reachable without password")
          .append('\n');
      sb.append("Detected robot ID     : ")
          .append(detectedRobotId.isBlank() ? "None / unknown" : detectedRobotId)
          .append('\n');
      sb.append("Detected platform     : ")
          .append(detectedPlatform.isBlank() ? "Not read" : detectedPlatform)
          .append('\n');
      sb.append("Robot state           : ").append(plainRobotState()).append('\n');
      sb.append("Heartbeat             : ").append(plainHeartbeatState()).append('\n');
      if (!hardwareSerial.isBlank()) {
        sb.append("Hardware serial       : ").append(hardwareSerial).append('\n');
      } else if (reachable) {
        sb.append("Hardware serial       : UNKNOWN (unreadable)\n");
      }
      Optional<String> regSerial = registeredSerialForRobot(intendedRobotId);
      sb.append("Registered serial     : ")
          .append(
              regSerial.isPresent()
                  ? regSerial.get() + " (" + intendedRobotId + ")"
                  : "None registered yet for " + intendedRobotId)
          .append('\n');
      if (!currentCodeSummary.isBlank()) {
        sb.append("Running build         : ").append(currentCodeSummary).append('\n');
      }
      if (!effectiveConfigSummary.isBlank()) {
        sb.append("Effective config      : ").append(effectiveConfigSummary).append('\n');
      }
      if (!recoveryCopySummary.isBlank()) {
        sb.append("Recovery copy         : ").append(recoveryCopySummary).append('\n');
      }
      if (alreadyVerifiedStable) {
        sb.append(
            "Already verified      : Yes — unchanged inputs; no reinstall or restart needed\n");
      }
      if (checkedAtEpochMs > 0L) {
        sb.append("Checked at            : ")
            .append(TS_FMT.format(Instant.ofEpochMilli(checkedAtEpochMs)))
            .append('\n');
      }
      if (!packageFileName.isBlank()) {
        sb.append("STABLE package        : ")
            .append(packageFileName)
            .append(" — ")
            .append(packageValid ? packageSummary : "INVALID: " + packageError)
            .append('\n');
      } else if (verdict == TargetMatchVerdict.MISSING_STABLE_PACKAGE) {
        sb.append("STABLE package        : MISSING (required for full initialization)\n");
      } else {
        sb.append("STABLE package        : None selected (identity & SSH key only)\n");
      }
      sb.append("\nVerdict: ").append(verdict).append('\n');
      sb.append(explanation).append('\n');
      sb.append("Note: ").append(ENABLE_NOTICE).append('\n');
      return sb.toString();
    }
  }

  /**
   * Atomic per-laptop and per-robot baseline created only after a successful full read-back
   * verification. Never inferred from an old setup session, wizard launch, or laptop bundle cache.
   */
  public record VerifiedBaseline(
      String laptopId,
      String robotId,
      String hardwareSerial,
      String platform,
      String approvedPackageDigest,
      String approvedPackageName,
      String buildGitSha,
      String effectiveConfigSha,
      String effectiveSettingsSummary,
      String recoveryIdentity,
      long verifiedAtEpochMs) {

    public VerifiedBaseline {
      laptopId = safe(laptopId);
      robotId = safe(robotId).toUpperCase(Locale.ROOT);
      hardwareSerial = normalizeHardwareSerial(hardwareSerial);
      platform = safe(platform);
      approvedPackageDigest = safe(approvedPackageDigest).toLowerCase(Locale.ROOT);
      approvedPackageName = safe(approvedPackageName);
      buildGitSha = safe(buildGitSha);
      effectiveConfigSha = safe(effectiveConfigSha);
      effectiveSettingsSummary = safe(effectiveSettingsSummary);
      recoveryIdentity = safe(recoveryIdentity);
    }

    public boolean isComplete() {
      return !laptopId.isEmpty()
          && !robotId.isEmpty()
          && !hardwareSerial.isEmpty()
          && !platform.isEmpty()
          && !approvedPackageDigest.isEmpty()
          && !approvedPackageName.isEmpty()
          && !buildGitSha.isEmpty()
          && !recoveryIdentity.isEmpty()
          && verifiedAtEpochMs > 0L;
    }
  }

  /**
   * Separate mentor-recorded physical hardware clearance for a controller. Absent or unresolved
   * clearance blocks practice and robot writes; software repair never writes or clears it.
   */
  public record HardwareClearance(
      String robotId,
      String hardwareSerial,
      boolean cleared,
      String status,
      String reason,
      String mentorName,
      long recordedAtEpochMs) {

    public HardwareClearance {
      robotId = safe(robotId).toUpperCase(Locale.ROOT);
      hardwareSerial = normalizeHardwareSerial(hardwareSerial);
      status = safe(status).toUpperCase(Locale.ROOT);
      if (status.isEmpty()) {
        status = cleared ? "CLEARED" : "UNRESOLVED";
      }
      reason = sanitize(reason);
      mentorName = sanitize(mentorName);
    }

    public static HardwareClearance unresolved(String robotId, String reason) {
      return new HardwareClearance(
          robotId,
          "",
          false,
          "UNRESOLVED",
          (reason == null || reason.isBlank())
              ? "No mentor hardware clearance recorded (default hold)."
              : reason,
          "",
          0L);
    }

    public boolean isClearedFor(String expectedRobotId, String observedSerial) {
      if (!cleared
          || !"CLEARED".equals(status)
          || mentorName.isEmpty()
          || recordedAtEpochMs <= 0L) {
        return false;
      }
      String normRobot = safe(expectedRobotId).toUpperCase(Locale.ROOT);
      String normSerial = normalizeHardwareSerial(observedSerial);
      return !normRobot.isEmpty()
          && normRobot.equals(robotId)
          && !normSerial.isEmpty()
          && normSerial.equals(hardwareSerial);
    }
  }

  /**
   * Fail-closed write/restart policy enforced in code by Initialize/Repair. Mentor-only overrides
   * (blank-controller commissioning and unregistered serial replacement) are clamped to {@code
   * false} unless {@code mentorApproved} is also {@code true}.
   */
  public record SetupGuardPolicy(
      boolean mentorApproved,
      boolean allowBlankControllerCommissioning,
      boolean allowUnregisteredSerial,
      boolean requireHardwareClearance,
      RobotSetupStateStore clearanceStore) {

    public SetupGuardPolicy {
      allowBlankControllerCommissioning = mentorApproved && allowBlankControllerCommissioning;
      allowUnregisteredSerial = mentorApproved && allowUnregisteredSerial;
    }

    public static SetupGuardPolicy strict(
        RobotSetupStateStore clearanceStore,
        boolean mentorApproved,
        boolean allowBlankControllerCommissioning,
        boolean allowUnregisteredSerial) {
      return new SetupGuardPolicy(
          mentorApproved,
          allowBlankControllerCommissioning,
          allowUnregisteredSerial,
          true,
          clearanceStore);
    }

    public static SetupGuardPolicy strictUnapproved(RobotSetupStateStore clearanceStore) {
      return new SetupGuardPolicy(false, false, false, true, clearanceStore);
    }
  }

  /** Saved checkpoint persisted to {@value #SESSION_FILE_NAME}. */
  public record SetupSession(
      String intendedRobotId,
      String host,
      String platform,
      String stablePackagePath,
      SetupStep lastVerifiedStep,
      SessionStatus status,
      String detectedRobotId,
      String hardwareSerial,
      String seededVersion,
      String lastMessage,
      long updatedAtEpochMs,
      boolean autoDeployPausedBySetup,
      boolean autoDeployWasPausedBefore,
      String attemptId,
      long pid,
      long processStartEpochMs) {

    public SetupSession(
        String intendedRobotId,
        String host,
        String platform,
        String stablePackagePath,
        SetupStep lastVerifiedStep,
        SessionStatus status,
        String detectedRobotId,
        String hardwareSerial,
        String seededVersion,
        String lastMessage,
        long updatedAtEpochMs,
        boolean autoDeployPausedBySetup,
        boolean autoDeployWasPausedBefore) {
      this(
          intendedRobotId,
          host,
          platform,
          stablePackagePath,
          lastVerifiedStep,
          status,
          detectedRobotId,
          hardwareSerial,
          seededVersion,
          lastMessage,
          updatedAtEpochMs,
          autoDeployPausedBySetup,
          autoDeployWasPausedBefore,
          "",
          0L,
          0L);
    }

    public SetupSession {
      intendedRobotId = safe(intendedRobotId);
      host = safe(host);
      platform = safe(platform);
      stablePackagePath = safe(stablePackagePath);
      lastVerifiedStep = lastVerifiedStep != null ? lastVerifiedStep : SetupStep.NOT_STARTED;
      status = status != null ? status : SessionStatus.IDLE;
      detectedRobotId = safe(detectedRobotId);
      hardwareSerial = safe(hardwareSerial);
      seededVersion = safe(seededVersion);
      lastMessage = sanitize(lastMessage);
      attemptId = AttemptJournal.isSafeAttemptId(attemptId) ? attemptId.trim() : "";
    }

    public String stablePackageFileName() {
      if (stablePackagePath.isBlank()) {
        return "";
      }
      int slash = Math.max(stablePackagePath.lastIndexOf('/'), stablePackagePath.lastIndexOf('\\'));
      return slash >= 0 ? stablePackagePath.substring(slash + 1) : stablePackagePath;
    }

    public boolean sameTarget(String robotId, String targetHost, String targetPlatform) {
      return intendedRobotId.equalsIgnoreCase(safe(robotId))
          && host.equalsIgnoreCase(safe(targetHost))
          && platform.equalsIgnoreCase(safe(targetPlatform));
    }

    public String formatChecklist() {
      StringBuilder sb = new StringBuilder(240);
      for (SetupStep s : SetupStep.values()) {
        if (s == SetupStep.NOT_STARTED) {
          continue;
        }
        if (s == SetupStep.STABLE_SEEDED && stablePackagePath.isBlank()) {
          sb.append("[-] ").append(s.label()).append(" (no package selected)\n");
          continue;
        }
        boolean done = lastVerifiedStep.ordinal() >= s.ordinal();
        sb.append(done ? "[x] " : "[ ] ").append(s.label()).append('\n');
      }
      return sb.toString();
    }

    public String formatResumeSummary() {
      StringBuilder sb = new StringBuilder(220);
      sb.append("Saved setup: ")
          .append(intendedRobotId.isBlank() ? "(none)" : intendedRobotId)
          .append(host.isBlank() ? "" : " @ " + host)
          .append(" — ")
          .append(status.displayLabel())
          .append('\n');
      if (!attemptId.isBlank()) {
        sb.append("Attempt ID        : ").append(attemptId).append('\n');
      }
      sb.append("Last verified step: ").append(lastVerifiedStep.label()).append('\n');
      if (!seededVersion.isBlank()) {
        sb.append("Verified version  : ").append(seededVersion).append('\n');
      } else if (!stablePackageFileName().isBlank()) {
        sb.append("Selected package  : ").append(stablePackageFileName()).append('\n');
      }
      if (!hardwareSerial.isBlank()) {
        sb.append("Hardware serial   : ").append(hardwareSerial).append('\n');
      }
      if (updatedAtEpochMs > 0L) {
        sb.append("Last checked      : ")
            .append(TS_FMT.format(Instant.ofEpochMilli(updatedAtEpochMs)))
            .append('\n');
      }
      if (!lastMessage.isBlank()) {
        sb.append("Note              : ").append(lastMessage).append('\n');
      }
      if (status == SessionStatus.COMPLETE) {
        sb.append(ENABLE_NOTICE).append('\n');
      }
      return sb.toString();
    }
  }

  private final Path stateDir;
  private final Path sessionFile;
  private final Path historyDir;
  private final Path verifiedBaselinesDir;
  private final Path hardwareClearanceDir;
  private final LongSupplier clockMs;
  private final LocalFileSupport.WritePort writer;
  private volatile boolean lastSaveSucceeded = true;

  public RobotSetupStateStore(Path stateDir, LongSupplier clockMs) {
    this(stateDir, clockMs, LocalFileSupport.DEFAULT_WRITER);
  }

  RobotSetupStateStore(Path stateDir, LongSupplier clockMs, LocalFileSupport.WritePort writer) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.stateDir = stateDir;
    this.sessionFile = stateDir.resolve(SESSION_FILE_NAME);
    this.historyDir = stateDir.resolve(SETUP_HISTORY_DIR_NAME);
    this.verifiedBaselinesDir = stateDir.resolve(VERIFIED_BASELINES_DIR_NAME);
    this.hardwareClearanceDir = stateDir.resolve(HARDWARE_CLEARANCE_DIR_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
  }

  public Path stateDir() {
    return stateDir;
  }

  public Path sessionFile() {
    return sessionFile;
  }

  public Path historyDir() {
    return historyDir;
  }

  public boolean lastSaveSucceeded() {
    return lastSaveSucceeded;
  }

  /** Explicit mentor-owned steps intentionally kept outside automated FluxTray setup. */
  public static List<String> explicitMentorSteps() {
    return List.of(
        "Privileged prompts: Windows administrator installs (WPILib, NI Game Tools, OpenSSH)"
            + " and the initial controller SSH password prompt (admin/lvuser).",
        "Imaging & calibration: controller imaging, Phoenix Tuner X CAN IDs/firmware, Pigeon 2"
            + " mount pose, straightedge wheel zeroing, and PhotonVision camera calibration.",
        "First engineering build: editing robot CSVs/code, running gradlew deploy -x test, and"
            + " cutting/testing the first STABLE .fluxpkg.zip.");
  }

  /** Explains auto-deploy pause status clearly when a user cancels or closes guided setup. */
  public static String cancellationExplanation(boolean pausedBefore, boolean stillPausedNow) {
    if (stillPausedNow && !pausedBefore) {
      return "Setup cancelled. Update checking (auto-deploy) was paused when you opened Initialize"
          + " Robot and is STILL PAUSED so nothing deploys unexpectedly. Your last verified step"
          + " was saved. Uncheck '"
          + TrayLabels.MENU_CODE
          + " -> "
          + TrayLabels.ITEM_PAUSE_UPDATES
          + "' (or choose Resume) when ready.";
    }
    if (stillPausedNow) {
      return "Setup cancelled. Update checking (auto-deploy) was already paused before setup and"
          + " remains PAUSED. Your last verified step was saved.";
    }
    return "Setup cancelled. Update checking (auto-deploy) has been resumed (normal staged-update"
        + " confirmation is active again). Your last verified step was saved.";
  }

  /** Normalizes a hardware serial to uppercase hex without {@code 0x}, or {@code ""} if blank. */
  public static String normalizeHardwareSerial(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String s = raw.trim().toUpperCase(Locale.ROOT);
    if (s.startsWith("0X")) {
      s = s.substring(2);
    }
    return s;
  }

  /** Returns the registered controller serial for {@code robotId}, if one is recorded. */
  public static Optional<String> registeredSerialForRobot(String robotId) {
    if (robotId == null || robotId.isBlank()) {
      return Optional.empty();
    }
    String norm = robotId.trim().toUpperCase(Locale.ROOT);
    for (Map.Entry<String, String> e : REGISTERED_HARDWARE_SERIALS.entrySet()) {
      if (norm.equals(e.getValue())) {
        return Optional.of(e.getKey());
      }
    }
    return Optional.empty();
  }

  /** Returns the canonical robot ID registered to {@code rawSerial}, if recorded. */
  public static Optional<String> registeredRobotForSerial(String rawSerial) {
    String norm = normalizeHardwareSerial(rawSerial);
    if (norm.isEmpty()) {
      return Optional.empty();
    }
    return Optional.ofNullable(REGISTERED_HARDWARE_SERIALS.get(norm));
  }

  /**
   * Validates {@code observedSerial} against the registered serial table and an optional previously
   * previewed {@code expectedSerial}. Returns {@code null} when allowed, or a stop reason.
   */
  public static String checkHardwareSerial(
      String intendedRobotId,
      String observedSerial,
      boolean allowSerialReplacement,
      String expectedSerial) {
    return checkHardwareSerial(
        intendedRobotId, observedSerial, allowSerialReplacement, expectedSerial, true);
  }

  /**
   * Validates {@code observedSerial} against the registered serial table and an optional previously
   * previewed {@code expectedSerial}. When {@code allowUnregistered} is {@code false} (enforced for
   * Initialize/Repair writes), unregistered robots or unreadable serials block with zero writes.
   */
  public static String checkHardwareSerial(
      String intendedRobotId,
      String observedSerial,
      boolean allowSerialReplacement,
      String expectedSerial,
      boolean allowUnregistered) {
    String normIntended = safe(intendedRobotId).toUpperCase(Locale.ROOT);
    String obs = normalizeHardwareSerial(observedSerial);
    String exp = normalizeHardwareSerial(expectedSerial);
    if (!exp.isEmpty() && !exp.equals(obs)) {
      return "STOP: Controller hardware serial changed between check ("
          + exp
          + ") and confirmation ("
          + (obs.isEmpty() ? "unreadable" : obs)
          + "). Re-check target; no writes performed.";
    }
    if (allowSerialReplacement) {
      return null;
    }
    Optional<String> ownerBySerial = registeredRobotForSerial(obs);
    if (ownerBySerial.isPresent() && !ownerBySerial.get().equals(normIntended)) {
      return "STOP: Connected controller serial "
          + obs
          + " is registered to "
          + ownerBySerial.get()
          + ", not "
          + normIntended
          + ". Check cables or use supervised controller replacement (mentor); no writes"
          + " performed.";
    }
    Optional<String> registered = registeredSerialForRobot(normIntended);
    if (registered.isPresent()) {
      if (obs.isEmpty()) {
        return "STOP: Could not read controller hardware serial; "
            + normIntended
            + " requires registered serial "
            + registered.get()
            + ". Use supervised controller replacement (mentor) if swapping hardware; no writes"
            + " performed.";
      }
      if (!registered.get().equals(obs)) {
        return "STOP: Hardware serial mismatch. "
            + normIntended
            + " is registered to "
            + registered.get()
            + ", but connected controller reports "
            + obs
            + ". Check cables or use supervised controller replacement (mentor); no writes"
            + " performed.";
      }
    } else if (!allowUnregistered) {
      return "STOP: Unregistered controller or robot identity ("
          + (normIntended.isEmpty() ? "unknown" : normIntended)
          + ", serial "
          + (obs.isEmpty() ? "unreadable" : obs)
          + "). Register the spare controller or have a mentor authorize supervised controller"
          + " replacement; no writes performed.";
    }
    return null;
  }

  /** Formats a compact machine- and human-readable serial verification token for status output. */
  public static String formatSerialMatchStatus(String intendedRobotId, String observedSerial) {
    String normIntended = safe(intendedRobotId).toUpperCase(Locale.ROOT);
    String obs = normalizeHardwareSerial(observedSerial);
    Optional<String> registered = registeredSerialForRobot(normIntended);
    Optional<String> ownerBySerial = registeredRobotForSerial(obs);
    if (ownerBySerial.isPresent()
        && !normIntended.isEmpty()
        && !ownerBySerial.get().equals(normIntended)) {
      return "MISMATCH_OTHER_ROBOT (" + obs + " is registered to " + ownerBySerial.get() + ")";
    }
    if (registered.isEmpty()) {
      return obs.isEmpty()
          ? "UNREGISTERED (serial unreadable)"
          : "UNREGISTERED (no serial registered for "
              + (normIntended.isEmpty() ? "unknown robot" : normIntended)
              + ")";
    }
    if (obs.isEmpty()) {
      return "UNKNOWN (serial unreadable; expected " + registered.get() + ")";
    }
    if (registered.get().equals(obs)) {
      return "MATCH";
    }
    return "MISMATCH (expected " + registered.get() + ", got " + obs + ")";
  }

  /**
   * Probes a target controller for full clean-STABLE setup without performing any remote write.
   * Refuses driving controllers, missing/non-STABLE/dirty packages, mismatched hardware serials,
   * mismatched robot IDs, conflicting identities, and wrong platforms.
   */
  public static TargetProbeResult probeTarget(
      String rawIntendedRobotId,
      String displayHost,
      RobotFileOps robot,
      Path stablePackageZip,
      RobotSafetyLockout lockout) {
    return probeTarget(
        rawIntendedRobotId,
        displayHost,
        robot,
        stablePackageZip,
        lockout,
        SetupMode.FULL_STABLE,
        null,
        false,
        false,
        null);
  }

  /**
   * Probes a target controller with explicit setup mode, optional laptop ownership check,
   * supervised replacement flag, and optional previously previewed hardware serial.
   */
  public static TargetProbeResult probeTarget(
      String rawIntendedRobotId,
      String displayHost,
      RobotFileOps robot,
      Path stablePackageZip,
      RobotSafetyLockout lockout,
      SetupMode setupMode,
      String expectedLaptopId,
      boolean forceOverwriteOtherLaptop,
      boolean allowSerialReplacement,
      String expectedHardwareSerial) {
    Objects.requireNonNull(robot, "robot must not be null");
    SetupMode mode = setupMode != null ? setupMode : SetupMode.FULL_STABLE;
    String expectedPlatform = safe(robot.controllerPlatform());
    String host =
        (displayHost != null && !displayHost.isBlank())
            ? displayHost.trim()
            : safe(robot.activeHost());
    String intended;
    try {
      intended = RobotBootstrapper.normalizeAndValidateRobotId(rawIntendedRobotId);
    } catch (IllegalArgumentException badId) {
      return invalidInput(
          safe(rawIntendedRobotId), host, expectedPlatform, sanitize(badId.getMessage()));
    }
    if (!TrayBootstrapConsole.isSafeHostOrBlank(host)) {
      return invalidInput(intended, host, expectedPlatform, "Invalid controller host: " + host);
    }

    String pkgName = "";
    String pkgSummary = "";
    boolean pkgValid = true;
    String pkgError = "";
    boolean pkgWrongChannel = false;
    boolean hasPkgArg = stablePackageZip != null && !stablePackageZip.toString().isBlank();
    if (hasPkgArg) {
      pkgName =
          stablePackageZip.getFileName() != null
              ? stablePackageZip.getFileName().toString()
              : stablePackageZip.toString();
      if (mode == SetupMode.IDENTITY_ONLY) {
        pkgValid = false;
        pkgError = "clear the package field when running identity-only setup";
      } else if (!Files.isRegularFile(stablePackageZip)) {
        pkgValid = false;
        pkgError = "selected package file does not exist";
      } else {
        try {
          PackageManifest m =
              PackageDeployer.validatePackageArchiveLocally(stablePackageZip, expectedPlatform);
          boolean isCleanStable = "STABLE".equalsIgnoreCase(m.channel()) && !m.gitDirty();
          if (!isCleanStable) {
            pkgValid = false;
            pkgWrongChannel = true;
            pkgError =
                m.gitDirty()
                    ? "package is dirty (gitDirty=true); full initialization requires a clean"
                        + " STABLE package"
                    : "channel is "
                        + m.channel()
                        + "; full initialization requires a clean STABLE package";
          }
          pkgSummary =
              m.packageName()
                  + " ["
                  + m.channel()
                  + (m.gitDirty() ? " DIRTY" : "")
                  + "] git="
                  + m.gitSha()
                  + " cfg="
                  + m.configSha()
                  + " target="
                  + m.targetPlatform();
        } catch (IOException | IllegalArgumentException | IllegalStateException ex) {
          pkgValid = false;
          pkgError = sanitize(ex.getMessage() != null ? ex.getMessage() : "invalid package");
        }
      }
    }

    if (lockout != null && (lockout.isEnabled() || lockout.isFmsAttached())) {
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          false,
          "",
          "",
          lockout.isFmsAttached() ? "FMS-attached (local NT4)" : "ENABLED (local NT4)",
          false,
          true,
          "",
          "",
          "",
          pkgName,
          pkgSummary,
          pkgValid,
          pkgError,
          TargetMatchVerdict.BLOCKED_DRIVING,
          "STOP: Robot is Enabled or attached to FMS. Disable and disconnect from FMS first.");
    }

    if (mode == SetupMode.FULL_STABLE && !hasPkgArg) {
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          false,
          "",
          "",
          "Not checked (select approved clean STABLE package first)",
          true,
          false,
          "",
          "",
          "",
          "",
          "",
          false,
          "no STABLE package selected",
          TargetMatchVerdict.MISSING_STABLE_PACKAGE,
          "STOP: Full initialization requires an approved clean STABLE .fluxpkg.zip so"
              + " Restore STABLE can be verified and seeded. Select a STABLE package, or switch to"
              + " separate identity-only setup (mentor/advanced).");
    }

    if (!pkgValid) {
      TargetMatchVerdict badVerdict =
          pkgWrongChannel
              ? TargetMatchVerdict.MISMATCH_PACKAGE_CHANNEL
              : TargetMatchVerdict.MISMATCH_PACKAGE_PLATFORM;
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          false,
          "",
          "",
          "Not checked (fix package first)",
          true,
          false,
          "",
          "",
          "",
          pkgName,
          pkgSummary,
          false,
          pkgError,
          badVerdict,
          "STOP: Selected package failed validation ("
              + pkgError
              + "). Pick an approved clean STABLE package for "
              + expectedPlatform
              + ".");
    }

    RobotFileOps recovery = robot.forRecoveryRestore();
    if (!recovery.isReachable()) {
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          false,
          "",
          "",
          "Not reachable via passwordless SSH",
          true,
          false,
          "",
          "",
          "",
          pkgName,
          pkgSummary,
          true,
          "",
          TargetMatchVerdict.UNREACHABLE_NEEDS_SSH,
          "Passwordless SSH did not respond on "
              + host
              + ". If this is a brand-new or freshly re-imaged controller, verify the USB/Ethernet"
              + " cable and have a mentor open the SSH Password Console to install the key.");
    }

    try {
      HeartbeatStatus hb = recovery.readRobotStateHeartbeat();
      boolean hbPresent = hb != null && hb.present();
      boolean hbValid = hb != null && hb.valid();
      boolean hbDriving = hbValid && (hb.enabled() || hb.fmsAttached());
      String hbSummary =
          !hbPresent
              ? "Missing (no robot heartbeat file yet)"
              : (!hbValid
                  ? "Corrupt (" + sanitize(hb.parseError()) + ")"
                  : (hb.fmsAttached()
                      ? "FMS-ATTACHED (" + safe(hb.robotId()) + ")"
                      : (hb.enabled()
                          ? "ENABLED (" + safe(hb.robotId()) + ")"
                          : "DISABLED (" + safe(hb.robotId()) + ")")));

      if (hbDriving) {
        String hbRobot = safe(hb.robotId());
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            RobotFileOps.isUnknownRobotIdentity(hbRobot) ? "" : hbRobot,
            "",
            hbSummary,
            false,
            true,
            "",
            "",
            "",
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.BLOCKED_DRIVING,
            "STOP: Connected controller heartbeat reports ENABLED or FMS. No writes or further"
                + " reads allowed.");
      }

      RemoteStatusProbe.MetadataSnapshot meta =
          RemoteStatusProbe.captureMetadata(recovery).orElse(null);
      RobotCodeStatus status =
          meta != null
              ? meta.toRobotCodeStatus(recovery.controllerPlatform())
              : PackageDeployer.inspectRobotCode(recovery);
      String detectedPlatform = status != null ? safe(status.platform()) : "";
      String codeSummary =
          (status != null && status.generation() != CodeGeneration.UNREACHABLE)
              ? sanitize(status.summary())
              : "";
      IdentityResolution idRes =
          meta != null ? meta.toIdentityResolution() : recovery.inspectRobotIdentity();
      String idFileRaw = "";
      if (meta != null) {
        idFileRaw =
            meta.identityRaw() != null
                ? meta.identityRaw().replace("\uFEFF", "").replace("\0", "").trim()
                : "";
      } else {
        try {
          String raw = recovery.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
          idFileRaw = raw != null ? raw.replace("\uFEFF", "").replace("\0", "").trim() : "";
        } catch (IOException ignored) {
        }
      }
      String serial = "";
      if (meta != null) {
        serial = safe(meta.hardwareSerial());
      } else {
        try {
          serial = safe(recovery.readHardwareSerial());
        } catch (IOException ignored) {
        }
      }
      String detectedId =
          (idRes != null && !RobotFileOps.isUnknownRobotIdentity(idRes.robotId()))
              ? idRes.robotId()
              : "";

      if (!detectedPlatform.isBlank()
          && !expectedPlatform.isBlank()
          && !detectedPlatform.equalsIgnoreCase(expectedPlatform)) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            detectedId,
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.MISMATCH_PLATFORM,
            "STOP: Wrong controller platform. Expected "
                + expectedPlatform
                + ", detected "
                + detectedPlatform
                + ". No writes performed.");
      }
      if (idRes != null && !idRes.error().isBlank()) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            detectedId,
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.MISMATCH_CONFLICTING_IDENTITY,
            "STOP: " + sanitize(idRes.error()) + " Confirm which controller is connected first.");
      }
      if (!detectedId.isBlank() && !detectedId.equalsIgnoreCase(intended)) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            detectedId,
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.MISMATCH_ROBOT_ID,
            "STOP: Wrong robot connected. Physical label picked is "
                + intended
                + ", but controller reports "
                + detectedId
                + ". Check cables or pick the right robot; no writes performed.");
      }
      String serialErr =
          checkHardwareSerial(intended, serial, allowSerialReplacement, expectedHardwareSerial);
      if (serialErr != null) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            detectedId,
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.MISMATCH_HARDWARE_SERIAL,
            serialErr);
      }
      Optional<String> ownerErr =
          meta != null
              ? PackageDeployer.checkDeployOwnership(
                  meta.deployStamp(), expectedLaptopId, forceOverwriteOtherLaptop)
              : PackageDeployer.checkDeployOwnership(
                  recovery, expectedLaptopId, forceOverwriteOtherLaptop);
      if (ownerErr.isPresent()) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            detectedId,
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.BLOCKED_OTHER_LAPTOP,
            ownerErr.get());
      }
      String effectiveConfig =
          meta != null ? formatEffectiveConfigSummary(meta) : readEffectiveConfigSummary(recovery);
      RemoteStatusProbe.HashSnapshot hashes = null;
      String hashErr = null;
      if (meta != null) {
        try {
          hashes = RemoteStatusProbe.captureHashes(recovery, meta.activeJarPath()).orElse(null);
        } catch (IOException ex) {
          hashErr = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        }
      }
      PackageDeployer.RecoveryCopyStatus recoveryCopy =
          hashErr != null
              ? new PackageDeployer.RecoveryCopyStatus("UNKNOWN", "hash probe failed: " + hashErr)
              : ((meta != null && hashes != null)
                  ? meta.toFullRecoveryCopyStatus(hashes)
                  : PackageDeployer.inspectRecoveryCopy(recovery));
      String recoverySummary = recoveryCopy.state() + " — " + recoveryCopy.summary();
      long checkedAtMs = recovery.clockMs().getAsLong();
      boolean alreadyVerified = false;
      if (hashErr == null
          && mode == SetupMode.FULL_STABLE
          && stablePackageZip != null
          && !detectedId.isBlank()) {
        try {
          alreadyVerified =
              PackageDeployer.checkAlreadyVerifiedStable(
                      stablePackageZip, recovery, intended, meta, hashes)
                  .isPresent();
        } catch (IOException | RuntimeException ignored) {
          alreadyVerified = false;
        }
      }
      if (detectedId.isBlank()) {
        return new TargetProbeResult(
            intended,
            host,
            expectedPlatform,
            true,
            "",
            idFileRaw,
            hbSummary,
            !hbPresent,
            false,
            detectedPlatform,
            serial,
            codeSummary,
            pkgName,
            pkgSummary,
            true,
            "",
            TargetMatchVerdict.UNIDENTIFIED_VIRGIN,
            "No robot identity file or heartbeat found yet (expected for a new or re-imaged"
                + " controller). Confirm the physical label is "
                + intended
                + " before proceeding.",
            checkedAtMs,
            effectiveConfig,
            recoverySummary,
            false);
      }
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          true,
          detectedId,
          idFileRaw,
          hbSummary,
          !hbPresent,
          false,
          detectedPlatform,
          serial,
          codeSummary,
          pkgName,
          pkgSummary,
          true,
          "",
          TargetMatchVerdict.MATCH,
          alreadyVerified
              ? "Robot setup verified: controller already matches "
                  + intended
                  + " ("
                  + expectedPlatform
                  + ") with unchanged inputs. No reinstall or restart needed."
              : "Controller matches "
                  + intended
                  + " ("
                  + expectedPlatform
                  + "). Confirm the robot is on blocks and Disabled before running setup.",
          checkedAtMs,
          effectiveConfig,
          recoverySummary,
          alreadyVerified);
    } catch (IOException ex) {
      return new TargetProbeResult(
          intended,
          host,
          expectedPlatform,
          false,
          "",
          "",
          "Probe failed (" + sanitize(ex.getMessage()) + ")",
          true,
          false,
          "",
          "",
          "",
          pkgName,
          pkgSummary,
          true,
          "",
          TargetMatchVerdict.UNREACHABLE_NEEDS_SSH,
          "Could not read controller over passwordless SSH ("
              + sanitize(ex.getMessage())
              + "). Check cable/IP or use the mentor SSH Password Console.");
    }
  }

  private static TargetProbeResult invalidInput(
      String intended, String host, String expectedPlatform, String reason) {
    return new TargetProbeResult(
        intended,
        host,
        expectedPlatform,
        false,
        "",
        "",
        "Not checked (invalid input)",
        true,
        false,
        "",
        "",
        "",
        "",
        "",
        false,
        reason,
        TargetMatchVerdict.INVALID_INPUT,
        "STOP: " + reason);
  }

  public synchronized Optional<SetupSession> load() {
    if (!Files.isRegularFile(sessionFile)) {
      return Optional.empty();
    }
    try {
      String raw = Files.readString(sessionFile, StandardCharsets.UTF_8);
      Map<String, String> m = FluxJson.parseFlatObject(raw);
      return Optional.of(
          new SetupSession(
              FluxJson.optionalString(m, "intendedRobotId", ""),
              FluxJson.optionalString(m, "host", ""),
              FluxJson.optionalString(m, "platform", ""),
              FluxJson.optionalString(m, "stablePackagePath", ""),
              SetupStep.parseOrDefault(
                  FluxJson.optionalString(m, "lastVerifiedStep", ""), SetupStep.NOT_STARTED),
              SessionStatus.parseOrDefault(
                  FluxJson.optionalString(m, "status", ""), SessionStatus.IDLE),
              FluxJson.optionalString(m, "detectedRobotId", ""),
              FluxJson.optionalString(m, "hardwareSerial", ""),
              FluxJson.optionalString(m, "seededVersion", ""),
              FluxJson.optionalString(m, "lastMessage", ""),
              FluxJson.optionalLong(m, "updatedAtEpochMs", 0L),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "autoDeployPausedBySetup", "")),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "autoDeployWasPausedBefore", "")),
              FluxJson.optionalString(m, "attemptId", ""),
              FluxJson.optionalLong(m, "pid", 0L),
              FluxJson.optionalLong(m, "processStartEpochMs", 0L)));
    } catch (IOException | IllegalArgumentException ignored) {
      return Optional.empty();
    }
  }

  public synchronized SetupSession save(SetupSession session) {
    Objects.requireNonNull(session, "session must not be null");
    long pid = session.pid() > 0L ? session.pid() : ProcessHandle.current().pid();
    long pStart =
        session.processStartEpochMs() > 0L
            ? session.processStartEpochMs()
            : ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    SetupSession stamped =
        new SetupSession(
            session.intendedRobotId(),
            session.host(),
            session.platform(),
            session.stablePackagePath(),
            session.lastVerifiedStep(),
            session.status(),
            session.detectedRobotId(),
            session.hardwareSerial(),
            session.seededVersion(),
            session.lastMessage(),
            clockMs.getAsLong(),
            session.autoDeployPausedBySetup(),
            session.autoDeployWasPausedBefore(),
            session.attemptId(),
            pid,
            pStart);
    try {
      if (sessionFile.getParent() != null) {
        writer.createDirectories(sessionFile.getParent());
      }
      writer.writeStringAtomic(sessionFile, formatJson(stamped), true);
      lastSaveSucceeded = true;
    } catch (IOException ex) {
      lastSaveSucceeded = false;
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (setup session): "
              + ex.getMessage());
    }
    return stamped;
  }

  /**
   * Starts a fresh session if the target changed (archiving prior history first), or resumes the
   * existing session preserving its highest verified step for the same robot, host, and platform.
   */
  public synchronized SetupSession startOrResume(
      String robotId,
      String host,
      String platform,
      String stablePackagePath,
      SessionStatus initialStatus,
      String message,
      boolean pausedBySetup,
      boolean wasPausedBefore) {
    return startOrResume(
        robotId,
        host,
        platform,
        stablePackagePath,
        initialStatus,
        message,
        pausedBySetup,
        wasPausedBefore,
        "");
  }

  public synchronized SetupSession startOrResume(
      String robotId,
      String host,
      String platform,
      String stablePackagePath,
      SessionStatus initialStatus,
      String message,
      boolean pausedBySetup,
      boolean wasPausedBefore,
      String attemptId) {
    Optional<SetupSession> existing = load();
    SetupStep keepStep = SetupStep.NOT_STARTED;
    String keepDetected = "";
    String keepSerial = "";
    String keepSeeded = "";
    String keepAttempt = AttemptJournal.isSafeAttemptId(attemptId) ? attemptId.trim() : "";
    boolean resumed = false;
    if (existing.isPresent()
        && existing.get().sameTarget(robotId, host, platform)
        && existing.get().status() != SessionStatus.COMPLETE
        && existing.get().status() != SessionStatus.IDENTITY_ONLY_COMPLETE
        && safe(stablePackagePath).equals(existing.get().stablePackagePath())) {
      keepStep = existing.get().lastVerifiedStep();
      keepDetected = existing.get().detectedRobotId();
      keepSerial = existing.get().hardwareSerial();
      keepSeeded = existing.get().seededVersion();
      if (keepAttempt.isEmpty()) {
        keepAttempt = existing.get().attemptId();
      }
      resumed = true;
    } else if (existing.isPresent() && Files.isRegularFile(sessionFile)) {
      try {
        archiveCurrentFile("replaced-by-new-target-or-package");
      } catch (IOException ex) {
        System.err.println(
            "FluxTray WARN: could not archive prior setup session: " + ex.getMessage());
      }
    }
    boolean liveRun = initialStatus == SessionStatus.IN_PROGRESS;
    long pid =
        (resumed && !liveRun && existing.get().pid() > 0L)
            ? existing.get().pid()
            : ProcessHandle.current().pid();
    long pStart =
        (resumed && !liveRun && existing.get().processStartEpochMs() > 0L)
            ? existing.get().processStartEpochMs()
            : ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    return save(
        new SetupSession(
            robotId,
            host,
            platform,
            stablePackagePath,
            keepStep,
            initialStatus,
            keepDetected,
            keepSerial,
            keepSeeded,
            message,
            clockMs.getAsLong(),
            pausedBySetup,
            wasPausedBefore,
            keepAttempt,
            pid,
            pStart));
  }

  /** Persists a status update while never lowering {@code lastVerifiedStep}. */
  public synchronized SetupSession advanceVerifiedStep(
      SetupSession current,
      SetupStep reachedStep,
      SessionStatus newStatus,
      String message,
      String detectedRobotId,
      String hardwareSerial,
      String seededVersion) {
    Objects.requireNonNull(current, "current must not be null");
    SetupStep effective =
        (reachedStep != null && reachedStep.ordinal() > current.lastVerifiedStep().ordinal())
            ? reachedStep
            : current.lastVerifiedStep();
    return save(
        new SetupSession(
            current.intendedRobotId(),
            current.host(),
            current.platform(),
            current.stablePackagePath(),
            effective,
            newStatus != null ? newStatus : current.status(),
            !safe(detectedRobotId).isBlank() ? detectedRobotId : current.detectedRobotId(),
            !safe(hardwareSerial).isBlank() ? hardwareSerial : current.hardwareSerial(),
            !safe(seededVersion).isBlank() ? seededVersion : current.seededVersion(),
            message != null ? message : current.lastMessage(),
            clockMs.getAsLong(),
            current.autoDeployPausedBySetup(),
            current.autoDeployWasPausedBefore(),
            current.attemptId(),
            current.pid(),
            current.processStartEpochMs()));
  }

  /** Marks a leftover {@code IN_PROGRESS} session from a dead process {@code INTERRUPTED}. */
  public synchronized Optional<SetupSession> reconcileInterruptedOnStartup(
      BiPredicate<Long, Long> isProcessAlive, long currentPid, long currentProcessStartMs) {
    Optional<SetupSession> existing = load();
    if (existing.isEmpty() || existing.get().status() != SessionStatus.IN_PROGRESS) {
      return Optional.empty();
    }
    SetupSession cur = existing.get();
    BiPredicate<Long, Long> aliveCheck =
        isProcessAlive != null
            ? isProcessAlive
            : (pid, start) ->
                pid > 0L
                    && ProcessHandle.of(pid)
                        .filter(ProcessHandle::isAlive)
                        .map(h ->
                            start <= 0L
                                || h.info()
                                    .startInstant()
                                    .map(i -> Math.abs(i.toEpochMilli() - start) <= 2_000L)
                                    .orElse(true))
                        .orElse(false);
    boolean stillAlive =
        cur.pid() > 0L
            && !(cur.pid() == currentPid && cur.processStartEpochMs() != currentProcessStartMs)
            && aliveCheck.test(cur.pid(), cur.processStartEpochMs());
    if (stillAlive) {
      return Optional.empty();
    }
    SetupSession updated =
        advanceVerifiedStep(
            cur,
            cur.lastVerifiedStep(),
            SessionStatus.INTERRUPTED,
            "Interrupted before finishing; last verified step preserved ("
                + cur.lastVerifiedStep().label()
                + ").",
            cur.detectedRobotId(),
            cur.hardwareSerial(),
            cur.seededVersion());
    return Optional.of(updated);
  }

  /**
   * Archives the active {@value #SESSION_FILE_NAME} under {@value #SETUP_HISTORY_DIR_NAME} and
   * clears the active slot so Start Fresh always retains prior history. Leaves the active file
   * untouched if archiving fails.
   */
  public synchronized Optional<Path> archiveAndClear(String reason) {
    if (!Files.isRegularFile(sessionFile)) {
      return Optional.empty();
    }
    try {
      Path archived = archiveCurrentFile(reason);
      Files.deleteIfExists(sessionFile);
      return Optional.of(archived);
    } catch (IOException ex) {
      lastSaveSucceeded = false;
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (could not archive setup session before Start Fresh): "
              + ex.getMessage());
      return Optional.empty();
    }
  }

  public synchronized void clear() {
    archiveAndClear("clear");
  }

  public List<Path> listArchivedSessions() {
    if (!Files.isDirectory(historyDir)) {
      return List.of();
    }
    try (Stream<Path> s = Files.list(historyDir)) {
      return s.filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
          .toList();
    } catch (IOException ex) {
      return List.of();
    }
  }

  private Path archiveCurrentFile(String reason) throws IOException {
    String raw = Files.readString(sessionFile, StandardCharsets.UTF_8);
    writer.createDirectories(historyDir);
    String safeReason =
        safe(reason)
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9-]+", "-")
            .replaceAll("^-|-$", "");
    if (safeReason.isEmpty()) {
      safeReason = "archived";
    }
    String fileName =
        "setup-session_"
            + ARCHIVE_TS_FMT.format(Instant.ofEpochMilli(clockMs.getAsLong()))
            + "_"
            + safeReason
            + "_"
            + UUID.randomUUID().toString().substring(0, 6)
            + ".json";
    Path dest = historyDir.resolve(fileName);
    writer.writeStringAtomic(dest, raw, true);
    return dest;
  }

  private static String formatJson(SetupSession s) {
    StringBuilder sb = new StringBuilder(512);
    sb.append("{\n");
    field(sb, "attemptId", s.attemptId(), true);
    field(sb, "intendedRobotId", s.intendedRobotId(), true);
    field(sb, "host", s.host(), true);
    field(sb, "platform", s.platform(), true);
    field(sb, "stablePackagePath", s.stablePackagePath(), true);
    field(sb, "lastVerifiedStep", s.lastVerifiedStep().name(), true);
    field(sb, "status", s.status().name(), true);
    field(sb, "detectedRobotId", s.detectedRobotId(), true);
    field(sb, "hardwareSerial", s.hardwareSerial(), true);
    field(sb, "seededVersion", s.seededVersion(), true);
    field(sb, "lastMessage", s.lastMessage(), true);
    sb.append("  \"updatedAtEpochMs\": ").append(s.updatedAtEpochMs()).append(",\n");
    sb.append("  \"pid\": ").append(s.pid()).append(",\n");
    sb.append("  \"processStartEpochMs\": ").append(s.processStartEpochMs()).append(",\n");
    sb.append("  \"autoDeployPausedBySetup\": ").append(s.autoDeployPausedBySetup()).append(",\n");
    sb.append("  \"autoDeployWasPausedBefore\": ")
        .append(s.autoDeployWasPausedBefore())
        .append('\n');
    sb.append("}\n");
    return sb.toString();
  }

  private static void field(StringBuilder sb, String key, String value, boolean comma) {
    sb.append("  \"")
        .append(key)
        .append("\": \"")
        .append(FluxJson.escape(value == null ? "" : value))
        .append(comma ? "\",\n" : "\"\n");
  }

  public Path verifiedBaselineFile(String laptopId, String robotId) {
    return verifiedBaselinesDir.resolve(
        safeFileToken(laptopId, "laptop")
            + "__"
            + safeFileToken(safe(robotId).toUpperCase(Locale.ROOT), "robot")
            + ".json");
  }

  /** Atomically writes a full-verification baseline for {@code (laptopId, robotId)}. */
  public void saveVerifiedBaseline(VerifiedBaseline baseline) throws IOException {
    Objects.requireNonNull(baseline, "baseline must not be null");
    if (!baseline.isComplete()) {
      throw new IllegalArgumentException(
          "Refusing to save incomplete VerifiedBaseline (requires laptop, robot, serial, platform,"
              + " package digest/name, build, recovery identity, and timestamp).");
    }
    Path file = verifiedBaselineFile(baseline.laptopId(), baseline.robotId());
    writer.createDirectories(verifiedBaselinesDir);
    StringBuilder sb = new StringBuilder(512);
    sb.append("{\n");
    field(sb, "schemaVersion", "1", true);
    field(sb, "laptopId", baseline.laptopId(), true);
    field(sb, "robotId", baseline.robotId(), true);
    field(sb, "hardwareSerial", baseline.hardwareSerial(), true);
    field(sb, "platform", baseline.platform(), true);
    field(sb, "approvedPackageDigest", baseline.approvedPackageDigest(), true);
    field(sb, "approvedPackageName", baseline.approvedPackageName(), true);
    field(sb, "buildGitSha", baseline.buildGitSha(), true);
    field(sb, "effectiveConfigSha", baseline.effectiveConfigSha(), true);
    field(sb, "effectiveSettingsSummary", baseline.effectiveSettingsSummary(), true);
    field(sb, "recoveryIdentity", baseline.recoveryIdentity(), true);
    sb.append("  \"verifiedAtEpochMs\": ").append(baseline.verifiedAtEpochMs()).append('\n');
    sb.append("}\n");
    writer.writeStringAtomic(file, sb.toString(), true);
  }

  /** Loads the verified baseline for {@code (laptopId, robotId)}, or empty if absent/corrupt. */
  public Optional<VerifiedBaseline> loadVerifiedBaseline(String laptopId, String robotId) {
    if (laptopId == null || laptopId.isBlank() || robotId == null || robotId.isBlank()) {
      return Optional.empty();
    }
    Path file = verifiedBaselineFile(laptopId, robotId);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      String raw = Files.readString(file, StandardCharsets.UTF_8);
      Map<String, String> m = FluxJson.parseFlatObject(raw);
      long verifiedAt = Long.parseLong(m.getOrDefault("verifiedAtEpochMs", "0").trim());
      VerifiedBaseline b =
          new VerifiedBaseline(
              FluxJson.optionalString(m, "laptopId", ""),
              FluxJson.optionalString(m, "robotId", ""),
              FluxJson.optionalString(m, "hardwareSerial", ""),
              FluxJson.optionalString(m, "platform", ""),
              FluxJson.optionalString(m, "approvedPackageDigest", ""),
              FluxJson.optionalString(m, "approvedPackageName", ""),
              FluxJson.optionalString(m, "buildGitSha", ""),
              FluxJson.optionalString(m, "effectiveConfigSha", ""),
              FluxJson.optionalString(m, "effectiveSettingsSummary", ""),
              FluxJson.optionalString(m, "recoveryIdentity", ""),
              verifiedAt);
      if (!b.isComplete()) {
        return Optional.empty();
      }
      if (!b.laptopId().equals(safe(laptopId))
          || !b.robotId().equals(safe(robotId).toUpperCase(Locale.ROOT))) {
        return Optional.empty();
      }
      return Optional.of(b);
    } catch (IOException | RuntimeException ex) {
      return Optional.empty();
    }
  }

  public Path hardwareClearanceFile(String robotId) {
    return hardwareClearanceDir.resolve(
        safeFileToken(safe(robotId).toUpperCase(Locale.ROOT), "robot") + ".json");
  }

  /**
   * Loads the separate mentor hardware clearance for {@code robotId}. Missing, corrupt, or
   * unreadable records fail closed as {@code UNRESOLVED} (blocking practice and robot writes).
   */
  public HardwareClearance loadHardwareClearance(String robotId) {
    String normRobot = safe(robotId).toUpperCase(Locale.ROOT);
    if (normRobot.isEmpty()) {
      return HardwareClearance.unresolved("", "Robot identity unknown; hardware clearance held.");
    }
    Path file = hardwareClearanceFile(normRobot);
    if (!Files.isRegularFile(file)) {
      return HardwareClearance.unresolved(
          normRobot, "No mentor hardware clearance recorded (default hold).");
    }
    try {
      String raw = Files.readString(file, StandardCharsets.UTF_8);
      Map<String, String> m = FluxJson.parseFlatObject(raw);
      boolean cleared = "true".equalsIgnoreCase(FluxJson.optionalString(m, "cleared", "false"));
      String status = FluxJson.optionalString(m, "status", cleared ? "CLEARED" : "HOLD");
      long recordedAt = Long.parseLong(m.getOrDefault("recordedAtEpochMs", "0").trim());
      HardwareClearance c =
          new HardwareClearance(
              FluxJson.optionalString(m, "robotId", ""),
              FluxJson.optionalString(m, "hardwareSerial", ""),
              cleared,
              status,
              FluxJson.optionalString(m, "reason", ""),
              FluxJson.optionalString(m, "mentorName", ""),
              recordedAt);
      if (!normRobot.equals(c.robotId())) {
        return HardwareClearance.unresolved(
            normRobot, "Hardware clearance record robot mismatch; holding.");
      }
      return c;
    } catch (IOException | RuntimeException ex) {
      return HardwareClearance.unresolved(
          normRobot, "Hardware clearance record unreadable or corrupt; holding.");
    }
  }

  /**
   * Records a separate mentor hardware clearance decision (never called by software repair or
   * bootstrap paths). Clearing requires a non-blank normalized serial, mentor name, and reason.
   */
  public HardwareClearance recordMentorHardwareClearance(
      String robotId, String hardwareSerial, boolean cleared, String reason, String mentorName)
      throws IOException {
    String normRobot = RobotBootstrapper.normalizeAndValidateRobotId(robotId);
    String normSerial = normalizeHardwareSerial(hardwareSerial);
    String cleanMentor = sanitize(mentorName);
    String cleanReason = sanitize(reason);
    if (cleanMentor.isEmpty()) {
      throw new IllegalArgumentException("Mentor name is required to record hardware clearance.");
    }
    if (cleanReason.isEmpty()) {
      throw new IllegalArgumentException("Reason is required to record hardware clearance.");
    }
    if (cleared && normSerial.isEmpty()) {
      throw new IllegalArgumentException(
          "Controller hardware serial is required to mark hardware clearance CLEARED.");
    }
    HardwareClearance record =
        new HardwareClearance(
            normRobot,
            normSerial,
            cleared,
            cleared ? "CLEARED" : "HOLD",
            cleanReason,
            cleanMentor,
            clockMs.getAsLong());
    writer.createDirectories(hardwareClearanceDir);
    StringBuilder sb = new StringBuilder(384);
    sb.append("{\n");
    field(sb, "schemaVersion", "1", true);
    field(sb, "robotId", record.robotId(), true);
    field(sb, "hardwareSerial", record.hardwareSerial(), true);
    sb.append("  \"cleared\": ").append(record.cleared()).append(",\n");
    field(sb, "status", record.status(), true);
    field(sb, "reason", record.reason(), true);
    field(sb, "mentorName", record.mentorName(), true);
    sb.append("  \"recordedAtEpochMs\": ").append(record.recordedAtEpochMs()).append('\n');
    sb.append("}\n");
    writer.writeStringAtomic(hardwareClearanceFile(normRobot), sb.toString(), true);
    return record;
  }

  /**
   * Returns a human-readable description if the saved setup session for {@code robotId} (or any
   * robot when blank) is interrupted, in progress, or installed without verification.
   */
  public Optional<String> findInterruptedSetup(String robotId) {
    Optional<SetupSession> opt = load();
    if (opt.isEmpty()) {
      return Optional.empty();
    }
    SetupSession s = opt.get();
    String normRobot = safe(robotId).toUpperCase(Locale.ROOT);
    if (!normRobot.isEmpty()
        && !s.intendedRobotId().isBlank()
        && !normRobot.equalsIgnoreCase(s.intendedRobotId().trim())) {
      return Optional.empty();
    }
    SessionStatus st = s.status();
    if (st == SessionStatus.IN_PROGRESS
        || st == SessionStatus.INTERRUPTED
        || st == SessionStatus.COMPLETE_UNVERIFIED) {
      return Optional.of(
          "Prior setup for "
              + (s.intendedRobotId().isBlank() ? "robot" : s.intendedRobotId())
              + " is "
              + st.name()
              + " (last verified step: "
              + s.lastVerifiedStep().label()
              + ").");
    }
    return Optional.empty();
  }

  private static String safeFileToken(String raw, String fallback) {
    String clean = safe(raw);
    if (clean.isEmpty()) {
      return fallback;
    }
    StringBuilder out = new StringBuilder(Math.min(clean.length(), 48));
    boolean changed = false;
    for (int i = 0; i < clean.length() && out.length() < 40; i++) {
      char c = clean.charAt(i);
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '_') {
        out.append(c);
      } else {
        out.append('_');
        changed = true;
      }
    }
    if (out.isEmpty()) {
      out.append(fallback);
      changed = true;
    }
    if (changed || clean.length() > 40) {
      String hash = Integer.toHexString(clean.hashCode());
      out.append('-').append(hash);
    }
    return out.toString();
  }

  /** Returns {@code true} when an effective-config summary was actually read (not UNKNOWN). */
  public static boolean isEffectiveConfigKnown(String summary) {
    if (summary == null || summary.isBlank()) {
      return false;
    }
    return !summary.trim().toUpperCase(Locale.ROOT).startsWith("UNKNOWN");
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }

  private static String sanitize(String s) {
    if (s == null || s.isBlank()) {
      return "";
    }
    return LocalFileSupport.sanitizeForSharing(
            s.replace('\r', ' ').replace('\n', ' '), System.getProperty("user.home", ""), "")
        .trim();
  }
}
