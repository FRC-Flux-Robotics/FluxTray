package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.AttemptJournal.AttemptKind;
import frc.flux.tray.AttemptJournal.AttemptResult;
import frc.flux.tray.MultiMicAudioRecorder.PcmCapturePort;
import frc.flux.tray.ProblemReportStore.DeliveryState;
import frc.flux.tray.ProblemReportStore.ProblemReport;
import frc.flux.tray.ProblemReportStore.ReportContext;
import frc.flux.tray.RobotSetupStateStore.SetupGuardPolicy;
import frc.flux.tray.RobotSetupStateStore.SetupMode;
import frc.flux.tray.RobotSetupStateStore.VerifiedBaseline;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.OutboxFlushResult;
import frc.flux.tray.RunPullPipeline.PreMutationBackupResult;
import frc.flux.tray.RunPullPipeline.PreMutationBackupStatus;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.flux.tray.RunPullPipeline.RetryMissingResult;
import frc.flux.tray.RunReceiptStore.ArtifactState;
import frc.flux.tray.RunReceiptStore.RunReceipt;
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
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Headless simulated-controller tests covering the student practice plan: read-only Get Ready
 * visibility and fail-closed checks, plus the offline practice, audio, retry, report, and baseline
 * restore workflow.
 */
final class TrayStudentPracticeTest {

  private static final String CHASSIS3_SWERVE_CSV =
      "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
          + "CHASSIS_3,FL,5,4,3,0.199,false,false\n"
          + "CHASSIS_3,FR,2,1,0,-0.369,true,false\n"
          + "CHASSIS_3,BL,11,10,9,0.364,false,true\n"
          + "CHASSIS_3,BR,8,7,6,-0.204,true,true\n";

  private static final String MUTATED_SWERVE_CSV =
      "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
          + "CHASSIS_3,FL,5,4,3,0.999,false,false\n"
          + "CHASSIS_3,FR,2,1,0,-0.999,true,false\n"
          + "CHASSIS_3,BL,11,10,9,0.000,false,false\n"
          + "CHASSIS_3,BR,8,7,6,0.000,true,false\n";

  private TrayStudentPracticeTest() {}

  static void testStudentGetReadySimulatedControllerGapsAndReadOnly() throws Exception {
    Path temp = createTempDir("fluxtray-student-gr-");

    // Verify real /bin/sh batched probe detects unreadable files, empty backup JAR, and locked dir.
    Path shHome = temp.resolve("sh-home");
    Files.createDirectories(shHome.resolve("deploy/configs"));
    Files.createDirectories(shHome.resolve("jars/prev_stable_deploy/configs"));
    Files.createDirectories(shHome.resolve("logs"));
    Path shId = Files.writeString(shHome.resolve("robot-identity.txt"), "CHASSIS_3\n");
    Path shStamp = Files.writeString(shHome.resolve("deploy/deploy-stamp.json"), "{}");
    Path shProfile =
        Files.writeString(shHome.resolve("deploy/configs/active-profile.txt"), "CHASSIS_3\n");
    Path shPrevJar = Files.write(shHome.resolve("jars/prev_stable.jar"), new byte[0]);
    Path shPrevDir = shHome.resolve("jars/prev_stable_deploy");
    Files.writeString(shPrevDir.resolve("configs/parameters.csv"), "key,DEFAULT\n");
    Files.writeString(shHome.resolve("FRC_UserProgram.log"), "boot ok\n");
    Path hbFile =
        Files.writeString(
            temp.resolve("hb-state"),
            "STATE=DISABLED\n"
                + "ENABLED=false\n"
                + "FMS=false\n"
                + "ROBOT_ID=CHASSIS_3\n"
                + "EPOCH_MS=1798850000000\n");
    try {
      setReadable(shId, false);
      setReadable(shStamp, false);
      setReadable(shProfile, false);
      setDirAccessible(shPrevDir, false);
      String nonce = "0123456789abcdef";
      String script =
          RemoteStatusProbe.buildMetadataScript(shHome.toString(), hbFile.toString(), nonce);
      assertTrue(
          script.length() < 8_192,
          "Batched probe must stay under 8192 chars (got " + script.length() + ")");
      SshRobotTransport ssh = new SshRobotTransport(List.of("127.0.0.1"), false);
      SshRobotTransport.ProcessResult pr =
          ssh.runLocalProcess(List.of("/bin/sh", "-c", script), null, Duration.ofSeconds(10));
      assertEquals(0, pr.exitCode(), "Probe exits 0 under /bin/sh: " + pr.stderr());
      Map<String, String> secs =
          RemoteStatusProbe.parseSections(pr.stdout(), RemoteStatusProbe.META_HEADER_PREFIX, nonce)
              .orElseThrow();
      RemoteStatusProbe.MetadataSnapshot snap = RemoteStatusProbe.decodeMetadata(secs, nonce);
      assertTrue(snap.identityUnreadable(), "Unreadable robot-identity.txt flagged");
      assertEquals(
          RobotFileOps.UNKNOWN_ROBOT_IDENTITY,
          snap.toIdentityResolution().robotId(),
          "Unreadable ID -> unknown");
      assertTrue(
          snap.toIdentityResolution().error() != null
              && snap.toIdentityResolution().error().contains("unreadable"),
          "Unreadable ID error explains unreadable");
      assertTrue(snap.deployStampUnreadable(), "Unreadable deploy-stamp.json flagged");
      assertTrue(snap.deployStamp() == null, "Unreadable deploy-stamp.json -> null stamp");
      assertTrue(snap.activeProfileUnreadable(), "Unreadable active-profile.txt flagged");
      assertTrue(snap.activeProfileRaw() == null, "Unreadable active-profile.txt -> null raw");
      assertTrue(!snap.prevStableJarExists(), "0-byte prev_stable.jar rejected");
      assertTrue(!snap.prevStableDirExists(), "Unreadable prev_stable_deploy rejected");
      assertTrue(Files.size(shPrevJar) == 0L, "Probe left 0-byte prev_stable.jar untouched");
    } finally {
      setDirAccessible(shPrevDir, true);
      setReadable(shId, true);
      setReadable(shStamp, true);
      setReadable(shProfile, true);
    }

    // Seed a simulated CHASSIS_3 controller with the approved baseline and verified local baseline.
    AtomicLong clk = new AtomicLong(1_798_850_000_000L);
    LongSupplier clock = clk::get;
    Path cfg = createChassis3SampleConfigs(temp.resolve("cfg"), CHASSIS3_SWERVE_CSV, 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2027.1.0", "roborio-2026", "STABLE", "d048e878", false, cfgSha, "ct"),
            writeMinimalJar(temp.resolve("stable.jar"), "CHASSIS3_STABLE_D048E878"),
            cfg);

    Path state = Files.createDirectories(temp.resolve("state"));
    RobotSetupStateStore store = new RobotSetupStateStore(state, clock);
    store.recordMentorHardwareClearance("CHASSIS_3", "025CDDCC", true, "seed", "mentor");
    SetupGuardPolicy policy = SetupGuardPolicy.strict(store, true, false, false);
    MockRobotServer srv = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    srv.setClock(clock);
    srv.setSimulateRebootOnRestart(true);
    srv.setHardwareSerial("025CDDCC");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    RobotSafetyLockout lo = new RobotSafetyLockout();
    RobotFileOps ops = srv.fileOps(lo, clock, false);
    PackageDeployer dep = new PackageDeployer(lo, "ct", clock);
    dep.setStablePromoteVerifyTiming(400L, 15L);
    RobotBootstrapper boot =
        new RobotBootstrapper(
            new RobotBootstrapper.LocalKeyInstaller() {
              @Override
              public String ensureLocalEd25519PublicKey(Path p) {
                return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIStudentTest ct";
              }

              @Override
              public void installKeyInteractively(String h, String u, String d, String k) {
                throw new AssertionError("No interactive SSH");
              }
            },
            400L,
            15L);
    int bootRc =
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
            policy);
    assertEquals(0, bootRc, "Initial simulated baseline setup succeeded");
    Files.writeString(srv.rootDir().resolve("FRC_UserProgram.log"), "boot ok\n");
    VerifiedBaseline baseline = store.loadVerifiedBaseline("ct", "CHASSIS_3").orElseThrow();
    assertTrue(baseline.isComplete(), "Baseline recorded");

