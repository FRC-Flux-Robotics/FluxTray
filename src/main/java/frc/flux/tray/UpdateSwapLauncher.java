package frc.flux.tray;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * OS-specific staged JAR self-test verifier and detached swap-and-relaunch helper script generator
 * for {@link GitHubReleaseUpdater}.
 */
final class UpdateSwapLauncher {

  private UpdateSwapLauncher() {}

  static Path resolveJavaExecutable(boolean preferJavaw) {
    boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    String binName = isWindows ? (preferJavaw ? "javaw.exe" : "java.exe") : "java";
    Path candidate = Path.of(System.getProperty("java.home"), "bin", binName);
    if (Files.isRegularFile(candidate)) {
      return candidate;
    }
    return Path.of(binName);
  }

  static boolean runJarSelfTest(Path javaExe, Path stagedJar) throws IOException {
    return runJarSelfTest(javaExe, stagedJar, Duration.ofSeconds(20));
  }

  static boolean runJarSelfTest(Path javaExe, Path stagedJar, Duration timeout) throws IOException {
    Process p =
        new ProcessBuilder(
                javaExe.toString(),
                "-Djava.awt.headless=true",
                "-jar",
                stagedJar.toAbsolutePath().toString(),
                "--self-test")
            .redirectErrorStream(true)
            .start();
    Thread drainer =
        new Thread(
            () -> {
              try (InputStream in = p.getInputStream()) {
                in.transferTo(OutputStream.nullOutputStream());
              } catch (IOException ignored) {
              }
            },
            "fluxtray-selftest-drain");
    drainer.setDaemon(true);
    drainer.start();
    try {
      long timeoutMs = Math.max(1L, timeout.toMillis());
      boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
      if (!finished) {
        SshRobotTransport.destroyProcessTree(p);
        return false;
      }
      drainer.join(2_000L);
      return p.exitValue() == 0;
    } catch (InterruptedException e) {
      SshRobotTransport.destroyProcessTree(p);
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted running staged JAR --self-test", e);
    } finally {
      SshRobotTransport.destroyProcessTree(p);
      drainer.interrupt();
      try {
        drainer.join(1_000L);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  static Map<String, String> collectFluxSystemProperties() {
    Map<String, String> props = new TreeMap<>();
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith("flux.")) {
        String val = System.getProperty(name);
        if (val != null) {
          props.put(name, val);
        }
      }
    }
    return props;
  }

  static String escapeWindowsBatchSetValue(String value) {
    if (value == null) {
      return "";
    }
    return value.replace("\r", "").replace("\n", "").replace("\"", "").replace("%", "%%");
  }

  static String quoteWindowsBatchArg(String arg) {
    String safe = arg == null ? "" : arg.replace("\r", "").replace("\n", "");
    StringBuilder sb = new StringBuilder(safe.length() + 8);
    sb.append('"');
    int backslashes = 0;
    for (int i = 0; i < safe.length(); i++) {
      char c = safe.charAt(i);
      if (c == '\\') {
        backslashes++;
      } else if (c == '"') {
        // Strip embedded quotes so cmd.exe never drops out of quote mode inside batch syntax.
        for (int b = 0; b < backslashes; b++) {
          sb.append('\\');
        }
        backslashes = 0;
      } else {
        for (int b = 0; b < backslashes; b++) {
          sb.append('\\');
        }
        backslashes = 0;
        if (c == '%') {
          sb.append("%%");
        } else {
          sb.append(c);
        }
      }
    }
    for (int b = 0; b < backslashes * 2; b++) {
      sb.append('\\');
    }
    sb.append('"');
    return sb.toString();
  }

  static List<String> buildWindowsHelperLaunchCommand(Path script) {
    return List.of("cmd.exe", "/d", "/c", script.toAbsolutePath().toString());
  }

  static String buildWindowsSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs) {
    return buildWindowsSwapScript(
        oldPid,
        targetJar,
        stagedJar,
        backupJar,
        relaunchJavaExe,
        relaunchArgs,
        collectFluxSystemProperties());
  }

