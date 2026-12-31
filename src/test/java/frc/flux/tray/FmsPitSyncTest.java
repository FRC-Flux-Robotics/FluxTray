package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.RobotSafetyLockout.FmsRunWindow;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.FmsSyncResult;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Headless verification for M6.2 competition FMS field-side capture and pit-side sync. */
final class FmsPitSyncTest {

  private static final ZoneId UTC = ZoneId.of("UTC");

  private FmsPitSyncTest() {}

  static void testFmsLockoutStateMachineAutoTeleopDisconnectAndIdle() {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    long t0 = Instant.parse("2027-03-20T14:00:00Z").toEpochMilli();

    // Attached to FMS while disabled only (pre-match inspection) must not trigger capture.
    lockout.updateState(false, true, t0);
    assertTrue(lockout.claimFmsFieldCapture(t0 + 60_000L).isEmpty(), "Idle FMS never captures");
    lockout.onRobotDisconnected();
    assertTrue(
        lockout.claimFmsFieldCapture(t0 + 61_000L).isEmpty(),
        "Disconnect after idle FMS never captures");

    // Auto (15 s) -> 3 s pause -> Teleop (135 s) -> match end: captured strictly once after 15 s.
    lockout.updateState(true, true, t0 + 10_000L);
    lockout.updateState(false, true, t0 + 25_000L);
    assertTrue(
        lockout.claimFmsFieldCapture(t0 + 27_900L).isEmpty(),
        "3 s auto-to-teleop pause must not split match into two captures");
    lockout.updateState(true, true, t0 + 28_000L);
    lockout.updateState(false, true, t0 + 163_000L);
    assertTrue(
        lockout.claimFmsFieldCapture(t0 + 177_999L).isEmpty(),
        "Must wait full 15 s post-disable while still connected on FMS");
    assertTrue(
        !lockout.claimAutoLogPull(t0 + 170_000L),
        "Practice auto-pull must not steal FMS-attached disable");

    // Even if FMS bit clears before unplugging, practice auto-pull must not steal the FMS match.
    lockout.updateState(false, false, t0 + 164_000L);
    assertTrue(
        !lockout.claimAutoLogPull(t0 + 170_000L),
        "Practice auto-pull must not steal unclaimed FMS run after FMS bit clears");
    Optional<FmsRunWindow> claimed = lockout.claimFmsFieldCapture(t0 + 178_000L);
    assertTrue(claimed.isPresent(), "FMS capture claimed after 15 s disabled");
    assertEquals(t0 + 10_000L, claimed.get().startEpochMs(), "Window preserves auto start time");
    assertEquals(t0 + 163_000L, claimed.get().endEpochMs(), "Window records teleop end time");
    assertTrue(!claimed.get().disconnected(), "Connected capture sets disconnected=false");
    assertTrue(
        lockout.claimFmsFieldCapture(t0 + 179_000L).isEmpty(),
        "Second FMS capture claim blocked for same match");
    assertTrue(
        !lockout.claimAutoLogPull(t0 + 180_000L),
        "Claiming FMS capture also suppresses practice auto-pull for the same disable");

    // Next match unplugged 2 s after disable triggers immediate disconnect capture.
    long m2 = t0 + 1_800_000L;
    lockout.updateState(true, true, m2);
    lockout.updateState(false, true, m2 + 120_000L);
    lockout.onRobotDisconnected();
    Optional<FmsRunWindow> disc = lockout.claimFmsFieldCapture(m2 + 122_000L);
    assertTrue(disc.isPresent() && disc.get().disconnected(), "Disconnect claims capture promptly");
    assertEquals(m2, disc.get().startEpochMs(), "Second match starts a fresh window");
    assertEquals(m2 + 120_000L, disc.get().endEpochMs(), "Second match preserves disable time");

    // Sticky lockout mode (markFmsConnectionLost without onRobotDisconnected) also captures.
    long m3 = m2 + 1_800_000L;
    lockout.updateState(true, true, m3);
    lockout.markFmsConnectionLost(m3 + 90_000L);
    Optional<FmsRunWindow> sticky = lockout.claimFmsFieldCapture(m3 + 90_000L);
    assertTrue(
        sticky.isPresent() && sticky.get().disconnected(),
        "markFmsConnectionLost claims capture even when enabled remains sticky");
    assertTrue(lockout.isEnabled(), "markFmsConnectionLost does not clear sticky enabled flag");
    lockout.onRobotDisconnected();

    // Subsequent off-FMS practice run uses normal practice auto-pull, not FMS capture.
    long p1 = m3 + 1_800_000L;
    lockout.updateState(true, false, p1);
    lockout.updateState(false, false, p1 + 30_000L);
    assertTrue(
        lockout.claimAutoLogPull(p1 + 33_500L), "Practice run after FMS still triggers auto-pull");
    assertTrue(
        lockout.claimFmsFieldCapture(p1 + 50_000L).isEmpty(),
        "Practice run must not trigger FMS capture");
  }

