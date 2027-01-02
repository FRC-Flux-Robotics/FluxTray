package frc.flux.tray;

import frc.flux.tray.PackageDeployer.CodeGeneration;
import frc.flux.tray.PackageDeployer.DeployStamp;
import frc.flux.tray.PackageDeployer.RecoveryCopyStatus;
import frc.flux.tray.PackageDeployer.RobotCodeStatus;
import frc.flux.tray.RobotFileOps.HeartbeatStatus;
import frc.flux.tray.RobotFileOps.IdentityResolution;
import frc.flux.tray.RobotFileOps.LogErrorScanResult;
import frc.flux.tray.RobotFileOps.RemoteFileWithMtime;
import frc.flux.tray.RobotFileOps.RobotDiagnostics;
import frc.flux.tray.RobotTransport.ExecResult;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-SSH-call batched read-only status and SHA-256 probe for roboRIO and SystemCore. Uses a
 * per-call random nonce in section delimiters so remote file content cannot forge boundaries, and
 * fails closed when output starts with the probe header but lacks its trailing end marker.
 *
 * <p>Strictly headless (zero AWT/Swing imports).
 */
final class RemoteStatusProbe {

  static final String META_HEADER_PREFIX = "FLUX_BATCH_PROBE_V1:";
  static final String HASH_HEADER_PREFIX = "FLUX_BATCH_HASH_V1:";
  static final String EMPTY_FILE_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
  static final Duration HASH_TIMEOUT =
      Duration.ofSeconds(SshRobotTransport.COMMAND_TIMEOUT_SEC * 3L);

  private RemoteStatusProbe() {}

  /** All read-only controller metadata gathered in a single SSH invocation (no JAR hashing). */
  record MetadataSnapshot(
      String architecture,
      String identityRaw,
      String hardwareSerial,
      RobotHeartbeatGuard.HeartbeatSample heartbeatSample,
      String heartbeatError,
      String activeJarPath,
      String deployStampRaw,
      DeployStamp deployStamp,
      String activeProfileRaw,
      boolean prevStableJarExists,
      boolean prevStableDirExists,
      DeployStamp prevStableStamp,
      boolean prevStableParamsReadable,
      String lastStableConfigSha,
      RemoteFileWithMtime runMetaInternal,
      RemoteFileWithMtime runMetaUsb,
      RobotDiagnostics diagnostics,
      LogErrorScanResult logScan,
      boolean identityUnreadable,
      boolean deployStampUnreadable,
      boolean activeProfileUnreadable) {

    RemoteFileWithMtime newestRunMeta() {
      if (runMetaUsb != null
          && runMetaUsb.exists()
          && (runMetaInternal == null
              || !runMetaInternal.exists()
              || runMetaUsb.mtimeEpochSec() > runMetaInternal.mtimeEpochSec())) {
        return runMetaUsb;
      }
      return runMetaInternal != null ? runMetaInternal : new RemoteFileWithMtime(false, -1L, "");
    }

    HeartbeatStatus heartbeatStatus() {
      return heartbeatSample != null ? heartbeatSample.status() : HeartbeatStatus.absent();
    }

    RobotCodeStatus toRobotCodeStatus(String platform) {
      HeartbeatStatus hb = heartbeatStatus();
      CodeGeneration gen;
      if (deployStamp != null) {
        gen = CodeGeneration.FLUX_2027_PACKAGE;
      } else if (hb != null && hb.present()) {
        gen = CodeGeneration.FLUX_2027_UNSTAMPED;
      } else {
        gen = CodeGeneration.LEGACY_OR_NON_FLUX;
      }
      return new RobotCodeStatus(
          gen,
          platform,
          activeJarPath,
          hb,
          deployStamp,
          prevStableJarExists,
          diagnostics != null ? diagnostics : RobotDiagnostics.empty());
    }

    IdentityResolution toIdentityResolution() {
      if (identityUnreadable) {
        return new IdentityResolution(
            RobotFileOps.UNKNOWN_ROBOT_IDENTITY,
            FluxContracts.ROBOT_IDENTITY_FILENAME + " is unreadable");
      }
      return RobotFileOps.inspectRobotIdentityFromValues(identityRaw, heartbeatStatus());
    }

    RecoveryCopyStatus toQuickRecoveryCopyStatus() {
      return evaluateRecovery(prevStableJarExists, prevStableDirExists, true);
    }

    RecoveryCopyStatus toFullRecoveryCopyStatus(HashSnapshot hashes) {
      boolean jarOk =
          hashes != null
              && hashes.prevJarSha() != null
              && !EMPTY_FILE_SHA256.equalsIgnoreCase(hashes.prevJarSha());
      boolean dirOk = hashes != null && hashes.prevDeploySha() != null;
      return evaluateRecovery(jarOk, dirOk, false);
    }

    private RecoveryCopyStatus evaluateRecovery(
        boolean jarReadable, boolean deployReadable, boolean quick) {
      if (!jarReadable && !deployReadable) {
        return new RecoveryCopyStatus(
            "MISSING", "jars/prev_stable.jar and jars/prev_stable_deploy are absent or unreadable");
      }
      boolean stampValid =
          prevStableStamp != null
              && !prevStableStamp.packageName().isBlank()
              && !prevStableStamp.gitSha().isBlank()
              && "STABLE".equalsIgnoreCase(prevStableStamp.channel());
      List<String> problems = new ArrayList<>();
      if (!jarReadable) {
        problems.add("jars/prev_stable.jar missing/unreadable");
      }
      if (!deployReadable) {
        problems.add("jars/prev_stable_deploy missing/unreadable");
      }
      if (!stampValid) {
        problems.add("prev_stable_deploy/deploy-stamp.json missing/invalid");
      }
      if (!prevStableParamsReadable) {
        problems.add("prev_stable_deploy/configs/parameters.csv missing/unreadable");
      }
      if (!problems.isEmpty()) {
        return new RecoveryCopyStatus("INCOMPLETE", String.join("; ", problems));
      }
      return new RecoveryCopyStatus(
          "READABLE",
          prevStableStamp.packageName()
              + " git="
              + prevStableStamp.gitSha()
              + (prevStableStamp.configSha().isBlank() ? "" : " cfg=" + prevStableStamp.configSha())
              + (quick ? " [quick stamp]" : ""));
    }
  }

