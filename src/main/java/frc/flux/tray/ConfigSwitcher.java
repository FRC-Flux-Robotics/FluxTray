package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Atomic {@code FluxFig} config pusher, {@code STABLE}/{@code EXPERIMENTAL} behavioral preset
 * switcher, live-tuning toggle, and tuning snapshot promoter for {@code FluxTray.jar}.
 */
public final class ConfigSwitcher {

  /**
   * Backup of {@code deploy/configs} captured before the first behavioral preset overwrite on a
   * controller that does not yet have {@code jars/prev_stable_deploy/configs/parameters.csv}.
   */
  public static final String PRE_PRESET_BASE_DIR = "jars/prev_preset_base_configs";

  public static final String LAST_STABLE_CONFIG_SHA_FILE = "jars/last_stable_config_sha.txt";

  private static final String PREV_STABLE_CONFIGS_DIR = "jars/prev_stable_deploy/configs";

  public static final double MIN_LINEAR_SPEED_MPS = 0.25;
  public static final double MAX_LINEAR_SPEED_MPS = 6.0;
  public static final double MIN_ANGULAR_SPEED_RAD_PER_SEC = 0.5;
  public static final double MAX_ANGULAR_SPEED_RAD_PER_SEC = 12.0;

  private static final Pattern LEADING_ORDER_PREFIX = Pattern.compile("^\\d+[_-]+");
  private static final Pattern TRAILING_SPEED_TOKEN =
      Pattern.compile("(?i)[_-]+\\d+(?:[p.]\\d+)?(?:mps|radps)$");
  private static final Pattern WORD_SPLIT = Pattern.compile("[_-]+");

  /** Validated driving speed limits shown in plain language ({@code TRAY-UX-09}). */
  public record SpeedCaps(
      Double maxLinearSpeedMps, Double maxAngularSpeedRadPerSec, Double joystickSensitivity) {

    public boolean isEmpty() {
      return maxLinearSpeedMps == null
          && maxAngularSpeedRadPerSec == null
          && joystickSensitivity == null;
    }

    public Double effectiveFullStickMps() {
      if (maxLinearSpeedMps == null) {
        return null;
      }
      double scale = joystickSensitivity != null ? joystickSensitivity : 1.0;
      return maxLinearSpeedMps * scale;
    }

    public String formatPlain() {
      if (isEmpty()) {
        return "base speed cap";
      }
      List<String> parts = new ArrayList<>();
      if (maxLinearSpeedMps != null) {
        parts.add(String.format(Locale.ROOT, "max %.1f m/s", maxLinearSpeedMps));
      }
      if (maxAngularSpeedRadPerSec != null) {
        parts.add(String.format(Locale.ROOT, "%.1f rad/s turn", maxAngularSpeedRadPerSec));
      }
      String base = String.join(", ", parts);
      if (maxLinearSpeedMps != null
          && joystickSensitivity != null
          && Math.abs(joystickSensitivity - 1.0) > 1e-6) {
        base += String.format(Locale.ROOT, " (~%.1f m/s full stick)", effectiveFullStickMps());
      } else if (base.isEmpty() && joystickSensitivity != null) {
        base = String.format(Locale.ROOT, "stick scale %.2f", joystickSensitivity);
      }
      return base;
    }
  }

  /** Whether the displayed active driving settings were confirmed from the robot. */
  public enum ValueVerification {
    VERIFIED("Verified on robot"),
    UNVERIFIED("Unverified — not confirmed after restart"),
    UNKNOWN("Unknown — connect robot to read");

    private final String label;

