package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.readJarMarker;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxSystemSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** Headless verification for the FluxTray menu-wrap backend, rollback preservation, and console. */
final class TrayMenuActionsTest {

  private TrayMenuActionsTest() {}

  static void testRollbackSlotsAndActivePreservation() throws Exception {
    Path temp = createTempDir("fluxtray-menu-slots-");
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("CHASSIS_3");
    AtomicLong clock = new AtomicLong(1_767_000_000_000L);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    PackageDeployer deployer = new PackageDeployer(lockout, "laptop-a", clock::get);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String sha = configShaOf(cfg);
    Path activeJar = server.rootDir().resolve("Flux-RoboRIO-2027.jar");

    // Deploy 6 distinct builds so active=V6 and prev_1..5 hold V5..V1.
    for (int i = 1; i <= 6; i++) {
      Path jar = writeMinimalJar(temp.resolve("v" + i + ".jar"), "JAR_V" + i);
      Path zip =
          PackageDeployer.createFluxPkgZip(
              temp.resolve("pkg_v" + i + "_fluxpkg.zip"),
              new PackageManifest(
                  "PKG_V" + i,
                  "roborio-2026",
                  i == 1 ? "STABLE" : "EXPERIMENTAL",
                  String.format("%08x", i),
                  i != 1,
                  sha,
                  "laptop-a"),
              jar,
              cfg);
      deployer.deployPackage(zip, robot, false);
    }
    assertEquals("JAR_V6", readJarMarker(activeJar), "Active starts at V6");

    List<PackageDeployer.RollbackSlotInfo> slots = PackageDeployer.listRollbackSlots(robot);
    assertEquals(5, slots.size(), "All 5 rollback slots populated");
    assertTrue(
        slots.get(0).label().contains("PKG_V5") && slots.get(0).label().contains("cfg=" + sha),
        "Slot 1 label includes package name and config SHA: " + slots.get(0).label());
    assertTrue(slots.get(4).label().contains("PKG_V1"), "Slot 5 label holds oldest V1");

    // Rolling back to slot 5 must preserve both V1 (staged) and V6 (rotated into prev_1).
    deployer.rollbackToSlot(5, robot);
    assertEquals("JAR_V1", readJarMarker(activeJar), "Active rolled back to slot 5 (V1)");
    assertEquals(
        "JAR_V6",
        readJarMarker(server.rootDir().resolve("jars/prev_1.jar")),
        "Previous active V6 preserved in prev_1");
    assertTrue(
        !Files.exists(server.rootDir().resolve("jars/rollback_stage.jar")),
        "Temporary rollback stage JAR cleaned up");

    // Rolling back to slot 1 undoes the rollback cleanly.
    deployer.rollbackToSlot(1, robot);
    assertEquals("JAR_V6", readJarMarker(activeJar), "Second rollback to slot 1 restores V6");
    assertEquals(
        "JAR_V1",
        readJarMarker(server.rootDir().resolve("jars/prev_1.jar")),
        "V1 saved into prev_1 after undoing rollback");

    // Unstamped slot formats clearly.
    Files.deleteIfExists(
        server.rootDir().resolve("jars/prev_2_deploy/" + FluxContracts.DEPLOY_STAMP_FILENAME));
    List<PackageDeployer.RollbackSlotInfo> afterDelete = PackageDeployer.listRollbackSlots(robot);
    assertEquals(
        "Slot 2: (unstamped)", afterDelete.get(1).label(), "Missing stamp labeled clearly");

    // Blocked while ENABLED.
    server.setRobotStateFile(true, false, "CHASSIS_3");
    int restarts = server.restartCount();
    boolean blocked = false;
    try {
      deployer.rollbackToSlot(1, robot);
    } catch (IllegalStateException expected) {
      blocked = expected.getMessage().contains("ENABLED");
    }
    assertTrue(blocked, "rollbackToSlot must block while robot is ENABLED");
    assertEquals(restarts, server.restartCount(), "No restart when rollback blocked");

    // Unreachable list throws IOException instead of claiming empty.
    server.setReachable(false);
    boolean unreachableThrew = false;
    try {
      PackageDeployer.listRollbackSlots(robot);
    } catch (IOException expected) {
      unreachableThrew = true;
    }
    assertTrue(unreachableThrew, "listRollbackSlots throws when robot unreachable");
  }

