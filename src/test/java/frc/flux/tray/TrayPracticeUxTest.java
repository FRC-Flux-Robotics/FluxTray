package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.AlertGrouper.AlertGroup;
import frc.flux.tray.ConfigSwitcher.ConfigPresetInfo;
import frc.flux.tray.ConfigSwitcher.DrivingSettingsSnapshot;
import frc.flux.tray.ConfigSwitcher.SpeedCaps;
import frc.flux.tray.ConfigSwitcher.ValueVerification;
import frc.flux.tray.MultiMicAudioRecorder.MicLevelResult;
import frc.flux.tray.MultiMicAudioRecorder.MicLevelStatus;
import frc.flux.tray.MultiMicAudioRecorder.PcmCapturePort;
import frc.flux.tray.RunPullPipeline.RetryMissingResult;
import frc.flux.tray.RunReceiptStore.ArtifactState;
import frc.flux.tray.RunReceiptStore.RunReceipt;
import frc.flux.tray.TrayController.LiveStatusSnapshot;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipFile;

/** Headless verification for {@code TRAY-UX-09}, {@code TRAY-UX-10}, and {@code TRAY-UX-12}. */
final class TrayPracticeUxTest {

  private static final DateTimeFormatter DS_FMT =
      DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss");

  private TrayPracticeUxTest() {}