    ValueVerification(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  /** Active vs proposed driving settings snapshot rendered without raw CSV filenames. */
  public record DrivingSettingsSnapshot(
      String activePresetRaw,
      String activePresetPlain,
      String activeChannel,
      ValueVerification activeVerification,
      SpeedCaps activeCaps,
      String activeSourceDetail,
      String proposedPresetPlain,
      SpeedCaps proposedCaps,
      String proposedSourceDetail,
      String restartImpactNote) {

    public boolean hasProposed() {
      return proposedPresetPlain != null && !proposedPresetPlain.isBlank();
    }

    public String formatHeaderLine() {
      StringBuilder sb = new StringBuilder();
      if (activeVerification == ValueVerification.UNKNOWN) {
        sb.append("Unknown (connect robot to read current cap)");
      } else {
        sb.append(activePresetPlain);
        if (activeCaps != null && !activeCaps.isEmpty()) {
          sb.append(" — ").append(activeCaps.formatPlain());
        } else {
          sb.append(" — cap not read");
        }
        sb.append(
            activeVerification == ValueVerification.VERIFIED ? " [Verified]" : " [Unverified]");
      }
      if (hasProposed()) {
        sb.append(" | Proposed: ").append(proposedPresetPlain);
        if (proposedCaps != null && !proposedCaps.isEmpty()) {
          sb.append(" (").append(proposedCaps.formatPlain()).append(')');
        }
      }
      return sb.toString();
    }

    public String formatPlainSummary() {
      StringBuilder sb = new StringBuilder(320);
      sb.append("Active (on robot): ").append(activePresetPlain).append('\n');
      sb.append("  Status         : ").append(activeVerification.label()).append('\n');
      if (activeChannel != null && !activeChannel.isBlank()) {
        sb.append("  Channel        : ").append(activeChannel).append('\n');
      }
      sb.append("  Speed cap      : ")
          .append(
              activeCaps != null && !activeCaps.isEmpty()
                  ? activeCaps.formatPlain()
                  : "Not read yet")
          .append('\n');
      if (activeSourceDetail != null && !activeSourceDetail.isBlank()) {
        sb.append("  Detail         : ").append(activeSourceDetail).append('\n');
      }
      if (hasProposed()) {
        sb.append("\nProposed (not active yet): ").append(proposedPresetPlain).append('\n');
        if (proposedCaps != null && !proposedCaps.isEmpty()) {
          sb.append("  Proposed cap   : ").append(proposedCaps.formatPlain()).append('\n');
        }
        if (proposedSourceDetail != null && !proposedSourceDetail.isBlank()) {
          sb.append("  Detail         : ").append(proposedSourceDetail).append('\n');
        }
      }
      sb.append("\nRestart & reset guide:\n");
      sb.append("  - Changing a preset restarts robot code (~30-60 s); keeps the robot program.\n");
      sb.append(
          "  - Settings reset (Reset Settings to STABLE): resets driving settings only, keeps"
              + " current robot code (~30-60 s restart).\n");
      sb.append(
          "  - Full restore (Restore Stable Code and Settings): replaces BOTH robot code and"
              + " settings from prev_stable (~30-60 s restart).\n");
      if (restartImpactNote != null && !restartImpactNote.isBlank()) {
        sb.append("  - Note: ").append(restartImpactNote).append('\n');
      }
      return sb.toString();
    }
  }

  /** Behavioral delta preset CSV discovered under {@code code/configs/presets/*.csv}. */
  public record ConfigPresetInfo(
      String name,
      String plainName,
      String displayName,
      Path filePath,
      SpeedCaps speedCaps,
      boolean valid,
      String validationError) {

    public ConfigPresetInfo(String name, String displayName, Path filePath) {
      this(name, formatPlainPresetName(name), displayName, filePath, null, true, "");
    }
  }

  /** Outcome of switching the connected robot's active config channel or behavioral preset. */
  public record ConfigSwitchResult(
      String robotId, String channel, String preset, FluxFig.Mode mode, String configSha256) {}

  private final RobotSafetyLockout lockout;

  public ConfigSwitcher(RobotSafetyLockout lockout) {
    this.lockout = lockout;
  }

  /**
   * Scans {@code <codeDir>/configs/presets/*.csv} for behavioral delta presets shown in the {@code
   * Config} menu.
   */
  public static List<ConfigPresetInfo> discoverBehavioralPresets(Path codeDir) {
    if (codeDir == null) {
      return List.of();
    }
    Path presetsDir = codeDir.resolve("configs").resolve("presets");
    if (!Files.isDirectory(presetsDir)) {
      return List.of();
    }
    List<ConfigPresetInfo> presets = new ArrayList<>();
    try (Stream<Path> s = Files.list(presetsDir)) {
      for (Path p :
          s.filter(Files::isRegularFile)
              .sorted(Comparator.comparing(f -> f.getFileName().toString()))
              .toList()) {
        String fileName = p.getFileName().toString();
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.startsWith(".") || !lower.endsWith(".csv")) {
          continue;
        }
        String stem = fileName.substring(0, fileName.length() - 4);
        presets.add(inspectPresetFile(stem, p));
      }
    } catch (IOException ignored) {
    }
    return presets;
  }

  /** Converts a preset CSV filename stem or directive name into a plain-English label. */
  public static String formatPlainPresetName(String rawName) {
    if (rawName == null || rawName.isBlank() || "unknown".equalsIgnoreCase(rawName.trim())) {
      return "Unknown";
    }
    String trimmed = rawName.trim();
    if ("STABLE".equalsIgnoreCase(trimmed)) {
      return "Stable (Locked Base)";
    }
    if ("live-tuning".equalsIgnoreCase(trimmed)) {
      return "Live Tuning";
    }
    String stripped = LEADING_ORDER_PREFIX.matcher(trimmed).replaceFirst("");
    stripped = TRAILING_SPEED_TOKEN.matcher(stripped).replaceFirst("").trim();
    if (stripped.isEmpty()) {
      return trimmed;
    }
    StringBuilder out = new StringBuilder();
    for (String token : WORD_SPLIT.split(stripped)) {
      if (token.isEmpty()) {
        continue;
      }
      if (out.length() > 0) {
        out.append(' ');
      }
      out.append(Character.toUpperCase(token.charAt(0)));
      if (token.length() > 1) {
        out.append(token.substring(1).toLowerCase(Locale.ROOT));
      }
    }
    return out.length() > 0 ? out.toString() : trimmed;
  }

