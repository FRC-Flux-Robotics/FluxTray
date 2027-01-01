package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.createTempDir;

import frc.flux.tray.GitHubReleaseUpdater.HttpResult;
import frc.flux.tray.LaptopUpdateStateStore.CheckStatus;
import frc.flux.tray.LaptopUpdateStateStore.LaptopUpdateState;
import frc.flux.tray.LaptopUpdateStateStore.LaptopUpdateView;
import frc.flux.tray.LaptopUpdateStateStore.PendingSwap;
import frc.flux.tray.LaptopUpdateStateStore.RelaunchStatus;
import frc.flux.tray.LaptopUpdateStateStore.RelaunchVerification;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Headless verification for {@code TRAY-UX-06} separated laptop-app updates and swap recovery. */
final class TrayLaptopUpdateTest {

  private TrayLaptopUpdateTest() {}

  static void testTrayUx06SeparatedLaptopUpdatesStageVerifyAndRecover() throws Exception {
    // Authoritative source formatting and strict owner/repo validation.
    String swapSrc =
        Files.readString(
            Path.of("src/main/java/frc/flux/tray/UpdateSwapLauncher.java"), StandardCharsets.UTF_8);
    assertTrue(
        !swapSrc.contains("import java.awt") && !swapSrc.contains("import javax.swing"),
        "UpdateSwapLauncher.java must not import AWT/Swing");
    String defaultSrc =
        GitHubReleaseUpdater.formatAuthoritativeSource(GitHubReleaseUpdater.DEFAULT_REPO);
    assertTrue(
        defaultSrc.contains("GitHub Releases") && defaultSrc.contains("FRC-Flux-Robotics/FluxTray"),
        "Default authoritative source label: " + defaultSrc);
    assertTrue(!defaultSrc.contains("override"), "Default repo not marked as override");
    String overrideSrc = GitHubReleaseUpdater.formatAuthoritativeSource("other-org/FluxTray");
    assertTrue(overrideSrc.contains("override"), "Non-default repo flagged as override");
    for (String badSlug : List.of("no-slash", "a/b/c", "a/../b", "a/b?x=1", "a/b c")) {
      boolean rejected = false;
      try {
        GitHubReleaseUpdater.validateRepoSlug(badSlug);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      assertTrue(rejected, "Invalid repo slug rejected: " + badSlug);
    }

    Path temp = createTempDir("fluxtray-ux06-");
    Path appDir = Files.createDirectories(temp.resolve("app"));
    Path hub = temp.resolve("hub");
    Path state = temp.resolve("state");
    Path logs = Files.createDirectories(hub.resolve("logs"));
    Path ds = Files.createDirectories(temp.resolve("ds"));
    Path runningJar = writeJarWithVersion(appDir.resolve("FluxTray.jar"), "2027.1.0", "V1");
    Path v2Fixture = writeJarWithVersion(temp.resolve("v2.jar"), "2027.2.0", "V2");
    Path v3Fixture = writeJarWithVersion(temp.resolve("v3.jar"), "2027.3.0", "V3");
    byte[] v1Bytes = Files.readAllBytes(runningJar);
    byte[] v2Bytes = Files.readAllBytes(v2Fixture);
    byte[] v3Bytes = Files.readAllBytes(v3Fixture);
    String v1Sha = ReleaseVersionHelper.sha256Hex(v1Bytes);
    String v2Sha = ReleaseVersionHelper.sha256Hex(v2Bytes);
    String v3Sha = ReleaseVersionHelper.sha256Hex(v3Bytes);

    AtomicLong clock = new AtomicLong(Instant.parse("2026-12-31T18:00:00Z").toEpochMilli());
    MockRobotServer server = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    server.setRobotIdentityFile("CHASSIS_3");
    server.setRobotStateFile(false, false, "CHASSIS_3");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, clock::get);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", clock::get);

    AtomicReference<String> httpMode = new AtomicReference<>("OFFLINE");
    AtomicInteger httpCalls = new AtomicInteger(0);
    AtomicBoolean selfTestPasses = new AtomicBoolean(true);
    AtomicInteger handoffCalls = new AtomicInteger(0);
    AtomicBoolean throwOnHandoff = new AtomicBoolean(false);
    AtomicInteger restartCalls = new AtomicInteger(0);

    GitHubReleaseUpdater.HttpGetPort httpPort =
        (url, accept, token, timeout) -> {
          httpCalls.incrementAndGet();
          String mode = httpMode.get();
          if ("OFFLINE".equals(mode)) {
            throw new IOException("No route to host C:\\Users\\Alice\\net token=secret999");
          }
          if ("HTTP_503".equals(mode)) {
            return new HttpResult(503, "Service Unavailable".getBytes(StandardCharsets.UTF_8));
          }
          if ("NO_RELEASE".equals(mode)) {
            return new HttpResult(404, "{}".getBytes(StandardCharsets.UTF_8));
          }
          if ("MISSING_SHA".equals(mode)) {
            return new HttpResult(
                200,
                ("{\"tag_name\":\"v2027.2.0\",\"draft\":false,\"prerelease\":false,\"assets\":["
                     + "{\"name\":\"FluxTray.jar\",\"browser_download_url\":\"https://ex/v2.jar\"}]}")
                    .getBytes(StandardCharsets.UTF_8));
          }
          if (url.endsWith("/releases/latest")) {
            String tag = "UP_TO_DATE".equals(mode) ? "v2027.1.0" : "v2027.2.0";
            return new HttpResult(
                200,
                ("{\"tag_name\":\""
                        + tag
                        + "\",\"draft\":false,\"prerelease\":false,\"assets\":["
                        + "{\"name\":\"FluxTray.jar\",\"browser_download_url\":\"https://ex/jar\"},"
                        + "{\"name\":\"FluxTray.jar.sha256\",\"browser_download_url\":\"https://ex/sha\"}]}")
                    .getBytes(StandardCharsets.UTF_8));
          }
          if (url.endsWith("/sha")) {
            return new HttpResult(
                200, (v2Sha + "  FluxTray.jar\n").getBytes(StandardCharsets.UTF_8));
          }
          return new HttpResult(200, v2Bytes);
        };

    GitHubReleaseUpdater updater =
        new GitHubReleaseUpdater(
            GitHubReleaseUpdater.DEFAULT_REPO,
            "https://api.example",
            "2027.1.0",
            null,
            httpPort,
            (javaExe, staged) -> selfTestPasses.get(),
            (pid, tgt, stg, bak, javaExe, args) -> {
              if (throwOnHandoff.get()) {
                throw new IOException("Spawn denied C:\\Users\\Alice\\tmp token=tok123");
              }
              handoffCalls.incrementAndGet();
            });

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
        ctrl.configureLaptopUpdater(
            updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);

        // Initial never-checked state must never claim current/up to date.
        LaptopUpdateView initView = ctrl.liveStatusSnapshot(clock.get()).laptopUpdate();
        assertEquals(CheckStatus.NEVER_CHECKED, initView.state().checkStatus(), "Starts unchecked");
        assertTrue(
            initView.state().availableVersion().isEmpty(), "Available version unknown initially");
        String initText = initView.formatPlainSummary(clock.get()).toLowerCase(Locale.ROOT);
        assertTrue(
            initText.contains("offline never means current") && !initText.contains("up to date"),
            "Never-checked copy stays honest: " + initText);

        // Offline check never says current, sanitizes error, runs even when robot auto-deploy is
        // paused, and performs zero robot SSH traffic.
        ctrl.setAutoDeployPaused(true);
        int robotOpsBefore = server.operationLog().size();
        LaptopUpdateState offlineSt =
            ctrl.submitCheckLaptopUpdate(true, null).get(5, TimeUnit.SECONDS);
        assertEquals(robotOpsBefore, server.operationLog().size(), "Zero robot SSH on app check");
        assertEquals(
            CheckStatus.OFFLINE_OR_UNREACHABLE, offlineSt.checkStatus(), "Offline status recorded");
        assertEquals(
            0L, offlineSt.lastSuccessfulCheckEpochMs(), "No successful check while offline");
        assertTrue(offlineSt.lastCheckEpochMs() > 0L, "Last check attempt timestamp recorded");
        assertTrue(
            !offlineSt.lastError().contains("Alice")
                && !offlineSt.lastError().contains("secret999"),
            "Offline error sanitized: " + offlineSt.lastError());
        String offlineSummary =
            ctrl.liveStatusSnapshot(clock.get()).laptopUpdate().formatPlainSummary(clock.get());
        assertTrue(
            offlineSummary.contains("cannot confirm current")
                && !offlineSummary.contains("Up to date"),
            "Offline summary never claims current: " + offlineSummary);

        // HTTP 503 classified as CHECK_FAILED (not OFFLINE_OR_UNREACHABLE) and never claims
        // current.
        httpMode.set("HTTP_503");
        LaptopUpdateState httpErr =
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(CheckStatus.CHECK_FAILED, httpErr.checkStatus(), "HTTP 503 is CHECK_FAILED");

        // 404 classified as NO_RELEASE_PUBLISHED (not UP_TO_DATE).
        httpMode.set("NO_RELEASE");
        LaptopUpdateState noRel =
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(
            CheckStatus.NO_RELEASE_PUBLISHED, noRel.checkStatus(), "404 is NO_RELEASE_PUBLISHED");

        // Online check shows UP_TO_DATE with timestamp; going offline afterward drops UP_TO_DATE.
        httpMode.set("UP_TO_DATE");
        long okTs = clock.addAndGet(60_000L);
        LaptopUpdateState upToDate =
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(CheckStatus.UP_TO_DATE, upToDate.checkStatus(), "Online up to date");
        assertEquals(okTs, upToDate.lastSuccessfulCheckEpochMs(), "Successful check timestamp set");

        httpMode.set("OFFLINE");
        clock.addAndGet(120_000L);
        LaptopUpdateState offlineAfterOk =
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(
            CheckStatus.OFFLINE_OR_UNREACHABLE,
            offlineAfterOk.checkStatus(),
            "Subsequent offline check must not stay UP_TO_DATE");
        assertEquals(
            okTs,
            offlineAfterOk.lastSuccessfulCheckEpochMs(),
            "Prior successful online timestamp preserved");

        // Missing SHA-256 asset during stage is classified as CHECK_FAILED (not offline).
        httpMode.set("MISSING_SHA");
        LaptopUpdateState missingShaSt =
            ctrl.submitStageLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(
            CheckStatus.CHECK_FAILED,
            missingShaSt.checkStatus(),
            "Missing SHA asset is CHECK_FAILED, not offline");
        // Reset updater since MISSING_SHA latched v2027.2.0 on that instance.
        updater =
            new GitHubReleaseUpdater(
                GitHubReleaseUpdater.DEFAULT_REPO,
                "https://api.example",
                "2027.1.0",
                null,
                httpPort,
                (javaExe, staged) -> selfTestPasses.get(),
                (pid, tgt, stg, bak, javaExe, args) -> {
                  if (throwOnHandoff.get()) {
                    throw new IOException("Spawn denied C:\\Users\\Alice\\tmp token=tok123");
                  }
                  handoffCalls.incrementAndGet();
                });
        ctrl.configureLaptopUpdater(
            updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);

        // Online staging succeeds even while busySyncing (robot transfer/pull) without restarting.
        httpMode.set("V2");
        ctrl.setBusySyncing(true);
        try {
          LaptopUpdateState stagedSt =
              ctrl.submitStageLaptopUpdate(true, null).get(5, TimeUnit.SECONDS);
          assertEquals(CheckStatus.STAGED_READY, stagedSt.checkStatus(), "Staged ready");
          assertTrue(stagedSt.staged() != null, "Staged metadata persisted");
          assertEquals("2027.2.0", stagedSt.staged().version(), "Staged version is 2027.2.0");
          assertEquals(v2Sha, stagedSt.staged().sha256(), "Staged SHA-256 matches");
          assertEquals(0, handoffCalls.get(), "Staging must not spawn swap helper");
          assertEquals(0, restartCalls.get(), "Staging must not trigger restart");
          assertTrue(
              Files.isRegularFile(GitHubReleaseUpdater.stagedJarPathFor(runningJar)),
              "FluxTray.jar.new persisted on disk");
          assertTrue(
              !Files.exists(GitHubReleaseUpdater.backupJarPathFor(runningJar)),
              "Staging must not touch backup JAR yet");

          // Install blocked while busySyncing and staged .new stays intact.
          boolean instBusy = ctrl.submitInstallStagedLaptopUpdate(true).get(5, TimeUnit.SECONDS);
          assertTrue(!instBusy, "Install blocked while busySyncing");
          assertTrue(
              Files.isRegularFile(GitHubReleaseUpdater.stagedJarPathFor(runningJar)),
              "Staged .new retained when blocked");
        } finally {
          ctrl.setBusySyncing(false);
        }

        // Install blocked while Enabled, FMS, or guided robot setup IN_PROGRESS.
        lockout.updateState(true, false, clock.addAndGet(1_000L));
        assertTrue(
            !ctrl.submitInstallStagedLaptopUpdate(false).get(5, TimeUnit.SECONDS),
            "Install blocked while Enabled");
        assertTrue(
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS).checkStatus()
                == CheckStatus.STAGED_READY,
            "Check blocked while Enabled");
        lockout.updateState(false, true, clock.addAndGet(1_000L));
        assertTrue(
            !ctrl.submitInstallStagedLaptopUpdate(false).get(5, TimeUnit.SECONDS),
            "Install blocked while FMS-attached");
        lockout.updateState(false, false, clock.addAndGet(1_000L));