  static void testProfileOverlayDiscovery() throws Exception {
    String csv =
        "\uFEFFkey,DEFAULT,FUEL,\"FUEL:snappy\",fuel:slow,CHASSIS_3,CHASSIS_3:indoor,FUEL:,BAD:x\n"
            + "maxLinearSpeedMps,4.5,4.5,4.8,2.0,4.5,1.5,4.0,4.0\n";
    assertEquals(
        List.of("FUEL:slow", "FUEL:snappy"),
        ConfigSwitcher.discoverProfileOverlays(csv, "fuel"),
        "Overlays normalized, filtered to robot, and sorted");
    assertEquals(
        List.of("CHASSIS_3:indoor"),
        ConfigSwitcher.discoverProfileOverlays(csv, "CHASSIS_3"),
        "Only CHASSIS_3 overlays returned");

    Path temp = createTempDir("fluxtray-overlays-");
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setRobotIdentityFile("FUEL");
    Files.writeString(
        server.rootDir().resolve("deploy/configs/parameters.csv"), csv, StandardCharsets.UTF_8);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, System::currentTimeMillis);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    assertEquals(
        List.of("FUEL:slow", "FUEL:snappy"),
        switcher.listRemoteProfileOverlays(robot),
        "Remote overlay listing reads deploy/configs/parameters.csv");