  static void testFieldCaptureSpoolsAudioUsesStateDirAndRejectsTraversal() throws Exception {
    Path temp = createTempDir("fluxtray-fms-capture-");
    // Point hubRootDir at a regular file to prove field capture never touches Drive/logsDir.
    Path blockedHub = temp.resolve("offline-drive-file");
    Files.writeString(blockedHub, "not-a-dir", StandardCharsets.UTF_8);
    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds-logs");
    Files.createDirectories(dsDir);

    long autoStart = Instant.parse("2027-03-20T14:10:00Z").toEpochMilli();
    long teleopStart = Instant.parse("2027-03-20T14:10:18Z").toEpochMilli();
    long matchEnd = Instant.parse("2027-03-20T14:12:30Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(autoStart);

    // Seed matching and unrelated .dslog files (UTC).
    Path matchingDs = dsDir.resolve("2027_03_20_14_10_05.dslog");
    Path oldDs = dsDir.resolve("2027_03_20_12_00_00.dslog");
    Files.writeString(matchingDs, "MATCH_DSLOG", StandardCharsets.UTF_8);
    Files.writeString(oldDs, "OLD_DSLOG", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(matchingDs, FileTime.fromMillis(autoStart + 5_000L));
    Files.setLastModifiedTime(oldDs, FileTime.fromMillis(autoStart - 2L * 3_600_000L));

    MultiMicAudioRecorder.PcmCaptureFactory mockMic =
        fmt ->
            new MultiMicAudioRecorder.PcmCapturePort() {
              private int reads = 0;

              @Override
              public int read(byte[] buffer, int offset, int length) throws IOException {
                if (reads++ < 2) {
                  for (int i = 0; i < 320; i++) {
                    buffer[offset + i] = 0x2A;
                  }
                  return 320;
                }
                try {
                  Thread.sleep(20L);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return -1;
                }
                return 0;
              }

              @Override
              public void close() {}
            };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(mockMic, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(blockedHub, stateDir, lockout, audio, clock::get, UTC, null);

      // Record auto segment, pause, then re-enable for teleop so auto audio spools automatically.
      audio.onRobotStateChanged(true, autoStart);
      Thread.sleep(60L);
      audio.onRobotStateChanged(false, autoStart + 15_000L);
      clock.set(teleopStart);
      audio.onRobotStateChanged(true, teleopStart);
      Thread.sleep(60L);
      clock.set(matchEnd);
      audio.onRobotStateChanged(false, matchEnd);

      // Capture while lockout is FMS-attached (zero SSH allowed).
      lockout.updateState(false, true, matchEnd);
      CompletedRunBundle captured =
          pipeline.captureFieldSideFmsRun("Qual_14", null, "", "", dsDir, autoStart, matchEnd);
      assertEquals(FmsPitSync.PENDING_STATUS, captured.syncStatus(), "Marked PENDING_ROBOT_LOGS");
      assertTrue(
          captured.runDir().startsWith(pipeline.pendingFmsDir()),
          "Stored inside stateDir/pending-fms outside Drive hub");
      assertTrue(
          Files.size(captured.runDir().resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME)) > 44L,
          "Teleop audio WAV contains captured PCM samples (> 44 B header)");
      try (Stream<Path> prior = Files.list(captured.runDir().resolve("prior-audio"))) {
        assertEquals(1L, prior.count(), "Auto segment audio preserved under prior-audio/");
      }
      try (Stream<Path> remainingSpool = Files.list(pipeline.pendingAudioSpoolDir())) {
        assertEquals(0L, remainingSpool.count(), "Audio spool cleared only after durable capture");
      }
      assertTrue(
          Files.isRegularFile(captured.runDir().resolve("2027_03_20_14_10_05.dslog")),
          "Windowed .dslog copied");
      assertTrue(
          !Files.exists(captured.runDir().resolve("2027_03_20_12_00_00.dslog")),
          "Unrelated .dslog excluded");
      String meta =
          Files.readString(
              captured.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
              StandardCharsets.UTF_8);
      assertTrue(
          meta.contains("\"isFmsMatch\": true")
              && meta.contains("\"windowStartEpochMs\": " + autoStart)
              && meta.contains("\"windowEndEpochMs\": " + matchEnd),
          "tray-run-meta.json records isFmsMatch and run window bounds");
      assertTrue(
          !Files.exists(captured.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME + ".tmp")),
          "Atomic write leaves no .tmp file");

      // Duplicate runId appends _1 instead of overwriting.
      CompletedRunBundle dup =
          pipeline.captureFieldSideFmsRun("Qual_14", null, "", "", dsDir, autoStart, matchEnd);
      assertEquals("Qual_14_1", dup.runId(), "Duplicate runId receives _1 suffix");
      assertTrue(Files.isDirectory(captured.runDir()), "Original capture preserved");

      // Path traversal and Windows-illegal runIds fail closed.
      for (String bad :
          List.of(
              "",
              " ",
              ".",
              "..",
              "../escape",
              "sub/dir",
              "a\\b",
              "Qual:14",
              "Qual*1",
              "Qual?",
              "Qual\"1",
              "a<b>c",
              "a|b",
              "Qual_14.")) {
        boolean rejected = false;
        try {
          pipeline.captureFieldSideFmsRun(bad, null, "", "", dsDir);
        } catch (IllegalArgumentException expected) {
          rejected = true;
        }
        assertTrue(rejected, "Unsafe runId rejected: '" + bad + "'");
      }
    }
  }