        ctrl.setupStore()
            .startOrResume(
                "CHASSIS_3",
                "172.22.11.2",
                "roborio-2026",
                "",
                RobotSetupStateStore.SessionStatus.IN_PROGRESS,
                "Active console",
                true,
                false);
        assertTrue(
            !ctrl.submitInstallStagedLaptopUpdate(false).get(5, TimeUnit.SECONDS),
            "Install blocked while robot setup is IN_PROGRESS");
        ctrl.setupStore().clear();

        // Going offline keeps the staged release intact and installs offline with zero HTTP calls.
        httpMode.set("OFFLINE");
        LaptopUpdateState offWithStage =
            ctrl.submitCheckLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        assertEquals(
            CheckStatus.OFFLINE_OR_UNREACHABLE,
            offWithStage.checkStatus(),
            "Offline check updates status");
        assertTrue(offWithStage.staged() != null, "Already-staged release preserved when offline");

        // Tampered staged JAR (valid ZIP with wrong SHA-256) is rejected on install and deleted,
        // exercising SHA-256 verification independently of JAR structure checks.
        Path stagedJar = GitHubReleaseUpdater.stagedJarPathFor(runningJar);
        Files.write(stagedJar, v3Bytes);
        int httpBeforeTamper = httpCalls.get();
        assertTrue(
            !ctrl.submitInstallStagedLaptopUpdate(true).get(5, TimeUnit.SECONDS),
            "Valid ZIP with mismatched SHA-256 rejected");
        assertEquals(httpBeforeTamper, httpCalls.get(), "Zero HTTP during install");
        assertTrue(!Files.exists(stagedJar), "Tampered staged JAR removed");
        assertTrue(
            ctrl.laptopUpdateStore().load().orElseThrow().staged() == null,
            "Staged metadata cleared after tampered JAR removal");

