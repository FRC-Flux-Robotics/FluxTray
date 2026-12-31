package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.RobotSetupStateStore.SessionStatus;
import frc.flux.tray.RobotSetupStateStore.SetupSession;
import frc.flux.tray.RobotSetupStateStore.SetupStep;
import frc.flux.tray.RobotSetupStateStore.TargetMatchVerdict;
import frc.flux.tray.RobotSetupStateStore.TargetProbeResult;
import frc.flux.tray.TrayController.LiveStatusSnapshot;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
            && cmd.contains("Drive report sync: !LAST_SYNC!")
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
            && ps1.contains("Laptop ready - Robot not connected."),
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
        ps1.contains("Start-Process -FilePath $launchExe -ArgumentList $trayLaunchArgs"),
        "Start-Process passes single pre-quoted string so spaces in My Drive survive PS 5.1");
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
    server.setHardwareSerial("030ABCDE");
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
                server.setRobotStateFile(false, false, "CHASSIS_3");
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
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", null).get(5, TimeUnit.SECONDS);
        assertEquals(
            TargetMatchVerdict.MISMATCH_CONFLICTING_IDENTITY,
            conflict.verdict(),
            "Conflicting identity blocked");

        // Driving controller (remote ENABLED/FMS with local lockout disabled) stops immediately.
        server.setRobotStateFile(true, false, "CHASSIS_3");
        int cmdIdxBeforeDriving = execCommands.size();
        int opIdxBeforeDriving = server.operationLog().size();
        TargetProbeResult driving =
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", null).get(5, TimeUnit.SECONDS);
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
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", null).get(5, TimeUnit.SECONDS);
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
            missingSnap.statusGuidance().contains("Initialize Robot"),
            "Missing-heartbeat guidance points to setup: " + missingSnap.statusGuidance());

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
                    progress::add,
                    null,
                    bootstrapper,
                    dummyKey)
                .get(5, TimeUnit.SECONDS);
        assertEquals(SessionStatus.COMPLETE, done.status(), "Setup completed: " + done);
        assertEquals(
            SetupStep.HEARTBEAT_VERIFIED, done.lastVerifiedStep(), "Heartbeat verified persisted");
        assertTrue(done.seededVersion().contains("STABLE_v1"), "Seeded version saved");
        assertEquals("030ABCDE", done.hardwareSerial(), "Hardware serial saved");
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
            ctrl.submitProbeSetupTarget("CHASSIS_3", "172.22.11.2", null).get(5, TimeUnit.SECONDS);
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
              ctrl.submitProbeSetupTarget("CHASSIS_3", "10.10.41.6", null).get(5, TimeUnit.SECONDS);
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
                "CHASSIS_3", "172.22.11.2", divergentRobot, null, lockout);
        assertEquals(
            TargetMatchVerdict.MISMATCH_PLATFORM,
            wrongPlat.verdict(),
            "Divergent platform blocked: " + wrongPlat);
        assertTrue(!wrongPlat.allowsProceed(), "Wrong platform cannot proceed");

        // CLI --bootstrap-roborio helper persists HEARTBEAT_VERIFIED to setup-session.json.
        writeHbOnRestart.set(true);
        Path cliState = temp.resolve("cli-state");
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
                robot,
                deployer,
                bootstrapper,
                cliState,
                cliAttempt,
                clock::get);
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
            l -> {},
            (s, m) -> emitted.add(s));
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
                server.setRobotStateFile(false, false, "FUEL");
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
                server.setRobotStateRaw(
                    "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
                        + clock.get()
                        + "\nROBOT_ID=FUEL\nPID=2105\n");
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
}
