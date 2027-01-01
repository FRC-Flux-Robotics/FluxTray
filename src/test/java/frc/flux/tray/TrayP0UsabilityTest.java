package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.configShaOf;
import static frc.flux.tray.FluxTrayTest.createSampleFluxFigConfigs;
import static frc.flux.tray.FluxTrayTest.createTempDir;
import static frc.flux.tray.FluxTrayTest.readJarMarker;
import static frc.flux.tray.FluxTrayTest.writeMinimalJar;

import frc.flux.tray.AttemptJournal.AttemptHandle;
import frc.flux.tray.AttemptJournal.AttemptKind;
import frc.flux.tray.AttemptJournal.AttemptRecord;
import frc.flux.tray.AttemptJournal.AttemptResult;
import frc.flux.tray.DriveWatcher.ActionType;
import frc.flux.tray.DriveWatcher.ApplyMode;
import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.DriveWatcher.StagedChange;
import frc.flux.tray.ProblemReportStore.DeliveryState;
import frc.flux.tray.ProblemReportStore.ProblemReport;
import frc.flux.tray.ProblemReportStore.ReportContext;
import frc.flux.tray.ProblemReportStore.ReportPreview;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.FmsSyncResult;
import frc.flux.tray.RunReceiptStore.ArtifactState;
import frc.flux.tray.RunReceiptStore.RunReceipt;
import frc.flux.tray.TrayController.CapturePhase;
import frc.flux.tray.TrayController.LiveStatusSnapshot;
import frc.flux.tray.TrayController.TrayStatus;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.sound.sampled.TargetDataLine;

/** Headless verification for M6.4 usability P0 contracts ({@code TRAY-UX-01}–{@code 05}). */
final class TrayP0UsabilityTest {

  private static final ZoneId UTC = ZoneId.of("UTC");

  private TrayP0UsabilityTest() {}

  static void testAttemptJournalLifecycleSanitizationCrashRecoveryAndFullDisk() throws Exception {
    Path temp = createTempDir("fluxtray-ux01-");
    Path stateDir = temp.resolve("state");
    AtomicLong clock = new AtomicLong(Instant.parse("2027-01-05T14:00:00Z").toEpochMilli());
    List<String> notes = new CopyOnWriteArrayList<>();
    NotificationSink sink = (lvl, title, msg) -> notes.add(lvl + "|" + title + "|" + msg);

    AttemptJournal journal =
        new AttemptJournal(
            stateDir,
            clock::get,
            sink,
            "v2027.1.0",
            LocalFileSupport.DEFAULT_WRITER,
            (pid, start) -> pid == 4242L && start == 1_000_000L,
            4242L,
            1_000_000L);

    AttemptHandle h1 =
        journal.startAttempt(
            AttemptKind.INITIALIZE, "CHASSIS_3", "roborio-2026", "STABLE_v1", "Init start");
    assertTrue(Files.isRegularFile(h1.attemptDir().resolve("attempt.json")), "attempt.json saved");
    assertTrue(Files.isRegularFile(h1.attemptDir().resolve("events.log")), "events.log saved");
    assertTrue(Files.isRegularFile(h1.reportFile()), "report.txt saved");
    h1.setObservedRobot("CHASSIS_3");
    h1.setObservedVersion("STABLE_v1 git=11111111");
    clock.addAndGet(500L);
    h1.recordPhase("ssh", "\u001B[32mChecking\u001B[0m key");
    h1.recordOutput("password: hunter2");
    h1.recordOutput("Enter passphrase for key '/home/alice/.ssh/id_ed25519':");
    h1.recordOutput("-----BEGIN OPENSSH PRIVATE KEY-----");
    h1.recordOutput("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockKeyBlobForRedactionTest user@host");
    h1.recordOutput("Authorization: Bearer abcdef1234567890xyz");
    h1.recordOutput("token=supersecret123 ok");
    h1.recordOutput("ghp_1234567890abcdef123456");
    h1.finish(AttemptResult.SUCCESS, "0", "Initialized cleanly");

    String report1 = Files.readString(h1.reportFile(), StandardCharsets.UTF_8);
    String events1 =
        Files.readString(h1.attemptDir().resolve("events.log"), StandardCharsets.UTF_8);
    for (String leaked :
        List.of(
            "hunter2",
            "supersecret123",
            "ghp_1234567890abcdef123456",
            "abcdef1234567890xyz",
            "AAAAC3NzaC1lZDI1NTE5",
            "\u001B[32m")) {
      assertTrue(!report1.contains(leaked), "report.txt redacted " + leaked);
      assertTrue(!events1.contains(leaked), "events.log redacted " + leaked);
    }
    String multiKey =
        LocalFileSupport.sanitizeText(
            "before\n-----BEGIN RSA PRIVATE KEY-----\nPRIVATE_KEY_BODY_LINE\n"
                + "-----END RSA PRIVATE KEY-----\nafter");
    assertTrue(
        !multiKey.contains("PRIVATE_KEY_BODY_LINE")
            && multiKey.contains("[REDACTED_KEY_BLOCK]")
            && multiKey.contains("after"),
        "sanitizeText strips private key blocks cleanly");

    // Refuses mutations after terminal state and updates lastVerifiedChange only on real changes.
    String verifiedBefore = journal.readLastVerifiedChange();
    assertTrue(verifiedBefore.contains("CHASSIS_3"), "lastVerifiedChange updated on INITIALIZE");
    h1.recordPhase("late", "should be ignored");
    h1.finish(AttemptResult.FAILED, "9", "should be ignored");
    assertEquals(
        AttemptResult.SUCCESS,
        journal.readAttempt(h1.attemptDir()).orElseThrow().result(),
        "Terminal attempt stays SUCCESS");

    AttemptHandle noopCheck =
        journal.startAttempt(AttemptKind.APP_UPDATE, "laptop", "roborio-2026", "", "Check");
    assertTrue(!noopCheck.attemptDir().equals(h1.attemptDir()), "Never reuses attempt folder");
    noopCheck.finish(AttemptResult.SUCCESS, "0", "Already up to date", false);
    assertEquals(
        verifiedBefore,
        journal.readLastVerifiedChange(),
        "No-op update check must not overwrite lastVerifiedChange");

    // Simulate mid-step crashes: dead PID + reused PID with old start time, plus one live attempt.
    AttemptHandle live =
        journal.startAttempt(AttemptKind.LOG_PULL, "CHASSIS_3", "roborio-2026", "", "Live");
    AttemptJournal deadProcJournal =
        new AttemptJournal(
            stateDir,
            clock::get,
            sink,
            "v2027.1.0",
            LocalFileSupport.DEFAULT_WRITER,
            (pid, start) -> false,
            999_999L,
            500_000L);
    AttemptHandle deadCrash =
        deadProcJournal.startAttempt(
            AttemptKind.ROBOT_DEPLOY, "CHASSIS_3", "roborio-2026", "V2", "Uploading");
    AttemptJournal reusedPidJournal =
        new AttemptJournal(
            stateDir,
            clock::get,
            sink,
            "v2027.1.0",
            LocalFileSupport.DEFAULT_WRITER,
            (pid, start) -> pid == 4242L && start == 1_000_000L,
            4242L,
            250_000L);
    AttemptHandle reusedCrash =
        reusedPidJournal.startAttempt(
            AttemptKind.CONFIG_CHANGE, "CHASSIS_3", "roborio-2026", "cfg", "Pushing");

    List<AttemptRecord> terminalEvents = new CopyOnWriteArrayList<>();
    journal.setTerminalListener(terminalEvents::add);
    clock.addAndGet(2_000L);
    List<AttemptRecord> recovered = journal.reconcileInterruptedOnStartup();
    assertEquals(2, recovered.size(), "Both dead-PID and reused-PID crashes marked INTERRUPTED");
    assertEquals(2, terminalEvents.size(), "Terminal listener fired for both recovered crashes");
    assertEquals(
        AttemptResult.INTERRUPTED,
        journal.readAttempt(deadCrash.attemptDir()).orElseThrow().result(),
        "Dead-PID attempt marked INTERRUPTED");
    assertTrue(
        Files.readString(deadCrash.reportFile(), StandardCharsets.UTF_8).contains("INTERRUPTED"),
        "Dead-PID report.txt readable outside FluxTray with INTERRUPTED");
    assertEquals(
        AttemptResult.INTERRUPTED,
        journal.readAttempt(reusedCrash.attemptDir()).orElseThrow().result(),
        "Reused-PID attempt with older start time marked INTERRUPTED");
    assertEquals(
        AttemptResult.IN_PROGRESS,
        journal.readAttempt(live.attemptDir()).orElseThrow().result(),
        "Live attempt with matching PID and start time stays IN_PROGRESS");
    live.finish(AttemptResult.SUCCESS, "0", "Done");

    // Full disk emits "Report not saved" + alternate destination.
    notes.clear();
    LocalFileSupport.WritePort fullDisk =
        new LocalFileSupport.WritePort() {
          @Override
          public void writeStringAtomic(Path target, String content, boolean fsync)
              throws IOException {
            throw new IOException("No space left on device");
          }

          @Override
          public void appendLine(Path target, String line, boolean fsync) throws IOException {
            throw new IOException("No space left on device");
          }

          @Override
          public void createDirectories(Path dir) throws IOException {
            throw new IOException("No space left on device");
          }
        };
    AttemptJournal fullJournal =
        new AttemptJournal(stateDir, clock::get, sink, "v2027.1.0", fullDisk, null, 1L, 1L);
    AttemptHandle failedSave =
        fullJournal.startAttempt(AttemptKind.LOG_PULL, "CHASSIS_3", "roborio-2026", "", "Pull");
    assertTrue(!failedSave.saveStatus().saved(), "Full disk records saved=false");
    assertTrue(
        failedSave.saveStatus().warning().contains("Report not saved")
            && !failedSave.saveStatus().alternateDestination().isBlank(),
        "Full disk warning names 'Report not saved' and alternate destination");
    assertTrue(
        notes.stream().anyMatch(n -> n.contains("ERROR|Report not saved|")),
        "Full disk emits ERROR notification");

    // Pre-startup PowerShell script keeps attempt journal contract and PS 5.1 compatibility.
    String ps1 = Files.readString(Path.of("scripts/setup-ct-laptop.ps1"), StandardCharsets.UTF_8);
    assertTrue(ps1.contains("LAPTOP_SETUP"), "setup-ct-laptop.ps1 writes LAPTOP_SETUP attempt");
    assertTrue(
        ps1.contains("Reconcile-InterruptedSetupAttempts"),
        "setup-ct-laptop.ps1 reconciles INTERRUPTED attempts");
    assertTrue(ps1.contains("processStartEpochMs"), "setup-ct-laptop.ps1 records start epoch");
    assertTrue(ps1.contains("Report not saved"), "setup-ct-laptop.ps1 reports full-disk failure");
    assertTrue(ps1.contains("$([char]27)"), "setup-ct-laptop.ps1 uses PS 5.1-safe ESC char");
    assertTrue(!ps1.contains("`e["), "setup-ct-laptop.ps1 avoids PS 7-only `e escape");
    assertTrue(
        !ps1.contains("UTF8Encoding]::new"),
        "setup-ct-laptop.ps1 avoids ::new ctor for PS 5.1 compatibility");
    assertTrue(
        !ps1.contains("= 0L") && ps1.contains("[long]0"),
        "setup-ct-laptop.ps1 avoids PS 7 numeric L suffix");
  }