        // Re-stage v2, delete .new externally: liveStatusSnapshot is read-only (does not mutate
        // persisted JSON) while reporting canInstallNow() == false.
        httpMode.set("V2");
        ctrl.submitStageLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        String jsonBeforeDelete =
            Files.readString(ctrl.laptopUpdateStore().stateFile(), StandardCharsets.UTF_8);
        Files.delete(stagedJar);
        LaptopUpdateView deletedView = ctrl.liveStatusSnapshot(clock.get()).laptopUpdate();
        assertTrue(!deletedView.canInstallNow(), "Deleted .new disables install in view");
        assertEquals(
            jsonBeforeDelete,
            Files.readString(ctrl.laptopUpdateStore().stateFile(), StandardCharsets.UTF_8),
            "liveStatusSnapshot must remain strictly read-only on missing .new");

        // Re-stage v2 online, then go offline and test handoff failure clears pending swap.
        ctrl.submitStageLaptopUpdate(false, null).get(5, TimeUnit.SECONDS);
        httpMode.set("OFFLINE");
        throwOnHandoff.set(true);
        alerts.clear();
        assertTrue(
            !ctrl.submitInstallStagedLaptopUpdate(true).get(5, TimeUnit.SECONDS),
            "Spawn failure returns false");
        assertTrue(
            ctrl.laptopUpdateStore().load().orElseThrow().pendingSwap() == null,
            "Pending swap cleared on spawn failure");
        assertTrue(
            alerts.stream().noneMatch(a -> a.contains("Alice") || a.contains("tok123")),
            "Spawn failure alert sanitized: " + alerts);
        assertTrue(
            Files.isRegularFile(stagedJar), "Valid staged JAR preserved after spawn failure");
        throwOnHandoff.set(false);

