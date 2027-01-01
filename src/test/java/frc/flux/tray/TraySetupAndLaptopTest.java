package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.AttemptJournal.AttemptResult;
import frc.flux.tray.RobotSetupStateStore.HardwareClearance;
import frc.flux.tray.RobotSetupStateStore.SessionStatus;
import frc.flux.tray.RobotSetupStateStore.SetupGuardPolicy;
import frc.flux.tray.RobotSetupStateStore.SetupMode;
import frc.flux.tray.RobotSetupStateStore.SetupSession;
import frc.flux.tray.RobotSetupStateStore.SetupStep;
import frc.flux.tray.RobotSetupStateStore.TargetMatchVerdict;
import frc.flux.tray.RobotSetupStateStore.TargetProbeResult;
import frc.flux.tray.RobotSetupStateStore.VerifiedBaseline;
import frc.flux.tray.TrayController.LiveStatusSnapshot;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Headless verification for {@code TRAY-UX-07} and {@code TRAY-UX-08}. */
final class TraySetupAndLaptopTest {

  private TraySetupAndLaptopTest() {}

  static void testTrayUx07StandaloneLaptopLauncherAndPs51Contract() throws Exception {
    Path cmdPath = Path.of("scripts", TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME);
    Path ps1Path = Path.of("scripts", "setup-ct-laptop.ps1");
    assertTrue(Files.isRegularFile(cmdPath), "check-laptop.cmd exists");
    assertTrue(Files.isRegularFile(ps1Path), "setup-ct-laptop.ps1 exists");

    String cmd = Files.readString(cmdPath, StandardCharsets.UTF_8);
    assertTrue(cmd.chars().allMatch(c -> c < 128), "check-laptop.cmd must be pure ASCII");
    assertTrue(cmd.contains("\r\n"), "check-laptop.cmd must use CRLF line endings for cmd.exe");
    assertTrue(
        cmd.replace("\r\n", "").indexOf('\n') < 0,
        "check-laptop.cmd must not contain bare LF line endings");
    assertNoUnescapedCmdBlockCloseParen(cmd);
    assertTrue(cmd.contains("chcp 65001 >nul"), "check-laptop.cmd sets UTF-8 codepage");
    assertTrue(cmd.contains("setlocal DisableDelayedExpansion"), "Delayed expansion disabled");
    assertTrue(
        !cmd.toLowerCase(java.util.Locale.ROOT).contains("java.exe")
            && !cmd.toLowerCase(java.util.Locale.ROOT).contains("javaw.exe")
            && !cmd.toLowerCase(java.util.Locale.ROOT).contains("java -jar"),
        "check-laptop.cmd must not require Java");
    assertTrue(
        cmd.contains("setup-ct-laptop.ps1")
            && cmd.contains("-NoProfile -ExecutionPolicy Bypass -File"),
        "check-laptop.cmd launches setup-ct-laptop.ps1 via PowerShell");
    assertTrue(
        cmd.contains("-OnlyChecks")
            && cmd.contains("-FailedChecksFile")
            && cmd.contains("-ReportPointerFile")
            && cmd.contains("-CheckOnly")
            && cmd.contains("-IncludeSourceCheckout"),
        "check-laptop.cmd wires routine, check-only, developer, retry, and report flags");
    assertTrue(
        cmd.contains("--check")
            && cmd.contains("--repair")
            && cmd.contains("--developer")
            && cmd.contains("--retry")
            && cmd.contains(":parse_args")
            && cmd.contains("shift")
            && cmd.contains("OPT_CHECK")
            && cmd.contains("OPT_DEV")
            && cmd.contains("--retry requires"),
        "check-laptop.cmd supports combined scripted CLI switches and validates --retry");
    assertTrue(cmd.contains("notepad.exe"), "check-laptop.cmd can open shareable report");
    assertTrue(cmd.contains("exit /b 2"), "check-laptop.cmd exits 2 when setup script is missing");

    String ps1 = Files.readString(ps1Path, StandardCharsets.UTF_8);
    assertTrue(ps1.contains("\"REQUIRED\"") && ps1.contains("\"OPTIONAL\""), "Required/optional");
    assertTrue(ps1.contains("[switch]$IncludeSourceCheckout"), "Source checkout is opt-in");
    assertTrue(ps1.contains("[switch]$CheckOnly"), "Check-only switch present");
    assertTrue(ps1.contains("[string]$OnlyChecks"), "Comma-separated retry list for PS -File");
    assertTrue(
        ps1.contains("routine updates need no source checkout"),
        "Explains no source checkout needed");
    assertTrue(
        ps1.contains("Write-ShareableReport")
            && ps1.contains("Build-ShareableReportText")
            && ps1.contains("ConvertTo-ShareableLine")
            && ps1.contains("shareable-report.txt"),
        "Writes sanitized shareable report");
    assertTrue(
        ps1.contains("C:\\Users\\[USER]") && ps1.contains("Public"),
        "Redacts private C:\\Users paths while keeping Public");
    assertTrue(
        ps1.contains("RetryWhenJavaFixed")
            && ps1.contains("$jarFailed")
            && ps1.contains("$r.Id -eq \"startup_shortcut\""),
        "Queues Java-dependent checks (and shortcut when JAR fails) for retry");
    assertTrue(
        ps1.contains("`n") && !ps1.contains("\"[\\n\""),
        "Write-ChecksJson uses PS backtick newlines, not literal backslash-n");
    assertTrue(!ps1.contains("`e["), "No PS 7 `e escape");
    assertTrue(!ps1.contains("]::new("), "No ::new ctor");
    assertTrue(!ps1.contains("= 0L") && ps1.contains("[long]0"), "No PS 7 L suffix");
    assertTrue(!ps1.contains("-Parallel"), "No PS 7 ForEach-Object -Parallel");
    assertTrue(
        ps1.contains("\"check-laptop.cmd\"") && ps1.contains("\"setup-ct-laptop.ps1\""),
        "Stages both launcher and script into InstallDir");
    assertTrue(
        ps1.contains("[switch]$PreferHub")
            && ps1.contains("function Select-StagedSourceFile(")
            && ps1.contains("function Test-SameFileHash(")
            && ps1.contains("Keeping newer local"),
        "Staging avoids silently downgrading local/USB builds from a stale Drive Hub");
    int selStart = ps1.indexOf("function Select-StagedSourceFile(");
    int siblingIdx = ps1.indexOf("if ($hasSibling -and", selStart);
    int hubDestIdx = ps1.indexOf("if ($hasHub -and $hasDest)", selStart);
    int utcIdx = ps1.indexOf("if ($destUtc -gt $hubUtc)", selStart);
    assertTrue(
        selStart >= 0 && siblingIdx > selStart && hubDestIdx > siblingIdx && utcIdx > hubDestIdx,
        "Sibling USB/staging file beats Hub, and newer local file beats older Hub");
    assertTrue(
        ps1.contains("Select-StagedSourceFile $hubTray $localSiblingTray $dstTray")
            && ps1.contains("Select-StagedSourceFile $stableHubPath $stableSiblingPath $dstStable"),
        "Both FluxTray.jar and STABLE package use Select-StagedSourceFile");
    assertTrue(
        cmd.contains("--no-launch")
            && cmd.contains("--laptop-id")
            && cmd.contains("-NoLaunch")
            && cmd.contains("-LaptopId"),
        "check-laptop.cmd wires --no-launch and --laptop-id");
    assertTrue(!cmd.contains("LAPTOP_ARG="), "check-laptop.cmd avoids nested-quote set");
    assertTrue(!ps1.contains(" ?? ") && !ps1.contains("?."), "No PS 7 null-coalescing operators");
    assertTrue(
        ps1.contains("[switch]$NoLaunch")
            && ps1.contains("[string]$LaptopId")
            && ps1.contains("function Resolve-LaptopId(")
            && ps1.contains("function Test-SafeLaptopId(")
            && ps1.contains("laptop-id.txt")
            && ps1.contains("laptop-checks-pending")
            && ps1.contains("function Sync-PendingLaptopChecks(")
            && ps1.contains("function Get-RunningFluxTrayProcesses")
            && ps1.contains("function Get-FluxTrayStopBlockReason(")
            && ps1.contains("function Stop-FluxTrayIfRunning(")
            && ps1.contains("tray-runtime-status.txt")
            && ps1.contains("GetFolderPath(\"Desktop\")")
            && ps1.contains("fluxtray_launch")
            && ps1.contains("function Resolve-JavawPath("),
        "setup-ct-laptop.ps1 supports per-laptop Drive sync, safe stop/restart, and Desktop"
            + " shortcut");
    assertTrue(
        ps1.contains("(Should-RunCheck \"desktop_shortcut\") -and"),
        "PS 5.1 parenthesizes command call before -and");
    assertTrue(
        ps1.contains("InvocationInfo.ScriptLineNumber")
            && ps1.contains("ScriptStackTrace")
            && ps1.contains("[string]$SyncStatusFile")
            && ps1.contains("Laptop Setup (rev "),
        "Unexpected catch block records ScriptLineNumber/ScriptStackTrace and startup prints rev");
    assertTrue(
        !ps1.contains("Join-Path $HubDir"),
        "PS 5.1 Join-Path throws DriveNotFoundException when G: is unmounted; use"
            + " [System.IO.Path]::Combine");
    assertTrue(
        cmd.contains("-SyncStatusFile \"%SYNC_FILE%\"")
            && cmd.contains("Evidence status    : !LAST_SYNC!")
            && cmd.contains("else if not \"%PS_RC%\"==\"0\"")
            && cmd.contains("--skip-robot")
            && cmd.contains("-InputFormat None")
            && cmd.contains("<nul")
            && cmd.contains("POST_TRIES")
            && cmd.contains("bundle-manifest.sha256"),
        "check-laptop.cmd wires Drive sync, PS_RC gate, detached stdin, EOF cap, and bundle check");
    assertTrue(
        ps1.contains("[string]$BundleDir")
            && ps1.contains("[switch]$SkipRobotCheck")
            && ps1.contains("function Test-VerifiedBundle(")
            && ps1.contains("function Resolve-LatestBundle(")
            && ps1.contains("function Remove-ObsoleteOwnedStagingFiles(")
            && ps1.contains("Robot check blocked — Connect the robot"),
        "setup-ct-laptop.ps1 supports verified bundles, safe cleanup, and read-only robot check");
    java.util.regex.Matcher listDecl =
        java.util.regex.Pattern.compile(
                "\\$([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*New-Object[^\\r\\n]*List\\[")
            .matcher(ps1);
    while (listDecl.find()) {
      String varName = listDecl.group(1);
      assertTrue(
          !ps1.contains("@($" + varName + ")"),
          "PowerShell #27558: never wrap New-Object List variable $" + varName + " in @(...)");
    }
    assertTrue(
        ps1.contains("Start-Process -FilePath $launchExe -ArgumentList $effectiveLaunchArgs"),
        "Start-Process passes single pre-quoted string so spaces in My Drive survive PS 5.1");
    int cleanStart = ps1.indexOf("function Remove-ObsoleteOwnedStagingFiles(");
    int cleanEnd = ps1.indexOf("\n}\n", cleanStart);
    String cleanBody =
        cleanStart >= 0 && cleanEnd > cleanStart ? ps1.substring(cleanStart, cleanEnd) : "";
    assertTrue(
        !cleanBody.contains("\"FluxTray.jar.bak\"")
            && cleanBody.contains("RelaunchVerified")
            && cleanBody.contains("FluxTray.jar.prev"),
        "Cleanup never deletes FluxTray.jar.bak and gates FluxTray.jar.prev on relaunch");
    assertTrue(
        ps1.contains("[switch]$OpenSetup")
            && ps1.contains("[string]$RobotStatusFile")
            && ps1.contains("Serial Match")
            && ps1.contains("Run Metadata")
            && ps1.contains("Laptop checks passed")
            && ps1.contains("Laptop blocked —")
            && ps1.contains("(Should-RunCheck \"fluxtray_launch\")")
            && ps1.contains("$explicitLaunchRetry")
            && ps1.contains("-PathType Container"),
        "setup-ct-laptop.ps1 supports -OpenSetup, status unknowns, honest banner, and safe"
            + " staging");
    assertTrue(
        cmd.contains("--open-setup")
            && cmd.contains("[4] Full Initialize Robot")
            && cmd.contains("[I] Open guided Initialize Robot wizard")
            && cmd.contains("Robot status       :")
            && cmd.contains("Laptop checks passed"),
        "check-laptop.cmd supports single-start guided setup and honest robot status banner");
    int againIdx = cmd.indexOf(":post_prompt_again");
    assertTrue(
        againIdx > 0 && cmd.substring(againIdx).contains("else if not \"%PS_RC%\"==\"0\""),
        "check-laptop.cmd :post_prompt_again keeps [O/A/Q] on unexpected non-zero exit");
    assertTrue(
        ps1.contains("bootstrap-roborio")
            && ps1.contains("BUSY:FluxTray CLI operation")
            && ps1.contains("Remove-Item -LiteralPath $tmpDest"),
        "Guards concurrent FluxTray CLI operations and cleans orphaned Drive temp files");

    Path temp = createTempDir("fluxtray-ux07-");
    Files.createDirectories(temp.resolve("app"));
    Path fakeJar = Files.writeString(temp.resolve("app/FluxTray.jar"), "PK");
    Path siblingCmd = Files.writeString(temp.resolve("app/check-laptop.cmd"), "@echo off\r\n");
    assertEquals(
        siblingCmd.toAbsolutePath().normalize(),
        TrayBootstrapConsole.findLaptopCheckLauncher(fakeJar, null).orElseThrow(),
        "Finds launcher next to JAR");
    String launchScript =
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
            Path.of("C:\\Users\\A&B\\100%"), "check-laptop.cmd");
    assertTrue(launchScript.chars().allMatch(c -> c < 128), "Launcher wrapper is ASCII");
    assertTrue(launchScript.contains("set \"CHECK_DIR="), "Wrapper stores escaped launcher dir");
    assertTrue(
        launchScript.contains("A&B")
            && launchScript.contains("100%%")
            && !launchScript.contains("100%\""),
        "Wrapper escapes percent signs and preserves ampersand safely: " + launchScript);
    assertTrue(
        launchScript.contains("cd /d \"%CHECK_DIR%\""), "Wrapper switches into launcher dir");
    assertTrue(
        launchScript.contains("call \"check-laptop.cmd\""), "Wrapper invokes relative launcher");
    for (String bad : List.of("../x.cmd", "a\\b.cmd", "a\"b.cmd", "")) {
      boolean threw = false;
      try {
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(temp, bad);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      assertTrue(threw, "Rejects unsafe launcher filename: " + bad);
    }
    assertTrue(TrayBootstrapConsole.isSafeHostOrBlank("172.22.11.2"), "Valid IPv4");
    assertTrue(TrayBootstrapConsole.isSafeHostOrBlank(""), "Blank host allowed");
    assertTrue(!TrayBootstrapConsole.isSafeHostOrBlank("172.22.11.2;rm"), "Rejects shell chars");
    String displayWithState =
        TrayBootstrapConsole.formatDisplayCommand(
            Path.of("java"),
            fakeJar,
            "CHASSIS_3",
            "172.22.11.2",
            "roborio-2026",
            null,
            temp.resolve("state"));
    assertTrue(displayWithState.contains("--state-dir"), "Display command forwards --state-dir");
    verifyRound1PidRuntimeStatusAndReportMetadata();
  }