    Path jsonFile = temp.resolve("readiness.json");
    StringBuilder out = new StringBuilder();
    int opsBefore = srv.operationLog().size();
    int restartsBefore = srv.restartCount();

    // Open hardware hold must never look like a pass, yet still reports active settings & recovery.
    store.recordMentorHardwareClearance(
        "CHASSIS_3", "025CDDCC", false, "blocks-only hold after rear steering incident", "mentor");
    int holdRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3",
                stableZip,
                true,
                state,
                "ct",
                "gr-hold",
                5_000L,
                jsonFile,
                false,
                false),
            out);
    assertEquals(1, holdRc, "Open hold exits 1");
    Map<String, String> holdMap = FluxJson.parseFlatObject(Files.readString(jsonFile));
    assertEquals("HARDWARE_HOLD", holdMap.get("robotStatus"), "Status HARDWARE_HOLD");
    assertEquals("false", holdMap.get("overallPass"), "overallPass false on hold");
    assertEquals("true", holdMap.get("hardwareHold"), "hardwareHold true");
    assertEquals("HOLD", holdMap.get("hardwareClearanceStatus"), "clearance HOLD");
    assertEquals("CHASSIS_3", holdMap.get("expectedRobotId"), "expectedRobotId");
    assertEquals("CHASSIS_3", holdMap.get("observedRobotId"), "observedRobotId");
    assertTrue(holdMap.get("activeSettings").contains("STABLE"), "activeSettings populated");
    assertEquals("READABLE", holdMap.get("recoveryStatus"), "recoveryStatus READABLE");
    assertTrue(!holdMap.get("recoverySummary").isBlank(), "recoverySummary populated");
    String holdStdout = out.toString();
    assertTrue(
        holdStdout.contains("Setup Verdict     : Hardware hold"),
        "Hold verdict leads with Hardware hold: " + holdStdout);
    assertTrue(
        !holdStdout.contains("Setup Verdict     : Robot setup verified"),
        "Hold verdict must not start with Robot setup verified");
    assertTrue(
        holdStdout.contains("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE),
        "Hold stdout includes Enable Notice");
    assertNoWritesOrRestarts(srv, opsBefore, restartsBefore, "hold Get Ready");

    // Cleared simulated control reports distinct fields, one next action, and enable notice.
    store.recordMentorHardwareClearance("CHASSIS_3", "025CDDCC", true, "sim-only", "mentor");
    int okRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3", stableZip, true, state, "ct", "gr-ok", 5_000L, jsonFile, false, false),
            out);
    assertEquals(0, okRc, "Cleared quick Get Ready exits 0");
    Map<String, String> okMap = FluxJson.parseFlatObject(Files.readString(jsonFile));
    assertEquals("PASS", okMap.get("robotStatus"), "PASS");
    assertEquals("true", okMap.get("overallPass"), "overallPass true");
    assertTrue(okMap.get("activeSettings").contains("STABLE"), "activeSettings STABLE");
    assertEquals("READABLE", okMap.get("recoveryStatus"), "recoveryStatus READABLE");
    assertTrue(
        okMap.get("nextAction").contains("never permission to enable"),
        "Pass nextAction clarifies never permission to enable");
    assertTrue(
        out.toString().contains("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE),
        "Pass stdout includes Enable Notice");

    // Unreadable active-profile.txt fails closed instead of silently looking absent.
    Path liveProfile = srv.rootDir().resolve("deploy/configs/active-profile.txt");
    Files.writeString(
        liveProfile,
        FluxFig.formatActiveProfileDirective(
            "CHASSIS_3", FluxFig.Mode.PRODUCTION, cfgSha, "STABLE", "STABLE"));
    try {
      setReadable(liveProfile, false);
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-ap",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "Unreadable active-profile.txt exits 1");
      Map<String, String> m = FluxJson.parseFlatObject(Files.readString(jsonFile));
      assertEquals("false", m.get("overallPass"), "Unreadable active-profile.txt blocks pass");
      assertTrue(
          m.get("activeSettings").contains("UNKNOWN")
              && m.get("activeSettings").contains("unreadable"),
          "activeSettings reports unreadable: " + m.get("activeSettings"));
    } finally {
      setReadable(liveProfile, true);
      Files.deleteIfExists(liveProfile);
    }

    // Unreadable robot-identity.txt fails closed instead of silently falling back to heartbeat.
    Path liveId = srv.rootDir().resolve("robot-identity.txt");
    try {
      setReadable(liveId, false);
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-id",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "Unreadable robot-identity.txt exits 1");
      Map<String, String> m = FluxJson.parseFlatObject(Files.readString(jsonFile));
      assertEquals("BLOCKED", m.get("robotStatus"), "Unreadable identity -> BLOCKED");
      assertTrue(
          m.get("reason").contains("robot-identity.txt"),
          "Reason names robot-identity.txt: " + m.get("reason"));
    } finally {
      setReadable(liveId, true);
    }

    // Unreadable deploy-stamp.json fails closed without presenting "Identity only".
    Path liveStamp = srv.rootDir().resolve("deploy/deploy-stamp.json");
    try {
      setReadable(liveStamp, false);
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-ds",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "Unreadable deploy-stamp.json exits 1");
      assertTrue(
          !out.toString().contains("Identity only"),
          "Unreadable deploy-stamp.json must not say Identity only");
      assertTrue(
          out.toString().contains("deploy-stamp.json"), "Output names deploy-stamp.json: " + out);
    } finally {
      setReadable(liveStamp, true);
    }

    // 0-byte prev_stable.jar blocks both quick Get Ready and inspectRecoveryCopy.
    Path prevJar = srv.rootDir().resolve("jars/prev_stable.jar");
    byte[] savedPrevJar = Files.readAllBytes(prevJar);
    try {
      Files.write(prevJar, new byte[0]);
      assertTrue(
          !PackageDeployer.inspectRecoveryCopy(ops).isReadable(),
          "0-byte prev_stable.jar must not pass inspectRecoveryCopy");
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-pj",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "0-byte prev_stable.jar exits 1");
      Map<String, String> m = FluxJson.parseFlatObject(Files.readString(jsonFile));
      assertEquals("INCOMPLETE", m.get("recoveryStatus"), "0-byte backup -> INCOMPLETE");
    } finally {
      Files.write(prevJar, savedPrevJar);
    }

    // Unreadable prev_stable_deploy directory blocks quick Get Ready.
    Path prevDir = srv.rootDir().resolve("jars/prev_stable_deploy");
    try {
      setDirAccessible(prevDir, false);
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-pd",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "Unreadable prev_stable_deploy exits 1");
      Map<String, String> m = FluxJson.parseFlatObject(Files.readString(jsonFile));
      assertEquals("INCOMPLETE", m.get("recoveryStatus"), "Unreadable backup dir -> INCOMPLETE");
    } finally {
      setDirAccessible(prevDir, true);
    }

    // Non-STABLE run-meta.json configChannel fails closed even without active-profile.txt.
    Path runMeta = srv.rootDir().resolve("logs/run-meta.json");
    String savedRunMeta = Files.readString(runMeta);
    try {
      String mutatedRunMeta =
          savedRunMeta.replaceAll(
              "\"configChannel\"\\s*:\\s*\"[^\"]*\"", "\"configChannel\": \"TUNING\"");
      assertTrue(!mutatedRunMeta.equals(savedRunMeta), "run-meta.json had configChannel to mutate");
      Files.writeString(runMeta, mutatedRunMeta);
      int rc =
          runStatusQuiet(
              ops,
              new FluxTrayMain.StatusCheckOptions(
                  "CHASSIS_3",
                  stableZip,
                  true,
                  state,
                  "ct",
                  "gr-ch",
                  5_000L,
                  jsonFile,
                  false,
                  false),
              out);
      assertEquals(1, rc, "TUNING run-meta.json exits 1");
      assertTrue(out.toString().contains("TUNING"), "Output names TUNING channel: " + out);
    } finally {
      Files.writeString(runMeta, savedRunMeta);
    }

    // Wrong target, stale state, and unreachable all fail closed with 0 writes/restarts.
    srv.setRobotIdentityFile("FUEL");
    srv.setRobotStateFile(false, false, "FUEL", clock.getAsLong());
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3", stableZip, true, state, "ct", "gr-wt", 5_000L, jsonFile, false, false),
            out),
        "Wrong target exits 1");
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong() - 120_000L);
    assertEquals(
        1,
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3", stableZip, true, state, "ct", "gr-st", 5_000L, jsonFile, false, false),
            out),
        "Stale heartbeat exits 1");
    srv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    srv.setReachable(false);
    int discRc =
        runStatusQuiet(
            ops,
            new FluxTrayMain.StatusCheckOptions(
                "CHASSIS_3", stableZip, true, state, "ct", "gr-dc", 5_000L, jsonFile, false, false),
            out);
    assertEquals(2, discRc, "Unreachable exits 2");
    Map<String, String> dcMap = FluxJson.parseFlatObject(Files.readString(jsonFile));
    assertEquals("UNREACHABLE", dcMap.get("robotStatus"), "Unreachable robotStatus");
    assertTrue(dcMap.get("activeSettings").startsWith("UNKNOWN"), "Unreachable activeSettings");
    assertEquals("UNKNOWN", dcMap.get("recoveryStatus"), "Unreachable recoveryStatus");
    assertTrue(
        out.toString().contains("Enable Notice     : " + RobotSetupStateStore.ENABLE_NOTICE),
        "Unreachable stdout includes Enable Notice");
    assertNoWritesOrRestarts(srv, opsBefore, restartsBefore, "all Get Ready checks");

    // Static contract check on setup-ct-laptop.ps1 Get Ready additions and UTF-8 BOM preservation.
    Path ps1Path = Path.of("scripts/setup-ct-laptop.ps1");
    byte[] ps1Bytes = Files.readAllBytes(ps1Path);
    assertTrue(
        ps1Bytes.length >= 3
            && (ps1Bytes[0] & 0xFF) == 0xEF
            && (ps1Bytes[1] & 0xFF) == 0xBB
            && (ps1Bytes[2] & 0xFF) == 0xBF,
        "setup-ct-laptop.ps1 keeps UTF-8 BOM");
    String ps1 = new String(ps1Bytes, 3, ps1Bytes.length - 3, StandardCharsets.UTF_8);
    assertTrue(ps1.contains("Active settings     :"), "ps1 prints Active settings");
    assertTrue(ps1.contains("Recovery backup     :"), "ps1 prints Recovery backup");
    assertTrue(ps1.contains("Enable notice       :"), "ps1 prints Enable notice");
    assertTrue(ps1.contains("Active settings    :"), "ps1 summary includes Active settings");
    assertTrue(ps1.contains("Recovery backup    :"), "ps1 summary includes Recovery backup");
    assertTrue(ps1.contains("Enable notice      :"), "ps1 summary includes Enable notice");
    assertTrue(ps1.contains("$laptopFailedIds"), "ps1 separates $laptopFailedIds");
    assertTrue(
        ps1.contains("rj2.robotStatus -eq \"UNREACHABLE\""), "ps1 verifies UNREACHABLE on exit 2");
    assertTrue(ps1.contains("`\"activeSettings`\":"), "ps1 JSON includes activeSettings");
    assertTrue(ps1.contains("`\"recoveryStatus`\":"), "ps1 JSON includes recoveryStatus");
    assertTrue(ps1.contains("`\"recoverySummary`\":"), "ps1 JSON includes recoverySummary");
    assertTrue(ps1.contains("`\"enableNotice`\":"), "ps1 JSON includes enableNotice");
    assertTrue(
        ps1.contains("Empty robot readiness JSON")
            && ps1.contains("IsNullOrWhiteSpace([string]$rj.recoveryStatus)")
            && ps1.contains("IsNullOrWhiteSpace([string]$rj2.recoveryStatus)"),
        "ps1 guards null/empty readiness JSON fields against overwriting defaults");
  }

  static void testOfflineStudentWorkflowAndBaselineRestore() throws Exception {
    Path temp = createTempDir("fluxtray-student-wf-");
    Path hub = Files.createDirectories(temp.resolve("hub"));
    Path codeDir = Files.createDirectories(hub.resolve("code"));
    Path logsDir = Files.createDirectories(hub.resolve("logs"));
    Path stateDir = Files.createDirectories(temp.resolve("state"));
    Path dsDir = Files.createDirectories(temp.resolve("ds"));
    long runMs = Instant.parse("2027-01-02T14:10:00Z").toEpochMilli();
    AtomicLong clk = new AtomicLong(runMs);
    LongSupplier clock = clk::get;

    // 1) Stop/lockout: Enabled and FMS block transfers, and Enable aborts active transfer.
    RobotSafetyLockout lo = new RobotSafetyLockout();
    lo.updateState(false, false, runMs);
    try (RobotSafetyLockout.TransferLease lease = lo.beginTransferLeaseOrThrow("pull")) {
      assertTrue(lease != null, "Disabled allows transfer");
      lo.updateState(true, false, runMs + 100L);
      assertEquals(1, lo.abortedTransferCount(), "Enable aborts active transfer");
    }
    lo.updateState(false, true, runMs + 200L);
    boolean fmsBlocked = false;
    try {
      lo.beginTransferLeaseOrThrow("pull-fms");
    } catch (IllegalStateException expected) {
      fmsBlocked = true;
    }
    assertTrue(fmsBlocked, "FMS blocks transfer");
    lo.updateState(false, false, runMs + 300L);

    MockRobotServer srv = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    srv.setClock(clock);
    srv.setSimulateRebootOnRestart(true);
    srv.setRobotIdentityFile("CHASSIS_3");
    srv.setRobotStateFile(false, false, "CHASSIS_3", runMs);
    AtomicBoolean failFirstGet = new AtomicBoolean(false);
    RobotTransport flaky =
        new DelegatingRobotTransport(srv) {
          @Override
          public ExecResult get(String remotePath, Path localTarget, String pre, Duration to)
              throws IOException {
            if (failFirstGet.getAndSet(false)) {
              throw new IOException("simulated cable pull");
            }
            return super.get(remotePath, localTarget, pre, to);
          }
        };
    RobotFileOps ops = new RobotFileOps(flaky, lo, clock, false);

    // 2) Match robot .wpilog with NI 2026 space+weekday .dslog/.dsevents; skip out-of-window DS
    // log.
    srv.seedSimulatedMatchLogs("2027-01-02_14-10-00", "CHASSIS_3", "11dcde33");
    Path inWinDs = Files.writeString(dsDir.resolve("2027_01_02 14_10_00 Sat.dslog"), "DS_IN");
    Path inWinEv = Files.writeString(dsDir.resolve("2027_01_02 14_10_00 Sat.dsevents"), "EV_IN");
    Path oldDs = Files.writeString(dsDir.resolve("2027_01_01 10_00_00 Fri.dslog"), "DS_OLD");
    Files.setLastModifiedTime(inWinDs, FileTime.fromMillis(runMs + 10_000L));
    Files.setLastModifiedTime(inWinEv, FileTime.fromMillis(runMs + 10_000L));
    Files.setLastModifiedTime(oldDs, FileTime.fromMillis(runMs - 86_400_000L));

    // Interrupted download leaves incomplete receipt and no partial duplicate ZIP; retry succeeds.
    RunReceiptStore receipts = new RunReceiptStore(stateDir, clock);
    try (MultiMicAudioRecorder noMic = new MultiMicAudioRecorder(fmt -> null, clock)) {
      RunPullPipeline pipe =
          new RunPullPipeline(hub, stateDir, lo, noMic, clock, ZoneOffset.UTC, null);
      pipe.setReceiptStore(receipts);
      PullOptions opts =
          new PullOptions(
              "practice_01",
              "CHASSIS_3",
              "d048e878",
              "11dcde33",
              dsDir,
              logsDir,
              null,
              null,
              runMs + 20_000L,
              false,
              true,
              false);

      // Seed a 0-byte mentor-audio.wav in spool: must be flagged MISSING even with no mic.
      Path zeroSpool =
          Files.createDirectories(pipe.pendingAudioSpoolDir().resolve("1798899000000"));
      Files.write(zeroSpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), new byte[0]);
      Files.writeString(
          zeroSpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":" + runMs + ",\"disableEpochMs\":" + (runMs + 5_000L) + "}\n");

      failFirstGet.set(true);
      boolean pullFailed = false;
      try {
        pipe.pullRun(opts, ops, "MANUAL_PULL", "att-1");
      } catch (IOException expected) {
        pullFailed = true;
      }
      assertTrue(pullFailed, "Interrupted transfer throws");
      assertEquals(0L, countRegularFiles(logsDir), "No partial ZIP published on interrupted pull");
      assertEquals(1, receipts.listAttentionReceipts().size(), "Failed pull needs attention");

      clk.addAndGet(1_000L);
      lo.updateState(false, false, clk.get());
      srv.setRobotStateFile(false, false, "CHASSIS_3", clk.get());
      CompletedRunBundle okBundle = pipe.pullRun(opts, ops, "MANUAL_PULL", "att-2");
      assertTrue(okBundle != null && Files.isRegularFile(okBundle.zipArchive()), "Retry publishes");
      assertEquals(1L, countRegularFiles(logsDir), "Exactly 1 ZIP after retry");
      Set<String> entries = listZipEntries(okBundle.zipArchive());
      assertTrue(
          entries.stream().anyMatch(e -> e.endsWith("2027-01-02_14-10-00.wpilog")),
          "ZIP contains robot .wpilog");
      assertTrue(
          entries.stream().anyMatch(e -> e.endsWith("2027_01_02 14_10_00 Sat.dslog"))
              && entries.stream().anyMatch(e -> e.endsWith("2027_01_02 14_10_00 Sat.dsevents")),
          "ZIP contains matched NI 2026 DS logs: " + entries);
      assertTrue(
          entries.stream().noneMatch(e -> e.endsWith("2027_01_01 10_00_00 Fri.dslog")),
          "ZIP excludes out-of-window DS log");

      // 0-byte audio flagged MISSING and needsAttention even though noMic is unavailable.
      RunReceipt zeroAudioRec = receipts.latestReceipt().orElseThrow();
      assertEquals("att-2", zeroAudioRec.attemptId(), "Latest receipt is retry att-2");
      assertEquals(ArtifactState.MISSING, zeroAudioRec.audio().state(), "0-byte audio MISSING");
      assertTrue(
          zeroAudioRec.audio().detail().contains("empty (0 B)"),
          "0-byte audio detail: " + zeroAudioRec.audio().detail());
      assertTrue(zeroAudioRec.needsAttention(), "Empty audio triggers needsAttention");

      // Retry with an empty 44-byte spool stays MISSING; retry with >44-byte spool recovers.
      Path emptySpool =
          Files.createDirectories(pipe.pendingAudioSpoolDir().resolve("1798899000001"));
      Files.write(emptySpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), new byte[44]);
      Files.writeString(
          emptySpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":"
              + runMs
              + ",\"disableEpochMs\":"
              + zeroAudioRec.createdAtEpochMs()
              + ",\"micAvailable\":true}\n");
      RetryMissingResult emptyRetry =
          pipe.retryMissingForReceipt(zeroAudioRec, dsDir, logsDir, ops);
      assertTrue(
          !emptyRetry.recoveredAny(),
          "Empty 44-byte spool does not count as recovered: " + emptyRetry.summary());
      assertEquals(
          ArtifactState.MISSING,
          emptyRetry.receipt().audio().state(),
          "Audio remains MISSING after empty 44-byte spool retry");
      assertTrue(
          emptyRetry.receipt().audio().detail().contains("44 B"),
          "44-byte spool detail: " + emptyRetry.receipt().audio().detail());
      assertTrue(emptyRetry.receipt().needsAttention(), "Still needs attention on empty audio");
      byte[] realWav = new byte[44 + 512];
      realWav[0] = 'R';
      realWav[1] = 'I';
      realWav[2] = 'F';
      realWav[3] = 'F';
      Files.write(emptySpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), realWav);
      RetryMissingResult goodRetry =
          pipe.retryMissingForReceipt(emptyRetry.receipt(), dsDir, logsDir, ops);
      assertTrue(
          goodRetry.recoveredAny(),
          "Non-empty spool recovers missing audio: " + goodRetry.summary());
      assertEquals(ArtifactState.VERIFIED, goodRetry.receipt().audio().state(), "Audio VERIFIED");
      assertTrue(!goodRetry.receipt().needsAttention(), "Attention clears once audio recovered");
      assertEquals(1L, countRegularFiles(logsDir), "Retry updates existing ZIP without duplicates");

      // 44-byte header-only audio from a recorded spool (micAvailable=true) is also flagged
      // MISSING.
      clk.addAndGet(60_000L);
      lo.updateState(false, false, clk.get());
      srv.setRobotStateFile(false, false, "CHASSIS_3", clk.get());
      srv.seedSimulatedMatchLogs("2027-01-02_14-11-00", "CHASSIS_3", "11dcde33");
      Path hdrSpool = Files.createDirectories(pipe.pendingAudioSpoolDir().resolve("1798899060000"));
      Files.write(hdrSpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), new byte[44]);
      Files.writeString(
          hdrSpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":" + (runMs + 60_000L) + ",\"micAvailable\":true}\n");
      pipe.pullRun(
          new PullOptions(
              "practice_02",
              "CHASSIS_3",
              "d048e878",
              "11dcde33",
              dsDir,
              logsDir,
              null,
              null,
              clk.get(),
              false,
              true,
              false),
          ops,
          "AUTO_PULL",
          "att-3");
      RunReceipt hdrRec = receipts.latestReceipt().orElseThrow();
      assertEquals(ArtifactState.MISSING, hdrRec.audio().state(), "44-byte header-only MISSING");
      assertTrue(
          hdrRec.audio().detail().contains("empty (44 B"),
          "44-byte detail: " + hdrRec.audio().detail());
      assertTrue(hdrRec.needsAttention(), "44-byte audio triggers needsAttention");

      // Offline outbox queues when team folder is absent and flushes strictly once without dupes.
      clk.addAndGet(60_000L);
      lo.updateState(false, false, clk.get());
      srv.setRobotStateFile(false, false, "CHASSIS_3", clk.get());
      srv.seedSimulatedMatchLogs("2027-01-02_14-12-00", "CHASSIS_3", "11dcde33");
      Path offlineHubLogs = temp.resolve("offline-hub/logs");
      PreMutationBackupResult queued =
          pipe.pullPreMutationLogs(
              new PullOptions(
                  "practice_03",
                  "CHASSIS_3",
                  "d048e878",
                  "11dcde33",
                  dsDir,
                  offlineHubLogs,
                  null,
                  null,
                  clk.get(),
                  false,
                  true,
                  false),
              ops,
              "AUTO_PULL",
              "att-4",
              codeDir,
              false);
      assertEquals(PreMutationBackupStatus.SAVED_LOCALLY, queued.status(), "Saved to local outbox");
      assertTrue(queued.savedToOutbox(), "Queued to outbox flag true");
      Files.createDirectories(offlineHubLogs);
      OutboxFlushResult f1 = pipe.flushPendingLogsOutbox(offlineHubLogs, codeDir);
      assertEquals(1, f1.copiedCount(), "First flush copies 1 ZIP");
      OutboxFlushResult f2 = pipe.flushPendingLogsOutbox(offlineHubLogs, codeDir);
      assertEquals(0, f2.copiedCount(), "Second flush copies 0 ZIPs");
      assertEquals(1L, countRegularFiles(offlineHubLogs), "Strictly 1 ZIP in team logs folder");
    }

    // Missing mentor-audio.wav when a mic is available is flagged MISSING.
    PcmCapturePort silentPort =
        new PcmCapturePort() {
          @Override
          public int read(byte[] buf, int off, int len) {
            return 0;
          }

          @Override
          public boolean isHealthy() {
            return false;
          }

          @Override
          public void close() {}
        };
    try (MultiMicAudioRecorder mic = new MultiMicAudioRecorder(fmt -> silentPort, clock)) {
      Path missState = Files.createDirectories(temp.resolve("miss-state"));
      RunReceiptStore missReceipts = new RunReceiptStore(missState, clock);
      RunPullPipeline missPipe =
          new RunPullPipeline(hub, missState, lo, mic, clock, ZoneOffset.UTC, null);
      missPipe.setReceiptStore(missReceipts);
      Path missingSpool =
          Files.createDirectories(missPipe.pendingAudioSpoolDir().resolve("1798899120000"));
      Files.writeString(
          missingSpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":" + clk.get() + ",\"micAvailable\":true}\n");
      clk.addAndGet(60_000L);
      lo.updateState(false, false, clk.get());
      srv.setRobotStateFile(false, false, "CHASSIS_3", clk.get());
      srv.seedSimulatedMatchLogs("2027-01-02_14-13-00", "CHASSIS_3", "11dcde33");
      Path emptyDsDir = Files.createDirectories(temp.resolve("empty-ds"));
      Path missLogsDir = Files.createDirectories(temp.resolve("miss-logs"));
      missPipe.pullRun(
          new PullOptions(
              "practice_04",
              "CHASSIS_3",
              "d048e878",
              "11dcde33",
              emptyDsDir,
              missLogsDir,
              null,
              null,
              clk.get(),
              false,
              true,
              false),
          ops,
          "AUTO_PULL",
          "att-5");
      RunReceipt missRec = missReceipts.latestReceipt().orElseThrow();
      assertEquals(ArtifactState.MISSING, missRec.audio().state(), "Missing audio file MISSING");
      assertTrue(
          missRec.audio().detail().contains("missing"),
          "Missing audio detail: " + missRec.audio().detail());
      assertTrue(missRec.needsAttention(), "Missing audio triggers needsAttention");

      // Retry with an empty 44-byte spool while recovering a DS log must not leak the empty WAV.
      Path lateDs = Files.writeString(emptyDsDir.resolve("2027_01_02 14_13_00 Sat.dslog"), "DS_4");
      Files.setLastModifiedTime(lateDs, FileTime.fromMillis(clk.get()));
      Path badRetrySpool =
          Files.createDirectories(missPipe.pendingAudioSpoolDir().resolve("1798899180000"));
      Files.write(badRetrySpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), new byte[44]);
      Files.writeString(
          badRetrySpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":"
              + missRec.createdAtEpochMs()
              + ",\"disableEpochMs\":"
              + missRec.createdAtEpochMs()
              + ",\"micAvailable\":true}\n");
      RetryMissingResult mixedRetry =
          missPipe.retryMissingForReceipt(missRec, emptyDsDir, missLogsDir, ops);
      assertTrue(mixedRetry.recoveredAny(), "DS log recovered during mixed retry");
      assertEquals(
          ArtifactState.MISSING,
          mixedRetry.receipt().audio().state(),
          "Empty 44-byte spool stays MISSING during mixed retry");
      Set<String> rebuiltEntries =
          listZipEntries(missLogsDir.resolve(mixedRetry.receipt().zipFileName()));
      assertTrue(
          rebuiltEntries.stream().noneMatch(e -> e.endsWith("mentor-audio.wav")),
          "Rejected empty spool WAV must not leak into rebuilt ZIP: " + rebuiltEntries);
    }

    // Explicit micAvailable:false spool stays SKIPPED even after a mic is later attached.
    PcmCapturePort healthyPort =
        new PcmCapturePort() {
          @Override
          public int read(byte[] buf, int off, int len) {
            if (len > 0) {
              buf[off] = 1;
              return Math.min(len, 64);
            }
            return 0;
          }

          @Override
          public boolean isHealthy() {
            return true;
          }

          @Override
          public void close() {}
        };
    try (MultiMicAudioRecorder laterMic = new MultiMicAudioRecorder(fmt -> healthyPort, clock)) {
      laterMic.onRobotStateChanged(true, clk.get());
      laterMic.onRobotStateChanged(false, clk.get() + 50L);
      laterMic.flushAudioFile(Files.createDirectories(temp.resolve("discard-audio")));
      assertTrue(laterMic.isMicAvailable(), "laterMic reports isMicAvailable=true");
      Path noMicState = Files.createDirectories(temp.resolve("nomic-later-state"));
      RunReceiptStore noMicReceipts = new RunReceiptStore(noMicState, clock);
      RunPullPipeline noMicPipe =
          new RunPullPipeline(hub, noMicState, lo, laterMic, clock, ZoneOffset.UTC, null);
      noMicPipe.setReceiptStore(noMicReceipts);
      Path noMicSpool =
          Files.createDirectories(noMicPipe.pendingAudioSpoolDir().resolve("1798899240000"));
      Files.write(noMicSpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME), new byte[44]);
      Files.writeString(
          noMicSpool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          "{\"enableEpochMs\":" + clk.get() + ",\"micAvailable\":false}\n");
      clk.addAndGet(60_000L);
      lo.updateState(false, false, clk.get());
      srv.setRobotStateFile(false, false, "CHASSIS_3", clk.get());
      srv.seedSimulatedMatchLogs("2027-01-02_14-14-00", "CHASSIS_3", "11dcde33");
      noMicPipe.pullRun(
          new PullOptions(
              "practice_05",
              "CHASSIS_3",
              "d048e878",
              "11dcde33",
              dsDir,
              logsDir,
              null,
              null,
              clk.get(),
              false,
              true,
              false),
          ops,
          "AUTO_PULL",
          "att-6");
      RunReceipt noMicRec = noMicReceipts.latestReceipt().orElseThrow();
      assertEquals(
          ArtifactState.SKIPPED,
          noMicRec.audio().state(),
          "micAvailable:false spool stays SKIPPED when mic is later attached");
    }

    // 3) Offline problem report: redacted, outside code/, USB export, flush once on reconnect.
    AttemptJournal journal = new AttemptJournal(stateDir, clock, null, "v2027.1.5");
    AttemptJournal.AttemptHandle ah =
        journal.startAttempt(AttemptKind.LOG_PULL, "CHASSIS_3", "roborio-2026", "v2027.1.0", "p");
    ah.finish(AttemptResult.FAILED, "1", "simulated disconnect");
    ProblemReportStore repStore =
        new ProblemReportStore(stateDir, clock, null, "/opt/users/student", "CT-LAPTOP-1");
    ReportContext rCtx =
        new ReportContext(
            "CHASSIS_3",
            "Disconnected",
            clk.get() - 5_000L,
            "STABLE_v2027.1.0 git=d048e878",
            "STABLE",
            "",
            List.of("mentor-audio.wav MISSING"),
            journal.listRecentAttempts(5));
    ProblemReport rep =
        repStore.createReport(
            List.of("Logs or audio missing"),
            "token=abc123 path=/opt/users/student/secret host=CT-LAPTOP-1",
            rCtx,
            true,
            List.of());
    assertEquals(DeliveryState.QUEUED, rep.deliveryState(), "Report queued offline");
    try (ZipFile zf = new ZipFile(rep.localZip().toFile(), StandardCharsets.UTF_8)) {
      String summary =
          new String(
              zf.getInputStream(zf.getEntry(rep.incidentId() + "/SUMMARY.txt")).readAllBytes(),
              StandardCharsets.UTF_8);
      assertTrue(
          !summary.contains("abc123")
              && !summary.contains("/opt/users/student")
              && !summary.contains("CT-LAPTOP-1"),
          "Offline report redacted sensitive data");
    }
    boolean rejectedCode = false;
    try {
      repStore.flushQueued(codeDir.resolve("reports"), codeDir);
    } catch (IllegalArgumentException expected) {
      rejectedCode = true;
    }
    assertTrue(rejectedCode, "Problem report refuses code/ destination");
    Path usbDir = Files.createDirectories(temp.resolve("usb"));
    Path usbZip = repStore.exportToUsbZip(rep.incidentId(), usbDir);
    assertTrue(Files.isRegularFile(usbZip), "USB ZIP exported");
    Path teamReports = temp.resolve("offline-team/problem-reports");
    assertTrue(repStore.flushQueued(teamReports, codeDir).isEmpty(), "Offline flush is empty");
    Files.createDirectories(teamReports.getParent());
    assertEquals(1, repStore.flushQueued(teamReports, codeDir).size(), "Online flush delivers 1");
    assertTrue(repStore.flushQueued(teamReports, codeDir).isEmpty(), "Second flush delivers 0");
    assertEquals(1L, countRegularFiles(teamReports), "Strictly 1 report ZIP delivered");

    // 4) Restore distinct EXPERIMENTAL build back to approved STABLE baseline with calibration.
    Path stableCfg =
        createChassis3SampleConfigs(temp.resolve("stable-cfg"), CHASSIS3_SWERVE_CSV, 60.0);
    String stableCfgSha = configShaOf(stableCfg);
    Path stableJar = writeMinimalJar(temp.resolve("st.jar"), "STABLE_D048E878");
    String stableJarSha = DriveWatcher.sha256File(stableJar);
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2027.1.0",
                "roborio-2026",
                "STABLE",
                "d048e878",
                false,
                stableCfgSha,
                "ct"),
            stableJar,
            stableCfg);

    Path expCfg = createChassis3SampleConfigs(temp.resolve("exp-cfg"), MUTATED_SWERVE_CSV, 45.0);
    String expCfgSha = configShaOf(expCfg);
    Path expJar = writeMinimalJar(temp.resolve("exp.jar"), "EXPERIMENTAL_DEADBEEF");
    Path expZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXPERIMENTAL_cam_test_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXPERIMENTAL_cam_test",
                "roborio-2026",
                "EXPERIMENTAL",
                "deadbeef",
                false,
                expCfgSha,
                "ct"),
            expJar,
            expCfg);

    MockRobotServer restoreSrv = new MockRobotServer(temp.resolve("rio-restore"), "roborio-2026");
    restoreSrv.setClock(clock);
    restoreSrv.setSimulateRebootOnRestart(true);
    restoreSrv.setRobotIdentityFile("CHASSIS_3");
    restoreSrv.setRobotStateFile(false, false, "CHASSIS_3", clock.getAsLong());
    RobotFileOps rOps = restoreSrv.fileOps(lo, clock, false);
    PackageDeployer deployer = new PackageDeployer(lo, "ct", clock);
    deployer.setStablePromoteVerifyTiming(400L, 15L);

    deployer.deployPackage(stableZip, rOps, true);
    assertTrue(deployer.didLastDeployPromoteStable(), "STABLE promoted into prev_stable");
    deployer.deployPackage(expZip, rOps, true);
    assertTrue(
        !deployer.didLastDeployPromoteStable(), "EXPERIMENTAL does not overwrite prev_stable");
    assertTrue(
        Files.readString(restoreSrv.rootDir().resolve("deploy/configs/swerve_modules.csv"))
            .contains("0.999"),
        "EXPERIMENTAL mutated live swerve_modules.csv before restore");

    // 0-byte prev_stable.jar must be refused by restoreStable.
    Path rPrevJar = restoreSrv.rootDir().resolve("jars/prev_stable.jar");
    byte[] goodPrevJar = Files.readAllBytes(rPrevJar);
    Files.write(rPrevJar, new byte[0]);
    boolean refusedEmptyRestore = false;
    try {
      deployer.restoreStable(rOps);
    } catch (IOException expected) {
      refusedEmptyRestore = expected.getMessage().contains("empty");
    } finally {
      Files.write(rPrevJar, goodPrevJar);
    }
    assertTrue(refusedEmptyRestore, "restoreStable refuses 0-byte prev_stable.jar");

    // Unreadable prev_stable.jar must also be refused before copy.
    boolean refusedUnreadableRestore = false;
    setReadable(rPrevJar, false);
    try {
      deployer.restoreStable(rOps);
    } catch (IOException expected) {
      refusedUnreadableRestore = expected.getMessage().contains("unreadable");
    } finally {
      setReadable(rPrevJar, true);
    }
    assertTrue(refusedUnreadableRestore, "restoreStable refuses unreadable prev_stable.jar");

    deployer.restoreStable(rOps);
    String restoredJarSha =
        DriveWatcher.sha256File(restoreSrv.rootDir().resolve("Flux-RoboRIO-2027.jar"));
    assertEquals(stableJarSha, restoredJarSha, "Active JAR matches original STABLE baseline");
    String restoredStamp =
        Files.readString(restoreSrv.rootDir().resolve("deploy/deploy-stamp.json"));
    assertTrue(
        restoredStamp.contains("d048e878") && restoredStamp.contains("STABLE"),
        "Restored deploy-stamp.json is STABLE d048e878: " + restoredStamp);
    String restoredSwerve =
        Files.readString(restoreSrv.rootDir().resolve("deploy/configs/swerve_modules.csv"));
    for (String row :
        List.of(
            "CHASSIS_3,FL,5,4,3,0.199,false,false",
            "CHASSIS_3,FR,2,1,0,-0.369,true,false",
            "CHASSIS_3,BL,11,10,9,0.364,false,true",
            "CHASSIS_3,BR,8,7,6,-0.204,true,true")) {
      assertTrue(restoredSwerve.contains(row), "Restored swerve calibration row missing: " + row);
    }
  }

  private static Path createChassis3SampleConfigs(
      Path dir, String swerveCsv, double statorLimitAmps) throws IOException {
    createSampleFluxFigConfigs(dir, "Drivetrain", statorLimitAmps);
    Files.writeString(
        dir.resolve("parameters.csv"),
        "key,DEFAULT,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20\n"
            + "swerveCanBus,Drivetrain,Drivetrain\n"
            + "mechCanBus,rio,rio\n"
            + "auxCanBus,rio,rio\n"
            + "maxLinearSpeedMps,4.5,4.5\n"
            + "maxAngularSpeedRadPerSec,4.71,4.71\n"
            + "driveStatorLimitAmps,60.0,60.0\n"
            + "driveSupplyLimitAmps,40.0,40.0\n"
            + "driveSlipCurrentAmps,60.0,60.0\n"
            + "pigeonId,20,12\n"
            + "trackWidthMeters,0.56515,0.6812788\n"
            + "wheelBaseMeters,0.56515,0.4780788\n"
            + "wheelRadiusMeters,0.0508,0.0508\n"
            + "driveGearRatio,6.394736842105262,6.394736842105262\n"
            + "turnGearRatio,12.1,12.1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("mechanisms.csv"),
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,"
            + "gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,"
            + "invertFollower,motorInverted,gearRatio,moiKgM2\n"
            + "CHASSIS_3,SwerveDriveFL,1,Drivetrain,"
            + statorLimitAmps
            + ",40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,"
            + "6.3947,0.040\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("cameras.csv"),
        "robot,cameraName,portIndex,xMeters,yMeters,zMeters,rollDeg,pitchDeg,yawDeg,stdDevScalar\n",
        StandardCharsets.UTF_8);
    Files.writeString(dir.resolve("swerve_modules.csv"), swerveCsv, StandardCharsets.UTF_8);
    return dir;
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
      outCapture.setLength(0);
      outCapture.append(buf.toString(StandardCharsets.UTF_8));
    }
  }

  private static void assertNoWritesOrRestarts(
      MockRobotServer srv, int opsBefore, int restartsBefore, String label) {
    assertEquals(restartsBefore, srv.restartCount(), label + ": 0 restarts");
    assertTrue(
        srv.operationLog().subList(opsBefore, srv.operationLog().size()).stream()
            .noneMatch(o ->
                o.startsWith("put:") || o.startsWith("uploadAtomic:") || o.startsWith("restart:")),
        label + ": 0 writes/restarts");
  }

  private static void setReadable(Path p, boolean readable) throws IOException {
    Files.setPosixFilePermissions(
        p, PosixFilePermissions.fromString(readable ? "rw-r--r--" : "---------"));
  }

  private static void setDirAccessible(Path p, boolean accessible) throws IOException {
    Files.setPosixFilePermissions(
        p, PosixFilePermissions.fromString(accessible ? "rwxr-xr-x" : "---------"));
  }

  private static long countRegularFiles(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(Files::isRegularFile).count();
    }
  }

  private static Set<String> listZipEntries(Path zipPath) throws IOException {
    Set<String> names = new TreeSet<>();
    try (ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
      var en = zf.entries();
      while (en.hasMoreElements()) {
        ZipEntry e = en.nextElement();
        names.add(e.getName());
      }
    }
    return names;
  }
}