  /** Inspects a preset CSV offline, validating behavioral keys and FluxFig speed bounds. */
  public static ConfigPresetInfo inspectPresetFile(String stem, Path filePath) {
    String plain = formatPlainPresetName(stem);
    try {
      String text = Files.readString(filePath, StandardCharsets.UTF_8);
      Map<String, String> deltas = parseSimpleKeyValueCsv(text);
      if (deltas.isEmpty()) {
        return invalidPreset(stem, plain, filePath, "preset has no parameter rows");
      }
      Double maxLin = null;
      Double maxAng = null;
      Double joySens = null;
      for (Map.Entry<String, String> e : deltas.entrySet()) {
        String key = e.getKey();
        String val = e.getValue();
        if (FluxFig.isStructuralParameterKey(key)) {
          return invalidPreset(stem, plain, filePath, "cannot modify hardware parameter " + key);
        }
        String norm = normalizeKey(key);
        if ("maxlinearspeedmps".equals(norm)) {
          maxLin = parseBounded(key, val, MIN_LINEAR_SPEED_MPS, MAX_LINEAR_SPEED_MPS, "m/s");
        } else if ("maxangularspeedradpersec".equals(norm)) {
          maxAng =
              parseBounded(
                  key, val, MIN_ANGULAR_SPEED_RAD_PER_SEC, MAX_ANGULAR_SPEED_RAD_PER_SEC, "rad/s");
        } else if ("joysticksensitivity".equals(norm)) {
          joySens = parsePositive(key, val);
        }
      }
      SpeedCaps caps = new SpeedCaps(maxLin, maxAng, joySens);
      String display = plain + " — " + caps.formatPlain() + " " + TrayLabels.PRESET_PRACTICE_SUFFIX;
      return new ConfigPresetInfo(stem, plain, display, filePath, caps, true, "");
    } catch (IOException | IllegalArgumentException ex) {
      String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      return invalidPreset(stem, plain, filePath, err);
    }
  }