  private static void verifyRound1PidRuntimeStatusAndReportMetadata() throws Exception {
    String diagScript = RemoteDiagnosticsParser.buildDiagnosticsScript("/home/lvuser");
    assertTrue(
        diagScript.contains("/proc/[0-9]*/comm") && diagScript.contains("(^|\\/)java$"),
        "Diagnostics script inspects /proc comm first and matches java executable only");
    if (!TrayBootstrapConsole.isWindows()) {
      String awkSnippet =
          "printf '1919 lvuser 0:00 /bin/bash -l -c /usr/local/frc/JRE/bin/java -jar x.jar\\n"
              + "1933 lvuser 18:02 /usr/local/frc/JRE/bin/java -jar x.jar\\n' | "
              + "awk '$4 ~ /(^|\\/)java$/ {print $1; exit}'";
      Process p = new ProcessBuilder("/bin/sh", "-c", awkSnippet).start();
      String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      assertEquals(0, p.waitFor(), "POSIX awk snippet exits 0");
      assertEquals("1933", out, "Fallback ps parser skips bash wrapper 1919 and returns java 1933");
    }

    Path temp = createTempDir("fluxtray-r1-meta-");
    Path hub = Files.createDirectories(temp.resolve("hub"));
    Path state = Files.createDirectories(temp.resolve("state"));
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    AtomicLong clock = new AtomicLong(Instant.parse("2026-12-31T16:25:00Z").toEpochMilli());
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setRobotIdentityFile("CHASSIS_3");
    server.clearRobotStateFile();
    Files.createDirectories(server.rootDir().resolve("deploy"));
    Files.writeString(
        server.rootDir().resolve("deploy/deploy-stamp.json"),
        "{\"packageName\":\"STABLE_v2027.1.0_roborio-2026\",\"channel\":\"STABLE\","
            + "\"gitSha\":\"ebb79950\",\"configSha\":\"87ad3d87\",\"deployedByLaptop\":\"x\","
            + "\"timestampEpochMs\":1798670903197}\n",
        StandardCharsets.UTF_8);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", clock::get);
    Path statusFile = state.resolve(TrayController.RUNTIME_STATUS_FILENAME);
    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(f -> null, clock::get)) {
      RunPullPipeline pipe =
          new RunPullPipeline(hub, state, lockout, audio, clock::get, ZoneOffset.UTC, null);
      try (TrayController ctrl =
          new TrayController(
              robot,
              deployer,
              pipe,
              audio,
              lockout,
              ds,
              logs,
              temp.resolve("tray.log"),
              clock::get,
              (lvl, t, m) -> {},
              null)) {
        ctrl.onNt4StateUpdate(true, false, "172.22.11.2", clock.get());
        String enText = Files.readString(statusFile, StandardCharsets.UTF_8);
        assertTrue(
            enText.contains("ENABLED=true") && enText.contains("FMS=false"),
            "Runtime status file marks ENABLED=true: " + enText);

        // Failing manual pull while ENABLED must NOT probe deploy-stamp/robot-identity.
        int opsWhileEnabled = server.operationLog().size();
        ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
        List<String> enabledOps =
            server.operationLog().subList(opsWhileEnabled, server.operationLog().size());
        assertTrue(
            enabledOps.stream().noneMatch(o -> o.contains("deploy-stamp.json")),
            "ENABLED failure must not invoke follow-up SSH reads: " + enabledOps);

        ctrl.onNt4StateUpdate(false, false, "172.22.11.2", clock.addAndGet(1000L));
        String disText = Files.readString(statusFile, StandardCharsets.UTF_8);
        assertTrue(disText.contains("ENABLED=false"), "Runtime status updates to ENABLED=false");

        // Failing manual pull on absent heartbeat refreshes robot identity and running code.
        ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
        var preview = ctrl.previewProblemReport(List.of("Other"), "pull failed");
        assertTrue(
            preview.summaryText().contains("Robot                : CHASSIS_3"),
            "Summary resolves CHASSIS_3 from robot-identity.txt: " + preview.summaryText());
        assertTrue(
            preview.summaryText().contains("STABLE_v2027.1.0_roborio-2026 [STABLE] git=ebb79950"),
            "Summary resolves running code from deploy-stamp.json: " + preview.summaryText());
        assertTrue(
            !preview.summaryText().contains("Driving Preset       : unknown"),
            "Summary replaces unknown preset with deploy channel fallback: "
                + preview.summaryText());
      }
      assertTrue(!Files.exists(statusFile), "close() removes runtime status file");
    }
  }

  static void testTrayUx08GuidedSetupTargetGuardCancellationAndPersistence() throws Exception {
    List<String> mentor = RobotSetupStateStore.explicitMentorSteps();
    assertTrue(mentor.size() >= 3, "Mentor-only steps listed");
    String mentorJoined = String.join(" ", mentor).toLowerCase(java.util.Locale.ROOT);
    assertTrue(
        mentorJoined.contains("privileged")
            && mentorJoined.contains("calibration")
            && mentorJoined.contains("engineering build"),
        "Mentor steps cover privileged prompts, calibration, and first engineering build");

    String cancelStillPaused = RobotSetupStateStore.cancellationExplanation(false, true);
    assertTrue(
        cancelStillPaused.contains("STILL PAUSED") && cancelStillPaused.contains("saved"),
        "Cancel explanation clarifies pause stays active: " + cancelStillPaused);
    String cancelAlreadyPaused = RobotSetupStateStore.cancellationExplanation(true, true);
    assertTrue(cancelAlreadyPaused.contains("already paused"), "Already-paused explanation");
    String cancelResumed = RobotSetupStateStore.cancellationExplanation(false, false);
    assertTrue(cancelResumed.contains("resumed"), "Resumed explanation");

    Path temp = createTempDir("fluxtray-ux08-");
    Path hub = temp.resolve("hub");
    Path state = temp.resolve("state");
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    long t0 = Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(t0);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 50.0);
    Path rioStableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "22222222", false, configShaOf(cfg), "m"),
            writeMinimalJar(temp.resolve("rio.jar"), "RIO_V1"),
            cfg);
    Path scStableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_systemcore-2027_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "systemcore-2027", "STABLE", "33333333", false, configShaOf(cfg), "m"),
            writeMinimalJar(temp.resolve("sc.jar"), "SC_V1"),
            cfg);

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setHardwareSerial("025CDDCC");
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    AtomicBoolean failRestart = new AtomicBoolean(false);
    AtomicBoolean writeHbOnRestart = new AtomicBoolean(false);
    AtomicBoolean throwOnReachable = new AtomicBoolean(false);
    List<String> execCommands = new CopyOnWriteArrayList<>();
    RobotTransport transport =
        new DelegatingRobotTransport(server) {
          @Override
          public boolean isReachable() {
            if (throwOnReachable.get()) {
              throw new IllegalStateException("Probe crash C:\\Users\\Alice\\k token=abc123");
            }
            return super.isReachable();
          }

          @Override
          public ExecResult exec(String cmd, byte[] stdin, Duration timeout) throws IOException {
            if (cmd != null) {
              execCommands.add(cmd);
            }
            if (cmd != null && cmd.contains("frcKillRobot.sh")) {
              if (failRestart.get()) {
                throw new IOException("Simulated restart failure C:\\Users\\Alice\\k token=abc123");
              }
              ExecResult r = super.exec(cmd, stdin, timeout);
              if (writeHbOnRestart.get()) {
                server.simulateBootNow();
              }
              return r;
            }
            return super.exec(cmd, stdin, timeout);
          }
        };
    RobotFileOps robot = new RobotFileOps(transport, lockout, clock::get, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", clock::get);
    RobotBootstrapper.LocalKeyInstaller stubKeys =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path privateKeyPath) {
            return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestSetupKey ct-laptop";
          }

          @Override
          public void installKeyInteractively(
              String host, String user, String remoteHomeDir, String publicKeyLine) {
            throw new AssertionError("GUI setup must not call interactive SSH");
          }
        };
    RobotBootstrapper bootstrapper = new RobotBootstrapper(stubKeys, 300L, 20L);
    Path dummyKey = temp.resolve("id_ed25519");

    seedClearance(state, "CHASSIS_3", "025CDDCC", clock::get);
    List<String> alerts = new CopyOnWriteArrayList<>();
    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(f -> null, clock::get)) {
      RunPullPipeline pipe =
          new RunPullPipeline(hub, state, lockout, audio, clock::get, ZoneOffset.UTC, null);
      try (TrayController ctrl =
          new TrayController(
              robot,
              deployer,
              pipe,
              audio,
              lockout,
              ds,
              logs,
              temp.resolve("tray.log"),
              clock::get,
              (lvl, title, msg) -> alerts.add(lvl + "|" + title + "|" + msg),
              null)) {
        ctrl.setAutoDeployPaused(true);

        // Invalid host rejected with zero SSH.
        int ops0 = server.operationLog().size();
        TargetProbeResult badHost =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2;rm", null)
                .get(5, TimeUnit.SECONDS);
        assertEquals(TargetMatchVerdict.INVALID_INPUT, badHost.verdict(), "Invalid host rejected");
        assertTrue(!badHost.allowsProceed(), "Invalid host cannot proceed");
        assertEquals(ops0, server.operationLog().size(), "Zero SSH on invalid host");

        // Wrong-platform or missing STABLE ZIP rejected before SSH.
        TargetProbeResult badPkg =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", scStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_PACKAGE_PLATFORM,
            badPkg.verdict(),
            "Wrong package platform rejected: " + badPkg);
        assertTrue(!badPkg.allowsProceed(), "Wrong package cannot proceed");

        TargetProbeResult missingPkg =
            ctrl.submitProbeSetupTarget(
                    "CHASSIS_3", "172.22.11.2", temp.resolve("does-not-exist.zip"))
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_PACKAGE_PLATFORM,
            missingPkg.verdict(),
            "Nonexistent package rejected: " + missingPkg);
        assertTrue(!missingPkg.allowsProceed(), "Nonexistent package cannot proceed");

        // Wrong robot ID (FUEL connected, CHASSIS_3 picked) stops before any write.
        String prevHost = robot.activeHost();
        TargetProbeResult wrongRobot =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "10.10.41.3", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_ROBOT_ID,
            wrongRobot.verdict(),
            "Wrong robot detected: " + wrongRobot);
        assertTrue(!wrongRobot.allowsProceed(), "Wrong robot blocked");
        assertEquals(prevHost, robot.activeHost(), "Blocked probe restores prior active host");

        int restartsBefore = server.restartCount();
        SetupSession blocked =
            ctrl.submitRunGuidedRobotSetup(
                    "CHASSIS_3",
                    "10.10.41.3",
                    rioStableZip,
                    false,
                    false,
                    false,
                    null,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            SessionStatus.BLOCKED_WRONG_TARGET, blocked.status(), "Run blocked on wrong target");
        assertEquals(restartsBefore, server.restartCount(), "Zero restarts on wrong target");
        assertEquals(
            "FUEL",
            Files.readString(server.rootDir().resolve(FluxContracts.ROBOT_IDENTITY_FILENAME))
                .trim(),
            "robot-identity.txt untouched on wrong target");
        assertTrue(
            !Files.exists(server.rootDir().resolve(".ssh/authorized_keys")),
            "authorized_keys untouched on wrong target");

        // Conflicting identity (file vs heartbeat) stops before writes.
        server.setRobotIdentityFile("CHASSIS_3");
        server.setRobotStateFile(false, false, "FUEL");
        TargetProbeResult conflict =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_CONFLICTING_IDENTITY,
            conflict.verdict(),
            "Conflicting identity blocked");

        // Driving controller (remote ENABLED/FMS with local lockout disabled) stops immediately.
        server.setRobotStateFile(true, false, "CHASSIS_3");
        int cmdIdxBeforeDriving = execCommands.size();
        int opIdxBeforeDriving = server.operationLog().size();
        TargetProbeResult driving =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(TargetMatchVerdict.BLOCKED_DRIVING, driving.verdict(), "Enabled blocked");
        List<String> drivingOps =
            server.operationLog().subList(opIdxBeforeDriving, server.operationLog().size());
        List<String> drivingCmds = execCommands.subList(cmdIdxBeforeDriving, execCommands.size());
        for (String forbidden : List.of("robotCommand", "robot-identity.txt", "parameters.csv")) {
          assertTrue(
              drivingOps.stream().noneMatch(o -> o.contains(forbidden))
                  && drivingCmds.stream().noneMatch(c -> c.contains(forbidden)),
              "ENABLED probe must not invoke follow-up SSH read "
                  + forbidden
                  + "; ops="
                  + drivingOps
                  + " cmds="
                  + drivingCmds);
        }
        server.setRobotStateFile(false, true, "CHASSIS_3");
        TargetProbeResult fms =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(TargetMatchVerdict.BLOCKED_DRIVING, fms.verdict(), "FMS blocked");
        server.setRobotStateFile(false, false, "CHASSIS_3");

        // Unreachable controller routes cleanly to mentor SSH console and restores prior host.
        server.setReachable(false);
        TargetProbeResult unreach =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "10.10.41.8", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.UNREACHABLE_NEEDS_SSH, unreach.verdict(), "Needs SSH console");
        assertTrue(unreach.requiresInteractiveSsh(), "Requires interactive SSH");
        assertEquals(prevHost, robot.activeHost(), "Unreachable probe restores prior host");
        SetupSession needsConsole =
            ctrl.submitRunGuidedRobotSetup(
                    "CHASSIS_3",
                    "10.10.41.8",
                    rioStableZip,
                    false,
                    false,
                    false,
                    null,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertTrue(
            needsConsole.lastMessage().contains("SSH Password Console"),
            "Guides user to mentor console: " + needsConsole.lastMessage());
        assertEquals(prevHost, robot.activeHost(), "NEEDS_SSH_CONSOLE run restores prior host");

        // Virgin controller (no identity, missing heartbeat) routes status guidance to setup.
        server.setReachable(true);
        Files.deleteIfExists(server.rootDir().resolve(FluxContracts.ROBOT_IDENTITY_FILENAME));
        server.clearRobotStateFile();
        ctrl.submitRobotStatusCheck().get(5, TimeUnit.SECONDS);
        LiveStatusSnapshot missingSnap = ctrl.liveStatusSnapshot(clock.get());
        assertTrue(missingSnap.missingHeartbeat(), "Missing heartbeat flagged");
        assertTrue(
            !missingSnap.statusGuidance().contains("Initialize Robot")
                && missingSnap.statusGuidance().contains("cable or radio")
                && missingSnap.statusGuidance().contains("do not reinstall"),
            "Missing-heartbeat guidance points to connection/mentor check: "
                + missingSnap.statusGuidance());
        String missingNext = RobotStatusWindow.computeNextAction(missingSnap);
        assertTrue(
            !missingNext.contains("Initialize Robot")
                && (missingNext.toLowerCase(java.util.Locale.ROOT).contains("cable")
                    || missingNext.toLowerCase(java.util.Locale.ROOT).contains("mentor")),
            "RobotStatusWindow missing-heartbeat next action checks cable/mentor: " + missingNext);

        assertTrue(!"10.10.41.7".equals(prevHost), "Alternate probe host differs from prevHost");
        TargetProbeResult virgin =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "10.10.41.7", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.UNIDENTIFIED_VIRGIN, virgin.verdict(), "Virgin controller detected");
        assertTrue(virgin.allowsProceed(), "Virgin controller can proceed once confirmed");
        assertEquals(
            prevHost, robot.activeHost(), "Read-only probe restores prior host even when allowed");

        // Fail mid-setup at restart: last verified step survives and alerts/progress stay clean.
        failRestart.set(true);
        alerts.clear();
        List<String> failProgress = new CopyOnWriteArrayList<>();
        SetupSession failed =
            ctrl.submitRunGuidedRobotSetup(
                    "CHASSIS_3",
                    "172.22.11.2",
                    rioStableZip,
                    false,
                    false,
                    false,
                    SetupMode.FULL_STABLE,
                    false,
                    null,
                    null,
                    true,
                    true,
                    failProgress::add,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertEquals(SessionStatus.FAILED, failed.status(), "Failed at restart");
        assertEquals(
            SetupStep.IDENTITY_WRITTEN,
            failed.lastVerifiedStep(),
            "Last verified step preserved at IDENTITY_WRITTEN");
        assertEquals(prevHost, robot.activeHost(), "Failed setup restores prior active host");
        assertTrue(
            !failed.lastMessage().contains("Alice") && !failed.lastMessage().contains("abc123"),
            "Saved error sanitized: " + failed.lastMessage());
        assertTrue(
            failProgress.stream().anyMatch(l -> l.startsWith("ERROR:"))
                && failProgress.stream()
                    .noneMatch(l -> l.contains("Alice") || l.contains("abc123")),
            "Progress listener error sanitized: " + failProgress);
        assertTrue(
            alerts.stream().anyMatch(a -> a.contains("Initialize Robot Failed"))
                && alerts.stream().noneMatch(a -> a.contains("Alice") || a.contains("abc123")),
            "User alert sanitized: " + alerts);

        ctrl.recordSetupCancelled(false, true);
        RobotSetupStateStore reopenedStore = new RobotSetupStateStore(state, clock::get);
        SetupSession reloaded = reopenedStore.load().orElseThrow();
        assertEquals(
            SessionStatus.PAUSED_CANCELLED, reloaded.status(), "Cancelled status persisted");
        assertEquals(
            SetupStep.IDENTITY_WRITTEN,
            reloaded.lastVerifiedStep(),
            "Last verified step survives cancel and reopen");
        assertTrue(reloaded.autoDeployPausedBySetup(), "Pause flag persisted");
        assertTrue(
            reloaded.lastMessage().contains("STILL PAUSED"), "Cancel note persisted & clear");
        String checklist = reloaded.formatChecklist();
        assertTrue(
            checklist.contains("[x] Robot identity written")
                && checklist.contains("[ ] Robot code restarted"),
            "Checklist reflects verified boundary:\n" + checklist);
        String resumeSummary = reloaded.formatResumeSummary();
        assertTrue(
            resumeSummary.contains("STABLE_v1_roborio-2026_fluxpkg.zip")
                && !resumeSummary.contains(temp.toString()),
            "Resume summary shows package basename only: " + resumeSummary);

        // advanceVerifiedStep is monotonic on the same target (never downgrades verified step).
        SetupSession notDowngraded =
            reopenedStore.advanceVerifiedStep(
                reloaded,
                SetupStep.SSH_KEY_VERIFIED,
                SessionStatus.PAUSED_CANCELLED,
                "Earlier callback ignored",
                "",
                "",
                "");
        assertEquals(
            SetupStep.IDENTITY_WRITTEN,
            notDowngraded.lastVerifiedStep(),
            "advanceVerifiedStep must not regress IDENTITY_WRITTEN to SSH_KEY_VERIFIED");

        // Blocked read-only Check Target on another robot does not wipe CHASSIS_3 saved progress.
        TargetProbeResult otherBlocked =
            ctrl.submitProbeSetupTarget("FUEL", "10.10.41.9", scStableZip).get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_PACKAGE_PLATFORM,
            otherBlocked.verdict(),
            "Other-robot bad package blocked");
        SetupSession stillChassis = reopenedStore.load().orElseThrow();
        assertEquals("CHASSIS_3", stillChassis.intendedRobotId(), "Other-robot probe keeps target");
        assertEquals(
            SetupStep.IDENTITY_WRITTEN,
            stillChassis.lastVerifiedStep(),
            "Other-robot probe keeps prior verified step");

        // Switching to a different target resets lastVerifiedStep to NOT_STARTED.
        SetupSession otherTarget =
            reopenedStore.startOrResume(
                "FUEL",
                "172.22.11.2",
                "roborio-2026",
                "",
                SessionStatus.IDLE,
                "Switch target",
                true,
                false);
        assertEquals(
            SetupStep.NOT_STARTED,
            otherTarget.lastVerifiedStep(),
            "Different target does not inherit prior robot verified step");

        // Restore CHASSIS_3 session, finish without restart failure -> COMPLETE + heartbeat clear.
        failRestart.set(false);
        writeHbOnRestart.set(true);
        List<String> progress = new CopyOnWriteArrayList<>();
        SetupSession done =
            ctrl.submitRunGuidedRobotSetup(
                    "CHASSIS_3",
                    "172.22.11.2",
                    rioStableZip,
                    false,
                    false,
                    false,
                    SetupMode.FULL_STABLE,
                    false,
                    null,
                    null,
                    true,
                    true,
                    progress::add,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertEquals(SessionStatus.COMPLETE, done.status(), "Setup completed: " + done);
        assertEquals(
            SetupStep.HEARTBEAT_VERIFIED, done.lastVerifiedStep(), "Heartbeat verified persisted");
        assertTrue(done.seededVersion().contains("STABLE_v1"), "Seeded version saved");
        assertEquals("025CDDCC", done.hardwareSerial(), "Hardware serial saved");
        assertTrue(!ctrl.isMissingHeartbeatDetected(), "Missing-heartbeat flag cleared");
        assertTrue(
            progress.stream().anyMatch(l -> l.contains("[6/6]")),
            "Live progress emitted through final step");

        // Closing after COMPLETE does not downgrade status to PAUSED_CANCELLED.
        SetupSession afterClose = ctrl.recordSetupCancelled(false, true);
        assertEquals(SessionStatus.COMPLETE, afterClose.status(), "COMPLETE stays COMPLETE");

        // Blocked read-only Check Target never overwrites COMPLETE (same or different robot).
        server.setRobotIdentityFile("FUEL");
        server.setRobotStateFile(false, false, "FUEL");
        TargetProbeResult sameTargetWrong =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_ROBOT_ID,
            sameTargetWrong.verdict(),
            "Wrong robot still reported on read-only check");
        SetupSession preservedSame = reopenedStore.load().orElseThrow();
        assertEquals(SessionStatus.COMPLETE, preservedSame.status(), "COMPLETE preserved");
        assertEquals(
            SetupStep.HEARTBEAT_VERIFIED,
            preservedSame.lastVerifiedStep(),
            "HEARTBEAT_VERIFIED preserved");
        TargetProbeResult otherTargetWrong =
            ctrl.submitProbeSetupTarget("CORAL", "10.10.41.4", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_ROBOT_ID,
            otherTargetWrong.verdict(),
            "Other robot mismatch reported");
        assertEquals(
            "CHASSIS_3",
            reopenedStore.load().orElseThrow().intendedRobotId(),
            "Different-robot probe does not overwrite COMPLETE session");
        server.setRobotIdentityFile("CHASSIS_3");
        server.setRobotStateFile(false, false, "CHASSIS_3");

        // Also verify COMPLETE_UNVERIFIED when heartbeat never comes back after restart.
        server.clearRobotStateFile();
        reopenedStore.clear();
        writeHbOnRestart.set(false);
        SetupSession unverified =
            ctrl.submitRunGuidedRobotSetup(
                    "CHASSIS_3",
                    "172.22.11.2",
                    null,
                    true,
                    false,
                    false,
                    SetupMode.IDENTITY_ONLY,
                    false,
                    "025CDDCC",
                    null,
                    true,
                    true,
                    null,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            SessionStatus.COMPLETE_UNVERIFIED,
            unverified.status(),
            "Missing heartbeat after restart saves COMPLETE_UNVERIFIED: " + unverified);
        assertEquals(
            SetupStep.RESTARTED,
            unverified.lastVerifiedStep(),
            "Unverified run stops at RESTARTED, not HEARTBEAT_VERIFIED");
        assertTrue(ctrl.isMissingHeartbeatDetected(), "Missing heartbeat remains flagged");

        // Local lockout while robot heartbeat claims disabled still blocks probe.
        lockout.updateState(true, false, clock.addAndGet(1_000L));
        TargetProbeResult localLocked =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", rioStableZip)
                .get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.BLOCKED_DRIVING,
            localLocked.verdict(),
            "Local NT4 lockout blocks probe");

        // Probe exception catch path sanitizes private paths/tokens and restores active host.
        lockout.updateState(false, false, clock.addAndGet(1_000L));
        String hostBeforeCrash = robot.activeHost();
        throwOnReachable.set(true);
        try {
          TargetProbeResult crashed =
              ctrl.submitProbeSetupTarget("CHASSIS_3", "10.10.41.6", rioStableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(TargetMatchVerdict.INVALID_INPUT, crashed.verdict(), "Probe crash verdict");
          assertTrue(
              !crashed.explanation().contains("Alice") && !crashed.explanation().contains("abc123"),
              "Probe crash explanation sanitized: " + crashed.explanation());
          assertEquals(
              hostBeforeCrash, robot.activeHost(), "Probe crash restores prior active host");
        } finally {
          throwOnReachable.set(false);
        }

        // Divergent platform between expected controller and inspection yields MISMATCH_PLATFORM.
        server.setRobotIdentityFile("CHASSIS_3");
        server.setRobotStateFile(false, false, "CHASSIS_3");
        AtomicInteger platformCalls = new AtomicInteger();
        RobotTransport divergentTransport =
            new DelegatingRobotTransport(server) {
              @Override
              public String platform() {
                return platformCalls.getAndIncrement() == 0 ? "roborio-2026" : "systemcore-2027";
              }
            };
        RobotFileOps divergentRobot =
            new RobotFileOps(divergentTransport, lockout, clock::get, false);
        TargetProbeResult wrongPlat =
            RobotSetupStateStore.probeTarget(
                "CHASSIS_3", "172.22.11.2", divergentRobot, rioStableZip, lockout);
        assertEquals(
            TargetMatchVerdict.MISMATCH_PLATFORM,
            wrongPlat.verdict(),
            "Divergent platform blocked: " + wrongPlat);
        assertTrue(!wrongPlat.allowsProceed(), "Wrong platform cannot proceed");

        // CLI --bootstrap-roborio helper persists HEARTBEAT_VERIFIED to setup-session.json.
        writeHbOnRestart.set(true);
        Path cliState = temp.resolve("cli-state");
        SetupGuardPolicy cliPol =
            seedClearedPolicy(cliState, "CHASSIS_3", "025CDDCC", clock::get, true);
        AttemptJournal.AttemptHandle cliAttempt =
            new AttemptJournal(cliState, clock::get, null, "test")
                .startAttempt(
                    AttemptJournal.AttemptKind.INITIALIZE,
                    "CHASSIS_3",
                    "roborio-2026",
                    rioStableZip.getFileName().toString(),
                    "CLI --bootstrap-roborio");
        int cliRc =
            FluxTrayMain.executeBootstrapWith(
                "CHASSIS_3",
                rioStableZip,
                dummyKey,
                true,
                false,
                SetupMode.FULL_STABLE,
                false,
                null,
                null,
                robot,
                deployer,
                bootstrapper,
                cliState,
                hub,
                logs,
                ds,
                cliAttempt,
                clock::get,
                cliPol);
        assertEquals(0, cliRc, "CLI bootstrap helper succeeds");
        SetupSession cliSaved = new RobotSetupStateStore(cliState, clock::get).load().orElseThrow();
        assertEquals(SessionStatus.COMPLETE, cliSaved.status(), "CLI session marked COMPLETE");
        assertEquals(
            SetupStep.HEARTBEAT_VERIFIED,
            cliSaved.lastVerifiedStep(),
            "CLI session persists HEARTBEAT_VERIFIED");

        // Verify bootstrapper emits structured verified-step callbacks directly.
        List<SetupStep> emitted = new ArrayList<>();
        bootstrapper.bootstrap(
            "CHASSIS_3",
            robot,
            deployer,
            dummyKey,
            true,
            null,
            false,
            SetupMode.IDENTITY_ONLY,
            false,
            null,
            null,
            l -> {},
            (s, m) -> emitted.add(s),
            cliPol);
        assertTrue(
            emitted.contains(SetupStep.IDENTITY_WRITTEN)
                && emitted.contains(SetupStep.RESTARTED)
                && emitted.contains(SetupStep.HEARTBEAT_VERIFIED),
            "Bootstrapper emits structured step callbacks: " + emitted);
      }
    }
  }

  static void testUt05PlatformAndPostHeartbeatPrevStablePromotion() throws Exception {
    Path temp = createTempDir("fluxtray-ut05-");
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);

    // 1) systemcore-2027 manifest wrapping a WPILib 2026 (edu/wpi/first/) JAR must be rejected.
    Path rioJar =
        writeSyntheticJar(
            temp.resolve("rio.jar"),
            "RIO_MARKER",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            null,
            -1);
    Path spoofedScPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_spoof_sc.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_spoof_sc", "systemcore-2027", "STABLE", "abc1111", false, cfgSha, "test"),
            rioJar,
            cfg);
    assertThrowsPlatformMismatch(
        () -> PackageDeployer.validatePackageArchiveLocally(spoofedScPkg, "systemcore-2027"),
        "UT-05: systemcore-2027 manifest wrapping edu/wpi/first JAR must be rejected");

    // 2) roborio-2026 manifest wrapping org/wpilib/, JDK-25 class (major 69), or aarch64 .so fails.
    Path scJar =
        writeSyntheticJar(
            temp.resolve("sc.jar"),
            "SC_MARKER",
            "org/wpilib/framework/TimedRobot.class",
            61,
            null,
            -1);
    Path spoofedRioPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_spoof_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_spoof_rio", "roborio-2026", "STABLE", "abc2222", false, cfgSha, "test"),
            scJar,
            cfg);
    assertThrowsPlatformMismatch(
        () -> PackageDeployer.validatePackageArchiveLocally(spoofedRioPkg, "roborio-2026"),
        "UT-05: roborio-2026 manifest wrapping org/wpilib JAR must be rejected");

    Path jdk25Jar =
        writeSyntheticJar(temp.resolve("jdk25.jar"), "JDK25", "frc/robot/Main.class", 69, null, -1);
    Path jdk25Pkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_jdk25_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_jdk25_rio", "roborio-2026", "STABLE", "abc3333", false, cfgSha, "test"),
            jdk25Jar,
            cfg);
    assertThrowsPlatformMismatch(
        () -> PackageDeployer.validatePackageArchiveLocally(jdk25Pkg, "roborio-2026"),
        "UT-05: roborio-2026 manifest wrapping JDK-25 classfile (major 69) must be rejected");

    Path arm64SoJar =
        writeSyntheticJar(
            temp.resolve("arm64.jar"),
            "ARM64",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxarm64/libtest.so",
            183);
    Path arm64Pkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_arm64_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_arm64_rio", "roborio-2026", "STABLE", "abc4444", false, cfgSha, "test"),
            arm64SoJar,
            cfg);
    assertThrowsPlatformMismatch(
        () -> PackageDeployer.validatePackageArchiveLocally(arm64Pkg, "roborio-2026"),
        "UT-05: roborio-2026 manifest wrapping aarch64 ELF .so must be rejected");

    // 2b) Desktop x86_64 (62) transitive .so alone must NOT trigger a false rejection on roboRIO.
    Path x64SoJar =
        writeSyntheticJar(
            temp.resolve("x64.jar"),
            "X64_DEP",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxx86-64/libjna.so",
            62);
    Path x64Pkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_x64dep_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_x64dep_rio", "roborio-2026", "STABLE", "abc4445", false, cfgSha, "test"),
            x64SoJar,
            cfg);
    PackageDeployer.validatePackageArchiveLocally(x64Pkg, "roborio-2026");

    // 3) Matching roborio-2026 JAR (edu/wpi/first + JDK-17 + EM_ARM=40) passes.
    Path validRioJar =
        writeSyntheticJar(
            temp.resolve("valid-rio.jar"),
            "VALID_RIO_V1",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxathena/libtest.so",
            40);
    Path validRioPkgV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1_rio", "roborio-2026", "STABLE", "abc5555", false, cfgSha, "test"),
            validRioJar,
            cfg);
    PackageDeployer.validatePackageArchiveLocally(validRioPkgV1, "roborio-2026");

    // 4) Remote uname -m mismatch rejects roborio-2026 package against an aarch64 controller.
    MockRobotServer wrongArchServer =
        new MockRobotServer(temp.resolve("wrong-arch"), "roborio-2026");
    wrongArchServer.setControllerArchitecture("aarch64");
    RobotSafetyLockout archLockout = new RobotSafetyLockout();
    RobotFileOps wrongArchOps = wrongArchServer.fileOps(archLockout, System::currentTimeMillis);
    PackageDeployer archDeployer =
        new PackageDeployer(archLockout, "test-laptop", System::currentTimeMillis);
    assertThrowsPlatformMismatch(
        () -> archDeployer.deployPackage(validRioPkgV1, wrongArchOps, true),
        "UT-05: roborio-2026 package must be rejected when remote uname -m reports aarch64");
    assertEquals(0, wrongArchServer.restartCount(), "Wrong-arch deploy must not restart robot");

    // 5) prev_stable.jar is promoted ONLY after restart returns a fresh DISABLED heartbeat.
    MockRobotServer server = new MockRobotServer(temp.resolve("rio-hb"), "roborio-2026");
    AtomicLong clock = new AtomicLong(1_767_200_000_000L);
    server.setClock(clock::get);
    server.setRobotStateFile(false, false, "FUEL");
    AtomicBoolean dropHeartbeatOnRestart = new AtomicBoolean(false);
    AtomicBoolean advanceClockOnRestart = new AtomicBoolean(true);
    RobotTransport transport =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            ExecResult res = super.exec(remoteCommand, stdin, timeout);
            if (remoteCommand != null && remoteCommand.contains("frcKillRobot.sh")) {
              if (advanceClockOnRestart.get()) {
                clock.addAndGet(500L);
              }
              if (dropHeartbeatOnRestart.get()) {
                server.clearRobotStateFile();
              } else {
                server.simulateBootNow();
              }
            }
            return res;
          }
        };
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = new RobotFileOps(transport, lockout, clock::get, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "test-laptop", clock::get);
    deployer.setStablePromoteVerifyTiming(120L, 15L);

    deployer.deployPackage(validRioPkgV1, robot, true);
    assertTrue(deployer.didLastDeployPromoteStable(), "Healthy STABLE V1 must promote prev_stable");
    assertEquals(
        "VALID_RIO_V1",
        FluxTrayTest.readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "prev_stable.jar holds V1");

    // Deploy STABLE V2 whose restart drops the heartbeat -> prev_stable.jar must remain V1.
    Path validRioJarV2 =
        writeSyntheticJar(
            temp.resolve("valid-rio-v2.jar"),
            "VALID_RIO_V2_CRASH",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxathena/libtest.so",
            40);
    Path validRioPkgV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2_rio", "roborio-2026", "STABLE", "abc6666", false, cfgSha, "test"),
            validRioJarV2,
            cfg);
    dropHeartbeatOnRestart.set(true);
    deployer.deployPackage(validRioPkgV2, robot, true);
    assertTrue(
        !deployer.didLastDeployPromoteStable(),
        "UT-05: crashing STABLE V2 without post-restart heartbeat must NOT promote prev_stable");
    assertEquals(
        "VALID_RIO_V1",
        FluxTrayTest.readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "UT-05: prev_stable.jar must stay on V1 when V2 fails to emit heartbeat");
    assertTrue(
        deployer.getLastDeployRestartWarning().contains("prev_stable was left untouched")
            && deployer.getLastDeployConfigWarning().isBlank(),
        "UT-05: restart warning must note prev_stable was left untouched without polluting config"
            + " warning");

    // Deploy STABLE V3 where clock advances 500 ms and the old pre-restart heartbeat stays frozen
    // on disk (simulating a dead new JVM after SIGKILL left the prior heartbeat behind).
    server.setRobotStateFile(false, false, "FUEL", clock.get());
    dropHeartbeatOnRestart.set(false);
    AtomicBoolean keepOldHeartbeatFrozen = new AtomicBoolean(true);
    RobotTransport frozenHbTransport =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            ExecResult res = super.exec(remoteCommand, stdin, timeout);
            if (remoteCommand != null
                && remoteCommand.contains("frcKillRobot.sh")
                && keepOldHeartbeatFrozen.get()) {
              clock.addAndGet(500L);
            }
            return res;
          }
        };
    RobotFileOps frozenHbRobot = new RobotFileOps(frozenHbTransport, lockout, clock::get, false);
    Path validRioJarV3 =
        writeSyntheticJar(
            temp.resolve("valid-rio-v3.jar"),
            "VALID_RIO_V3_STALE",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxathena/libtest.so",
            40);
    Path validRioPkgV3 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v3_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v3_rio", "roborio-2026", "STABLE", "abc7777", false, cfgSha, "test"),
            validRioJarV3,
            cfg);
    deployer.deployPackage(validRioPkgV3, frozenHbRobot, true);
    assertTrue(
        !deployer.didLastDeployPromoteStable(),
        "UT-05: unchanged pre-restart heartbeat must NOT promote prev_stable");
    assertEquals(
        "VALID_RIO_V1",
        FluxTrayTest.readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "UT-05: prev_stable.jar must stay on V1 when heartbeat does not advance after restart");

    // Deploy STABLE V4 where the dying old JVM writes one newer epochMs right before exit (same
    // PID=1234) and then dies (robotJvmRunning=false) -> must NOT promote prev_stable.
    server.setRobotJvmRunning(true);
    server.setRobotStateFile(false, false, "FUEL", clock.get());
    RobotTransport dyingOldJvmTransport =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            ExecResult res = super.exec(remoteCommand, stdin, timeout);
            if (remoteCommand != null && remoteCommand.contains("frcKillRobot.sh")) {
              clock.addAndGet(100L);
              server.setRobotStateFile(false, false, "FUEL", clock.get());
              server.setRobotJvmRunning(false);
            } else if (remoteCommand != null && remoteCommand.contains("HEARTBEAT_PRESENT=")) {
              clock.addAndGet(20L);
            }
            return res;
          }
        };
    RobotFileOps dyingOldJvmOps =
        new RobotFileOps(dyingOldJvmTransport, lockout, clock::get, false);
    Path validRioJarV4 =
        writeSyntheticJar(
            temp.resolve("valid-rio-v4.jar"),
            "VALID_RIO_V4_DEAD",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxathena/libtest.so",
            40);
    Path validRioPkgV4 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v4_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v4_rio", "roborio-2026", "STABLE", "abc8888", false, cfgSha, "test"),
            validRioJarV4,
            cfg);
    deployer.deployPackage(validRioPkgV4, dyingOldJvmOps, true);
    assertTrue(
        !deployer.didLastDeployPromoteStable(),
        "UT-05: dying old JVM heartbeat with dead new JVM must NOT promote prev_stable");
    assertEquals(
        "VALID_RIO_V1",
        FluxTrayTest.readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "UT-05: prev_stable.jar stays on V1 when new JVM dies");

    // Deploy STABLE V5 where the dying old JVM wrote once before exit AND a new JVM starts with
    // a new PID=2105 (even with a newer-only-before-restart clock) -> must promote prev_stable.
    server.setRobotJvmRunning(true);
    server.setRobotStateFile(false, false, "FUEL", clock.get());
    AtomicInteger postProbes = new AtomicInteger(0);
    AtomicBoolean restartedV5 = new AtomicBoolean(false);
    RobotTransport newPidTransport =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            ExecResult res = super.exec(remoteCommand, stdin, timeout);
            if (remoteCommand != null && remoteCommand.contains("frcKillRobot.sh")) {
              restartedV5.set(true);
              clock.addAndGet(100L);
              server.setRobotStateFile(false, false, "FUEL", clock.get());
            } else if (restartedV5.get()
                && remoteCommand != null
                && remoteCommand.contains("HEARTBEAT_PRESENT=")) {
              clock.addAndGet(20L);
              if (postProbes.incrementAndGet() >= 2) {
                server.simulateBootNow();
              }
            }
            return res;
          }
        };
    RobotFileOps newPidOps = new RobotFileOps(newPidTransport, lockout, clock::get, false);
    Path validRioJarV5 =
        writeSyntheticJar(
            temp.resolve("valid-rio-v5.jar"),
            "VALID_RIO_V5_NEWPID",
            "edu/wpi/first/wpilibj/TimedRobot.class",
            61,
            "linuxathena/libtest.so",
            40);
    Path validRioPkgV5 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v5_rio.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v5_rio", "roborio-2026", "STABLE", "abc9999", false, cfgSha, "test"),
            validRioJarV5,
            cfg);
    deployer.deployPackage(validRioPkgV5, newPidOps, true);
    assertTrue(
        deployer.didLastDeployPromoteStable(),
        "UT-05: fresh DISABLED heartbeat with new PID must promote prev_stable");
    assertEquals(
        "VALID_RIO_V5_NEWPID",
        FluxTrayTest.readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "UT-05: prev_stable.jar promoted to V5 once new PID emits DISABLED heartbeat");
  }

  static void testReview13FullInitializationAndDiagnostics() throws Exception {
    Path temp = createTempDir("fluxtray-review13-");
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "6a318b5a", false, cfgSha, "test"),
            writeMinimalJar(temp.resolve("stable.jar"), "R13_STABLE"),
            cfg);
    Path stableZipV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2", "roborio-2026", "STABLE", "7b429c6b", false, cfgSha, "test"),
            writeMinimalJar(temp.resolve("stable2.jar"), "R13_STABLE_V2"),
            cfg);
    Path expZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXPERIMENTAL_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_v1", "roborio-2026", "EXPERIMENTAL", "b22d79bc", true, cfgSha, "test"),
            writeMinimalJar(temp.resolve("exp.jar"), "R13_EXP"),
            cfg);
    Path dirtyStableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_dirty_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_dirty", "roborio-2026", "STABLE", "deadbeef", true, cfgSha, "test"),
            writeMinimalJar(temp.resolve("dirty.jar"), "R13_DIRTY"),
            cfg);
    RobotBootstrapper.LocalKeyInstaller noSshKeys =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path p) {
            throw new AssertionError("No keygen expected");
          }

          @Override
          public void installKeyInteractively(String h, String u, String d, String k) {
            throw new AssertionError("No interactive SSH expected");
          }
        };
    java.util.function.LongSupplier clock = System::currentTimeMillis;

    // 1) matching: pending logs backed up BEFORE restart, single restart, COMPLETE + recovery
    // verified.
    {
      Path t = temp.resolve("matching");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path state = Files.createDirectories(t.resolve("state"));
      seedClearance(state, "CHASSIS_3", "025CDDCC", clock);
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setSimulateRebootOnRestart(true);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      srv.seedSimulatedMatchLogs("26-12-31_17-59-15", "CHASSIS_3", cfgSha);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      dep.setStablePromoteVerifyTiming(400L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noSshKeys, 400L, 15L);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        try (TrayController ctrl =
            new TrayController(
                ops,
                dep,
                pipe,
                mic,
                lo,
                ds,
                logs,
                t.resolve("tray.log"),
                clock,
                (l, h, m) -> {},
                null)) {
          ctrl.setAutoDeployPaused(true);
          TargetProbeResult pre =
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", stableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(TargetMatchVerdict.MATCH, pre.verdict(), "matching verdict");
          assertTrue(pre.allowsProceed(), "matching allows proceed");
          SetupSession res =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      pre.hardwareSerial(),
                      null,
                      true,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(10, TimeUnit.SECONDS);
          assertEquals(SessionStatus.COMPLETE, res.status(), "matching status: " + res);
          assertEquals(SetupStep.HEARTBEAT_VERIFIED, res.lastVerifiedStep(), "matching step");
          assertEquals(
              1, srv.restartCount(), "matching uses single restart (no redundant restart)");
          assertTrue(dep.didLastDeployPromoteStable(), "matching promoted prev_stable");
          assertTrue(
              Files.isRegularFile(srv.rootDir().resolve("jars/prev_stable.jar"))
                  && Files.isRegularFile(
                      srv.rootDir().resolve("jars/prev_stable_deploy/deploy-stamp.json"))
                  && Files.isRegularFile(
                      srv.rootDir().resolve(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE)),
              "matching created and verified recovery copy files");
          List<String> opLog = srv.operationLog();
          int firstLogGet = -1;
          int firstRestart = -1;
          for (int i = 0; i < opLog.size(); i++) {
            if (firstLogGet < 0 && opLog.get(i).startsWith("get:logs/")) {
              firstLogGet = i;
            }
            if (firstRestart < 0 && opLog.get(i).startsWith("restart:")) {
              firstRestart = i;
            }
          }
          assertTrue(
              firstLogGet >= 0 && firstLogGet < firstRestart,
              "pending logs backed up BEFORE first restart: get="
                  + firstLogGet
                  + " restart="
                  + firstRestart
                  + " ops="
                  + opLog);
          try (var logStream = Files.list(logs)) {
            assertTrue(
                logStream.anyMatch(p -> p.getFileName().toString().endsWith(".zip")),
                "matching wrote backup ZIP to logs dir");
          }

          // 2) differentSerial, reverse check (FUEL with 025CDDCC), and blank serial.
          srv.setHardwareSerial("01234567");
          TargetProbeResult diffPre =
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", stableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              TargetMatchVerdict.MISMATCH_HARDWARE_SERIAL, diffPre.verdict(), "different serial");
          assertTrue(!diffPre.allowsProceed(), "different serial blocked");
          int opsBefore = srv.operationLog().size();
          int restartsBefore = srv.restartCount();
          SetupSession diffRun =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.BLOCKED_WRONG_TARGET, diffRun.status(), "different serial run blocked");
          assertEquals(restartsBefore, srv.restartCount(), "0 restarts on wrong serial");
          assertTrue(
              srv.operationLog().subList(opsBefore, srv.operationLog().size()).stream()
                  .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
              "0 writes on wrong serial");

          srv.setHardwareSerial("025CDDCC");
          Files.deleteIfExists(srv.rootDir().resolve(FluxContracts.ROBOT_IDENTITY_FILENAME));
          srv.clearRobotStateFile();
          TargetProbeResult revPre =
              ctrl.submitProbeSetupTarget("FUEL", "172.22.11.2", stableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              TargetMatchVerdict.MISMATCH_HARDWARE_SERIAL,
              revPre.verdict(),
              "reverse serial check blocks FUEL on CHASSIS_3 hardware");

          srv.setHardwareSerial("");
          srv.setRobotIdentityFile("CHASSIS_3");
          srv.setRobotStateFile(false, false, "CHASSIS_3");
          TargetProbeResult blankPre =
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", stableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              TargetMatchVerdict.MISMATCH_HARDWARE_SERIAL,
              blankPre.verdict(),
              "blank serial blocked for registered CHASSIS_3");

          // 3) serialChangedOnConfirm: swapped between probe and confirmation.
          srv.setHardwareSerial("BBBB2222");
          int rBeforeSwap = srv.restartCount();
          SetupSession swapRun =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      true,
                      "025CDDCC",
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.BLOCKED_WRONG_TARGET,
              swapRun.status(),
              "serial change between probe and confirm blocked even with replacement flag");
          assertEquals(rBeforeSwap, srv.restartCount(), "0 restarts on serial swap");

          // 4) supervisedReplacement: explicit opt-in allows new serial when re-probed.
          srv.setHardwareSerial("01234567");
          seedClearance(state, "CHASSIS_3", "01234567", clock);
          SetupSession repRun =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      true,
                      "01234567",
                      null,
                      true,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(10, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.COMPLETE, repRun.status(), "supervised replacement allowed: " + repRun);
          srv.setHardwareSerial("025CDDCC");
          seedClearance(state, "CHASSIS_3", "025CDDCC", clock);

          // 5) changedLaptop: blocked BEFORE any write or restart.
          new PackageDeployer(lo, "yesterday-laptop", clock).deployPackage(expZip, ops, true);
          int rBeforeOwner = srv.restartCount();
          int oBeforeOwner = srv.operationLog().size();
          TargetProbeResult ownerPre =
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", stableZip)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              TargetMatchVerdict.BLOCKED_OTHER_LAPTOP, ownerPre.verdict(), "changed laptop probe");
          SetupSession ownerRun =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.BLOCKED_WRONG_TARGET, ownerRun.status(), "changed laptop run blocked");
          assertEquals(rBeforeOwner, srv.restartCount(), "0 restarts on changed laptop");
          assertTrue(
              srv.operationLog().subList(oBeforeOwner, srv.operationLog().size()).stream()
                  .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
              "0 writes on changed laptop");

          // 7) experimental, dirtyStable, noPackage rejected in FULL_STABLE.
          assertEquals(
              TargetMatchVerdict.MISMATCH_PACKAGE_CHANNEL,
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", expZip)
                  .get(5, TimeUnit.SECONDS)
                  .verdict(),
              "experimental rejected");
          assertEquals(
              TargetMatchVerdict.MISMATCH_PACKAGE_CHANNEL,
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", dirtyStableZip)
                  .get(5, TimeUnit.SECONDS)
                  .verdict(),
              "dirty STABLE rejected");
          assertEquals(
              TargetMatchVerdict.MISSING_STABLE_PACKAGE,
              ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", null)
                  .get(5, TimeUnit.SECONDS)
                  .verdict(),
              "missing package rejected in FULL_STABLE");
          for (Path bad : new Path[] {expZip, dirtyStableZip, null}) {
            boolean threw = false;
            try {
              boot.bootstrap(
                  "CHASSIS_3",
                  ops,
                  dep,
                  null,
                  true,
                  bad,
                  true,
                  SetupMode.FULL_STABLE,
                  false,
                  "025CDDCC",
                  null,
                  null);
            } catch (IllegalArgumentException expected) {
              threw = true;
            }
            assertTrue(threw, "direct bootstrap rejects invalid FULL_STABLE package: " + bad);
          }

          // 8) identityOnly stays IDENTITY_ONLY_COMPLETE (never COMPLETE), rejects package.
          assertEquals(
              TargetMatchVerdict.MISMATCH_PACKAGE_PLATFORM,
              ctrl.submitProbeSetupTarget(
                      "CHASSIS_3", "172.22.11.2", stableZip, SetupMode.IDENTITY_ONLY, false, null)
                  .get(5, TimeUnit.SECONDS)
                  .verdict(),
              "identity-only rejects package");
          Files.deleteIfExists(srv.rootDir().resolve("jars/prev_stable.jar"));
          SetupSession idOnly =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      null,
                      true,
                      true,
                      false,
                      SetupMode.IDENTITY_ONLY,
                      false,
                      "025CDDCC",
                      null,
                      true,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.IDENTITY_ONLY_COMPLETE,
              idOnly.status(),
              "identity-only records IDENTITY_ONLY_COMPLETE: " + idOnly);
          assertTrue(
              !Files.exists(srv.rootDir().resolve("jars/prev_stable.jar")),
              "identity-only does not create prev_stable.jar");
          assertEquals(
              SessionStatus.IDENTITY_ONLY_COMPLETE,
              ctrl.recordSetupCancelled(false, true).status(),
              "cancel does not downgrade IDENTITY_ONLY_COMPLETE");
        }
      }
      // CLI rejects --bootstrap-roborio without --package/--identity-only or with both.
      String cliState = temp.resolve("cli-arg-check").toString();
      assertEquals(
          FluxTrayCli.USAGE_EXIT_CODE,
          FluxTrayMain.execute(
              new String[] {"--bootstrap-roborio", "CHASSIS_3", "--state-dir", cliState}, clock),
          "CLI requires --package or --identity-only");
      assertEquals(
          FluxTrayCli.USAGE_EXIT_CODE,
          FluxTrayMain.execute(
              new String[] {
                "--bootstrap-roborio",
                "CHASSIS_3",
                "--state-dir",
                cliState,
                "--identity-only",
                "--package",
                stableZip.toString()
              },
              clock),
          "CLI rejects combining --identity-only and --package");
    }

    // 6) logBackupFailed: blocks setup with 0 writes and 0 restarts.
    {
      Path t = temp.resolve("backup-fail");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path state = Files.createDirectories(t.resolve("state"));
      seedClearance(state, "CHASSIS_3", "025CDDCC", clock);
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      srv.seedSimulatedMatchLogs("26-12-31_18-00-00", "CHASSIS_3", cfgSha);
      RobotTransport failGet =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult get(String p, Path dst, String pre, Duration to) throws IOException {
              throw new IOException("Simulated pending log read failure");
            }
          };
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = new RobotFileOps(failGet, lo, clock, false);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      RobotBootstrapper boot = new RobotBootstrapper(noSshKeys, 250L, 15L);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        try (TrayController ctrl =
            new TrayController(
                ops,
                dep,
                pipe,
                mic,
                lo,
                ds,
                logs,
                t.resolve("tray.log"),
                clock,
                (l, h, m) -> {},
                null)) {
          SetupSession held =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      "025CDDCC",
                      null,
                      true,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(SessionStatus.FAILED, held.status(), "backup failure marks FAILED");
          assertEquals(0, srv.restartCount(), "0 restarts on backup failure");
          assertTrue(
              srv.operationLog().stream().noneMatch(o -> o.startsWith("put:")),
              "0 writes on backup failure");
          assertEquals(
              AttemptResult.HELD,
              new AttemptJournal(state, clock, null, "test").listRecentAttempts(1).get(0).result(),
              "backup failure records HELD attempt");
        }
      }
    }

    // 9) noRestart/oldProcess (same PID=1234 ticking EPOCH_MS): unverified, STABLE_SEEDED
    // unchecked.
    {
      Path t = temp.resolve("old-pid");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path state = Files.createDirectories(t.resolve("state"));
      seedClearance(state, "CHASSIS_3", "025CDDCC", clock);
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setSimulateRebootOnRestart(false);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      dep.setStablePromoteVerifyTiming(200L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noSshKeys, 200L, 15L);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        try (TrayController ctrl =
            new TrayController(
                ops,
                dep,
                pipe,
                mic,
                lo,
                ds,
                logs,
                t.resolve("tray.log"),
                clock,
                (l, h, m) -> {},
                null)) {
          SetupSession res =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      "025CDDCC",
                      null,
                      true,
                      false,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(SessionStatus.COMPLETE_UNVERIFIED, res.status(), "old PID unverified");
          assertEquals(SetupStep.RESTARTED, res.lastVerifiedStep(), "stops at RESTARTED");
          assertTrue(!dep.didLastDeployPromoteStable(), "old PID never promotes prev_stable");
          assertTrue(
              !Files.exists(srv.rootDir().resolve("jars/prev_stable.jar")),
              "old PID leaves prev_stable.jar absent");
          assertTrue(res.seededVersion().isBlank(), "old PID leaves seededVersion blank");
          assertTrue(
              res.lastMessage().contains("1234"),
              "old PID message names PID 1234: " + res.lastMessage());
          assertTrue(
              res.formatChecklist().contains("[ ] STABLE package seeded"),
              "old PID does not check off STABLE_SEEDED:\n" + res.formatChecklist());
        }
      }
    }

    // 10) stale/mismatched run-meta.json checks.
    {
      Path t = temp.resolve("bad-meta");
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PostRestartVerifier.Expectation exp =
          PostRestartVerifier.Expectation.forPackage(
              new PackageDeployer.DeployStamp(
                  "STABLE_v1", "STABLE", "6a318b5a", cfgSha, "test", 1000L),
              "CHASSIS_3");
      long nowSec = clock.getAsLong() / 1_000L;
      assertTrue(
          PostRestartVerifier.verifyBootRunMeta(ops, exp, nowSec) != null, "absent meta rejected");
      Path meta = srv.rootDir().resolve("logs/run-meta.json");
      Files.createDirectories(meta.getParent());
      String goodJson =
          "{\"robotId\":\"CHASSIS_3\",\"gitSha\":\"6a318b5a\",\"configSha256\":\""
              + cfgSha
              + "\",\"configChannel\":\"STABLE\",\"source\":\"robot\"}\n";
      Files.writeString(meta, goodJson, StandardCharsets.UTF_8);
      Files.setLastModifiedTime(meta, FileTime.fromMillis((nowSec - 10L) * 1_000L));
      assertTrue(
          PostRestartVerifier.verifyBootRunMeta(ops, exp, nowSec) != null,
          "predating meta rejected");
      Files.setLastModifiedTime(meta, FileTime.fromMillis(nowSec * 1_000L));
      assertEquals(
          null, PostRestartVerifier.verifyBootRunMeta(ops, exp, nowSec), "matching meta accepted");
      for (String bad :
          new String[] {
            goodJson.replace("6a318b5a", "abcdef12"),
            goodJson.replace(cfgSha, "00000000"),
            goodJson.replace("STABLE", "EXPERIMENTAL"),
            goodJson.replace("CHASSIS_3", "FUEL"),
            goodJson.replace("\"robot\"", "\"tray\""),
            "{not-json"
          }) {
        Files.writeString(meta, bad, StandardCharsets.UTF_8);
        assertTrue(
            PostRestartVerifier.verifyBootRunMeta(ops, exp, nowSec) != null,
            "mismatched/corrupt meta rejected: " + bad);
      }
      // EXPERIMENTAL package deploy: real robot still reports configChannel=STABLE in PRODUCTION.
      PostRestartVerifier.Expectation expPkg =
          PostRestartVerifier.Expectation.forPackage(
              new PackageDeployer.DeployStamp(
                  "EXP_v1", "EXPERIMENTAL", "b22d79bc", cfgSha, "test", 1000L),
              "CHASSIS_3");
      Files.writeString(meta, goodJson.replace("6a318b5a", "b22d79bc"), StandardCharsets.UTF_8);
      Files.setLastModifiedTime(meta, FileTime.fromMillis(nowSec * 1_000L));
      assertEquals(
          null,
          PostRestartVerifier.verifyBootRunMeta(ops, expPkg, nowSec),
          "EXPERIMENTAL package accepts run-meta configChannel=STABLE");
      // USB /U/logs/run-meta.json newer than stale internal logs/run-meta.json wins.
      Files.writeString(meta, goodJson.replace("6a318b5a", "abcdef12"), StandardCharsets.UTF_8);
      Files.setLastModifiedTime(meta, FileTime.fromMillis((nowSec - 20L) * 1_000L));
      Path usbMeta = srv.rootDir().resolve("U/logs/run-meta.json");
      Files.createDirectories(usbMeta.getParent());
      Files.writeString(usbMeta, goodJson, StandardCharsets.UTF_8);
      Files.setLastModifiedTime(usbMeta, FileTime.fromMillis(nowSec * 1_000L));
      assertEquals(
          null,
          PostRestartVerifier.verifyBootRunMeta(ops, exp, nowSec),
          "newer /U/logs/run-meta.json overrides stale internal logs/run-meta.json");
    }

    // 11) failedFinal (JVM dies on first restart) -> COMPLETE_UNVERIFIED, CLI exit 3.
    {
      Path t = temp.resolve("dead-first");
      Path state = Files.createDirectories(t.resolve("state"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      RobotTransport killFirst =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult exec(String cmd, byte[] in, Duration to) throws IOException {
              ExecResult r = super.exec(cmd, in, to);
              if (cmd != null && cmd.contains("frcKillRobot.sh")) {
                srv.setRobotJvmRunning(false);
              }
              return r;
            }
          };
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = new RobotFileOps(killFirst, lo, clock, false);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      dep.setStablePromoteVerifyTiming(150L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noSshKeys, 150L, 15L);
      AttemptJournal.AttemptHandle att =
          new AttemptJournal(state, clock, null, "test")
              .startAttempt(
                  AttemptJournal.AttemptKind.INITIALIZE,
                  "CHASSIS_3",
                  "roborio-2026",
                  stableZip.getFileName().toString(),
                  "cli");
      SetupGuardPolicy deadPol = seedClearedPolicy(state, "CHASSIS_3", "025CDDCC", clock, false);
      int rc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              ops,
              dep,
              boot,
              state,
              null,
              null,
              null,
              att,
              clock,
              deadPol);
      assertEquals(3, rc, "CLI returns 3 when final restart dies");
      SetupSession saved = new RobotSetupStateStore(state, clock).load().orElseThrow();
      assertEquals(SessionStatus.COMPLETE_UNVERIFIED, saved.status(), "dead first restart status");
      assertEquals(SetupStep.RESTARTED, saved.lastVerifiedStep(), "dead first restart step");
      assertTrue(
          saved.formatChecklist().contains("[ ] STABLE package seeded")
              && saved.formatChecklist().contains("[ ] Heartbeat verified"),
          "checklist keeps seeded & heartbeat unchecked:\n" + saved.formatChecklist());
    }

    // 12) corruptRecoveryCopyReadBack: tamper prev_stable.jar after copy -> not promoted/unchecked.
    {
      Path t = temp.resolve("corrupt-recovery");
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setSimulateRebootOnRestart(true);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      RobotTransport tamper =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult exec(String cmd, byte[] in, Duration to) throws IOException {
              ExecResult r = super.exec(cmd, in, to);
              if (cmd != null && cmd.contains("cp -f ") && cmd.contains("jars/prev_stable.jar")) {
                Files.writeString(
                    srv.rootDir().resolve("jars/prev_stable.jar"),
                    "CORRUPTED_BYTES",
                    StandardCharsets.UTF_8);
              }
              return r;
            }
          };
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = new RobotFileOps(tamper, lo, clock, false);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      dep.setStablePromoteVerifyTiming(300L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noSshKeys, 300L, 15L);
      List<SetupStep> steps = new ArrayList<>();
      SetupGuardPolicy tamperPol =
          seedClearedPolicy(t.resolve("state"), "CHASSIS_3", "025CDDCC", clock, false);
      RobotBootstrapper.BootstrapResult res =
          boot.bootstrap(
              "CHASSIS_3",
              ops,
              dep,
              null,
              true,
              stableZip,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              null,
              (s, m) -> steps.add(s),
              tamperPol);
      assertTrue(!res.stablePromoted(), "tampered prev_stable.jar not promoted");
      assertTrue(!dep.didLastDeployPromoteStable(), "deployer marks not promoted");
      assertTrue(!steps.contains(SetupStep.STABLE_SEEDED), "STABLE_SEEDED not emitted on tamper");
      assertTrue(
          res.verificationDetail().contains("recovery copy verification failed"),
          "verification detail notes recovery copy failure: " + res.verificationDetail());
      Files.writeString(
          srv.rootDir().resolve("jars/prev_stable_deploy/deploy-stamp.json"),
          "{}",
          StandardCharsets.UTF_8);
      assertTrue(
          PackageDeployer.verifyRecoveryCopy(
                  srv.fileOps(lo, clock), "x", "y", "STABLE_v1", "6a318b5a", cfgSha, cfgSha, true)
              != null,
          "verifyRecoveryCopy rejects corrupt deploy-stamp.json");
    }

    // 13) diagnosticsUnknowns: log scan statuses, serial match formatting, printRobotStatus stdout.
    {
      Path t = temp.resolve("diag");
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setHardwareSerial("01234567");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3");
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      assertEquals("MISSING", ops.readRecentRobotLogErrorsDetailed(5).status(), "missing log");
      Path logFile = srv.rootDir().resolve("FRC_UserProgram.log");
      Files.writeString(logFile, "INFO ok\n", StandardCharsets.UTF_8);
      assertEquals("OK", ops.readRecentRobotLogErrorsDetailed(5).status(), "ok empty log");
      Files.writeString(logFile, "FirmwareVersNotCompatible CAN 6\n", StandardCharsets.UTF_8);
      assertEquals(1, ops.readRecentRobotLogErrorsDetailed(5).lines().size(), "1 error line");
      srv.setRobotLogReadable(false);
      assertEquals(
          "UNREADABLE", ops.readRecentRobotLogErrorsDetailed(5).status(), "unreadable log");
      RobotFileOps errOps =
          new RobotFileOps(
              new DelegatingRobotTransport(srv) {
                @Override
                public ExecResult exec(String c, byte[] in, Duration to) throws IOException {
                  throw new IOException("boom");
                }
              },
              lo,
              clock,
              false);
      assertEquals("ERROR", errOps.readRecentRobotLogErrorsDetailed(5).status(), "error log scan");
      assertEquals(
          "MATCH", RobotSetupStateStore.formatSerialMatchStatus("CHASSIS_3", "025CDDCC"), "match");
      assertTrue(
          RobotSetupStateStore.formatSerialMatchStatus("CHASSIS_3", "01234567")
              .startsWith("MISMATCH"),
          "mismatch");
      assertTrue(
          RobotSetupStateStore.formatSerialMatchStatus("CHASSIS_3", "").startsWith("UNKNOWN"),
          "unknown");
      assertTrue(
          RobotSetupStateStore.formatSerialMatchStatus("FUEL", "99999999")
              .startsWith("UNREGISTERED"),
          "unregistered");
      assertTrue(
          RobotSetupStateStore.formatSerialMatchStatus("FUEL", "025CDDCC")
              .startsWith("MISMATCH_OTHER_ROBOT"),
          "mismatch other robot");
      PrintStream origOut = System.out;
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, "CHASSIS_3");
      } finally {
        System.setOut(origOut);
      }
      String out = buf.toString(StandardCharsets.UTF_8);
      assertTrue(
          out.contains("Expected Serial")
              && out.contains("025CDDCC")
              && out.contains("Serial Match      : MISMATCH")
              && out.contains("Run Metadata      : UNKNOWN")
              && out.contains("Recent Log Errors : UNKNOWN (UNREADABLE")
              && out.contains("Not Checked Here"),
          "printRobotStatus prints expected serial, metadata, unknown log, and caveats:\n" + out);
      // Virgin CHASSIS_3 with unknown identity and no --robot reports UNREGISTERED, not
      // MISMATCH_OTHER_ROBOT, and reads newer /U/logs/run-meta.json.
      srv.setHardwareSerial("025CDDCC");
      Files.deleteIfExists(srv.rootDir().resolve(FluxContracts.ROBOT_IDENTITY_FILENAME));
      srv.clearRobotStateFile();
      long nowSec = clock.getAsLong() / 1_000L;
      Path intMeta = srv.rootDir().resolve("logs/run-meta.json");
      Path usbMeta = srv.rootDir().resolve("U/logs/run-meta.json");
      Files.createDirectories(intMeta.getParent());
      Files.createDirectories(usbMeta.getParent());
      Files.writeString(
          intMeta, "{\"robotId\":\"CHASSIS_3\",\"gitSha\":\"old00000\"}\n", StandardCharsets.UTF_8);
      Files.setLastModifiedTime(intMeta, FileTime.fromMillis((nowSec - 30L) * 1_000L));
      Files.writeString(
          usbMeta, "{\"robotId\":\"CHASSIS_3\",\"gitSha\":\"new11111\"}\n", StandardCharsets.UTF_8);
      Files.setLastModifiedTime(usbMeta, FileTime.fromMillis(nowSec * 1_000L));
      ByteArrayOutputStream buf2 = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(buf2, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, null);
      } finally {
        System.setOut(origOut);
      }
      String out2 = buf2.toString(StandardCharsets.UTF_8);
      assertTrue(
          out2.contains("Serial Match      : UNREGISTERED")
              && !out2.contains("MISMATCH_OTHER_ROBOT")
              && out2.contains("git=new11111"),
          "virgin status avoids false MISMATCH_OTHER_ROBOT and picks newer USB run-meta:\n" + out2);
    }

    // 14) TrayUi.stripOneShotTrayArgs, FluxTrayCli flags, TrayBootstrapConsole forwarding.
    assertEquals(
        List.of("--tray", "--host", "172.22.11.2"),
        TrayUi.stripOneShotTrayArgs(
            new String[] {
              "--tray", "--open-setup", "--robot", "CHASSIS_3", "--host", "172.22.11.2"
            }),
        "stripOneShotTrayArgs removes --open-setup and --robot <val>");
    FluxTrayCli.ParsedCommand parsed =
        FluxTrayCli.parse(
            new String[] {
              "--bootstrap-roborio",
              "CHASSIS_3",
              "--identity-only",
              "--mentor-approved",
              "--allow-serial-replacement"
            });
    assertTrue(
        parsed.hasFlag("--identity-only")
            && parsed.hasFlag("--mentor-approved")
            && parsed.hasFlag("--allow-serial-replacement"),
        "CLI parses new boolean flags");
    assertTrue(
        FluxTrayCli.parse(new String[] {"--tray", "--open-setup"}).hasFlag("--open-setup"),
        "CLI parses --open-setup");
    List<String> consoleArgs =
        TrayBootstrapConsole.buildBootstrapArgs(
            Path.of("FluxTray.jar"),
            "CHASSIS_3",
            "172.22.11.2",
            "roborio-2026",
            null,
            temp.resolve("st"),
            true,
            true);
    assertTrue(
        consoleArgs.contains("--identity-only")
            && consoleArgs.contains("--allow-serial-replacement"),
        "TrayBootstrapConsole forwards --identity-only and --allow-serial-replacement");

    // 15) pidReuseStartTicks: same PID accepted ONLY when both start ticks are non-blank & differ.
    {
      MockRobotServer srv = new MockRobotServer(temp.resolve("ticks"), "roborio-2026");
      long nowMs = clock.getAsLong();
      srv.setClock(() -> nowMs);
      srv.setRobotStateFile(false, false, "CHASSIS_3", nowMs);
      RobotFileOps.HeartbeatStatus hbStatus =
          srv.fileOps(new RobotSafetyLockout(), () -> nowMs)
              .readRobotStateHeartbeatSample()
              .status();
      long sec = nowMs / 1_000L;
      RobotHeartbeatGuard.HeartbeatSample pre =
          new RobotHeartbeatGuard.HeartbeatSample(true, sec, hbStatus, true, 1234L, "100");
      RobotHeartbeatGuard.HeartbeatSample sameTick =
          new RobotHeartbeatGuard.HeartbeatSample(true, sec, hbStatus, true, 1234L, "100");
      RobotHeartbeatGuard.HeartbeatSample blankTick =
          new RobotHeartbeatGuard.HeartbeatSample(true, sec, hbStatus, true, 1234L, "");
      RobotHeartbeatGuard.HeartbeatSample diffTick =
          new RobotHeartbeatGuard.HeartbeatSample(true, sec, hbStatus, true, 1234L, "250");
      assertTrue(
          new PostRestartVerifier.FreshnessTracker(pre, nowMs)
                  .checkFreshDisabled(sameTick, nowMs, false)
              != null,
          "same PID + same start tick rejected");
      assertTrue(
          new PostRestartVerifier.FreshnessTracker(pre, nowMs)
                  .checkFreshDisabled(blankTick, nowMs, false)
              != null,
          "same PID + blank start tick rejected");
      assertEquals(
          null,
          new PostRestartVerifier.FreshnessTracker(pre, nowMs)
              .checkFreshDisabled(diffTick, nowMs, false),
          "same PID + different start tick accepted (PID reuse)");
    }

    // 16) packageChangeResetsSession: switching stablePackagePath resets lastVerifiedStep.
    {
      RobotSetupStateStore store = new RobotSetupStateStore(temp.resolve("sess-reset"), clock);
      SetupSession s1 =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZip.toString(),
              SessionStatus.IN_PROGRESS,
              "s1",
              true,
              false);
      store.advanceVerifiedStep(
          s1, SetupStep.IDENTITY_WRITTEN, SessionStatus.FAILED, "err", "CHASSIS_3", "025CDDCC", "");
      SetupSession samePkg =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZip.toString(),
              SessionStatus.IN_PROGRESS,
              "resume",
              true,
              false);
      assertEquals(SetupStep.IDENTITY_WRITTEN, samePkg.lastVerifiedStep(), "same pkg keeps step");
      SetupSession diffPkg =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZipV2.toString(),
              SessionStatus.IN_PROGRESS,
              "new pkg",
              true,
              false);
      assertEquals(SetupStep.NOT_STARTED, diffPkg.lastVerifiedStep(), "new pkg resets step");
      store.advanceVerifiedStep(
          diffPkg,
          SetupStep.IDENTITY_WRITTEN,
          SessionStatus.FAILED,
          "e",
          "CHASSIS_3",
          "025CDDCC",
          "");
      SetupSession clearedPkg =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              "",
              SessionStatus.IN_PROGRESS,
              "switch to identity-only",
              true,
              false);
      assertEquals(
          SetupStep.NOT_STARTED,
          clearedPkg.lastVerifiedStep(),
          "clearing package path resets prior FULL_STABLE step");
    }

    // 17) Interactive SSH CLI bootstrap backs up pending logs AFTER key install and BEFORE write.
    {
      Path t = temp.resolve("cli-interactive-backup");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setSimulateRebootOnRestart(true);
      srv.setReachable(false);
      srv.setHardwareSerial("025CDDCC");
      srv.clearRobotStateFile();
      srv.seedSimulatedMatchLogs("26-12-31_18-10-00", "CHASSIS_3", cfgSha);
      List<String> keyMutations = new ArrayList<>();
      RobotBootstrapper.LocalKeyInstaller interactiveKeys =
          new RobotBootstrapper.LocalKeyInstaller() {
            @Override
            public String ensureLocalEd25519PublicKey(Path p) {
              return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestInteractiveBackup ct";
            }

            @Override
            public void installKeyInteractively(String h, String u, String d, String k) {
              keyMutations.add("key-install:" + u + "@" + h);
              srv.setReachable(true);
            }
          };
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "test", clock);
      dep.setStablePromoteVerifyTiming(400L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(interactiveKeys, 400L, 15L);
      AttemptJournal.AttemptHandle blockedAtt =
          new AttemptJournal(state, clock, null, "test")
              .startAttempt(
                  AttemptJournal.AttemptKind.INITIALIZE,
                  "CHASSIS_3",
                  "roborio-2026",
                  stableZip.getFileName().toString(),
                  "cli-before-ssh");
      int blockedRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              t.resolve("id_ed25519"),
              false,
              false,
              SetupMode.FULL_STABLE,
              false,
              ops,
              dep,
              boot,
              state,
              hub,
              logs,
              ds,
              blockedAtt,
              clock);
      assertEquals(1, blockedRc, "CLI bootstrap refuses before mentor SSH prerequisite");
      assertEquals(0, keyMutations.size(), "Zero key-install mutations before SSH prerequisite");
      assertEquals(0, srv.restartCount(), "Zero restarts before SSH prerequisite");
      assertTrue(
          srv.operationLog().stream()
              .noneMatch(o ->
                  o.startsWith("put:")
                      || o.startsWith("uploadAtomic:")
                      || o.contains("authorized_keys")),
          "Zero remote writes before SSH prerequisite: " + srv.operationLog());
      assertTrue(
          boot.installSshAccessPrerequisite(ops, t.resolve("id_ed25519"), null),
          "Separate mentor SSH prerequisite installs key");
      assertEquals(1, keyMutations.size(), "Explicit mentor key-install recorded once");
      AttemptJournal.AttemptHandle att =
          new AttemptJournal(state, clock, null, "test")
              .startAttempt(
                  AttemptJournal.AttemptKind.INITIALIZE,
                  "CHASSIS_3",
                  "roborio-2026",
                  stableZip.getFileName().toString(),
                  "cli-after-ssh");
      SetupGuardPolicy afterSshPol = seedClearedPolicy(state, "CHASSIS_3", "025CDDCC", clock, true);
      int rc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              t.resolve("id_ed25519"),
              false,
              false,
              SetupMode.FULL_STABLE,
              false,
              null,
              null,
              ops,
              dep,
              boot,
              state,
              hub,
              logs,
              ds,
              att,
              clock,
              afterSshPol);
      assertEquals(0, rc, "CLI bootstrap succeeds after separate mentor SSH prerequisite");
      List<String> opLog = srv.operationLog();
      int firstGet = -1;
      int firstPut = -1;
      for (int i = 0; i < opLog.size(); i++) {
        if (firstGet < 0 && opLog.get(i).startsWith("get:logs/")) {
          firstGet = i;
        }
        if (firstPut < 0 && opLog.get(i).startsWith("put:")) {
          firstPut = i;
        }
      }
      assertTrue(
          firstGet >= 0 && firstGet < firstPut,
          "CLI backed up logs before first put after mentor SSH prerequisite: get="
              + firstGet
              + " put="
              + firstPut
              + " ops="
              + opLog);
    }
  }

  static void testGetReadyRepairPlanGates() throws Exception {
    Path temp = createTempDir("fluxtray-get-ready-");
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "6a318b5a", false, cfgSha, "test"),
            writeMinimalJar(temp.resolve("stable.jar"), "GR_STABLE"),
            cfg);
    AtomicLong now = new AtomicLong(Instant.parse("2026-12-31T23:00:00Z").toEpochMilli());
    java.util.function.LongSupplier clock = now::get;
    RobotBootstrapper.LocalKeyInstaller noKeys =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path p) {
            return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGetReadyTest ct";
          }

          @Override
          public void installKeyInteractively(String h, String u, String d, String k) {
            throw new AssertionError("Should not invoke interactive SSH");
          }
        };

    // Gate 1: TrayBootstrapConsole forwards hub/logs/ds/serial/attemptId and finds Start-Practice.
    Path appDir = Files.createDirectories(temp.resolve("app"));
    Path fakeJar = Files.writeString(appDir.resolve("FluxTray.jar"), "PK");
    Path startPractice = Files.writeString(appDir.resolve("Start-Practice.cmd"), "@echo off\r\n");
    assertEquals(
        startPractice.toAbsolutePath().normalize(),
        TrayBootstrapConsole.findLaptopCheckLauncher(fakeJar, null).orElseThrow(),
        "Finds Start-Practice.cmd next to JAR");
    Path hubSpace = temp.resolve("My Drive/FLUX 10413 Hub");
    Path logsSpace = hubSpace.resolve("logs");
    Path dsSpace = temp.resolve("DS Logs");
    List<String> fwdArgs =
        TrayBootstrapConsole.buildBootstrapArgs(
            fakeJar,
            "CHASSIS_3",
            "172.22.11.2",
            "roborio-2026",
            stableZip,
            temp.resolve("st"),
            hubSpace,
            logsSpace,
            dsSpace,
            "025cddcc",
            "win-20261231-1234",
            false,
            false);
    assertTrue(
        fwdArgs.contains("--hub")
            && fwdArgs.contains(hubSpace.toAbsolutePath().toString())
            && fwdArgs.contains("--logs-dir")
            && fwdArgs.contains(logsSpace.toAbsolutePath().toString())
            && fwdArgs.contains("--ds-logs")
            && fwdArgs.contains(dsSpace.toAbsolutePath().toString())
            && fwdArgs.contains("--expected-serial")
            && fwdArgs.contains("025CDDCC")
            && fwdArgs.contains("--attempt-id")
            && fwdArgs.contains("win-20261231-1234"),
        "TrayBootstrapConsole forwards all Get Ready paths/serial/attemptId: " + fwdArgs);

    // Gate 2 & 5: CLI pre-init backup lands in configured logsDir with linked receipt; code/
    // refused;
    // second run with no pending logs reports No pending logs.
    {
      Path t = temp.resolve("cli-backup");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path code = Files.createDirectories(hub.resolve("code"));
      Path state = Files.createDirectories(t.resolve("state"));
      SetupGuardPolicy pol = seedClearedPolicy(state, "CHASSIS_3", "025CDDCC", clock, false);
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setSimulateRebootOnRestart(true);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      srv.seedSimulatedMatchLogs("26-12-31_22-55-00", "CHASSIS_3", cfgSha);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
      dep.setStablePromoteVerifyTiming(400L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noKeys, 400L, 15L);
      AttemptJournal journal = new AttemptJournal(state, clock, null, "test");
      AttemptJournal.AttemptHandle launcherAtt =
          journal.startAttempt(
              AttemptJournal.AttemptKind.LAPTOP_SETUP, "CHASSIS_3", "windows", "", "launcher");
      launcherAtt.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "laptop ok");
      String parentId = launcherAtt.attemptId();

      // Refuses logsDir inside code/ with 0 controller writes or restarts.
      int opsBefore = srv.operationLog().size();
      int rstBefore = srv.restartCount();
      AttemptJournal.AttemptHandle badAtt =
          journal.startAttempt(
              AttemptJournal.AttemptKind.INITIALIZE,
              "CHASSIS_3",
              "roborio-2026",
              stableZip.getFileName().toString(),
              "bad-code-dir",
              parentId);
      int badRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              parentId,
              ops,
              dep,
              boot,
              state,
              hub,
              code,
              ds,
              badAtt,
              clock,
              pol);
      assertEquals(1, badRc, "Refuses backup destination inside code/");
      assertEquals(rstBefore, srv.restartCount(), "0 restarts when code/ refused");
      assertTrue(
          srv.operationLog().subList(opsBefore, srv.operationLog().size()).stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "0 writes when code/ refused");

      // Valid backup lands outside temp & code/ with receipt linked to parentId, plus Gate 6
      // linkage.
      AttemptJournal.AttemptHandle okAtt =
          journal.startAttempt(
              AttemptJournal.AttemptKind.INITIALIZE,
              "CHASSIS_3",
              "roborio-2026",
              stableZip.getFileName().toString(),
              "cli-ok",
              parentId);
      int okRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              parentId,
              ops,
              dep,
              boot,
              state,
              hub,
              logs,
              ds,
              okAtt,
              clock,
              pol);
      assertEquals(0, okRc, "CLI bootstrap succeeds with configured logs dir");
      long zipCount;
      try (var s = Files.list(logs)) {
        zipCount = s.filter(p -> p.toString().endsWith(".zip")).count();
      }
      assertEquals(1L, zipCount, "1 backup ZIP landed in configured logsDir");
      RunReceiptStore rStore = new RunReceiptStore(state, clock);
      List<RunReceiptStore.RunReceipt> receipts = rStore.listReceipts(10);
      assertEquals(2, receipts.size(), "2 receipts created (1 blocked code/, 1 copied)");
      RunReceiptStore.RunReceipt okReceipt =
          receipts.stream()
              .filter(r -> r.evidenceState() == RunReceiptStore.EvidenceState.COPIED_TO_TEAM_FOLDER)
              .findFirst()
              .orElseThrow();
      assertEquals(parentId, okReceipt.attemptId(), "Receipt linked to launcher attempt ID");
      assertTrue(
          receipts.stream().anyMatch(RunReceiptStore.RunReceipt::needsAttention),
          "Blocked code/ attempt recorded as needsAttention receipt");
      String parentReport =
          Files.readString(
              journal.attemptsRoot().resolve(parentId).resolve(AttemptJournal.REPORT_TXT),
              StandardCharsets.UTF_8);
      assertTrue(
          parentReport.contains("ROBOT_SETUP_VERIFIED")
              && parentReport.contains("Result               : SUCCESS"),
          "Linked outcome appended to launcher report without clobbering launcher result:\n"
              + parentReport);

      // Gate 12: Repeat FULL_STABLE on already-verified robot -> 0 writes, 0 restarts, never says
      // Installed.
      int opsBeforeRepeat = srv.operationLog().size();
      int rstBeforeRepeat = srv.restartCount();
      ByteArrayOutputStream repOut = new ByteArrayOutputStream();
      PrintStream origOut = System.out;
      int repRc;
      try {
        System.setOut(new PrintStream(repOut, true, StandardCharsets.UTF_8));
        repRc =
            FluxTrayMain.executeBootstrapWith(
                "CHASSIS_3",
                stableZip,
                null,
                true,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                parentId,
                ops,
                dep,
                boot,
                state,
                hub,
                logs,
                ds,
                null,
                clock);
      } finally {
        System.setOut(origOut);
      }
      assertEquals(0, repRc, "Repeat setup on verified robot exits 0");
      assertEquals(rstBeforeRepeat, srv.restartCount(), "Repeat setup performs 0 restarts");
      assertTrue(
          srv.operationLog().subList(opsBeforeRepeat, srv.operationLog().size()).stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "Repeat setup performs 0 writes");
      String repText = repOut.toString(StandardCharsets.UTF_8);
      assertTrue(
          repText.contains("Robot setup verified")
              && repText.contains("no reinstall or restart")
              && !repText.contains("Installed, not verified"),
          "Repeat setup reports verified without saying Installed:\n" + repText);

      // Gate 5: No pending logs (requires durable receipt store; after post-boot run-meta sync,
      // next pull is NO_PENDING_LOGS).
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        pipe.setReceiptStore(rStore);
        pipe.pullPreMutationLogs(
            new RunPullPipeline.PullOptions(
                "np0", null, "", "", ds, logs, null, null, clock.getAsLong(), false, true, true),
            ops,
            "PRE_MUTATION_PULL",
            parentId,
            code,
            false);
        RunPullPipeline.PreMutationBackupResult none =
            pipe.pullPreMutationLogs(
                new RunPullPipeline.PullOptions(
                    "np", null, "", "", ds, logs, null, null, clock.getAsLong(), false, true, true),
                ops,
                "PRE_MUTATION_PULL",
                parentId,
                code,
                false);
        assertEquals(
            RunPullPipeline.PreMutationBackupStatus.NO_PENDING_LOGS,
            none.status(),
            "No pending logs reported explicitly");
      }

      // Gate 11: printRobotStatus & inspectRecoveryCopy (healthy then missing parameters.csv).
      assertEquals(
          "READABLE",
          PackageDeployer.inspectRecoveryCopy(ops).state(),
          "Healthy recovery copy is READABLE");
      ByteArrayOutputStream missLogBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(missLogBuf, true, StandardCharsets.UTF_8));
        assertEquals(
            1, FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZip), "Missing log exit 1");
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          missLogBuf.toString(StandardCharsets.UTF_8).contains("APPROVED_BUNDLE_CHECK_BLOCKED"),
          "Missing FRC_UserProgram.log blocks bundle check without false mismatch:\n" + missLogBuf);
      Files.writeString(
          srv.rootDir().resolve("FRC_UserProgram.log"), "boot ok\n", StandardCharsets.UTF_8);
      ByteArrayOutputStream holdBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(holdBuf, true, StandardCharsets.UTF_8));
        assertEquals(
            1,
            FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZip),
            "Matched bundle without clearance exits 1");
      } finally {
        System.setOut(origOut);
      }
      ByteArrayOutputStream stBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(stBuf, true, StandardCharsets.UTF_8));
        assertEquals(
            0,
            FluxTrayMain.printRobotStatusWithOptions(
                ops,
                new FluxTrayMain.StatusCheckOptions(
                    "CHASSIS_3",
                    stableZip,
                    false,
                    state,
                    "ct",
                    "att-match",
                    5_000L,
                    null,
                    false,
                    false)),
            "Matched bundle with clearance exits 0");
      } finally {
        System.setOut(origOut);
      }
      String stText = stBuf.toString(StandardCharsets.UTF_8);
      assertTrue(
          stText.contains("Effective Config  :")
              && stText.contains("Recovery Copy     : READABLE")
              && stText.contains("Checked At        :")
              && stText.contains("Verification Mode : APPROVED_BUNDLE_MATCH")
              && stText.contains("Setup Verdict     : Robot setup verified")
              && stText.contains("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE)
              && !stText.contains("Installed, not verified"),
          "printRobotStatus with matching bundle verifies all 4 facts:\n" + stText);
      // Without --package, read-only status is consistency-check only (never bare verified).
      ByteArrayOutputStream consBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(consBuf, true, StandardCharsets.UTF_8));
        assertEquals(1, FluxTrayMain.printRobotStatus(ops, "CHASSIS_3"), "Consistency exit 1");
      } finally {
        System.setOut(origOut);
      }
      String consText = consBuf.toString(StandardCharsets.UTF_8);
      assertTrue(
          consText.contains("Verification Mode : CONSISTENCY_CHECK_ONLY")
              && consText.contains("no approved bundle was supplied")
              && !consText.contains("Setup Verdict     : Robot setup verified\n"),
          "printRobotStatus without bundle marks CONSISTENCY_CHECK_ONLY:\n" + consText);
      Files.deleteIfExists(srv.rootDir().resolve("jars/prev_stable_deploy/configs/parameters.csv"));
      assertEquals(
          "INCOMPLETE",
          PackageDeployer.inspectRecoveryCopy(ops).state(),
          "Missing recovery parameters.csv marked INCOMPLETE");
      Files.writeString(
          srv.rootDir().resolve("jars/prev_stable_deploy/deploy-stamp.json"),
          "{}",
          StandardCharsets.UTF_8);
      assertEquals(
          "INCOMPLETE",
          PackageDeployer.inspectRecoveryCopy(ops).state(),
          "Corrupt recovery deploy-stamp.json marked INCOMPLETE");
      Files.deleteIfExists(srv.rootDir().resolve("jars/prev_stable.jar"));
      assertTrue(
          !PackageDeployer.inspectRecoveryCopy(ops).isReadable(),
          "Missing prev_stable.jar is not readable");

      // P1 #2: Non-STABLE stamp or mismatched run-meta robotId cannot verify on read-only status.
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      Path prevDir = srv.rootDir().resolve("jars/prev_stable_deploy");
      Files.copy(
          srv.rootDir().resolve("Flux-RoboRIO-2027.jar"),
          srv.rootDir().resolve("jars/prev_stable.jar"));
      Files.writeString(
          prevDir.resolve("deploy-stamp.json"),
          "{\"packageName\":\"STABLE_v1\",\"channel\":\"STABLE\",\"gitSha\":\"6a318b5a\","
              + "\"configSha\":\""
              + cfgSha
              + "\",\"deployedByLaptop\":\"ct\",\"timestampEpochMs\":1}\n");
      Files.createDirectories(prevDir.resolve("configs"));
      Files.writeString(prevDir.resolve("configs/parameters.csv"), "key,value\n");
      Path liveStamp = srv.rootDir().resolve("deploy/deploy-stamp.json");
      String origStamp = Files.readString(liveStamp, StandardCharsets.UTF_8);
      Files.writeString(liveStamp, origStamp.replace("\"STABLE\"", "\"EXPERIMENTAL\""));
      ByteArrayOutputStream expBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(expBuf, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, "CHASSIS_3");
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          expBuf.toString(StandardCharsets.UTF_8).contains("non-STABLE package"),
          "EXPERIMENTAL stamp blocked on read-only status:\n" + expBuf);
      Files.writeString(liveStamp, origStamp);
      Path metaFile = srv.rootDir().resolve("logs/run-meta.json");
      if (Files.isRegularFile(metaFile)) {
        String origMeta = Files.readString(metaFile, StandardCharsets.UTF_8);
        Files.writeString(metaFile, origMeta.replace("\"CHASSIS_3\"", "\"FUEL\""));
        ByteArrayOutputStream mrBuf = new ByteArrayOutputStream();
        try {
          System.setOut(new PrintStream(mrBuf, true, StandardCharsets.UTF_8));
          FluxTrayMain.printRobotStatus(ops, "CHASSIS_3");
        } finally {
          System.setOut(origOut);
        }
        assertTrue(
            mrBuf.toString(StandardCharsets.UTF_8).contains("Run metadata robot"),
            "Mismatched run-meta robotId blocked on read-only status:\n" + mrBuf);
      }
    }

    // Gate 3: Offline Drive -> durable logs-outbox -> QUEUED -> duplicate-free flush ->
    // COPIED_TO_TEAM_FOLDER -> manual Mentor confirmed.
    {
      Path t = temp.resolve("outbox");
      Path offlineHub = t.resolve("missing-drive/FLUX-10413-Hub");
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      srv.seedSimulatedMatchLogs("26-12-31_22-56-00", "CHASSIS_3", cfgSha);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      RunReceiptStore rStore = new RunReceiptStore(state, clock);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(offlineHub, state, lo, mic, clock, ZoneOffset.UTC, null);
        pipe.setReceiptStore(rStore);
        RunPullPipeline.PreMutationBackupResult saved =
            pipe.pullPreMutationLogs(
                new RunPullPipeline.PullOptions(
                    "off1",
                    null,
                    "",
                    "",
                    ds,
                    offlineHub.resolve("logs"),
                    null,
                    null,
                    clock.getAsLong(),
                    false,
                    true,
                    true),
                ops,
                "PRE_MUTATION_PULL",
                "win-off-1",
                offlineHub.resolve("code"),
                false);
        assertEquals(
            RunPullPipeline.PreMutationBackupStatus.SAVED_LOCALLY,
            saved.status(),
            "Offline backup saved locally to outbox");
        assertTrue(saved.savedToOutbox(), "Marked queued in outbox");
        assertTrue(pipe.hasPendingLogsOutbox(), "Outbox has pending archive");
        RunReceiptStore.RunReceipt r0 = rStore.listReceipts(10).get(0);
        assertEquals(
            RunReceiptStore.EvidenceState.QUEUED, r0.evidenceState(), "Receipt is QUEUED offline");
        // Reconnect team folder and flush twice -> 1 copy, 0 duplicates.
        Path onlineLogs = Files.createDirectories(offlineHub.resolve("logs"));
        String zipName = saved.bundle().zipArchive().getFileName().toString();
        RunPullPipeline.OutboxFlushResult f1 =
            pipe.flushPendingLogsOutbox(onlineLogs, offlineHub.resolve("code"));
        assertEquals(1, f1.copiedCount(), "First flush copied 1 ZIP");
        assertTrue(!pipe.hasPendingLogsOutbox(), "Outbox empty after flush");
        // Re-drop identical copy into outbox to prove SHA-256 deduplication on reconnect.
        Files.createDirectories(pipe.logsOutboxDir());
        Files.copy(onlineLogs.resolve(zipName), pipe.logsOutboxDir().resolve(zipName));
        RunPullPipeline.OutboxFlushResult f2 =
            pipe.flushPendingLogsOutbox(onlineLogs, offlineHub.resolve("code"));
        assertEquals(0, f2.remainingCount(), "Dedup flush leaves 0 remaining");
        long onlineCount;
        try (var s = Files.list(onlineLogs)) {
          onlineCount = s.filter(p -> p.toString().endsWith(".zip")).count();
        }
        assertEquals(1L, onlineCount, "Duplicate-free flush leaves exactly 1 ZIP");
        RunReceiptStore.RunReceipt r1 = rStore.listReceipts(10).get(0);
        assertEquals(
            RunReceiptStore.EvidenceState.COPIED_TO_TEAM_FOLDER,
            r1.evidenceState(),
            "Receipt transitions to COPIED_TO_TEAM_FOLDER after flush");
        RunReceiptStore.RunReceipt r2 =
            rStore.confirmMentorReceipt(r1.receiptId(), "Verified on mentor laptop").orElseThrow();
        assertEquals(
            RunReceiptStore.EvidenceState.MENTOR_CONFIRMED,
            r2.evidenceState(),
            "Manual confirmation transitions to MENTOR_CONFIRMED");
      }
    }

    // Gate 4: Corrupt ZIP, listing failure (incl. real /bin/sh on unreadable dir), unwritable
    // outbox -> Backup blocked, 0 writes.
    {
      String probeScript = RemoteDiagnosticsParser.buildLogProbeScript("/home/lvuser");
      assertTrue(
          probeScript.contains("PROBE_ERR|") && probeScript.contains("seen_roots='|'"),
          "Log probe script reports PROBE_ERR and keeps seen_roots marker");
      if (!TrayBootstrapConsole.isWindows() && !"root".equals(System.getProperty("user.name"))) {
        Path pDir = Files.createDirectories(temp.resolve("sh-probe"));
        Path uLogs = Files.createDirectories(pDir.resolve("logs"));
        try {
          Files.setPosixFilePermissions(uLogs, java.util.Set.of());
          String shCmd =
              RemoteDiagnosticsParser.buildLogProbeScript(pDir.toAbsolutePath().toString());
          Process proc =
              new ProcessBuilder("/bin/sh", "-c", shCmd).redirectErrorStream(true).start();
          String shOut = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
          int shRc = proc.waitFor();
          assertTrue(
              shRc != 0 && shOut.contains("PROBE_ERR|"),
              "Unreadable ~/logs returns non-zero PROBE_ERR: rc=" + shRc + " out=" + shOut);
        } finally {
          Files.setPosixFilePermissions(
              uLogs, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
      }
      Path t = temp.resolve("backup-fail");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      srv.seedSimulatedMatchLogs("26-12-31_22-57-00", "CHASSIS_3", cfgSha);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        // Without a receipt store, pullPreMutationLogs must refuse.
        boolean threwNoStore = false;
        try {
          pipe.pullPreMutationLogs(
              new RunPullPipeline.PullOptions(
                  "ns", null, "", "", ds, logs, null, null, clock.getAsLong(), false, true, true),
              ops,
              "PRE_MUTATION_PULL",
              "win-ns",
              hub.resolve("code"),
              false);
        } catch (IOException expected) {
          threwNoStore = true;
        }
        assertTrue(threwNoStore, "pullPreMutationLogs refuses without durable receipt store");
        pipe.setReceiptStore(new RunReceiptStore(state, clock));
        pipe.setZipVerifier((zip, sha, entries) -> {
          throw new IOException("corrupt ZIP read-back");
        });
        boolean threwCorrupt = false;
        try {
          pipe.pullPreMutationLogs(
              new RunPullPipeline.PullOptions(
                  "c1", null, "", "", ds, logs, null, null, clock.getAsLong(), false, true, true),
              ops,
              "PRE_MUTATION_PULL",
              "win-c1",
              hub.resolve("code"),
              false);
        } catch (IOException expected) {
          threwCorrupt = true;
        }
        assertTrue(threwCorrupt, "Corrupt ZIP verifier throws IOException");
        assertTrue(!pipe.hasPendingLogsOutbox(), "Corrupt ZIP cleaned out of outbox");
        pipe.setZipVerifier(null);
        // Unwritable outbox (regular file blocking logs-outbox).
        Files.deleteIfExists(state.resolve(RunPullPipeline.LOGS_OUTBOX_DIR_NAME));
        Files.writeString(state.resolve(RunPullPipeline.LOGS_OUTBOX_DIR_NAME), "blocked");
        boolean threwUnwritable = false;
        try {
          pipe.pullPreMutationLogs(
              new RunPullPipeline.PullOptions(
                  "u1",
                  null,
                  "",
                  "",
                  ds,
                  t.resolve("missing/logs"),
                  null,
                  null,
                  clock.getAsLong(),
                  false,
                  true,
                  true),
              ops,
              "PRE_MUTATION_PULL",
              "win-u1",
              hub.resolve("code"),
              false);
        } catch (IOException expected) {
          threwUnwritable = true;
        }
        assertTrue(threwUnwritable, "Blocked outbox throws IOException");
      }
      // Listing failure blocks CLI bootstrap with 0 writes.
      RobotFileOps failListOps =
          new RobotFileOps(
              new DelegatingRobotTransport(srv) {
                @Override
                public ExecResult exec(String cmd, byte[] in, Duration to) throws IOException {
                  if (cmd != null && cmd.contains("seen_roots='|'")) {
                    throw new IOException("list failed");
                  }
                  return super.exec(cmd, in, to);
                }
              },
              lo,
              clock,
              false);
      srv.setHardwareSerial("025CDDCC");
      int opsBeforeListFail = srv.operationLog().size();
      Path stLf = Files.createDirectories(t.resolve("st-lf"));
      int lfRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              failListOps,
              new PackageDeployer(lo, "ct", clock),
              new RobotBootstrapper(noKeys, 200L, 15L),
              stLf,
              hub,
              logs,
              ds,
              null,
              clock,
              seedClearedPolicy(stLf, "CHASSIS_3", "025CDDCC", clock, false));
      assertEquals(1, lfRc, "Listing failure exits 1");
      assertTrue(
          srv.operationLog().subList(opsBeforeListFail, srv.operationLog().size()).stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "Listing failure performs 0 writes");
    }

    // Gate 6 & 7: reconcileInterruptedOnStartup preserves fields; --robot-status does NOT
    // reconcile; unwritable attempt blocks mutating setup in CLI and TrayController.
    {
      Path t = temp.resolve("journal-gate");
      Path st = Files.createDirectories(t.resolve("st"));
      AttemptJournal j =
          new AttemptJournal(
              st, clock, null, "test", LocalFileSupport.DEFAULT_WRITER, (pid, s) -> false, 12L, 0L);
      j.recordVerifiedChange(
          AttemptJournal.AttemptKind.INITIALIZE, "CHASSIS_3", "v1", "identity written");
      AttemptJournal.AttemptHandle h =
          j.startAttempt(
              AttemptJournal.AttemptKind.INITIALIZE,
              "CHASSIS_3",
              "roborio-2026",
              "v1",
              "started",
              "win-parent-99");
      h.recordPhase("verify-target", "checked serial");
      // --robot-status must NOT reconcile IN_PROGRESS.
      int statusRc =
          FluxTrayMain.execute(
              new String[] {"--robot-status", "--host", "127.0.0.1", "--state-dir", st.toString()},
              clock);
      assertTrue(statusRc == 0 || statusRc == 1 || statusRc == 2, "robot-status returned");
      Path attJson = j.attemptsRoot().resolve(h.attemptId()).resolve(AttemptJournal.ATTEMPT_JSON);
      assertTrue(
          Files.readString(attJson, StandardCharsets.UTF_8).contains("\"IN_PROGRESS\""),
          "--robot-status must not reconcile IN_PROGRESS attempts");
      // Startup reconcile marks INTERRUPTED while keeping lastPhase/lastVerifiedChange/parent.
      int rec = j.reconcileInterruptedOnStartup().size();
      assertEquals(1, rec, "Reconciled 1 interrupted attempt");
      String afterRec = Files.readString(attJson, StandardCharsets.UTF_8);
      assertTrue(
          afterRec.contains("\"INTERRUPTED\"")
              && afterRec.contains("win-parent-99")
              && afterRec.contains("verify-target")
              && afterRec.contains("identity written")
              && afterRec.contains("\"nextAction\""),
          "Reconcile preserves parent/lastPhase/lastVerifiedChange/nextAction:\n" + afterRec);

      // Unwritable attempt blocks CLI & TrayController.
      LocalFileSupport.WritePort failWriter =
          new LocalFileSupport.WritePort() {
            @Override
            public void writeStringAtomic(Path target, String content, boolean fsync)
                throws IOException {
              throw new IOException("disk full");
            }

            @Override
            public void appendLine(Path target, String line, boolean fsync) throws IOException {
              throw new IOException("disk full");
            }

            @Override
            public void createDirectories(Path dir) throws IOException {
              throw new IOException("disk full");
            }
          };
      AttemptJournal roJournal =
          new AttemptJournal(st, clock, null, "test", failWriter, (p, s) -> false, 1L, 0L);
      AttemptJournal.AttemptHandle roHandle =
          roJournal.startAttempt(
              AttemptJournal.AttemptKind.INITIALIZE, "CHASSIS_3", "roborio-2026", "v1", "ro");
      assertTrue(!roHandle.saveStatus().saved(), "Read-only handle marked unsaved");
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      RobotSafetyLockout lo = new RobotSafetyLockout();
      int roRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              srv.fileOps(lo, clock),
              new PackageDeployer(lo, "ct", clock),
              new RobotBootstrapper(noKeys, 200L, 15L),
              st,
              null,
              null,
              null,
              roHandle,
              clock);
      assertEquals(1, roRc, "Unwritable attempt blocks CLI bootstrap");
      assertEquals(0, srv.operationLog().size(), "Unwritable attempt makes 0 robot calls");
    }

    // Gate 8: SetupRequest/SetupAck codec + legacy 1-line + headless --tray --open-setup + strip.
    {
      Path st = Files.createDirectories(temp.resolve("ack-gate"));
      Files.writeString(st.resolve(RobotSetupStateStore.OPEN_SETUP_REQUEST_FILE), "CHASSIS_3\n");
      RobotSetupStateStore.SetupRequest legacy =
          RobotSetupStateStore.consumeSetupRequest(st).orElseThrow();
      assertEquals("CHASSIS_3", legacy.robotId(), "Legacy 1-line request parsed");
      assertEquals("", legacy.requestId(), "Legacy 1-line request has empty requestId");
      RobotSetupStateStore.SetupRequest req =
          new RobotSetupStateStore.SetupRequest(
              "req-42", "win-att-42", "CHASSIS_3", "172.22.11.2", 99L);
      RobotSetupStateStore.writeSetupRequest(st, req);
      RobotSetupStateStore.SetupRequest got =
          RobotSetupStateStore.consumeSetupRequest(st).orElseThrow();
      assertEquals("req-42", got.requestId(), "Request ID round-trips");
      assertEquals("win-att-42", got.attemptId(), "Attempt ID round-trips");
      int trayRc =
          FluxTrayMain.execute(
              new String[] {
                "--tray",
                "--open-setup",
                "--state-dir",
                st.toString(),
                "--setup-request-id",
                "req-headless",
                "--attempt-id",
                "win-hl-1"
              },
              clock);
      assertEquals(1, trayRc, "Headless --tray --open-setup exits 1");
      RobotSetupStateStore.SetupAck ack = RobotSetupStateStore.readSetupAck(st).orElseThrow();
      assertEquals("req-headless", ack.requestId(), "Headless ack carries request ID");
      assertEquals("FAILED", ack.status(), "Headless ack reports FAILED");
      assertEquals(
          List.of("--tray", "--host", "172.22.11.2"),
          TrayUi.stripOneShotTrayArgs(
              new String[] {
                "--tray",
                "--open-setup",
                "--robot",
                "CHASSIS_3",
                "--setup-request-id",
                "r1",
                "--attempt-id",
                "a1",
                "--host",
                "172.22.11.2"
              }),
          "stripOneShotTrayArgs drops --setup-request-id and --attempt-id with values");
    }

    // Gate 9 & 10: Start Fresh archiveAndClear retains history; target switch archives prior;
    // ProblemReportStore displayLabel & confirmMentorReceived.
    {
      Path st = Files.createDirectories(temp.resolve("hist-gate"));
      RobotSetupStateStore store = new RobotSetupStateStore(st, clock);
      SetupSession s1 =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZip.toString(),
              SessionStatus.IN_PROGRESS,
              "first",
              false,
              false,
              "win-h1");
      store.advanceVerifiedStep(
          s1,
          SetupStep.IDENTITY_WRITTEN,
          SessionStatus.IN_PROGRESS,
          "id ok",
          "CHASSIS_3",
          "025CDDCC",
          "");
      assertTrue(
          store.reconcileInterruptedOnStartup((p, t0) -> false, 999L, 0L).isPresent(),
          "Interrupted setup session reconciled");
      SetupSession intr = store.load().orElseThrow();
      assertEquals(SessionStatus.INTERRUPTED, intr.status(), "Session marked INTERRUPTED");
      assertEquals(
          SetupStep.IDENTITY_WRITTEN,
          intr.lastVerifiedStep(),
          "Interrupted session preserves last verified step");
      // P1 #1: Resuming an INTERRUPTED session in a new process stamps current PID, not dead PID.
      SetupSession deadSeed =
          new SetupSession(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZip.toString(),
              SetupStep.IDENTITY_WRITTEN,
              SessionStatus.INTERRUPTED,
              "CHASSIS_3",
              "025CDDCC",
              "",
              "crashed",
              clock.getAsLong(),
              false,
              false,
              "win-dead",
              424242L,
              12345L);
      store.save(deadSeed);
      SetupSession resumed =
          store.startOrResume(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              stableZip.toString(),
              SessionStatus.IN_PROGRESS,
              "resumed",
              false,
              false,
              "win-live");
      long curPid = ProcessHandle.current().pid();
      assertEquals(curPid, resumed.pid(), "Resumed IN_PROGRESS session stamps current PID");
      assertTrue(
          store
              .reconcileInterruptedOnStartup(
                  (p, t0) -> p == curPid, curPid, resumed.processStartEpochMs())
              .isEmpty(),
          "Live resumed session is not falsely marked INTERRUPTED");

      assertTrue(store.archiveAndClear("start-fresh").isPresent(), "Start Fresh archive succeeds");
      assertTrue(store.load().isEmpty(), "Active session cleared after archive");
      assertEquals(1, store.listArchivedSessions().size(), "1 archived session retained");

      assertEquals(
          "Evidence saved locally", ProblemReportStore.DeliveryState.LOCAL.displayLabel(), "LOCAL");
      assertEquals("Queued", ProblemReportStore.DeliveryState.QUEUED.displayLabel(), "QUEUED");
      assertEquals(
          "Copied to team folder",
          ProblemReportStore.DeliveryState.VERIFIED.displayLabel(),
          "VERIFIED");
      assertEquals(
          "Mentor confirmed",
          ProblemReportStore.DeliveryState.MENTOR_CONFIRMED.displayLabel(),
          "MENTOR_CONFIRMED");
    }

    // Gate 13: Wrong/changed serial + ENABLED/FMS -> 0 writes/restarts.
    {
      Path t = temp.resolve("refusal");
      Path st = Files.createDirectories(t.resolve("st"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setHardwareSerial("01234567");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
      RobotBootstrapper boot = new RobotBootstrapper(noKeys, 200L, 15L);
      boolean threwSerial = false;
      try {
        FluxTrayMain.executeBootstrapWith(
            "CHASSIS_3",
            stableZip,
            null,
            true,
            false,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            ops,
            dep,
            boot,
            st,
            null,
            null,
            null,
            null,
            clock);
      } catch (IllegalStateException | IllegalArgumentException expected) {
        threwSerial = true;
      }
      assertTrue(threwSerial, "Changed/wrong serial refused");
      assertEquals(0, srv.restartCount(), "0 restarts on wrong serial");
      assertTrue(
          srv.operationLog().stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "0 writes on wrong serial");
      srv.setHardwareSerial("025CDDCC");
      for (boolean[] stateFlags : new boolean[][] {{true, false}, {false, true}}) {
        srv.setRobotStateFile(stateFlags[0], stateFlags[1], "CHASSIS_3", clock.getAsLong());
        int before = srv.operationLog().size();
        boolean threwLockout = false;
        try {
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              ops,
              dep,
              boot,
              st,
              null,
              null,
              null,
              null,
              clock);
        } catch (IllegalStateException expected) {
          threwLockout = true;
        }
        assertTrue(threwLockout, "ENABLED/FMS refused");
        assertTrue(
            srv.operationLog().subList(before, srv.operationLog().size()).stream()
                .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
            "0 writes on ENABLED/FMS");
      }
    }

    // Gate 14: Static contract checks on check-laptop.cmd and setup-ct-laptop.ps1.
    String cmd = Files.readString(Path.of("scripts/check-laptop.cmd"), StandardCharsets.UTF_8);
    int initIdx = cmd.indexOf("call :init_attempt");
    int verifyIdx = cmd.indexOf("goto :verify_bundle");
    assertTrue(initIdx > 0 && verifyIdx > initIdx, ":init_attempt runs before :verify_bundle");
    assertTrue(
        cmd.contains("INIT_RC")
            && cmd.contains("ATTEMPT_WRITABLE")
            && cmd.contains("\\\"result\\\": \\\"IN_PROGRESS\\\"")
            && cmd.contains("-ParentAttemptId \"%ATTEMPT_ID%\"")
            && cmd.contains("call :finalize_stale_child \"%INIT_RC%\"")
            && cmd.contains(":append_parent_wizard_fallback")
            && !cmd.toLowerCase(java.util.Locale.ROOT).contains("wmic"),
        "check-laptop.cmd links child wizard attempt, propagates INIT_RC, guards"
            + " result=IN_PROGRESS, checks writability, and avoids wmic");
    String ps1 = Files.readString(Path.of("scripts/setup-ct-laptop.ps1"), StandardCharsets.UTF_8);
    int sanFnIdx = ps1.indexOf("function ConvertTo-SanitizedLine");
    int lvReadIdx = ps1.indexOf("last-verified-change.json");
    assertTrue(
        sanFnIdx > 0 && lvReadIdx > sanFnIdx,
        "ConvertTo-SanitizedLine must be defined before reading last-verified-change.json");
    assertTrue(
        ps1.contains("function Wait-ForSetupWizardAck(")
            && ps1.contains("function Append-LinkedParentOutcome(")
            && ps1.contains("[string]$ParentAttemptId")
            && ps1.contains("$rawAttemptId = $AttemptId")
            && ps1.contains("$rawParentAttemptId = $ParentAttemptId")
            && ps1.contains("WIZARD_BUSY")
            && ps1.contains("APPROVED_BUNDLE_MATCH")
            && ps1.contains(".Replace('$', '$$')")
            && ps1.contains("COPIED_TO_TEAM_FOLDER")
            && ps1.contains("if ($_.Name -eq $attemptId -or")
            && ps1.contains("--hub \"{1}\" --code-dir \"{2}\" --logs-dir \"{3}\"")
            && ps1.contains(RobotSetupStateStore.ENABLE_NOTICE),
        "setup-ct-laptop.ps1 includes wizard ack/BUSY, parent linking, approved-bundle check,"
            + " COPIED_TO_TEAM_FOLDER, self-reconcile skip, and enable notice");
    int catchIdx = ps1.lastIndexOf("\n} catch {");
    String catchBody = catchIdx > 0 ? ps1.substring(catchIdx) : "";
    assertTrue(
        catchBody.contains("Write-ChecksJson")
            && catchBody.contains("$RobotStatusFile")
            && catchBody.contains("Append-LinkedParentOutcome"),
        "setup-ct-laptop.ps1 catch writes checks.json, RobotStatusFile, and links parent outcome");

    verifyCandidateReviewConsolidatedFixes(temp, cfg, cfgSha, stableZip, clock, noKeys);
  }

  static void testSessionNotesWizardProgressAndBatchedL1L2() throws Exception {
    Path temp = createTempDir("fluxtray-ux-speed-");
    // 1) PhaseProgressTracker: byte ETA gating, over-estimate indeterminate switch, median persist.
    {
      AtomicLong clk = new AtomicLong(10_000L);
      Path state = temp.resolve("state-prog");
      PhaseProgressTracker t = new PhaseProgressTracker(state, clk::get);
      assertEquals(null, t.snapshot(), "Idle tracker returns null snapshot");
      t.beginPhase("backup", "Backing up robot logs", 2, 6, 10_000_000L, 0L);
      clk.set(11_000L); // < 2s gate
      t.updateBytes(2_000_000L, 10_000_000L, null);
      PhaseProgressTracker.ProgressSnapshot early = t.snapshot();
      assertEquals(-1L, early.estimatedRemainingMs(), "No byte ETA before 2 s");
      assertTrue(early.formatTimingLine().contains("estimating"), "Early line says estimating");
      assertEquals(20, early.percent(), "20% of bytes done");
      clk.set(13_000L); // 3s elapsed
      t.updateBytes(9_999_999L, 10_000_000L, null);
      PhaseProgressTracker.ProgressSnapshot near = t.snapshot();
      assertEquals(99, near.percent(), "Incomplete byte phase caps at 99%");
      assertTrue(near.estimatedRemainingMs() >= 0L, "ETA emitted once >= 2 s elapsed");
      t.updateBytes(10_000_000L, 10_000_000L, null);
      assertEquals(100, t.snapshot().percent(), "100% at exact byte completion");
      assertEquals(0L, t.snapshot().estimatedRemainingMs(), "0 ms left at completion");

      t.beginPhase("restart", "Waiting for robot restart", 5, 6, 0L, 60_000L);
      clk.set(33_000L); // 20s into 40s default
      PhaseProgressTracker.ProgressSnapshot mid = t.snapshot();
      assertTrue(!mid.indeterminate() && !mid.overEstimate(), "Determinate within 40s estimate");
      assertEquals(20_000L, mid.estimatedRemainingMs(), "20s left on 40s restart estimate");
      assertTrue(mid.percent() > 0 && mid.percent() <= 95, "Capped at 95% while time-estimated");
      assertTrue(mid.overallPercent() > 60 && mid.overallPercent() < 90, "Overall step percent");
      clk.set(61_000L); // 48s elapsed (> 40s estimate)
      PhaseProgressTracker.ProgressSnapshot over = t.snapshot();
      assertTrue(over.indeterminate() && over.overEstimate(), "Switches indeterminate past 40s");
      assertEquals(-1, over.percent(), "Indeterminate percent is -1");
      assertTrue(
          over.formatTimingLine().contains("Still waiting (48 / 60 s max)..."),
          "Honest over-estimate text: " + over.formatTimingLine());

      t.recordDuration("probe", 9_000L);
      t.recordDuration("probe", 1_000L);
      t.recordDuration("probe", 2_500L);
      assertEquals(2_500L, t.medianDurationOrDefaultMs("probe"), "Rolling median of 3 samples");
      PhaseProgressTracker reloaded = new PhaseProgressTracker(state, clk::get);
      assertEquals(
          2_500L,
          reloaded.medianDurationOrDefaultMs("probe"),
          "Rolling median persists to phase-timings.json");
    }

    // 2) RobotSetupDialog static contracts, focus lockout, plain robot state vs heartbeat.
    {
      assertTrue(!RobotSetupDialog.shouldRequestFocusOnOpen(true), "No focus steal while driving");
      assertTrue(RobotSetupDialog.shouldRequestFocusOnOpen(false), "Focus requested when Disabled");
      TargetProbeResult match =
          new TargetProbeResult(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              true,
              "CHASSIS_3",
              "CHASSIS_3",
              "DISABLED (CHASSIS_3)",
              false,
              false,
              "roborio-2026",
              "025CDDCC",
              "STABLE",
              "STABLE_v1.zip",
              "ok",
              true,
              "",
              TargetMatchVerdict.MATCH,
              "Matches CHASSIS_3.");
      assertEquals("Disabled (safe)", match.plainRobotState(), "Plain robot state");
      assertEquals("Live", match.plainHeartbeatState(), "Plain heartbeat state");
      String summary = match.formatPlainSummary();
      assertTrue(
          summary.contains("Robot state           : Disabled (safe)")
              && summary.contains("Heartbeat             : Live")
              && !summary.contains("Heartbeat             : DISABLED"),
          "Summary splits robot state and heartbeat:\n" + summary);
      assertEquals(
          "Match — ready to install", RobotSetupDialog.formatBadgeText(match), "Match badge");
      assertTrue(
          RobotSetupDialog.buildInstallActionSummary(match, false).contains("STABLE_v1.zip"),
          "Install summary names package");
      TargetProbeResult already =
          new TargetProbeResult(
              "CHASSIS_3",
              "172.22.11.2",
              "roborio-2026",
              true,
              "CHASSIS_3",
              "CHASSIS_3",
              "DISABLED (CHASSIS_3)",
              false,
              false,
              "roborio-2026",
              "025CDDCC",
              "STABLE",
              "STABLE_v1.zip",
              "ok",
              true,
              "",
              TargetMatchVerdict.MATCH,
              "Already matches.",
              1L,
              "STABLE",
              "READABLE",
              true);
      assertTrue(
          RobotSetupDialog.formatBadgeText(already).contains("Already up to date"),
          "Already up to date badge");
      String dlgSrc =
          Files.readString(
              Path.of("src/main/java/frc/flux/tray/RobotSetupDialog.java"), StandardCharsets.UTF_8);
      assertTrue(
          dlgSrc.contains("new JFrame(")
              && dlgSrc.contains("new CardLayout()")
              && !dlgSrc.contains("new JDialog(")
              && dlgSrc.contains("shouldRequestFocusOnOpen(")
              && dlgSrc.contains(
                  "consoleBtn.setVisible(currentStep == 2 && !setupRunning && needsConsole)"),
          "RobotSetupDialog uses JFrame + CardLayout + focus helper + conditional console button");
    }

    // 3) CLI --quick / --verify parsing and mutual exclusion.
    {
      assertTrue(
          FluxTrayCli.parse(new String[] {"--robot-status", "--quick"}).hasFlag("--quick"),
          "Parses --quick");
      assertTrue(
          FluxTrayCli.parse(new String[] {"--robot-status", "--verify"}).hasFlag("--verify"),
          "Parses --verify");
      boolean rejected = false;
      try {
        FluxTrayCli.parse(new String[] {"--robot-status", "--quick", "--verify"});
      } catch (FluxTrayCli.CliUsageException expected) {
        rejected = true;
      }
      assertTrue(rejected, "Combining --quick and --verify must throw CliUsageException");
    }

    // 4) RemoteStatusProbe real /bin/sh execution + nonce/truncation guards.
    {
      Path fakeHome = temp.resolve("sh-home");
      Files.createDirectories(fakeHome.resolve("deploy/configs"));
      Files.createDirectories(fakeHome.resolve("jars/prev_stable_deploy/configs"));
      Files.createDirectories(fakeHome.resolve("logs"));
      Files.writeString(fakeHome.resolve("robot-identity.txt"), "CHASSIS_3\n");
      Files.writeString(fakeHome.resolve("robotCommand"), "java -jar /home/lvuser/app.jar\n");
      Files.writeString(fakeHome.resolve("jars/prev_stable.jar"), "JAR");
      Files.writeString(
          fakeHome.resolve("jars/prev_stable_deploy/configs/parameters.csv"), "k,v\n");
      // Embed fake markers with wrong nonce inside log file to verify nonce isolation.
      Files.writeString(
          fakeHome.resolve("FRC_UserProgram.log"),
          "@@FLUX_END_0000000000000000@@\n@@FLUX_SEC_0000000000000000:SERIAL@@\nboot ok\n");
      Path hbFile = temp.resolve("hb-state");
      Files.writeString(
          hbFile,
          "STATE=DISABLED\nENABLED=false\nFMS=false\nROBOT_ID=CHASSIS_3\nEPOCH_MS=1798820000000\n");
      String nonce = "a1b2c3d4e5f60718";
      String script =
          RemoteStatusProbe.buildMetadataScript(fakeHome.toString(), hbFile.toString(), nonce);
      assertTrue(script.length() < 8_192, "Batched probe fits cleanly under Win32 argv limit");
      SshRobotTransport ssh = new SshRobotTransport(List.of("127.0.0.1"), false);
      SshRobotTransport.ProcessResult pr =
          ssh.runLocalProcess(List.of("/bin/sh", "-c", script), null, Duration.ofSeconds(10));
      assertEquals(
          0, pr.exitCode(), "Batched metadata probe exits 0 under /bin/sh: " + pr.stderr());
      var secs =
          RemoteStatusProbe.parseSections(pr.stdout(), RemoteStatusProbe.META_HEADER_PREFIX, nonce)
              .orElseThrow();
      RemoteStatusProbe.MetadataSnapshot decoded = RemoteStatusProbe.decodeMetadata(secs);
      assertEquals("CHASSIS_3", decoded.identityRaw().trim(), "Decoded identity");
      assertEquals("app.jar", decoded.activeJarPath(), "Decoded active JAR");
      assertTrue(
          decoded.prevStableJarExists() && decoded.prevStableParamsReadable(), "Prev stable");
      assertTrue(decoded.logScan().isOk() && decoded.logScan().lines().isEmpty(), "Log scan ok");

      boolean truncThrew = false;
      try {
        RemoteStatusProbe.parseSections(
            RemoteStatusProbe.META_HEADER_PREFIX + nonce + "\n@@FLUX_SEC_" + nonce + ":ARCH@@\n",
            RemoteStatusProbe.META_HEADER_PREFIX,
            nonce);
      } catch (IOException expected) {
        truncThrew = expected.getMessage().contains("Truncated");
      }
      assertTrue(truncThrew, "Truncated batch output must fail closed");

      boolean nonceThrew = false;
      try {
        RemoteStatusProbe.parseSections(
            RemoteStatusProbe.META_HEADER_PREFIX + "ffffffffffffffff\n",
            RemoteStatusProbe.META_HEADER_PREFIX,
            nonce);
      } catch (IOException expected) {
        nonceThrew = expected.getMessage().contains("nonce mismatch");
      }
      assertTrue(nonceThrew, "Wrong batch nonce must fail closed");

      assertTrue(
          RemoteStatusProbe.parseSections(
                  "HEARTBEAT_PRESENT=1\n", RemoteStatusProbe.META_HEADER_PREFIX, nonce)
              .isEmpty(),
          "Unrecognized mock output returns Optional.empty for safe fallback");
    }

    // 5) L1 quick vs L2 verify SSH call counts, QUICK_STAMP_MATCH vs APPROVED_BUNDLE_MATCH, tamper.
    {
      long nowMs = 1_798_820_000_000L;
      AtomicLong clk = new AtomicLong(nowMs);
      Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg-l12"), "Drivetrain", 60.0);
      String cfgSha = configShaOf(cfg);
      Path stableJar = writeMinimalJar(temp.resolve("st-l12.jar"), "L12_STABLE");
      Path stableZip =
          PackageDeployer.createFluxPkgZip(
              temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
              new PackageManifest(
                  "STABLE_v1", "roborio-2026", "STABLE", "6a318b5a", false, cfgSha, "ct"),
              stableJar,
              cfg);
      MockRobotServer srv = new MockRobotServer(temp.resolve("rio-l12"), "roborio-2026");
      srv.setClock(clk::get);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", nowMs);
      srv.setSimulateRebootOnRestart(true);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      AtomicInteger execCount = new AtomicInteger(0);
      RobotTransport counting =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
                throws IOException {
              execCount.incrementAndGet();
              return super.exec(remoteCommand, stdin, timeout);
            }
          };
      RobotFileOps ops = new RobotFileOps(counting, lo, clk::get, false);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clk::get);
      dep.setStablePromoteVerifyTiming(400L, 15L);
      RobotBootstrapper.LocalKeyInstaller noKeys =
          new RobotBootstrapper.LocalKeyInstaller() {
            @Override
            public String ensureLocalEd25519PublicKey(Path p) {
              return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestL12 ct";
            }

            @Override
            public void installKeyInteractively(String h, String u, String d, String k) {}
          };
      Path stL12 = Files.createDirectories(temp.resolve("st-l12"));
      SetupGuardPolicy polL12 = seedClearedPolicy(stL12, "CHASSIS_3", "025CDDCC", clk::get, false);
      assertEquals(
          0,
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              temp.resolve("id"),
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              ops,
              dep,
              new RobotBootstrapper(noKeys, 400L, 15L),
              stL12,
              null,
              null,
              null,
              null,
              clk::get,
              polL12),
          "L12 seed bootstrap ok");
      Files.writeString(srv.rootDir().resolve("FRC_UserProgram.log"), "boot ok\n");

      PrintStream origOut = System.out;
      execCount.set(0);
      ByteArrayOutputStream qBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(qBuf, true, StandardCharsets.UTF_8));
        assertEquals(
            0,
            FluxTrayMain.printRobotStatusWithOptions(
                ops,
                new FluxTrayMain.StatusCheckOptions(
                    "CHASSIS_3",
                    stableZip,
                    true,
                    stL12,
                    "ct",
                    "att-q",
                    5_000L,
                    null,
                    false,
                    false)),
            "L1 rc");
      } finally {
        System.setOut(origOut);
      }
      String qOut = qBuf.toString(StandardCharsets.UTF_8);
      assertEquals(1, execCount.get(), "L1 --quick uses exactly 1 batched exec call");
      assertTrue(
          qOut.contains("Verification Mode : QUICK_STAMP_MATCH")
              && !qOut.contains("APPROVED_BUNDLE_MATCH"),
          "L1 emits QUICK_STAMP_MATCH, never APPROVED_BUNDLE_MATCH:\n" + qOut);

      execCount.set(0);
      ByteArrayOutputStream vBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(vBuf, true, StandardCharsets.UTF_8));
        assertEquals(
            0,
            FluxTrayMain.printRobotStatusWithOptions(
                ops,
                new FluxTrayMain.StatusCheckOptions(
                    "CHASSIS_3",
                    stableZip,
                    false,
                    stL12,
                    "ct",
                    "att-v",
                    5_000L,
                    null,
                    false,
                    false)),
            "L2 rc");
      } finally {
        System.setOut(origOut);
      }
      String vOut = vBuf.toString(StandardCharsets.UTF_8);
      assertEquals(2, execCount.get(), "L2 full verify uses 2 batched exec calls (meta + hashes)");
      assertTrue(
          vOut.contains("Verification Mode : APPROVED_BUNDLE_MATCH")
              && vOut.contains("Setup Verdict     : Robot setup verified"),
          "L2 emits APPROVED_BUNDLE_MATCH:\n" + vOut);

      // Tamper active JAR while keeping deploy-stamp intact: L2 catches mismatch, L1 stays honest.
      Path liveJar = srv.rootDir().resolve("Flux-RoboRIO-2027.jar");
      byte[] origJar = Files.readAllBytes(liveJar);
      Files.write(liveJar, "TAMPERED_BYTES".getBytes(StandardCharsets.UTF_8));
      ByteArrayOutputStream tBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(tBuf, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZip, false);
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          tBuf.toString(StandardCharsets.UTF_8).contains("APPROVED_BUNDLE_MISMATCH"),
          "L2 full verify rejects tampered active JAR:\n" + tBuf);
      Files.write(liveJar, origJar);

      // Tamper last_stable_config_sha.txt: L1 quick rejects it too.
      Path cfgShaFile = srv.rootDir().resolve(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE);
      Files.writeString(cfgShaFile, "00000000\n");
      ByteArrayOutputStream qBad = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(qBad, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatusWithOptions(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3", stableZip, true, stL12, "ct", "att-qbad", 5_000L, null, false, false));
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          qBad.toString(StandardCharsets.UTF_8).contains("APPROVED_BUNDLE_MISMATCH"),
          "L1 quick rejects mismatched last_stable_config_sha.txt:\n" + qBad);
      Files.writeString(cfgShaFile, cfgSha + "\n");

      // probeTarget uses batched calls when Disabled and stops at 1 heartbeat call when ENABLED.
      execCount.set(0);
      TargetProbeResult pRes =
          RobotSetupStateStore.probeTarget(
              "CHASSIS_3",
              "172.22.11.2",
              ops,
              stableZip,
              lo,
              SetupMode.FULL_STABLE,
              "ct",
              false,
              false,
              null);
      assertTrue(pRes.alreadyVerifiedStable(), "probeTarget detects already-verified STABLE");
      assertTrue(execCount.get() <= 4, "probeTarget batched exec count <= 4, got " + execCount);
      srv.setRobotStateFile(true, false, "CHASSIS_3", nowMs);
      execCount.set(0);
      TargetProbeResult pEn =
          RobotSetupStateStore.probeTarget(
              "CHASSIS_3",
              "172.22.11.2",
              ops,
              stableZip,
              lo,
              SetupMode.FULL_STABLE,
              "ct",
              false,
              false,
              null);
      assertEquals(TargetMatchVerdict.BLOCKED_DRIVING, pEn.verdict(), "ENABLED blocked");
      assertEquals(1, execCount.get(), "ENABLED probe stops after 1 heartbeat read");
      // captureHashes handles null/blank/traversal activeJarPath without throwing IAE.
      assertTrue(
          RemoteStatusProbe.captureHashes(ops, null).orElseThrow().activeJarSha() == null
              && RemoteStatusProbe.captureHashes(ops, "../evil.jar").orElseThrow().activeJarSha()
                  == null,
          "captureHashes safely skips invalid activeJarPath");
    }

    // 6) Static .cmd & .ps1 contracts for L1/L2, caching, timing, Tuner X, and UTF-8 BOM.
    {
      String cmd = Files.readString(Path.of("scripts/check-laptop.cmd"), StandardCharsets.UTF_8);
      assertTrue(
          cmd.contains("--quick")
              && cmd.contains("--verify")
              && cmd.contains("[V] Full Verify and Repair")
              && !cmd.contains("-BundleVerified")
              && cmd.contains("run-start:")
              && cmd.contains("Opened 'FLUX 10413 - Initialize Robot' window"),
          "check-laptop.cmd includes L1/L2 switches, [V], no unauthenticated bypass, run-start,"
              + " and wizard echo");
      byte[] ps1Bytes = Files.readAllBytes(Path.of("scripts/setup-ct-laptop.ps1"));
      assertTrue(
          ps1Bytes.length >= 3
              && (ps1Bytes[0] & 0xFF) == 0xEF
              && (ps1Bytes[1] & 0xFF) == 0xBB
              && (ps1Bytes[2] & 0xFF) == 0xBF,
          "setup-ct-laptop.ps1 keeps UTF-8 BOM");
      String ps1 = new String(ps1Bytes, StandardCharsets.UTF_8);
      assertTrue(
          ps1.contains("[switch]$Quick")
              && ps1.contains("[switch]$Verify")
              && !ps1.contains("[switch]$BundleVerified")
              && ps1.contains("staged-bundle.json")
              && ps1.contains("function Read-StagedBundleCache(")
              && ps1.contains("function Write-StagedBundleCache(")
              && ps1.contains("function Test-FileMatchesExpectedHash(")
              && ps1.contains("QUICK_STAMP_MATCH")
              && ps1.contains("$isQuickMode -and $parsed.Ok")
              && ps1.contains("Script Duration")
              && ps1.contains("Write-Progress")
              && ps1.contains("settings=$obsEffectiveCfg")
              && !ps1.contains("cfg=$obsEffectiveCfg")
              && ps1.contains("Developer Source Repo (Optional)")
              && ps1.contains("*CrossTheRoad*")
              && ps1.contains("*CTRE*Tuner*")
              && ps1.contains("-AllUsers"),
          "setup-ct-laptop.ps1 includes L1/L2 cache, single-hash helper, timing, progress, and"
              + " fixes");
    }
  }

  private static void verifyCandidateReviewConsolidatedFixes(
      Path temp,
      Path cfg,
      String cfgSha,
      Path stableZip,
      java.util.function.LongSupplier clock,
      RobotBootstrapper.LocalKeyInstaller noKeys)
      throws Exception {
    Path stableZipV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2", "roborio-2026", "STABLE", "9f998877", false, cfgSha, "test"),
            writeMinimalJar(temp.resolve("stable-v2.jar"), "GR_STABLE_V2"),
            cfg);

    // Fix 1: Separate mentor SSH prerequisite; zero mutations (incl. key install) before checks.
    {
      assertEquals(
          FluxTrayCli.Verb.INSTALL_SSH_KEY,
          FluxTrayCli.parse(new String[] {"--install-ssh-key", "--host", "172.22.11.2"}).verb(),
          "CLI parses --install-ssh-key");
      List<String> sshArgs =
          TrayBootstrapConsole.buildInstallSshKeyArgs(
              Path.of("FluxTray.jar"),
              "172.22.11.2",
              "roborio-2026",
              temp.resolve("st"),
              "win-ssh-1");
      assertTrue(
          sshArgs.contains("--install-ssh-key")
              && !sshArgs.contains("--bootstrap-roborio")
              && sshArgs.contains("--attempt-id"),
          "Console launches --install-ssh-key, not --bootstrap-roborio: " + sshArgs);

      Path t = temp.resolve("fix1-first-contact");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setReachable(false);
      srv.setHardwareSerial("025CDDCC");
      List<String> mutations = new ArrayList<>();
      RobotTransport recTransport =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult exec(String cmd, byte[] in, Duration to) throws IOException {
              if (cmd != null
                  && (cmd.contains("authorized_keys")
                      || cmd.contains("frcKillRobot")
                      || cmd.contains("cat >")
                      || cmd.contains("mv -f"))) {
                mutations.add("exec:" + cmd);
              }
              return super.exec(cmd, in, to);
            }

            @Override
            public ExecResult put(Path localFile, String remotePath, String chmodMode, Duration to)
                throws IOException {
              mutations.add("put:" + remotePath);
              return super.put(localFile, remotePath, chmodMode, to);
            }
          };
      RobotBootstrapper.LocalKeyInstaller recKeys =
          new RobotBootstrapper.LocalKeyInstaller() {
            @Override
            public String ensureLocalEd25519PublicKey(Path p) {
              return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFix1Key ct";
            }

            @Override
            public void installKeyInteractively(String h, String u, String d, String k) {
              mutations.add("interactive-key:" + u + "@" + h);
              srv.setReachable(true);
            }
          };
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = new RobotFileOps(recTransport, lo, clock, false);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
      RobotBootstrapper boot = new RobotBootstrapper(recKeys, 200L, 15L);
      AttemptJournal j = new AttemptJournal(state, clock, null, "test");
      AttemptJournal.AttemptHandle parent =
          j.startAttempt(AttemptJournal.AttemptKind.LAPTOP_SETUP, "CHASSIS_3", "windows", "", "p");
      parent.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "ok");

      // Unreachable -> refused with 0 mutations (not even interactive key install).
      int rc1 =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              t.resolve("id_ed25519"),
              false,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              parent.attemptId(),
              ops,
              dep,
              boot,
              state,
              hub,
              logs,
              ds,
              null,
              clock);
      assertEquals(1, rc1, "Unreachable bootstrap exits 1");
      assertEquals(0, mutations.size(), "Zero mutations on unreachable bootstrap: " + mutations);
      String pReport =
          Files.readString(
              j.attemptsRoot().resolve(parent.attemptId()).resolve(AttemptJournal.REPORT_TXT),
              StandardCharsets.UTF_8);
      assertTrue(pReport.contains("NEEDS_SSH_ACCESS"), "Parent linked with NEEDS_SSH_ACCESS");

      // Run separate mentor prerequisite -> records 1 key mutation, still 0 identity/deploy writes.
      assertTrue(boot.installSshAccessPrerequisite(ops, t.resolve("id_ed25519"), null), "Key set");
      assertEquals(List.of("interactive-key:lvuser@127.0.0.1"), mutations, "Only key mutation");
      mutations.clear();

      // After SSH access, wrong serial still causes 0 mutations (not even authorized_keys touch).
      srv.setHardwareSerial("99999999");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      boolean threwSer = false;
      try {
        boot.bootstrap(
            "CHASSIS_3",
            ops,
            dep,
            t.resolve("id_ed25519"),
            false,
            stableZip,
            false,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            null);
      } catch (IllegalStateException | IllegalArgumentException expected) {
        threwSer = true;
      }
      assertTrue(threwSer, "Wrong serial rejected after SSH prerequisite");
      assertEquals(0, mutations.size(), "Zero mutations on wrong serial: " + mutations);

      // ENABLED robot also causes 0 mutations (not even authorized_keys touch).
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotStateFile(true, false, "CHASSIS_3", clock.getAsLong());
      boolean threwEn = false;
      try {
        boot.bootstrap(
            "CHASSIS_3",
            ops,
            dep,
            t.resolve("id_ed25519"),
            false,
            stableZip,
            false,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            null);
      } catch (IllegalStateException expected) {
        threwEn = true;
      }
      assertTrue(threwEn, "ENABLED robot rejected after SSH prerequisite");
      assertEquals(0, mutations.size(), "Zero mutations on ENABLED: " + mutations);
    }

    // Fix 2: TrayController links early refusals to parent attempt; BUSY wizard ack never OPENED.
    {
      RobotSetupStateStore.SetupAck busyAck =
          RobotSetupStateStore.resolveOpenSetupAck("r-busy", "a-2", true, true, 42L, 100L);
      assertEquals("BUSY", busyAck.status(), "Busy dialog emits STATUS=BUSY");
      assertTrue(!busyAck.isOpenedFor("r-busy"), "Busy ack is not OPENED");
      assertTrue(
          RobotSetupStateStore.resolveOpenSetupAck("r-ok", "a-3", false, true, 42L, 100L)
              .isOpenedFor("r-ok"),
          "Idle visible dialog emits OPENED");
      assertEquals(
          "FAILED",
          RobotSetupStateStore.resolveOpenSetupAck("r-fail", "a-4", false, false, 42L, 100L)
              .status(),
          "Invisible dialog emits FAILED");

      Path t = temp.resolve("fix2-early-link");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setHardwareSerial("01234567");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
      AttemptJournal j = new AttemptJournal(state, clock, null, "test");
      AttemptJournal.AttemptHandle p1 =
          j.startAttempt(AttemptJournal.AttemptKind.LAPTOP_SETUP, "CHASSIS_3", "windows", "", "p1");
      p1.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "ok");
      AttemptJournal.AttemptHandle p2 =
          j.startAttempt(AttemptJournal.AttemptKind.LAPTOP_SETUP, "CHASSIS_3", "windows", "", "p2");
      p2.finish(AttemptJournal.AttemptResult.SUCCESS, "0", "ok");
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        try (TrayController ctrl =
            new TrayController(
                ops,
                dep,
                pipe,
                mic,
                lo,
                ds,
                logs,
                t.resolve("tray.log"),
                clock,
                (lvl, ti, m) -> {},
                null)) {
          SetupSession blocked =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      "025CDDCC",
                      p1.attemptId(),
                      null,
                      null,
                      new RobotBootstrapper(noKeys, 200L, 15L),
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(
              SessionStatus.BLOCKED_WRONG_TARGET, blocked.status(), "Blocked wrong serial");
          assertEquals(p1.attemptId(), blocked.attemptId(), "Blocked session links parent attempt");
          String p1Rep =
              Files.readString(
                  j.attemptsRoot().resolve(p1.attemptId()).resolve(AttemptJournal.REPORT_TXT),
                  StandardCharsets.UTF_8);
          assertTrue(
              p1Rep.contains("MISMATCH_HARDWARE_SERIAL")
                  && p1Rep.contains("Result               : SUCCESS"),
              "Early wrong-target refusal linked to parent:\n" + p1Rep);

          srv.setReachable(false);
          SetupSession needsSsh =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      false,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      "025CDDCC",
                      p2.attemptId(),
                      null,
                      null,
                      new RobotBootstrapper(noKeys, 200L, 15L),
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(p2.attemptId(), needsSsh.attemptId(), "SSH-needed session links parent");
          String p2Rep =
              Files.readString(
                  j.attemptsRoot().resolve(p2.attemptId()).resolve(AttemptJournal.REPORT_TXT),
                  StandardCharsets.UTF_8);
          assertTrue(
              p2Rep.contains("NEEDS_SSH_ACCESS"), "Early SSH refusal linked to parent:\n" + p2Rep);
        }
      }
    }

    // Fix 3: Receipt write failure with writable ZIP dir fails closed & deletes orphan; flush
    // retains outbox entry when receipt update fails, then finishes with zero duplicates on retry.
    {
      Path t = temp.resolve("fix3-receipts");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      srv.seedSimulatedMatchLogs("26-12-31_23-10-00", "CHASSIS_3", cfgSha);
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      AtomicBoolean failReceipts = new AtomicBoolean(true);
      LocalFileSupport.WritePort toggleWriter =
          new LocalFileSupport.WritePort() {
            @Override
            public void writeStringAtomic(Path target, String content, boolean fsync)
                throws IOException {
              if (failReceipts.get()) {
                throw new IOException("injected receipt write failure");
              }
              LocalFileSupport.writeStringAtomic(target, content, fsync);
            }

            @Override
            public void appendLine(Path target, String line, boolean fsync) throws IOException {
              LocalFileSupport.appendLine(target, line, fsync);
            }

            @Override
            public void createDirectories(Path dir) throws IOException {
              if (failReceipts.get()) {
                throw new IOException("injected receipt mkdir failure");
              }
              Files.createDirectories(dir);
            }
          };
      RunReceiptStore rStore = new RunReceiptStore(state, clock, toggleWriter);
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        pipe.setReceiptStore(rStore);
        boolean threwRec = false;
        try {
          pipe.pullPreMutationLogs(
              new RunPullPipeline.PullOptions(
                  "rf1", null, "", "", ds, logs, null, null, clock.getAsLong(), false, true, true),
              ops,
              "PRE_MUTATION_PULL",
              "win-rf1",
              hub.resolve("code"),
              false);
        } catch (IOException expected) {
          threwRec = true;
        }
        assertTrue(threwRec, "Receipt failure blocks pre-init backup even when logsDir writable");
        try (var s = Files.list(logs)) {
          assertEquals(
              0L, s.filter(p -> p.toString().endsWith(".zip")).count(), "Orphan ZIP removed");
        }
        assertTrue(
            !pipe.findUnsyncedRemoteLogs(ops).isEmpty(), "Ledger untouched after receipt failure");

        // Now save to offline outbox with receipt writes working.
        failReceipts.set(false);
        Path offlineLogs = t.resolve("unmounted/logs");
        RunPullPipeline.PreMutationBackupResult off =
            pipe.pullPreMutationLogs(
                new RunPullPipeline.PullOptions(
                    "rf2",
                    null,
                    "",
                    "",
                    ds,
                    offlineLogs,
                    null,
                    null,
                    clock.getAsLong(),
                    false,
                    true,
                    true),
                ops,
                "PRE_MUTATION_PULL",
                "win-rf2",
                hub.resolve("code"),
                false);
        assertTrue(off.savedToOutbox(), "Saved to outbox");
        String zipName = off.bundle().zipArchive().getFileName().toString();
        assertTrue(
            Files.isRegularFile(pipe.logsOutboxDir().resolve(zipName + ".meta.json")),
            "Outbox meta persisted");

        // Pre-place colliding file to also test collision-rename + receipt-update failure dedup.
        Files.createDirectories(offlineLogs);
        Files.writeString(offlineLogs.resolve(zipName), "different-prior-zip");
        failReceipts.set(true);
        RunPullPipeline.OutboxFlushResult fFail =
            pipe.flushPendingLogsOutbox(offlineLogs, hub.resolve("code"));
        assertEquals(0, fFail.copiedCount(), "Flush not counted copied when receipt update fails");
        assertEquals(1, fFail.remainingCount(), "Outbox entry retained when receipt update fails");
        assertTrue(pipe.hasPendingLogsOutbox(), "Outbox ZIP kept for retry");
        assertTrue(
            Files.isRegularFile(pipe.logsOutboxDir().resolve(zipName + ".meta.json")),
            "Outbox meta kept for retry");
        assertEquals(
            RunReceiptStore.EvidenceState.QUEUED,
            rStore.listReceipts(5).get(0).evidenceState(),
            "Receipt remains QUEUED");

        // Null receipt store with non-blank receiptId also fails closed and retains outbox entry.
        pipe.setReceiptStore(null);
        RunPullPipeline.OutboxFlushResult fNullStore =
            pipe.flushPendingLogsOutbox(offlineLogs, hub.resolve("code"));
        assertEquals(0, fNullStore.copiedCount(), "Null receipt store does not drop outbox entry");
        assertEquals(1, fNullStore.remainingCount(), "Null receipt store retains outbox entry");
        assertTrue(pipe.hasPendingLogsOutbox(), "Outbox ZIP kept when receipt store is null");
        pipe.setReceiptStore(rStore);

        // Retry with receipts writable -> zero duplicate beyond collision rename.
        failReceipts.set(false);
        RunPullPipeline.OutboxFlushResult fOk =
            pipe.flushPendingLogsOutbox(offlineLogs, hub.resolve("code"));
        assertEquals(1, fOk.copiedCount(), "Retry completes once receipt updates");
        assertEquals(0, fOk.remainingCount(), "Outbox drained after receipt update");
        assertTrue(!pipe.hasPendingLogsOutbox(), "Outbox empty");
        assertEquals(
            RunReceiptStore.EvidenceState.COPIED_TO_TEAM_FOLDER,
            rStore.listReceipts(5).get(0).evidenceState(),
            "Receipt updated to COPIED_TO_TEAM_FOLDER");
        try (var s = Files.list(offlineLogs)) {
          assertEquals(
              2L,
              s.filter(p -> p.toString().endsWith(".zip")).count(),
              "Exactly 2 ZIPs (colliding + renamed copy, no second duplicate)");
        }
      }
      // CLI bootstrap with receipts path blocked by file exits 1 with 0 writes.
      Path blockedSt = Files.createDirectories(t.resolve("blocked-rec-st"));
      Files.writeString(blockedSt.resolve(RunReceiptStore.RECEIPTS_DIR_NAME), "blocked");
      srv.seedSimulatedMatchLogs("26-12-31_23-11-00", "CHASSIS_3", cfgSha);
      int before = srv.operationLog().size();
      int bRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              false,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              ops,
              new PackageDeployer(lo, "ct", clock),
              new RobotBootstrapper(noKeys, 200L, 15L),
              blockedSt,
              hub,
              logs,
              ds,
              null,
              clock,
              seedClearedPolicy(blockedSt, "CHASSIS_3", "025CDDCC", clock, false));
      assertEquals(1, bRc, "CLI bootstrap blocked when receipts dir unwritable");
      assertTrue(
          srv.operationLog().subList(before, srv.operationLog().size()).stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "Zero controller writes when receipts dir unwritable");
    }

    // Fix 4: Repeat FULL_STABLE after Reset Settings to STABLE -> 0 writes/restarts; reject
    // stray file, non-STABLE/TUNING directive, and mismatched bundle; show settings/recovery proof.
    {
      Path t = temp.resolve("fix4-reset-repeat");
      Path hub = Files.createDirectories(t.resolve("hub"));
      Path logs = Files.createDirectories(hub.resolve("logs"));
      Path state = Files.createDirectories(t.resolve("state"));
      Path ds = Files.createDirectories(t.resolve("ds"));
      MockRobotServer srv = new MockRobotServer(t.resolve("rio"), "roborio-2026");
      srv.setClock(clock);
      srv.setSimulateRebootOnRestart(true);
      srv.setHardwareSerial("025CDDCC");
      srv.setRobotIdentityFile("CHASSIS_3");
      srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
      RobotSafetyLockout lo = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lo, clock);
      PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
      dep.setStablePromoteVerifyTiming(400L, 15L);
      RobotBootstrapper boot = new RobotBootstrapper(noKeys, 400L, 15L);

      PrintStream origOut = System.out;
      ByteArrayOutputStream initOut = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(initOut, true, StandardCharsets.UTF_8));
        assertEquals(
            0,
            FluxTrayMain.executeBootstrapWith(
                "CHASSIS_3",
                stableZip,
                null,
                true,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                ops,
                dep,
                boot,
                state,
                hub,
                logs,
                ds,
                null,
                clock,
                seedClearedPolicy(state, "CHASSIS_3", "025CDDCC", clock, false)),
            "Initial setup ok");
      } finally {
        System.setOut(origOut);
      }
      String initText = initOut.toString(StandardCharsets.UTF_8);
      assertTrue(
          initText.contains("Effective Config  :")
              && initText.contains("Recovery Copy     : READABLE"),
          "CLI completion prints actual effective config & recovery proof:\n" + initText);

      // Run Reset Settings to STABLE (writes deploy/configs/active-profile.txt).
      Files.writeString(
          srv.rootDir().resolve("FRC_UserProgram.log"), "boot ok\n", StandardCharsets.UTF_8);
      new ConfigSwitcher(lo).switchToStableConfig(ops);
      assertTrue(
          Files.isRegularFile(srv.rootDir().resolve("deploy/configs/active-profile.txt")),
          "Reset Settings to STABLE wrote active-profile.txt");
      assertTrue(
          PackageDeployer.checkAlreadyVerifiedStable(stableZip, ops, "CHASSIS_3").isPresent(),
          "checkAlreadyVerifiedStable accepts equivalent STABLE directive after reset");
      ByteArrayOutputStream postResetBuf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(postResetBuf, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZip);
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          postResetBuf.toString(StandardCharsets.UTF_8).contains("APPROVED_BUNDLE_MATCH")
              && postResetBuf.toString(StandardCharsets.UTF_8).contains("Robot setup verified"),
          "printRobotStatus verifies matching bundle after Reset to STABLE:\n" + postResetBuf);

      // Explicit repeat FULL_STABLE via TrayController -> 0 writes, 0 restarts, shows actual proof.
      int opsBefore = srv.operationLog().size();
      int rstBefore = srv.restartCount();
      try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(f -> null, clock)) {
        RunPullPipeline pipe =
            new RunPullPipeline(hub, state, lo, mic, clock, ZoneOffset.UTC, null);
        try (TrayController ctrl =
            new TrayController(
                ops,
                dep,
                pipe,
                mic,
                lo,
                ds,
                logs,
                t.resolve("tray.log"),
                clock,
                (lvl, ti, m) -> {},
                null)) {
          SetupSession rep =
              ctrl.submitRunGuidedRobotSetup(
                      "CHASSIS_3",
                      "172.22.11.2",
                      stableZip,
                      true,
                      false,
                      false,
                      SetupMode.FULL_STABLE,
                      false,
                      "025CDDCC",
                      null,
                      null,
                      null,
                      boot,
                      null)
                  .get(5, TimeUnit.SECONDS);
          assertEquals(SessionStatus.COMPLETE, rep.status(), "Repeat after reset completes");
          assertTrue(
              rep.lastMessage().contains("settings=channel=STABLE")
                  && rep.lastMessage().contains("recovery=READABLE:")
                  && rep.lastMessage().contains("no reinstall or restart")
                  && !rep.lastMessage().contains("Installed"),
              "Guided completion includes actual settings/recovery proof:\n" + rep.lastMessage());
        }
      }
      assertEquals(rstBefore, srv.restartCount(), "0 restarts on repeat after Reset to STABLE");
      assertTrue(
          srv.operationLog().subList(opsBefore, srv.operationLog().size()).stream()
              .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
          "0 writes on repeat after Reset to STABLE");

      // Mismatched approved bundle -> APPROVED_BUNDLE_MISMATCH.
      ByteArrayOutputStream v2Buf = new ByteArrayOutputStream();
      try {
        System.setOut(new PrintStream(v2Buf, true, StandardCharsets.UTF_8));
        FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZipV2);
      } finally {
        System.setOut(origOut);
      }
      assertTrue(
          v2Buf.toString(StandardCharsets.UTF_8).contains("APPROVED_BUNDLE_MISMATCH")
              && v2Buf
                  .toString(StandardCharsets.UTF_8)
                  .contains("does not match selected approved bundle"),
          "Mismatched bundle flagged:\n" + v2Buf);

      // Stray file in deploy/ still breaks already-verified check.
      Path stray = srv.rootDir().resolve("deploy/stray.txt");
      Files.writeString(stray, "unexpected");
      assertTrue(
          PackageDeployer.checkAlreadyVerifiedStable(stableZip, ops, "CHASSIS_3").isEmpty(),
          "Stray file in deploy/ rejects repeat shortcut");
      Files.deleteIfExists(stray);

      // TUNING/STABLE (mode-only) and PRODUCTION/EXPERIMENTAL (channel-only) directives with
      // matching cfg SHA are each independently blocked on read-only status and repeat shortcut.
      Path dirFile = srv.rootDir().resolve("deploy/configs/active-profile.txt");
      for (Object[] badCase :
          new Object[][] {
            {FluxFig.Mode.TUNING, "STABLE", "STABLE", "mode-only TUNING"},
            {FluxFig.Mode.PRODUCTION, "EXPERIMENTAL", "STABLE", "channel-only EXPERIMENTAL"},
            {FluxFig.Mode.TUNING, "EXPERIMENTAL", "live-tuning", "TUNING+EXPERIMENTAL"}
          }) {
        FluxFig.Mode badMode = (FluxFig.Mode) badCase[0];
        String badCh = (String) badCase[1];
        String badPreset = (String) badCase[2];
        String label = (String) badCase[3];
        Files.writeString(
            dirFile,
            FluxFig.formatActiveProfileDirective("CHASSIS_3", badMode, cfgSha, badCh, badPreset));
        assertTrue(
            PackageDeployer.checkAlreadyVerifiedStable(stableZip, ops, "CHASSIS_3").isEmpty(),
            label + " directive rejects repeat shortcut");
        ByteArrayOutputStream tunBuf = new ByteArrayOutputStream();
        try {
          System.setOut(new PrintStream(tunBuf, true, StandardCharsets.UTF_8));
          FluxTrayMain.printRobotStatus(ops, "CHASSIS_3", stableZip);
        } finally {
          System.setOut(origOut);
        }
        assertTrue(
            tunBuf.toString(StandardCharsets.UTF_8).contains("not STABLE/PRODUCTION"),
            label + " directive blocked even when cfg matches:\n" + tunBuf);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsPlatformMismatch(ThrowingRunnable r, String message) {
    try {
      r.run();
    } catch (PackageDeployer.PlatformMismatchException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(message + " (threw " + other + ")", other);
    }
    throw new AssertionError(message + " (did not throw)");
  }

  private static Path writeSyntheticJar(
      Path jarPath,
      String marker,
      String classEntryName,
      int classMajor,
      String soEntryName,
      int elfMachineLe)
      throws IOException {
    Files.createDirectories(jarPath.getParent());
    try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(jarPath))) {
      zos.putNextEntry(new java.util.zip.ZipEntry("MARKER.txt"));
      zos.write(marker.getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      if (classEntryName != null) {
        byte[] cls =
            new byte[] {
              (byte) 0xCA,
              (byte) 0xFE,
              (byte) 0xBA,
              (byte) 0xBE,
              0,
              0,
              (byte) ((classMajor >> 8) & 0xFF),
              (byte) (classMajor & 0xFF)
            };
        zos.putNextEntry(new java.util.zip.ZipEntry(classEntryName));
        zos.write(cls);
        zos.closeEntry();
      }
      if (soEntryName != null) {
        byte[] elf = new byte[24];
        elf[0] = 0x7F;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = (byte) (elfMachineLe == 183 ? 2 : 1);
        elf[5] = 1; // little-endian
        elf[18] = (byte) (elfMachineLe & 0xFF);
        elf[19] = (byte) ((elfMachineLe >> 8) & 0xFF);
        zos.putNextEntry(new java.util.zip.ZipEntry(soEntryName));
        zos.write(elf);
        zos.closeEntry();
      }
    }
    return jarPath;
  }

  /** Rejects unescaped ')' inside cmd.exe parenthesized blocks (e.g. "item(s)"), which aborts. */
  private static void assertNoUnescapedCmdBlockCloseParen(String cmd) {
    int depth = 0;
    String[] lines = cmd.split("\r\n", -1);
    for (int i = 0; i < lines.length; i++) {
      String s = lines[i].trim();
      if (s.isEmpty()
          || s.startsWith(":")
          || s.toLowerCase(java.util.Locale.ROOT).startsWith("rem ")) {
        continue;
      }
      boolean inQuotes = false;
      for (int j = 0; j < s.length(); j++) {
        char c = s.charAt(j);
        if (c == '"') {
          inQuotes = !inQuotes;
          continue;
        }
        if (inQuotes || (j > 0 && s.charAt(j - 1) == '^')) {
          continue;
        }
        if (c == '(' && j == s.length() - 1) {
          depth++;
        } else if (c == ')' && depth > 0) {
          String lower = s.toLowerCase(java.util.Locale.ROOT);
          assertTrue(
              s.equals(")")
                  || (j == 0 && (lower.startsWith(") else (") || lower.startsWith(") else if "))),
              "Unescaped ')' inside cmd.exe block at line " + (i + 1) + ": " + lines[i]);
          depth--;
        }
      }
    }
    assertEquals(0, depth, "check-laptop.cmd parenthesized blocks must be balanced");
  }

  private static void seedClearance(
      Path stateDir, String robotId, String serial, LongSupplier clock) throws IOException {
    Files.createDirectories(stateDir);
    new RobotSetupStateStore(stateDir, clock)
        .recordMentorHardwareClearance(
            robotId, serial, true, "unit-test bench hold clear", "coach");
  }

  private static SetupGuardPolicy seedClearedPolicy(
      Path stateDir, String robotId, String serial, LongSupplier clock, boolean commissioning)
      throws IOException {
    seedClearance(stateDir, robotId, serial, clock);
    return SetupGuardPolicy.strict(
        new RobotSetupStateStore(stateDir, clock), true, commissioning, false);
  }

  private static void maybeCorruptAfterPromote(
      MockRobotServer srv, AtomicBoolean dropRecovery, AtomicBoolean dropConfig)
      throws IOException {
    if (dropRecovery.get()) {
      Files.deleteIfExists(srv.rootDir().resolve("jars/prev_stable_deploy/configs/parameters.csv"));
    }
    if (dropConfig.get()) {
      Files.deleteIfExists(srv.rootDir().resolve("logs/run-meta.json"));
      Files.deleteIfExists(srv.rootDir().resolve("U/logs/run-meta.json"));
      Files.deleteIfExists(srv.rootDir().resolve("deploy/configs/active-profile.txt"));
    }
  }

  private static void assertBootstrapThrowsNoWrite(
      MockRobotServer srv, ThrowingRunnable action, String label) {
    int opsBefore = srv.operationLog().size();
    int restartsBefore = srv.restartCount();
    boolean threw = false;
    try {
      action.run();
    } catch (Exception expected) {
      threw = true;
    }
    assertTrue(threw, label + ": expected refusal exception");
    assertEquals(restartsBefore, srv.restartCount(), label + ": 0 restarts");
    assertTrue(
        srv.operationLog().subList(opsBefore, srv.operationLog().size()).stream()
            .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
        label + ": 0 writes");
  }

  private static int runStatusQuiet(
      RobotFileOps ops, FluxTrayMain.StatusCheckOptions opts, StringBuilder outCapture)
      throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream orig = System.out;
    try {
      System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
      return FluxTrayMain.printRobotStatusWithOptions(ops, opts);
    } finally {
      System.setOut(orig);
      if (outCapture != null) {
        outCapture.setLength(0);
        outCapture.append(buf.toString(StandardCharsets.UTF_8));
      }
    }
  }

  static void testCuj1aGetReadyAndCuj1bInitRepairContracts() throws Exception {
    Path temp = createTempDir("fluxtray-cuj1-");
    long baseMs = 1_798_820_500_000L;
    AtomicLong clk = new AtomicLong(baseMs);
    LongSupplier clock = clk::get;
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "6a318b5a", false, cfgSha, "ct"),
            writeMinimalJar(temp.resolve("stable.jar"), "CUJ1_STABLE"),
            cfg);
    RobotBootstrapper.LocalKeyInstaller noKeys =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path p) {
            return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAICuj1Test ct";
          }

          @Override
          public void installKeyInteractively(String h, String u, String d, String k) {
            throw new AssertionError("Interactive SSH must not run here");
          }
        };

    // Host pinning stays on one route mid-operation and bounds reachability probes.
    AtomicBoolean host1Up = new AtomicBoolean(true);
    AtomicBoolean host2Up = new AtomicBoolean(true);
    List<String> invokedTargets = new ArrayList<>();
    SshRobotTransport pinned =
        new SshRobotTransport(
            List.of("172.22.11.2", "10.104.13.2"),
            false,
            (argv, stdin, timeout) -> {
              invokedTargets.add(
                  argv.stream().filter(a -> a.startsWith("lvuser@")).findFirst().orElse(""));
              return new SshRobotTransport.ProcessResult(0, "ok", "");
            },
            h -> "172.22.11.2".equals(h) ? host1Up.get() : host2Up.get());
    assertTrue(pinned.pinDiscoveredHost(Duration.ofSeconds(1)), "Pins USB host");
    assertEquals("172.22.11.2", pinned.pinnedHost(), "Pinned host recorded");
    pinned.preferHost("10.104.13.2");
    assertEquals("172.22.11.2", pinned.activeHost(), "preferHost ignored while pinned");
    host1Up.set(false);
    assertTrue(!pinned.isReachable(Duration.ofMillis(200)), "Pinned host down does not fail over");
    assertTrue(!pinned.pinDiscoveredHost(Duration.ofMillis(200)), "Discovery stays on pinned host");
    pinned.exec("echo hi", null, Duration.ofSeconds(1));
    assertEquals("lvuser@172.22.11.2", invokedTargets.get(0), "exec stays on pinned host");
    pinned.unpinHost();
    assertTrue(pinned.pinDiscoveredHost(Duration.ofSeconds(1)), "Switches after unpin");
    assertEquals("10.104.13.2", pinned.pinnedHost(), "Pinned to radio host after unpin");
    host2Up.set(false);
    pinned.unpinHost();
    assertTrue(!pinned.isReachable(Duration.ofMillis(100)), "All hosts down -> unreachable");

    // CLI auto-host discovery and conflicting/unapproved flag rejection.
    RobotSafetyLockout cliLo = new RobotSafetyLockout();
    RobotFileOps autoOps =
        FluxTrayMain.buildRobotFileOps(
            FluxTrayCli.parse(new String[] {"--robot-status", "--roborio"}), cliLo, clock);
    assertEquals(
        SshRobotTransport.ROBORIO_CANDIDATE_HOSTS.get(0),
        autoOps.activeHost(),
        "Default roboRIO discovery starts with USB host");
    RobotFileOps autoWordOps =
        FluxTrayMain.buildRobotFileOps(
            FluxTrayCli.parse(new String[] {"--robot-status", "--roborio", "--host", "auto"}),
            cliLo,
            clock);
    assertEquals(
        SshRobotTransport.ROBORIO_CANDIDATE_HOSTS.get(0),
        autoWordOps.activeHost(),
        "auto host selects multi-route discovery");
    for (String[] badArgs :
        new String[][] {
          {"--robot-status", "--get-ready", "--init-repair"},
          {"--bootstrap-roborio", "CHASSIS_3", "--identity-only", "--mentor-commissioning"},
          {"--bootstrap-roborio", "CHASSIS_3", "--identity-only", "--allow-serial-replacement"},
          {
            "--hardware-clearance",
            "CHASSIS_3",
            "--cleared",
            "--hold",
            "--mentor",
            "m",
            "--reason",
            "r"
          },
          {"--robot-status", "--deadline-ms", "0"}
        }) {
      assertEquals(
          FluxTrayCli.USAGE_EXIT_CODE,
          FluxTrayMain.execute(badArgs, clock),
          "CLI rejects invalid args: " + java.util.Arrays.toString(badArgs));
    }

    // Tray launcher helper isolation and allowlist.
    Path appDir = Files.createDirectories(temp.resolve("app-dir"));
    Path hubDir = Files.createDirectories(temp.resolve("hub-dir"));
    Path fakeJar = Files.writeString(appDir.resolve("FluxTray.jar"), "PK");
    Files.writeString(hubDir.resolve("Start-Practice.cmd"), "@echo off\r\n");
    assertTrue(
        TrayBootstrapConsole.findLaptopCheckLauncher(fakeJar, hubDir, true).isEmpty(),
        "localOnly skips hubDir launcher");
    Path localCmd = Files.writeString(appDir.resolve("check-laptop.cmd"), "@echo off\r\n");
    assertEquals(
        localCmd.toAbsolutePath().normalize(),
        TrayBootstrapConsole.findLaptopCheckLauncher(fakeJar, hubDir, true).orElseThrow(),
        "localOnly resolves local check-laptop.cmd");
    assertTrue(
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
                appDir, "check-laptop.cmd", "--get-ready")
            .contains("--get-ready"),
        "Launch script forwards --get-ready");
    assertTrue(
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
                appDir, "check-laptop.cmd", "--init-repair")
            .contains("--init-repair"),
        "Launch script forwards --init-repair");
    boolean badModeThrew = false;
    try {
      TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
          appDir, "check-laptop.cmd", "--repair & calc");
    } catch (IllegalArgumentException expected) {
      badModeThrew = true;
    }
    assertTrue(badModeThrew, "Launch script rejects non-allowlisted mode argument");

    // Get Ready and Initialize/Repair end-to-end safety contracts.
    Path state = Files.createDirectories(temp.resolve("state"));
    Path otherState = Files.createDirectories(temp.resolve("other-state"));
    Path holdState = Files.createDirectories(temp.resolve("hold-state"));
    RobotSetupStateStore store = new RobotSetupStateStore(state, clock);
    MockRobotServer srv = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    srv.setClock(clock);
    srv.setSimulateRebootOnRestart(true);
    srv.setHardwareSerial("025CDDCC");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    AtomicInteger execCount = new AtomicInteger();
    AtomicLong sleepMs = new AtomicLong();
    AtomicBoolean dropRecoveryAfterPromote = new AtomicBoolean();
    AtomicBoolean dropConfigAfterPromote = new AtomicBoolean();
    RobotTransport mockTx =
        new DelegatingRobotTransport(srv) {
          @Override
          public ExecResult exec(String cmd, byte[] in, Duration to) throws IOException {
            execCount.incrementAndGet();
            long d = sleepMs.get();
            if (d > 0L) {
              try {
                Thread.sleep(d);
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", ie);
              }
            }
            ExecResult r = super.exec(cmd, in, to);
            if (cmd != null
                && (cmd.contains(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE)
                    || cmd.contains("jars/prev_stable_deploy"))) {
              maybeCorruptAfterPromote(srv, dropRecoveryAfterPromote, dropConfigAfterPromote);
            }
            return r;
          }

          @Override
          public ExecResult put(Path localFile, String remotePath, String pre, Duration to)
              throws IOException {
            ExecResult r = super.put(localFile, remotePath, pre, to);
            if (remotePath != null
                && remotePath.contains(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE)) {
              maybeCorruptAfterPromote(srv, dropRecoveryAfterPromote, dropConfigAfterPromote);
            }
            return r;
          }
        };
    RobotSafetyLockout lo = new RobotSafetyLockout();
    RobotFileOps ops = new RobotFileOps(mockTx, lo, clock, false);
    PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
    dep.setStablePromoteVerifyTiming(400L, 15L);
    RobotBootstrapper boot = new RobotBootstrapper(noKeys, 400L, 15L);

    // Block writes when unapproved, uncleared, unregistered, or in unsafe safety state.
    SetupGuardPolicy clearedUnapproved =
        SetupGuardPolicy.strict(new RobotSetupStateStore(otherState, clock), false, false, false);
    seedClearance(otherState, "CHASSIS_3", "025CDDCC", clock);
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                clearedUnapproved),
        "missing mentor approval");
    SetupGuardPolicy approvedUncleared =
        SetupGuardPolicy.strict(new RobotSetupStateStore(holdState, clock), true, false, false);
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedUncleared),
        "absent hardware clearance");
    new RobotSetupStateStore(holdState, clock)
        .recordMentorHardwareClearance("CHASSIS_3", "025CDDCC", false, "blocks only", "coach");
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedUncleared),
        "explicit HOLD clearance");

    SetupGuardPolicy fuelPol = seedClearedPolicy(state, "FUEL", "CAFE1234", clock, false);
    srv.setHardwareSerial("CAFE1234");
    srv.setRobotIdentityFile("FUEL");
    srv.setRobotStateFile(false, false, "FUEL", clock.getAsLong());
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "FUEL",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "CAFE1234",
                null,
                null,
                null,
                fuelPol),
        "unregistered serial blocked");
    srv.setHardwareSerial("025CDDCC");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());

    SetupGuardPolicy approvedCleared =
        seedClearedPolicy(state, "CHASSIS_3", "025CDDCC", clock, false);
    srv.setRobotStateFile(true, false, "CHASSIS_3", clock.getAsLong());
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedCleared),
        "ENABLED blocked");
    lo.updateState(false, false, clk.addAndGet(1_000L));
    srv.setRobotStateFile(false, true, "CHASSIS_3", clock.getAsLong());
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedCleared),
        "FMS blocked");
    lo.updateState(false, false, clk.addAndGet(1_000L));
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong() - 60_000L);
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedCleared),
        "stale heartbeat blocked");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clk.addAndGet(1_000L));
    lo.updateState(false, false, clk.get());
    srv.clearRobotStateFile();
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedCleared),
        "absent heartbeat blocked without commissioning");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    srv.setRobotJvmRunning(false);
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                null,
                null,
                null,
                approvedCleared),
        "stopped JVM blocked without commissioning");
    srv.setRobotJvmRunning(true);

    // Recheck immediately after beforeWrite backup aborts on serial or identity swap.
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                sOps -> srv.setHardwareSerial("DEAD9999"),
                null,
                null,
                approvedCleared),
        "serial swap during backup");
    srv.setHardwareSerial("025CDDCC");
    assertBootstrapThrowsNoWrite(
        srv,
        () ->
            boot.bootstrap(
                "CHASSIS_3",
                ops,
                dep,
                null,
                true,
                stableZip,
                false,
                SetupMode.FULL_STABLE,
                false,
                "025CDDCC",
                sOps -> {
                  srv.setRobotIdentityFile("FUEL");
                  srv.setRobotStateFile(false, false, "FUEL", clock.getAsLong());
                },
                null,
                null,
                approvedCleared),
        "identity swap during backup");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());

    // Post-write unreadable recovery copy and effective config yield exit 3 without baseline.
    Path recFailState = Files.createDirectories(temp.resolve("rec-fail-state"));
    SetupGuardPolicy recFailPol =
        seedClearedPolicy(recFailState, "CHASSIS_3", "025CDDCC", clock, false);
    dropRecoveryAfterPromote.set(true);
    int recRc =
        FluxTrayMain.executeBootstrapWith(
            "CHASSIS_3",
            stableZip,
            null,
            true,
            true,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            ops,
            dep,
            boot,
            recFailState,
            null,
            null,
            null,
            null,
            clock,
            recFailPol);
    dropRecoveryAfterPromote.set(false);
    assertEquals(3, recRc, "Unreadable recovery copy after install exits 3");
    assertEquals(
        SessionStatus.COMPLETE_UNVERIFIED,
        new RobotSetupStateStore(recFailState, clock).load().orElseThrow().status(),
        "Unreadable recovery marks COMPLETE_UNVERIFIED");
    assertTrue(
        new RobotSetupStateStore(recFailState, clock)
            .loadVerifiedBaseline("ct", "CHASSIS_3")
            .isEmpty(),
        "No baseline saved when recovery copy unreadable");

    Path cfgFailState = Files.createDirectories(temp.resolve("cfg-fail-state"));
    SetupGuardPolicy cfgFailPol =
        seedClearedPolicy(cfgFailState, "CHASSIS_3", "025CDDCC", clock, false);
    dropConfigAfterPromote.set(true);
    int cfgRc =
        FluxTrayMain.executeBootstrapWith(
            "CHASSIS_3",
            stableZip,
            null,
            true,
            true,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            ops,
            dep,
            boot,
            cfgFailState,
            null,
            null,
            null,
            null,
            clock,
            cfgFailPol);
    dropConfigAfterPromote.set(false);
    assertEquals(3, cfgRc, "Unreadable effective config after install exits 3");
    assertTrue(
        new RobotSetupStateStore(cfgFailState, clock)
            .loadVerifiedBaseline("ct", "CHASSIS_3")
            .isEmpty(),
        "No baseline saved when effective config unreadable");

    // Successful mentor-approved install creates baseline and instructs Run Get Ready.
    StringBuilder out = new StringBuilder();
    PrintStream origOut = System.out;
    ByteArrayOutputStream bootBuf = new ByteArrayOutputStream();
    int okRc;
    try {
      System.setOut(new PrintStream(bootBuf, true, StandardCharsets.UTF_8));
      okRc =
          FluxTrayMain.executeBootstrapWith(
              "CHASSIS_3",
              stableZip,
              null,
              true,
              true,
              SetupMode.FULL_STABLE,
              false,
              "025CDDCC",
              null,
              ops,
              dep,
              boot,
              state,
              null,
              null,
              null,
              null,
              clock,
              approvedCleared);
    } finally {
      System.setOut(origOut);
    }
    assertEquals(0, okRc, "Approved cleared bootstrap succeeds");
    assertTrue(
        bootBuf.toString(StandardCharsets.UTF_8).contains("Run Get Ready"),
        "Bootstrap next action directs to Run Get Ready:\n" + bootBuf);
    VerifiedBaseline savedBase = store.loadVerifiedBaseline("ct", "CHASSIS_3").orElseThrow();
    assertEquals("025CDDCC", savedBase.hardwareSerial(), "Baseline saves hardware serial");
    Files.writeString(srv.rootDir().resolve("FRC_UserProgram.log"), "boot ok\n");

    // Already-verified repeat succeeds with 0 writes/restarts even without approval or clearance.
    int opsBeforeRep = srv.operationLog().size();
    int rstBeforeRep = srv.restartCount();
    AtomicInteger backupCalls = new AtomicInteger();
    SetupGuardPolicy unapprovedHold =
        SetupGuardPolicy.strict(new RobotSetupStateStore(holdState, clock), false, false, false);
    RobotBootstrapper.BootstrapResult repRes =
        boot.bootstrap(
            "CHASSIS_3",
            ops,
            dep,
            null,
            true,
            stableZip,
            false,
            SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            sOps -> backupCalls.incrementAndGet(),
            null,
            null,
            unapprovedHold);
    assertTrue(!repRes.installedOrRestarted(), "Repeat does not reinstall or restart");
    assertEquals(0, backupCalls.get(), "Repeat does not run duplicate backup");
    assertEquals(rstBeforeRep, srv.restartCount(), "Repeat 0 restarts");
    assertTrue(
        srv.operationLog().subList(opsBeforeRep, srv.operationLog().size()).stream()
            .noneMatch(o -> o.startsWith("put:") || o.startsWith("uploadAtomic:")),
        "Repeat 0 writes");
    assertTrue(
        !new RobotSetupStateStore(holdState, clock)
            .loadHardwareClearance("CHASSIS_3")
            .isClearedFor("CHASSIS_3", "025CDDCC"),
        "Software repair/repeat never clears hardware hold");

    // Get Ready: missing baseline blocks and routes to Initialize/Repair without full fallback.
    Path noBaseState = Files.createDirectories(temp.resolve("no-base-state"));
    RobotSetupStateStore noBaseStore = new RobotSetupStateStore(noBaseState, clock);
    noBaseStore.recordMentorHardwareClearance("CHASSIS_3", "025CDDCC", true, "ok", "coach");
    noBaseStore.startOrResume(
        "CHASSIS_3",
        "172.22.11.2",
        "roborio-2026",
        stableZip.toString(),
        SessionStatus.COMPLETE,
        "old",
        false,
        false);
    Path noBaseJson = temp.resolve("nobase.json");
    execCount.set(0);
    int opsBeforeGr = srv.operationLog().size();
    int nbRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                noBaseState,
                "ct",
                "att-nb",
                5_000L,
                noBaseJson,
                false,
                false),
            out);
    assertEquals(1, nbRc, "Missing baseline exits 1 and refuses quick fallback pass");
    assertEquals(1, execCount.get(), "Missing baseline runs 1 exec call (no full hash fallback)");
    var nbMap = FluxJson.parseFlatObject(Files.readString(noBaseJson));
    assertEquals("MISSING_BASELINE", nbMap.get("robotStatus"), "Status is MISSING_BASELINE");
    assertEquals("BASELINE_MISSING", nbMap.get("verificationMode"), "Mode is BASELINE_MISSING");
    assertEquals("NONE", nbMap.get("verificationDepth"), "Depth is NONE on missing baseline");
    assertEquals("false", nbMap.get("overallPass"), "overallPass is false on missing baseline");
    assertTrue(
        nbMap.get("nextAction").contains("Initialize/Repair"),
        "Missing baseline routes to Initialize/Repair: " + nbMap.get("nextAction"));
    assertTrue(
        noBaseStore.loadVerifiedBaseline("ct", "CHASSIS_3").isEmpty(),
        "Get Ready without --record-baseline does not invent baseline");
    assertTrue(
        srv.operationLog().subList(opsBeforeGr, srv.operationLog().size()).stream()
            .noneMatch(o ->
                o.startsWith("put:") || o.startsWith("uploadAtomic:") || o.startsWith("restart:")),
        "Get Ready performs 0 writes/restarts");

    // Hardware hold with valid baseline exits 1 and surfaces QUICK_METADATA honestly.
    Path heldGrState = Files.createDirectories(temp.resolve("held-gr-state"));
    RobotSetupStateStore heldGrStore = new RobotSetupStateStore(heldGrState, clock);
    heldGrStore.saveVerifiedBaseline(savedBase);
    Path heldJson = temp.resolve("held.json");
    int heldRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-h",
                5_000L,
                heldJson,
                false,
                false),
            out);
    assertEquals(1, heldRc, "Absent clearance exits 1");
    var heldMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals("HARDWARE_HOLD", heldMap.get("robotStatus"), "Status HARDWARE_HOLD");
    assertEquals("QUICK_METADATA", heldMap.get("verificationDepth"), "Depth QUICK_METADATA");
    assertTrue(
        heldMap.get("verificationDepthNote").contains("not proof of every byte"),
        "Quick note is honest");
    assertEquals("false", heldMap.get("overallPass"), "overallPass false on hold");

    // CLI hardware clearance clears only matching serial.
    assertEquals(
        0,
        FluxTrayMain.execute(
            new String[] {
              "--hardware-clearance",
              "CHASSIS_3",
              "--serial",
              "01234567",
              "--cleared",
              "--mentor",
              "coach",
              "--reason",
              "wrong-serial",
              "--state-dir",
              heldGrState.toString()
            },
            clock),
        "CLI records clearance for other serial");
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-ws",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Wrong serial clearance remains blocked");
    var wsMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals(
        "NOT_MATCHED", wsMap.get("hardwareClearanceStatus"), "Wrong serial clearance NOT_MATCHED");
    assertEquals(
        "CLEARED", wsMap.get("expectedClearanceStatus"), "Expected clearance record CLEARED");
    assertEquals("false", wsMap.get("hardwareClearanceMatches"), "Clearance match flag false");
    assertEquals(
        0,
        FluxTrayMain.execute(
            new String[] {
              "--hardware-clearance",
              "CHASSIS_3",
              "--serial",
              "025CDDCC",
              "--cleared",
              "--mentor",
              "coach",
              "--reason",
              "bench",
              "--state-dir",
              heldGrState.toString()
            },
            clock),
        "CLI records clearance for 025CDDCC");
    execCount.set(0);
    int passRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-ok",
                5_000L,
                heldJson,
                false,
                false),
            out);
    assertEquals(0, passRc, "Cleared matching serial exits 0");
    assertEquals(1, execCount.get(), "Quick path uses 1 exec");
    var passMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals("PASS", passMap.get("robotStatus"), "Status PASS");
    assertEquals("true", passMap.get("overallPass"), "overallPass true");
    assertTrue(
        passMap.get("nextAction").contains("Start pre-drive checks"),
        "nextAction instructs Start pre-drive checks");
    HardwareClearance loadedClr = heldGrStore.loadHardwareClearance("CHASSIS_3");
    assertTrue(loadedClr.isClearedFor("CHASSIS_3", "025CDDCC"), "Clearance persisted");

    // Interrupted setup blocks quick mode with INTERRUPTED_SETUP exit 1 and 1 exec (no fallback).
    heldGrStore.startOrResume(
        "CHASSIS_3",
        "172.22.11.2",
        "roborio-2026",
        stableZip.toString(),
        SessionStatus.INTERRUPTED,
        "aborted",
        false,
        false);
    execCount.set(0);
    int intRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-int",
                5_000L,
                heldJson,
                false,
                false),
            out);
    assertEquals(1, intRc, "Interrupted setup exits 1");
    assertEquals(
        1, execCount.get(), "Interrupted setup routes to Initialize/Repair without hash fallback");
    var intMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals("INTERRUPTED_SETUP", intMap.get("robotStatus"), "Status INTERRUPTED_SETUP");
    assertEquals("NONE", intMap.get("verificationDepth"), "Depth NONE on interrupted setup");
    assertTrue(
        intMap.get("nextAction").contains("Initialize/Repair"),
        "Interrupted setup routes to Initialize/Repair");
    heldGrStore.clear();

    // Changed settings alone and missing recovery copy return NEEDS_REPAIR exit 1.
    Path dirFile = srv.rootDir().resolve("deploy/configs/active-profile.txt");
    Files.writeString(
        dirFile,
        FluxFig.formatActiveProfileDirective(
            "CHASSIS_3", FluxFig.Mode.TUNING, cfgSha, "STABLE", "STABLE"));
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-cfg",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Changed settings exits 1");
    Files.deleteIfExists(dirFile);
    Path recParams = srv.rootDir().resolve("jars/prev_stable_deploy/configs/parameters.csv");
    byte[] savedParams = Files.readAllBytes(recParams);
    Files.deleteIfExists(recParams);
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-rec",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Missing recovery parameters.csv exits 1");
    Files.write(recParams, savedParams);

    // Wrong robot, unregistered serial, wrong serial, stale/ENABLED/FMS exit 1.
    srv.setRobotIdentityFile("FUEL");
    srv.setRobotStateFile(false, false, "FUEL", clock.getAsLong());
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-wr",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Wrong robot exits 1");
    var wrMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals("FUEL", wrMap.get("robotId"), "robotId reports observed FUEL, not expected");
    assertEquals("FUEL", wrMap.get("observedRobotId"), "observedRobotId is FUEL");
    assertEquals("CHASSIS_3", wrMap.get("expectedRobotId"), "expectedRobotId is CHASSIS_3");
    assertEquals(
        "NOT_MATCHED", wrMap.get("hardwareClearanceStatus"), "Wrong robot clearance NOT_MATCHED");
    assertEquals(
        "CLEARED", wrMap.get("expectedClearanceStatus"), "Expected robot clearance CLEARED");
    assertEquals(
        "false", wrMap.get("hardwareClearanceMatches"), "Wrong robot clearance matches false");
    assertEquals("NONE", wrMap.get("verificationDepth"), "Blocked check reports depth NONE");
    assertTrue(
        !out.toString().contains("HOLD [CLEARED]"),
        "Stdout never prints contradictory HOLD [CLEARED]");
    srv.setHardwareSerial("CAFE1234");
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "FUEL",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-ur",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Unregistered serial exits 1");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    srv.setHardwareSerial("99999999");
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-bs",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Wrong serial exits 1");
    srv.setHardwareSerial("025CDDCC");
    srv.setRobotStateFile(true, false, "CHASSIS_3", clock.getAsLong());
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-en",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "ENABLED exits 1");
    srv.setRobotStateFile(false, true, "CHASSIS_3", clock.getAsLong());
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-fms",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "FMS exits 1");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong() - 60_000L);
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-st",
                5_000L,
                heldJson,
                false,
                false),
            out),
        "Stale heartbeat exits 1");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clk.addAndGet(1_000L));
    lo.updateState(false, false, clk.get());
    srv.setReachable(false);
    int discRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-dc",
                5_000L,
                heldJson,
                false,
                false),
            out);
    assertEquals(2, discRc, "Disconnected exits 2");
    var dcMap = FluxJson.parseFlatObject(Files.readString(heldJson));
    assertEquals("", dcMap.get("robotId"), "Disconnected robotId is empty, not expected");
    assertEquals("", dcMap.get("observedRobotId"), "Disconnected observedRobotId is empty");
    assertEquals("CHASSIS_3", dcMap.get("expectedRobotId"), "Disconnected expectedRobotId kept");
    assertEquals(
        "false", dcMap.get("hardwareClearanceMatches"), "Disconnected clearance match false");
    assertTrue(
        dcMap.get("nextAction").contains("Reconnect and retry"),
        "Disconnected recommends Reconnect and retry");
    srv.setReachable(true);

    sleepMs.set(600L);
    Path toJson = temp.resolve("timeout.json");
    int toRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-to",
                120L,
                toJson,
                false,
                false),
            out);
    sleepMs.set(0L);
    assertEquals(FluxTrayMain.TIMEOUT_EXIT_CODE, toRc, "Timeout exits 4");
    String toRaw = Files.readString(toJson);
    Thread.sleep(200L);
    assertEquals(toRaw, Files.readString(toJson), "Late worker does not overwrite timeout result");
    var toMap = FluxJson.parseFlatObject(toRaw);
    assertEquals("NOT_VERIFIED", toMap.get("robotStatus"), "Timeout status NOT_VERIFIED");
    assertEquals("true", toMap.get("timedOut"), "Timeout flag true");

    // Expired/discarded baseline save must not write a baseline file.
    Path lateBaseState = Files.createDirectories(temp.resolve("late-base-state"));
    RobotSetupStateStore lateBaseStore = new RobotSetupStateStore(lateBaseState, clock);
    PackageDeployer.DeployStamp dummyStamp =
        new PackageDeployer.DeployStamp("STABLE_v1", "STABLE", "6a318b5a", cfgSha, "ct", baseMs);
    FluxTrayMain.trySaveVerifiedBaseline(
        lateBaseStore,
        "ct",
        "CHASSIS_3",
        "025CDDCC",
        ops,
        stableZip,
        dummyStamp,
        "channel=STABLE",
        clock.getAsLong(),
        null,
        Long.MAX_VALUE,
        new AtomicBoolean(true));
    assertTrue(
        lateBaseStore.loadVerifiedBaseline("ct", "CHASSIS_3").isEmpty(),
        "Discarded deadline worker must not persist VerifiedBaseline");
    AtomicBoolean midDiscard = new AtomicBoolean(false);
    RobotFileOps midDiscardOps =
        new RobotFileOps(
            new DelegatingRobotTransport(srv) {
              @Override
              public ExecResult exec(String remoteCmd, byte[] stdin, Duration to)
                  throws IOException {
                ExecResult r = super.exec(remoteCmd, stdin, to);
                midDiscard.set(true);
                return r;
              }
            },
            lo,
            clock,
            false);
    FluxTrayMain.trySaveVerifiedBaseline(
        lateBaseStore,
        "ct",
        "CHASSIS_3",
        "025CDDCC",
        midDiscardOps,
        stableZip,
        dummyStamp,
        "channel=STABLE",
        clock.getAsLong(),
        null,
        Long.MAX_VALUE,
        midDiscard);
    assertTrue(
        lateBaseStore.loadVerifiedBaseline("ct", "CHASSIS_3").isEmpty(),
        "Mid-call deadline expiration must not persist VerifiedBaseline");

    // Unified laptop identity reads installDir/laptop-id.txt and rejects unassigned baselines.
    Path instHint = Files.createDirectories(temp.resolve("inst-hint"));
    Files.writeString(instHint.resolve("laptop-id.txt"), "\nCT-Pit-07\n", StandardCharsets.UTF_8);
    assertEquals(
        "ct-pit-07",
        FluxTrayMain.resolveLaptopId(null, instHint),
        "resolveLaptopId reads normalized laptop-id.txt from install dir");
    String unassignedMsg =
        FluxTrayMain.trySaveVerifiedBaseline(
            lateBaseStore,
            "unassigned",
            "CHASSIS_3",
            "025CDDCC",
            ops,
            stableZip,
            dummyStamp,
            "channel=STABLE",
            clock.getAsLong());
    assertTrue(
        unassignedMsg.contains("unassigned")
            && lateBaseStore.loadVerifiedBaseline("unassigned", "CHASSIS_3").isEmpty(),
        "Refuses to save baseline for unassigned laptop ID");
    int unassRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "unassigned",
                "att-unass",
                5_000L,
                heldJson,
                false,
                false),
            out);
    assertEquals(1, unassRc, "Unassigned laptop ID cannot pass quick Get Ready");
    assertEquals(
        "MISSING_BASELINE",
        FluxJson.parseFlatObject(Files.readString(heldJson)).get("robotStatus"),
        "Unassigned laptop ID reports MISSING_BASELINE");

    // Tray launcher wrapper keeps --interactive and propagates isolated paths + launch epoch.
    String trayGrScript =
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
            Path.of("C:\\Iso\\inst"),
            "check-laptop.cmd",
            "--get-ready",
            Path.of("C:\\Iso\\inst"),
            Path.of("C:\\Iso\\state"),
            Path.of("C:\\Iso\\hub"),
            "ct-pit-07",
            1798820500123L);
    assertTrue(
        trayGrScript.contains("--get-ready --interactive")
            && trayGrScript.contains("set \"FLUX_INSTALL_DIR=")
            && trayGrScript.contains("set \"FLUX_STATE_DIR=")
            && trayGrScript.contains("set \"FLUX_HUB_DIR=")
            && trayGrScript.contains("set \"FLUX_LAPTOP_ID=ct-pit-07\"")
            && trayGrScript.contains("set \"FLUX_LAUNCH_EPOCH_MS=1798820500123\""),
        "Tray Get Ready launch script includes --interactive and isolated env vars:\n"
            + trayGrScript);
    String trayIrScript =
        TrayBootstrapConsole.buildWindowsLaptopCheckLaunchScript(
            Path.of("C:\\Iso\\inst"),
            "check-laptop.cmd",
            "--init-repair",
            Path.of("C:\\Iso\\inst"),
            Path.of("C:\\Iso\\state"),
            Path.of("C:\\Iso\\hub"),
            "ct-pit-07",
            1798820500123L);
    assertTrue(
        trayIrScript.contains("--init-repair --interactive")
            && !trayIrScript.contains("FLUX_LAUNCH_EPOCH_MS="),
        "Tray Init/Repair launch script includes --interactive without Get Ready epoch:\n"
            + trayIrScript);

    // Timeout also clears robotId and expected/observed fields stay separated.
    assertEquals("", toMap.get("robotId"), "Timeout robotId is empty");
    assertEquals("", toMap.get("observedRobotId"), "Timeout observedRobotId is empty");
    assertEquals("CHASSIS_3", toMap.get("expectedRobotId"), "Timeout expectedRobotId kept");

    // Quick mode when batched metadata probe is unavailable (meta == null) blocks without passing.
    RobotFileOps noBatchOps =
        new RobotFileOps(
            new DelegatingRobotTransport(srv) {
              @Override
              public ExecResult exec(String remoteCmd, byte[] stdin, Duration to)
                  throws IOException {
                if (remoteCmd.contains(RemoteStatusProbe.META_HEADER_PREFIX)) {
                  return new ExecResult(0, "", "");
                }
                return super.exec(remoteCmd, stdin, to);
              }
            },
            lo,
            clock,
            false);
    Path noMetaJson = temp.resolve("no-meta.json");
    int noMetaRc =
        runStatusQuiet(
            noBatchOps,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-nometa",
                5_000L,
                noMetaJson,
                false,
                false),
            out);
    var noMetaMap = FluxJson.parseFlatObject(Files.readString(noMetaJson));
    assertEquals(1, noMetaRc, "Missing batched metadata exits 1 in quick mode");
    assertEquals(
        "MISSING_BASELINE", noMetaMap.get("robotStatus"), "No-meta status MISSING_BASELINE");
    assertEquals("false", noMetaMap.get("overallPass"), "No-meta overallPass false");

    // Multi-host TCP discovery respects overall deadline without hanging across candidate hosts.
    AtomicInteger probedHosts = new AtomicInteger();
    SshRobotTransport slowMulti =
        new SshRobotTransport(
            List.of("10.104.13.2", "172.22.11.2", "roboRIO-10413-FRC.local"),
            false,
            null,
            host -> {
              probedHosts.incrementAndGet();
              try {
                Thread.sleep(250L);
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
              }
              return false;
            });
    long mhStart = System.nanoTime();
    Path mhJson = temp.resolve("mh-timeout.json");
    int mhRc =
        runStatusQuiet(
            new RobotFileOps(slowMulti, lo, clock, false),
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                heldGrState,
                "ct",
                "att-mh",
                150L,
                mhJson,
                false,
                false),
            out);
    long mhElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mhStart);
    assertEquals(FluxTrayMain.TIMEOUT_EXIT_CODE, mhRc, "Slow multi-host discovery exits 4");
    assertTrue(
        mhElapsedMs < 500L && probedHosts.get() < 3,
        "Multi-host discovery stopped within deadline: elapsedMs="
            + mhElapsedMs
            + " probed="
            + probedHosts.get());

    // Static contract checks on Windows launcher and setup script.
    String cmd = Files.readString(Path.of("scripts/check-laptop.cmd"), StandardCharsets.UTF_8);
    assertTrue(
        cmd.indexOf(":parse_args") > 0
            && cmd.indexOf(":parse_args") < cmd.indexOf(":verify_bundle"),
        "check-laptop.cmd parses args before verify_bundle");
    assertTrue(
        cmd.contains("[1] Get Ready")
            && cmd.contains("[2] Initialize/Repair")
            && cmd.contains("[A] Advanced")
            && cmd.contains(":finalize_stale_attempt")
            && cmd.contains(":handoff_local_get_ready")
            && cmd.contains(":get_ready_upgrade_needed")
            && cmd.contains(":pause_if_interactive")
            && cmd.contains(":resolve_paths")
            && cmd.contains("--install-dir")
            && cmd.contains("--state-dir")
            && cmd.contains("--hub-dir")
            && cmd.contains("--parent-attempt-id")
            && cmd.contains("flux-paths.env")
            && cmd.contains("PARENT_ATTEMPT_ID")
            && cmd.contains("goto :post_run_get_ready")
            && cmd.contains(":post_run_get_ready")
            && cmd.contains("FLUX_GR_HANDOFF=1")
            && cmd.contains("Cannot combine --get-ready and --retry"),
        "check-laptop.cmd exposes separated modes, isolated paths, parent linking, and guards");
    // Ban ungrouped unquoted '&' (other than '2>&1' / '^&') on cmd.exe `if` lines.
    String[] cmdLines = cmd.split("\r?\n");
    for (int i = 0; i < cmdLines.length; i++) {
      String trimmed = cmdLines[i].trim();
      if (!trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("if ")) {
        continue;
      }
      boolean inQuotes = false;
      for (int c = 0; c < trimmed.length(); c++) {
        char ch = trimmed.charAt(c);
        if (ch == '"') {
          inQuotes = !inQuotes;
        } else if (ch == '&' && !inQuotes) {
          boolean isCaretEscaped = (c > 0 && trimmed.charAt(c - 1) == '^');
          boolean isRedir = (c > 0 && trimmed.charAt(c - 1) == '>');
          assertTrue(
              isCaretEscaped || isRedir,
              "Ungrouped '&' on cmd.exe if line " + (i + 1) + ": " + trimmed);
        }
      }
    }
    int staleIdx = cmd.indexOf("\r\n:finalize_stale_attempt\r\n");
    assertTrue(staleIdx > 0, "check-laptop.cmd defines :finalize_stale_attempt label");
    int staleEnd = cmd.indexOf("\r\ngoto :eof", staleIdx + 2);
    String staleBody = cmd.substring(staleIdx, staleEnd > staleIdx ? staleEnd : cmd.length());
    assertTrue(!staleBody.contains("SUCCESS"), "Stale attempt finalizer never stamps SUCCESS");

    String ps1 = Files.readString(Path.of("scripts/setup-ct-laptop.ps1"), StandardCharsets.UTF_8);
    assertTrue(
        ps1.contains("$RobotHost = \"\"")
            && ps1.contains("[switch]$GetReady")
            && ps1.contains("[switch]$InitRepair")
            && ps1.contains("Test-InstalledManifest")
            && ps1.contains("Write-InstalledManifest")
            && ps1.contains("Install-GetReadyShortcuts")
            && ps1.contains("Invoke-NativeCaptureWithTimeout")
            && ps1.contains("Get Ready (FLUX 10413).lnk")
            && ps1.contains("-GetReady cannot be combined with -OnlyChecks")
            && ps1.contains("$isVerifyMode -or $isInitRepairMode")
            && ps1.contains("$laptopOnlyPass")
            && ps1.contains("$repairOverallPass")
            && ps1.contains("$isIsolatedLayout")
            && ps1.contains("[long]$LaunchEpochMs")
            && ps1.contains("[switch]$LaunchedDirectly")
            && ps1.contains("[string]$CmdStartTime")
            && ps1.contains("flux-paths.env")
            && ps1.contains("FLUX_INSTALL_DIR")
            && ps1.contains("FLUX_STATE_DIR")
            && ps1.contains("FLUX_HUB_DIR")
            && ps1.contains("--laptop-id")
            && ps1.contains("expectedClearanceStatus")
            && ps1.contains("hardwareClearanceMatches"),
        "setup-ct-laptop.ps1 contains required Get Ready / manifest / shortcut contracts");
    int mainStart = ps1.indexOf("$lastVerifiedFile =");
    int grBranch = ps1.indexOf("if ($isGetReadyMode) {", mainStart);
    int resolveCall = ps1.indexOf("Resolve-LatestBundle", mainStart);
    int syncCall = ps1.indexOf("Sync-PendingLaptopChecks", mainStart);
    int elseBranch = ps1.indexOf("  } else {", grBranch);
    assertTrue(
        mainStart > 0
            && grBranch > mainStart
            && elseBranch > grBranch
            && resolveCall > elseBranch
            && syncCall > elseBranch,
        "Get Ready branches before Drive discovery and sync");
  }
}
