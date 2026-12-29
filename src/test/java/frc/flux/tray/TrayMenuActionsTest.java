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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Headless verification for the FluxTray menu-wrap backend, rollback preservation, and console. */
final class TrayMenuActionsTest {

  private TrayMenuActionsTest() {}

  static void testRollbackSlotsAndActivePreservation() throws Exception {
    Path temp = createTempDir("fluxtray-menu-slots-");
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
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
    for (String name : List.of("TrayController.java", "TrayBootstrapConsole.java")) {
      Path file = Path.of("src/main/java/frc/flux/tray/" + name);
      String text = Files.readString(file, StandardCharsets.UTF_8);
      assertTrue(
          !text.contains("java.awt") && !text.contains("javax.swing"),
          name + " must remain strictly headless (no AWT/Swing imports)");
    }
  }
}