  /** Parses effective validated speed caps from a robot's {@code parameters.csv}. */
  public static SpeedCaps parseEffectiveSpeedCaps(String parametersCsvText, String profile) {
    if (parametersCsvText == null || parametersCsvText.isBlank()) {
      return null;
    }
    List<String> lines = new ArrayList<>();
    for (String raw : parametersCsvText.split("\\R")) {
      String t = raw.replace("\uFEFF", "").trim();
      if (!t.isEmpty() && !t.startsWith("#")) {
        lines.add(t);
      }
    }
    if (lines.size() < 2) {
      return null;
    }
    String[] headers = splitCsvRow(lines.get(0));
    int defaultIdx = -1;
    int baseIdx = -1;
    int overlayIdx = -1;
    String normProf = profile == null ? "" : profile.trim();
    String baseProf =
        normProf.contains(":") ? normProf.substring(0, normProf.indexOf(':')) : normProf;
    for (int i = 1; i < headers.length; i++) {
      String h = headers[i].trim();
      if ("DEFAULT".equalsIgnoreCase(h)) {
        defaultIdx = i;
      } else if (!normProf.isEmpty() && h.equalsIgnoreCase(normProf)) {
        overlayIdx = i;
      } else if (!baseProf.isEmpty() && h.equalsIgnoreCase(baseProf)) {
        baseIdx = i;
      }
    }
    if (defaultIdx < 0 && baseIdx < 0 && overlayIdx < 0) {
      return null;
    }
    Map<String, String> resolved = new LinkedHashMap<>();
    for (int r = 1; r < lines.size(); r++) {
      String[] cols = splitCsvRow(lines.get(r));
      if (cols.length < 2) {
        continue;
      }
      String key = cols[0].trim();
      if (key.isEmpty()) {
        continue;
      }
      String val = "";
      if (defaultIdx >= 0 && defaultIdx < cols.length && !cols[defaultIdx].trim().isEmpty()) {
        val = cols[defaultIdx].trim();
      }
      if (baseIdx >= 0 && baseIdx < cols.length && !cols[baseIdx].trim().isEmpty()) {
        val = cols[baseIdx].trim();
      }
      if (overlayIdx >= 0 && overlayIdx < cols.length && !cols[overlayIdx].trim().isEmpty()) {
        val = cols[overlayIdx].trim();
      }
      if (!val.isEmpty()) {
        resolved.put(normalizeKey(key), val);
      }
    }
    try {
      Double lin =
          resolved.containsKey("maxlinearspeedmps")
              ? parseBounded(
                  "maxLinearSpeedMps",
                  resolved.get("maxlinearspeedmps"),
                  MIN_LINEAR_SPEED_MPS,
                  MAX_LINEAR_SPEED_MPS,
                  "m/s")
              : null;
      Double ang =
          resolved.containsKey("maxangularspeedradpersec")
              ? parseBounded(
                  "maxAngularSpeedRadPerSec",
                  resolved.get("maxangularspeedradpersec"),
                  MIN_ANGULAR_SPEED_RAD_PER_SEC,
                  MAX_ANGULAR_SPEED_RAD_PER_SEC,
                  "rad/s")
              : null;
      Double joy =
          resolved.containsKey("joysticksensitivity")
              ? parsePositive("joystickSensitivity", resolved.get("joysticksensitivity"))
              : null;
      SpeedCaps caps = new SpeedCaps(lin, ang, joy);
      return caps.isEmpty() ? null : caps;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  public static String previewPresetSwitch(
      ConfigPresetInfo preset, DrivingSettingsSnapshot current) {
    String activeDesc =
        current != null ? current.formatHeaderLine() : "Unknown (connect robot first)";
    String capDesc =
        preset.speedCaps() != null ? preset.speedCaps().formatPlain() : "base speed cap";
    return "Switch driving settings to: "
        + preset.plainName()
        + "?\n\n"
        + "Current (active): "
        + activeDesc
        + "\nProposed        : "
        + preset.plainName()
        + " — "
        + capDesc
        + " [Practice / EXPERIMENTAL]\n"
        + "What changes    : Settings only (keeps the currently installed robot code).\n"
        + "Restart impact  : Restarts robot code (~30-60 s). Robot must be Disabled and off"
        + " FMS.\n\n"
        + "Pending logs are backed up first. Use 'Reset Settings to STABLE' to undo settings, or"
        + " 'Restore Stable Code and Settings' for a full code + settings restore.";
  }

  public static String previewSettingsReset(DrivingSettingsSnapshot current) {
    String activeDesc =
        current != null ? current.formatHeaderLine() : "Unknown (connect robot first)";
    return "Reset driving settings to Stable (Locked Base)?\n\n"
        + "Current (active): "
        + activeDesc
        + "\nWhat changes    : Settings reset ONLY — keeps the currently installed robot code JAR."
        + " Clears any practice preset and locks dashboard tuning off.\n"
        + "Full restore    : To replace BOTH robot code and settings, cancel and choose 'Restore"
        + " Stable Code and Settings'.\n"
        + "Restart impact  : Restarts robot code (~30-60 s). Robot must be Disabled and off FMS.";
  }

  private static ConfigPresetInfo invalidPreset(
      String stem, String plain, Path filePath, String error) {
    return new ConfigPresetInfo(
        stem, plain, plain + " — INVALID: " + error, filePath, null, false, error);
  }

  private static Map<String, String> parseSimpleKeyValueCsv(String text) {
    Map<String, String> out = new LinkedHashMap<>();
    boolean sawHeader = false;
    for (String raw : text.split("\\R")) {
      String line = raw.replace("\uFEFF", "").trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      String[] cols = splitCsvRow(line);
      if (cols.length < 2) {
        throw new IllegalArgumentException("expected 'key,DEFAULT' or 'key,value' CSV");
      }
      String key = cols[0].trim();
      String val = cols[1].trim();
      if (!sawHeader) {
        if (!"key".equalsIgnoreCase(key) && !"parameter".equalsIgnoreCase(key)) {
          throw new IllegalArgumentException("missing 'key,DEFAULT' or 'key,value' header");
        }
        sawHeader = true;
        continue;
      }
      if (!key.isEmpty() && !val.isEmpty()) {
        out.put(key, val);
      }
    }
    return out;
  }

  private static String[] splitCsvRow(String line) {
    List<String> cells = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean inQuotes = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '"') {
        if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
          cur.append('"');
          i++;
        } else {
          inQuotes = !inQuotes;
        }
      } else if (c == ',' && !inQuotes) {
        cells.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    cells.add(cur.toString());
    return cells.toArray(new String[0]);
  }

  private static String normalizeKey(String key) {
    return key.replace("_", "").replace(" ", "").toLowerCase(Locale.ROOT);
  }

  private static double parseBounded(String key, String raw, double min, double max, String unit) {
    double v = parseFinite(key, raw);
    if (v < min || v > max) {
      throw new IllegalArgumentException(
          key + "=" + raw + " outside " + min + "–" + max + " " + unit);
    }
    return v;
  }

  private static double parsePositive(String key, String raw) {
    double v = parseFinite(key, raw);
    if (v <= 0.0) {
      throw new IllegalArgumentException(key + "=" + raw + " must be > 0");
    }
    return v;
  }

  private static double parseFinite(String key, String raw) {
    try {
      double v = Double.parseDouble(raw.trim());
      if (!Double.isFinite(v)) {
        throw new IllegalArgumentException(key + " must be finite");
      }
      return v;
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException(key + "=" + raw + " is not a number");
    }
  }

  /** Parses sorted {@code <ROBOT_ID>:<overlay>} header columns matching {@code robotId}. */
  public static List<String> discoverProfileOverlays(String parametersCsvText, String robotId) {
    if (parametersCsvText == null || parametersCsvText.isBlank()) {
      return List.of();
    }
    String baseId = FluxContracts.normalizeRobotId(robotId);
    String header = null;
    for (String line : parametersCsvText.split("\\R")) {
      String trimmed = line.replace("\uFEFF", "").trim();
      if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
        header = trimmed;
        break;
      }
    }
    if (header == null) {
      return List.of();
    }
    Set<String> overlays = new TreeSet<>();
    String[] cols = header.split(",", -1);
    for (int i = 1; i < cols.length; i++) {
      String cell = cols[i].trim();
      if (cell.length() >= 2 && cell.startsWith("\"") && cell.endsWith("\"")) {
        cell = cell.substring(1, cell.length() - 1).trim();
      }
      if (cell.indexOf(':') < 0) {
        continue;
      }
      try {
        String validated = RobotFileOps.validateProfileBaseOrThrow(cell);
        if (validated.startsWith(baseId + ":")) {
          overlays.add(validated);
        }
      } catch (IllegalArgumentException ignored) {
      }
    }
    return List.copyOf(overlays);
  }

  /** Reads {@code deploy/configs/parameters.csv} and returns overlays for the connected robot. */
  public List<String> listRemoteProfileOverlays(RobotFileOps robot) throws IOException {
    if (!robot.isReachable()) {
      throw new IOException("Robot is unreachable (" + robot.controllerPlatform() + ").");
    }
    String robotId = robot.resolveIdentifiedProfileOrThrow(null);
    String paramsCsv = robot.readRemoteText("deploy/configs/parameters.csv");
    if (paramsCsv == null || paramsCsv.isBlank()) {
      return List.of();
    }
    return discoverProfileOverlays(paramsCsv, robotId);
  }

  /**
   * Atomically pushes {@code FluxFig} CSV configs in {@link FluxFig.Mode#PRODUCTION} mode after
   * local {@link FluxFig#validateStrict()}, snapshots the rollback ring, and restarts robot code.
   */
  public String pushFluxFigConfigs(Path configDir, String activeProfileOverlay, RobotFileOps robot)
      throws IOException {
    return pushFluxFigConfigs(configDir, activeProfileOverlay, FluxFig.Mode.PRODUCTION, robot);
  }

