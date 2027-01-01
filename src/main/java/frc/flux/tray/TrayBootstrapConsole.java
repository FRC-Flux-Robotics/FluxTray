package frc.flux.tray;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Headless helper building and launching a visible console command for {@code --bootstrap-roborio}.
 * Required because the Windows tray shortcut runs under {@code javaw.exe} (no attached console),
 * which hides the interactive SSH password prompt in {@link RobotBootstrapper}.
 */
final class TrayBootstrapConsole {

  private static final Pattern SAFE_HOST_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]*$");
  static final String LAPTOP_CHECK_LAUNCHER_NAME = "check-laptop.cmd";
  static final String DRIVE_ENTRY_LAUNCHER_NAME = "Start-Practice.cmd";

  private TrayBootstrapConsole() {}

  static boolean isSafeHostOrBlank(String host) {
    return host == null || host.isBlank() || SAFE_HOST_PATTERN.matcher(host.trim()).matches();
  }

  static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }

  /** Builds validated {@code FluxTray.jar --bootstrap-roborio ...} arguments without executing. */
  static List<String> buildBootstrapArgs(
      Path jarPath, String robotId, String host, String platform, Path stablePackageZip) {
    return buildBootstrapArgs(jarPath, robotId, host, platform, stablePackageZip, null);
  }

  /** Builds validated bootstrap args, optionally forwarding {@code --state-dir} for journaling. */
  static List<String> buildBootstrapArgs(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir) {
    return buildBootstrapArgs(
        jarPath, robotId, host, platform, stablePackageZip, stateDir, false, false);
  }

  static List<String> buildBootstrapArgs(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      boolean identityOnly,
      boolean allowSerialReplacement) {
    return buildBootstrapArgs(
        jarPath,
        robotId,
        host,
        platform,
        stablePackageZip,
        stateDir,
        null,
        null,
        null,
        null,
        null,
        identityOnly,
        allowSerialReplacement);
  }

  static List<String> buildBootstrapArgs(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      String expectedSerial,
      String attemptId,
      boolean identityOnly,
      boolean allowSerialReplacement) {
    Objects.requireNonNull(jarPath, "jarPath must not be null");
    String normalizedId = RobotBootstrapper.normalizeAndValidateRobotId(robotId);
    List<String> args = new ArrayList<>();
    args.add("-jar");
    args.add(jarPath.toAbsolutePath().toString());
    args.add("--bootstrap-roborio");
    args.add(normalizedId);
    if (host != null && !host.isBlank()) {
      String trimmedHost = host.trim();
      if (!SAFE_HOST_PATTERN.matcher(trimmedHost).matches()) {
        throw new IllegalArgumentException("Invalid robot host: '" + trimmedHost + "'");
      }
      args.add("--host");
      args.add(trimmedHost);
    }
    args.add("systemcore-2027".equalsIgnoreCase(platform) ? "--systemcore" : "--roborio");
    if (identityOnly) {
      args.add("--identity-only");
    } else if (stablePackageZip != null && !stablePackageZip.toString().isBlank()) {
      args.add("--package");
      args.add(stablePackageZip.toAbsolutePath().toString());
    }
    if (allowSerialReplacement) {
      args.add("--allow-serial-replacement");
    }
    if (expectedSerial != null && !expectedSerial.isBlank()) {
      String normSerial = RobotSetupStateStore.normalizeHardwareSerial(expectedSerial);
      if (!normSerial.matches("^[0-9A-F]{4,32}$")) {
        throw new IllegalArgumentException(
            "Invalid expected hardware serial: '" + expectedSerial + "'");
      }
      args.add("--expected-serial");
      args.add(normSerial);
    }
    if (stateDir != null && !stateDir.toString().isBlank()) {
      args.add("--state-dir");
      args.add(stateDir.toAbsolutePath().toString());
    }
    if (hubDir != null && !hubDir.toString().isBlank()) {
      args.add("--hub");
      args.add(hubDir.toAbsolutePath().toString());
    }
    if (logsDir != null && !logsDir.toString().isBlank()) {
      args.add("--logs-dir");
      args.add(logsDir.toAbsolutePath().toString());
    }
    if (dsLogDir != null && !dsLogDir.toString().isBlank()) {
      args.add("--ds-logs");
      args.add(dsLogDir.toAbsolutePath().toString());
    }
    if (attemptId != null && !attemptId.isBlank()) {
      if (!AttemptJournal.isSafeAttemptId(attemptId)) {
        throw new IllegalArgumentException("Invalid attempt ID: '" + attemptId + "'");
      }
      args.add("--attempt-id");
      args.add(attemptId.trim());
    }
    return List.copyOf(args);
  }

  /** Formats a copy-pasteable command line for non-Windows hosts or unpacked runs. */
  static String formatDisplayCommand(
      Path javaExe,
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip) {
    return formatDisplayCommand(javaExe, jarPath, robotId, host, platform, stablePackageZip, null);
  }

  static String formatDisplayCommand(
      Path javaExe,
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir) {
    return formatDisplayCommand(
        javaExe, jarPath, robotId, host, platform, stablePackageZip, stateDir, false, false);
  }

  static String formatDisplayCommand(
      Path javaExe,
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      boolean identityOnly,
      boolean allowSerialReplacement) {
    return formatDisplayCommand(
        javaExe,
        jarPath,
        robotId,
        host,
        platform,
        stablePackageZip,
        stateDir,
        null,
        null,
        null,
        null,
        null,
        identityOnly,
        allowSerialReplacement);
  }

  static String formatDisplayCommand(
      Path javaExe,
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      String expectedSerial,
      String attemptId,
      boolean identityOnly,
      boolean allowSerialReplacement) {
    List<String> args =
        buildBootstrapArgs(
            jarPath,
            robotId,
            host,
            platform,
            stablePackageZip,
            stateDir,
            hubDir,
            logsDir,
            dsLogDir,
            expectedSerial,
            attemptId,
            identityOnly,
            allowSerialReplacement);
    StringBuilder sb = new StringBuilder();
    sb.append(quoteForDisplay(javaExe.toString()));
    for (String arg : args) {
      sb.append(' ').append(quoteForDisplay(arg));
    }
    return sb.toString();
  }

  static String buildWindowsRunScript(Path javaExe, List<String> args) {
    StringBuilder argLine = new StringBuilder();
    for (String arg : args) {
      argLine.append(' ').append(UpdateSwapLauncher.quoteWindowsBatchArg(arg));
    }
    return "@echo off\r\n"
        + "chcp 65001 >nul\r\n"
        + "setlocal DisableDelayedExpansion\r\n"
        + "set \"JAVA_EXE="
        + UpdateSwapLauncher.escapeWindowsBatchSetValue(javaExe.toString())
        + "\"\r\n"
        + "echo FLUX 10413 - Initialize Robot\r\n"
        + "echo If prompted for the virgin roboRIO lvuser password, press Enter.\r\n"
        + "echo.\r\n"
        + "\"%JAVA_EXE%\""
        + argLine
        + "\r\n"
        + "echo.\r\n"
        + "echo Finished (exit code %ERRORLEVEL%). Close this window when done.\r\n";
  }

  static String buildWindowsLauncherScript() {
    // Runs from tempDir via ProcessBuilder.directory so neither script path passes through
    // cmd.exe quoting or %VAR% re-expansion.
    return "@echo off\r\n"
        + "setlocal DisableDelayedExpansion\r\n"
        + "start \"FLUX 10413 Initialize Robot\" cmd.exe /d /k call \"run-bootstrap.cmd\"\r\n";
  }

  static Process launchInWindowsConsole(
      Path jarPath, String robotId, String host, String platform, Path stablePackageZip)
      throws IOException {
    return launchInWindowsConsole(jarPath, robotId, host, platform, stablePackageZip, null);
  }

  /** Opens a new visible Windows Command Prompt running {@code --bootstrap-roborio}. */
  static Process launchInWindowsConsole(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir)
      throws IOException {
    return launchInWindowsConsole(
        jarPath, robotId, host, platform, stablePackageZip, stateDir, false, false);
  }

  static Process launchInWindowsConsole(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      boolean identityOnly,
      boolean allowSerialReplacement)
      throws IOException {
    return launchInWindowsConsole(
        jarPath,
        robotId,
        host,
        platform,
        stablePackageZip,
        stateDir,
        null,
        null,
        null,
        null,
        null,
        identityOnly,
        allowSerialReplacement);
  }

  static Process launchInWindowsConsole(
      Path jarPath,
      String robotId,
      String host,
      String platform,
      Path stablePackageZip,
      Path stateDir,
      Path hubDir,
      Path logsDir,
      Path dsLogDir,
      String expectedSerial,
      String attemptId,
      boolean identityOnly,
      boolean allowSerialReplacement)
      throws IOException {
    if (!isWindows()) {
      throw new UnsupportedOperationException("Visible console launch is only wired for Windows.");
    }
    if (!identityOnly && stablePackageZip != null && !Files.isRegularFile(stablePackageZip)) {
      throw new IOException("STABLE package not found: " + stablePackageZip);
    }
    Path javaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    List<String> args =
        buildBootstrapArgs(
            jarPath,
            robotId,
            host,
            platform,
            stablePackageZip,
            stateDir,
            hubDir,
            logsDir,
            dsLogDir,
            expectedSerial,
            attemptId,
            identityOnly,
            allowSerialReplacement);
    return launchArgsInWindowsConsole(javaExe, args);
  }

  /** Builds validated args for the separate mentor-only {@code --install-ssh-key} prerequisite. */
  static List<String> buildInstallSshKeyArgs(
      Path jarPath, String host, String platform, Path stateDir, String attemptId) {
    Objects.requireNonNull(jarPath, "jarPath must not be null");
    List<String> args = new ArrayList<>();
    args.add("-jar");
    args.add(jarPath.toAbsolutePath().toString());
    args.add("--install-ssh-key");
    if (host != null && !host.isBlank()) {
      String trimmedHost = host.trim();
      if (!SAFE_HOST_PATTERN.matcher(trimmedHost).matches()) {
        throw new IllegalArgumentException("Invalid robot host: '" + trimmedHost + "'");
      }
      args.add("--host");
      args.add(trimmedHost);
    }
    args.add("systemcore-2027".equalsIgnoreCase(platform) ? "--systemcore" : "--roborio");
    if (stateDir != null && !stateDir.toString().isBlank()) {
      args.add("--state-dir");
      args.add(stateDir.toAbsolutePath().toString());
    }
    if (attemptId != null && !attemptId.isBlank()) {
      if (!AttemptJournal.isSafeAttemptId(attemptId)) {
        throw new IllegalArgumentException("Invalid attempt ID: '" + attemptId + "'");
      }
      args.add("--attempt-id");
      args.add(attemptId.trim());
    }
    return List.copyOf(args);
  }

  static String formatInstallSshKeyCommand(
      Path javaExe, Path jarPath, String host, String platform, Path stateDir, String attemptId) {
    List<String> args = buildInstallSshKeyArgs(jarPath, host, platform, stateDir, attemptId);
    StringBuilder sb = new StringBuilder();
    sb.append(quoteForDisplay(javaExe.toString()));
    for (String arg : args) {
      sb.append(' ').append(quoteForDisplay(arg));
    }
    return sb.toString();
  }

  static Process launchInstallSshKeyInWindowsConsole(
      Path jarPath, String host, String platform, Path stateDir, String attemptId)
      throws IOException {
    if (!isWindows()) {
      throw new UnsupportedOperationException("Visible console launch is only wired for Windows.");
    }
    Path javaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    return launchArgsInWindowsConsole(
        javaExe, buildInstallSshKeyArgs(jarPath, host, platform, stateDir, attemptId));
  }

  private static Process launchArgsInWindowsConsole(Path javaExe, List<String> args)
      throws IOException {
    Path tempDir = Files.createTempDirectory("fluxtray-init-");
    Path runScript = tempDir.resolve("run-bootstrap.cmd");
    Path launchScript = tempDir.resolve("launch-bootstrap.cmd");
    Files.writeString(runScript, buildWindowsRunScript(javaExe, args), StandardCharsets.UTF_8);
    Files.writeString(launchScript, buildWindowsLauncherScript(), StandardCharsets.UTF_8);
    Process proc =
        new ProcessBuilder("cmd.exe", "/d", "/c", "launch-bootstrap.cmd")
            .directory(tempDir.toFile())
            .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("NUL")))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      if (proc.waitFor(5L, java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue() != 0) {
        throw new IOException(
            "Windows console launcher exited with code " + proc.exitValue() + ".");
      }
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted waiting for console launcher.", ie);
    }
    return proc;
  }

  /** Locates the standalone zero-Java laptop check launcher next to the JAR, repo, or Hub. */
  static Optional<Path> findLaptopCheckLauncher(Path runningJarPath, Path hubDir) {
    return findLaptopCheckLauncher(runningJarPath, hubDir, false);
  }

  /**
   * Locates the standalone zero-Java launcher. When {@code localOnly} is {@code true} (used by Get
   * Ready), checks only the directory containing the running JAR so routine checks never fall back
   * to a working-directory checkout or Google Drive.
   */
  static Optional<Path> findLaptopCheckLauncher(
      Path runningJarPath, Path hubDir, boolean localOnly) {
    List<Path> candidates = new ArrayList<>();
    if (runningJarPath != null && runningJarPath.getParent() != null) {
      Path jarDir = runningJarPath.toAbsolutePath().getParent();
      candidates.add(jarDir.resolve(LAPTOP_CHECK_LAUNCHER_NAME));
      candidates.add(jarDir.resolve(DRIVE_ENTRY_LAUNCHER_NAME));
      if (!localOnly && jarDir.getParent() != null) {
        candidates.add(jarDir.getParent().resolve("scripts").resolve(LAPTOP_CHECK_LAUNCHER_NAME));
      }
    }
    if (!localOnly) {
      candidates.add(Path.of("scripts", LAPTOP_CHECK_LAUNCHER_NAME));
      if (hubDir != null) {
        candidates.add(hubDir.resolve(DRIVE_ENTRY_LAUNCHER_NAME));
        candidates.add(hubDir.resolve(LAPTOP_CHECK_LAUNCHER_NAME));
      }
    }
    for (Path cand : candidates) {
      if (Files.isRegularFile(cand)) {
        return Optional.of(cand.toAbsolutePath().normalize());
      }
    }
    return Optional.empty();
  }

  static String buildWindowsLaptopCheckLaunchScript(Path launcherDir, String launcherFileName) {
    return buildWindowsLaptopCheckLaunchScript(launcherDir, launcherFileName, "");
  }

  static String buildWindowsLaptopCheckLaunchScript(
      Path launcherDir, String launcherFileName, String modeArg) {
    return buildWindowsLaptopCheckLaunchScript(
        launcherDir, launcherFileName, modeArg, null, null, null, null, 0L);
  }

  static String buildWindowsLaptopCheckLaunchScript(
      Path launcherDir,
      String launcherFileName,
      String modeArg,
      Path installDir,
      Path stateDir,
      Path hubDir,
      String laptopId,
      long launchEpochMs) {
    Objects.requireNonNull(launcherDir, "launcherDir must not be null");
    if (launcherFileName == null
        || launcherFileName.isBlank()
        || launcherFileName.contains("/")
        || launcherFileName.contains("\\")
        || launcherFileName.contains("\"")) {
      throw new IllegalArgumentException("Invalid launcher filename: " + launcherFileName);
    }
    String cleanMode = modeArg == null ? "" : modeArg.trim();
    if (!cleanMode.isEmpty()
        && !"--get-ready".equals(cleanMode)
        && !"--init-repair".equals(cleanMode)) {
      throw new IllegalArgumentException("Unsupported launcher mode argument: " + modeArg);
    }
    String title =
        "--get-ready".equals(cleanMode)
            ? "FLUX 10413 Get Ready"
            : ("--init-repair".equals(cleanMode)
                ? "FLUX 10413 Initialize/Repair"
                : "FLUX 10413 Check Laptop");
    String suffix = cleanMode.isEmpty() ? "" : " " + cleanMode + " --interactive";
    StringBuilder sb = new StringBuilder(384);
    sb.append("@echo off\r\n");
    sb.append("setlocal DisableDelayedExpansion\r\n");
    appendBatchSetPath(sb, "CHECK_DIR", launcherDir);
    appendBatchSetPath(sb, "FLUX_INSTALL_DIR", installDir);
    appendBatchSetPath(sb, "FLUX_STATE_DIR", stateDir);
    appendBatchSetPath(sb, "FLUX_HUB_DIR", hubDir);
    if (laptopId != null && !laptopId.isBlank()) {
      sb.append("set \"FLUX_LAPTOP_ID=")
          .append(UpdateSwapLauncher.escapeWindowsBatchSetValue(laptopId.trim()))
          .append("\"\r\n");
    }
    if ("--get-ready".equals(cleanMode) && launchEpochMs > 0L) {
      sb.append("set \"FLUX_LAUNCH_EPOCH_MS=").append(launchEpochMs).append("\"\r\n");
    }
    sb.append("cd /d \"%CHECK_DIR%\"\r\n");
    sb.append("start \"")
        .append(title)
        .append("\" cmd.exe /d /k call \"")
        .append(launcherFileName)
        .append("\"")
        .append(suffix)
        .append("\r\n");
    return sb.toString();
  }

  private static void appendBatchSetPath(StringBuilder sb, String varName, Path path) {
    if (path == null) {
      return;
    }
    sb.append("set \"")
        .append(varName)
        .append("=")
        .append(UpdateSwapLauncher.escapeWindowsBatchSetValue(path.toAbsolutePath().toString()))
        .append("\"\r\n");
  }

  /** Opens the standalone zero-Java {@code check-laptop.cmd} launcher in a visible console. */
  static Process launchLaptopCheckInWindowsConsole(Path launcherCmd) throws IOException {
    return launchLaptopCheckInWindowsConsole(launcherCmd, "");
  }

  static Process launchLaptopCheckInWindowsConsole(Path launcherCmd, String modeArg)
      throws IOException {
    return launchLaptopCheckInWindowsConsole(launcherCmd, modeArg, null, null, null, null);
  }

  static Process launchLaptopCheckInWindowsConsole(
      Path launcherCmd,
      String modeArg,
      Path installDir,
      Path stateDir,
      Path hubDir,
      String laptopId)
      throws IOException {
    if (!isWindows()) {
      throw new UnsupportedOperationException("Laptop check launcher is only wired for Windows.");
    }
    if (launcherCmd == null || !Files.isRegularFile(launcherCmd)) {
      throw new IOException("Launcher not found: " + launcherCmd);
    }
    Path norm = launcherCmd.toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("fluxtray-check-");
    Path launchScript = tempDir.resolve("launch-check.cmd");
    Files.writeString(
        launchScript,
        buildWindowsLaptopCheckLaunchScript(
            norm.getParent(),
            norm.getFileName().toString(),
            modeArg,
            installDir,
            stateDir,
            hubDir,
            laptopId,
            System.currentTimeMillis()),
        StandardCharsets.UTF_8);
    // Invoke bare filename from tempDir so %TEMP% paths containing '&' cannot split cmd.exe.
    return new ProcessBuilder("cmd.exe", "/d", "/c", "launch-check.cmd")
        .directory(tempDir.toFile())
        .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("NUL")))
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
  }

  private static String quoteForDisplay(String token) {
    if (token.isEmpty()) {
      return "\"\"";
    }
    boolean needsQuotes = false;
    for (int i = 0; i < token.length(); i++) {
      char c = token.charAt(i);
      if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '&' || c == ';') {
        needsQuotes = true;
        break;
      }
    }
    return needsQuotes ? '"' + token.replace("\"", "\\\"") + '"' : token;
  }
}