  static void testTrayUx09PlainPresetsSpeedCapsVerificationAndResetVsRestore() throws Exception {
    assertEquals("Crawl", ConfigSwitcher.formatPlainPresetName("01_crawl_1p5mps"), "Crawl name");
    assertEquals("Normal", ConfigSwitcher.formatPlainPresetName("02_normal_3p5mps"), "Normal name");
    assertEquals(
        "Half Speed Pit",
        ConfigSwitcher.formatPlainPresetName("03_half_speed_pit"),
        "Multi-word plain preset name");
    assertEquals(
        "Stable (Locked Base)", ConfigSwitcher.formatPlainPresetName("STABLE"), "STABLE label");
    assertEquals(
        "Live Tuning", ConfigSwitcher.formatPlainPresetName("live-tuning"), "Live Tuning label");
    assertEquals("Unknown", ConfigSwitcher.formatPlainPresetName("unknown"), "Unknown label");

    Path temp = createTempDir("fluxtray-ux09-");
    Path codeDir = temp.resolve("code");
    Path presets = Files.createDirectories(codeDir.resolve("configs/presets"));
    Path crawl = presets.resolve("01_crawl_1p5mps.csv");
    Files.writeString(
        crawl,
        "key,DEFAULT\n"
            + "maxLinearSpeedMps,1.5\n"
            + "maxAngularSpeedRadPerSec,2.5\n"
            + "joystickSensitivity,0.65\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        presets.resolve("02_too_fast.csv"),
        "key,DEFAULT\nmaxLinearSpeedMps,9.5\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        presets.resolve("03_bad_hw.csv"),
        "key,DEFAULT\nswerveCanBus,Drivetrain\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        presets.resolve("04_not_a_number.csv"),
        "key,DEFAULT\nmaxLinearSpeedMps,fast\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        presets.resolve("05_no_header.csv"), "maxLinearSpeedMps,1.5\n", StandardCharsets.UTF_8);

    List<ConfigPresetInfo> found = ConfigSwitcher.discoverBehavioralPresets(codeDir);
    assertEquals(5, found.size(), "All 5 preset files inspected");
    ConfigPresetInfo crawlInfo = found.get(0);
    assertTrue(crawlInfo.valid(), "Valid crawl preset passes: " + crawlInfo.validationError());
    assertEquals("Crawl", crawlInfo.plainName(), "Plain name");
    assertTrue(
        crawlInfo.displayName().contains("1.5 m/s")
            && crawlInfo.displayName().contains("2.5 rad/s")
            && crawlInfo.displayName().contains("1.0 m/s full stick")
            && !crawlInfo.displayName().contains("01_crawl_1p5mps"),
        "Display name shows validated speed caps without raw filename: " + crawlInfo.displayName());
    assertTrue(
        !found.get(1).valid() && found.get(1).validationError().contains("0.25"),
        "Out-of-range speed cap rejected: " + found.get(1).validationError());
    assertTrue(
        !found.get(2).valid() && found.get(2).validationError().contains("hardware"),
        "Hardware parameter rejected: " + found.get(2).validationError());
    assertTrue(!found.get(3).valid(), "Non-numeric speed rejected");
    assertTrue(!found.get(4).valid(), "Missing header rejected");

    String paramsCsv =
        "key,DEFAULT,FUEL,FUEL:snappy\n"
            + "maxLinearSpeedMps,4.5,3.5,5.0\n"
            + "maxAngularSpeedRadPerSec,6.0,,8.0\n"
            + "joystickSensitivity,0.8,0.7,\n";
    SpeedCaps fuelCaps = ConfigSwitcher.parseEffectiveSpeedCaps(paramsCsv, "FUEL");
    assertEquals(3.5, fuelCaps.maxLinearSpeedMps(), "FUEL overrides DEFAULT linear");
    assertEquals(6.0, fuelCaps.maxAngularSpeedRadPerSec(), "FUEL inherits DEFAULT angular");
    assertEquals(0.7, fuelCaps.joystickSensitivity(), "FUEL overrides DEFAULT sensitivity");
    SpeedCaps snappyCaps = ConfigSwitcher.parseEffectiveSpeedCaps(paramsCsv, "FUEL:snappy");
    assertEquals(5.0, snappyCaps.maxLinearSpeedMps(), "Overlay overrides FUEL linear");
    assertEquals(8.0, snappyCaps.maxAngularSpeedRadPerSec(), "Overlay overrides DEFAULT angular");
    assertEquals(0.7, snappyCaps.joystickSensitivity(), "Overlay inherits FUEL sensitivity");
    assertEquals(
        null,
        ConfigSwitcher.parseEffectiveSpeedCaps("key,DEFAULT\nmaxLinearSpeedMps,99.0\n", "FUEL"),
        "Invalid remote speed cap returns null");

    Path hub = temp.resolve("hub");
    Path state = temp.resolve("state");
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    AtomicLong clock = new AtomicLong(1_767_200_000_000L);
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    AtomicBoolean dropAfterRestart = new AtomicBoolean(false);
    AtomicBoolean sawParamsRead = new AtomicBoolean(false);
    RobotTransport transport =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult exec(String cmd, byte[] stdin, Duration timeout) throws IOException {
            if (cmd != null && cmd.contains("parameters.csv")) {
              sawParamsRead.set(true);
            }
            ExecResult res = super.exec(cmd, stdin, timeout);
            if (dropAfterRestart.get() && cmd != null && cmd.contains("frcKillRobot.sh")) {
              server.setReachable(false);
            }
            return res;
          }
        };
    RobotFileOps robot = new RobotFileOps(transport, lockout, clock::get, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "laptop", clock::get);
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 50.0);
    Files.writeString(
        cfg.resolve("parameters.csv"),
        Files.readString(cfg.resolve("parameters.csv"), StandardCharsets.UTF_8)
            + "maxAngularSpeedRadPerSec,6.0,6.0\njoystickSensitivity,0.8,0.8\n",
        StandardCharsets.UTF_8);
    Path pkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "11111111", false, configShaOf(cfg), "m"),
            writeMinimalJar(temp.resolve("v1.jar"), "V1"),
            cfg);
    deployer.deployPackage(pkg, robot, true);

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
              null,
              null)) {
        ctrl.setVerificationTimings(150L, 20L);
        assertEquals(
            ValueVerification.UNKNOWN,
            ctrl.liveStatusSnapshot(clock.get()).drivingSettings().activeVerification(),
            "Starts UNKNOWN before reading robot");

        ctrl.submitRobotStatusCheck().get(5, TimeUnit.SECONDS);
        DrivingSettingsSnapshot verifiedBase =
            ctrl.liveStatusSnapshot(clock.get()).drivingSettings();
        assertEquals(
            ValueVerification.VERIFIED, verifiedBase.activeVerification(), "Verified from robot");
        assertEquals(4.5, verifiedBase.activeCaps().maxLinearSpeedMps(), "Reads 4.5 m/s cap");

        String switchPreview = ConfigSwitcher.previewPresetSwitch(crawlInfo, verifiedBase);
        assertTrue(
            switchPreview.contains("Current (active):")
                && switchPreview.contains("Proposed")
                && switchPreview.contains("~30-60 s")
                && switchPreview.contains("Settings only")
                && switchPreview.contains("Reset Settings to STABLE")
                && switchPreview.contains("Restore Stable Code and Settings"),
            "Preset switch preview explains active vs proposed, restart, and reset vs restore: "
                + switchPreview);
        String resetPreview = ConfigSwitcher.previewSettingsReset(verifiedBase);
        assertTrue(
            resetPreview.contains("Settings reset ONLY")
                && resetPreview.contains("keeps the currently installed robot code")
                && resetPreview.contains("Full restore")
                && resetPreview.contains("~30-60 s"),
            "Settings reset preview contrasts with full restore: " + resetPreview);

        ctrl.submitSwitchToPreset(crawl, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);
        DrivingSettingsSnapshot afterCrawl = ctrl.liveStatusSnapshot(clock.get()).drivingSettings();
        assertEquals(ValueVerification.VERIFIED, afterCrawl.activeVerification(), "Crawl verified");
        assertEquals("Crawl", afterCrawl.activePresetPlain(), "Crawl plain active name");
        assertEquals(1.5, afterCrawl.activeCaps().maxLinearSpeedMps(), "Crawl 1.5 m/s cap");
        assertTrue(!afterCrawl.hasProposed(), "Proposed cleared after verified switch");

        dropAfterRestart.set(true);
        ctrl.submitSwitchToStableConfig().get(5, TimeUnit.SECONDS);
        DrivingSettingsSnapshot unverified = ctrl.liveStatusSnapshot(clock.get()).drivingSettings();
        assertEquals(
            ValueVerification.UNVERIFIED,
            unverified.activeVerification(),
            "Lost contact after restart marks active settings UNVERIFIED");
        assertEquals(
            null,
            unverified.activeCaps(),
            "Unverified STABLE reset must not retain previous Crawl speed cap");
        assertTrue(!unverified.hasProposed(), "Unverified transition clears proposed state");
        assertTrue(
            unverified.formatHeaderLine().contains("[Unverified]")
                && !unverified.formatHeaderLine().contains("1.5 m/s"),
            "Header explicitly flags unverified without stale cap: "
                + unverified.formatHeaderLine());

        server.setReachable(true);
        dropAfterRestart.set(false);
        ctrl.submitSwitchToStableConfig().get(5, TimeUnit.SECONDS);
        assertEquals(
            ValueVerification.VERIFIED,
            ctrl.liveStatusSnapshot(clock.get()).drivingSettings().activeVerification(),
            "Verified once robot returns after reset");

        ctrl.submitSwitchToPreset(found.get(1).filePath(), FluxFig.Mode.PRODUCTION)
            .get(5, TimeUnit.SECONDS);
        DrivingSettingsSnapshot afterFail = ctrl.liveStatusSnapshot(clock.get()).drivingSettings();
        assertEquals(
            "Stable (Locked Base)",
            afterFail.activePresetPlain(),
            "Failed switch preserves active");
        assertTrue(!afterFail.hasProposed(), "Failed switch clears proposed");

        // Disconnect demotes VERIFIED active settings to UNVERIFIED.
        ctrl.onNt4ConnectionChanged(false, null);
        assertEquals(
            ValueVerification.UNVERIFIED,
            ctrl.liveStatusSnapshot(clock.get()).drivingSettings().activeVerification(),
            "Disconnect demotes VERIFIED to UNVERIFIED");

        // Other config mutation (live tuning) updates verification rather than keeping stale caps.
        ctrl.submitSwitchToPreset(crawl, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);
        dropAfterRestart.set(true);
        ctrl.submitSwitchToLiveTuning().get(5, TimeUnit.SECONDS);
        DrivingSettingsSnapshot afterLive = ctrl.liveStatusSnapshot(clock.get()).drivingSettings();
        assertEquals(
            ValueVerification.UNVERIFIED,
            afterLive.activeVerification(),
            "Unverified live tuning switch demotes verification");
        assertEquals(null, afterLive.activeCaps(), "Unverified live tuning drops stale Crawl caps");
        server.setReachable(true);
        dropAfterRestart.set(false);

        // Remote-enabled heartbeat stops refreshDrivingSettingsFromRobot from reading parameters.
        assertTrue(!lockout.isEnabled(), "Local lockout starts disabled before remote check");
        server.setRobotStateFile(true, false, "FUEL");
        sawParamsRead.set(false);
        ctrl.submitRobotStatusCheck().get(5, TimeUnit.SECONDS);
        assertTrue(!sawParamsRead.get(), "Remote-enabled robot must block parameters.csv SSH read");
        assertEquals(
            ValueVerification.UNVERIFIED,
            ctrl.liveStatusSnapshot(clock.get()).drivingSettings().activeVerification(),
            "Blocked refresh leaves settings UNVERIFIED");
        server.setRobotStateFile(false, false, "FUEL");
        lockout.updateState(false, false, clock.incrementAndGet());
        ctrl.submitRobotStatusCheck().get(5, TimeUnit.SECONDS);
        assertTrue(sawParamsRead.get(), "Disabled robot allows parameters.csv SSH read");
      }
    }
  }

  static void testTrayUx10FindRunMetadataAndRetryOnlyMissing() throws Exception {
    assertEquals(
        "Qual-14",
        RunReceiptStore.inferMatchLabel("2027-03-20_Qual-14_COMP_2027", "FMS_PIT_SYNC"),
        "Qual match parsed");
    assertEquals(
        "Practice", RunReceiptStore.inferMatchLabel("manual_12345", "MANUAL_PULL"), "Practice");
    assertEquals(
        "FMS Match", RunReceiptStore.inferMatchLabel("run_99", "FMS_FIELD_CAPTURE"), "FMS default");

    Path temp = createTempDir("fluxtray-ux10-");
    Path hub = temp.resolve("hub");
    Path state = temp.resolve("state");
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    long t1 = Instant.parse("2026-12-31T14:10:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(t1);

    RunReceiptStore store = new RunReceiptStore(state, clock::get);
    RunReceipt r1 =
        store
            .startDraft("manual_1", "a1", "MANUAL_PULL", "CHASSIS_3")
            .robot("CHASSIS_3", "01_crawl_1p5mps")
            .robotLogs(ArtifactState.VERIFIED, "1 file")
            .laptopLogs(ArtifactState.MISSING, "No matching .dslog")
            .audio(ArtifactState.SKIPPED, "No mic")
            .snapshot(ArtifactState.VERIFIED, "ok")
            .archive(ArtifactState.VERIFIED, "ZIP", "run1.zip")
            .upload(ArtifactState.VERIFIED, "ok")
            .commitSuccess();
    clock.set(t1 + 60_000L);
    RunReceipt r2 =
        store
            .startDraft("2027-03-20_Qual-14_CHASSIS_3", "a2", "MANUAL_PULL", "CHASSIS_3")
            .robot("CHASSIS_3", "01_crawl_1p5mps")
            .robotLogs(ArtifactState.VERIFIED, "1 file")
            .laptopLogs(ArtifactState.VERIFIED, "1 dslog")
            .audio(ArtifactState.SKIPPED, "No mic")
            .snapshot(ArtifactState.FAILED, "Snapshot capture failed")
            .archive(ArtifactState.VERIFIED, "ZIP", "run2.zip")
            .upload(ArtifactState.VERIFIED, "ok")
            .commitFailure("Snapshot failed", false);

    String row1 = r1.formatListRow(ZoneOffset.UTC);
    assertTrue(
        row1.contains("2026-12-31 14:10")
            && row1.contains("CHASSIS_3")
            && row1.contains("Crawl")
            && !row1.contains("01_crawl_1p5mps")
            && row1.contains("Practice")
            && row1.contains("Incomplete (4/5, 1 missing)"),
        "Row displays time, robot, plain preset, match, completeness: " + row1);

    RunReceipt noted =
        store
            .attachNote(r1.receiptId(), "slipped turn 2 C:\\Users\\Alice\\x.txt token=secret12345")
            .orElseThrow();
    assertTrue(
        noted.note().contains("slipped turn 2")
            && !noted.note().contains("Alice")
            && !noted.note().contains("secret12345"),
        "Note is sanitized: " + noted.note());

    Path badTxt = Files.writeString(temp.resolve("notes.txt"), "hi", StandardCharsets.UTF_8);
    boolean badVideoRejected = false;
    try {
      store.linkPhoneVideo(r1.receiptId(), badTxt);
    } catch (IOException expected) {
      badVideoRejected = true;
    }
    assertTrue(badVideoRejected, "Non-video file rejected");

    Path video = Files.writeString(temp.resolve("clip_turn2.mp4"), "MP4", StandardCharsets.UTF_8);
    RunReceipt linked = store.linkPhoneVideo(r1.receiptId(), video).orElseThrow();
    String summary = linked.formatPlainSummary();
    assertTrue(
        summary.contains("clip_turn2.mp4") && !summary.contains(temp.toString()),
        "Summary shows video basename without leaking full path: " + summary);

    RunReceiptStore reloaded = new RunReceiptStore(state, clock::get);
    List<RunReceipt> hits = reloaded.searchReceipts("turn 2", ZoneOffset.UTC, 10);
    assertEquals(1, hits.size(), "Note distinguishes two similar runs offline without audio");
    assertEquals(r1.receiptId(), hits.get(0).receiptId(), "Matched r1");
    Path nestedReceiptDir = Files.createDirectories(state.resolve("receipts/sub"));
    Path r1Json = state.resolve("receipts").resolve(r1.receiptId() + ".json");
    Files.copy(
        r1Json,
        nestedReceiptDir.resolve("nested.json"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    Files.copy(
        r1Json, state.resolve("escape.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    assertTrue(reloaded.findById("../escape").isEmpty(), "Traversal receiptId rejected");
    assertTrue(reloaded.findById("sub/nested").isEmpty(), "Nested-path receiptId rejected");

    // Legacy receipt JSON lacking matchLabel/note/linkedVideoPath loads cleanly with defaults.
    Files.writeString(
        state.resolve("receipts/legacy-1.json"),
        "{\n"
            + "  \"receiptId\": \"legacy-1\",\n"
            + "  \"runId\": \"2027-03-20_Qual-7_CHASSIS_3\",\n"
            + "  \"attemptId\": \"a0\",\n"
            + "  \"kind\": \"MANUAL_PULL\",\n"
            + "  \"robotId\": \"CHASSIS_3\",\n"
            + "  \"preset\": \"01_crawl_1p5mps\",\n"
            + "  \"createdAtEpochMs\": "
            + t1
            + ",\n"
            + "  \"updatedAtEpochMs\": "
            + t1
            + ",\n"
            + "  \"robotLogsState\": \"VERIFIED\",\n"
            + "  \"robotLogsDetail\": \"ok\",\n"
            + "  \"laptopLogsState\": \"VERIFIED\",\n"
            + "  \"laptopLogsDetail\": \"ok\",\n"
            + "  \"audioState\": \"MISSING\",\n"
            + "  \"audioDetail\": \"none\",\n"
            + "  \"snapshotState\": \"VERIFIED\",\n"
            + "  \"snapshotDetail\": \"ok\",\n"
            + "  \"archiveState\": \"VERIFIED\",\n"
            + "  \"archiveDetail\": \"ok\",\n"
            + "  \"uploadState\": \"VERIFIED\",\n"
            + "  \"uploadDetail\": \"ok\",\n"
            + "  \"needsAttention\": false,\n"
            + "  \"robotPowerNeeded\": false,\n"
            + "  \"retryWhen\": \"\",\n"
            + "  \"errorSummary\": \"\",\n"
            + "  \"zipFileName\": \"legacy.zip\",\n"
            + "  \"dismissed\": false\n"
            + "}\n",
        StandardCharsets.UTF_8);
    RunReceipt legacy = reloaded.findById("legacy-1").orElseThrow();
    assertEquals("Qual-7", legacy.matchLabel(), "Legacy receipt infers matchLabel");
    assertEquals("", legacy.note(), "Legacy receipt defaults note to empty");
    assertEquals("", legacy.linkedVideoPath(), "Legacy receipt defaults video to empty");
    assertTrue(legacy.hasRetryableMissing(), "Audio-only missing receipt is retryable");

    // Seed existing ZIPs for r1 (missing laptopLogs) and r2 (missing snapshot).
    Path seed1 = Files.createDirectories(temp.resolve("seed1/manual_1"));
    Files.writeString(seed1.resolve("akit_keep.wpilog"), "KEEP_WPILOG", StandardCharsets.UTF_8);
    writeSimpleZip(seed1.getParent(), logs.resolve("run1.zip"));
    Path seed2 = Files.createDirectories(temp.resolve("seed2/qual14"));
    Files.writeString(seed2.resolve("akit_q14.wpilog"), "KEEP_Q14", StandardCharsets.UTF_8);
    writeSimpleZip(seed2.getParent(), logs.resolve("run2.zip"));

    String dsName =
        DS_FMT.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(t1), ZoneOffset.UTC));
    Files.writeString(ds.resolve(dsName + ".dslog"), "DSLOG_DATA", StandardCharsets.UTF_8);

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setRobotIdentityFile("CHASSIS_3");
    server.setRobotStateFile(false, false, "CHASSIS_3");
    server.setReachable(false);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    lockout.updateState(true, false, clock.get());
    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(f -> null, clock::get)) {
      RunPullPipeline pipe =
          new RunPullPipeline(hub, state, lockout, audio, clock::get, ZoneOffset.UTC, null);
      pipe.setReceiptStore(reloaded);
      RobotFileOps robot = server.fileOps(lockout, clock::get);

      int opsBefore = server.operationLog().size();
      RetryMissingResult laptopRes = pipe.retryMissingForReceipt(linked, ds, logs, robot);
      assertTrue(laptopRes.recoveredAny(), "Recovered missing laptop logs offline: " + laptopRes);
      assertEquals(opsBefore, server.operationLog().size(), "Zero SSH for laptop-only retry");
      assertEquals(
          ArtifactState.VERIFIED, laptopRes.receipt().laptopLogs().state(), "Laptop log verified");
      assertEquals(linked.note(), laptopRes.receipt().note(), "Note preserved on retry");
      assertEquals(
          linked.linkedVideoPath(), laptopRes.receipt().linkedVideoPath(), "Video preserved");
      try (ZipFile zf = new ZipFile(logs.resolve("run1.zip").toFile())) {
        assertTrue(zf.getEntry("manual_1/akit_keep.wpilog") != null, "Existing wpilog preserved");
        assertTrue(
            zf.getEntry("manual_1/" + dsName + ".dslog") != null, "Missing dslog merged into ZIP");
      }

      // Snapshot-only retry: must NOT list or download robot logs.
      server.setReachable(true);
      lockout.updateState(false, false, clock.get() + 5_000L);
      server.seedSimulatedMatchLogs("should_not_pull", "CHASSIS_3", "abcd1234");
      int opsBeforeSnap = server.operationLog().size();
      RetryMissingResult snapRes = pipe.retryMissingForReceipt(r2, ds, logs, robot);
      assertTrue(snapRes.recoveredAny(), "Recovered missing snapshot: " + snapRes);
      assertTrue(!snapRes.receipt().needsAttention(), "r2 resolved");
      List<String> snapOps =
          server.operationLog().subList(opsBeforeSnap, server.operationLog().size());
      assertTrue(
          snapOps.stream().noneMatch(op -> op.equals("listLogs") || op.startsWith("get:")),
          "Snapshot-only retry must not list/download robot logs: " + snapOps);
      try (ZipFile zf = new ZipFile(logs.resolve("run2.zip").toFile())) {
        assertTrue(zf.getEntry("qual14/akit_q14.wpilog") != null, "Existing q14 wpilog preserved");
        assertTrue(zf.getEntry("qual14/system-snapshot.txt") != null, "Snapshot merged into ZIP");
      }

      // Failed zipVerifier restores distinct original ZIP bytes intact (lacks snapshot before).
      Path restoreZip = logs.resolve("run2_restore.zip");
      writeSimpleZip(seed2.getParent(), restoreZip);
      byte[] beforeBytes = Files.readAllBytes(restoreZip);
      RunReceipt r2Again =
          reloaded
              .startDraft("qual14_restore", "a2b", "MANUAL_PULL", "CHASSIS_3")
              .robotLogs(ArtifactState.VERIFIED, "ok")
              .laptopLogs(ArtifactState.VERIFIED, "ok")
              .audio(ArtifactState.SKIPPED, "no mic")
              .snapshot(ArtifactState.FAILED, "missing again")
              .archive(ArtifactState.VERIFIED, "ok", "run2_restore.zip")
              .upload(ArtifactState.VERIFIED, "ok")
              .commitFailure("snap fail", false);
      pipe.setZipVerifier((p, sha, entries) -> {
        if (p.equals(restoreZip)) {
          throw new IOException("Simulated publish readback corruption");
        }
      });
      boolean verifyThrew = false;
      try {
        pipe.retryMissingForReceipt(r2Again, ds, logs, robot);
      } catch (IOException expected) {
        verifyThrew = true;
      }
      assertTrue(verifyThrew, "Corrupt publish must throw");
      assertTrue(
          Arrays.equals(beforeBytes, Files.readAllBytes(restoreZip)),
          "Original ZIP restored after failed verification");
      pipe.setZipVerifier(null);

      // Robot-log retry: blocked while Enabled, then pulls only unsynced logs when Disabled.
      List<RobotFileOps.RemoteLogEntry> already = robot.listRemoteLogEntries();
      pipe.ledger().recordSynced(already);
      Files.writeString(
          server.rootDir().resolve("logs/akit_new_missing.wpilog"),
          "NEW_ONLY",
          StandardCharsets.UTF_8);
      RunReceipt r3 =
          reloaded
              .startDraft("manual_3", "a3", "MANUAL_PULL", "CHASSIS_3")
              .commitFailure("Disconnected mid-pull", false);
      lockout.updateState(true, false, clock.get() + 6_000L);
      boolean blockedEnabled = false;
      try {
        pipe.retryMissingForReceipt(r3, ds, logs, robot);
      } catch (IllegalStateException expected) {
        blockedEnabled = true;
      }
      assertTrue(blockedEnabled, "Robot-log retry must block while Enabled");

      lockout.updateState(false, true, clock.get() + 6_200L);
      boolean blockedFms = false;
      try {
        pipe.retryMissingForReceipt(r3, ds, logs, robot);
      } catch (IllegalStateException expected) {
        blockedFms = true;
      }
      assertTrue(blockedFms, "Robot-log retry must block while attached to FMS");

      lockout.updateState(false, false, clock.get() + 6_500L);
      server.setRobotStateFile(true, false, "CHASSIS_3");
      int opsBeforeRemoteEnabled = server.operationLog().size();
      boolean blockedRemoteEnabled = false;
      try {
        pipe.retryMissingForReceipt(r3, ds, logs, robot);
      } catch (IllegalStateException expected) {
        blockedRemoteEnabled = true;
      }
      assertTrue(
          blockedRemoteEnabled,
          "Robot-log retry must block when remote robot heartbeat is Enabled");
      List<String> remoteOps =
          server.operationLog().subList(opsBeforeRemoteEnabled, server.operationLog().size());
      assertTrue(
          remoteOps.stream().noneMatch(op -> op.equals("listLogs") || op.startsWith("get:")),
          "Remote-enabled block must skip list/download: " + remoteOps);
      server.setRobotStateFile(false, false, "CHASSIS_3");

      lockout.updateState(false, false, clock.get() + 7_000L);
      int opsBeforeLogRetry = server.operationLog().size();
      RetryMissingResult r3Res = pipe.retryMissingForReceipt(r3, ds, logs, robot);
      assertTrue(r3Res.recoveredAny(), "Recovered unsynced robot log: " + r3Res);
      List<String> retryOps =
          server.operationLog().subList(opsBeforeLogRetry, server.operationLog().size());
      assertTrue(
          retryOps.stream().noneMatch(op -> op.contains("should_not_pull")),
          "Already-synced robot logs must not be re-downloaded: " + retryOps);
      assertTrue(
          retryOps.stream().anyMatch(op -> op.contains("akit_new_missing.wpilog")),
          "Only unsynced robot log downloaded: " + retryOps);

      // Zip-slip entry inside existing ZIP is rejected before extraction.
      Path slipZip = logs.resolve("slip.zip");
      try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(slipZip))) {
        zos.putNextEntry(new java.util.zip.ZipEntry("../evil.txt"));
        zos.write("NO".getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
      }
      RunReceipt slipReceipt =
          reloaded
              .startDraft("slip_run", "as", "MANUAL_PULL", "CHASSIS_3")
              .robotLogs(ArtifactState.VERIFIED, "ok")
              .laptopLogs(ArtifactState.VERIFIED, "ok")
              .audio(ArtifactState.SKIPPED, "no mic")
              .snapshot(ArtifactState.FAILED, "missing")
              .archive(ArtifactState.VERIFIED, "ok", "slip.zip")
              .upload(ArtifactState.VERIFIED, "ok")
              .commitFailure("snap fail", false);
      boolean slipRejected = false;
      try {
        pipe.retryMissingForReceipt(slipReceipt, ds, logs, robot);
      } catch (IOException expected) {
        slipRejected = true;
      }
      assertTrue(slipRejected, "Zip-slip entry rejected during retry merge");

      Path slipBsZip = logs.resolve("slip_bs.zip");
      try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(slipBsZip))) {
        zos.putNextEntry(new java.util.zip.ZipEntry("foo\\bar.txt"));
        zos.write("NO".getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
      }
      RunReceipt slipBsReceipt =
          reloaded
              .startDraft("slip_bs_run", "as2", "MANUAL_PULL", "CHASSIS_3")
              .robotLogs(ArtifactState.VERIFIED, "ok")
              .laptopLogs(ArtifactState.VERIFIED, "ok")
              .audio(ArtifactState.SKIPPED, "no mic")
              .snapshot(ArtifactState.FAILED, "missing")
              .archive(ArtifactState.VERIFIED, "ok", "slip_bs.zip")
              .upload(ArtifactState.VERIFIED, "ok")
              .commitFailure("snap fail", false);
      boolean slipBsRejected = false;
      try {
        pipe.retryMissingForReceipt(slipBsReceipt, ds, logs, robot);
      } catch (IOException expected) {
        slipBsRejected = true;
      }
      assertTrue(slipBsRejected, "Backslash ZIP entry rejected during retry merge");

      // Nothing-missing retry performs zero SSH.
      int opsNone = server.operationLog().size();
      RetryMissingResult noop = pipe.retryMissingForReceipt(snapRes.receipt(), ds, logs, robot);
      assertTrue(!noop.recoveredAny(), "Nothing missing returns recoveredAny=false");
      assertEquals(opsNone, server.operationLog().size(), "Zero SSH when nothing missing");

      // FMS_FIELD_CAPTURE retry routes to pit sync.
      long matchStart = clock.get() + 10_000L;
      clock.set(matchStart + 120_000L);
      pipe.captureFieldSideFmsRun(
          "Qual-99", "CHASSIS_3", "1111", "2222", ds, matchStart, matchStart + 115_000L);
      RunReceipt fmsReceipt = reloaded.listReceipts(1).get(0);
      assertEquals("FMS_FIELD_CAPTURE", fmsReceipt.kind(), "FMS field receipt created");
      Path fmsLog = server.rootDir().resolve("logs/akit_2026-12-31_q99.wpilog");
      Files.writeString(fmsLog, "Q99", StandardCharsets.UTF_8);
      Files.setLastModifiedTime(fmsLog, FileTime.fromMillis(matchStart + 120_000L));
      RetryMissingResult fmsRes = pipe.retryMissingForReceipt(fmsReceipt, ds, logs, robot);
      assertTrue(
          fmsRes.recoveredAny() && !fmsRes.receipt().needsAttention(),
          "FMS field receipt synced and resolved: " + fmsRes);
      long q99Count =
          reloaded.listReceipts(200).stream()
              .filter(r -> fmsReceipt.runId().equals(r.runId()))
              .count();
      assertEquals(1L, q99Count, "FMS retry must not create duplicate receipt");

      // Post-sync FMS receipt missing only snapshot routes to targeted snapshot retry, not pit
      // sync.
      Path fmsSnapZip = logs.resolve("fms_post_sync.zip");
      writeSimpleZip(seed2.getParent(), fmsSnapZip);
      RunReceipt fmsPost =
          reloaded
              .startDraft("Qual-100", "af2", "FMS_FIELD_CAPTURE", "CHASSIS_3")
              .robotLogs(ArtifactState.VERIFIED, "synced")
              .laptopLogs(ArtifactState.VERIFIED, "ok")
              .audio(ArtifactState.SKIPPED, "no mic")
              .snapshot(ArtifactState.FAILED, "missing")
              .archive(ArtifactState.VERIFIED, "ok", "fms_post_sync.zip")
              .upload(ArtifactState.VERIFIED, "ok")
              .commitFailure("snap fail", false);
      RetryMissingResult fmsPostRes = pipe.retryMissingForReceipt(fmsPost, ds, logs, robot);
      assertTrue(
          fmsPostRes.recoveredAny()
              && fmsPostRes.receipt().snapshot().state() == ArtifactState.VERIFIED,
          "Post-sync FMS snapshot retry works: " + fmsPostRes);

      try (TrayController ctrl =
          new TrayController(
              robot,
              new PackageDeployer(lockout, "l", clock::get),
              pipe,
              audio,
              lockout,
              ds,
              logs,
              temp.resolve("t.log"),
              clock::get,
              null,
              null)) {
        Files.createDirectories(logs.resolve("sub"));
        Files.writeString(logs.resolve("sub/nested.zip"), "PK", StandardCharsets.UTF_8);
        Files.writeString(hub.resolve("evil.zip"), "PK", StandardCharsets.UTF_8);
        assertTrue(ctrl.resolveRunArchivePath(r1).isPresent(), "Valid archive resolves");
        RunReceipt badZip =
            new RunReceipt(
                "x",
                "x",
                "",
                "PULL",
                "FUEL",
                "",
                0L,
                0L,
                r1.robotLogs(),
                r1.laptopLogs(),
                r1.audio(),
                r1.snapshot(),
                r1.archive(),
                r1.upload(),
                false,
                false,
                "",
                "",
                "../evil.zip",
                false,
                "Practice",
                "",
                "");
        assertTrue(ctrl.resolveRunArchivePath(badZip).isEmpty(), "Traversal ZIP path rejected");
        RunReceipt nestedZip =
            new RunReceipt(
                "x2",
                "x2",
                "",
                "PULL",
                "FUEL",
                "",
                0L,
                0L,
                r1.robotLogs(),
                r1.laptopLogs(),
                r1.audio(),
                r1.snapshot(),
                r1.archive(),
                r1.upload(),
                false,
                false,
                "",
                "",
                "sub/nested.zip",
                false,
                "Practice",
                "",
                "");
        assertTrue(ctrl.resolveRunArchivePath(nestedZip).isEmpty(), "Nested ZIP path rejected");
      }
    }
  }

  static void testTrayUx12AlertGroupingDisableSurfaceAndMicLevelCheck() throws Exception {
    AlertGrouper grouper = new AlertGrouper();
    long t0 = Instant.parse("2026-12-31T15:00:00Z").toEpochMilli();
    for (int i = 0; i < 5; i++) {
      AlertGrouper.RecordOutcome out =
          grouper.record(
              "WARN",
              "FluxTray Audio Warning",
              "Mic stalled at " + (20 + i) + " reads C:\\Users\\Bob\\k token=abc1234567",
              t0 + i * 1_000L,
              true,
              false);
      assertTrue(!out.shouldPopUp(), "No popup while driving (iter " + i + ")");
    }
    grouper.record("ERROR", "Other Issue", "Disk full", t0 + 6_000L, true, false);
    List<AlertGroup> unresolved = grouper.unresolvedAlerts();
    assertEquals(2, unresolved.size(), "Grouped into 2 distinct causes");
    AlertGroup micGroup =
        unresolved.stream().filter(g -> g.title().contains("Audio")).findFirst().orElseThrow();
    assertEquals(5, micGroup.count(), "5 repeats grouped");
    assertEquals(t0, micGroup.firstSeenEpochMs(), "First seen preserved");
    assertEquals(t0 + 4_000L, micGroup.lastSeenEpochMs(), "Last seen updated");
    assertTrue(
        !micGroup.latestMessage().contains("Bob") && !micGroup.latestMessage().contains("abc12345"),
        "Alert message sanitized: " + micGroup.latestMessage());
    assertTrue(
        grouper
            .record(
                "WARN",
                "FluxTray Audio Warning",
                "Mic stalled at 99 reads",
                t0 + 7_000L,
                true,
                true)
            .shouldPopUp(),
        "User-initiated alert always pops");

    Path temp = createTempDir("fluxtray-ux12-");
    Path hub = temp.resolve("hub");
    Path state = temp.resolve("state");
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    Path logFile = temp.resolve("tray.log");
    AtomicLong clock = new AtomicLong(t0);
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    List<String> popups = new CopyOnWriteArrayList<>();

    AtomicInteger pcmMode = new AtomicInteger(0);
    AtomicBoolean holdProbe = new AtomicBoolean(false);
    AtomicBoolean probeClosed = new AtomicBoolean(false);
    CountDownLatch holdEntered = new CountDownLatch(1);
    CountDownLatch abortEntered = new CountDownLatch(1);
    AtomicBoolean useAbortLatch = new AtomicBoolean(false);
    AtomicReference<CountDownLatch> holdRelease = new AtomicReference<>(new CountDownLatch(0));
    MultiMicAudioRecorder.PcmCaptureFactory factory =
        fmt -> {
          int mode = pcmMode.get();
          if (mode == 2) {
            return null;
          }
          return new PcmCapturePort() {
            int seq = 0;

            @Override
            public int read(byte[] buf, int off, int len) {
              if (holdProbe.get()) {
                if (useAbortLatch.get()) {
                  abortEntered.countDown();
                } else {
                  holdEntered.countDown();
                }
                if (probeClosed.get()) {
                  return -1;
                }
                try {
                  holdRelease.get().await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
                  return -1;
                }
                return probeClosed.get() ? -1 : 0;
              }
              if (mode == 0) {
                for (int i = 0; i + 1 < len; i += 2) {
                  short val = (seq++ % 2 == 0) ? Short.MIN_VALUE : (short) 16384;
                  buf[off + i] = (byte) (val & 0xFF);
                  buf[off + i + 1] = (byte) ((val >>> 8) & 0xFF);
                }
              } else {
                Arrays.fill(buf, off, off + len, (byte) 0);
              }
              return len;
            }

            @Override
            public void close() {
              if (holdProbe.get()) {
                probeClosed.set(true);
                holdRelease.get().countDown();
              }
            }
          };
        };

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(factory, clock::get)) {
      RunPullPipeline pipe =
          new RunPullPipeline(hub, state, lockout, audio, clock::get, ZoneOffset.UTC, null);
      try (TrayController ctrl =
          new TrayController(
              server.fileOps(lockout, clock::get),
              new PackageDeployer(lockout, "l", clock::get),
              pipe,
              audio,
              lockout,
              ds,
              logs,
              logFile,
              clock::get,
              (lvl, title, msg) -> popups.add(lvl + "|" + title + "|" + msg),
              null)) {
        ctrl.onNt4StateUpdate(true, false, "127.0.0.1", t0);
        for (int i = 0; i < 4; i++) {
          clock.set(t0 + (i + 1) * 1_000L);
          ctrl.recordBackgroundAlert("WARN", "FluxTray Audio Warning", "No mic detected");
        }
        assertTrue(popups.isEmpty(), "Zero pop-ups while driving: " + popups);
        LiveStatusSnapshot drivingSnap = ctrl.liveStatusSnapshot(clock.get());
        assertEquals(1, drivingSnap.unresolvedAlerts().size(), "1 unresolved grouped alert");
        assertEquals(4, drivingSnap.unresolvedAlerts().get(0).count(), "Count retained as 4");
        assertTrue(
            ctrl.buildReportContext(clock.get()).missingFiles().stream()
                .anyMatch(s -> s.contains("FluxTray Audio Warning") && s.contains("x4")),
            "Grouped alert retained in problem report context");
        assertTrue(
            Files.readString(logFile, StandardCharsets.UTF_8).contains("suppressed popup, x4"),
            "Suppressed repeat written to log file");

        // Transition Enabled -> Disabled surfaces 1 grouped summary <= 250 chars.
        clock.set(t0 + 10_000L);
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());
        assertEquals(1, popups.size(), "Single grouped summary surfaced on disable: " + popups);
        String summaryMsg = popups.get(0).split("\\|", 3)[2];
        assertTrue(
            summaryMsg.contains("x4") && summaryMsg.length() <= AlertGrouper.MAX_POPUP_CHARS,
            "Summary reports count within Win32 cap: " + summaryMsg);

        // Repeat enable/disable with no new alerts stays quiet.
        popups.clear();
        ctrl.onNt4StateUpdate(true, false, "127.0.0.1", t0 + 11_000L);
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", t0 + 12_000L);
        assertTrue(popups.isEmpty(), "No repeat popup on next disable without new alerts");

        // Repeat while idle suppresses popup; dismissing resets so next alert pops once.
        ctrl.recordBackgroundAlert("WARN", "FluxTray Audio Warning", "No mic detected");
        assertTrue(popups.isEmpty(), "Repeat while idle suppressed");
        assertEquals(5, ctrl.alertGrouper().unresolvedAlerts().get(0).count(), "Count now 5");
        assertEquals(1, ctrl.dismissUnresolvedAlerts(), "Dismissed 1 group");
        ctrl.recordBackgroundAlert("WARN", "FluxTray Audio Warning", "No mic detected");
        assertEquals(1, popups.size(), "Fresh alert after dismiss pops once");

        // Wait for queued async audio state updates (FIFO through t0 + 12s) before flushing.
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (audio.disableStartEpochMs() != t0 + 12_000L && System.nanoTime() < waitDeadline) {
          Thread.sleep(5L);
        }
        assertEquals(t0 + 12_000L, audio.disableStartEpochMs(), "Async audio disable task drained");
        audio.flushAudioFile(temp.resolve("drain"));

        // Signal OK (including Short.MIN_VALUE) resolves audio warning group.
        pcmMode.set(0);
        MicLevelResult ok = ctrl.submitHeadsetLevelCheck(null).get(5, TimeUnit.SECONDS);
        assertEquals(MicLevelStatus.SIGNAL_OK, ok.status(), "Strong signal detected: " + ok);
        assertTrue(ok.peakNormalized() >= 0.99 && ok.rmsNormalized() > 0.1, "Peak/RMS computed");
        assertTrue(
            ctrl.alertGrouper().unresolvedAlerts().isEmpty(),
            "Successful mic check resolves FluxTray Audio Warning");

        // Silent PCM -> TOO_QUIET.
        pcmMode.set(1);
        MicLevelResult quiet = ctrl.submitHeadsetLevelCheck(null).get(5, TimeUnit.SECONDS);
        assertEquals(MicLevelStatus.TOO_QUIET, quiet.status(), "Silence reported: " + quiet);

        // No mic -> NO_MICROPHONE.
        pcmMode.set(2);
        MicLevelResult none = ctrl.submitHeadsetLevelCheck(null).get(5, TimeUnit.SECONDS);
        assertEquals(MicLevelStatus.NO_MICROPHONE, none.status(), "Missing mic reported: " + none);

        // Nonblocking: blocked actionExecutor must not block submitHeadsetLevelCheck.
        pcmMode.set(0);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        Future<?> blocker =
            ctrl.submit(() -> {
              blockerEntered.countDown();
              try {
                releaseBlocker.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(blockerEntered.await(2, TimeUnit.SECONDS), "Action worker occupied");
        MicLevelResult concurrent = ctrl.submitHeadsetLevelCheck(null).get(3, TimeUnit.SECONDS);
        assertEquals(MicLevelStatus.SIGNAL_OK, concurrent.status(), "Mic check ran off worker");
        releaseBlocker.countDown();
        blocker.get(3, TimeUnit.SECONDS);

        // While driving -> CANCELLED immediately.
        lockout.updateState(true, false, t0 + 20_000L);
        MicLevelResult skipped = ctrl.submitHeadsetLevelCheck(null).get(2, TimeUnit.SECONDS);
        assertEquals(MicLevelStatus.CANCELLED, skipped.status(), "Skipped while driving");
        lockout.updateState(false, false, t0 + 21_000L);

        // While actively recording -> BUSY_RECORDING.
        audio.onRobotStateChanged(true, t0 + 22_000L);
        MicLevelResult busy = audio.sampleHeadsetLevel(200L, () -> false);
        assertEquals(MicLevelStatus.BUSY_RECORDING, busy.status(), "Busy while recording");
        audio.flushAudioFile(temp.resolve("drain2"));

        // Mid-probe cancellation when cancelFlag flips after probe enters read loop.
        holdProbe.set(true);
        probeClosed.set(false);
        CountDownLatch rel1 = new CountDownLatch(1);
        holdRelease.set(rel1);
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        MicLevelResult[] box = new MicLevelResult[1];
        Thread probeThread =
            new Thread(() -> box[0] = audio.sampleHeadsetLevel(1_500L, cancelFlag::get));
        probeThread.start();
        assertTrue(holdEntered.await(2, TimeUnit.SECONDS), "Probe entered read loop");
        cancelFlag.set(true);
        rel1.countDown();
        probeThread.join(2_000L);
        assertTrue(!probeThread.isAlive(), "Probe exited promptly on cancel");
        assertEquals(MicLevelStatus.CANCELLED, box[0].status(), "Mid-probe cancel status");

        // Enabling robot immediately aborts an in-flight headset probe without erroring.
        probeClosed.set(false);
        useAbortLatch.set(true);
        holdRelease.set(new CountDownLatch(1));
        MicLevelResult[] box2 = new MicLevelResult[1];
        Thread probeThread2 =
            new Thread(() -> box2[0] = audio.sampleHeadsetLevel(1_500L, () -> false));
        probeThread2.start();
        assertTrue(abortEntered.await(2, TimeUnit.SECONDS), "Second probe entered read loop");
        audio.onRobotStateChanged(true, t0 + 25_000L);
        probeThread2.join(2_000L);
        assertTrue(!probeThread2.isAlive(), "Probe exited promptly on robot enable");
        assertEquals(MicLevelStatus.CANCELLED, box2[0].status(), "Enable cancels active probe");
        holdProbe.set(false);
        holdRelease.get().countDown();
        audio.flushAudioFile(temp.resolve("drain3"));
      }
    }
  }

  private static void writeSimpleZip(Path rootDir, Path outZip) throws IOException {
    List<Path> files = new ArrayList<>();
    try (var walk = Files.walk(rootDir)) {
      walk.filter(Files::isRegularFile).sorted().forEach(files::add);
    }
    try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(outZip))) {
      for (Path p : files) {
        String rel = rootDir.relativize(p).toString().replace('\\', '/');
        zos.putNextEntry(new java.util.zip.ZipEntry(rel));
        Files.copy(p, zos);
        zos.closeEntry();
      }
    }
  }
}