  /**
   * Atomically pushes the full {@code FluxFig} CSV directory + {@code active-profile.txt} as a
   * single staged directory swap after computing full-directory {@code ConfigSHA256}, snapshots the
   * rollback ring, clears any stale tuned snapshot, and restarts robot code.
   */
  public String pushFluxFigConfigs(
      Path configDir, String activeProfileOverlay, FluxFig.Mode mode, RobotFileOps robot)
      throws IOException {
    if (activeProfileOverlay != null && !activeProfileOverlay.isBlank()) {
      RobotFileOps.validateProfileBaseOrThrow(activeProfileOverlay);
    }
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow(
            "pushFluxFigConfigs:" + activeProfileOverlay + ":" + mode);
    try (lease) {
      robot.assertRobotDisabledForTransfer("pushFluxFigConfigs");
      String effectiveProfile = robot.resolveIdentifiedProfileOrThrow(activeProfileOverlay);
      Path stagedDir = Files.createTempDirectory("fluxtray-cfg-push-");
      try {
        copyAllCsvFiles(configDir, stagedDir);
        if (!Files.isRegularFile(stagedDir.resolve("parameters.csv"))) {
          throw new IOException(
              "Config directory is missing required parameters.csv: " + configDir);
        }
        FluxFig fig = new FluxFig(stagedDir);
        fig.setActiveProfile(effectiveProfile);
        List<String> violations = fig.validateStrict();
        if (!violations.isEmpty()) {
          throw new IllegalStateException("FluxFig safety gate blocked config push: " + violations);
        }
        String sha = fig.getConfigSha256();
        String channel = (mode == FluxFig.Mode.TUNING) ? "EXPERIMENTAL" : "STABLE";
        String preset = (mode == FluxFig.Mode.TUNING) ? "live-tuning" : "STABLE";
        String directive =
            FluxFig.formatActiveProfileDirective(effectiveProfile, mode, sha, channel, preset);
        Files.writeString(
            stagedDir.resolve(FluxFig.ACTIVE_PROFILE_FILE), directive, StandardCharsets.UTF_8);

        PackageDeployer.snapshotRollbackRingForConfigChange(robot);
        robot.replaceRemoteDirectoryAtomic(stagedDir, "deploy/configs");
        if (mode == FluxFig.Mode.PRODUCTION) {
          refreshLockedBaseFromLiveConfigs(robot, sha);
        }
        robot.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
        robot.restartRobotCode();
        return sha;
      } finally {
        PackageDeployer.deleteRecursively(stagedDir);
      }
    }
  }

  /**
   * Restores the robot's locked {@code STABLE} config base from {@code
   * jars/prev_stable_deploy/configs} (or {@link #PRE_PRESET_BASE_DIR}), locks {@code
   * Mode.PRODUCTION}, clears any temporary tuned snapshot, and restarts robot code.
   */
  public ConfigSwitchResult switchToStableConfig(RobotFileOps robot) throws IOException {
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("switchToStableConfig");
    try (lease) {
      robot.assertRobotDisabledForTransfer("switchToStableConfig");
      String robotId = robot.resolveIdentifiedProfileOrThrow(null);
      String baseDir;
      if (robot.remoteFileExists(PREV_STABLE_CONFIGS_DIR + "/parameters.csv")) {
        baseDir = PREV_STABLE_CONFIGS_DIR;
      } else if (robot.remoteFileExists(PRE_PRESET_BASE_DIR + "/parameters.csv")) {
        baseDir = PRE_PRESET_BASE_DIR;
      } else {
        throw new IOException(
            "Cannot restore STABLE config: neither "
                + PREV_STABLE_CONFIGS_DIR
                + "/parameters.csv nor "
                + PRE_PRESET_BASE_DIR
                + "/parameters.csv exists on robot. Deploy a clean STABLE .fluxpkg.zip first.");
      }

      Map<String, String> baseCsvs = loadRemoteCsvDirectory(robot, baseDir);
      String sha = validateAndHashRemoteCsvs(baseCsvs, robotId);
      assertLockedBaseMatchesLastStableHash(robot, baseDir, sha);
      String directive =
          FluxFig.formatActiveProfileDirective(
              robotId, FluxFig.Mode.PRODUCTION, sha, "STABLE", "STABLE");
      replaceRemoteConfigsAtomic(baseCsvs, directive, robot);
      robot.writeRemoteText(LAST_STABLE_CONFIG_SHA_FILE, sha + "\n");
      robot.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
      robot.restartRobotCode();
      return new ConfigSwitchResult(robotId, "STABLE", "STABLE", FluxFig.Mode.PRODUCTION, sha);
    }
  }