        // Corrupt running JAR must NOT overwrite an existing valid .bak during install.
        Path backupJar = GitHubReleaseUpdater.backupJarPathFor(runningJar);
        Files.write(backupJar, v1Bytes);
        Files.writeString(runningJar, "NOT_A_VALID_JAR", StandardCharsets.UTF_8);
        int httpBeforeOfflineInstall = httpCalls.get();
        assertTrue(
            ctrl.submitInstallStagedLaptopUpdate(true).get(5, TimeUnit.SECONDS),
            "Offline install of valid staged JAR succeeds when idle");
        assertEquals(httpBeforeOfflineInstall, httpCalls.get(), "Install performs zero HTTP calls");
        assertEquals(1, handoffCalls.get(), "Swap helper spawned once");
        assertEquals(1, restartCalls.get(), "Restart callback invoked once");
        assertTrue(
            Arrays.equals(v1Bytes, Files.readAllBytes(backupJar)),
            "Existing valid .bak preserved instead of overwritten by corrupt target");
        PendingSwap savedPending = ctrl.laptopUpdateStore().load().orElseThrow().pendingSwap();
        assertTrue(savedPending != null && !savedPending.recovery(), "PendingSwap persisted");
        assertEquals("2027.2.0", savedPending.targetVersion(), "Pending target version");
        assertEquals(v2Sha, savedPending.targetSha256(), "Pending target SHA-256");

        // Startup relaunch verification: VERIFIED when running v2 JAR matches version + SHA-256.
        Files.write(runningJar, v2Bytes);
        GitHubReleaseUpdater v2Updater =
            new GitHubReleaseUpdater(
                GitHubReleaseUpdater.DEFAULT_REPO,
                "https://api.example",
                "2027.2.0",
                null,
                httpPort,
                (javaExe, staged) -> selfTestPasses.get(),
                (pid, tgt, stg, bak, javaExe, args) -> handoffCalls.incrementAndGet());
        ctrl.configureLaptopUpdater(
            v2Updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);
        RelaunchVerification verified = ctrl.verifyAppUpdateRelaunchOnStartup();
        assertTrue(verified.hadPendingSwap(), "Detected pending swap on startup");
        assertEquals(RelaunchStatus.VERIFIED, verified.status(), "Relaunch verified: " + verified);
        assertEquals(
            CheckStatus.UP_TO_DATE, verified.updatedState().checkStatus(), "Now up to date");
        assertTrue(!Files.exists(stagedJar), "Leftover .new cleaned after verified relaunch");

        // Startup relaunch verification: RECOVERED_FROM_BACKUP when swap rolled back to v1.
        Files.write(runningJar, v1Bytes);
        ctrl.laptopUpdateStore()
            .recordPendingSwap(
                "2027.1.0",
                v1Sha,
                GitHubReleaseUpdater.DEFAULT_REPO,
                new PendingSwap(
                    "2027.1.0",
                    v1Sha,
                    "2027.2.0",
                    "v2027.2.0",
                    v2Sha,
                    runningJar.toString(),
                    stagedJar.toString(),
                    backupJar.toString(),
                    clock.get(),
                    false));
        ctrl.configureLaptopUpdater(
            updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);
        RelaunchVerification rolledBack = ctrl.verifyAppUpdateRelaunchOnStartup();
        assertEquals(
            RelaunchStatus.RECOVERED_FROM_BACKUP,
            rolledBack.status(),
            "Detected automatic rollback to v1: " + rolledBack);
        assertEquals(
            CheckStatus.UPDATE_AVAILABLE,
            rolledBack.updatedState().checkStatus(),
            "Rolled-back state remains UPDATE_AVAILABLE");

        // Startup relaunch verification: FAILED_VERSION_MISMATCH when unexpected v3 runs.
        Files.write(runningJar, v3Bytes);
        ctrl.laptopUpdateStore()
            .recordPendingSwap(
                "2027.1.0",
                v1Sha,
                GitHubReleaseUpdater.DEFAULT_REPO,
                new PendingSwap(
                    "2027.1.0",
                    v1Sha,
                    "2027.2.0",
                    "v2027.2.0",
                    v2Sha,
                    runningJar.toString(),
                    stagedJar.toString(),
                    backupJar.toString(),
                    clock.get(),
                    false));
        GitHubReleaseUpdater v3Updater =
            new GitHubReleaseUpdater(
                GitHubReleaseUpdater.DEFAULT_REPO,
                "https://api.example",
                "2027.3.0",
                null,
                httpPort,
                (javaExe, staged) -> selfTestPasses.get(),
                (pid, tgt, stg, bak, javaExe, args) -> handoffCalls.incrementAndGet());
        ctrl.configureLaptopUpdater(
            v3Updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);
        RelaunchVerification mismatch = ctrl.verifyAppUpdateRelaunchOnStartup();
        assertEquals(
            RelaunchStatus.FAILED_VERSION_MISMATCH,
            mismatch.status(),
            "Unexpected JAR yields FAILED_VERSION_MISMATCH: " + mismatch);