  static void testProblemReportStoreSanitizationQueueCopyVerifyDedupAndUsb() throws Exception {
    Path temp = createTempDir("fluxtray-ux02-");
    Path stateDir = temp.resolve("state");
    Path codeDir = Files.createDirectories(temp.resolve("hub/code"));
    Path offlineMount = temp.resolve("offline-drive");
    Path teamReportsDir = offlineMount.resolve("problem-reports");
    Path usbDir = Files.createDirectories(temp.resolve("usb"));
    AtomicLong clock = new AtomicLong(Instant.parse("2027-01-05T15:00:12Z").toEpochMilli());

    AttemptJournal journal = new AttemptJournal(stateDir, clock::get, null, "v2027.1.0");
    AttemptHandle okH =
        journal.startAttempt(AttemptKind.ROBOT_DEPLOY, "CHASSIS_3", "roborio-2026", "V1", "Deploy");
    AttemptRecord okRec = okH.finish(AttemptResult.SUCCESS, "0", "Verified V1");
    AttemptHandle failH =
        journal.startAttempt(AttemptKind.ROBOT_DEPLOY, "CHASSIS_3", "roborio-2026", "V2", "Deploy");
    AttemptRecord failRec = failH.finish(AttemptResult.FAILED, "1", "SSH timeout");

    ProblemReportStore store =
        new ProblemReportStore(stateDir, clock::get, null, "/opt/users/alice", "PIT-LAPTOP-9");

    ReportContext ctx =
        new ReportContext(
            "CHASSIS_3",
            "Connected · Disabled",
            clock.get() - 12_000L,
            "V1 [STABLE] git=11111111",
            "01_crawl_1p5mps",
            journal.readLastVerifiedChange(),
            List.of("run_1: Robot logs (MISSING)"),
            journal.listRecentAttempts(10));

    // Auto-saves failure once (deduped) and ignores SUCCESS.
    assertTrue(store.autoSaveFailure(okRec, ctx).isEmpty(), "SUCCESS is not auto-saved");
    ProblemReport auto1 = store.autoSaveFailure(failRec, ctx).orElseThrow();
    ProblemReport auto2 = store.autoSaveFailure(failRec, ctx).orElseThrow();
    assertEquals(auto1.incidentId(), auto2.incidentId(), "Auto-save deduplicated per attempt");
    assertEquals(DeliveryState.LOCAL, auto1.deliveryState(), "Auto-saved report starts LOCAL");
    assertEquals(1, store.listReports().size(), "Exactly 1 auto-saved report persisted");

    // Preview includes required fields and strips private paths, hostname, keys, and tokens.
    String sensitiveNote =
        "Saw issue on PIT-LAPTOP-9 from /opt/users/alice/doc and C:\\Users\\Alice\\file and"
            + " /home/bob/notes with token=secret999 ghp_9876543210abcdef123456\n"
            + "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockShareBlob\n"
            + "-----BEGIN PRIVATE KEY-----\nSECRET_KEY_MATERIAL\n-----END PRIVATE KEY-----";
    ReportPreview preview =
        store.buildPreview(List.of("Disconnected or lagged"), sensitiveNote, ctx, clock.get());
    assertTrue(preview.summaryText().contains("last contact 12 s ago"), "Preview shows status age");
    assertTrue(preview.summaryText().contains("Verified V1"), "Preview shows last verified change");
    assertTrue(preview.summaryText().contains("Robot logs (MISSING)"), "Preview shows missing");
    assertTrue(preview.summaryText().contains("SSH timeout"), "Preview shows recent attempts");
    assertTrue(preview.summaryText().contains("Disconnected or lagged"), "Preview shows symptoms");
    for (String leaked :
        List.of(
            "PIT-LAPTOP-9",
            "/opt/users/alice",
            "C:\\Users\\Alice",
            "/home/bob",
            "secret999",
            "ghp_9876543210abcdef123456",
            "AAAAC3NzaC1lZDI1NTE5",
            "SECRET_KEY_MATERIAL")) {
      assertTrue(!preview.summaryText().contains(leaked), "Preview redacted " + leaked);
    }

    // Attachments exclude audio/video by default and sanitize text files.
    Path extraTxt = temp.resolve("notes.txt");
    Files.writeString(extraTxt, "host=PIT-LAPTOP-9 password=topsecret", StandardCharsets.UTF_8);
    Path extraWav = temp.resolve("mentor-audio.wav");
    Files.writeString(extraWav, "RIFF", StandardCharsets.UTF_8);
    Path extraMp4 = temp.resolve("clip.mp4");
    Files.writeString(extraMp4, "MP4", StandardCharsets.UTF_8);

    ProblemReport queued =
        store.createReport(
            List.of("Disconnected or lagged"),
            sensitiveNote,
            ctx,
            true,
            List.of(extraTxt, extraWav, extraMp4));
    assertEquals(DeliveryState.QUEUED, queued.deliveryState(), "Created as QUEUED");
    Set<String> zipEntries = listZipEntries(queued.localZip());
    assertTrue(
        zipEntries.stream().noneMatch(e -> e.endsWith(".wav") || e.endsWith(".mp4")),
        "Audio/video excluded from problem report ZIP");
    assertTrue(
        zipEntries.stream().anyMatch(e -> e.endsWith("attachments/notes.txt")),
        "Sanitized text attachment included");
    try (ZipFile zf = new ZipFile(queued.localZip().toFile(), StandardCharsets.UTF_8)) {
      String txtInZip =
          new String(
              zf.getInputStream(zf.getEntry(queued.incidentId() + "/attachments/notes.txt"))
                  .readAllBytes(),
              StandardCharsets.UTF_8);
      assertTrue(
          !txtInZip.contains("topsecret") && !txtInZip.contains("PIT-LAPTOP-9"),
          "Text attachment sanitized inside ZIP");
    }

    // Must reject team folder inside code/.
    boolean rejectedResolve = false;
    try {
      ProblemReportStore.resolveSafeTeamReportsDir(codeDir, null, codeDir);
    } catch (IllegalArgumentException expected) {
      rejectedResolve = true;
    }
    assertTrue(rejectedResolve, "resolveSafeTeamReportsDir rejects code/ inbox");
    boolean rejectedFlush = false;
    try {
      store.flushQueued(codeDir.resolve("problem-reports"), codeDir);
    } catch (IllegalArgumentException expected) {
      rejectedFlush = true;
    }
    assertTrue(rejectedFlush, "flushQueued rejects folder inside code/");

    // Offline mount keeps report QUEUED with pendingDelivery hint intact.
    assertTrue(
        store.flushQueued(teamReportsDir, codeDir).isEmpty(), "Offline flush delivers nothing");
    assertTrue(store.hasPendingDelivery(), "Pending delivery hint stays true while offline");
    assertEquals(
        DeliveryState.QUEUED,
        store.readReport(queued.reportDir()).orElseThrow().deliveryState(),
        "Report stays QUEUED while team mount is offline");

    // Mount comes online: observe COPIED before VERIFIED via deliverOne hook, then verify 1 copy.
    Files.createDirectories(offlineMount);
    AtomicReference<DeliveryState> midState = new AtomicReference<>();
    ProblemReport delivered =
        store.deliverOne(
            queued,
            teamReportsDir,
            () ->
                midState.set(
                    store
                        .readReport(queued.reportDir())
                        .map(ProblemReport::deliveryState)
                        .orElse(null)));
    assertEquals(DeliveryState.COPIED, midState.get(), "Observed COPIED state before VERIFIED");
    assertEquals(DeliveryState.VERIFIED, delivered.deliveryState(), "Ended in VERIFIED state");
    assertTrue(
        store.flushQueued(teamReportsDir, codeDir).isEmpty(),
        "Second flush after VERIFIED is a no-op");
    assertTrue(!store.hasPendingDelivery(), "Pending hint clears when nothing queued remains");
    try (Stream<Path> s = Files.list(teamReportsDir)) {
      List<Path> files = s.toList();
      assertEquals(1, files.size(), "Strictly 1 ZIP copy per incident");
      assertEquals(queued.zipFileName(), files.get(0).getFileName().toString(), "Exact ZIP name");
    }

    // Transient I/O failure keeps report QUEUED (not permanent FAILED) and retries after backoff.
    Path flakyTarget = offlineMount.resolve("flaky-reports");
    Files.writeString(flakyTarget, "blocking-file", StandardCharsets.UTF_8);
    ProblemReport queued2 =
        store.createReport(List.of("Other"), "transient test", ctx, true, List.of());
    List<ProblemReport> deferred = store.flushQueued(flakyTarget, codeDir);
    assertEquals(1, deferred.size(), "Attempted transient delivery");
    assertEquals(
        DeliveryState.QUEUED,
        deferred.get(0).deliveryState(),
        "Transient IOException keeps report QUEUED for retry");
    assertTrue(store.hasPendingDelivery(), "Pending hint stays true after transient IOException");
    Files.delete(flakyTarget);
    assertTrue(
        store.flushQueued(flakyTarget, codeDir).isEmpty(), "Respects retry backoff before 2 s");
    clock.addAndGet(3_000L);
    List<ProblemReport> retried = store.flushQueued(flakyTarget, codeDir);
    assertEquals(1, retried.size(), "Retries once backoff expires");
    assertEquals(
        DeliveryState.VERIFIED,
        retried.get(0).deliveryState(),
        "Delivered and verified on retry after transient IOException");
    assertEquals(
        queued2.incidentId(), retried.get(0).incidentId(), "Same incident delivered on retry");

    // USB ZIP fallback exports a verified copy matching SHA-256.
    Path usbZip = store.exportToUsbZip(auto1.incidentId(), usbDir);
    assertTrue(Files.isRegularFile(usbZip), "USB ZIP exported");
    assertEquals(
        auto1.localZipSha256(), LocalFileSupport.sha256Hex(usbZip), "USB ZIP SHA-256 matches");
  }

