package frc.flux.tray;

import frc.flux.tray.PackageDeployer.CodeGeneration;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.flux.tray.RobotFileOps.IdentityResolution;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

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
    BLOCKED_WRONG_TARGET,
    FAILED,
    COMPLETE_UNVERIFIED,
    IDENTITY_ONLY_COMPLETE,
    COMPLETE;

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
      String explanation) {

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
      sb.append("Heartbeat             : ").append(heartbeatSummary).append('\n');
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
        sb.append("Installed code        : ").append(currentCodeSummary).append('\n');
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
      return sb.toString();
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
      boolean autoDeployWasPausedBefore) {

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
          .append(status)
          .append('\n');
      sb.append("Last verified step: ").append(lastVerifiedStep.label()).append('\n');
      if (!seededVersion.isBlank()) {
        sb.append("Seeded version    : ").append(seededVersion).append('\n');
      } else if (!stablePackageFileName().isBlank()) {
        sb.append("Selected package  : ").append(stablePackageFileName()).append('\n');
      }
      if (!hardwareSerial.isBlank()) {
        sb.append("Hardware serial   : ").append(hardwareSerial).append('\n');
      }
      if (updatedAtEpochMs > 0L) {
        sb.append("Updated           : ")
            .append(TS_FMT.format(Instant.ofEpochMilli(updatedAtEpochMs)))
            .append('\n');
      }
      if (!lastMessage.isBlank()) {
        sb.append("Note              : ").append(lastMessage).append('\n');
      }
      return sb.toString();
    }
  }

  private final Path sessionFile;
  private final LongSupplier clockMs;
  private final LocalFileSupport.WritePort writer;

  public RobotSetupStateStore(Path stateDir, LongSupplier clockMs) {
    this(stateDir, clockMs, LocalFileSupport.DEFAULT_WRITER);
  }

  RobotSetupStateStore(Path stateDir, LongSupplier clockMs, LocalFileSupport.WritePort writer) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.sessionFile = stateDir.resolve(SESSION_FILE_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
  }

  public Path sessionFile() {
    return sessionFile;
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

      RobotCodeStatus status = PackageDeployer.inspectRobotCode(recovery);
      String detectedPlatform = status != null ? safe(status.platform()) : "";
      String codeSummary =
          (status != null && status.generation() != CodeGeneration.UNREACHABLE)
              ? sanitize(status.summary())
              : "";
      IdentityResolution idRes = recovery.inspectRobotIdentity();
      String idFileRaw = "";
      try {
        String raw = recovery.readRemoteText(FluxContracts.ROBOT_IDENTITY_FILENAME);
        idFileRaw = raw != null ? raw.replace("\uFEFF", "").replace("\0", "").trim() : "";
      } catch (IOException ignored) {
      }
      String serial = "";
      try {
        serial = safe(recovery.readHardwareSerial());
      } catch (IOException ignored) {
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
          PackageDeployer.checkDeployOwnership(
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
                + " before proceeding.");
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
          "Controller matches "
              + intended
              + " ("
              + expectedPlatform
              + "). Confirm the robot is on blocks and Disabled before running setup.");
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
              "true"
                  .equalsIgnoreCase(FluxJson.optionalString(m, "autoDeployWasPausedBefore", ""))));
    } catch (IOException | IllegalArgumentException ignored) {
      return Optional.empty();
    }
  }

  public synchronized SetupSession save(SetupSession session) {
    Objects.requireNonNull(session, "session must not be null");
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
            session.autoDeployWasPausedBefore());
    try {
      if (sessionFile.getParent() != null) {
        writer.createDirectories(sessionFile.getParent());
      }
      writer.writeStringAtomic(sessionFile, formatJson(stamped), true);
    } catch (IOException ex) {
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (setup session): "
              + ex.getMessage());
    }
    return stamped;
  }

  /**
   * Starts a fresh session if the target changed, or resumes the existing session preserving its
   * highest verified step for the same robot, host, and platform.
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
    Optional<SetupSession> existing = load();
    SetupStep keepStep = SetupStep.NOT_STARTED;
    String keepDetected = "";
    String keepSerial = "";
    String keepSeeded = "";
    if (existing.isPresent()
        && existing.get().sameTarget(robotId, host, platform)
        && existing.get().status() != SessionStatus.COMPLETE
        && existing.get().status() != SessionStatus.IDENTITY_ONLY_COMPLETE
        && safe(stablePackagePath).equals(existing.get().stablePackagePath())) {
      keepStep = existing.get().lastVerifiedStep();
      keepDetected = existing.get().detectedRobotId();
      keepSerial = existing.get().hardwareSerial();
      keepSeeded = existing.get().seededVersion();
    }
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
            wasPausedBefore));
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
            current.autoDeployWasPausedBefore()));
  }

  public synchronized void clear() {
    try {
      Files.deleteIfExists(sessionFile);
    } catch (IOException ignored) {
    }
  }

  private static String formatJson(SetupSession s) {
    StringBuilder sb = new StringBuilder(512);
    sb.append("{\n");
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