    server.setReachable(false);
    boolean threw = false;
    try {
      switcher.listRemoteProfileOverlays(robot);
    } catch (IOException expected) {
      threw = true;
    }
    assertTrue(threw, "listRemoteProfileOverlays throws when unreachable");
  }

  static void testTrayControllerMenuActionsAndPause() throws Exception {
    Path temp = createTempDir("fluxtray-menu-ctrl-");
    Path hubDir = temp.resolve("hub");
    Path codeDir = hubDir.resolve("code");
    Path logsDir = hubDir.resolve("logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    AtomicLong clock = new AtomicLong(1_767_000_000_000L);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get);
    List<String> notifications = new CopyOnWriteArrayList<>();
    DriveWatcher.NotificationSink sink = (lvl, title, msg) -> notifications.add(lvl + "|" + title);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            hubDir, stateDir, lockout, audio, clock::get, ZoneId.systemDefault(), sink);
    PackageDeployer deployer = new PackageDeployer(lockout, "laptop-a", clock::get);
    List<TrayController.TrayStatus> statuses = new CopyOnWriteArrayList<>();

    Path cfgV1 = createSampleFluxFigConfigs(temp.resolve("cfg-v1"), "Drivetrain", 60.0);
    String paramsWithOverlay =
        Files.readString(cfgV1.resolve("parameters.csv"), StandardCharsets.UTF_8)
            .replace("Key,DEFAULT,FUEL", "Key,DEFAULT,FUEL,FUEL:snappy")
            .replace("4.5,4.5", "4.5,4.5,4.8")
            .replace(
                "ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026",
                "ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026,")
            .replace("Drivetrain,Drivetrain", "Drivetrain,Drivetrain,")
            .replace("Mech,Mech", "Mech,Mech,")
            .replace("20,20", "20,20,");
    Files.writeString(cfgV1.resolve("parameters.csv"), paramsWithOverlay, StandardCharsets.UTF_8);
    String shaV1 = configShaOf(cfgV1);

    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "11111111", false, shaV1, "laptop-a"),
            writeMinimalJar(temp.resolve("v1.jar"), "V1"),
            cfgV1);
    Path pkgOther =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXP_v2_fluxpkg.zip"),
            new PackageManifest(
                "EXP_v2", "roborio-2026", "EXPERIMENTAL", "22222222", true, shaV1, "laptop-b"),
            writeMinimalJar(temp.resolve("v2.jar"), "V2"),
            cfgV1);
    Path cfgV2 = createSampleFluxFigConfigs(temp.resolve("cfg-v2"), "Drivetrain", 50.0);

    try (TrayController ctrl =
        new TrayController(
            robot,
            deployer,
            pipeline,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            clock::get,
            sink,
            (st, host) -> statuses.add(st))) {
      DriveWatcher dw =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              robot,
              deployer,
              pipeline,
              lockout,
              sink,
              stateDir,
              25_000L,
              ctrl::setBusySyncing);
      ctrl.setDriveWatcher(dw);

      // Pause Auto-Deploy suppresses DriveWatcher polling even when code/ has a ZIP.
      Files.copy(pkgV1, codeDir.resolve("STABLE_v1_fluxpkg.zip"));
      ctrl.setAutoDeployPaused(true);
      assertTrue(ctrl.isAutoDeployPaused(), "Auto-deploy reports paused");
      assertEquals(
          null, ctrl.submitDrivePollIfIdle(clock.get()), "Drive poll skipped while paused");
      assertEquals(0, server.restartCount(), "No auto-deploy while paused");

      // Deploy Package via controller (and verify status check flips SYNCING + includes config
      // SHA).
      ctrl.submitDeployPackage(pkgV1, false, null).get(5, TimeUnit.SECONDS);
      assertEquals(
          "V1", readJarMarker(server.rootDir().resolve("Flux-RoboRIO-2027.jar")), "V1 deployed");
      assertTrue(notifications.contains("INFO|FluxTray Deploy Complete"), "Deploy success toast");

      statuses.clear();
      AtomicReference<PackageDeployer.RobotCodeStatus> statusRef = new AtomicReference<>();
      ctrl.submitRobotStatusCheck(statusRef::set).get(5, TimeUnit.SECONDS);
      assertTrue(statusRef.get() != null, "Status callback received status");
      assertTrue(
          statuses.contains(TrayController.TrayStatus.SYNCING), "Status check shows SYNCING");
      String formatted = FluxTrayMain.formatStatusRecord(statusRef.get());
      assertTrue(
          formatted.contains("config=" + shaV1) && formatted.contains("Internal Storage"),
          "Formatted status includes config SHA and storage: " + formatted);

      // Overwrite guard invokes callback without emitting ERROR toast when another laptop deployed.
      new PackageDeployer(lockout, "laptop-b", clock::get).deployPackage(pkgOther, robot, true);
      notifications.clear();
      AtomicReference<String> guardRef = new AtomicReference<>();
      ctrl.submitDeployPackage(pkgV1, false, guardRef::set).get(5, TimeUnit.SECONDS);
      assertTrue(
          guardRef.get() != null && guardRef.get().startsWith("OVERWRITE GUARD:"),
          "Overwrite guard routed to confirmation callback");
      assertTrue(
          notifications.stream().noneMatch(n -> n.startsWith("ERROR|")),
          "No ERROR toast when overwrite confirmation callback handles guard");
      ctrl.submitDeployPackage(pkgV1, true, null).get(5, TimeUnit.SECONDS);
      assertEquals(
          "V1",
          readJarMarker(server.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Forced deploy ok");

      // Refresh rollback slots + rollback restores V2 and preserves V1.
      AtomicReference<List<PackageDeployer.RollbackSlotInfo>> slotsRef = new AtomicReference<>();
      ctrl.submitRefreshRollbackSlots(
              slotsRef::set,
              err -> {
                throw new AssertionError(err);
              })
          .get(5, TimeUnit.SECONDS);
      assertTrue(slotsRef.get() != null && !slotsRef.get().isEmpty(), "Rollback slots refreshed");
      ctrl.submitRollbackToSlot(1).get(5, TimeUnit.SECONDS);
      assertEquals(
          "V2",
          readJarMarker(server.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Rolled back to V2");
      assertEquals(
          "V1",
          readJarMarker(server.rootDir().resolve("jars/prev_1.jar")),
          "Previous V1 preserved in slot 1");

      // Refresh overlays + switch overlay.
      AtomicReference<List<String>> overlaysRef = new AtomicReference<>();
      ctrl.submitRefreshProfileOverlays(
              overlaysRef::set,
              err -> {
                throw new AssertionError(err);
              })
          .get(5, TimeUnit.SECONDS);
      assertEquals(List.of("FUEL:snappy"), overlaysRef.get(), "Overlay refreshed from robot");
      ctrl.submitSwitchProfileOverlay("FUEL:snappy", FluxFig.Mode.PRODUCTION)
          .get(5, TimeUnit.SECONDS);
      String directive =
          Files.readString(
              server.rootDir().resolve("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE),
              StandardCharsets.UTF_8);
      assertTrue(directive.contains("FUEL:snappy"), "Overlay written to active-profile.txt");

      // Push config folder (valid) + bad folder rejected.
      ctrl.submitPushConfigs(cfgV2, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);
      assertTrue(notifications.contains("INFO|FluxTray Configs Pushed"), "Config push succeeded");
      Path emptyDir = Files.createDirectories(temp.resolve("empty-cfg"));
      notifications.clear();
      ctrl.submitPushConfigs(emptyDir, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);
      assertTrue(
          notifications.contains("ERROR|Push Configs Failed"), "Missing parameters.csv rejected");

      // Promote live tuning snapshot from /tmp/fluxfig-tuned-snapshot.txt.
      Path promoteDir = createSampleFluxFigConfigs(temp.resolve("promote-cfg"), "Drivetrain", 50.0);
      FluxFig liveFig = new FluxFig(promoteDir);
      liveFig.setActiveProfile("FUEL");
      liveFig.setOverride("maxLinearSpeedMps", "3.2");
      robot.writeRemoteText(
          FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, liveFig.getEffectiveSnapshot());
      notifications.clear();
      ctrl.submitPromoteTuning(promoteDir, "mentor", "Home test").get(5, TimeUnit.SECONDS);
      assertTrue(
          notifications.contains("INFO|FluxTray Tuning Promoted"), "Promote tuning succeeded");
      assertTrue(Files.isRegularFile(promoteDir.resolve("releases.csv")), "releases.csv updated");

      // Lockout blocks manual deploy, push, and rollback while ENABLED.
      server.setRobotStateFile(true, false, "FUEL");
      int restartsBefore = server.restartCount();
      notifications.clear();
      ctrl.submitDeployPackage(pkgV1, true, null).get(5, TimeUnit.SECONDS);
      ctrl.submitPushConfigs(cfgV2, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);
      ctrl.submitRollbackToSlot(1).get(5, TimeUnit.SECONDS);
      assertEquals(restartsBefore, server.restartCount(), "No restarts while ENABLED");
      assertEquals(
          3L, notifications.stream().filter(n -> n.startsWith("ERROR|")).count(), "All 3 blocked");

      // Error callbacks invoked when robot is unreachable.
      server.setReachable(false);
      AtomicBoolean slotErr = new AtomicBoolean(false);
      AtomicBoolean overlayErr = new AtomicBoolean(false);
      ctrl.submitRefreshRollbackSlots(s -> {}, e -> slotErr.set(true)).get(5, TimeUnit.SECONDS);
      ctrl.submitRefreshProfileOverlays(o -> {}, e -> overlayErr.set(true))
          .get(5, TimeUnit.SECONDS);
      assertTrue(slotErr.get() && overlayErr.get(), "Unreachable routed to error callbacks");
    }
  }

  static void testBootstrapConsoleScriptAndValidation() throws Exception {
    Path jar = Path.of("/tmp/Flux Bot/FluxTray.jar");
    Path pkg = Path.of("/tmp/Flux Bot/100%/STABLE_fluxpkg.zip");
    List<String> args =
        TrayBootstrapConsole.buildBootstrapArgs(
            jar, "chassis_3", "172.22.11.2", "roborio-2026", pkg);
    assertTrue(args.contains("CHASSIS_3") && args.contains("--roborio"), "Normalized roboRIO args");
    assertTrue(
        args.contains("--package") && args.contains("--host"), "Optional host and package kept");

    List<String> scArgs =
        TrayBootstrapConsole.buildBootstrapArgs(jar, "COMP_2027", "", "systemcore-2027", null);
    assertTrue(scArgs.contains("--systemcore") && !scArgs.contains("--host"), "SystemCore args");

    boolean badId = false;
    try {
      TrayBootstrapConsole.buildBootstrapArgs(jar, "BOGUS", "172.22.11.2", "roborio-2026", null);
    } catch (IllegalArgumentException expected) {
      badId = true;
    }
    assertTrue(badId, "Unknown robot ID rejected");

    boolean badHost = false;
    try {
      TrayBootstrapConsole.buildBootstrapArgs(
          jar, "CHASSIS_3", "172.22.11.2 & calc", "roborio-2026", null);
    } catch (IllegalArgumentException expected) {
      badHost = true;
    }
    assertTrue(badHost, "Shell metacharacters in host rejected");

    boolean dashHost = false;
    try {
      TrayBootstrapConsole.buildBootstrapArgs(
          jar, "CHASSIS_3", "-oProxyCommand=calc", "roborio-2026", null);
    } catch (IllegalArgumentException expected) {
      dashHost = true;
    }
    assertTrue(dashHost, "Leading-dash host rejected");

    String runScript =
        TrayBootstrapConsole.buildWindowsRunScript(Path.of("C:\\JDK 17\\java.exe"), args);
    assertTrue(runScript.contains("chcp 65001 >nul"), "UTF-8 codepage set for cmd.exe");
    assertTrue(runScript.contains("DisableDelayedExpansion"), "Delayed expansion disabled");
    assertTrue(runScript.contains("100%%"), "Percent signs escaped for cmd.exe");
    assertTrue(runScript.chars().allMatch(c -> c < 128), "Run script stays pure ASCII for cmd.exe");

    String launchScript = TrayBootstrapConsole.buildWindowsLauncherScript();
    assertTrue(
        launchScript.contains(
            "start \"FLUX 10413 Initialize Robot\" cmd.exe /d /k call \"run-bootstrap.cmd\""),
        "Launcher opens visible console using relative script name");

    String display =
        TrayBootstrapConsole.formatDisplayCommand(
            Path.of("java"), jar, "CHASSIS_3", "172.22.11.2", "roborio-2026", pkg);
    assertTrue(
        display.contains("\"/tmp/Flux Bot/FluxTray.jar\""), "Display quotes paths with spaces");

    if (!TrayBootstrapConsole.isWindows()) {
      boolean unsupported = false;
      try {
        TrayBootstrapConsole.launchInWindowsConsole(
            jar, "CHASSIS_3", "172.22.11.2", "roborio-2026", null);
      } catch (UnsupportedOperationException expected) {
        unsupported = true;
      }
      assertTrue(unsupported, "Windows console launcher refuses non-Windows hosts cleanly");
    }
  }

  static void testHeadlessFilesHaveNoGuiImports() throws Exception {
    for (String name :
        List.of(
            "TrayController.java",
            "TrayBootstrapConsole.java",
            "FmsPitSync.java",
            "RunPullPipeline.java",
            "LocalFileSupport.java",
            "AttemptJournal.java",
            "AlertGrouper.java",
            "RobotSetupStateStore.java",
            "LaptopUpdateStateStore.java",
            "TrayLabels.java",
            "GitHubReleaseUpdater.java",
            "ReleaseVersionHelper.java",
            "ProblemReportStore.java",
            "RunReceiptStore.java",
            "PostRestartVerifier.java",
            "DriveWatcher.java",
            "DriveWatcherApplyStep.java",
            "PhaseProgressTracker.java",
            "RemoteStatusProbe.java")) {
      Path file = Path.of("src/main/java/frc/flux/tray/" + name);
      String text = Files.readString(file, StandardCharsets.UTF_8);
      assertTrue(
          !text.contains("java.awt") && !text.contains("javax.swing"),
          name + " must remain strictly headless (no AWT/Swing imports)");
    }
  }

  static void testWindowsSshQuotingAndHeartbeatMarkerValidation() throws Exception {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotHeartbeatGuard normalGuard =
        new RobotHeartbeatGuard(
            lockout, System::currentTimeMillis, false, "/tmp/flux-robot-state", cmd -> "");
    RobotHeartbeatGuard recoveryGuard = normalGuard.withRecoveryRestore();
    RobotHeartbeatGuard allowMissingGuard =
        new RobotHeartbeatGuard(
            lockout, System::currentTimeMillis, true, "/tmp/flux-robot-state", cmd -> "");

    AtomicReference<String> capturedReadSampleCmd = new AtomicReference<>();
    RobotHeartbeatGuard probeGuard =
        new RobotHeartbeatGuard(
            lockout,
            System::currentTimeMillis,
            false,
            "/tmp/flux-robot-state",
            cmd -> {
              capturedReadSampleCmd.set(cmd);
              return "REMOTE_EPOCH_SEC=1767000000\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=0\n";
            });
    probeGuard.readStatus();
    String readSampleCmd = capturedReadSampleCmd.get();
    assertTrue(readSampleCmd != null && !readSampleCmd.isBlank(), "Captured readSample command");

    List<String> scripts =
        List.of(
            readSampleCmd,
            normalGuard.buildInlineShellGuard(),
            recoveryGuard.buildInlineShellGuard(),
            allowMissingGuard.buildInlineShellGuard(),
            RemoteDiagnosticsParser.buildLogProbeScript("/home/lvuser"),
            RemoteDiagnosticsParser.buildDiagnosticsScript("/home/lvuser"),
            FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND,
            "awk -F= '{gsub(/^[[:space:]]+|[[:space:]]+$/,\"\",$2); print $2}'"
                + " /etc/natinst/share/ni-rt.ini",
            "cat '/home/lvuser/Hub to Depot'\\''s/file.jar'",
            "echo \"a\\\\\"b\"");

    for (String raw : scripts) {
      assertEquals(
          raw,
          SshRobotTransport.formatRemoteCommandForOs(raw, false),
          "POSIX host keeps command unchanged");
      String escaped = SshRobotTransport.formatRemoteCommandForOs(raw, true);
      List<String> winArgv =
          parseWin32CommandLine(
              simulateJdk17Win32CommandLine(List.of("ssh", "lvuser@172.22.11.2", escaped)));
      assertEquals(3, winArgv.size(), "Windows ssh.exe receives exact 1 remote command arg");
      assertEquals(raw, winArgv.get(2), "Windows CreateProcess/CommandLineToArgvW round-trip");
    }

    // Prove unescaped Windows CreateProcess strips quotes from inlineGuard (JDK-8131908).
    String rawInline = normalGuard.buildInlineShellGuard();
    List<String> unescapedWinArgv =
        parseWin32CommandLine(
            simulateJdk17Win32CommandLine(List.of("ssh", "lvuser@172.22.11.2", rawInline)));
    assertTrue(
        !rawInline.equals(String.join(" ", unescapedWinArgv.subList(2, unescapedWinArgv.size()))),
        "Unescaped JDK 17 Windows command line corrupts double-quoted inline guard");

    // Trailing backslash edge case must not break closing quote.
    String trailingBs = "echo hello\\";
    List<String> bsArgv =
        parseWin32CommandLine(
            simulateJdk17Win32CommandLine(
                List.of(
                    "ssh",
                    "lvuser@172.22.11.2",
                    SshRobotTransport.formatRemoteCommandForOs(trailingBs, true))));
    assertEquals(3, bsArgv.size(), "Trailing backslash stays single argv element");
    assertEquals(trailingBs + " ", bsArgv.get(2), "Trailing backslash preserves literal slash");

    // Garbled SSH stdout missing HEARTBEAT_PRESENT marker must throw IOException, never ABSENT.
    RobotHeartbeatGuard garbledGuard =
        new RobotHeartbeatGuard(
            lockout,
            System::currentTimeMillis,
            false,
            "/tmp/flux-robot-state",
            cmd -> "REMOTE_EPOCH_SEC=1767000000\n");
    boolean threwOnMissingMarker = false;
    try {
      garbledGuard.readStatus();
    } catch (IOException expected) {
      threwOnMissingMarker = expected.getMessage().contains("HEARTBEAT_PRESENT");
    }
    assertTrue(
        threwOnMissingMarker,
        "readSample must fail loudly when HEARTBEAT_PRESENT marker is missing");
  }

  static void testAtomicDirectorySwapHandlesUnremovableBackupDir() throws Exception {
    Path temp = createTempDir("fluxtray-readonly-backup-");
    Path remoteHome = temp.resolve("lvuser");
    Path existingDeploy = remoteHome.resolve("deploy");
    Files.createDirectories(existingDeploy);
    Path existingStamp = existingDeploy.resolve("deploy-stamp.json");
    Files.writeString(existingStamp, "{\"gitSha\":\"old\"}", StandardCharsets.UTF_8);

    Path hbFile = temp.resolve("flux-robot-state");
    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=CHASSIS_3\nPID=1234\n",
        StandardCharsets.UTF_8);

    SshRobotTransport.ProcessRunner realShellRunner =
        (argv, stdin, timeout) -> {
          String remoteCmd = argv.get(argv.size() - 1);
          Process p = new ProcessBuilder("/bin/sh", "-c", remoteCmd).start();
          ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
          ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
          Thread outReader =
              new Thread(() -> {
                try {
                  p.getInputStream().transferTo(outBuf);
                } catch (IOException ignored) {
                }
              });
          Thread errReader =
              new Thread(() -> {
                try {
                  p.getErrorStream().transferTo(errBuf);
                } catch (IOException ignored) {
                }
              });
          outReader.start();
          errReader.start();
          try (OutputStream procIn = p.getOutputStream()) {
            if (stdin != null && stdin.length > 0) {
              procIn.write(stdin);
              procIn.flush();
            }
          }
          try {
            assertTrue(p.waitFor(10, TimeUnit.SECONDS), "Real /bin/sh command must complete");
            outReader.join(2_000L);
            errReader.join(2_000L);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for /bin/sh", ie);
          }
          byte[] rawOut = outBuf.toByteArray();
          return new SshRobotTransport.ProcessResult(
              p.exitValue(),
              new String(rawOut, StandardCharsets.UTF_8),
              errBuf.toString(StandardCharsets.UTF_8),
              rawOut);
        };

    // Simulate GradleRIO admin-owned deploy/ (0555 dir -> lvuser can mv it inside writable parent,
    // but cannot rm -rf deploy-stamp.json inside it).
    Set<PosixFilePermission> rx =
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_EXECUTE);
    Set<PosixFilePermission> rwx =
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE);
    Files.setPosixFilePermissions(existingDeploy, rx);
    try {
      SshRobotTransport transport =
          new SshRobotTransport(List.of("127.0.0.1"), false, realShellRunner);
      RobotFileOps ops =
          new RobotFileOps(
              transport,
              new RobotSafetyLockout(),
              System::currentTimeMillis,
              false,
              hbFile.toString());

      Path incoming1 = temp.resolve("incoming-1");
      Files.createDirectories(incoming1);
      Files.writeString(
          incoming1.resolve("deploy-stamp.json"), "{\"gitSha\":\"new1\"}", StandardCharsets.UTF_8);

      // First swap: moves unremovable existingDeploy -> deploy.fluxtray.old, commits new deploy/.
      ops.replaceRemoteDirectoryAtomic(incoming1, existingDeploy.toAbsolutePath().toString());
      assertEquals(
          "{\"gitSha\":\"new1\"}",
          Files.readString(existingDeploy.resolve("deploy-stamp.json"), StandardCharsets.UTF_8),
          "First swap replaces deploy/ even when old deploy/ cannot be unlinked");
      Path backupOld = remoteHome.resolve("deploy.fluxtray.old");
      assertTrue(Files.isDirectory(backupOld), "Unremovable backup remains at deploy.fluxtray.old");

      // Second swap: must sideline stuck deploy.fluxtray.old to .stale.<pid> and succeed cleanly.
      Path incoming2 = temp.resolve("incoming-2");
      Files.createDirectories(incoming2);
      Files.writeString(
          incoming2.resolve("deploy-stamp.json"), "{\"gitSha\":\"new2\"}", StandardCharsets.UTF_8);
      Files.writeString(
          hbFile,
          "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
              + System.currentTimeMillis()
              + "\nROBOT_ID=CHASSIS_3\nPID=1234\n",
          StandardCharsets.UTF_8);
      ops.replaceRemoteDirectoryAtomic(incoming2, existingDeploy.toAbsolutePath().toString());
      assertEquals(
          "{\"gitSha\":\"new2\"}",
          Files.readString(existingDeploy.resolve("deploy-stamp.json"), StandardCharsets.UTF_8),
          "Second swap sidelines stuck unremovable backup and commits new deploy/");

      boolean hasStale = false;
      try (Stream<Path> listing = Files.list(remoteHome)) {
        hasStale =
            listing.anyMatch(
                p -> p.getFileName().toString().startsWith("deploy.fluxtray.old.stale."));
      }
      assertTrue(hasStale, "Stuck unremovable backup was sidelined to deploy.fluxtray.old.stale.*");
    } finally {
      try (Stream<Path> listing = Files.list(remoteHome)) {
        for (Path p : listing.toList()) {
          if (Files.isDirectory(p)) {
            try {
              Files.setPosixFilePermissions(p, rwx);
            } catch (IOException ignored) {
            }
          }
        }
      } catch (IOException ignored) {
      }
    }
  }

  static void testBootstrapEmitsOrderedProgressSteps() throws Exception {
    Path temp = createTempDir("fluxtray-boot-progress-");
    MockRobotServer rio = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rio.setSimulateRebootOnRestart(true);
    rio.setReachable(true);
    rio.setRobotStateFile(false, false, "CHASSIS_3");
    rio.setHardwareSerial("025CDDCC");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps ops = rio.fileOps(lockout, System::currentTimeMillis);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", System::currentTimeMillis);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2027.1.0",
                "roborio-2026",
                "STABLE",
                "abc12345",
                false,
                configShaOf(cfg),
                "boris"),
            writeMinimalJar(temp.resolve("stable.jar"), "BOOT_PROGRESS"),
            cfg);

    RobotBootstrapper.LocalKeyInstaller stubKeys =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path privateKeyPath) {
            return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestProgressKey ct-laptop";
          }

          @Override
          public void installKeyInteractively(
              String host, String user, String remoteHomeDir, String publicKeyLine) {}
        };
    RobotSetupStateStore bootStore =
        new RobotSetupStateStore(temp.resolve("state"), System::currentTimeMillis);
    bootStore.recordMentorHardwareClearance(
        "CHASSIS_3", "025CDDCC", true, "Test clearance", "mentor");
    RobotSetupStateStore.SetupGuardPolicy approvedPolicy =
        RobotSetupStateStore.SetupGuardPolicy.strict(bootStore, true, false, false);
    RobotBootstrapper bootstrapper = new RobotBootstrapper(stubKeys, 500L, 50L);
    List<String> lines = new ArrayList<>();
    RobotBootstrapper.BootstrapResult res =
        bootstrapper.bootstrap(
            "CHASSIS_3",
            ops,
            deployer,
            temp.resolve("id_ed25519"),
            false,
            stableZip,
            false,
            RobotSetupStateStore.SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            lines::add,
            null,
            approvedPolicy);
    assertEquals("025CDDCC", res.hardwareSerial(), "Hardware serial captured");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[1/6]")), "Step 1/6 emitted");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[2/6]")), "Step 2/6 emitted");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[3/6]")), "Step 3/6 emitted");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[4/6]")), "Step 4/6 emitted");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[5/6]")), "Step 5/6 emitted");
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("[6/6]")), "Step 6/6 emitted");

    List<String> noPkgLines = new ArrayList<>();
    bootstrapper.bootstrap(
        "CHASSIS_3",
        ops,
        deployer,
        temp.resolve("id_ed25519"),
        true,
        null,
        false,
        RobotSetupStateStore.SetupMode.IDENTITY_ONLY,
        false,
        "025CDDCC",
        null,
        noPkgLines::add,
        null,
        approvedPolicy);
    assertTrue(noPkgLines.stream().anyMatch(l -> l.startsWith("[1/5]")), "Step 1/5 emitted");
    assertTrue(noPkgLines.stream().anyMatch(l -> l.startsWith("[5/5]")), "Step 5/5 emitted");
  }

  static void testSetupScriptBroadensPhoenixTunerXDetection() throws Exception {
    String ps1 = Files.readString(Path.of("scripts/setup-ct-laptop.ps1"), StandardCharsets.UTF_8);
    assertTrue(ps1.contains("*Phoenix*Tuner*"), "Checks Appx Phoenix Tuner wildcard");
    assertTrue(ps1.contains("*TunerX*"), "Checks Appx TunerX wildcard");
    assertTrue(ps1.contains("CTR Electronics"), "Checks Program Files CTR Electronics path");
    assertTrue(ps1.contains("Uninstall\\*"), "Checks Windows Uninstall registry");
    assertTrue(ps1.contains("Start Menu\\Programs"), "Checks Start Menu shortcuts");
  }

  /** Simulates OpenJDK 17 Windows ProcessImpl.createCommandLine(VERIFICATION_WIN32, ...). */
  private static String simulateJdk17Win32CommandLine(List<String> argv) {
    StringBuilder sb = new StringBuilder();
    sb.append(argv.get(0));
    for (int i = 1; i < argv.size(); i++) {
      sb.append(' ');
      String s = argv.get(i);
      boolean isQuoted = s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"';
      boolean needs =
          !isQuoted
              && (s.indexOf(' ') >= 0
                  || s.indexOf('\t') >= 0
                  || s.indexOf('<') >= 0
                  || s.indexOf('>') >= 0);
      if (needs) {
        sb.append('"').append(s);
        if (s.endsWith("\\")) {
          sb.append('\\');
        }
        sb.append('"');
      } else {
        sb.append(s);
      }
    }
    return sb.toString();
  }

  /** Simulates Microsoft Win32 CommandLineToArgvW argument parsing used by ssh.exe. */
  private static List<String> parseWin32CommandLine(String cmdline) {
    List<String> argv = new ArrayList<>();
    int i = 0;
    int n = cmdline.length();
    while (i < n) {
      while (i < n && (cmdline.charAt(i) == ' ' || cmdline.charAt(i) == '\t')) {
        i++;
      }
      if (i >= n) {
        break;
      }
      StringBuilder arg = new StringBuilder();
      boolean inQuotes = false;
      while (i < n) {
        int bs = 0;
        while (i < n && cmdline.charAt(i) == '\\') {
          bs++;
          i++;
        }
        if (i < n && cmdline.charAt(i) == '"') {
          for (int k = 0; k < bs / 2; k++) {
            arg.append('\\');
          }
          if ((bs & 1) == 0) {
            if (inQuotes && i + 1 < n && cmdline.charAt(i + 1) == '"') {
              arg.append('"');
              i++;
            } else {
              inQuotes = !inQuotes;
            }
          } else {
            arg.append('"');
          }
          i++;
        } else {
          for (int k = 0; k < bs; k++) {
            arg.append('\\');
          }
          if (i >= n || (!inQuotes && (cmdline.charAt(i) == ' ' || cmdline.charAt(i) == '\t'))) {
            break;
          }
          arg.append(cmdline.charAt(i));
          i++;
        }
      }
      argv.add(arg.toString());
    }
    return argv;
  }
}