  static void testTruthfulStatusLabelsDebriefAndPersistentDisconnectReceipt() throws Exception {
    assertEquals("Connected · Disabled", TrayStatus.READY.label(), "Green label is truthful");
    for (TrayStatus st : TrayStatus.values()) {
      assertTrue(
          !st.label().contains("Ready"),
          "No TrayStatus label may claim Ready (found: " + st.label() + ")");
    }
    assertTrue(
        !FluxTrayCli.usageText().contains("=Ready")
            && FluxTrayCli.usageText().contains("Connected · Disabled"),
        "CLI usage text uses Connected · Disabled");

    Path temp = createTempDir("fluxtray-ux03-");
    Path hubDir = temp.resolve("hub");
    Path logsDir = Files.createDirectories(hubDir.resolve("logs"));
    Path stateDir = temp.resolve("state");
    Path dsDir = Files.createDirectories(temp.resolve("ds"));
    AtomicLong clock = new AtomicLong(Instant.parse("2027-01-05T16:00:00Z").toEpochMilli());

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setClock(clock::get);
    server.setRobotStateFile(false, false, "FUEL");
    server.seedSimulatedMatchLogs("2027-01-05_15-59-00", "FUEL", "a1b2c3d4");

    AtomicBoolean failSecondGet = new AtomicBoolean(true);
    AtomicInteger getCalls = new AtomicInteger(0);
    RobotTransport flaky =
        new DelegatingRobotTransport(server) {
          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (failSecondGet.get() && getCalls.incrementAndGet() == 2) {
              throw new IOException("Simulated mid-pull SSH disconnect");
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }
        };
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = new RobotFileOps(flaky, lockout, clock::get, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "ds-laptop", clock::get);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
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
              null,
              null)) {
        ctrl.setStaleContactMs(2_000L);
        assertEquals(TrayStatus.DISCONNECTED, ctrl.currentStatus(), "Starts disconnected");
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());
        assertEquals(TrayStatus.READY, ctrl.currentStatus(), "Fresh disabled = READY");
        ctrl.onNt4StateUpdate(true, false, "127.0.0.1", clock.get());
        assertEquals(TrayStatus.ENABLED, ctrl.currentStatus(), "Enabled distinguished");
        ctrl.onNt4StateUpdate(false, true, "127.0.0.1", clock.get());
        assertEquals(TrayStatus.FMS_CONNECTED, ctrl.currentStatus(), "FMS distinguished");
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());
        clock.addAndGet(2_500L);
        assertEquals(TrayStatus.STALE, ctrl.currentStatus(), "Stale contact distinguished");
        LiveStatusSnapshot staleSnap = ctrl.liveStatusSnapshot(clock.get());
        assertTrue(staleSnap.stale() && staleSnap.lastContactAgeMs() == 2_500L, "Age tracked");

        // NT4 activity (e.g. WebSocket ping/pong) keeps healthy Disabled robot READY, and tick()
        // emits STALE on silence so tray icon and Robot window stay aligned.
        List<TrayStatus> livenessEvents = new CopyOnWriteArrayList<>();
        try (TrayController liveCtrl =
            new TrayController(
                robot,
                deployer,
                pipeline,
                audio,
                lockout,
                dsDir,
                logsDir,
                null,
                clock::get,
                null,
                (st, host) -> livenessEvents.add(st))) {
          liveCtrl.setStaleContactMs(2_000L);
          liveCtrl.onNt4ConnectionChanged(true, "127.0.0.1");
          liveCtrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());
          for (int i = 0; i < 4; i++) {
            clock.addAndGet(1_500L);
            liveCtrl.onNt4Activity(clock.get());
            liveCtrl.tick(clock.get());
            assertEquals(
                TrayStatus.READY, liveCtrl.currentStatus(), "Pong keeps disabled robot READY");
          }
          livenessEvents.clear();
          clock.addAndGet(2_500L);
          liveCtrl.tick(clock.get());
          assertTrue(
              livenessEvents.contains(TrayStatus.STALE),
              "tick() emits STALE transition to statusSink: " + livenessEvents);
          livenessEvents.clear();
          liveCtrl.onNt4Activity(clock.get());
          assertTrue(
              livenessEvents.contains(TrayStatus.READY),
              "onNt4Activity emits READY recovery from STALE: " + livenessEvents);
        }

        // Mid-pull disconnect records a persistent incomplete receipt.
        ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
        List<RunReceipt> attn = ctrl.receiptStore().listAttentionReceipts();
        assertEquals(1, attn.size(), "Incomplete receipt recorded after mid-pull disconnect");
        RunReceipt broken = attn.get(0);
        assertTrue(broken.robotPowerNeeded(), "Missing robot logs mark robotPowerNeeded=true");
        assertTrue(!broken.retryWhen().isBlank(), "retryWhen guidance populated");
        assertTrue(
            broken.robotLogs().state() == ArtifactState.MISSING
                || broken.robotLogs().state() == ArtifactState.FAILED,
            "robotLogs flagged: " + broken.robotLogs());
        assertEquals(ArtifactState.MISSING, broken.archive().state(), "archive marked MISSING");
        assertEquals(ArtifactState.MISSING, broken.upload().state(), "upload marked MISSING");
        assertEquals(
            CapturePhase.ATTENTION_NEEDED,
            ctrl.liveStatusSnapshot(clock.get()).capturePhase(),
            "Snapshot shows ATTENTION_NEEDED");

        // Survives reconnect AND a subsequent successful manual pull.
        ctrl.onNt4ConnectionChanged(false, null);
        ctrl.onNt4ConnectionChanged(true, "127.0.0.1");
        clock.addAndGet(1_000L);
        ctrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());
        failSecondGet.set(false);
        ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
        assertEquals(
            1,
            ctrl.receiptStore().listAttentionReceipts().size(),
            "Prior incomplete receipt remains visible after reconnect and later success");
        RunReceipt latest = ctrl.receiptStore().latestReceipt().orElseThrow();
        assertEquals(ArtifactState.VERIFIED, latest.archive().state(), "Later archive verified");
        assertEquals(ArtifactState.SKIPPED, latest.audio().state(), "No mic marked SKIPPED");
      }

      // Survives fresh TrayController instance (app restart).
      try (TrayController restarted =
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
              null,
              null)) {
        List<RunReceipt> persisted = restarted.receiptStore().listAttentionReceipts();
        assertEquals(1, persisted.size(), "Incomplete receipt survives controller restart");
        restarted.receiptStore().acknowledge(persisted.get(0).receiptId());
        assertEquals(
            0,
            restarted.receiptStore().listAttentionReceipts().size(),
            "Acknowledge clears attention receipt");
      }
    }

    // Debrief countdown phase is surfaced while post-disable audio window is open.
    MultiMicAudioRecorder.PcmCaptureFactory mic =
        fmt ->
            new MultiMicAudioRecorder.PcmCapturePort() {
              @Override
              public int read(byte[] buffer, int offset, int length) {
                try {
                  Thread.sleep(15L);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return -1;
                }
                return 0;
              }

              @Override
              public void close() {}
            };
    try (MultiMicAudioRecorder liveAudio = new MultiMicAudioRecorder(mic, clock::get)) {
      RunPullPipeline p2 =
          new RunPullPipeline(
              hubDir, temp.resolve("state2"), lockout, liveAudio, clock::get, UTC, null);
      try (TrayController c2 =
          new TrayController(
              robot,
              deployer,
              p2,
              liveAudio,
              lockout,
              dsDir,
              logsDir,
              null,
              clock::get,
              null,
              null)) {
        liveAudio.onRobotStateChanged(true, clock.get());
        clock.addAndGet(5_000L);
        liveAudio.onRobotStateChanged(false, clock.get());
        clock.addAndGet(2_000L);
        LiveStatusSnapshot debSnap = c2.liveStatusSnapshot(clock.get());
        assertEquals(
            CapturePhase.DEBRIEF_COUNTDOWN,
            debSnap.capturePhase(),
            "Snapshot surfaces DEBRIEF_COUNTDOWN");
        assertTrue(debSnap.debriefRemainingMs() > 0L, "Debrief remaining ms > 0");
      }
    }
  }

  static void testDriveWatcherStagedDefaultPartialEmptyBackupHoldAndPostRestartVerify()
      throws Exception {
    Path temp = createTempDir("fluxtray-ux04-");
    Path codeDir = Files.createDirectories(temp.resolve("drive/code"));
    Path logsDir = Files.createDirectories(temp.resolve("drive/logs"));
    Path dsDir = Files.createDirectories(temp.resolve("ds"));
    Path stateDir = temp.resolve("state");
    AtomicLong clock = new AtomicLong(Instant.parse("2027-01-05T17:00:00Z").toEpochMilli());

    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    server.setRobotIdentityFile("FUEL");
    server.setClock(clock::get);
    server.setRobotStateFile(false, false, "FUEL");

    AtomicBoolean failPrev1Backup = new AtomicBoolean(false);
    AtomicBoolean dropAfterRestart = new AtomicBoolean(false);
    AtomicInteger dropThreshold = new AtomicInteger(Integer.MAX_VALUE);
    RobotTransport faultTransport =
        new DelegatingRobotTransport(server) {
          private boolean dropped() {
            return dropAfterRestart.get() && server.restartCount() >= dropThreshold.get();
          }

          @Override
          public boolean isReachable() {
            return !dropped() && super.isReachable();
          }

          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (dropped()) {
              throw new IOException("Lost contact after restart");
            }
            if (failPrev1Backup.get()
                && remoteCommand != null
                && remoteCommand.contains("cp ")
                && remoteCommand.contains("prev_1.jar")) {
              throw new IOException("Simulated backup write failure");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }

          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (dropped()) {
              throw new IOException("Lost contact after restart");
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = new RobotFileOps(faultTransport, lockout, clock::get, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "ds-laptop", clock::get);
    List<String> notes = new CopyOnWriteArrayList<>();
    NotificationSink sink = (lvl, title, msg) -> notes.add(lvl + "|" + title + "|" + msg);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String sha = configShaOf(cfg);
    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "11111111", false, sha, "mentor"),
            writeMinimalJar(temp.resolve("v1.jar"), "V1"),
            cfg);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(temp.resolve("hub"), stateDir, lockout, audio, clock::get, UTC, sink);
      AttemptJournal journal = new AttemptJournal(stateDir, clock::get, sink, "v2027.1.0");
      DriveWatcher dw =
          new DriveWatcher(
              codeDir, logsDir, dsDir, robot, deployer, pipeline, lockout, sink, stateDir, 25_000L,
              null);
      dw.setAttemptJournal(journal);
      dw.setVerificationTimings(120L, 20L);
      assertEquals(ApplyMode.STAGE_CONFIRM, dw.applyMode(), "Defaults to STAGE_CONFIRM");

      // Partial sync markers block staging entirely.
      for (String marker : List.of("sync.part", "pkg.crdownload", "tmp.tmp", "x.gdownload")) {
        Path m = codeDir.resolve(marker);
        Files.writeString(m, "partial", StandardCharsets.UTF_8);
        assertEquals(ActionType.NONE, dw.pollOnce(clock.get()).action(), "Blocked by " + marker);
        assertTrue(dw.stagedChange() == null, "Nothing staged while " + marker + " exists");
        Files.delete(m);
      }

      // 2 stable polls stage the drop with zero robot writes.
      assertEquals(ActionType.NONE, dw.pollOnce(clock.get()).action(), "Poll 1 stabilizes");
      PollOutcome staged = dw.pollOnce(clock.addAndGet(1_000L));
      assertEquals(ActionType.STAGED_FOR_CONFIRMATION, staged.action(), "Staged for confirm");
      assertEquals(0, server.restartCount(), "Zero robot writes before confirmation");
      StagedChange sc = dw.stagedChange();
      assertTrue(sc != null, "stagedChange populated");
      String preview = sc.formatPreview();
      for (String required :
          List.of(
              "Target",
              "Source",
              "Changes",
              "Restart effect",
              "Pending logs",
              "Rollback",
              "Pause / resume")) {
        assertTrue(preview.contains(required), "Preview includes " + required);
      }

      // Partial sync marker appearing mid-stage clears stagedChange immediately on pollOnce.
      Path midPart = codeDir.resolve("mid-sync.part");
      Files.writeString(midPart, "x", StandardCharsets.UTF_8);
      assertEquals(ActionType.NONE, dw.pollOnce(clock.addAndGet(500L)).action(), "Mid partial");
      assertTrue(dw.stagedChange() == null, "Stale staged preview cleared on partial sync");
      Files.delete(midPart);
      dw.pollOnce(clock.addAndGet(500L));
      dw.pollOnce(clock.addAndGet(500L));
      sc = dw.stagedChange();
      assertTrue(sc != null, "Re-staged once partial marker disappeared");

      // Stale hash is rejected; partial marker during confirm is rejected.
      assertEquals(
          ActionType.NONE,
          dw.confirmAndApplyStaged("wrong-hash", clock.get()).action(),
          "Stale hash rejected");
      Path latePart = codeDir.resolve("in-flight.part");
      Files.writeString(latePart, "x", StandardCharsets.UTF_8);
      assertEquals(
          ActionType.NONE,
          dw.confirmAndApplyStaged(sc.contentHash(), clock.get()).action(),
          "Partial marker blocks confirmation");
      Files.delete(latePart);

      // Re-stage, dismiss, confirm dismissed stays idle, then apply a matching staged hash.
      dw.pollOnce(clock.addAndGet(1_000L));
      dw.pollOnce(clock.addAndGet(1_000L));
      String hash = dw.stagedChange().contentHash();
      dw.dismissStagedChange(hash);
      assertEquals(ActionType.NONE, dw.pollOnce(clock.addAndGet(1_000L)).action(), "Dismissed");

      DriveWatcher dw2 =
          new DriveWatcher(
              codeDir, logsDir, dsDir, robot, deployer, pipeline, lockout, sink, stateDir, 25_000L,
              null);
      dw2.setAttemptJournal(journal);
      dw2.setVerificationTimings(120L, 20L);
      dw2.pollOnce(clock.addAndGet(1_000L));
      dw2.pollOnce(clock.addAndGet(1_000L));
      PollOutcome applied =
          dw2.confirmAndApplyStaged(dw2.stagedChange().contentHash(), clock.addAndGet(1_000L));
      assertEquals(ActionType.DEPLOYED_PACKAGE, applied.action(), "Confirmed apply succeeded");
      assertEquals(1, server.restartCount(), "Restarted once");
      assertEquals(
          "V1", readJarMarker(server.rootDir().resolve("Flux-RoboRIO-2027.jar")), "V1 active");
      assertTrue(
          journal.listRecentAttempts(1).get(0).observedVersion().contains("STABLE_v1"),
          "AttemptJournal recorded observedVersion");

      // Backup failure inside rotateRollbackRing holds V2 and leaves V1 intact.
      Files.delete(pkgV1);
      Path pkgV2 =
          PackageDeployer.createFluxPkgZip(
              codeDir.resolve("EXP_v2_roborio-2026_fluxpkg.zip"),
              new PackageManifest(
                  "EXP_v2", "roborio-2026", "EXPERIMENTAL", "22222222", true, sha, "mentor"),
              writeMinimalJar(temp.resolve("v2.jar"), "V2"),
              cfg);
      Files.setLastModifiedTime(pkgV2, FileTime.fromMillis(clock.addAndGet(2_000L)));
      dw2.setApplyMode(ApplyMode.SUPERVISED_AUTO);
      failPrev1Backup.set(true);
      dw2.pollOnce(clock.addAndGet(1_000L));
      PollOutcome held = dw2.pollOnce(clock.addAndGet(1_000L));
      assertEquals(ActionType.HELD_BACKUP_FAILED, held.action(), "Held on backup failure");
      assertEquals(
          "V1", readJarMarker(server.rootDir().resolve("Flux-RoboRIO-2027.jar")), "V1 untouched");
      assertEquals(1, server.restartCount(), "No restart when backup fails");
      assertEquals(AttemptResult.HELD, journal.listRecentAttempts(1).get(0).result(), "HELD");

      // Lost contact after restart yields DEPLOYED_UNVERIFIED ("Installed, not verified").
      failPrev1Backup.set(false);
      dropThreshold.set(server.restartCount() + 1);
      dropAfterRestart.set(true);
      PollOutcome unverified = dw2.pollOnce(clock.addAndGet(5_000L));
      assertEquals(ActionType.DEPLOYED_UNVERIFIED, unverified.action(), "Unverified on lost link");
      assertTrue(
          unverified.summary().startsWith("Installed, not verified"),
          "Exact unverified prefix: " + unverified.summary());
      assertEquals(
          AttemptResult.INSTALLED_NOT_VERIFIED,
          journal.listRecentAttempts(1).get(0).result(),
          "Attempt marked INSTALLED_NOT_VERIFIED");

      // Direct PostRestartVerifier check when heartbeat returns ENABLED or wrong version.
      dropAfterRestart.set(false);
      server.setRobotStateFile(true, false, "FUEL");
      assertTrue(
          !PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(
                      new PackageDeployer.DeployStamp(
                          "EXP_v2", "EXPERIMENTAL", "22222222", sha, "x", 0L),
                      "FUEL"),
                  40L,
                  10L)
              .isVerified(),
          "PostRestartVerifier rejects ENABLED heartbeat");
      server.setRobotStateFile(false, false, "FUEL");
      assertTrue(
          !PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(
                      new PackageDeployer.DeployStamp(
                          "WRONG_PKG", "EXPERIMENTAL", "22222222", sha, "x", 0L),
                      "FUEL"),
                  40L,
                  10L)
              .isVerified(),
          "PostRestartVerifier rejects mismatched package name");

      // Empty code/ never restores even in SUPERVISED_AUTO and emits 1 WARN.
      notes.clear();
      Files.delete(pkgV2);
      int restartsBeforeEmpty = server.restartCount();
      assertEquals(ActionType.NONE, dw2.pollOnce(clock.addAndGet(1_000L)).action(), "Empty poll 1");
      assertEquals(
          ActionType.NONE, dw2.pollOnce(clock.addAndGet(30_000L)).action(), "Empty poll +30s");
      assertEquals(restartsBeforeEmpty, server.restartCount(), "Never restores on empty code/");
      assertEquals(
          1L,
          notes.stream().filter(n -> n.startsWith("WARN|FluxTray Code Folder Empty|")).count(),
          "Strictly 1 empty-folder WARN");

      // PostRestartVerifier must reject dead JVM, stale heartbeat, and blank ROBOT_ID.
      server.setRobotJvmRunning(false);
      assertTrue(
          !PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(
                      new PackageDeployer.DeployStamp(
                          "EXP_v2", "EXPERIMENTAL", "22222222", sha, "x", 0L),
                      "FUEL"),
                  20L,
                  10L)
              .isVerified(),
          "PostRestartVerifier rejects dead JVM even with valid DISABLED file");
      server.setRobotJvmRunning(true);
      server.setRobotStateFile(false, false, "FUEL", clock.get() - 60_000L);
      assertTrue(
          !PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(
                      new PackageDeployer.DeployStamp(
                          "EXP_v2", "EXPERIMENTAL", "22222222", sha, "x", 0L),
                      "FUEL"),
                  20L,
                  10L)
              .isVerified(),
          "PostRestartVerifier rejects stale 60 s old heartbeat");
      server.setRobotStateRaw(
          "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
              + clock.get()
              + "\nROBOT_ID=\nPID=1234\n");
      assertTrue(
          !PostRestartVerifier.verify(
                  robot,
                  PostRestartVerifier.Expectation.forPackage(
                      new PackageDeployer.DeployStamp(
                          "EXP_v2", "EXPERIMENTAL", "22222222", sha, "x", 0L),
                      "FUEL"),
                  20L,
                  10L)
              .isVerified(),
          "PostRestartVerifier rejects blank ROBOT_ID when a known robot is expected");

      // Clean STABLE dead restart (no-boot.txt) must yield DEPLOYED_UNVERIFIED (never SUCCESS),
      // never pollute lastDeployConfigWarning, persist across relaunch, and reconcile status-only.
      server.setRobotStateFile(false, false, "FUEL");
      Path pkgV3 =
          PackageDeployer.createFluxPkgZip(
              codeDir.resolve("STABLE_v3_roborio-2026_fluxpkg.zip"),
              new PackageManifest(
                  "STABLE_v3", "roborio-2026", "STABLE", "33333333", false, sha, "mentor"),
              writeMinimalJar(temp.resolve("v3.jar"), "V3"),
              cfg);
      Files.setLastModifiedTime(pkgV3, FileTime.fromMillis(clock.addAndGet(2_000L)));
      server.setReachable(false);
      dw2.onRobotDisconnected();
      dw2.setApplyMode(ApplyMode.STAGE_CONFIRM);
      dw2.pollOnce(clock.addAndGet(1_000L));
      dw2.pollOnce(clock.addAndGet(1_000L));
      assertTrue(
          dw2.stagedChange() != null && !dw2.stagedChange().hasConfirmedTarget(),
          "Disconnected staging leaves target unconfirmed");
      int restartsBeforeBlocked = server.restartCount();
      assertEquals(
          ActionType.NONE,
          dw2.confirmAndApplyStaged(dw2.stagedChange().contentHash(), clock.get()).action(),
          "Refuses apply while target robot is unknown");
      assertEquals(restartsBeforeBlocked, server.restartCount(), "Zero restarts on unknown target");
      server.setReachable(true);
      dw2.onRobotConnected();
      dw2.pollOnce(clock.addAndGet(1_000L));
      assertTrue(
          dw2.stagedChange().hasConfirmedTarget()
              && "FUEL".equals(dw2.stagedChange().targetRobot()),
          "Reconnecting refreshes staged target robot to FUEL");
      // Kill JVM on next restart by dropping state file auto-refresh and stopping JVM.
      AtomicBoolean killJvmNextRestart = new AtomicBoolean(true);
      RobotTransport deadRestartTransport =
          (RobotTransport)
              java.lang.reflect.Proxy.newProxyInstance(
                  RobotTransport.class.getClassLoader(),
                  new Class<?>[] {RobotTransport.class},
                  (proxy, method, args) -> {
                    Object res = method.invoke(server, args);
                    if ("exec".equals(method.getName())
                        && args != null
                        && args.length > 0
                        && String.valueOf(args[0]).contains("frcKillRobot")
                        && killJvmNextRestart.compareAndSet(true, false)) {
                      server.setRobotJvmRunning(false);
                      server.setRobotStateFile(false, false, "FUEL", clock.get() - 60_000L);
                    }
                    return res;
                  });
      RobotFileOps deadOps = new RobotFileOps(deadRestartTransport, lockout, clock::get, false);
      PackageDeployer deadDeployer = new PackageDeployer(lockout, "ct-1", clock::get);
      deadDeployer.setStablePromoteVerifyTiming(40L, 10L);
      Path stateDirDead = temp.resolve("state-dead");
      DriveWatcher dwDead =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              deadOps,
              deadDeployer,
              pipeline,
              lockout,
              sink,
              stateDirDead,
              25_000L,
              null);
      dwDead.setAttemptJournal(journal);
      dwDead.setVerificationTimings(40L, 10L);
      dwDead.pollOnce(clock.addAndGet(1_000L));
      dwDead.pollOnce(clock.addAndGet(1_000L));
      assertTrue(
          dwDead.stagedChange() != null && "FUEL".equals(dwDead.stagedChange().targetRobot()),
          "Initial staging immediately resolves connected robot FUEL");
      PollOutcome deadOut =
          dwDead.confirmAndApplyStaged(
              dwDead.stagedChange().contentHash(), clock.addAndGet(1_000L));
      assertEquals(ActionType.DEPLOYED_UNVERIFIED, deadOut.action(), "Dead restart unverified");
      assertEquals(
          AttemptResult.INSTALLED_NOT_VERIFIED,
          journal.listRecentAttempts(1).get(0).result(),
          "Dead restart never records SUCCESS");
      assertTrue(
          deadDeployer.getLastDeployConfigWarning().isBlank(),
          "Dead restart warning must stay out of lastDeployConfigWarning");
      assertTrue(
          !deadDeployer.didLastDeployPromoteStable(), "prev_stable not promoted on dead JVM");
      assertTrue(dwDead.hasUnverifiedDeploy(), "Unverified deploy tracked");
      int restartsAfterDead = server.restartCount();
      // Relaunch DriveWatcher on same stateDir: unverified state persists until robot returns.
      DriveWatcher dwRelaunch =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              deadOps,
              deadDeployer,
              pipeline,
              lockout,
              sink,
              stateDirDead,
              25_000L,
              null);
      assertTrue(dwRelaunch.hasUnverifiedDeploy(), "Unverified state persists across relaunch");
      dwRelaunch.pollOnce(clock.addAndGet(1_000L));
      assertTrue(dwRelaunch.hasUnverifiedDeploy(), "Remains unverified while JVM stays dead");
      assertEquals(restartsAfterDead, server.restartCount(), "No blind redeploy while dead");
      // Continuing old PID 1234 keeps the deploy unverified; only a fresh JVM boot clears it.
      server.setRobotJvmRunning(true);
      clock.addAndGet(5_000L);
      server.setRobotStateFile(false, false, "FUEL");
      dwRelaunch.pollOnce(clock.get());
      assertTrue(
          dwRelaunch.hasUnverifiedDeploy(),
          "Continuing old PID 1234 must remain unverified across relaunch");
      server.simulateBootNow();
      dwRelaunch.pollOnce(clock.get());
      assertTrue(!dwRelaunch.hasUnverifiedDeploy(), "Reconciled once fresh JVM returned");
      assertEquals(restartsAfterDead, server.restartCount(), "Reconciled with zero extra restarts");
    }
  }

  static void testFmsPitSyncTiedTimestampsIdentityMatchEvidenceVerifyAndZeroDup() throws Exception {
    Path temp = createTempDir("fluxtray-ux05-");
    Path hubDir = temp.resolve("hub");
    Path logsDir = Files.createDirectories(temp.resolve("drive-logs"));
    Path stateDir = temp.resolve("state");
    Path dsDir = Files.createDirectories(temp.resolve("ds"));
    long t0 = Instant.parse("2027-03-21T10:00:00Z").toEpochMilli();
    AtomicLong clock = new AtomicLong(t0);

    // Exact timing tie must never choose by run name in either lexicographic order.
    Map<String, String> fmsMeta = Map.of("robotId", "FUEL", "isFmsMatch", "true");
    FmsPitSync.PendingRun runA =
        new FmsPitSync.PendingRun(temp.resolve("Qual_A"), "Qual_A", fmsMeta, t0, t0 + 150_000L, t0);
    FmsPitSync.PendingRun runB =
        new FmsPitSync.PendingRun(temp.resolve("Qual_B"), "Qual_B", fmsMeta, t0, t0 + 150_000L, t0);
    FmsPitSync.PendingRun runZ =
        new FmsPitSync.PendingRun(temp.resolve("Qual_Z"), "Qual_Z", fmsMeta, t0, t0 + 150_000L, t0);
    assertTrue(
        FmsPitSync.findClosestTimedRun(List.of(runA, runB), t0 + 5_000L, t0 + 150_000L)
            .isAmbiguous(),
        "Tie [A,B] is ambiguous");
    assertTrue(
        FmsPitSync.findClosestTimedRun(List.of(runZ, runA), t0 + 5_000L, t0 + 150_000L).best()
            == null,
        "Tie [Z,A] returns null best (no run-name tie-break)");

    RobotFileOps.RemoteLogEntry tiedLog =
        new RobotFileOps.RemoteLogEntry(
            "/home/lvuser/logs/akit_2027-03-21_10-00-05.wpilog",
            "akit_2027-03-21_10-00-05.wpilog",
            100L,
            (t0 + 150_000L) / 1_000L);
    for (List<FmsPitSync.PendingRun> order : List.of(List.of(runA, runB), List.of(runZ, runA))) {
      FmsPitSync.MatchPlan tiePlan =
          FmsPitSync.planMatches(order, List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "FUEL");
      assertTrue(tiePlan.allToDownload().isEmpty(), "Tied log not downloaded in order " + order);
      for (FmsPitSync.PendingRun r : order) {
        assertTrue(
            tiePlan.skipReasons().get(r.runDir()).contains("ambiguous timing tie"),
            "Skip reason explains timing tie for " + r.runId());
      }
    }

    // Unknown connected identity, unknown expected robotId, and isFmsMatch=false are refused.
    assertTrue(
        FmsPitSync.planMatches(
                List.of(runA), List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "UNKNOWN")
            .allToDownload()
            .isEmpty(),
        "Unknown connected identity refused");
    FmsPitSync.PendingRun bogusRobot =
        new FmsPitSync.PendingRun(
            temp.resolve("Qual_Bogus"),
            "Qual_Bogus",
            Map.of("robotId", "BOGUS_BOT", "isFmsMatch", "true"),
            t0,
            t0 + 150_000L,
            t0);
    assertTrue(
        FmsPitSync.planMatches(
                List.of(bogusRobot), List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "FUEL")
            .skipReasons()
            .get(bogusRobot.runDir())
            .contains("unknown"),
        "Unknown expected robotId skipped");
    FmsPitSync.PendingRun notFms =
        new FmsPitSync.PendingRun(
            temp.resolve("Practice_1"),
            "Practice_1",
            Map.of("robotId", "FUEL", "isFmsMatch", "false"),
            t0,
            t0 + 150_000L,
            t0);
    assertTrue(
        FmsPitSync.planMatches(
                List.of(notFms), List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "FUEL")
            .skipReasons()
            .get(notFms.runDir())
            .contains("isFmsMatch=false"),
        "Non-FMS run refused");
    FmsPitSync.PendingRun missingFmsFlag =
        new FmsPitSync.PendingRun(
            temp.resolve("Qual_NoFlag"),
            "Qual_NoFlag",
            Map.of("robotId", "FUEL"),
            t0,
            t0 + 150_000L,
            t0);
    assertTrue(
        FmsPitSync.planMatches(
                List.of(missingFmsFlag), List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "FUEL")
            .skipReasons()
            .get(missingFmsFlag.runDir())
            .contains("isFmsMatch=absent"),
        "Absent isFmsMatch flag refused");
    FmsPitSync.PendingRun noWindow =
        new FmsPitSync.PendingRun(temp.resolve("Qual_NoWin"), "Qual_NoWin", fmsMeta, -1L, -1L, -1L);
    assertTrue(
        FmsPitSync.planMatches(
                List.of(noWindow), List.of(tiedLog), Set.of(tiedLog.remoteFullPath()), "FUEL")
            .skipReasons()
            .get(noWindow.runDir())
            .contains("missing run time window"),
        "Windowless run refused for timed log attribution");

    // Two matches + restart persistence, zero field SSH, identity/meta checks, verify, no dup.
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setClock(clock::get);
    server.setRobotIdentityFile("FUEL");
    server.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);

    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline pipeline =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      int opsBefore = server.operationLog().size();
      long m1 = Instant.parse("2027-03-21T11:00:00Z").toEpochMilli();
      long m2 = Instant.parse("2027-03-21T12:00:00Z").toEpochMilli();
      CompletedRunBundle c1 =
          pipeline.captureFieldSideFmsRun("Qual_1", "FUEL", "", "", dsDir, m1, m1 + 150_000L);
      CompletedRunBundle c2 =
          pipeline.captureFieldSideFmsRun("Qual_2", "CHASSIS_3", "", "", dsDir, m2, m2 + 150_000L);
      assertEquals(opsBefore, server.operationLog().size(), "Zero SSH during field capture");

      RunPullPipeline restarted =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      assertEquals(2, restarted.countPendingFmsRuns(logsDir), "Pending count persists on restart");

      // Conflicting robot-identity.txt vs heartbeat refuses sync.
      server.setRobotIdentityFile("CHASSIS_3");
      server.setRobotStateFile(false, false, "FUEL");
      FmsSyncResult conflict = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(0, conflict.synced().size(), "Conflicting identity refuses sync");
      assertEquals(2, conflict.remainingPending(), "Both runs stay pending on identity conflict");

      // Restore consistent FUEL identity; seed robot meta with wrong robotId -> skipped.
      server.setRobotIdentityFile("FUEL");
      server.seedSimulatedMatchLogs("2027-03-21_10-59-30", "CORAL", "a1b2c3d4");
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/akit_2027-03-21_10-59-30.wpilog"),
          FileTime.fromMillis(m1 + 155_000L));
      FmsSyncResult wrongMetaBot = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(0, wrongMetaBot.synced().size(), "Mismatched run-meta robotId skipped");
      assertTrue(
          wrongMetaBot.skippedReasons().stream().anyMatch(s -> s.contains("CORAL")),
          "Skip reason names mismatched robotId");

      // Seed matching FUEL robot meta but mismatched matchNumber -> skipped.
      Files.writeString(
          c1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          Files.readString(
                  c1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8)
              .replace("\"syncStatus\":", "\"matchNumber\": \"14\",\n  \"syncStatus\":"),
          StandardCharsets.UTF_8);
      Files.writeString(
          server.rootDir().resolve("logs/" + FluxContracts.RUN_META_FILENAME),
          "{\"robotId\":\"FUEL\",\"matchNumber\":\"15\"}\n",
          StandardCharsets.UTF_8);
      FmsSyncResult wrongMatch = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(0, wrongMatch.synced().size(), "Mismatched matchNumber skipped");
      assertTrue(
          wrongMatch.skippedReasons().stream().anyMatch(s -> s.contains("matchNumber mismatch")),
          "Skip reason names matchNumber mismatch");

      // Fix matchNumber; injected ZipVerifier failure keeps PENDING, ledger clean, removes marker.
      Files.writeString(
          server.rootDir().resolve("logs/" + FluxContracts.RUN_META_FILENAME),
          "{\"robotId\":\"FUEL\",\"matchNumber\":\"14\"}\n",
          StandardCharsets.UTF_8);
      AtomicBoolean failVerify = new AtomicBoolean(true);
      restarted.setZipVerifier((zip, sha, req) -> {
        if (failVerify.get()) {
          throw new IOException("Injected ZIP verify failure");
        }
        LocalFileSupport.verifyZipReadableAndSha(zip, sha, req);
      });
      boolean verifyThrew = false;
      try {
        restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      } catch (IOException expected) {
        verifyThrew = expected.getMessage().contains("Injected ZIP verify failure");
      }
      assertTrue(verifyThrew, "ZipVerifier failure surfaces and aborts completion");
      assertEquals(0L, countFiles(logsDir), "Unverified ZIP deleted from logs/ on verify failure");
      assertEquals(2, restarted.countPendingFmsRuns(logsDir), "Run stays pending on verify error");
      assertTrue(
          !Files.exists(c1.runDir().resolve(RunPullPipeline.PUBLISHED_ZIP_MARKER_FILE)),
          "Marker cleaned up after verify failure");
      assertTrue(
          restarted.findUnsyncedRemoteLogs(robot).stream()
              .anyMatch(e -> e.relativeKey().contains("10-59-30.wpilog")),
          "Ledger not updated before ZIP verification");

      // Retry after transient verify failure publishes 1 verified ZIP.
      failVerify.set(false);
      FmsSyncResult ok = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, ok.synced().size(), "Qual_1 synced; Qual_2 (CHASSIS_3) stayed pending");
      assertEquals(1, ok.remainingPending(), "Qual_2 remains pending for CHASSIS_3");
      assertTrue(
          Files.readString(
                  c2.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8)
              .contains("PENDING_ROBOT_LOGS"),
          "Wrong-robot run untouched");
      Path publishedZip = ok.synced().get(0).zipArchive();
      assertEquals(1L, countFiles(logsDir), "Strictly 1 verified ZIP published after retry");

      // Simulated crash between publish and marker write: retry reuses verified ZIP, zero dup.
      Files.writeString(
          c1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          Files.readString(
                  c1.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8)
              .replace("COMPLETE", "PENDING_ROBOT_LOGS"),
          StandardCharsets.UTF_8);
      Files.deleteIfExists(c1.runDir().resolve(RunPullPipeline.PUBLISHED_ZIP_MARKER_FILE));
      Files.deleteIfExists(stateDir.resolve(RunPullPipeline.SYNCED_LEDGER_FILE_NAME));
      RunPullPipeline noMarkerRetry =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      FmsSyncResult okNoMarker = noMarkerRetry.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, okNoMarker.synced().size(), "Qual_1 completed reusing verified ZIP");
      assertEquals(1L, countFiles(logsDir), "Zero duplicate archive when marker was absent");

      // Corrupt ZIP with marker present must NOT be reused.
      long m3 = Instant.parse("2027-03-21T13:00:00Z").toEpochMilli();
      CompletedRunBundle c3 =
          pipeline.captureFieldSideFmsRun("Qual_3", "FUEL", "", "", dsDir, m3, m3 + 150_000L);
      server.seedSimulatedMatchLogs("2027-03-21_12-59-30", "FUEL", "a1b2c3d4");
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/akit_2027-03-21_12-59-30.wpilog"),
          FileTime.fromMillis(m3 + 155_000L));
      String expectedName = RunPullPipeline.defaultZipFileName("FUEL", m3, UTC);
      Path tampered = logsDir.resolve(expectedName);
      Files.writeString(tampered, "NOT_A_VALID_ZIP", StandardCharsets.UTF_8);
      Files.writeString(
          c3.runDir().resolve(RunPullPipeline.PUBLISHED_ZIP_MARKER_FILE),
          "{\"zipFileName\":\"" + expectedName + "\",\"sha256\":\"deadbeef\"}\n",
          StandardCharsets.UTF_8);
      FmsSyncResult ok3 = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, ok3.synced().size(), "Qual_3 published fresh verified ZIP");
      assertTrue(
          !ok3.synced().get(0).zipArchive().equals(tampered),
          "Tampered ZIP referenced by marker was not reused");
      assertTrue(Files.isRegularFile(publishedZip), "First published ZIP untouched");
      // Also confirm marker reuse with matching SHA produces zero duplicate.
      long m4 = Instant.parse("2027-03-21T14:00:00Z").toEpochMilli();
      CompletedRunBundle c4 =
          pipeline.captureFieldSideFmsRun("Qual_4", "FUEL", "", "", dsDir, m4, m4 + 150_000L);
      server.seedSimulatedMatchLogs("2027-03-21_13-59-30", "FUEL", "a1b2c3d4");
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/akit_2027-03-21_13-59-30.wpilog"),
          FileTime.fromMillis(m4 + 155_000L));
      String name4 = RunPullPipeline.defaultZipFileName("FUEL", m4, UTC);
      Path preExisting4 = logsDir.resolve(name4);
      FmsSyncResult ok4a = restarted.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, ok4a.synced().size(), "Qual_4 synced once");
      String sha4 = LocalFileSupport.sha256Hex(preExisting4);
      // Roll back only tray-run-meta.json + marker + fresh ledger to simulate crash after marker.
      Files.writeString(
          c4.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          Files.readString(
                  c4.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8)
              .replace("COMPLETE", "PENDING_ROBOT_LOGS"),
          StandardCharsets.UTF_8);
      Files.writeString(
          c4.runDir().resolve(RunPullPipeline.PUBLISHED_ZIP_MARKER_FILE),
          "{\"zipFileName\":\"" + name4 + "\",\"sha256\":\"" + sha4 + "\"}\n",
          StandardCharsets.UTF_8);
      assertTrue(
          Files.deleteIfExists(stateDir.resolve(RunPullPipeline.SYNCED_LEDGER_FILE_NAME)),
          "Deleted synced ledger to simulate pre-ledger crash");
      RunPullPipeline postCrash =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      long zipCountBefore = countFiles(logsDir);
      FmsSyncResult ok4b = postCrash.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(
          1,
          ok4b.synced().size(),
          "Qual_4 completed via verified marker (skipped=" + ok4b.skippedReasons() + ")");
      assertEquals(zipCountBefore, countFiles(logsDir), "Marker reuse creates zero duplicate ZIP");

      // Valid-CRC ZIP whose SHA differs from the marker must NOT be reused.
      Files.writeString(
          c4.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
          Files.readString(
                  c4.runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8)
              .replace("COMPLETE", "PENDING_ROBOT_LOGS"),
          StandardCharsets.UTF_8);
      Files.writeString(
          c4.runDir().resolve(RunPullPipeline.PUBLISHED_ZIP_MARKER_FILE),
          "{\"zipFileName\":\"" + name4 + "\",\"sha256\":\"" + "0".repeat(64) + "\"}\n",
          StandardCharsets.UTF_8);
      Files.deleteIfExists(stateDir.resolve(RunPullPipeline.SYNCED_LEDGER_FILE_NAME));
      RunPullPipeline postTamper =
          new RunPullPipeline(hubDir, stateDir, lockout, audio, clock::get, UTC, null);
      FmsSyncResult ok4c = postTamper.syncPendingFmsRunsDetailed(robot, logsDir);
      assertEquals(1, ok4c.synced().size(), "Qual_4 published fresh ZIP on marker SHA mismatch");
      assertTrue(
          !ok4c.synced().get(0).zipArchive().equals(preExisting4),
          "Valid-CRC ZIP with mismatched marker SHA was not reused");
    }

    // Touch untimed 1970 refusal across 2 runs vs acceptance for 1 FMS run.
    RobotFileOps.RemoteLogEntry untimed =
        new RobotFileOps.RemoteLogEntry(
            "/home/lvuser/logs/akit_1970-01-01_00-00-01.wpilog",
            "akit_1970-01-01_00-00-01.wpilog",
            64L,
            100L);
    FmsPitSync.MatchPlan twoUntimed =
        FmsPitSync.planMatches(
            List.of(runA, runB), List.of(untimed), Set.of(untimed.remoteFullPath()), "FUEL");
    assertTrue(twoUntimed.allToDownload().isEmpty(), "Untimed log refused across 2 pending runs");
    FmsPitSync.MatchPlan oneUntimed =
        FmsPitSync.planMatches(
            List.of(runA), List.of(untimed), Set.of(untimed.remoteFullPath()), "FUEL");
    assertEquals(
        1,
        oneUntimed.telemetryByRunDir().get(runA.runDir()).size(),
        "Untimed log allowed for single confirmed FMS run");

    // Failed publish (target is a regular file) keeps pending run intact.
    Path blockedTarget = temp.resolve("not-a-dir");
    Files.writeString(
        blockedTarget, "x", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    Path failState = temp.resolve("fail-pub-state");
    try (MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, clock::get)) {
      RunPullPipeline failPipe =
          new RunPullPipeline(hubDir, failState, lockout, audio, clock::get, UTC, null);
      long m5 = Instant.parse("2027-03-21T15:00:00Z").toEpochMilli();
      failPipe.captureFieldSideFmsRun("Qual_5", "FUEL", "", "", dsDir, m5, m5 + 150_000L);
      server.seedSimulatedMatchLogs("2027-03-21_14-59-30", "FUEL", "a1b2c3d4");
      Files.setLastModifiedTime(
          server.rootDir().resolve("logs/akit_2027-03-21_14-59-30.wpilog"),
          FileTime.fromMillis(m5 + 155_000L));
      boolean threw = false;
      try {
        failPipe.syncPendingFmsRunsDetailed(robot, blockedTarget);
      } catch (IOException expected) {
        threw = true;
      }
      assertTrue(threw, "Publish into regular file fails loudly");
      assertEquals(1, failPipe.countPendingFmsRuns(blockedTarget), "Run remains pending");
    }
  }

  static void testBlocksSessionUpdatesDiagnosticsIncrementalPullAndAsyncAudio() throws Exception {
    Path temp = createTempDir("fluxtray-blocks-fixes-");

    assertEquals(
        TrayLabels.WINDOW_ROBOT_TITLE,
        RobotStatusWindow.formatWindowTitle(temp.resolve("FLUX-10413-Hub")),
        "Default FLUX-10413-Hub keeps standard Robot window title");
    String isoTitle =
        RobotStatusWindow.formatWindowTitle(temp.resolve("Rehearsal-2824d28").resolve("hub"));
    assertTrue(
        isoTitle.contains("[Hub: Rehearsal-2824d28/hub]"),
        "Non-default hub displays parent/name badge: " + isoTitle);

    // Windows DirectSound reports isActive()==false until first read; abort only on mid-stream
    // drop after audio frames have started arriving.
    AtomicBoolean lineActive = new AtomicBoolean(false);
    AtomicBoolean lineClosed = new AtomicBoolean(false);
    AtomicInteger readCalls = new AtomicInteger(0);
    TargetDataLine asyncStartLine =
        (TargetDataLine)
            Proxy.newProxyInstance(
                TargetDataLine.class.getClassLoader(),
                new Class<?>[] {TargetDataLine.class},
                (proxy, method, args) -> {
                  return switch (method.getName()) {
                    case "read" -> {
                      int call = readCalls.incrementAndGet();
                      byte[] buf = (byte[]) args[0];
                      int off = (Integer) args[1];
                      int len = (Integer) args[2];
                      if (call <= 2) {
                        lineActive.set(true);
                        int n = Math.min(len, 1024);
                        for (int i = 0; i < n; i++) {
                          buf[off + i] = (byte) ((i + call) & 0x7F);
                        }
                        yield n;
                      }
                      lineActive.set(false);
                      yield 0;
                    }
                    case "isOpen" -> !lineClosed.get();
                    case "isActive" -> lineActive.get() && !lineClosed.get();
                    case "close" -> {
                      lineClosed.set(true);
                      yield null;
                    }
                    case "stop", "start", "flush", "drain", "open" -> null;
                    case "available", "getBufferSize", "getFramePosition" -> 0;
                    case "getLongFramePosition", "getMicrosecondPosition" -> 0L;
                    case "getLevel" -> 0.0f;
                    case "isRunning" -> !lineClosed.get();
                    default -> null;
                  };
                });

    AtomicLong clock = new AtomicLong(Instant.parse("2027-01-02T14:00:00Z").toEpochMilli());
    try (MultiMicAudioRecorder asyncAudio =
        new MultiMicAudioRecorder(
            fmt -> MultiMicAudioRecorder.wrapTargetDataLine(asyncStartLine), clock::get)) {
      asyncAudio.onRobotStateChanged(true, clock.get());
      long waitStart = System.currentTimeMillis();
      while (asyncAudio.isCaptureThreadAlive()
          && (System.currentTimeMillis() - waitStart) < 2_000L) {
        Thread.sleep(15L);
      }
      assertTrue(
          !asyncAudio.isCaptureThreadAlive(),
          "Capture thread aborts after mid-stream isActive() drop");
      Path outDir = temp.resolve("async-audio-out");
      Path wav = asyncAudio.flushAudioFile(outDir);
      assertTrue(
          Files.size(wav) == 44L + 2048L,
          "Async-start TargetDataLine captured 2048 PCM bytes (got " + Files.size(wav) + ")");
    }

    Path hubDir = temp.resolve("FLUX-10413-Hub");
    Path codeDir = hubDir.resolve("code");
    Path cfgDrop = createSampleFluxFigConfigs(codeDir.resolve("configs"), "Drivetrain", 60.0);
    assertTrue(Files.isRegularFile(cfgDrop.resolve("parameters.csv")), "Configs seeded");
    Path logsDir = hubDir.resolve("logs");
    Path dsDir = temp.resolve("dslogs");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);
    Path stateDir = temp.resolve("state");

    MockRobotServer server = new MockRobotServer(temp.resolve("robot"), "roborio-2026");
    server.seedSimulatedMatchLogs("2027-01-02_14-00-00", "CHASSIS_3", configShaOf(cfgDrop));
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    PackageDeployer deployer = new PackageDeployer(lockout, "test-lap", clock::get);
    try (MultiMicAudioRecorder idleMic =
            new MultiMicAudioRecorder(
                fmt ->
                    new MultiMicAudioRecorder.PcmCapturePort() {
                      @Override
                      public int read(byte[] b, int o, int l) {
                        return 0;
                      }

                      @Override
                      public void close() {}
                    },
                clock::get);
        TrayController ctrl =
            new TrayController(
                robot,
                deployer,
                new RunPullPipeline(hubDir, stateDir, lockout, idleMic, clock::get, UTC, null),
                idleMic,
                lockout,
                dsDir,
                logsDir,
                temp.resolve("tray.log"),
                clock::get,
                (l, t, m) -> {},
                null)) {
      DriveWatcher watcher =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              robot,
              deployer,
              ctrl.pullPipeline(),
              lockout,
              ctrl::recordBackgroundAlert,
              stateDir,
              DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
              ctrl::setBusySyncing);
      ctrl.setDriveWatcher(watcher);
      ctrl.onNt4StateUpdate(false, false, "127.0.0.1", clock.get());

      // Paused state explicitly surfaced in Updates summary.
      ctrl.setAutoDeployPaused(true);
      ctrl.submitManualDriveCheckNow().get(5, TimeUnit.SECONDS);
      String pausedSummary =
          RobotStatusWindow.formatRobotUpdatesSummary(
              ctrl.liveStatusSnapshot(clock.get()), clock.get());
      assertTrue(
          pausedSummary.contains("Watched folder: " + codeDir)
              && pausedSummary.contains("Update checking is paused"),
          "Updates summary surfaces watched path and pause reason: " + pausedSummary);

      // Unpause + 2 manual checks stage code/configs/ and report CSV count.
      ctrl.setAutoDeployPaused(false);
      ctrl.submitManualDriveCheckNow().get(5, TimeUnit.SECONDS);
      String stabSummary =
          RobotStatusWindow.formatRobotUpdatesSummary(
              ctrl.liveStatusSnapshot(clock.get()), clock.get());
      assertTrue(
          stabSummary.contains("Stabilizing code/configs/ (1/2")
              && stabSummary.contains("config CSV(s)"),
          "First check surfaces stabilizing progress and CSV count: " + stabSummary);
      clock.addAndGet(1_000L);
      ctrl.submitManualDriveCheckNow().get(5, TimeUnit.SECONDS);
      LiveStatusSnapshot stagedSnap = ctrl.liveStatusSnapshot(clock.get());
      assertTrue(stagedSnap.stagedChange() != null, "Second Check Drive Now stages code/configs/");
      String stagedSummary = RobotStatusWindow.formatRobotUpdatesSummary(stagedSnap, clock.get());
      assertTrue(
          stagedSummary.contains("Hub folder: " + hubDir)
              && stagedSummary.contains("Staged Update Waiting for Confirmation"),
          "Staged summary includes hub folder and preview: " + stagedSummary);

      // First manual pull downloads seeded log; audio stays SKIPPED (not false Incomplete 5/6).
      clock.addAndGet(1_000L);
      ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
      RunReceipt firstRec = ctrl.receiptStore().latestReceipt().orElseThrow();
      assertEquals(
          ArtifactState.SKIPPED,
          firstRec.audio().state(),
          "Manual pull with no active recording marks audio SKIPPED (not MISSING)");
      assertEquals(
          0,
          ctrl.receiptStore().listAttentionReceipts().size(),
          "Manual pull produces zero false Incomplete attention receipts");
      Path firstZip = logsDir.resolve(firstRec.zipFileName());
      assertTrue(
          listZipEntries(firstZip).stream().anyMatch(n -> n.endsWith("2027-01-02_14-00-00.wpilog")),
          "First manual pull includes initial .wpilog");

      // Second manual pull (incremental) skips already-synced log and only pulls new log.
      server.seedSimulatedMatchLogs("2027-01-02_14-05-00", "CHASSIS_3", configShaOf(cfgDrop));
      clock.addAndGet(2_000L);
      ctrl.submitManualPull().get(5, TimeUnit.SECONDS);
      RunReceipt secondRec = ctrl.receiptStore().latestReceipt().orElseThrow();
      Set<String> incEntries = listZipEntries(logsDir.resolve(secondRec.zipFileName()));
      assertTrue(
          incEntries.stream().anyMatch(n -> n.endsWith("2027-01-02_14-05-00.wpilog")),
          "Incremental manual pull includes new .wpilog");
      assertTrue(
          incEntries.stream().noneMatch(n -> n.endsWith("2027-01-02_14-00-00.wpilog")),
          "Incremental manual pull skips already-synced .wpilog: " + incEntries);

      // Explicit Full Pull downloads both historical logs.
      clock.addAndGet(2_000L);
      ctrl.submitManualFullPull().get(5, TimeUnit.SECONDS);
      RunReceipt fullRec = ctrl.receiptStore().latestReceipt().orElseThrow();
      Set<String> fullEntries = listZipEntries(logsDir.resolve(fullRec.zipFileName()));
      assertTrue(
          fullEntries.stream().anyMatch(n -> n.endsWith("2027-01-02_14-00-00.wpilog"))
              && fullEntries.stream().anyMatch(n -> n.endsWith("2027-01-02_14-05-00.wpilog")),
          "Pull All Logs (Full) re-downloads all historical .wpilog files: " + fullEntries);
    }
  }

  private static long countFiles(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.count();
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