  static String buildWindowsSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties) {
    return buildWindowsSwapScript(
        oldPid,
        targetJar,
        stagedJar,
        backupJar,
        relaunchJavaExe,
        relaunchArgs,
        fluxJvmProperties,
        null,
        null);
  }

  static String buildWindowsSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties,
      Path verifyJavaExe,
      Path relaunchMarker) {
    StringBuilder jvmPropsBuilder = new StringBuilder();
    if (fluxJvmProperties != null) {
      for (Map.Entry<String, String> entry : new TreeMap<>(fluxJvmProperties).entrySet()) {
        jvmPropsBuilder
            .append(' ')
            .append(quoteWindowsBatchArg("-D" + entry.getKey() + "=" + entry.getValue()));
      }
    }
    StringBuilder argsBuilder = new StringBuilder();
    if (relaunchArgs != null) {
      for (String arg : relaunchArgs) {
        argsBuilder.append(' ').append(quoteWindowsBatchArg(arg));
      }
    }
    StringBuilder sb = new StringBuilder(1024);
    sb.append("@echo off\r\n")
        .append("setlocal DisableDelayedExpansion\r\n")
        .append("set \"OLD_PID=")
        .append(oldPid)
        .append("\"\r\n")
        .append("set \"TARGET=")
        .append(escapeWindowsBatchSetValue(targetJar.toAbsolutePath().toString()))
        .append("\"\r\n")
        .append("set \"STAGED=")
        .append(escapeWindowsBatchSetValue(stagedJar.toAbsolutePath().toString()))
        .append("\"\r\n")
        .append("set \"BACKUP=")
        .append(escapeWindowsBatchSetValue(backupJar.toAbsolutePath().toString()))
        .append("\"\r\n")
        .append("set \"JAVA_EXE=")
        .append(escapeWindowsBatchSetValue(relaunchJavaExe.toAbsolutePath().toString()))
        .append("\"\r\n");
    if (verifyJavaExe != null) {
      sb.append("set \"VERIFY_JAVA=")
          .append(escapeWindowsBatchSetValue(verifyJavaExe.toAbsolutePath().toString()))
          .append("\"\r\n");
    }
    if (relaunchMarker != null) {
      sb.append("set \"MARKER=")
          .append(escapeWindowsBatchSetValue(relaunchMarker.toAbsolutePath().toString()))
          .append("\"\r\n");
    }
    sb.append("for /L %%i in (1,1,20) do (\r\n")
        .append("  tasklist /FI \"PID eq %OLD_PID%\" 2>NUL | find /I \"%OLD_PID%\" >NUL\r\n")
        .append("  if errorlevel 1 goto wait_done\r\n")
        .append("  ping -n 2 127.0.0.1 >NUL\r\n")
        .append(")\r\n")
        .append(":wait_done\r\n")
        .append("set \"SWAPPED=0\"\r\n")
        .append("for /L %%r in (1,1,5) do (\r\n")
        .append("  move /Y \"%STAGED%\" \"%TARGET%\" >NUL 2>&1\r\n")
        .append("  if not errorlevel 1 (\r\n")
        .append("    set \"SWAPPED=1\"\r\n")
        .append("    goto verify_swap\r\n")
        .append("  )\r\n")
        .append("  ping -n 2 127.0.0.1 >NUL\r\n")
        .append(")\r\n")
        .append(":verify_swap\r\n");
    if (verifyJavaExe != null) {
      sb.append("if \"%SWAPPED%\"==\"1\" (\r\n")
          .append(
              "  \"%VERIFY_JAVA%\" -Djava.awt.headless=true -jar \"%TARGET%\" --self-test >NUL"
                  + " 2>&1\r\n")
          .append("  if errorlevel 1 set \"SWAPPED=0\"\r\n")
          .append(")\r\n");
    }
    sb.append(":launch\r\n")
        .append("if \"%SWAPPED%\"==\"0\" (\r\n")
        .append("  if exist \"%BACKUP%\" copy /Y \"%BACKUP%\" \"%TARGET%\" >NUL 2>&1\r\n")
        .append(")\r\n");
    if (relaunchMarker != null) {
      sb.append("if exist \"%MARKER%\" del /F /Q \"%MARKER%\" >NUL 2>&1\r\n");
    }
    String launchLine =
        "start \"\" \"%JAVA_EXE%\"" + jvmPropsBuilder + " -jar \"%TARGET%\"" + argsBuilder + "\r\n";
    sb.append(launchLine);
    if (relaunchMarker != null) {
      // Use flat goto jumps (no parenthesized block around launchLine) so ')' cannot break cmd.exe.
      // On Windows, copy /Y only succeeds if the crashed new JVM released its JAR handle.
      sb.append("if not \"%SWAPPED%\"==\"1\" goto marker_ok\r\n")
          .append("if not exist \"%BACKUP%\" goto marker_ok\r\n")
          .append("for /L %%w in (1,1,20) do (\r\n")
          .append("  if exist \"%MARKER%\" goto marker_ok\r\n")
          .append("  ping -n 2 127.0.0.1 >NUL\r\n")
          .append(")\r\n")
          .append("if exist \"%MARKER%\" goto marker_ok\r\n")
          .append("copy /Y \"%BACKUP%\" \"%TARGET%\" >NUL 2>&1\r\n")
          .append("if errorlevel 1 goto marker_ok\r\n")
          .append(launchLine)
          .append(":marker_ok\r\n");
    }
    sb.append("(goto) 2>nul & del /F /Q \"%~f0\"\r\n");
    return sb.toString();
  }

  static String buildPosixSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs) {
    return buildPosixSwapScript(
        oldPid,
        targetJar,
        stagedJar,
        backupJar,
        relaunchJavaExe,
        relaunchArgs,
        collectFluxSystemProperties());
  }

  static String buildPosixSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties) {
    return buildPosixSwapScript(
        oldPid,
        targetJar,
        stagedJar,
        backupJar,
        relaunchJavaExe,
        relaunchArgs,
        fluxJvmProperties,
        null,
        null);
  }

  static String buildPosixSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties,
      Path verifyJavaExe,
      Path relaunchMarker) {
    StringBuilder jvmPropsBuilder = new StringBuilder();
    if (fluxJvmProperties != null) {
      for (Map.Entry<String, String> entry : new TreeMap<>(fluxJvmProperties).entrySet()) {
        jvmPropsBuilder
            .append(' ')
            .append(RobotFileOps.shQuote("-D" + entry.getKey() + "=" + entry.getValue()));
      }
    }
    StringBuilder argsBuilder = new StringBuilder();
    if (relaunchArgs != null) {
      for (String arg : relaunchArgs) {
        argsBuilder.append(' ').append(RobotFileOps.shQuote(arg));
      }
    }
    String javaCmd =
        RobotFileOps.shQuote(relaunchJavaExe.toAbsolutePath().toString())
            + jvmPropsBuilder
            + " -jar \"$TARGET\""
            + argsBuilder;
    StringBuilder sb = new StringBuilder(1024);
    sb.append("#!/bin/sh\n")
        .append("OLD_PID=")
        .append(oldPid)
        .append("\nTARGET=")
        .append(RobotFileOps.shQuote(targetJar.toAbsolutePath().toString()))
        .append("\nSTAGED=")
        .append(RobotFileOps.shQuote(stagedJar.toAbsolutePath().toString()))
        .append("\nBACKUP=")
        .append(RobotFileOps.shQuote(backupJar.toAbsolutePath().toString()))
        .append("\ni=0\n")
        .append("while [ \"$i\" -lt 30 ] && kill -0 \"$OLD_PID\" 2>/dev/null; do\n")
        .append("  sleep 0.5 2>/dev/null || sleep 1\n")
        .append("  i=$((i + 1))\n")
        .append("done\n")
        .append("SWAPPED=0\n")
        .append("if mv -f \"$STAGED\" \"$TARGET\" 2>/dev/null; then\n")
        .append("  SWAPPED=1\n")
        .append("fi\n");
    if (verifyJavaExe != null) {
      sb.append("if [ \"$SWAPPED\" = \"1\" ] && ! ")
          .append(RobotFileOps.shQuote(verifyJavaExe.toAbsolutePath().toString()))
          .append(
              " -Djava.awt.headless=true -jar \"$TARGET\" --self-test </dev/null >/dev/null 2>&1;"
                  + " then\n")
          .append("  SWAPPED=0\n")
          .append("fi\n");
    }
    sb.append("if [ \"$SWAPPED\" = \"0\" ]; then\n")
        .append("  [ -f \"$BACKUP\" ] && cp -f \"$BACKUP\" \"$TARGET\" 2>/dev/null || true\n")
        .append("fi\n");
    if (relaunchMarker == null) {
      sb.append("nohup ").append(javaCmd).append(" </dev/null >/dev/null 2>&1 &\n");
    } else {
      // Use an exit-file written by a subshell because kill -0 still succeeds on zombie children.
      Path exitFile =
          relaunchMarker.resolveSibling(LaptopUpdateStateStore.RELAUNCH_EXIT_MARKER_NAME);
      sb.append("MARKER=")
          .append(RobotFileOps.shQuote(relaunchMarker.toAbsolutePath().toString()))
          .append("\nEXIT_FILE=")
          .append(RobotFileOps.shQuote(exitFile.toAbsolutePath().toString()))
          .append("\nrm -f \"$MARKER\" \"$EXIT_FILE\" 2>/dev/null || true\n")
          .append("( trap '' HUP; ")
          .append(javaCmd)
          .append("; echo $? > \"$EXIT_FILE\" ) </dev/null >/dev/null 2>&1 &\n")
          .append("if [ \"$SWAPPED\" = \"1\" ] && [ -f \"$BACKUP\" ]; then\n")
          .append("  w=0\n")
          .append(
              "  while [ \"$w\" -lt 40 ] && [ ! -f \"$MARKER\" ] && [ ! -f \"$EXIT_FILE\" ]; do\n")
          .append("    sleep 0.5 2>/dev/null || sleep 1\n")
          .append("    w=$((w + 1))\n")
          .append("  done\n")
          .append("  if [ ! -f \"$MARKER\" ] && [ -f \"$EXIT_FILE\" ]; then\n")
          .append("    cp -f \"$BACKUP\" \"$TARGET\" 2>/dev/null || true\n")
          .append("    rm -f \"$EXIT_FILE\" 2>/dev/null || true\n")
          .append("    nohup ")
          .append(javaCmd)
          .append(" </dev/null >/dev/null 2>&1 &\n")
          .append("  fi\n")
          .append("fi\n");
    }
    sb.append("rm -f \"$0\"\n");
    return sb.toString();
  }

  static void spawnPlatformSwapHelper(
      long currentPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs)
      throws IOException {
    spawnPlatformSwapHelper(
        currentPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs, null);
  }

  static void spawnPlatformSwapHelper(
      long currentPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Path relaunchMarker)
      throws IOException {
    boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    Path verifyJavaExe = resolveJavaExecutable(false);
    Map<String, String> props = collectFluxSystemProperties();
    if (isWindows) {
      Path script = Files.createTempFile("fluxtray-apply-update-", ".cmd");
      Files.writeString(
          script,
          buildWindowsSwapScript(
              currentPid,
              targetJar,
              stagedJar,
              backupJar,
              relaunchJavaExe,
              relaunchArgs,
              props,
              verifyJavaExe,
              relaunchMarker),
          StandardCharsets.UTF_8);
      File nul = new File("NUL");
      // Invoke bare filename from tempDir so %TEMP% paths containing '&' cannot split cmd.exe.
      new ProcessBuilder("cmd.exe", "/d", "/c", script.getFileName().toString())
          .directory(script.getParent().toFile())
          .redirectInput(ProcessBuilder.Redirect.from(nul))
          .redirectOutput(ProcessBuilder.Redirect.to(nul))
          .redirectError(ProcessBuilder.Redirect.to(nul))
          .start();
    } else {
      Path script = Files.createTempFile("fluxtray-apply-update-", ".sh");
      Files.writeString(
          script,
          buildPosixSwapScript(
              currentPid,
              targetJar,
              stagedJar,
              backupJar,
              relaunchJavaExe,
              relaunchArgs,
              props,
              verifyJavaExe,
              relaunchMarker),
          StandardCharsets.UTF_8);
      new ProcessBuilder("/bin/sh", script.toAbsolutePath().toString()).start();
    }
  }
}