  /**
   * Merges a behavioral delta preset CSV onto the connected robot's locked hardware base, validates
   * the complete config set strictly locally, atomically replaces {@code deploy/configs}, clears
   * stale tuned snapshots, and restarts robot code.
   */
  public ConfigSwitchResult switchToBehavioralPreset(
      Path presetCsv, FluxFig.Mode mode, RobotFileOps robot) throws IOException {
    if (presetCsv == null || !Files.isRegularFile(presetCsv)) {
      throw new IOException("Behavioral preset CSV not found: " + presetCsv);
    }
    FluxFig.Mode effectiveMode = (mode != null) ? mode : FluxFig.Mode.PRODUCTION;
    String fileName = presetCsv.getFileName().toString();
    String presetName =
        fileName.toLowerCase(Locale.ROOT).endsWith(".csv")
            ? fileName.substring(0, fileName.length() - 4)
            : fileName;
    String presetText = Files.readString(presetCsv, StandardCharsets.UTF_8);

    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("switchToBehavioralPreset:" + presetName);
    try (lease) {
      robot.assertRobotDisabledForTransfer("switchToBehavioralPreset:" + presetName);
      String robotId = robot.resolveIdentifiedProfileOrThrow(null);
      String baseDir = resolveOrSnapshotPresetBaseDir(robot);
      Map<String, String> baseCsvs = loadRemoteCsvDirectory(robot, baseDir);
      String baseParams = baseCsvs.get("parameters.csv");
      if (baseParams == null || baseParams.isBlank()) {
        throw new IOException("Robot has no base parameters.csv under " + baseDir);
      }
      String baseSha = validateAndHashRemoteCsvs(baseCsvs, robotId);
      assertLockedBaseMatchesLastStableHash(robot, baseDir, baseSha);

      String mergedParams =
          FluxFig.mergeBehavioralPresetParametersCsv(baseParams, presetText, robotId);
      Map<String, String> candidateCsvs = new LinkedHashMap<>(baseCsvs);
      candidateCsvs.put("parameters.csv", mergedParams);
      String mergedSha = validateAndHashRemoteCsvs(candidateCsvs, robotId);

      String directive =
          FluxFig.formatActiveProfileDirective(
              robotId, effectiveMode, mergedSha, "EXPERIMENTAL", presetName);
      replaceRemoteConfigsAtomic(candidateCsvs, directive, robot);
      robot.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
      robot.restartRobotCode();
      return new ConfigSwitchResult(robotId, "EXPERIMENTAL", presetName, effectiveMode, mergedSha);
    }
  }

  /**
   * Switches the connected robot into {@code Mode.TUNING} ({@code channel=EXPERIMENTAL}) without
   * modifying CSVs or {@code jars/prev_stable_deploy/}, preserving any active behavioral preset
   * name in {@code active-profile.txt}, wipes any stale tuned snapshot, and restarts robot code.
   */
  public ConfigSwitchResult switchToLiveTuning(RobotFileOps robot) throws IOException {
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("switchToLiveTuning");
    try (lease) {
      robot.assertRobotDisabledForTransfer("switchToLiveTuning");
      String robotId = robot.resolveIdentifiedProfileOrThrow(null);
      Map<String, String> remoteCsvs = loadRemoteCsvDirectory(robot, "deploy/configs");
      String sha =
          remoteCsvs.containsKey("parameters.csv")
              ? validateAndHashRemoteCsvs(remoteCsvs, robotId)
              : "";
      String existingRaw = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
      FluxFig.ActiveProfileDirective existing =
          (existingRaw != null && !existingRaw.isBlank())
              ? FluxFig.parseActiveProfileDirective(existingRaw)
              : null;
      String preset = hasBehavioralPreset(existing) ? existing.preset().trim() : "live-tuning";
      robot.writeRemoteText(
          "deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE,
          FluxFig.formatActiveProfileDirective(
              robotId, FluxFig.Mode.TUNING, sha, "EXPERIMENTAL", preset));
      robot.deleteRemoteFile(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
      robot.restartRobotCode();
      return new ConfigSwitchResult(robotId, "EXPERIMENTAL", preset, FluxFig.Mode.TUNING, sha);
    }
  }

  /**
   * Switches {@code deploy/configs/active-profile.txt} between {@link FluxFig.Mode#PRODUCTION} and
   * {@link FluxFig.Mode#TUNING}, preserving the robot's actual identity and any active {@code
   * EXPERIMENTAL} behavioral preset, and restarts robot code so boot-time gains reload.
   */
  public FluxFig.ActiveProfileDirective switchActiveMode(
      String activeProfileOverlay,
      FluxFig.Mode mode,
      String expectedConfigSha256,
      RobotFileOps robot)
      throws IOException {
    if (activeProfileOverlay != null && !activeProfileOverlay.isBlank()) {
      RobotFileOps.validateProfileBaseOrThrow(activeProfileOverlay);
    }
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("switchActiveMode:" + activeProfileOverlay + ":" + mode);
    try (lease) {
      robot.assertRobotDisabledForTransfer("switchActiveMode");
      String profile = activeProfileOverlay;
      String sha = expectedConfigSha256;
      FluxFig.ActiveProfileDirective existing = null;
      String existingRaw = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
      if (existingRaw != null && !existingRaw.isBlank()) {
        existing = FluxFig.parseActiveProfileDirective(existingRaw);
        if (profile == null || profile.isBlank()) {
          String existingProfile = existing.profile();
          if (existingProfile != null && !"DEFAULT".equalsIgnoreCase(existingProfile.trim())) {
            profile = existingProfile;
          }
        }
        if (sha == null || sha.isBlank()) {
          sha = existing.expectedConfigSha256();
        }
      }
      String effectiveProfile = robot.resolveIdentifiedProfileOrThrow(profile);
      String channel;
      String preset;
      if (hasBehavioralPreset(existing)) {
        channel = "EXPERIMENTAL";
        preset = existing.preset().trim();
      } else {
        channel = (mode == FluxFig.Mode.TUNING) ? "EXPERIMENTAL" : "STABLE";
        preset = (mode == FluxFig.Mode.TUNING) ? "live-tuning" : "STABLE";
      }
      String directive =
          FluxFig.formatActiveProfileDirective(effectiveProfile, mode, sha, channel, preset);
      robot.writeRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE, directive);
      robot.restartRobotCode();
      return FluxFig.parseActiveProfileDirective(directive);
    }
  }