        // Fail closed when targetSha256 is set but runningJar is missing (empty SHA).
        ctrl.laptopUpdateStore()
            .recordPendingSwap(
                "2027.1.0",
                v1Sha,
                GitHubReleaseUpdater.DEFAULT_REPO,
                new PendingSwap(
                    "2027.1.0",
                    v1Sha,
                    "2027.2.0",
                    "v2027.2.0",
                    v2Sha,
                    runningJar.toString(),
                    stagedJar.toString(),
                    backupJar.toString(),
                    clock.get(),
                    false));
        RelaunchVerification noSha =
            ctrl.laptopUpdateStore()
                .verifyRelaunchOnStartup("2027.2.0", "", GitHubReleaseUpdater.DEFAULT_REPO);
        assertEquals(
            RelaunchStatus.FAILED_VERSION_MISMATCH,
            noSha.status(),
            "Missing running JAR SHA must not verify swap");

        // Manual backup recovery: rejects corrupt .bak, rejects failed --self-test, succeeds on
        // valid .bak and verifies recovery on relaunch.
        Files.writeString(backupJar, "CORRUPT_BAK", StandardCharsets.UTF_8);
        assertTrue(
            !ctrl.submitRecoverLaptopUpdateBackup(true).get(5, TimeUnit.SECONDS),
            "Corrupt backup rejected");
        Files.write(backupJar, v1Bytes);
        selfTestPasses.set(false);
        assertTrue(
            !ctrl.submitRecoverLaptopUpdateBackup(true).get(5, TimeUnit.SECONDS),
            "Backup failing --self-test rejected");
        selfTestPasses.set(true);
        assertTrue(
            ctrl.submitRecoverLaptopUpdateBackup(true).get(5, TimeUnit.SECONDS),
            "Valid backup recovery scheduled");
        PendingSwap recPending = ctrl.laptopUpdateStore().load().orElseThrow().pendingSwap();
        assertTrue(recPending != null && recPending.recovery(), "Recovery PendingSwap recorded");
        assertEquals("2027.1.0", recPending.targetVersion(), "Backup manifest version read");
        assertEquals(v1Sha, recPending.targetSha256(), "Backup SHA-256 recorded");
        Files.write(runningJar, v1Bytes);
        ctrl.configureLaptopUpdater(
            updater, runningJar, List.of("--tray"), false, false, restartCalls::incrementAndGet);
        RelaunchVerification recDone = ctrl.verifyAppUpdateRelaunchOnStartup();
        assertEquals(
            RelaunchStatus.RECOVERED_FROM_BACKUP, recDone.status(), "Manual recovery verified");
        assertTrue(
            recDone.message().startsWith("Recovered and verified"),
            "Planned recovery message: " + recDone.message());
      }
    }

    // Real /bin/sh POSIX swap script: post-swap --self-test failure rolls back to backup.
    Path px1 = Files.createDirectories(temp.resolve("posix-selftest"));
    Path t1 = Files.writeString(px1.resolve("FluxTray.jar"), "OLD");
    Path s1 = Files.writeString(px1.resolve("FluxTray.jar.new"), "BAD_NEW");
    Path b1 = Files.writeString(px1.resolve("FluxTray.jar.bak"), "OLD");
    Path log1 = px1.resolve("launch.log");
    Path log1Tmp = px1.resolve("launch.log.tmp");
    Path failVerify = writeExec(px1.resolve("verify.sh"), "#!/bin/sh\nexit 1\n");
    Path recJava =
        writeExec(
            px1.resolve("java.sh"),
            "#!/bin/sh\ncat \"$2\" > "
                + RobotFileOps.shQuote(log1Tmp.toString())
                + " && mv "
                + RobotFileOps.shQuote(log1Tmp.toString())
                + " "
                + RobotFileOps.shQuote(log1.toString())
                + "\n");
    runPosixScript(
        px1.resolve("swap.sh"),
        UpdateSwapLauncher.buildPosixSwapScript(
            99_999_999L, t1, s1, b1, recJava, List.of("--tray"), Map.of(), failVerify, null));
    for (int i = 0; i < 40 && !Files.isRegularFile(log1); i++) {
      Thread.sleep(50L);
    }
    assertEquals("OLD", Files.readString(t1), "Failed --self-test restores backup JAR");
    assertEquals("OLD", Files.readString(log1), "Backup JAR relaunched after --self-test failure");

    // Real /bin/sh POSIX swap script: immediate crash before marker rolls back without zombie hang.
    Path px2 = Files.createDirectories(temp.resolve("posix-crash"));
    Path t2 = Files.writeString(px2.resolve("FluxTray.jar"), "OLD");
    Path s2 = Files.writeString(px2.resolve("FluxTray.jar.new"), "CRASH_NEW");
    Path b2 = Files.writeString(px2.resolve("FluxTray.jar.bak"), "OLD");
    Path m2 = px2.resolve("relaunch-ready.marker");
    Path log2 = px2.resolve("relaunch.log");
    Path okVerify = writeExec(px2.resolve("verify.sh"), "#!/bin/sh\nexit 0\n");
    Path crashJava =
        writeExec(
            px2.resolve("java.sh"),
            "#!/bin/sh\n"
                + "content=$(cat \"$2\")\n"
                + "if [ \"$content\" = \"CRASH_NEW\" ]; then\n"
                + "  echo CRASH >> "
                + RobotFileOps.shQuote(log2.toString())
                + "\n"
                + "  exit 1\n"
                + "fi\n"
                + "echo RECOVERED >> "
                + RobotFileOps.shQuote(log2.toString())
                + "\n"
                + "echo ok > "
                + RobotFileOps.shQuote(m2.toString())
                + "\n");
    long startNs = System.nanoTime();
    runPosixScript(
        px2.resolve("swap.sh"),
        UpdateSwapLauncher.buildPosixSwapScript(
            99_999_999L, t2, s2, b2, crashJava, List.of("--tray"), Map.of(), okVerify, m2));
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    assertTrue(elapsedMs < 10_000L, "Crash rollback must not hang on zombie child: " + elapsedMs);
    for (int i = 0; i < 40 && !Files.isRegularFile(m2); i++) {
      Thread.sleep(50L);
    }
    assertEquals("OLD", Files.readString(t2), "Crash before marker restores backup JAR");
    String l2 = Files.readString(log2);
    assertTrue(
        l2.contains("CRASH") && l2.contains("RECOVERED"), "Backup relaunched after crash: " + l2);

    // Real /bin/sh POSIX swap script: happy path writes marker and keeps new JAR.
    Path px3 = Files.createDirectories(temp.resolve("posix-ok"));
    Path t3 = Files.writeString(px3.resolve("FluxTray.jar"), "OLD");
    Path s3 = Files.writeString(px3.resolve("FluxTray.jar.new"), "GOOD_NEW");
    Path b3 = Files.writeString(px3.resolve("FluxTray.jar.bak"), "OLD");
    Path m3 = px3.resolve("relaunch-ready.marker");
    Path goodJava =
        writeExec(
            px3.resolve("java.sh"),
            "#!/bin/sh\necho ok > " + RobotFileOps.shQuote(m3.toString()) + "\nexit 0\n");
    runPosixScript(
        px3.resolve("swap.sh"),
        UpdateSwapLauncher.buildPosixSwapScript(
            99_999_999L, t3, s3, b3, goodJava, List.of("--tray"), Map.of(), okVerify, m3));
    assertEquals("GOOD_NEW", Files.readString(t3), "Happy path keeps new JAR");
    assertTrue(Files.isRegularFile(m3), "Happy path marker created");

    // Windows swap script with verifyJava + marker is pure ASCII, CRLF, flat goto, escapes %,
    // and strips embedded quotes so cmd.exe never breaks out of quotes.
    assertEquals(
        "\"foo bar\\\\\"",
        UpdateSwapLauncher.quoteWindowsBatchArg("foo\" \"bar\\"),
        "quoteWindowsBatchArg strips embedded quotes and doubles trailing backslash");
    String win =
        UpdateSwapLauncher.buildWindowsSwapScript(
            42L,
            Path.of("C:\\Users\\A 100% B\\FluxTray.jar"),
            Path.of("C:\\Users\\A 100% B\\FluxTray.jar.new"),
            Path.of("C:\\Users\\A 100% B\\FluxTray.jar.bak"),
            Path.of("C:\\JDK\\bin\\javaw.exe"),
            List.of("--tray", "--note", "a\"&echo pwn"),
            Map.of(),
            Path.of("C:\\JDK\\bin\\java.exe"),
            Path.of("C:\\Users\\A 100% B\\.fluxtray\\relaunch-ready.marker"));
    assertTrue(win.chars().allMatch(c -> c < 128), "Windows swap script is pure ASCII");
    assertTrue(win.contains("\r\n"), "Windows swap script uses CRLF");
    assertTrue(win.contains("--self-test") && win.contains("VERIFY_JAVA"), "Runs post-swap check");
    assertTrue(win.contains("MARKER=") && win.contains("marker_ok"), "Waits for relaunch marker");
    assertTrue(
        win.contains("if not \"%SWAPPED%\"==\"1\" goto marker_ok"),
        "Uses flat goto instead of parenthesized rollback block");
    assertTrue(!win.contains("\\\""), "No backslash-escaped quotes in cmd.exe script");
    assertTrue(win.contains("100%%"), "Escapes % in Windows paths");
    String posixSample =
        UpdateSwapLauncher.buildPosixSwapScript(
            42L, t3, s3, b3, goodJava, List.of("--tray"), Map.of(), okVerify, m3);
    assertTrue(posixSample.contains("trap '' HUP;"), "POSIX subshell ignores SIGHUP");

    // installStagedUpdate rejects stagedJar == backupJar without deleting .bak.
    Path guardBak = GitHubReleaseUpdater.backupJarPathFor(runningJar);
    Files.write(guardBak, v1Bytes);
    boolean bakRefused = false;
    try {
      updater.installStagedUpdate(
          runningJar, guardBak, v1Sha, List.of("--tray"), false, () -> true, null, null);
    } catch (IOException expected) {
      bakRefused = expected.getMessage().contains(".new");
    }
    assertTrue(bakRefused, "installStagedUpdate rejects .bak as stagedJar");
    assertTrue(Files.isRegularFile(guardBak), "Rejected .bak is not deleted");

    // Fail-closed JSON load (corrupt JSON and UP_TO_DATE with lastSuccessfulCheckEpochMs=0).
    Path badStateDir = temp.resolve("bad-state");
    Files.createDirectories(badStateDir);
    LaptopUpdateStateStore badStore = new LaptopUpdateStateStore(badStateDir, clock::get);
    Files.writeString(badStore.stateFile(), "{not-json", StandardCharsets.UTF_8);
    assertTrue(badStore.load().isEmpty(), "Corrupt JSON fails closed to empty");
    Files.writeString(
        badStore.stateFile(),
        "{\"installedVersion\":\"2027.1.0\",\"checkStatus\":\"UP_TO_DATE\","
            + "\"lastSuccessfulCheckEpochMs\":0,\"availableVersion\":\"2027.1.0\"}\n",
        StandardCharsets.UTF_8);
    LaptopUpdateState zeroOk = badStore.load().orElseThrow();
    assertEquals(
        CheckStatus.NEVER_CHECKED,
        zeroOk.checkStatus(),
        "UP_TO_DATE without lastSuccessfulCheckEpochMs fails closed");
    LaptopUpdateView unpackedView = new LaptopUpdateView(zeroOk, false, false, true, false, "");
    assertTrue(!unpackedView.canStageNow(false), "Unpacked run disables stage");
    assertTrue(!unpackedView.canInstallNow(), "Unpacked run disables install");
    assertTrue(!unpackedView.canRecoverBackupNow(), "Unpacked run disables recover");

    // writeRelaunchReadyMarker writes version/pid and removes stale .exit file.
    Path staleExit = badStateDir.resolve(LaptopUpdateStateStore.RELAUNCH_EXIT_MARKER_NAME);
    Files.writeString(staleExit, "1\n", StandardCharsets.UTF_8);
    LaptopUpdateStateStore.writeRelaunchReadyMarker(badStateDir, "v2027.2.0");
    String markerBody =
        Files.readString(
            LaptopUpdateStateStore.relaunchMarkerPath(badStateDir), StandardCharsets.UTF_8);
    assertTrue(markerBody.contains("version=2027.2.0"), "Marker contains normalized version");
    assertTrue(!Files.exists(staleExit), "Stale exit marker deleted");

    // RECOVERY_FAILED when recovery PendingSwap boots an unexpected JAR, and empty availableVersion
    // does not transition verified relaunch to UP_TO_DATE.
    badStore.recordPendingSwap(
        "2027.2.0",
        v2Sha,
        GitHubReleaseUpdater.DEFAULT_REPO,
        new PendingSwap(
            "2027.2.0",
            v2Sha,
            "2027.1.0",
            "",
            v1Sha,
            runningJar.toString(),
            runningJar + ".recover",
            guardBak.toString(),
            clock.get(),
            true));
    assertEquals(
        RelaunchStatus.RECOVERY_FAILED,
        badStore
            .verifyRelaunchOnStartup("2027.3.0", v3Sha, GitHubReleaseUpdater.DEFAULT_REPO)
            .status(),
        "Unexpected JAR on recovery yields RECOVERY_FAILED");

    Path emptyAvailDir = temp.resolve("empty-avail-state");
    LaptopUpdateStateStore emptyAvailStore = new LaptopUpdateStateStore(emptyAvailDir, clock::get);
    emptyAvailStore.recordOnlineCheck(
        "2027.1.0",
        v1Sha,
        GitHubReleaseUpdater.DEFAULT_REPO,
        CheckStatus.NO_RELEASE_PUBLISHED,
        "",
        "");
    emptyAvailStore.recordPendingSwap(
        "2027.1.0",
        v1Sha,
        GitHubReleaseUpdater.DEFAULT_REPO,
        new PendingSwap(
            "2027.1.0",
            v1Sha,
            "2027.2.0",
            "v2027.2.0",
            v2Sha,
            runningJar.toString(),
            runningJar + ".new",
            guardBak.toString(),
            clock.get(),
            false));
    RelaunchVerification emptyAvailVer =
        emptyAvailStore.verifyRelaunchOnStartup(
            "2027.2.0", v2Sha, GitHubReleaseUpdater.DEFAULT_REPO);
    assertEquals(RelaunchStatus.VERIFIED, emptyAvailVer.status(), "Verified swap with empty avail");
    assertTrue(
        emptyAvailVer.updatedState().checkStatus() != CheckStatus.UP_TO_DATE,
        "Empty availableVersion must not claim UP_TO_DATE after relaunch");

    // Stage SHA mismatch and --self-test failure latch lastFailedTag and skip repeat download.
    GitHubReleaseUpdater badStageSha =
        new GitHubReleaseUpdater(
            GitHubReleaseUpdater.DEFAULT_REPO,
            "https://api.example",
            "2027.1.0",
            null,
            (url, accept, token, timeout) -> {
              if (url.endsWith("/sha")) {
                return new HttpResult(
                    200, (v3Sha + "  FluxTray.jar\n").getBytes(StandardCharsets.UTF_8));
              }
              return httpPort.get(url, accept, token, timeout);
            },
            (j, s) -> true,
            (pid, tgt, stg, bak, j, a) -> {});
    httpMode.set("V2");
    Files.write(runningJar, v1Bytes);
    boolean shaFailed = false;
    try {
      badStageSha.downloadAndStageVerified(runningJar);
    } catch (IOException expected) {
      shaFailed = expected.getMessage().contains("SHA-256 mismatch");
    }
    assertTrue(shaFailed, "Stage rejects SHA-256 mismatch");
    assertEquals("v2027.2.0", badStageSha.lastFailedTag(), "Failed tag latched");

    // Shared mutual-exclusion gate: install rejected while stage is in flight on updateExecutor.
    CountDownLatch inHttp = new CountDownLatch(1);
    CountDownLatch releaseHttp = new CountDownLatch(1);
    AtomicInteger raceHandoffs = new AtomicInteger(0);
    GitHubReleaseUpdater slowUpdater =
        new GitHubReleaseUpdater(
            GitHubReleaseUpdater.DEFAULT_REPO,
            "https://api.example",
            "2027.1.0",
            null,
            (url, accept, token, timeout) -> {
              inHttp.countDown();
              try {
                releaseHttp.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
              }
              return httpPort.get(url, accept, token, timeout);
            },
            (j, s) -> true,
            (pid, tgt, stg, bak, j, a) -> raceHandoffs.incrementAndGet());
    try (MultiMicAudioRecorder raceAudio = new MultiMicAudioRecorder(f -> null, clock::get)) {
      Path raceState = temp.resolve("race-state");
      RunPullPipeline racePipe =
          new RunPullPipeline(hub, raceState, lockout, raceAudio, clock::get, ZoneOffset.UTC, null);
      try (TrayController raceCtrl =
          new TrayController(
              robot,
              deployer,
              racePipe,
              raceAudio,
              lockout,
              ds,
              logs,
              temp.resolve("r.log"),
              clock::get,
              null,
              null)) {
        raceCtrl.configureLaptopUpdater(
            slowUpdater, runningJar, List.of("--tray"), false, false, null);
        // Background check-and-stage skips while busySyncing without touching HTTP.
        raceCtrl.setBusySyncing(true);
        raceCtrl.submitCheckAndStageLaptopUpdateIfIdle().get(5, TimeUnit.SECONDS);
        assertEquals(1L, inHttp.getCount(), "Background stage skipped while busySyncing");
        raceCtrl.setBusySyncing(false);

        Path rStaged = GitHubReleaseUpdater.stagedJarPathFor(runningJar);
        Files.write(rStaged, v2Bytes);
        raceCtrl
            .laptopUpdateStore()
            .recordStaged(
                "2027.1.0",
                v1Sha,
                GitHubReleaseUpdater.DEFAULT_REPO,
                new LaptopUpdateStateStore.StagedRelease(
                    "2027.2.0",
                    "v2027.2.0",
                    v2Sha,
                    rStaged.toString(),
                    clock.get(),
                    GitHubReleaseUpdater.DEFAULT_REPO));
        Future<?> inFlightStage = raceCtrl.submitStageLaptopUpdate(false, null);
        assertTrue(inHttp.await(5, TimeUnit.SECONDS), "Stage reached HTTP call");
        assertTrue(
            !raceCtrl.submitInstallStagedLaptopUpdate(false).get(5, TimeUnit.SECONDS),
            "Install rejected while stage holds shared update gate");
        assertEquals(0, raceHandoffs.get(), "No swap helper spawned while stage is in flight");
        releaseHttp.countDown();
        inFlightStage.get(5, TimeUnit.SECONDS);
      }
    }

    // CLI --check-update and --self-update preserve installedSha256, ignore non-JAR preflight as
    // check failure, write PendingSwap, and verify on --version relaunch.
    Path cliState = temp.resolve("cli-state");
    LaptopUpdateStateStore cliStore = new LaptopUpdateStateStore(cliState, clock::get);
    cliStore.recordOnlineCheck(
        "2027.1.0",
        v1Sha,
        GitHubReleaseUpdater.DEFAULT_REPO,
        CheckStatus.UP_TO_DATE,
        "2027.1.0",
        "v2027.1.0");
    boolean nonJarThrew = false;
    try {
      FluxTrayMain.executeSelfUpdateWith(updater, null, cliState, clock::get);
    } catch (IllegalStateException expected) {
      nonJarThrew = true;
    }
    assertTrue(nonJarThrew, "CLI --self-update rejects non-JAR run");
    assertEquals(
        CheckStatus.UP_TO_DATE,
        cliStore.load().orElseThrow().checkStatus(),
        "Non-JAR --self-update does not overwrite checkStatus with CHECK_FAILED");
    httpMode.set("OFFLINE");
    boolean cliThrew = false;
    try {
      FluxTrayMain.executeCheckUpdateWith(updater, cliState, clock::get);
    } catch (IOException expected) {
      cliThrew = true;
    }
    assertTrue(cliThrew, "CLI --check-update throws when offline");
    LaptopUpdateState cliOff = cliStore.load().orElseThrow();
    assertEquals(
        CheckStatus.OFFLINE_OR_UNREACHABLE, cliOff.checkStatus(), "CLI persists offline status");
    assertEquals(v1Sha, cliOff.installedSha256(), "CLI offline error preserves installedSha256");
    httpMode.set("V2");
    assertEquals(0, FluxTrayMain.executeCheckUpdateWith(updater, cliState, clock::get), "CLI ok");
    assertEquals(
        CheckStatus.UPDATE_AVAILABLE,
        cliStore.load().orElseThrow().checkStatus(),
        "CLI persists UPDATE_AVAILABLE");
    Files.write(runningJar, v1Bytes);
    assertEquals(
        0,
        FluxTrayMain.executeSelfUpdateWith(updater, runningJar, cliState, clock::get),
        "CLI --self-update stages and schedules");
    assertTrue(cliStore.load().orElseThrow().pendingSwap() != null, "CLI wrote PendingSwap");
    Files.write(runningJar, v2Bytes);
    FluxTrayMain.verifyPendingCliRelaunchIfPresent(cliState, "2027.2.0", runningJar, clock::get);
    assertEquals(
        RelaunchStatus.VERIFIED,
        cliStore.load().orElseThrow().relaunchStatus(),
        "CLI --version verifies pending relaunch");
  }

  private static Path writeJarWithVersion(Path dest, String version, String marker)
      throws IOException {
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(dest))) {
      zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      zos.write(
          ("Manifest-Version: 1.0\r\nImplementation-Version: " + version + "\r\n\r\n")
              .getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("frc/flux/tray/FluxTrayMain.class"));
      zos.write(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("marker.txt"));
      zos.write(marker.getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }
    return dest;
  }

  private static Path writeExec(Path path, String script) throws IOException {
    Files.writeString(path, script, StandardCharsets.UTF_8);
    path.toFile().setExecutable(true);
    return path;
  }

  private static void runPosixScript(Path scriptFile, String content) throws Exception {
    Files.writeString(scriptFile, content, StandardCharsets.UTF_8);
    Process p = new ProcessBuilder("/bin/sh", scriptFile.toString()).start();
    assertTrue(p.waitFor(15, TimeUnit.SECONDS), "POSIX swap script finished: " + scriptFile);
    assertEquals(0, p.exitValue(), "POSIX swap script exited 0: " + scriptFile);
  }
}