  static void testPitSyncMatchesByTimestampIsolatesRunsAndPreservesPending() throws Exception {
    Path temp = createTempDir("fluxtray-fms-match-");
    Path hubDir = temp.resolve("hub");
    Path logsDir = temp.resolve("custom-logs");
    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds");
    Files.createDirectories(dsDir);

    long m1 = Instant.parse("2027-03-20T10:00:00Z").toEpochMilli();
    long m2 = Instant.parse("2027-03-20T10:30:00Z").toEpochMilli();
    long old = Instant.parse("2027-03-20T08:00:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(m1);

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);

      clock.set(m1 + 150_000L);
      CompletedRunBundle cap1 =
          pipeline.captureFieldSideFmsRun("Qual_1", "FUEL", "", "", dsDir, m1, m1 + 150_000L);
      clock.set(m2 + 150_000L);
      CompletedRunBundle cap2 =
          pipeline.captureFieldSideFmsRun("Qual_2", "FUEL", "", "", dsDir, m2, m2 + 150_000L);
      // Pending run for a different robot must be skipped on identity mismatch.
      CompletedRunBundle wrongBot =
          pipeline.captureFieldSideFmsRun(
              "Qual_Other", "COMP_2027", "", "", dsDir, m1, m1 + 150_000L);
      // Corrupt runId inside tray-run-meta.json must stay safely contained inside stage/ZIP.
      String cap1Meta =
          Files.readString(
                  cap1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
                  StandardCharsets.UTF_8)
              .replace("\"Qual_1\"", "\"../../evil\"");
      Files.writeString(
          cap1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          cap1Meta,
          StandardCharsets.UTF_8);

      // Seed unrelated 08:00 log and ONLY m1's log (m2 is missing so Qual_2 stays pending).
      seedLogWithMtime(server, "2027-03-20_08-00-00", old + 120_000L);
      seedLogWithMtime(server, "2027-03-20_09-56-00", m1 + 160_000L);
      server.seedSimulatedMatchLogs("2027-03-20_09-56-00", "FUEL", "deadbeef");
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/akit_2027-03-20_09-56-00.wpilog"),
          FileTime.fromMillis(m1 + 160_000L));
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/Drivetrain_2027-03-20_09-56-00.hoot"),
          FileTime.fromMillis(m1 + 160_000L));

      clock.set(m2 + 600_000L);
      int opsBefore = server.operationLog().size();
      FmsSyncResult first = pipeline.syncPendingFmsRunsDetailed(robot, logsDir);
      List<String> ops = server.operationLog().subList(opsBefore, server.operationLog().size());

      assertEquals(1, first.synced().size(), "Only matched Qual_1 synced");
      assertEquals(2, first.remainingPending(), "Qual_2 and COMP_2027 stay pending");
      assertTrue(
          ops.stream().noneMatch(o -> o.contains("08-00-00")),
          "Unrelated 08:00 log must not be downloaded: " + ops);
      assertTrue(
          first.skippedReasons().stream().anyMatch(r -> r.contains("COMP_2027")),
          "Identity mismatch reported: " + first.skippedReasons());
      assertTrue(
          first.skippedReasons().stream().anyMatch(r -> r.contains("Qual_2")),
          "Missing logs for Qual_2 reported: " + first.skippedReasons());
      Set<String> zip1Entries = listZipEntries(first.synced().get(0).zipArchive());
      assertTrue(
          zip1Entries.contains("Qual_1/akit_2027-03-20_09-56-00.wpilog"),
          "Qual_1 ZIP has its own log under safe folder name: " + zip1Entries);
      assertTrue(
          zip1Entries.stream().noneMatch(e -> e.contains("08-00-00") || e.contains("..")),
          "Qual_1 ZIP excludes unrelated logs and traversal: " + zip1Entries);
      assertTrue(
          Files.readString(cap2.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME))
              .contains(FmsPitSync.PENDING_STATUS),
          "Unmatched Qual_2 remains PENDING_ROBOT_LOGS");
      assertTrue(
          !Files.exists(cap2.runDir().resolve("akit_2027-03-20_09-56-00.wpilog")),
          "Qual_1's log must not be copied into unmatched Qual_2");
      assertTrue(
          Files.readString(wrongBot.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME))
              .contains(FmsPitSync.PENDING_STATUS),
          "Wrong-robot run remains PENDING_ROBOT_LOGS");

      // Now seed m2's log AND drop a legacy pending run directly inside logsDir.
      seedLogWithMtime(server, "2027-03-20_10-28-00", m2 + 160_000L);
      FmsSyncResult second = pipeline.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, second.synced().size(), "Qual_2 synced once its log appeared");
      assertEquals(1, second.remainingPending(), "Only COMP_2027 remains pending");
      Set<String> zip2Entries = listZipEntries(second.synced().get(0).zipArchive());
      assertTrue(
          zip2Entries.contains("Qual_2/akit_2027-03-20_10-28-00.wpilog")
              && zip2Entries.stream().noneMatch(e -> e.contains("09-56-00")),
          "Qual_2 ZIP contains only m2's log: " + zip2Entries);

      // SyncedLedger recorded matched files (only untouched 08:00 log stays unsynced).
      List<RobotFileOps.RemoteLogEntry> unsynced = pipeline.findUnsyncedRemoteLogs(robot);
      assertTrue(
          unsynced.stream().noneMatch(e -> e.relativeKey().contains("10-28-00")),
          "Pit-synced log recorded in SyncedLedger");

      // Custom logsDir holds strictly the 2 ZIP files (no raw duplicate folders).
      try (Stream<Path> listed = Files.list(logsDir)) {
        List<Path> files = listed.toList();
        assertEquals(2, files.size(), "logsDir holds strictly 2 ZIPs: " + files);
        assertTrue(
            files.stream().allMatch(p -> p.getFileName().toString().endsWith(".zip")),
            "Only ZIPs published into logsDir");
      }

      // Legacy pending folder stored directly in logsDir is discovered and synced too.
      long m3 = Instant.parse("2027-03-20T11:00:00Z").toEpochMilli();
      Path legacyDir = Files.createDirectories(logsDir.resolve("Legacy_Qual_3"));
      Files.writeString(
          legacyDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          "{\n  \"runId\": \"Legacy_Qual_3\",\n  \"robotId\": \"FUEL\",\n"
              + "  \"isFmsMatch\": true,\n"
              + "  \"syncStatus\": \"PENDING_ROBOT_LOGS\",\n  \"windowStartEpochMs\": "
              + m3
              + ",\n  \"windowEndEpochMs\": "
              + (m3 + 120_000L)
              + "\n}\n",
          StandardCharsets.UTF_8);
      seedLogWithMtime(server, "2027-03-20_10-59-00", m3 + 125_000L);
      FmsSyncResult legacyRes = pipeline.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, legacyRes.synced().size(), "Legacy pending dir inside logsDir synced");

      // Untimed 1970-RTC logs: refuse to guess across 2 pending runs; assign cleanly for 1.
      Path rtcState = temp.resolve("rtc-state");
      Path rtcLogs = temp.resolve("rtc-logs");
      MockRobotServer rtcServer = new MockRobotServer(temp.resolve("rtc-rio"), "roborio-2026");
      rtcServer.setRobotIdentityFile("FUEL");
      rtcServer.setRobotStateFile(false, false, "FUEL");
      RobotFileOps rtcRobot = rtcServer.fileOps(lockout, clock::get);
      RunPullPipeline rtcPipe =
          new RunPullPipeline(hubDir, rtcState, lockout, audio, clock::get, UTC, null);
      seedLogWithMtime(rtcServer, "1970-01-01_00-01-00", 60_000L);
      rtcPipe.captureFieldSideFmsRun("Rtc_1", "FUEL", "", "", dsDir, m1, m1 + 60_000L);
      CompletedRunBundle rtc2 =
          rtcPipe.captureFieldSideFmsRun("Rtc_2", "FUEL", "", "", dsDir, m2, m2 + 60_000L);
      FmsSyncResult ambiguous = rtcPipe.syncPendingFmsRunsDetailed(rtcRobot, rtcLogs);
      assertEquals(0, ambiguous.synced().size(), "Do not guess untimed logs across 2 pending runs");
      assertEquals(2, ambiguous.remainingPending(), "Both untimed runs remain pending");

      // Remove second run -> single pending run safely receives the unsynced untimed log.
      Files.delete(rtc2.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME));
      Files.deleteIfExists(rtc2.runDir().resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME));
      Files.deleteIfExists(rtc2.runDir().resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME));
      Files.delete(rtc2.runDir());
      FmsSyncResult singleRtc = rtcPipe.syncPendingFmsRunsDetailed(rtcRobot, rtcLogs);
      assertEquals(1, singleRtc.synced().size(), "Single pending run accepts unsynced 1970 log");
      // Already-synced 1970 log must not be re-assigned to a later run.
      rtcPipe.captureFieldSideFmsRun("Rtc_3", "FUEL", "", "", dsDir, m3, m3 + 60_000L);
      FmsSyncResult noReuse = rtcPipe.syncPendingFmsRunsDetailed(rtcRobot, rtcLogs);
      assertEquals(0, noReuse.synced().size(), "Already-synced 1970 log is not reused");

      // Already-synced timed log (10:00) must never be stolen by a nearby missing run (10:05).
      long nearby = Instant.parse("2027-03-20T10:05:00Z").toEpochMilli();
      pipeline.captureFieldSideFmsRun(
          "Qual_Nearby", "FUEL", "", "", dsDir, nearby, nearby + 60_000L);
      FmsSyncResult noSteal = pipeline.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(
          0,
          noSteal.synced().size(),
          "Missing nearby match must not steal already-synced 09:56 log within 10 min pad");
    }
  }

  static void testPitSyncKeepsPendingWhenZipPublishFailsAndHonorsLogsDirCli() throws Exception {
    Path temp = createTempDir("fluxtray-fms-publish-fail-");
    Path hubDir = temp.resolve("hub");
    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds");
    Files.createDirectories(dsDir);
    Path fileBlockingLogsDir = temp.resolve("not-a-directory");
    Files.writeString(fileBlockingLogsDir, "block", StandardCharsets.UTF_8);

    long m1 = Instant.parse("2027-03-20T13:00:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(m1 + 120_000L);
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    server.seedSimulatedMatchLogs("2027-03-20_13-00-00", "FUEL", "cafebabe");
    Files.setLastModifiedTime(
        server.rootDir().resolve("logs/akit_2027-03-20_13-00-00.wpilog"),
        FileTime.fromMillis(m1 + 120_000L));
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      CompletedRunBundle cap =
          pipeline.captureFieldSideFmsRun("Qual_Fail", "FUEL", "", "", dsDir, m1, m1 + 120_000L);

      boolean threw = false;
      try {
        pipeline.syncPendingFmsRunsDetailed(robot, fileBlockingLogsDir);
      } catch (IOException expected) {
        threw = true;
      }
      assertTrue(threw, "Publish failure must propagate IOException");
      assertTrue(
          Files.readString(cap.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME))
              .contains(FmsPitSync.PENDING_STATUS),
          "Run stays PENDING_ROBOT_LOGS when ZIP publish fails");
      assertTrue(
          !Files.exists(cap.runDir().resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME))
              && !Files.exists(cap.runDir().resolve("akit_2027-03-20_13-00-00.wpilog")),
          "Pending run directory is untouched when ZIP publish fails");
      assertTrue(
          pipeline.findUnsyncedRemoteLogs(robot).stream()
              .anyMatch(e -> e.relativeKey().contains("13-00-00")),
          "SyncedLedger is not updated when ZIP publish fails");

      // Retry with valid directory succeeds.
      Path validLogsDir = temp.resolve("valid-logs");
      FmsSyncResult ok = pipeline.syncPendingFmsRunsDetailed(robot, validLogsDir);
      assertEquals(1, ok.synced().size(), "Retry succeeds after target dir becomes writable");
      assertTrue(
          Files.readString(cap.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME))
              .contains(FmsPitSync.COMPLETE_STATUS),
          "Run marked COMPLETE after ZIP publish succeeds");
    }

    // CLI path resolution: --logs-dir > positional hub > --hub > flux.logs.dir > flux.hub.dir.
    String prevLogs = System.getProperty("flux.logs.dir");
    String prevHub = System.getProperty("flux.hub.dir");
    try {
      System.setProperty("flux.logs.dir", "/prop/logs");
      System.setProperty("flux.hub.dir", "/prop/hub");
      assertEquals(
          Path.of("/cli/logs"),
          FluxTrayMain.resolveSyncPendingLogsDir(
              FluxTrayCli.parse(
                  new String[] {"--sync-pending", "/pos/hub", "--logs-dir", "/cli/logs"})),
          "--logs-dir overrides positional hub and properties");
      assertEquals(
          Path.of("/pos/hub/logs"),
          FluxTrayMain.resolveSyncPendingLogsDir(
              FluxTrayCli.parse(new String[] {"--sync-pending", "/pos/hub"})),
          "Positional hub overrides flux.logs.dir property");
      assertEquals(
          Path.of("/flag/hub/logs"),
          FluxTrayMain.resolveSyncPendingLogsDir(
              FluxTrayCli.parse(new String[] {"--sync-pending", "--hub", "/flag/hub"})),
          "--hub overrides flux.logs.dir property");
      assertEquals(
          Path.of("/prop/logs"),
          FluxTrayMain.resolveSyncPendingLogsDir(
              FluxTrayCli.parse(new String[] {"--sync-pending"})),
          "flux.logs.dir used when no CLI path passed");
    } finally {
      restoreProp("flux.logs.dir", prevLogs);
      restoreProp("flux.hub.dir", prevHub);
    }

    Path emptyLogs = Files.createDirectories(temp.resolve("empty-logs"));
    Path emptyState = Files.createDirectories(temp.resolve("empty-state"));
    assertEquals(
        0,
        FluxTrayMain.execute(
            new String[] {
              "--sync-pending",
              "--logs-dir",
              emptyLogs.toString(),
              "--state-dir",
              emptyState.toString(),
              "--host",
              "192.0.2.1"
            },
            clock::get),
        "--sync-pending with 0 pending runs exits 0 without connecting to robot");

    // Toast formatting stays strictly under Win32's 255-char cap, including > 240-char inputs.
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      many.add("match-logs_2027-03-20_10" + String.format("%02d", i) + "00_COMP_2027.zip");
    }
    String toast = FmsPitSync.formatSyncedToast(many, 3);
    assertTrue(
        toast.length() <= 240 && toast.contains("+10 more") && toast.contains("3 still pending"),
        "Toast summarized cleanly for Win32: " + toast);
    String longName = "match-logs_" + "x".repeat(260) + ".zip";
    String truncated = FmsPitSync.formatSyncedToast(List.of(longName), 1);
    assertTrue(
        truncated.length() == 240 && truncated.endsWith("..."),
        "Overlong toast truncated to 240 chars with ellipsis (len=" + truncated.length() + ")");
  }

  static void testTrayControllerAutoCaptureAutoSyncPriorityBackoffAndLockout() throws Exception {
    Path temp = createTempDir("fluxtray-fms-ctrl-");
    Path hubDir = temp.resolve("unused-hub");
    Path codeDir = Files.createDirectories(temp.resolve("drive-code"));
    Path logsDir = Files.createDirectories(temp.resolve("drive-logs"));
    Path stateDir = Files.createDirectories(temp.resolve("state"));
    Path dsDir = Files.createDirectories(temp.resolve("ds"));

    long m1 = Instant.parse("2027-03-20T15:00:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(m1);
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    PackageDeployer deployer = new PackageDeployer(lockout, "ds-laptop", clock::get);
    List<String> toasts = new CopyOnWriteArrayList<>();
    DriveWatcher.NotificationSink sink = (lvl, title, msg) -> toasts.add(lvl + "|" + title);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, sink);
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
              null)) {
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
                25_000,
                ctrl::setBusySyncing);
        dw.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
        ctrl.setDriveWatcher(dw);

        // On FMS: connect, enable, disable, disconnect -> automatic local capture, zero SSH.
        int opsStart = server.operationLog().size();
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        lockout.updateState(true, true, m1);
        ctrl.onNt4StateUpdate(true, true, "127.0.0.1", m1);
        clock.set(m1 + 120_000L);
        lockout.updateState(false, true, m1 + 120_000L);
        ctrl.onNt4StateUpdate(false, true, "127.0.0.1", m1 + 120_000L);
        clock.set(m1 + 122_000L);
        lockout.onRobotDisconnected();
        ctrl.onNt4ConnectionChanged(false, null);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertEquals(
            1, ctrl.pendingFmsRunCount(), "Field run captured automatically on disconnect");
        assertEquals(
            opsStart, server.operationLog().size(), "Zero SSH calls during FMS match/capture");
        assertTrue(toasts.contains("INFO|FluxTray Field Run Saved"), "Field capture toast emitted");

        // Reconnect before first NT4 state frame: must NOT probe robot yet.
        long pit = m1 + 600_000L;
        clock.set(pit);
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        ctrl.tick(pit);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(
            opsStart,
            server.operationLog().size(),
            "No SSH before NT4 confirms off-FMS disabled state");

        // First state frame is FMS-attached -> still no SSH.
        lockout.updateState(false, true, pit + 50L);
        ctrl.onNt4StateUpdate(false, true, "127.0.0.1", pit + 50L);
        ctrl.tick(pit + 100L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(opsStart, server.operationLog().size(), "No SSH while FMS-attached");

        // Back in pit with NO matching logs yet -> single WARN toast, backed off on next tick.
        lockout.onRobotDisconnected();
        ctrl.onNt4ConnectionChanged(false, null);
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        lockout.updateState(false, false, pit + 1_000L);
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", pit + 1_000L);
        toasts.clear();
        ctrl.tick(pit + 1_000L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(1, ctrl.pendingFmsRunCount(), "Pending run preserved when log missing");
        long warnCount = toasts.stream().filter("WARN|FMS Pit Sync Pending"::equals).count();
        assertEquals(1L, warnCount, "Exactly one WARN toast emitted for missing log: " + toasts);

        int opsAfterFirstTry = server.operationLog().size();
        ctrl.tick(pit + 2_000L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(
            opsAfterFirstTry, server.operationLog().size(), "Auto pit-sync backs off for 2 s");

        // Manual sync while still unmatched notifies once AND arms backoff so next tick stays
        // quiet.
        toasts.clear();
        clock.set(pit + 5_000L);
        ctrl.submitManualSyncPendingFms().get(5, TimeUnit.SECONDS);
        assertEquals(
            1L,
            toasts.stream().filter("WARN|FMS Pit Sync Pending"::equals).count(),
            "Manual sync emits one unmatched WARN toast");
        int opsAfterManual = server.operationLog().size();
        ctrl.tick(pit + 6_000L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(
            opsAfterManual,
            server.operationLog().size(),
            "Tick 1 s after unmatched manual sync must back off instead of retrying");
        assertEquals(
            1L,
            toasts.stream().filter("WARN|FMS Pit Sync Pending"::equals).count(),
            "No duplicate WARN toast 1 s after unmatched manual sync");

        // Seed matching log AND a competing stabilized package in codeDir; reconnect and verify
        // pre-frame tick holds DriveWatcher back, then confirmed pit tick runs FMS sync BEFORE
        // DriveWatcher deploys so the FMS bundle keeps its log.
        Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
        Path pkg =
            PackageDeployer.createFluxPkgZip(
                codeDir.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
                new PackageManifest(
                    "STABLE_v1",
                    "roborio-2026",
                    "STABLE",
                    "11111111",
                    false,
                    configShaOf(cfg),
                    "mentor"),
                writeMinimalJar(temp.resolve("v1.jar"), "V1"),
                cfg);
        assertTrue(Files.isRegularFile(pkg), "Competing package seeded in codeDir");
        server.seedSimulatedMatchLogs("2027-03-20_14-59-00", "FUEL", "a1b2c3d4");
        Files.setLastModifiedTime(
            server.rootDir().resolve("logs/akit_2027-03-20_14-59-00.wpilog"),
            FileTime.fromMillis(m1 + 125_000L));
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        int opsBeforePreFrame = server.operationLog().size();
        ctrl.tick(pit + 10_000L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(
            opsBeforePreFrame,
            server.operationLog().size(),
            "DriveWatcher held back before NT4 confirms off-FMS when FMS run is pending");

        lockout.updateState(false, false, pit + 10_500L);
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", pit + 10_500L);
        toasts.clear();
        ctrl.tick(pit + 10_500L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);
        // Second tick passes DriveWatcher's 2-poll stabilization and triggers deploy.
        ctrl.tick(pit + 11_500L);
        ctrl.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertEquals(0, ctrl.pendingFmsRunCount(), "Pending FMS run auto-synced in pit");
        int fmsToastIdx = toasts.indexOf("INFO|FluxTray FMS Pit Sync");
        assertTrue(fmsToastIdx >= 0, "Auto pit-sync toast emitted: " + toasts);
        int deployToastIdx = toasts.indexOf("INFO|FluxTray Deploy Complete");
        assertTrue(
            deployToastIdx > fmsToastIdx,
            "FMS pit sync completed before DriveWatcher deploy: " + toasts);
        try (Stream<Path> s = Files.list(logsDir)) {
          List<Path> zips = s.toList();
          assertEquals(1, zips.size(), "Only the 1 FMS ZIP published (no extra predeploy ZIP)");
          assertTrue(
              listZipEntries(zips.get(0)).stream().anyMatch(e -> e.contains("14-59-00.wpilog")),
              "FMS ZIP owns the match .wpilog");
        }
        assertTrue(!Files.exists(hubDir.resolve("logs")), "Unused hub/logs was not created");

        // Manual sync with 0 pending reports cleanly.
        toasts.clear();
        ctrl.submitManualSyncPendingFms().get(5, TimeUnit.SECONDS);
        assertTrue(toasts.contains("INFO|FMS Pit Sync"), "Manual sync reports 0 pending");

        // Manual sync while ENABLED fails closed and leaves pending run intact.
        pipeline.captureFieldSideFmsRun(
            "Qual_Blocked", "FUEL", "", "", dsDir, pit + 60_000L, pit + 90_000L);
        lockout.updateState(true, false, pit + 100_000L);
        toasts.clear();
        ctrl.submitManualSyncPendingFms().get(5, TimeUnit.SECONDS);
        assertTrue(
            toasts.contains("ERROR|FMS Pit Sync Failed"), "Manual sync blocked while ENABLED");
        assertEquals(1, pipeline.countPendingFmsRuns(logsDir), "Blocked run remains pending");
      }
    }

    // Re-enabling off-FMS during the 15 s debrief wait must still save the finished FMS match
    // using its spooled audio without stopping the new run's live audio recording.
    Path debState = Files.createDirectories(temp.resolve("deb-state"));
    Path debLogs = Files.createDirectories(temp.resolve("deb-logs"));
    long dm1 = Instant.parse("2027-03-20T16:00:00Z").toEpochMilli();
    AtomicLong debClock = new AtomicLong(dm1);
    RobotSafetyLockout debLockout = new RobotSafetyLockout();
    MultiMicAudioRecorder.PcmCaptureFactory liveMic =
        fmt ->
            new MultiMicAudioRecorder.PcmCapturePort() {
              private int reads = 0;

              @Override
              public int read(byte[] buffer, int offset, int length) {
                if (reads++ < 2) {
                  for (int i = 0; i < 320; i++) {
                    buffer[offset + i] = 0x11;
                  }
                  return 320;
                }
                try {
                  Thread.sleep(20L);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return -1;
                }
                return 0;
              }

              @Override
              public void close() {}
            };
    try (MultiMicAudioRecorder debAudio = new MultiMicAudioRecorder(liveMic, debClock::get)) {
      RunPullPipeline debPipe =
          new RunPullPipeline(hubDir, debState, debLockout, debAudio, debClock::get, UTC, null);
      try (TrayController debCtrl =
          new TrayController(
              server.fileOps(debLockout, debClock::get),
              deployer,
              debPipe,
              debAudio,
              debLockout,
              dsDir,
              debLogs,
              debState.resolve("fluxtray.log"),
              debClock::get,
              null,
              null)) {
        debCtrl.onNt4ConnectionChanged(true, "127.0.0.1");
        debLockout.updateState(true, true, dm1);
        debCtrl.onNt4StateUpdate(true, true, "127.0.0.1", dm1);
        Thread.sleep(60L);
        debClock.set(dm1 + 60_000L);
        debLockout.updateState(false, true, dm1 + 60_000L);
        debCtrl.onNt4StateUpdate(false, true, "127.0.0.1", dm1 + 60_000L);
        debClock.set(dm1 + 61_000L);
        debLockout.onRobotDisconnected();
        debCtrl.onNt4ConnectionChanged(false, null);
        // Re-enable off-FMS 1 s into the 15 s debrief wait.
        Thread.sleep(50L);
        debClock.set(dm1 + 62_000L);
        debCtrl.onNt4ConnectionChanged(true, "127.0.0.1");
        debLockout.updateState(true, false, dm1 + 62_000L);
        debCtrl.onNt4StateUpdate(true, false, "127.0.0.1", dm1 + 62_000L);
        debCtrl.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertEquals(
            1, debCtrl.pendingFmsRunCount(), "FMS match still saved after re-enable in debrief");
        assertTrue(debAudio.isRecording(), "New pit run's live audio recording stays active");
        assertEquals(
            dm1 + 62_000L,
            debAudio.enableStartEpochMs(),
            "Active recording belongs to the new pit run");
        List<FmsPitSync.PendingRun> saved =
            FmsPitSync.discoverPendingRuns(UTC, debPipe.pendingFmsDir());
        assertEquals(1, saved.size(), "One pending FMS bundle saved");
        assertTrue(
            Files.size(saved.get(0).runDir().resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME)) > 44L,
            "Saved FMS bundle kept its own spooled audio (> 44 B)");
      }
    }
  }

  private static void seedLogWithMtime(MockRobotServer server, String prefix, long mtimeMs)
      throws IOException {
    Path logs = Files.createDirectories(server.rootDir().resolve("logs"));
    Path wpi = logs.resolve("akit_" + prefix + ".wpilog");
    Path hoot = logs.resolve("Drivetrain_" + prefix + ".hoot");
    Files.writeString(wpi, "WPILOG_" + prefix, StandardCharsets.UTF_8);
    Files.writeString(hoot, "HOOT_" + prefix, StandardCharsets.UTF_8);
    FileTime ft = FileTime.fromMillis(mtimeMs);
    Files.setLastModifiedTime(wpi, ft);
    Files.setLastModifiedTime(hoot, ft);
  }

  private static Set<String> listZipEntries(Path zipPath) throws IOException {
    Set<String> entries = new TreeSet<>();
    try (ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
      var en = zf.entries();
      while (en.hasMoreElements()) {
        ZipEntry ze = en.nextElement();
        entries.add(ze.getName());
      }
    }
    return entries;
  }

  private static void restoreProp(String key, String value) {
    if (value != null) {
      System.setProperty(key, value);
    } else {
      System.clearProperty(key);
    }
  }
}