  /**
   * Harvests the remote tuned snapshot, promotes {@code vN+1}, atomically pushes CSVs, and
   * restarts.
   */
  public FluxFig.ReleaseEntry promoteRemoteTuningSnapshot(
      Path hubConfigsDir, String author, String notes, RobotFileOps robot) throws IOException {
    String remoteTmpPath = FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH;
    String snapshotText;
    String activeProfile;
    RobotSafetyLockout.TransferLease readLease =
        lockout.beginTransferLeaseOrThrow("promoteRemoteTuningSnapshot");
    try (readLease) {
      robot.assertRobotDisabledForTransfer("promoteRemoteTuningSnapshot");
      snapshotText = robot.readRemoteText(remoteTmpPath);
      if (snapshotText == null || snapshotText.isBlank()) {
        throw new IOException("No tuned snapshot found on robot at " + remoteTmpPath);
      }
      FluxFig parsedSnapshot = FluxFig.fromEffectiveSnapshot(snapshotText);
      activeProfile = robot.resolveIdentifiedProfileOrThrow(parsedSnapshot.getActiveProfile());
    }

    FluxFig.ReleaseEntry release =
        FluxFig.promoteSnapshotToDirectory(snapshotText, hubConfigsDir, author, notes);

    RobotSafetyLockout.TransferLease pushLease =
        lockout.beginTransferLeaseOrThrow("finalizePromotedRelease:" + release.version());
    try (pushLease) {
      robot.assertRobotDisabledForTransfer("finalizePromotedRelease");
      String directive =
          FluxFig.formatActiveProfileDirective(
              activeProfile, FluxFig.Mode.PRODUCTION, release.configSha256(), "STABLE", "STABLE");
      replaceRemoteConfigsFromLocalDirAtomic(hubConfigsDir, directive, robot);
      refreshLockedBaseFromLiveConfigs(robot, release.configSha256());
      robot.deleteRemoteFile(remoteTmpPath);
      robot.restartRobotCode();
    }
    return release;
  }

  private static boolean hasBehavioralPreset(FluxFig.ActiveProfileDirective directive) {
    return directive != null
        && directive.preset() != null
        && !directive.preset().isBlank()
        && !"STABLE".equalsIgnoreCase(directive.preset().trim())
        && !"live-tuning".equalsIgnoreCase(directive.preset().trim());
  }

  private static void refreshLockedBaseFromLiveConfigs(RobotFileOps robot, String stableSha)
      throws IOException {
    boolean hasPrevStable = robot.remoteFileExists(PREV_STABLE_CONFIGS_DIR + "/parameters.csv");
    if (hasPrevStable) {
      if (!robot.copyRemoteDirectory("deploy/configs", PREV_STABLE_CONFIGS_DIR)) {
        throw new IOException(
            "Failed to refresh " + PREV_STABLE_CONFIGS_DIR + " after STABLE config push.");
      }
    }
    if (!hasPrevStable || robot.remoteFileExists(PRE_PRESET_BASE_DIR + "/parameters.csv")) {
      if (!robot.copyRemoteDirectory("deploy/configs", PRE_PRESET_BASE_DIR)) {
        throw new IOException(
            "Failed to refresh " + PRE_PRESET_BASE_DIR + " after STABLE config push.");
      }
    }
    if (stableSha != null && !stableSha.isBlank()) {
      robot.writeRemoteText(LAST_STABLE_CONFIG_SHA_FILE, stableSha.trim() + "\n");
    }
  }

  /**
   * Recomputes and records {@link #LAST_STABLE_CONFIG_SHA_FILE} from a remote configs directory.
   */
  static void refreshLastStableHashFromRemoteDir(RobotFileOps robot, String remoteConfigsDir)
      throws IOException {
    if (!robot.remoteFileExists(remoteConfigsDir + "/parameters.csv")) {
      return;
    }
    Map<String, String> csvs = loadRemoteCsvDirectory(robot, remoteConfigsDir);
    Path tempDir = Files.createTempDirectory("fluxtray-stable-sha-");
    try {
      for (Map.Entry<String, String> e : csvs.entrySet()) {
        Files.writeString(tempDir.resolve(e.getKey()), e.getValue(), StandardCharsets.UTF_8);
      }
      String sha = new FluxFig(tempDir).getConfigSha256();
      robot.writeRemoteText(LAST_STABLE_CONFIG_SHA_FILE, sha + "\n");
    } finally {
      PackageDeployer.deleteRecursively(tempDir);
    }
  }

