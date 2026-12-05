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
        p.destroyForcibly();
        return false;
      }
      drainer.join(2_000L);
      return p.exitValue() == 0;
    } catch (InterruptedException e) {
      p.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted running staged JAR --self-test", e);
    } finally {
      p.destroyForcibly();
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
        for (int b = 0; b < backslashes * 2 + 1; b++) {
          sb.append('\\');
        }
        sb.append('"');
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
    return "@echo off\r\n"
        + "setlocal DisableDelayedExpansion\r\n"
        + "set \"OLD_PID="
        + oldPid
        + "\"\r\n"
        + "set \"TARGET="
        + escapeWindowsBatchSetValue(targetJar.toAbsolutePath().toString())
        + "\"\r\n"
        + "set \"STAGED="
        + escapeWindowsBatchSetValue(stagedJar.toAbsolutePath().toString())
        + "\"\r\n"
        + "set \"BACKUP="
        + escapeWindowsBatchSetValue(backupJar.toAbsolutePath().toString())
        + "\"\r\n"
        + "set \"JAVA_EXE="
        + escapeWindowsBatchSetValue(relaunchJavaExe.toAbsolutePath().toString())
        + "\"\r\n"
        + "for /L %%i in (1,1,20) do (\r\n"
        + "  tasklist /FI \"PID eq %OLD_PID%\" 2>NUL | find /I \"%OLD_PID%\" >NUL\r\n"
        + "  if errorlevel 1 goto wait_done\r\n"
        + "  ping -n 2 127.0.0.1 >NUL\r\n"
        + ")\r\n"
        + ":wait_done\r\n"
        + "set \"SWAPPED=0\"\r\n"
        + "for /L %%r in (1,1,5) do (\r\n"
        + "  move /Y \"%STAGED%\" \"%TARGET%\" >NUL 2>&1\r\n"
        + "  if not errorlevel 1 (\r\n"
        + "    set \"SWAPPED=1\"\r\n"
        + "    goto launch\r\n"
        + "  )\r\n"
        + "  ping -n 2 127.0.0.1 >NUL\r\n"
        + ")\r\n"
        + ":launch\r\n"
        + "if \"%SWAPPED%\"==\"0\" (\r\n"
        + "  if exist \"%BACKUP%\" copy /Y \"%BACKUP%\" \"%TARGET%\" >NUL 2>&1\r\n"
        + ")\r\n"
        + "start \"\" \"%JAVA_EXE%\""
        + jvmPropsBuilder
        + " -jar \"%TARGET%\""
        + argsBuilder
        + "\r\n"
        + "(goto) 2>nul & del /F /Q \"%~f0\"\r\n";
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
    return "#!/bin/sh\n"
        + "OLD_PID="
        + oldPid
        + "\n"
        + "TARGET="
        + RobotFileOps.shQuote(targetJar.toAbsolutePath().toString())
        + "\n"
        + "STAGED="
        + RobotFileOps.shQuote(stagedJar.toAbsolutePath().toString())
        + "\n"
        + "BACKUP="
        + RobotFileOps.shQuote(backupJar.toAbsolutePath().toString())
        + "\n"
        + "i=0\n"
        + "while [ \"$i\" -lt 30 ] && kill -0 \"$OLD_PID\" 2>/dev/null; do\n"
        + "  sleep 0.5 2>/dev/null || sleep 1\n"
        + "  i=$((i + 1))\n"
        + "done\n"
        + "if ! mv -f \"$STAGED\" \"$TARGET\" 2>/dev/null; then\n"
        + "  [ -f \"$BACKUP\" ] && cp -f \"$BACKUP\" \"$TARGET\" 2>/dev/null || true\n"
        + "fi\n"
        + "nohup "
        + RobotFileOps.shQuote(relaunchJavaExe.toAbsolutePath().toString())
        + jvmPropsBuilder
        + " -jar \"$TARGET\""
        + argsBuilder
        + " </dev/null >/dev/null 2>&1 &\n"
        + "rm -f \"$0\"\n";
  }

  static void spawnPlatformSwapHelper(
      long currentPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs)
      throws IOException {
    boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    if (isWindows) {
      Path script = Files.createTempFile("fluxtray-apply-update-", ".cmd");
      Files.writeString(
          script,
          buildWindowsSwapScript(
              currentPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs),
          StandardCharsets.UTF_8);
      File nul = new File("NUL");
      new ProcessBuilder(buildWindowsHelperLaunchCommand(script))
          .redirectInput(ProcessBuilder.Redirect.from(nul))
          .redirectOutput(ProcessBuilder.Redirect.to(nul))
          .redirectError(ProcessBuilder.Redirect.to(nul))
          .start();
    } else {
      Path script = Files.createTempFile("fluxtray-apply-update-", ".sh");
      Files.writeString(
          script,
          buildPosixSwapScript(
              currentPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs),
          StandardCharsets.UTF_8);
      new ProcessBuilder("/bin/sh", script.toAbsolutePath().toString()).start();
    }
  }
}