  /** Remote content SHA-256 digests gathered in a single SSH invocation (L2 full verify). */
  record HashSnapshot(
      String activeJarSha, String liveDeploySha, String prevJarSha, String prevDeploySha) {}

  static String newNonce() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }

  static String sectionMarker(String nonce, String name) {
    return "@@FLUX_SEC_" + nonce + ":" + name + "@@";
  }

  static String endMarker(String nonce) {
    return "@@FLUX_END_" + nonce + "@@";
  }

  static String unreadableMarker(String nonce) {
    return "@@FLUX_UNREADABLE_" + nonce + "@@";
  }

  static String buildMetadataScript(String remoteHomeDir, String heartbeatPath, String nonce) {
    String home = remoteHomeDir != null ? remoteHomeDir : "/home/lvuser";
    StringBuilder sb = new StringBuilder(2048);
    sb.append("printf '").append(META_HEADER_PREFIX).append("%s\\n' ").append(q(nonce));
    sb.append("; u=")
        .append(q(unreadableMarker(nonce)))
        .append(
            "; c(){ if [ -e \"$1\" ]||[ -L \"$1\" ];then [ -f \"$1\" ]&&[ -r \"$1\" ]&&cat"
                + " \"$1\" 2>/dev/null||printf %s \"$u\";fi; }");
    appendSection(sb, nonce, "ARCH", "uname -m 2>/dev/null || true");
    appendSection(
        sb, nonce, "IDENTITY", "c " + q(home + "/" + FluxContracts.ROBOT_IDENTITY_FILENAME));
    appendSection(sb, nonce, "SERIAL", RobotFileOps.buildReadHardwareSerialCommand());
    appendSection(
        sb, nonce, "HEARTBEAT", RobotHeartbeatGuard.buildReadSampleCommand(heartbeatPath));
    appendSection(sb, nonce, "ROBOT_CMD", "c " + q(home + "/robotCommand"));
    appendSection(
        sb,
        nonce,
        "DEPLOY_STAMP",
        "c " + q(home + "/deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
    appendSection(
        sb,
        nonce,
        "ACTIVE_PROFILE",
        "c " + q(home + "/deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE));
    appendSection(
        sb,
        nonce,
        "PREV_JAR_EXISTS",
        "p="
            + q(home + "/jars/prev_stable.jar")
            + "; [ -f \"$p\" ]&&[ -r \"$p\" ]&&[ -s \"$p\" ]"
            + "&&echo EXISTS");
    appendSection(
        sb,
        nonce,
        "PREV_DIR_EXISTS",
        "p="
            + q(home + "/jars/prev_stable_deploy")
            + "; [ -d \"$p\" ]&&[ -r \"$p\" ]&&[ -x"
            + " \"$p\" ]&&echo EXISTS");
    appendSection(
        sb,
        nonce,
        "PREV_STAMP",
        "c " + q(home + "/jars/prev_stable_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
    appendSection(
        sb,
        nonce,
        "PREV_PARAMS",
        "p="
            + q(home + "/jars/prev_stable_deploy/configs/parameters.csv")
            + "; [ -f \"$p\" ]&&[ -r \"$p\" ]&&[ -s \"$p\" ]&&head -n 20 \"$p\" 2>/dev/null"
            + "||true");
    appendSection(
        sb,
        nonce,
        "LAST_STABLE_CFG_SHA",
        "c " + q(home + "/" + ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE));
    appendSection(
        sb,
        nonce,
        "RUN_META_INT",
        RobotFileOps.buildReadFileWithMtimeCommand(
            home + "/logs/" + FluxContracts.RUN_META_FILENAME));
    appendSection(
        sb,
        nonce,
        "RUN_META_USB",
        RobotFileOps.buildReadFileWithMtimeCommand("/U/logs/" + FluxContracts.RUN_META_FILENAME));
    appendSection(sb, nonce, "DIAG", RemoteDiagnosticsParser.buildDiagnosticsScript(home));
    appendSection(sb, nonce, "LOG_SCAN", RobotFileOps.buildRecentLogErrorsCommand(home, 5));
    sb.append("; printf '\\n").append(endMarker(nonce)).append("\\n'");
    return sb.toString();
  }

  static String buildHashScript(String remoteHomeDir, String activeJarFullPath, String nonce) {
    String home = remoteHomeDir != null ? remoteHomeDir : "/home/lvuser";
    StringBuilder sb = new StringBuilder(512);
    sb.append("printf '").append(HASH_HEADER_PREFIX).append("%s\\n' ").append(q(nonce));
    appendSection(
        sb,
        nonce,
        "ACTIVE_JAR_SHA",
        (activeJarFullPath != null && !activeJarFullPath.isBlank())
            ? shaIfFile(activeJarFullPath)
            : "true");
    appendSection(
        sb, nonce, "DEPLOY_MANIFEST", RobotFileOps.buildDirectoryManifestCommand(home + "/deploy"));
    appendSection(sb, nonce, "PREV_JAR_SHA", shaIfFile(home + "/jars/prev_stable.jar"));
    appendSection(
        sb,
        nonce,
        "PREV_DEPLOY_MANIFEST",
        RobotFileOps.buildDirectoryManifestCommand(home + "/jars/prev_stable_deploy"));
    sb.append("; printf '\\n").append(endMarker(nonce)).append("\\n'");
    return sb.toString();
  }

  /**
   * Executes the batched metadata probe. Returns {@link Optional#empty()} only when a stub
   * transport does not emit the batch header (so callers fall back to fail-closed individual
   * reads); throws {@link IOException} on transport error, nonce mismatch, or truncated output.
   */
  static Optional<MetadataSnapshot> captureMetadata(RobotFileOps robot) throws IOException {
    return captureMetadata(robot, RobotFileOps.COMMAND_TIMEOUT);
  }

  static Optional<MetadataSnapshot> captureMetadata(RobotFileOps robot, Duration timeout)
      throws IOException {
    Duration effective =
        (timeout != null && !timeout.isNegative() && !timeout.isZero())
            ? timeout
            : RobotFileOps.COMMAND_TIMEOUT;
    String nonce = newNonce();
    String script =
        buildMetadataScript(robot.transport().remoteHomeDir(), robot.heartbeatFilePath(), nonce);
    ExecResult res = robot.transport().exec(script, null, effective);
    if (res.exitCode() != 0) {
      throw new IOException(
          "Batched robot status probe exited " + res.exitCode() + ": " + res.stderr().trim());
    }
    Optional<Map<String, String>> parsedOpt =
        parseSections(res.stdout(), META_HEADER_PREFIX, nonce);
    if (parsedOpt.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(decodeMetadata(parsedOpt.get(), nonce));
  }

  /**
   * Executes the batched content-hash probe (active JAR, deploy/, prev_stable.jar, prev_deploy).
   */
  static Optional<HashSnapshot> captureHashes(RobotFileOps robot, String activeJarRelativeOrFull)
      throws IOException {
    return captureHashes(robot, activeJarRelativeOrFull, HASH_TIMEOUT);
  }

  static Optional<HashSnapshot> captureHashes(
      RobotFileOps robot, String activeJarRelativeOrFull, Duration timeout) throws IOException {
    Duration effective =
        (timeout != null && !timeout.isNegative() && !timeout.isZero()) ? timeout : HASH_TIMEOUT;
    String nonce = newNonce();
    String activeFull =
        (activeJarRelativeOrFull != null
                && !activeJarRelativeOrFull.isBlank()
                && !activeJarRelativeOrFull.contains(".."))
            ? robot.resolveRemotePath(activeJarRelativeOrFull)
            : "";
    String script = buildHashScript(robot.transport().remoteHomeDir(), activeFull, nonce);
    ExecResult res = robot.transport().exec(script, null, effective);
    if (res.exitCode() != 0) {
      throw new IOException(
          "Batched robot hash probe exited " + res.exitCode() + ": " + res.stderr().trim());
    }
    Optional<Map<String, String>> parsedOpt =
        parseSections(res.stdout(), HASH_HEADER_PREFIX, nonce);
    if (parsedOpt.isEmpty()) {
      return Optional.empty();
    }
    Map<String, String> sec = parsedOpt.get();
    return Optional.of(
        new HashSnapshot(
            parseShaHex(sec.get("ACTIVE_JAR_SHA")),
            RobotFileOps.parseDirectoryManifestOutput("deploy", sec.get("DEPLOY_MANIFEST")),
            parseShaHex(sec.get("PREV_JAR_SHA")),
            RobotFileOps.parseDirectoryManifestOutput(
                "jars/prev_stable_deploy", sec.get("PREV_DEPLOY_MANIFEST"))));
  }

  static Optional<Map<String, String>> parseSections(
      String rawOut, String headerPrefix, String nonce) throws IOException {
    if (rawOut == null || rawOut.isEmpty()) {
      return Optional.empty();
    }
    int firstNl = rawOut.indexOf('\n');
    String firstRaw = firstNl >= 0 ? rawOut.substring(0, firstNl) : rawOut;
    String firstLine =
        firstRaw.endsWith("\r") ? firstRaw.substring(0, firstRaw.length() - 1) : firstRaw;
    if (!firstLine.startsWith(headerPrefix)) {
      return Optional.empty();
    }
    if (!(headerPrefix + nonce).equals(firstLine)) {
      throw new IOException("Batched robot probe nonce mismatch (possible stale/replayed output)");
    }
    String secPrefix = "@@FLUX_SEC_" + nonce + ":";
    String endLine = endMarker(nonce);
    String[] lines = rawOut.split("\n", -1);
    Map<String, String> sections = new LinkedHashMap<>();
    String currentName = null;
    List<String> currentLines = new ArrayList<>();
    boolean sawEnd = false;
    for (int i = 1; i < lines.length; i++) {
      String line = lines[i];
      String markerCand = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
      if (endLine.equals(markerCand)) {
        if (currentName != null) {
          sections.put(currentName, joinTrimSeparator(currentLines));
        }
        sawEnd = true;
        break;
      }
      if (markerCand.startsWith(secPrefix)
          && markerCand.endsWith("@@")
          && markerCand.length() > secPrefix.length() + 2) {
        if (currentName != null) {
          sections.put(currentName, joinTrimSeparator(currentLines));
        }
        currentName = markerCand.substring(secPrefix.length(), markerCand.length() - 2);
        currentLines = new ArrayList<>();
      } else if (currentName != null) {
        currentLines.add(line);
      }
    }
    if (!sawEnd) {
      throw new IOException("Truncated batched robot probe output (missing end marker)");
    }
    return Optional.of(sections);
  }

  static MetadataSnapshot decodeMetadata(Map<String, String> sec) throws IOException {
    return decodeMetadata(sec, null);
  }

  static MetadataSnapshot decodeMetadata(Map<String, String> sec, String nonce) throws IOException {
    String unreadable = (nonce != null && !nonce.isEmpty()) ? unreadableMarker(nonce) : null;
    String arch = safeTrim(sec.get("ARCH"));
    boolean identityUnreadable = isUnreadable(sec.get("IDENTITY"), unreadable);
    String identityRaw = identityUnreadable ? null : emptyToNull(sec.get("IDENTITY"));
    String serial = RobotFileOps.parseHardwareSerialOutput(sec.get("SERIAL"));
    RobotHeartbeatGuard.HeartbeatSample hbSample = null;
    String hbErr = "";
    try {
      hbSample = RobotHeartbeatGuard.parseSampleOutput(nonNull(sec.get("HEARTBEAT")));
    } catch (IOException ex) {
      hbErr = ex.getMessage() != null ? ex.getMessage() : "heartbeat parse error";
    }
    String robotCmdRaw =
        isUnreadable(sec.get("ROBOT_CMD"), unreadable) ? null : emptyToNull(sec.get("ROBOT_CMD"));
    String activeJar = RobotFileOps.parseJarPathFromRobotCommand(robotCmdRaw);
    boolean deployStampUnreadable = isUnreadable(sec.get("DEPLOY_STAMP"), unreadable);
    String deployStampRaw = deployStampUnreadable ? null : emptyToNull(sec.get("DEPLOY_STAMP"));
    DeployStamp deployStamp = DeployStamp.fromJson(deployStampRaw);
    boolean activeProfileUnreadable = isUnreadable(sec.get("ACTIVE_PROFILE"), unreadable);
    String activeProfileRaw =
        activeProfileUnreadable ? null : emptyToNull(sec.get("ACTIVE_PROFILE"));
    boolean prevJarExists = nonNull(sec.get("PREV_JAR_EXISTS")).contains("EXISTS");
    boolean prevDirExists = nonNull(sec.get("PREV_DIR_EXISTS")).contains("EXISTS");
    String prevStampRaw =
        isUnreadable(sec.get("PREV_STAMP"), unreadable) ? null : emptyToNull(sec.get("PREV_STAMP"));
    DeployStamp prevStamp = DeployStamp.fromJson(prevStampRaw);
    boolean prevParamsReadable = !nonNull(sec.get("PREV_PARAMS")).isBlank();
    String lastStableCfgSha =
        isUnreadable(sec.get("LAST_STABLE_CFG_SHA"), unreadable)
            ? ""
            : safeTrim(sec.get("LAST_STABLE_CFG_SHA"));
    RemoteFileWithMtime runMetaInt =
        parseMetaSafe("logs/" + FluxContracts.RUN_META_FILENAME, sec.get("RUN_META_INT"));
    RemoteFileWithMtime runMetaUsb =
        parseMetaSafe("/U/logs/" + FluxContracts.RUN_META_FILENAME, sec.get("RUN_META_USB"));
    RobotDiagnostics diag =
        RemoteDiagnosticsParser.parseDiagnosticsOutput(nonNull(sec.get("DIAG")));
    LogErrorScanResult logScan =
        RobotFileOps.parseRecentLogErrorsOutput(nonNull(sec.get("LOG_SCAN")));
    return new MetadataSnapshot(
        arch,
        identityRaw,
        serial,
        hbSample,
        hbErr,
        activeJar,
        deployStampRaw,
        deployStamp,
        activeProfileRaw,
        prevJarExists,
        prevDirExists,
        prevStamp,
        prevParamsReadable,
        lastStableCfgSha,
        runMetaInt,
        runMetaUsb,
        diag,
        logScan,
        identityUnreadable,
        deployStampUnreadable,
        activeProfileUnreadable);
  }

  private static RemoteFileWithMtime parseMetaSafe(String rel, String raw) {
    try {
      return RobotFileOps.parseRemoteFileWithMtimeOutput(rel, raw);
    } catch (IOException ex) {
      return new RemoteFileWithMtime(false, -1L, "");
    }
  }

  private static String joinTrimSeparator(List<String> lines) {
    // split("\n", -1) already consumes the single leading '\n' before the next marker line,
    // so joining verbatim preserves whether a remote file ended with a trailing newline.
    return String.join("\n", lines);
  }

  private static void appendSection(StringBuilder sb, String nonce, String name, String cmd) {
    sb.append("; printf '\\n").append(sectionMarker(nonce, name)).append("\\n'; ").append(cmd);
  }

  private static boolean isUnreadable(String raw, String marker) {
    if (marker == null || raw == null) {
      return false;
    }
    return marker.equals(raw.trim()) || raw.endsWith(marker);
  }

  private static String shaIfFile(String fullPath) {
    String qp = q(fullPath);
    return "if [ -f " + qp + " ]; then sha256sum " + qp + " 2>/dev/null | awk '{print $1}'; fi";
  }

  private static String parseShaHex(String raw) {
    String trimmed = safeTrim(raw).toLowerCase(Locale.ROOT);
    return trimmed.matches("[0-9a-f]{64}") ? trimmed : null;
  }

  private static String q(String s) {
    return RobotFileOps.shQuote(s);
  }

  private static String nonNull(String s) {
    return s != null ? s : "";
  }

  private static String safeTrim(String s) {
    return s != null ? s.trim() : "";
  }

  private static String emptyToNull(String s) {
    return (s == null || s.isEmpty()) ? null : s;
  }
}