  private static void assertLockedBaseMatchesLastStableHash(
      RobotFileOps robot, String baseDir, String baseSha) throws IOException {
    String existingRaw = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
    if (existingRaw != null && !existingRaw.isBlank()) {
      FluxFig.ActiveProfileDirective existing = FluxFig.parseActiveProfileDirective(existingRaw);
      if ("STABLE".equalsIgnoreCase(existing.channel())
          && existing.expectedConfigSha256() != null
          && !existing.expectedConfigSha256().isBlank()
          && !baseSha.equalsIgnoreCase(existing.expectedConfigSha256().trim())) {
        throw new IllegalStateException(
            "Refusing config switch: locked base "
                + baseDir
                + " hash ("
                + baseSha
                + ") differs from robot's running STABLE config hash ("
                + existing.expectedConfigSha256().trim()
                + "). Re-push STABLE configs or deploy a clean STABLE package first.");
      }
    }
    String recordedStableSha = robot.readRemoteText(LAST_STABLE_CONFIG_SHA_FILE);
    if (recordedStableSha != null && !recordedStableSha.isBlank()) {
      String expected = recordedStableSha.trim();
      if (!baseSha.equalsIgnoreCase(expected)) {
        throw new IllegalStateException(
            "Refusing config switch: locked base "
                + baseDir
                + " hash ("
                + baseSha
                + ") differs from last STABLE config hash ("
                + expected
                + "). Re-push STABLE configs or deploy a clean STABLE package first.");
      }
    }
  }

  private static String resolveOrSnapshotPresetBaseDir(RobotFileOps robot) throws IOException {
    if (robot.remoteFileExists(PREV_STABLE_CONFIGS_DIR + "/parameters.csv")) {
      return PREV_STABLE_CONFIGS_DIR;
    }
    if (robot.remoteFileExists(PRE_PRESET_BASE_DIR + "/parameters.csv")) {
      return PRE_PRESET_BASE_DIR;
    }
    if (!robot.remoteFileExists("deploy/configs/parameters.csv")) {
      throw new IOException("Robot has no base parameters.csv under deploy/configs");
    }
    if (!robot.copyRemoteDirectory("deploy/configs", PRE_PRESET_BASE_DIR)) {
      throw new IOException(
          "Failed to snapshot deploy/configs into "
              + PRE_PRESET_BASE_DIR
              + " before applying behavioral preset.");
    }
    return PRE_PRESET_BASE_DIR;
  }

  private static Map<String, String> loadRemoteCsvDirectory(
      RobotFileOps robot, String remoteConfigsDir) throws IOException {
    Map<String, String> csvs = new LinkedHashMap<>();
    List<String> names = new ArrayList<>(robot.listRemoteCsvFiles(remoteConfigsDir));
    if (!names.contains("parameters.csv")) {
      names.add("parameters.csv");
    }
    for (String fallbackName :
        List.of(
            "mechanisms.csv",
            "swerve_modules.csv",
            "cameras.csv",
            "batteries.csv",
            "range_table.csv")) {
      if (!names.contains(fallbackName)) {
        names.add(fallbackName);
      }
    }
    names.sort(String::compareTo);
    for (String name : names) {
      String content = robot.readRemoteText(remoteConfigsDir + "/" + name);
      if (content != null && !content.isBlank()) {
        csvs.put(name, content);
      }
    }
    return csvs;
  }

  private static String validateAndHashRemoteCsvs(
      Map<String, String> csvFiles, String activeProfile) throws IOException {
    if (!csvFiles.containsKey("parameters.csv")) {
      throw new IOException("Robot config directory is missing required parameters.csv");
    }
    Path tempDir = Files.createTempDirectory("fluxtray-cfg-validate-");
    try {
      for (Map.Entry<String, String> e : csvFiles.entrySet()) {
        Files.writeString(tempDir.resolve(e.getKey()), e.getValue(), StandardCharsets.UTF_8);
      }
      FluxFig fig = new FluxFig(tempDir);
      fig.setActiveProfile(activeProfile);
      List<String> violations = fig.validateStrict();
      if (!violations.isEmpty()) {
        throw new IllegalStateException("FluxFig safety gate blocked config switch: " + violations);
      }
      return fig.getConfigSha256();
    } finally {
      PackageDeployer.deleteRecursively(tempDir);
    }
  }

  private static void replaceRemoteConfigsAtomic(
      Map<String, String> csvFiles, String activeProfileDirective, RobotFileOps robot)
      throws IOException {
    Path stagedDir = Files.createTempDirectory("fluxtray-cfg-stage-");
    try {
      for (Map.Entry<String, String> e : csvFiles.entrySet()) {
        Files.writeString(stagedDir.resolve(e.getKey()), e.getValue(), StandardCharsets.UTF_8);
      }
      Files.writeString(
          stagedDir.resolve(FluxFig.ACTIVE_PROFILE_FILE),
          activeProfileDirective,
          StandardCharsets.UTF_8);
      robot.replaceRemoteDirectoryAtomic(stagedDir, "deploy/configs");
    } finally {
      PackageDeployer.deleteRecursively(stagedDir);
    }
  }

  private static void replaceRemoteConfigsFromLocalDirAtomic(
      Path configDir, String activeProfileDirective, RobotFileOps robot) throws IOException {
    Path stagedDir = Files.createTempDirectory("fluxtray-cfg-push-");
    try {
      copyAllCsvFiles(configDir, stagedDir);
      Files.writeString(
          stagedDir.resolve(FluxFig.ACTIVE_PROFILE_FILE),
          activeProfileDirective,
          StandardCharsets.UTF_8);
      robot.replaceRemoteDirectoryAtomic(stagedDir, "deploy/configs");
    } finally {
      PackageDeployer.deleteRecursively(stagedDir);
    }
  }

  private static void copyAllCsvFiles(Path configDir, Path stagedDir) throws IOException {
    try (Stream<Path> s = Files.list(configDir)) {
      for (Path csv :
          s.filter(Files::isRegularFile)
              .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
              .sorted()
              .toList()) {
        Files.copy(csv, stagedDir.resolve(csv.getFileName()));
      }
    }
  }
}
