package frc.flux.tray;

import frc.flux.tray.DriveWatcher.ActionType;
import frc.flux.tray.DriveWatcher.PollOutcome;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.PullOptions;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxSystemSnapshot;
import frc.lib.fluxfig.FluxSystemSnapshot.CanInterfaceStats;
import frc.lib.fluxfig.FluxSystemSnapshot.WatchDecision;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;

/**
 * Comprehensive verification suite for {@code FluxTray.jar} covering M1.6–M4.1 contracts: safety
 * lockout, Ports/Adapters/Contracts SSH transport, rollback, tuning, FMS pit sync, headless tray
 * controller, DriveWatcher durability, CLI parsing, and 14 watch metrics.
 */
public final class FluxTrayTest {

  private static final LongSupplier CLOCK = System::currentTimeMillis;

  private static final List<Path> TEMP_DIRS = new ArrayList<>();

  static Path createTempDir(String prefix) throws IOException {
    Path dir = Files.createTempDirectory(prefix);
    TEMP_DIRS.add(dir);
    return dir;
  }

  private static void cleanupTempDirs() {
    for (Path dir : TEMP_DIRS) {
      if (dir != null && Files.exists(dir)) {
        try (Stream<Path> walk = Files.walk(dir)) {
          walk.sorted(Comparator.reverseOrder())
              .forEach(p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
              });
        } catch (IOException ignored) {
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    try {
      List<RunnableTest> suites =
          List.of(
              FluxTrayTest::testSafetyLockoutAndAbort,
              FluxTrayTest::testPackageDeployAndRollbackRing,
              FluxTrayTest::testPracticeAndFmsCaptureSyncWorkflow,
              FluxTrayTest::testHealthyAndAnomalousSystemSnapshots,
              FluxTrayTest::testFluxFigTuningModeSwitchAndVersionPromotion,
              FluxTrayTest::testNt4WebSocketLiveLockoutAndOncePerDisableAutoPull,
              FluxTrayTest::testRoboRioRobotCommandAtomicDeployRestartAndRobotStateLockout,
              FluxTrayTest::testDriveWatcherIncrementalLedgerDsLogFilterAtomicZipAndRealWavAudio,
              FluxTrayTest::testSshTransportBlocksOnEnabledHeartbeatAndQuotesRemotePaths,
              FluxTrayTest::testNt4IdleTimeoutReconnectsAndDisconnectClearsDisplayedStatus,
              FluxTrayTest::testUtcRobotLogNamesAndLocalDsLogWindowWithMtimeGuard,
              FluxTrayTest::testTrayActionCoordinatorSerializesDrivePollsAndOnlySetsBusyOnTransfer,
              FluxTrayTest::testAudioRecorderReEnableInsideDebriefClosesRun1AndStartsRun2,
              FluxTrayTest::testUsbLogRootDeduplicationAndUsbRunMetaHydration,
              FluxTrayTest::testDriveWatcherStatePersistenceRejectedLatchPartialConfigsAndDebounce,
              FluxTrayTest::testFailedPullKeepsMentorAudio,
              FluxTrayTest::testManualRestoreStablePullsLogsFirst,
              FluxTrayTest::testZipBuiltInTempBeforeMoveAndAudioFailureNotifies,
              FluxTrayTest::testMalformedManifestFailsClosedAndRollbackChecksDeployCopy,
              FluxTrayTest::testTruncatedMsgPackFrameNeverMarksDisabled,
              FluxTrayTest::testSshBinaryStreamingAndBusyBoxHeartbeatGuardViaRealShell,
              FluxTrayTest::testGitHubReleaseUpdaterIntegritySafetyLockoutAndRealPosixSwap,
              FluxTrayTest::testInspectRobotCodeDistinguishesLegacyFromFlux2027,
              FluxTrayTest::testHb08SshAsyncStdinLockoutExit42AndTimeout,
              FluxTrayTest::testHb09AudioSpoolBeforeSshFailureAndAutoStopCaps,
              FluxTrayTest::testHb10AudioZeroByteReadSpinExitsQuicklyAndNotifies,
              FluxTrayTest::testHb11SshStreamingBinaryDownloadDirectToDisk,
              FluxTrayTest::testHb12UpdaterOptInTimeoutSemVerTransientRetryAndWindowsQuoting,
              FluxTrayTest::testHb13SingleInstanceLockContentionAndRelease,
              FluxTrayTest::testHb14LockedDriverStationLogSkippedWithoutAbortingPull,
              FluxTrayTest::testHb15DriveWatcherCachesValidationAndBacksOffWhenUnreachable,
              FluxTrayTest::testCrashBootRecoveryAllowsDeployAndRestoreWhenNoRobotJvmRunning,
              FluxTrayTest::testPreDeployAndPreRestoreLogPullFailureIsNonFatalExceptLockout,
              FluxTrayTest::testReadDiagnosticsUsesBusyBoxSafeDfKilobytes,
              FluxTrayTest::testDriveWatcherOfflineSyncAndPerRobotMultiChassisUpdates,
              FluxTrayTest::testFailedDeployBacksOffAndRotatesRollbackRingOnce,
              FluxTrayTest::testUnidentifiedRobotIsNotDeployedUnderGuessedName,
              FluxTrayTest
                  ::testM130SwitchConfigPresetsLiveTuningTunedSnapshotPosixPathAndRestoreStable,
              FluxTrayTest::testR1LockoutConcurrencyNt4DisconnectAndSnapshotLockoutRethrow,
              FluxTrayTest
                  ::testR2ConfigSwitcherNoPrevStablePresetToPresetHashParityAndJarShaIntegrity,
              FluxTrayTest
                  ::testR3SshLockoutMutantsCreatedDirsPoisoningOfflineStallAndSystemCoreRestart,
              FluxTrayTest::testSwitchConfigKeepsPushedCsvConfig,
              FluxTrayTest::testDeployWarnsWhenPackageConfigDiffersFromLive,
              FluxTrayTest::testSnapshotAuditPrintsNoDataForFailedCapture,
              FluxTrayTest::testCliVerbIsPositionIndependent,
              FluxTrayTest::testSshCommandStringsQuoteSpacesAndInlineGuard,
              FluxTrayTest::testTrayControllerSerializesPollAndPull,
              FluxTrayTest::testDeployReadsGradleWrittenManifestFixture,
              FluxTrayTest::testStableManifestWithZeroHashesIsRejected,
              FluxTrayTest::testLiveTuningPreservesActiveBehavioralPresetName,
              FluxTrayTest::testFailedDeployAcrossRestartsPreservesRollbackRingSlots,
              FluxTrayTest::testConfigSwitchBlockedByStrictValidationAndEnabledHeartbeat,
              FluxTrayTest::testEmptyCodeWithoutPrevStableNotifiesAndKeepsState,
              FluxTrayTest::testTransientValidationIoErrorIsRetriedNotLatched,
              FluxTrayTest::testMultiRobotIdenticalDropAndAlignedEmptyConfigsDebounce,
              FluxTrayTest::testAudioRecorderFallbackFormatNegotiation,
              FluxTrayTest::testPipelineCrossVolumePartMoveDedupFmsSyncAndUnmodifiedRobotRunMeta,
              FluxTrayTest::testStateFileErrorsReportedOnceAndCliMainExecution,
              FluxTrayTest::testPt22RecoveryRestoreUnblocksBootCrashWhileBlockingEnabledAndFms,
              FluxTrayTest
                  ::testBootstrapRoboRioInstallsKeyWritesIdentityRestartsAndSeedsStablePackage,
              FluxTrayTest::testUt01PackageDropAfterCsvPushWarnsClearsStateAndRepushesConfigs,
              FluxTrayTest::testUt07RejectsUnknownAndContradictingRobotIdentitiesBeforeSsh,
              FluxTrayTest::testUt06InterruptRecoveryUt09BuildBatAndSc12DefaultLoop,
              TrayMenuActionsTest::testRollbackSlotsAndActivePreservation,
              TrayMenuActionsTest::testProfileOverlayDiscovery,
              TrayMenuActionsTest::testTrayControllerMenuActionsAndPause,
              TrayMenuActionsTest::testBootstrapConsoleScriptAndValidation,
              TrayMenuActionsTest::testHeadlessFilesHaveNoGuiImports,
              TrayMenuActionsTest::testWindowsSshQuotingAndHeartbeatMarkerValidation,
              TrayMenuActionsTest::testAtomicDirectorySwapHandlesUnremovableBackupDir,
              TrayMenuActionsTest::testBootstrapEmitsOrderedProgressSteps,
              TrayMenuActionsTest::testSetupScriptBroadensPhoenixTunerXDetection,
              FmsPitSyncTest::testFmsLockoutStateMachineAutoTeleopDisconnectAndIdle,
              FmsPitSyncTest::testFieldCaptureSpoolsAudioUsesStateDirAndRejectsTraversal,
              FmsPitSyncTest::testPitSyncMatchesByTimestampIsolatesRunsAndPreservesPending,
              FmsPitSyncTest::testPitSyncKeepsPendingWhenZipPublishFailsAndHonorsLogsDirCli,
              FmsPitSyncTest::testTrayControllerAutoCaptureAutoSyncPriorityBackoffAndLockout,
              TrayP0UsabilityTest::testAttemptJournalLifecycleSanitizationCrashRecoveryAndFullDisk,
              TrayP0UsabilityTest::testProblemReportStoreSanitizationQueueCopyVerifyDedupAndUsb,
              TrayP0UsabilityTest::testTruthfulStatusLabelsDebriefAndPersistentDisconnectReceipt,
              TrayP0UsabilityTest
                  ::testDriveWatcherStagedDefaultPartialEmptyBackupHoldAndPostRestartVerify,
              TrayP0UsabilityTest
                  ::testFmsPitSyncTiedTimestampsIdentityMatchEvidenceVerifyAndZeroDup,
              TrayPracticeUxTest::testTrayUx09PlainPresetsSpeedCapsVerificationAndResetVsRestore,
              TrayPracticeUxTest::testTrayUx10FindRunMetadataAndRetryOnlyMissing,
              TrayPracticeUxTest::testTrayUx12AlertGroupingDisableSurfaceAndMicLevelCheck,
              TraySetupAndLaptopTest::testTrayUx07StandaloneLaptopLauncherAndPs51Contract,
              TraySetupAndLaptopTest::testTrayUx08GuidedSetupTargetGuardCancellationAndPersistence,
              TrayLaptopUpdateTest::testTrayUx06SeparatedLaptopUpdatesStageVerifyAndRecover,
              TrayLabelsTest::testTrayUx11UiLabelsCatalogAndSingleSource,
              TraySetupAndLaptopTest::testUt05PlatformAndPostHeartbeatPrevStablePromotion,
              TraySetupAndLaptopTest::testReview13FullInitializationAndDiagnostics,
              TraySetupAndLaptopTest::testGetReadyRepairPlanGates,
              TraySetupAndLaptopTest::testSessionNotesWizardProgressAndBatchedL1L2,
              TrayP0UsabilityTest::testBlocksSessionUpdatesDiagnosticsIncrementalPullAndAsyncAudio,
              TraySetupAndLaptopTest::testCuj1aGetReadyAndCuj1bInitRepairContracts,
              TrayStudentPracticeTest::testStudentGetReadySimulatedControllerGapsAndReadOnly,
              TrayStudentPracticeTest::testOfflineStudentWorkflowAndBaselineRestore);
      int ran = 0;
      for (RunnableTest suite : suites) {
        suite.run();
        ran++;
      }
      System.out.println("FluxTrayTest: ALL " + ran + " SUITES PASSED");
    } finally {
      cleanupTempDirs();
    }
  }

  @FunctionalInterface
  private interface RunnableTest {
    void run() throws Exception;
  }

  private static void testSafetyLockoutAndAbort() {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    assertEquals(-1L, lockout.lastDisabledTimestampMs(), "Initial lastDisabledTimestampMs is -1L");
    assertTrue(
        !lockout.isReadyForAutoLogPull(10_000L),
        "Idle robot without Enabled -> Disabled transition must NOT trigger auto-pull");

    // Observe Enabled -> Disabled transition at t=1_000ms.
    lockout.updateState(true, false, 500L);
    lockout.updateState(false, false, 1_000L);
    assertTrue(
        !lockout.isReadyForAutoLogPull(2_500L), "Must wait 3.0s after Disable before log pull");
    assertTrue(lockout.isReadyForAutoLogPull(4_100L), "Ready for log pull after >= 3.0s Disabled");
    assertTrue(lockout.claimAutoLogPull(4_100L), "First auto-pull claim succeeds once");
    assertTrue(
        !lockout.claimAutoLogPull(4_200L), "Second auto-pull claim blocked for same disable");
    assertTrue(
        !lockout.isReadyForAutoLogPull(5_000L), "Auto-pull not ready again until next Enable");

    // Start a transfer while Disabled, then transition to Enabled -> transfer must abort
    // immediately.
    lockout.beginTransferOrThrow("deployPackage");
    assertEquals(1, lockout.activeTransferCount(), "1 active transfer");
    lockout.updateState(true, false, 5_000L);
    assertEquals(0, lockout.activeTransferCount(), "Active transfer cleared on Enable");
    assertEquals(1, lockout.abortedTransferCount(), "Aborted count incremented on Enable");

    boolean threwOnEnabled = false;
    try {
      lockout.beginTransferOrThrow("pushConfig");
    } catch (IllegalStateException expected) {
      threwOnEnabled = true;
    }
    assertTrue(threwOnEnabled, "Must block transfers while Enabled");

    lockout.updateState(false, true, 10_000L);
    boolean threwOnFms = false;
    try {
      lockout.beginTransferOrThrow("pullLogs");
    } catch (IllegalStateException expected) {
      threwOnFms = true;
    }
    assertTrue(threwOnFms, "Must block transfers while attached to FMS");
  }

  private static void testPackageDeployAndRollbackRing() throws IOException {
    Path temp = createTempDir("fluxtray-deploy-test-");
    MockRobotServer server = new MockRobotServer(temp.resolve("robot"), "systemcore-2027");
    server.setSimulateRebootOnRestart(true);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, CLOCK);
    PackageDeployer deployerA = new PackageDeployer(lockout, "pit-laptop-A", CLOCK);
    PackageDeployer deployerB = new PackageDeployer(lockout, "pit-laptop-B", CLOCK);

    Path validConfigs = createSampleFluxFigConfigs(temp.resolve("configs-valid"), "can_s0", 60.0);
    Path pathPlannerDir = validConfigs.resolve("pathplanner/paths");
    Files.createDirectories(pathPlannerDir);
    Files.writeString(
        pathPlannerDir.resolve("Shop_Center_Shuttle.path"),
        "{\"version\":\"2025.0\",\"waypoints\":[]}",
        StandardCharsets.UTF_8);
    Path jarV1 = writeMinimalJar(temp.resolve("v1.jar"), "STABLE_JAR_V1_BYTES");
    Path jarV2Exp = writeMinimalJar(temp.resolve("v2-exp.jar"), "EXP_STUDENT_JAR_V2_BYTES");
    String validCfgSha = configShaOf(validConfigs);

    Path pkgStableV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1.fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1",
                "systemcore-2027",
                "STABLE",
                "1111111",
                false,
                validCfgSha,
                "pit-laptop-A"),
            jarV1,
            validConfigs);

    deployerA.deployPackage(pkgStableV1, robot, false);
    assertEquals(
        "STABLE_JAR_V1_BYTES",
        readJarMarker(server.rootDir().resolve("frcUserProgram.jar")),
        "Active JAR is STABLE v1");
    assertEquals(
        "STABLE_JAR_V1_BYTES",
        readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "prev_stable.jar saved");
    assertEquals(
        "{\"version\":\"2025.0\",\"waypoints\":[]}",
        robot.readRemoteText("deploy/pathplanner/paths/Shop_Center_Shuttle.path"),
        "deploy/pathplanner/** recursively deployed from .fluxpkg.zip");
    assertEquals(1, server.restartCount(), "Robot restarted after deploy");

    Path pkgExpV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXP_v2.fluxpkg.zip"),
            new PackageManifest(
                "EXP_v2",
                "systemcore-2027",
                "EXPERIMENTAL",
                "2222222",
                true,
                validCfgSha,
                "pit-laptop-B"),
            jarV2Exp,
            validConfigs);

    boolean overwriteBlocked = false;
    try {
      deployerB.deployPackage(pkgExpV2, robot, false);
    } catch (IllegalStateException expected) {
      overwriteBlocked = true;
    }
    assertTrue(overwriteBlocked, "Pre-deploy overwrite guard must block second laptop by default");

    deployerB.deployPackage(pkgExpV2, robot, true);
    assertEquals(
        "EXP_STUDENT_JAR_V2_BYTES",
        readJarMarker(server.rootDir().resolve("frcUserProgram.jar")),
        "Active JAR updated to EXPERIMENTAL v2");
    assertEquals(
        "STABLE_JAR_V1_BYTES",
        readJarMarker(server.rootDir().resolve("jars/prev_1.jar")),
        "prev_1.jar holds previous STABLE v1");
    assertEquals(
        "STABLE_JAR_V1_BYTES",
        readJarMarker(server.rootDir().resolve("jars/prev_stable.jar")),
        "prev_stable.jar remains untouched by EXPERIMENTAL deploy");
    assertEquals(2, server.restartCount(), "Robot restarted after second deploy");

    deployerB.restoreStable(robot);
    assertEquals(
        "STABLE_JAR_V1_BYTES",
        readJarMarker(server.rootDir().resolve("frcUserProgram.jar")),
        "Restore STABLE restored STABLE v1");
    assertEquals(3, server.restartCount(), "Robot restarted after Restore STABLE");

    Path badConfigs = createSampleFluxFigConfigs(temp.resolve("configs-bad"), "can_s1", 120.0);
    ConfigSwitcher switcherA = new ConfigSwitcher(lockout);
    boolean badConfigBlocked = false;
    try {
      switcherA.pushFluxFigConfigs(badConfigs, "COMP_2027", robot);
    } catch (IllegalStateException expected) {
      badConfigBlocked = true;
    }
    assertTrue(
        badConfigBlocked, "FluxFig safety gate must block odd CAN port can_s1 and 120A stator");
  }

  private static void testPracticeAndFmsCaptureSyncWorkflow() throws IOException {
    Path temp = createTempDir("fluxtray-run-test-");
    Path hubDir = temp.resolve("FLUX-10413-Hub");
    Path stateDir = temp.resolve("state");
    createSampleFluxFigConfigs(hubDir.resolve("configs"), "can_s0", 60.0);
    Path dsLogDir = temp.resolve("ds-logs");
    Files.createDirectories(dsLogDir);
    Files.writeString(
        dsLogDir.resolve("2027_02_18_16_08_00.dslog"), "DSLOG_BYTES", StandardCharsets.UTF_8);

    MockRobotServer server = new MockRobotServer(temp.resolve("robot"), "systemcore-2027");
    server.seedSimulatedMatchLogs("2027-02-18_16-08-12");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(hubDir, stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);

    lockout.updateState(true, false, 1_000L);
    audio.onRobotStateChanged(true, 1_000L);
    lockout.updateState(false, false, 150_000L);
    audio.onRobotStateChanged(false, 150_000L);

    Path usbMirror = temp.resolve("FLUXLOGS_USB");
    CompletedRunBundle practiceRun =
        pipeline.pullRun(
            new PullOptions(
                "2027-02-18_16-08-12_COMP_2027",
                "COMP_2027",
                "88b120c",
                "a1b2c3d4",
                dsLogDir,
                null,
                null,
                usbMirror,
                165_000L,
                true,
                false,
                false),
            robot);

    assertEquals("COMPLETE", practiceRun.syncStatus(), "Practice run is immediately COMPLETE");
    assertTrue(
        practiceRun.zipArchive() != null
            && Files.isRegularFile(practiceRun.zipArchive())
            && practiceRun.zipArchive().getFileName().toString().startsWith("match-logs_")
            && practiceRun.zipArchive().getFileName().toString().endsWith("_COMP_2027.zip")
            && Files.size(practiceRun.zipArchive()) > 200,
        "Default match-logs_<date>_<time>_COMP_2027.zip packaged by default");
    String robotMetaInZip =
        readZipEntryText(
            practiceRun.zipArchive(),
            "2027-02-18_16-08-12_COMP_2027/" + FluxContracts.RUN_META_FILENAME);
    assertTrue(
        robotMetaInZip.contains("\"gitSha\": \"abcdef12\"")
            && robotMetaInZip.contains("\"bootTimestampIso\": \"2027-02-18T16:08:00Z\""),
        "Robot run-meta.json preserved unmodified inside ZIP");
    String trayMetaInZip =
        readZipEntryText(
            practiceRun.zipArchive(),
            "2027-02-18_16-08-12_COMP_2027/" + FluxContracts.TRAY_RUN_META_FILENAME);
    FluxContracts.RunMeta parsedContract = FluxContracts.RunMeta.fromJson(trayMetaInZip);
    assertEquals("COMP_2027", parsedContract.robotId(), "tray-run-meta robotId=COMP_2027");
    assertEquals("a1b2c3d4", parsedContract.configSha256(), "tray-run-meta configSha256");
    assertEquals(5, parsedContract.loopPeriodMs(), "tray-run-meta loopPeriodMs=5");
    assertEquals(FluxContracts.SOURCE_ROBOT, parsedContract.robotIdSource(), "robotIdSource=robot");
    assertTrue(
        readZipEntryText(
                practiceRun.zipArchive(),
                "2027-02-18_16-08-12_COMP_2027/" + FluxContracts.SYSTEM_SNAPSHOT_FILENAME)
            .contains("[PLATFORM]"),
        "system-snapshot.txt saved in practice run ZIP");
    assertTrue(
        Files.isRegularFile(usbMirror.resolve(practiceRun.zipArchive().getFileName())),
        "USB mirror received completed .zip archive");

    Path customOutDir = temp.resolve("custom-export-dir");
    CompletedRunBundle customOutRun =
        pipeline.pullRun(
            new PullOptions(
                "2027-02-18_16-12-00_COMP_2027",
                "COMP_2027",
                "88b120c",
                "a1b2c3d4",
                dsLogDir,
                customOutDir,
                "my-custom-bundle.zip",
                null,
                165_000L,
                false,
                false,
                false),
            robot);
    assertEquals(
        customOutDir.resolve("my-custom-bundle.zip"),
        customOutRun.zipArchive(),
        "Custom output directory and zip filename honored");
    assertTrue(
        Files.isRegularFile(customOutRun.zipArchive())
            && Files.size(customOutRun.zipArchive()) > 200,
        "Custom zip archive created and non-empty");

    server.setReachable(false);
    lockout.updateState(true, true, 200_000L);
    audio.onRobotStateChanged(true, 200_000L);
    lockout.updateState(false, false, 350_000L);
    audio.onRobotStateChanged(false, 350_000L);

    CompletedRunBundle fieldCapture =
        pipeline.captureFieldSideFmsRun(
            "2027-03-20_Qual-14_COMP_2027", "COMP_2027", "88b120c", "a1b2c3d4", dsLogDir);
    assertEquals(
        "PENDING_ROBOT_LOGS",
        fieldCapture.syncStatus(),
        "Field-side FMS capture marked PENDING_ROBOT_LOGS");

    server.setReachable(true);
    server.seedSimulatedMatchLogs("Qual14");
    List<CompletedRunBundle> synced = pipeline.syncPendingFmsRuns(robot);
    assertEquals(1, synced.size(), "Synced 1 pending FMS match run in pit");
    assertEquals("COMPLETE", synced.get(0).syncStatus(), "Pending FMS run upgraded to COMPLETE");
    String syncedTrayMeta =
        Files.readString(
            synced.get(0).runDir().resolve(FluxContracts.TRAY_RUN_META_FILENAME),
            StandardCharsets.UTF_8);
    assertTrue(
        syncedTrayMeta.contains("\"robotId\": \"COMP_2027\"")
            && syncedTrayMeta.contains("\"loopPeriodMs\": 5")
            && syncedTrayMeta.contains("\"bootTimestampIso\": \"2027-02-18T16:08:00Z\""),
        "Pit-synced FMS tray-run-meta.json merges robot boot metadata");
    assertTrue(
        Files.isRegularFile(synced.get(0).runDir().resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME)),
        "system-snapshot.txt added during pit sync");
    assertTrue(
        synced.get(0).zipArchive() != null
            && Files.isRegularFile(synced.get(0).zipArchive())
            && synced.get(0).zipArchive().getFileName().toString().startsWith("match-logs_")
            && synced.get(0).zipArchive().getFileName().toString().endsWith("_COMP_2027.zip")
            && Files.size(synced.get(0).zipArchive()) > 200,
        "Pit-synced FMS run also packaged into match-logs_<date>_<time>_COMP_2027.zip");
    audio.close();
  }

  private static void testHealthyAndAnomalousSystemSnapshots() {
    FluxSystemSnapshot healthy = FluxSystemSnapshot.healthySystemCoreBaseline();
    String serialized = healthy.serialize();
    FluxSystemSnapshot reparsed = FluxSystemSnapshot.parse(serialized);
    List<WatchDecision> healthyDecisions = reparsed.evaluate();
    assertEquals(0, healthyDecisions.size(), "Healthy SystemCore snapshot must have 0 warnings");

    FluxSystemSnapshot stressed =
        new FluxSystemSnapshot(
            "SYSTEMCORE",
            "SystemCore-10413",
            "6.6.47-rt39-v8-16k+",
            612.0,
            5.0,
            2.10,
            7.85,
            16.40,
            18.50,
            2.15,
            0.90,
            3.40,
            0.40,
            88.5,
            14.0,
            68.0,
            29.5,
            2.5,
            6.8,
            95_000L,
            82_000L,
            83.5,
            1800.0,
            0x50005,
            3.85,
            9,
            42.0,
            3,
            280.0,
            31.0,
            0.68,
            6.5,
            19.4,
            740L,
            List.of(
                new CanInterfaceStats(
                    "can_s0", 380_000L, 90_000L, 14L, 0L, 6L, 0, 0, "ERROR-ACTIVE"),
                new CanInterfaceStats("can_s1", 1_200L, 400L, 0L, 0L, 0L, 0, 0, "ERROR-ACTIVE"),
                new CanInterfaceStats(
                    "can_s2", 140_000L, 45_000L, 0L, 0L, 0L, 19, 1, "ERROR-PASSIVE")));

    List<WatchDecision> decisions = FluxSystemSnapshot.parse(stressed.serialize()).evaluate();
    assertTrue(
        decisions.size() >= 14,
        "Expected all 14+ watch metric decisions to fire, got " + decisions.size());
  }

  private static void testFluxFigTuningModeSwitchAndVersionPromotion() throws IOException {
    Path temp = createTempDir("fluxtray-tuning-promote-");
    Path hubDir = temp.resolve("FLUX-10413-Hub");
    Path stateDir = temp.resolve("state");
    Path hubConfigs = createSampleFluxFigConfigs(hubDir.resolve("configs"), "can_s0", 60.0);
    Path dsLogDir = temp.resolve("ds-logs");
    Files.createDirectories(dsLogDir);

    MockRobotServer server = new MockRobotServer(temp.resolve("robot"), "systemcore-2027");
    server.seedSimulatedMatchLogs("2027-02-19_10-00-00");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);

    String initialSha =
        switcher.pushFluxFigConfigs(hubConfigs, "COMP_2027", FluxFig.Mode.PRODUCTION, robot);
    int restartsAfterPush = server.restartCount();
    FluxFig.ActiveProfileDirective tuningDirective =
        switcher.switchActiveMode("COMP_2027", FluxFig.Mode.TUNING, initialSha, robot);
    assertEquals(FluxFig.Mode.TUNING, tuningDirective.mode(), "Switched robot to Mode.TUNING");
    assertEquals("COMP_2027", tuningDirective.profile(), "Retained active profile COMP_2027");
    assertEquals(restartsAfterPush + 1, server.restartCount(), "switchActiveMode restarts JVM");

    FluxFig.InMemoryTuningBackend backend = new FluxFig.InMemoryTuningBackend();
    FluxFig robotFig = FluxFig.loadTuning(hubConfigs, "COMP_2027", backend);
    robotFig.registerTunableParameters("maxLinearSpeedMps");
    robotFig.bindTable("mechanisms", "COMP_2027", FluxFig.MechanismSpec.class);
    backend.putFromDashboard("/FluxFig/Tuning/parameters/maxLinearSpeedMps", "3.25");
    backend.putFromDashboard("/FluxFig/Tuning/mechanisms/Elevator/kP", "3.25");
    int changed = robotFig.pollTuning();
    assertEquals(2, changed, "2 dashboard tunables updated on robot");
    robot.writeRemoteText(
        FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, robotFig.getEffectiveSnapshot());

    lockout.updateState(true, false, 1_000L);
    lockout.updateState(false, false, 1_500L);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(hubDir, stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    CompletedRunBundle run =
        pipeline.pullRun(
            new PullOptions(
                "2027-02-19_10-00-00_COMP_2027",
                "COMP_2027",
                "88b120c",
                initialSha,
                dsLogDir,
                null,
                null,
                null,
                5_000L,
                true,
                false,
                false),
            robot);
    assertTrue(
        readZipEntryText(run.zipArchive(), "2027-02-19_10-00-00_COMP_2027/tuned-snapshot.txt")
            .contains("maxLinearSpeedMps"),
        "Post-run auto-pull safety net archived tuned-snapshot.txt");

    FluxFig.ReleaseEntry release =
        switcher.promoteRemoteTuningSnapshot(
            hubConfigs, "student-alex", "Dialed Elevator kP", robot);
    assertEquals("v1", release.version(), "First promoted release is v1");
    assertTrue(
        !release.configSha256().equals(initialSha), "Promoted release has updated ConfigSHA256");
    assertTrue(
        !robot.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
        "Remote /tmp/fluxfig-tuned-snapshot.txt deleted after promotion");

    FluxFig reloadedHub = FluxFig.load(hubConfigs, "COMP_2027");
    assertEquals(
        3.25, reloadedHub.getDouble("maxLinearSpeedMps"), "Promoted maxLinearSpeedMps=3.25 in CSV");
    assertEquals(
        3.25,
        reloadedHub.getMechanismSpec("COMP_2027", "Elevator").kP(),
        "Promoted Elevator.kP=3.25 in mechanisms.csv");

    FluxFig.ActiveProfileDirective postPromoteDirective =
        FluxFig.parseActiveProfileDirective(
            robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE));
    assertEquals(
        FluxFig.Mode.PRODUCTION,
        postPromoteDirective.mode(),
        "Robot locked back to Mode.PRODUCTION after promotion");
    assertEquals(
        release.configSha256(),
        postPromoteDirective.expectedConfigSha256(),
        "Robot active-profile.txt points to promoted v1 ConfigSHA256");
    audio.close();
  }

  private static void testNt4WebSocketLiveLockoutAndOncePerDisableAutoPull() throws Exception {
    AtomicLong fakeClockMs = new AtomicLong(10_000L);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    AtomicInteger abortCallbacks = new AtomicInteger(0);
    lockout.addAbortListener(abortCallbacks::incrementAndGet);

    CountDownLatch enabledObserved = new CountDownLatch(1);
    CountDownLatch disabledObserved = new CountDownLatch(1);

    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      int port = server.getLocalPort();
      Thread mockServer =
          new Thread(
              () -> {
                try (Socket client = server.accept()) {
                  performWsServerHandshake(client);
                  OutputStream out = client.getOutputStream();
                  String announce =
                      "[{\"method\":\"announce\",\"params\":{\"name\":\"/FMSInfo/FMSControlData\",\"id\":7,\"type\":\"int\",\"properties\":{}}}]";
                  sendWsFrame(out, 0x01, announce.getBytes(StandardCharsets.UTF_8));
                  // Send Enabled + DS attached (0x21).
                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 1_000_000L, 0x21));
                  enabledObserved.await(3, TimeUnit.SECONDS);
                  // Advance clock and transition to Disabled + DS attached (0x20).
                  fakeClockMs.set(20_000L);
                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 2_000_000L, 0x20));
                  disabledObserved.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
              },
              "mock-nt4-ws-server");
      mockServer.setDaemon(true);
      mockServer.start();

      // Start an active transfer while idle -> must abort when NT4 reports Enabled.
      lockout.beginTransferOrThrow("in-flight-scp");
      assertEquals(1, lockout.activeTransferCount(), "Active transfer before NT4 Enable");

      try (Nt4RobotStateClient ntClient =
          new Nt4RobotStateClient(
              List.of("127.0.0.1"),
              port,
              lockout,
              (enabled, fms, word, host, ts) -> {
                if (enabled) {
                  enabledObserved.countDown();
                } else if (word == 0x20) {
                  disabledObserved.countDown();
                }
              },
              fakeClockMs::get)) {
        ntClient.start();
        assertTrue(enabledObserved.await(5, TimeUnit.SECONDS), "NT4 client received Enabled frame");
        assertTrue(lockout.isEnabled(), "Lockout entered Enabled from live NT4 frame");
        assertEquals(0, lockout.activeTransferCount(), "In-flight transfer aborted on NT4 Enable");
        assertTrue(abortCallbacks.get() >= 1, "Abort listener invoked on NT4 Enable");

        assertTrue(
            disabledObserved.await(5, TimeUnit.SECONDS), "NT4 client received Disabled frame");
        assertTrue(!lockout.isEnabled(), "Lockout returned to Disabled");
        assertEquals(20_000L, lockout.lastDisabledTimestampMs(), "Disabled timestamp recorded");

        assertTrue(
            !lockout.isReadyForAutoLogPull(22_000L), "Auto-pull blocked at +2.0s after Disable");
        assertTrue(
            lockout.isReadyForAutoLogPull(23_100L), "Auto-pull ready at +3.1s after Disable");
        assertTrue(
            lockout.claimAutoLogPull(23_100L), "Auto-pull claims exactly once after Disable");
        assertTrue(!lockout.claimAutoLogPull(24_000L), "Auto-pull does NOT fire a second time");
      }
    }
  }

  private static void testRoboRioRobotCommandAtomicDeployRestartAndRobotStateLockout()
      throws IOException {
    assertTrue(
        SshRobotTransport.ROBORIO_CANDIDATE_HOSTS.containsAll(
            List.of("10.104.13.2", "172.22.11.2", "roboRIO-10413-FRC.local")),
        "Multi-host roboRIO discovery list matches spec");
    assertEquals(15L, SshRobotTransport.COMMAND_TIMEOUT_SEC, "Command timeout is 15s");
    assertEquals(300L, SshRobotTransport.TRANSFER_TIMEOUT_SEC, "Transfer timeout is 300s");
    List<String> sshOpts = SshRobotTransport.buildSshOptions();
    assertTrue(
        sshOpts.stream().anyMatch(o -> o.startsWith("UserKnownHostsFile=")),
        "SSH options include OS-safe UserKnownHostsFile");
    assertTrue(!sshOpts.contains("-O"), "Never pass legacy -O option");

    String parsedJar =
        PackageDeployer.parseJarPathFromRobotCommand(
            "exec /usr/local/frc/JRE/bin/java -XX:+UseSerialGC -jar"
                + " /home/lvuser/Flux-RoboRIO-2027.jar\n");
    assertEquals(
        "Flux-RoboRIO-2027.jar", parsedJar, "Parsed exact GradleRIO JAR from robotCommand");

    Path temp = createTempDir("fluxtray-roborio-deploy-");
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);

    Path cfgV1 = createSampleFluxFigConfigs(temp.resolve("cfg-v1"), "Drivetrain", 60.0);
    Files.writeString(cfgV1.resolve("marker.txt"), "DEPLOY_V1_MARKER", StandardCharsets.UTF_8);
    Path jarV1 = writeMinimalJar(temp.resolve("fuel-v1.jar"), "ROBORIO_STABLE_V1");
    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1",
                "roborio-2026",
                "STABLE",
                "aaa1111",
                false,
                configShaOf(cfgV1),
                "boris"),
            jarV1,
            cfgV1);

    deployer.deployPackage(pkgV1, rio, true);
    assertEquals(
        "ROBORIO_STABLE_V1",
        readJarMarker(rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Deployed onto exact robotCommand JAR target Flux-RoboRIO-2027.jar");
    assertTrue(
        !rio.remoteFileExists("frcUserProgram.jar"),
        "Did NOT write mismatched frcUserProgram.jar when robotCommand targets"
            + " Flux-RoboRIO-2027.jar");
    assertEquals(
        "DEPLOY_V1_MARKER",
        rio.readRemoteText("jars/prev_stable_deploy/marker.txt"),
        "deploy/ tree saved inside jars/prev_stable_deploy/");
    assertEquals(
        "Flux-RoboRIO-2027.jar", rioServer.lastRestartedJar(), "Restarted exact active JAR");
    assertEquals(1, rioServer.restartCount(), "Restart executed after deploy");

    // Dirty EXPERIMENTAL package must NOT overwrite prev_stable even if channel mistakenly says
    // STABLE.
    Path cfgV2 = createSampleFluxFigConfigs(temp.resolve("cfg-v2"), "Drivetrain", 60.0);
    Files.writeString(cfgV2.resolve("marker.txt"), "DEPLOY_V2_EXP_MARKER", StandardCharsets.UTF_8);
    Path jarV2 = writeMinimalJar(temp.resolve("fuel-v2-dirty.jar"), "ROBORIO_DIRTY_V2");
    Path pkgDirty =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXP_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_v2", "roborio-2026", "STABLE", "bbb2222", true, configShaOf(cfgV2), "boris"),
            jarV2,
            cfgV2);
    deployer.deployPackage(pkgDirty, rio, true);
    assertEquals(
        "ROBORIO_DIRTY_V2",
        readJarMarker(rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Live JAR is v2");
    assertEquals(
        "ROBORIO_STABLE_V1",
        readJarMarker(rioServer.rootDir().resolve("jars/prev_stable.jar")),
        "Dirty package did NOT overwrite jars/prev_stable.jar");
    assertEquals(
        "DEPLOY_V1_MARKER",
        rio.readRemoteText("jars/prev_stable_deploy/marker.txt"),
        "Dirty package did NOT overwrite jars/prev_stable_deploy/");

    // Restore STABLE must restore BOTH JAR and deploy/ and restart robot code.
    deployer.restoreStable(rio);
    assertEquals(
        "ROBORIO_STABLE_V1",
        readJarMarker(rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Restore STABLE restored exact robotCommand JAR");
    assertEquals(
        "DEPLOY_V1_MARKER",
        rio.readRemoteText("deploy/marker.txt"),
        "Restore STABLE restored matching deploy/ directory");
    assertEquals(3, rioServer.restartCount(), "Restart executed after Restore STABLE");

    // switchActiveMode with null profile must preserve detected robot identity FUEL (not
    // COMP_2027).
    FluxFig.ActiveProfileDirective dir =
        switcher.switchActiveMode(null, FluxFig.Mode.TUNING, configShaOf(cfgV1), rio);
    assertEquals("FUEL", dir.profile(), "switchActiveMode resolved FUEL rather than COMP_2027");

    // Robot-side /tmp/flux-robot-state ENABLED must block both deploy and log pull even if local
    // lockout is idle.
    rioServer.setRobotStateFile(true, false, "FUEL");
    boolean blockedByStateFile = false;
    try {
      switcher.pushFluxFigConfigs(cfgV1, null, rio);
    } catch (IllegalStateException expected) {
      blockedByStateFile =
          expected.getMessage().contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
    }
    assertTrue(blockedByStateFile, "Robot-side /tmp/flux-robot-state ENABLED blocks mutating push");

    lockout.updateState(false, false, CLOCK.getAsLong());
    boolean pullBlockedByStateFile = false;
    try {
      rio.downloadAllLogs(temp.resolve("blocked-pull"));
    } catch (IllegalStateException expected) {
      pullBlockedByStateFile =
          expected.getMessage().contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);
    }
    assertTrue(pullBlockedByStateFile, "Robot-side /tmp/flux-robot-state ENABLED blocks log pull");
  }

  private static void testDriveWatcherIncrementalLedgerDsLogFilterAtomicZipAndRealWavAudio()
      throws Exception {
    Path temp = createTempDir("fluxtray-drivewatcher-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsLogDir = temp.resolve("ds-logs");
    Path stateDir = temp.resolve("state");
    Path ledgerFile = stateDir.resolve(SyncedLedger.LEDGER_FILE_NAME);
    Path trayLogFile = stateDir.resolve("fluxtray.log");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsLogDir);

    long nowMs = Instant.parse("2026-11-20T18:00:00Z").toEpochMilli();
    DateTimeFormatter dsFmt = DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss", Locale.US);
    LocalDateTime nowLdt =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault());
    Path recentDs = dsLogDir.resolve(nowLdt.minusMinutes(1).format(dsFmt) + ".dslog");
    Path oldDs = dsLogDir.resolve(nowLdt.minusHours(3).format(dsFmt) + ".dslog");
    Files.writeString(recentDs, "RECENT_DSLOG", StandardCharsets.UTF_8);
    Files.writeString(oldDs, "OLD_SEASON_DSLOG", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(recentDs, FileTime.fromMillis(nowMs - 60_000L));
    Files.setLastModifiedTime(oldDs, FileTime.fromMillis(nowMs - 3L * 3600_000L));

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-20_17-59-30", "FUEL", "cafebabe");
    String rawRioSnap =
        "[PLATFORM]\n"
            + "controllerType=ROBORIO\n"
            + "hostname=roboRIO-10413-FRC\n"
            + "[CPU_AND_IRQ]\n"
            + "totalCpuPct=27.5\n"
            + "[STORAGE]\n"
            + "freeStorageMb=410.0\n";
    rioServer.setNextSnapshotRaw(rawRioSnap);

    // Real 16 kHz 16-bit mono PCM sine wave through PcmCapturePort.
    byte[] syntheticPcm = generateSinePcm16kHz(0.25, 440.0);
    MultiMicAudioRecorder audio =
        new MultiMicAudioRecorder(
            fmt -> {
              AtomicInteger offset = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int off, int len) {
                  int cur = offset.get();
                  if (cur >= syntheticPcm.length) {
                    return -1;
                  }
                  int n = Math.min(len, syntheticPcm.length - cur);
                  System.arraycopy(syntheticPcm, cur, buf, off, n);
                  offset.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);
    audio.onRobotStateChanged(true, nowMs - 20_000L);
    Thread.sleep(60L);
    audio.onRobotStateChanged(false, nowMs - 5_000L);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<String> toasts = new ArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsLogDir,
            rio,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> toasts.add(lvl + ":" + title + ":" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    // Seed a valid STABLE roboRIO package into code/.
    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("pkg-cfg"), "Drivetrain", 60.0);
    Path jarFile = writeMinimalJar(temp.resolve("fuel.jar"), "FUEL_CT_PACKAGE_BYTES");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_v2027.2.0_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_v2027.2.0",
            "roborio-2026",
            "STABLE",
            "abc1234",
            false,
            configShaOf(cfgDir),
            "boris"),
        jarFile,
        cfgDir);

    // Poll 1: stabilizing only -> no deploy yet.
    PollOutcome poll1 = watcher.pollOnce(nowMs);
    assertEquals(ActionType.NONE, poll1.action(), "Poll 1 must wait for 2-poll stabilization");
    assertEquals(0, rioServer.restartCount(), "No deploy/restart on poll 1");

    // Poll 2: stabilized -> pulls pending logs FIRST, then deploys + restarts.
    PollOutcome poll2 = watcher.pollOnce(nowMs + 1_000L);
    assertEquals(ActionType.DEPLOYED_PACKAGE, poll2.action(), "Poll 2 deploys stabilized package");
    assertTrue(
        poll2.preDeployLogsBundle() != null && poll2.preDeployLogsBundle().zipArchive() != null,
        "Pre-deploy log pull produced atomic ZIP");

    // Verify pull happened strictly BEFORE uploadAtomic and restart in robot operation log.
    List<String> ops = rioServer.operationLog();
    int pullIdx = indexOfPrefix(ops, "get:");
    int uploadIdx = indexOfPrefix(ops, "uploadAtomic:Flux-RoboRIO-2027.jar");
    int restartIdx = indexOfPrefix(ops, "restart:Flux-RoboRIO-2027.jar");
    assertTrue(
        pullIdx >= 0 && uploadIdx > pullIdx && restartIdx > uploadIdx,
        "Expected log get -> uploadAtomic -> restart order, got " + ops);

    // Verify logs/ contains ONLY the single atomic .zip (no raw run folder, no .part file).
    List<Path> logsDirChildren;
    try (Stream<Path> s = Files.list(logsDir)) {
      logsDirChildren = s.toList();
    }
    assertEquals(1, logsDirChildren.size(), "Drive logs/ must contain ONLY 1 atomic .zip");
    Path producedZip = logsDirChildren.get(0);
    assertTrue(
        producedZip.getFileName().toString().endsWith("_FUEL.zip")
            && !producedZip.getFileName().toString().endsWith(".part"),
        "Final atomic ZIP named for FUEL without .part suffix: " + producedZip.getFileName());

    // Inspect ZIP contents: mentor-audio.wav (real RIFF/WAVE), audio-sync.json, raw snapshot,
    // windowed dslog.
    Set<String> entryNames = new TreeSet<>();
    try (ZipFile zf = new ZipFile(producedZip.toFile())) {
      var en = zf.entries();
      while (en.hasMoreElements()) {
        ZipEntry ze = en.nextElement();
        entryNames.add(ze.getName());
        if (ze.getName().endsWith("/" + MultiMicAudioRecorder.AUDIO_FILE_NAME)) {
          byte[] wavBytes = zf.getInputStream(ze).readAllBytes();
          assertTrue(
              wavBytes.length > 44, "mentor-audio.wav contains PCM payload beyond 44B header");
          assertEquals("RIFF", new String(wavBytes, 0, 4, StandardCharsets.US_ASCII), "RIFF magic");
          assertEquals("WAVE", new String(wavBytes, 8, 4, StandardCharsets.US_ASCII), "WAVE magic");
          int sampleRate = ByteBuffer.wrap(wavBytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
          assertEquals(16_000, sampleRate, "WAV sample rate is 16000 Hz");
        } else if (ze.getName().endsWith("/" + MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME)) {
          String syncText =
              new String(zf.getInputStream(ze).readAllBytes(), StandardCharsets.UTF_8);
          assertTrue(
              syncText.contains("\"enableEpochMs\": " + (nowMs - 20_000L))
                  && syncText.contains("\"disableEpochMs\": " + (nowMs - 5_000L)),
              "audio-sync.json contains exact enable/disable epochs: " + syncText);
        } else if (ze.getName().endsWith("/" + FluxContracts.SYSTEM_SNAPSHOT_FILENAME)) {
          String snapText =
              new String(zf.getInputStream(ze).readAllBytes(), StandardCharsets.UTF_8);
          assertEquals(
              rawRioSnap,
              snapText,
              "system-snapshot.txt stores raw capture text (not default-filled serialize())");
        }
      }
    }
    assertTrue(
        entryNames.stream().anyMatch(n -> n.endsWith("/" + recentDs.getFileName())),
        "±4 min matching .dslog included");
    assertTrue(
        entryNames.stream().noneMatch(n -> n.endsWith("/" + oldDs.getFileName())),
        "3-hour-old .dslog excluded by ±4 min window filter");
    assertTrue(
        entryNames.stream().noneMatch(n -> n.endsWith("driver-audio.ogg")),
        "Retired fake text driver-audio.ogg is not written");

    // Incremental ledger: already-synced match files are skipped; only the post-restart
    // run-meta.json written by the newly booted JVM appears as updated.
    assertTrue(Files.isRegularFile(ledgerFile), "synced-remote-files.json persisted");
    List<RobotFileOps.RemoteLogEntry> unsynced = runMgr.findUnsyncedRemoteLogs(rio);
    assertEquals(
        1,
        unsynced.size(),
        "Incremental ledger skips already-synced files (only post-boot run-meta.json remains): "
            + unsynced);
    assertEquals(
        FluxContracts.RUN_META_FILENAME,
        unsynced.get(0).relativeKey(),
        "Sole unsynced file is the refreshed post-boot run-meta.json");

    // Dropping invalid code/configs/*.csv must be rejected locally without touching the robot.
    Path badConfigsDir = codeDir.resolve("configs");
    createSampleFluxFigConfigs(badConfigsDir, "can_s1", 120.0);
    int restartsBeforeBadCfg = rioServer.restartCount();
    watcher.pollOnce(nowMs + 2_000L);
    PollOutcome badCfgOutcome = watcher.pollOnce(nowMs + 3_000L);
    assertEquals(
        ActionType.REJECTED_INVALID_CONFIG,
        badCfgOutcome.action(),
        "Invalid code/configs/*.csv blocked locally by FluxFig.validateStrict()");
    assertEquals(
        restartsBeforeBadCfg, rioServer.restartCount(), "Robot untouched on invalid config");

    // TRAY-UX-04: Emptying code/ must NOT auto-restore; emits a single WARN and keeps robot
    // untouched.
    Files.delete(codeDir.resolve("STABLE_v2027.2.0_roborio-2026_fluxpkg.zip"));
    deleteCsvsInDir(badConfigsDir);
    assertEquals(ActionType.NONE, watcher.pollOnce(nowMs + 4_000L).action(), "Empty poll 1 idle");
    assertEquals(
        ActionType.NONE,
        watcher.pollOnce(nowMs + 10_000L).action(),
        "Empty poll at +6s does not restore");
    PollOutcome restoreOutcome = watcher.pollOnce(nowMs + 30_000L);
    assertEquals(
        ActionType.NONE, restoreOutcome.action(), "Emptying code/ never auto-restores prev_stable");
    assertEquals(
        restartsBeforeBadCfg,
        rioServer.restartCount(),
        "Robot not restarted on empty code/ folder");
    assertTrue(
        toasts.stream().anyMatch(t -> t.startsWith("WARN:FluxTray Code Folder Empty:")),
        "Single WARN emitted when code/ goes empty");

    // Tray icon colors & persistent fluxtray.log check.
    BufferedImage green = TrayUi.createStatusIcon(TrayController.TrayStatus.READY);
    BufferedImage red = TrayUi.createStatusIcon(TrayController.TrayStatus.ENABLED);
    assertTrue(
        green.getRGB(3, 8) != red.getRGB(3, 8), "READY and ENABLED tray icons differ in color");
    FluxTrayMain.appendTrayLog(trayLogFile, "INFO", "Smoke test log entry");
    assertTrue(
        Files.readString(trayLogFile, StandardCharsets.UTF_8).contains("Smoke test log entry"),
        "Persistent fluxtray.log written");
    assertTrue(!toasts.isEmpty(), "Toast notifications emitted");
    audio.close();
  }

  private static void testSshTransportBlocksOnEnabledHeartbeatAndQuotesRemotePaths()
      throws Exception {
    Path temp = createTempDir("fluxtray-ssh-transport-");
    Path deployDir = temp.resolve("deploy");
    Path pathsDir = deployDir.resolve("pathplanner/paths");
    Files.createDirectories(pathsDir);
    Files.writeString(
        pathsDir.resolve("Hub to Depot.path"),
        "{\"name\":\"Hub to Depot\"}",
        StandardCharsets.UTF_8);
    Files.writeString(
        pathsDir.resolve("Left to Depot.path"),
        "{\"name\":\"Left to Depot\"}",
        StandardCharsets.UTF_8);
    Files.writeString(
        pathsDir.resolve("Right to Depot.path"),
        "{\"name\":\"Right to Depot\"}",
        StandardCharsets.UTF_8);

    long remoteNowSec = 1_763_650_000L;
    AtomicReference<String> heartbeatOutput =
        new AtomicReference<>(
            "REMOTE_EPOCH_SEC="
                + remoteNowSec
                + "\n"
                + "ROBOT_JVM_RUNNING=1\n"
                + "HEARTBEAT_PRESENT=1\n"
                + "STATE=DISABLED\n"
                + "ENABLED=false\n"
                + "FMS=false\n"
                + "EPOCH_MS="
                + (remoteNowSec * 1_000L - 500L)
                + "\nROBOT_ID=FUEL\nPID=4321\n");

    record RecordedCall(List<String> argv, byte[] stdin) {}
    List<RecordedCall> recorded = new ArrayList<>();
    SshRobotTransport.ProcessRunner runner =
        (argv, stdin, timeout) -> {
          recorded.add(new RecordedCall(argv, stdin != null ? stdin.clone() : null));
          String lastArg = argv.get(argv.size() - 1);
          if ("ssh".equals(argv.get(0)) && lastArg.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(0, heartbeatOutput.get(), "");
          }
          return new SshRobotTransport.ProcessResult(0, "OK\n", "");
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport sshTransport = new SshRobotTransport(List.of("10.104.13.2"), false, runner);
    RobotFileOps ssh = new RobotFileOps(sshTransport, lockout, CLOCK, false);

    // Space-named PathPlanner files stream as one USTAR tar over ssh stdin (zero scp calls).
    ssh.replaceRemoteDirectoryAtomic(deployDir, "deploy");
    assertTrue(
        recorded.stream().noneMatch(c -> "scp".equals(c.argv().get(0))),
        "replaceRemoteDirectoryAtomic must stream tar over ssh instead of per-file scp");
    RecordedCall tarCall =
        recorded.stream()
            .filter(c -> c.stdin() != null && c.stdin().length > 0)
            .findFirst()
            .orElseThrow(() -> new AssertionError("Expected tar stdin payload over ssh"));
    assertTrue(
        tarCall.argv().get(tarCall.argv().size() - 1).contains("tar -xf - -C"),
        "Expected tar -xf - -C staging command");
    Map<String, String> extractedTar = parseUstarTextEntries(tarCall.stdin());
    assertEquals(
        "{\"name\":\"Hub to Depot\"}",
        extractedTar.get("pathplanner/paths/Hub to Depot.path"),
        "USTAR tar contains Hub to Depot.path intact");
    assertEquals(
        "{\"name\":\"Left to Depot\"}",
        extractedTar.get("pathplanner/paths/Left to Depot.path"),
        "USTAR tar contains Left to Depot.path intact");
    assertEquals(
        "{\"name\":\"Right to Depot\"}",
        extractedTar.get("pathplanner/paths/Right to Depot.path"),
        "USTAR tar contains Right to Depot.path intact");
    RecordedCall swapCall = recorded.get(recorded.size() - 1);
    String swapCmd = swapCall.argv().get(swapCall.argv().size() - 1);
    assertTrue(
        swapCmd.contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH)
            && swapCmd.contains("mv "),
        "Atomic directory swap must inline /tmp/flux-robot-state guard inside the same ssh call");

    // downloadSelectedLogs must stream over ssh (zero scp calls) with POSIX-quoted space paths.
    recorded.clear();
    List<RobotFileOps.RemoteLogEntry> spaceLogs =
        List.of(
            new RobotFileOps.RemoteLogEntry(
                "/U/logs/Hub to Depot.wpilog", "usb_U/Hub to Depot.wpilog", 512L, remoteNowSec));
    ssh.downloadSelectedLogs(spaceLogs, temp.resolve("dl"));
    assertTrue(
        recorded.stream().noneMatch(c -> "scp".equals(c.argv().get(0))),
        "downloadSelectedLogs must stream over ssh instead of OpenSSH scp: " + recorded);
    RecordedCall catCall =
        recorded.stream()
            .filter(c ->
                "ssh".equals(c.argv().get(0))
                    && c.argv()
                        .get(c.argv().size() - 1)
                        .contains("cat '/U/logs/Hub to Depot.wpilog'"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Expected ssh cat download call"));
    String catCmd = catCall.argv().get(catCall.argv().size() - 1);
    assertTrue(
        catCmd.contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH)
            && catCmd.contains("${_ep%???}"),
        "ssh download must inline BusyBox-safe /tmp/flux-robot-state guard: " + catCmd);

    // restartRobotCode must inline /tmp/flux-robot-state guard right before frcKillRobot.sh.
    recorded.clear();
    ssh.restartRobotCode();
    String restartCmd =
        recorded
            .get(recorded.size() - 1)
            .argv()
            .get(recorded.get(recorded.size() - 1).argv().size() - 1);
    assertTrue(
        restartCmd.contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH)
            && restartCmd.contains("/usr/local/frc/bin/frcKillRobot.sh -t -r"),
        "restartRobotCode must inline /tmp/flux-robot-state guard before frcKillRobot.sh");

    // Fail-closed heartbeat checks: ENABLED, FMS, STALE, CORRUPT, and ABSENT.
    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=ENABLED\n"
            + "ENABLED=true\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    assertThrowsIllegalState(
        () -> ssh.listRemoteLogEntries(), "ENABLED heartbeat must block listRemoteLogEntries");
    lockout.updateState(false, false, CLOCK.getAsLong());

    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=FMS\n"
            + "ENABLED=false\n"
            + "FMS=true\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    assertThrowsIllegalState(
        () -> ssh.assertRobotDisabledForTransfer("fmsTest"), "FMS heartbeat must block transfers");
    lockout.updateState(false, false, CLOCK.getAsLong());

    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=DISABLED\n"
            + "ENABLED=false\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L - 10_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    assertThrowsIllegalState(
        () -> ssh.captureSystemSnapshotRaw(),
        "Stale (>5s) heartbeat must block captureSystemSnapshotRaw");

    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nCORRUPT_GARBAGE_LINE\n");
    assertThrowsIllegalState(
        () -> ssh.assertRobotDisabledForTransfer("corruptTest"),
        "Corrupt heartbeat must fail closed");

    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC=" + remoteNowSec + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=0\n");
    assertThrowsIllegalState(
        () -> ssh.assertRobotDisabledForTransfer("absentTest"),
        "Absent heartbeat must fail closed by default");

    // Explicit bootstrap opt-in allows ONLY absent heartbeat, never corrupt heartbeat.
    RobotFileOps bootstrapSsh = new RobotFileOps(sshTransport, lockout, CLOCK, true);
    bootstrapSsh.assertRobotDisabledForTransfer("bootstrapAbsentAllowed");
    heartbeatOutput.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nENABLED=notabool\n");
    assertThrowsIllegalState(
        () -> bootstrapSsh.assertRobotDisabledForTransfer("bootstrapCorruptBlocked"),
        "Corrupt heartbeat must stay fail-closed even with --allow-missing-heartbeat");

    // PackageDeployer must roll back the live JAR from prev_1.jar if replaceRemoteDirectoryAtomic
    // fails.
    MockRobotServer mockRioServer =
        new MockRobotServer(temp.resolve("rollback-rio"), "roborio-2026");
    mockRioServer.setSimulateRebootOnRestart(true);
    mockRioServer.setRobotIdentityFile("FUEL");
    RobotFileOps mockRio = mockRioServer.fileOps(lockout, CLOCK);
    Path cfgValid = createSampleFluxFigConfigs(temp.resolve("rb-cfg"), "Drivetrain", 60.0);
    String cfgValidSha = configShaOf(cfgValid);
    Path jarV1 = writeMinimalJar(temp.resolve("v1.jar"), "LIVE_STABLE_JAR_V1");
    Path jarV2 = writeMinimalJar(temp.resolve("v2.jar"), "NEW_BROKEN_DEPLOY_JAR_V2");
    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "1111111", false, cfgValidSha, "boris"),
            jarV1,
            cfgValid);
    Path pkgV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_v2", "roborio-2026", "EXPERIMENTAL", "2222222", true, cfgValidSha, "boris"),
            jarV2,
            cfgValid);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    deployer.deployPackage(pkgV1, mockRio, true);

    RobotTransport failingDeployTransport =
        new DelegatingRobotTransport(mockRioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null && remoteCommand.contains("tar -xf - -C ")) {
              throw new IOException("Simulated deploy/ upload failure");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps failingDeployOps = new RobotFileOps(failingDeployTransport, lockout, CLOCK, false);
    boolean deployFailed = false;
    try {
      deployer.deployPackage(pkgV2, failingDeployOps, true);
    } catch (IOException expected) {
      deployFailed = true;
    }
    assertTrue(deployFailed, "deployPackage must propagate deploy/ failure");
    assertEquals(
        "LIVE_STABLE_JAR_V1",
        readJarMarker(mockRioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Live JAR must roll back to prev_1.jar when replaceRemoteDirectoryAtomic fails");
  }

  private static void testSshBinaryStreamingAndBusyBoxHeartbeatGuardViaRealShell()
      throws Exception {
    Path temp = createTempDir("fluxtray-real-sh-stream-");
    Path remoteRoot = temp.resolve("remote-root");
    Files.createDirectories(remoteRoot);
    Path hbFile = temp.resolve("flux-robot-state");

    long nowMs = System.currentTimeMillis();
    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + nowMs
            + "\nROBOT_ID=FUEL\nPID=1234\n",
        StandardCharsets.UTF_8);

    List<List<String>> executedArgvs = new ArrayList<>();
    SshRobotTransport.ProcessRunner realShellRunner =
        (argv, stdin, timeout) -> {
          executedArgvs.add(List.copyOf(argv));
          assertEquals("ssh", argv.get(0), "SshRobotTransport must never invoke scp");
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
            assertTrue(p.waitFor(10, TimeUnit.SECONDS), "Local /bin/sh command must complete");
            outReader.join(2_000L);
            errReader.join(2_000L);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for /bin/sh", e);
          }
          byte[] rawOut = outBuf.toByteArray();
          return new SshRobotTransport.ProcessResult(
              p.exitValue(),
              new String(rawOut, StandardCharsets.UTF_8),
              errBuf.toString(StandardCharsets.UTF_8),
              rawOut);
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport sshTransport =
        new SshRobotTransport(List.of("127.0.0.1"), false, realShellRunner);
    RobotFileOps ssh = new RobotFileOps(sshTransport, lockout, CLOCK, false, hbFile.toString());

    String guard = ssh.buildInlineHeartbeatGuard();
    assertTrue(!guard.contains("_ep / 1000"), "Inline guard must not use 41-bit division");
    assertTrue(guard.contains("${_ep%???}"), "Inline guard must strip ms with POSIX expansion");

    // Binary payload with all 256 byte values + invalid UTF-8 sequences to prove lossless
    // streaming.
    byte[] binaryPayload = new byte[1024];
    for (int i = 0; i < binaryPayload.length; i++) {
      binaryPayload[i] = (byte) (i & 0xFF);
    }
    Path localJar = temp.resolve("Flux-RoboRIO-2027.jar");
    Files.write(localJar, binaryPayload);

    // Atomic single-file upload to a path containing spaces and a single quote.
    Path remoteJar = remoteRoot.resolve("Hub to Depot's/Flux-RoboRIO-2027.jar");
    ssh.uploadFileAtomic(localJar, remoteJar.toAbsolutePath().toString());
    assertTrue(Files.isRegularFile(remoteJar), "Uploaded binary file exists at quoted remote path");
    assertTrue(
        java.util.Arrays.equals(binaryPayload, Files.readAllBytes(remoteJar)),
        "Uploaded binary bytes match input byte-for-byte");

    // Refresh mock heartbeat like a live 250 ms roboRIO loop before download.
    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\nPID=1234\n",
        StandardCharsets.UTF_8);

    // Binary single-file download from a path containing spaces and a single quote + mtime.
    Path remoteLog = remoteRoot.resolve("U logs/Hub to Depot's 2026.wpilog");
    Files.createDirectories(remoteLog.getParent());
    Files.write(remoteLog, binaryPayload);
    long expectedMtimeSec = 1_763_650_123L;
    Path dlDir = temp.resolve("downloaded");
    Map<String, Path> downloaded =
        ssh.downloadSelectedLogs(
            List.of(
                new RobotFileOps.RemoteLogEntry(
                    remoteLog.toAbsolutePath().toString(),
                    "usb_U/Hub to Depot's 2026.wpilog",
                    binaryPayload.length,
                    expectedMtimeSec)),
            dlDir);
    Path dlFile = downloaded.get("usb_U/Hub to Depot's 2026.wpilog");
    assertTrue(dlFile != null && Files.isRegularFile(dlFile), "Downloaded log exists locally");
    assertTrue(
        java.util.Arrays.equals(binaryPayload, Files.readAllBytes(dlFile)),
        "Downloaded binary .wpilog bytes match source byte-for-byte without UTF-8 corruption");
    assertEquals(
        expectedMtimeSec,
        Files.getLastModifiedTime(dlFile).toInstant().getEpochSecond(),
        "Downloaded log preserves remote mtime");
    assertTrue(
        executedArgvs.stream().noneMatch(a -> "scp".equals(a.get(0))),
        "Zero scp invocations during upload and download");

    // Real /bin/sh execution of buildInlineHeartbeatGuard: ENABLED, STALE, and CORRUPT fail closed.
    Files.writeString(
        hbFile,
        "STATE=ENABLED\nENABLED=true\nFMS=false\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult enabledRes =
        realShellRunner.run(List.of("ssh", "lvuser@127.0.0.1", guard), null, Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        enabledRes.exitCode(),
        "Inline guard must exit 42 on ENABLED");

    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + (System.currentTimeMillis() - 12_000L)
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult staleRes =
        realShellRunner.run(List.of("ssh", "lvuser@127.0.0.1", guard), null, Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        staleRes.exitCode(),
        "Inline guard must exit 42 on stale (>5s) heartbeat");

    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS=01795000000123\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult leadingZeroRes =
        realShellRunner.run(List.of("ssh", "lvuser@127.0.0.1", guard), null, Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        leadingZeroRes.exitCode(),
        "Inline guard must exit 42 on leading-zero corrupt EPOCH_MS");

    // Fresh 41-bit EPOCH_MS passes real /bin/sh guard with zero 41-bit math.
    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult okRes =
        realShellRunner.run(List.of("ssh", "lvuser@127.0.0.1", guard), null, Duration.ofSeconds(5));
    assertEquals(0, okRes.exitCode(), "Fresh 41-bit EPOCH_MS must pass real /bin/sh guard");

    // Verify restartRobotCode redirects stdio and replaceRemoteDirectoryAtomic inlines the
    // heartbeat guard.
    List<String> capturedCmds = new ArrayList<>();
    SshRobotTransport.ProcessRunner captureRunner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          capturedCmds.add(cmd);
          if (cmd.contains("HEARTBEAT_PRESENT")) {
            long sec = System.currentTimeMillis() / 1000L;
            String out =
                "REMOTE_EPOCH_SEC="
                    + sec
                    + "\n"
                    + "ROBOT_JVM_RUNNING=1\n"
                    + "HEARTBEAT_PRESENT=1\n"
                    + "STATE=DISABLED\n"
                    + "ENABLED=false\n"
                    + "FMS=false\n"
                    + "EPOCH_MS="
                    + (sec * 1000L)
                    + "\nROBOT_ID=FUEL\nPID=123\n";
            return new SshRobotTransport.ProcessResult(0, out, "");
          }
          return new SshRobotTransport.ProcessResult(0, "", "");
        };
    RobotFileOps sshVerify =
        new RobotFileOps(
            new SshRobotTransport(List.of("127.0.0.1"), false, captureRunner),
            lockout,
            CLOCK,
            false,
            hbFile.toString());
    sshVerify.restartRobotCode();
    assertTrue(
        capturedCmds.stream()
            .anyMatch(c -> c.contains("frcKillRobot.sh -t -r </dev/null >/dev/null 2>&1")),
        "restartRobotCode must redirect stdio so SSH never hangs on child FDs");

    Path localDeployDir = temp.resolve("deploy-src");
    Files.createDirectories(localDeployDir);
    Files.writeString(localDeployDir.resolve("a.txt"), "hello", StandardCharsets.UTF_8);
    capturedCmds.clear();
    sshVerify.replaceRemoteDirectoryAtomic(localDeployDir, "deploy");
    assertTrue(
        capturedCmds.stream().anyMatch(c -> c.contains("${_ep%???}") && c.contains("tar -xf - -C")),
        "replaceRemoteDirectoryAtomic must inline BusyBox heartbeat guard before tar staging");
  }

  private static void testGitHubReleaseUpdaterIntegritySafetyLockoutAndRealPosixSwap()
      throws Exception {
    assertTrue(
        ReleaseVersionHelper.isNewerVersion("2027.1.0", "v2027.2.0-ct-handoff"),
        "Higher numeric version with tag suffix must be detected as newer");
    assertTrue(
        !ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff", "v2027.2.0-ct-handoff"),
        "Identical suffixed version must not trigger update loop");
    assertTrue(
        ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff", "v2027.2.0"),
        "Clean release without suffix must be newer than same-core suffixed build");
    assertTrue(
        !ReleaseVersionHelper.isNewerVersion("2027.2.1", "v2027.2.0"),
        "Older release must never downgrade current version");

    Path temp = createTempDir("fluxtray-updater-");
    Path oldJar = temp.resolve("FluxTray.jar");
    Files.writeString(oldJar, "OLD_JAR_BYTES", StandardCharsets.UTF_8);

    // Build a valid minimal JAR containing META-INF/MANIFEST.MF and FluxTrayMain.class.
    Path validNewJar = temp.resolve("release-FluxTray.jar");
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(validNewJar))) {
      zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      zos.write(
          "Manifest-Version: 1.0\nImplementation-Version: 2027.2.0\n"
              .getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("frc/flux/tray/FluxTrayMain.class"));
      zos.write(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
      zos.closeEntry();
    }
    byte[] validJarBytes = Files.readAllBytes(validNewJar);
    String validSha256 = ReleaseVersionHelper.sha256Hex(validJarBytes);

    // Start a real loopback HTTP server mimicking GitHub Releases API + asset downloads.
    AtomicReference<String> releaseJsonRef = new AtomicReference<>("");
    AtomicReference<String> shaBodyRef = new AtomicReference<>(validSha256 + "  FluxTray.jar\n");
    AtomicReference<byte[]> jarBodyRef = new AtomicReference<>(validJarBytes);
    try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
      int port = server.getLocalPort();
      String baseUrl = "http://127.0.0.1:" + port;
      AtomicBoolean serverRunning = new AtomicBoolean(true);
      Thread httpThread =
          new Thread(
              () -> {
                while (serverRunning.get()) {
                  try (Socket client = server.accept()) {
                    BufferedReader br =
                        new BufferedReader(
                            new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                    String reqLine = br.readLine();
                    if (reqLine == null) {
                      continue;
                    }
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                      // drain headers
                    }
                    byte[] body;
                    int status = 200;
                    if (reqLine.contains("/releases/latest")) {
                      body = releaseJsonRef.get().getBytes(StandardCharsets.UTF_8);
                    } else if (reqLine.contains("/assets/FluxTray.jar.sha256")) {
                      body = shaBodyRef.get().getBytes(StandardCharsets.UTF_8);
                    } else if (reqLine.contains("/assets/FluxTray.jar")) {
                      body = jarBodyRef.get();
                    } else {
                      status = 404;
                      body = "not found".getBytes(StandardCharsets.UTF_8);
                    }
                    OutputStream out = client.getOutputStream();
                    String hdr =
                        "HTTP/1.1 "
                            + status
                            + " OK\r\nContent-Length: "
                            + body.length
                            + "\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                  } catch (IOException ignored) {
                  }
                }
              },
              "fluxtray-test-gh-http");
      httpThread.setDaemon(true);
      httpThread.start();

      try {
        // Refuse missing FluxTray.jar.sha256 asset (fail closed).
        releaseJsonRef.set(
            "{\"tag_name\":\"v2027.2.0\",\"draft\":false,\"prerelease\":false,\"assets\":["
                + "{\"name\":\"FluxTray.jar\",\"browser_download_url\":\""
                + baseUrl
                + "/assets/FluxTray.jar\"}]}");
        GitHubReleaseUpdater missingShaUpdater =
            new GitHubReleaseUpdater(
                "FRC-Flux-Robotics/FluxTray",
                baseUrl,
                "2027.1.0",
                null,
                null,
                (javaExe, staged) -> true,
                (pid, tgt, stg, bak, javaExe, args) -> {});
        boolean missingShaFailed = false;
        try {
          missingShaUpdater.checkAndStageUpdate(oldJar, List.of("--tray"), false, () -> true);
        } catch (IOException expected) {
          missingShaFailed = expected.getMessage().contains("missing");
        }
        assertTrue(missingShaFailed, "Updater must refuse release missing FluxTray.jar.sha256");

        // Refuse SHA-256 mismatch and clean up staged .new file.
        releaseJsonRef.set(
            "{\"tag_name\":\"v2027.2.0\",\"draft\":false,\"prerelease\":false,\"assets\":["
                + "{\"name\":\"FluxTray.jar\",\"browser_download_url\":\""
                + baseUrl
                + "/assets/FluxTray.jar\"},"
                + "{\"name\":\"FluxTray.jar.sha256\",\"browser_download_url\":\""
                + baseUrl
                + "/assets/FluxTray.jar.sha256\"}]}");
        shaBodyRef.set("0".repeat(64) + "  FluxTray.jar\n");
        GitHubReleaseUpdater badShaUpdater =
            new GitHubReleaseUpdater(
                "FRC-Flux-Robotics/FluxTray",
                baseUrl,
                "2027.1.0",
                null,
                null,
                (javaExe, staged) -> true,
                (pid, tgt, stg, bak, javaExe, args) -> {});
        boolean shaMismatchFailed = false;
        try {
          badShaUpdater.checkAndStageUpdate(oldJar, List.of("--tray"), false, () -> true);
        } catch (IOException expected) {
          shaMismatchFailed = expected.getMessage().contains("SHA-256 mismatch");
        }
        assertTrue(shaMismatchFailed, "Updater must fail closed on SHA-256 mismatch");
        assertTrue(
            !Files.exists(temp.resolve("FluxTray.jar.new")),
            "Staged .new JAR must be deleted on verification failure");
        assertEquals(
            "v2027.2.0",
            badShaUpdater.lastFailedTag(),
            "Failed tag must be latched to avoid repeated downloads");

        // Refuse update when --self-test fails on the staged JAR.
        shaBodyRef.set(validSha256 + "  FluxTray.jar\n");
        GitHubReleaseUpdater badSelfTestUpdater =
            new GitHubReleaseUpdater(
                "FRC-Flux-Robotics/FluxTray",
                baseUrl,
                "2027.1.0",
                null,
                null,
                (javaExe, staged) -> false,
                (pid, tgt, stg, bak, javaExe, args) -> {});
        boolean selfTestFailed = false;
        try {
          badSelfTestUpdater.checkAndStageUpdate(oldJar, List.of("--tray"), false, () -> true);
        } catch (IOException expected) {
          selfTestFailed = expected.getMessage().contains("--self-test");
        }
        assertTrue(selfTestFailed, "Updater must abort if staged JAR fails --self-test");

        // TrayController blocks update checks while robot is Enabled or on FMS.
        RobotSafetyLockout lockout = new RobotSafetyLockout();
        lockout.updateState(true, false, System.currentTimeMillis());
        MockRobotServer mockRioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
        RobotFileOps mockRio = mockRioServer.fileOps(lockout, CLOCK);
        MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
        RunPullPipeline runMgr =
            new RunPullPipeline(
                temp.resolve("hub"),
                temp.resolve("state"),
                lockout,
                audio,
                CLOCK,
                ZoneId.systemDefault(),
                null);
        AtomicBoolean restarted = new AtomicBoolean(false);
        try (TrayController coord =
            new TrayController(
                mockRio,
                new PackageDeployer(lockout, "test", CLOCK),
                runMgr,
                audio,
                lockout,
                temp.resolve("ds"),
                temp.resolve("logs"),
                temp.resolve("tray.log"),
                CLOCK,
                (lvl, title, msg) -> {},
                (status, host) -> {})) {
          GitHubReleaseUpdater liveUpdater =
              new GitHubReleaseUpdater(
                  "FRC-Flux-Robotics/FluxTray",
                  baseUrl,
                  "2027.1.0",
                  null,
                  null,
                  (javaExe, staged) -> true,
                  (pid, tgt, stg, bak, javaExe, args) -> {});
          Future<?> blockedFuture =
              coord.submitUpdateCheckIfIdle(
                  liveUpdater, oldJar, List.of("--tray"), false, () -> restarted.set(true));
          assertTrue(blockedFuture == null, "Update check must be blocked while robot is Enabled");
          assertTrue(!restarted.get(), "Restart callback must never fire while Enabled");

          // Happy path: Disabled + off-FMS downloads, verifies SHA-256, backs up, and runs real
          // POSIX swap script.
          lockout.updateState(false, false, System.currentTimeMillis());
          Path relaunchMarker = temp.resolve("relaunched.txt");
          Path fakeJava = temp.resolve("fake-java.sh");
          Files.writeString(
              fakeJava,
              "#!/bin/sh\nprintf '%s\\n' \"$@\" > "
                  + RobotFileOps.shQuote(relaunchMarker.toString())
                  + "\n",
              StandardCharsets.UTF_8);
          fakeJava.toFile().setExecutable(true);

          GitHubReleaseUpdater swapUpdater =
              new GitHubReleaseUpdater(
                  "FRC-Flux-Robotics/FluxTray",
                  baseUrl,
                  "2027.1.0",
                  null,
                  null,
                  (javaExe, staged) -> true,
                  (pid, tgt, stg, bak, javaExe, args) -> {
                    String posixScript =
                        UpdateSwapLauncher.buildPosixSwapScript(
                            99_999_999L, tgt, stg, bak, fakeJava, args);
                    Path sh = temp.resolve("swap-test.sh");
                    Files.writeString(sh, posixScript, StandardCharsets.UTF_8);
                    Process p = new ProcessBuilder("/bin/sh", sh.toString()).start();
                    try {
                      assertTrue(
                          p.waitFor(10, TimeUnit.SECONDS), "POSIX swap script must exit cleanly");
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      throw new IOException(e);
                    }
                  });
          Future<?> okFuture =
              coord.submitUpdateCheckIfIdle(
                  swapUpdater,
                  oldJar,
                  List.of("--tray", "--code-dir", "G:\\My Drive\\FLUX-10413-Hub\\code"),
                  false,
                  () -> restarted.set(true));
          assertTrue(okFuture != null, "Idle Disabled robot must allow update check");
          okFuture.get(15, TimeUnit.SECONDS);
          assertTrue(restarted.get(), "Verified update must invoke restart callback");
          assertTrue(
              java.util.Arrays.equals(validJarBytes, Files.readAllBytes(oldJar)),
              "Real POSIX swap script must replace FluxTray.jar with verified release bytes");
          assertEquals(
              "OLD_JAR_BYTES",
              Files.readString(temp.resolve("FluxTray.jar.bak"), StandardCharsets.UTF_8),
              "Previous FluxTray.jar must be preserved in FluxTray.jar.bak");

          for (int i = 0; i < 40 && !Files.isRegularFile(relaunchMarker); i++) {
            Thread.sleep(50L);
          }
          assertTrue(Files.isRegularFile(relaunchMarker), "Swap script must relaunch FluxTray");
          String relaunchArgsText = Files.readString(relaunchMarker, StandardCharsets.UTF_8);
          assertTrue(
              relaunchArgsText.contains("--tray")
                  && relaunchArgsText.contains("G:\\My Drive\\FLUX-10413-Hub\\code"),
              "Relaunched FluxTray must preserve original CLI arguments");
        }
        audio.close();

        // Verify Windows .cmd swap script uses ping wait, move /Y, and backup rollback.
        String winCmd =
            UpdateSwapLauncher.buildWindowsSwapScript(
                4321L,
                Path.of("C:\\Flux10413\\FluxTray.jar"),
                Path.of("C:\\Flux10413\\FluxTray.jar.new"),
                Path.of("C:\\Flux10413\\FluxTray.jar.bak"),
                Path.of("C:\\Program Files\\Eclipse Adoptium\\jdk-17\\bin\\javaw.exe"),
                List.of("--tray", "--code-dir", "G:\\My Drive\\FLUX-10413-Hub\\code"));
        assertTrue(
            winCmd.contains("ping -n 2 127.0.0.1"),
            "Windows script must use ping wait (not timeout)");
        assertTrue(
            winCmd.contains("move /Y \"%STAGED%\" \"%TARGET%\""),
            "Windows script must move staged JAR");
        assertTrue(
            winCmd.contains("copy /Y \"%BACKUP%\" \"%TARGET%\""),
            "Windows script must roll back from .bak on failure");
        assertTrue(winCmd.contains("javaw.exe"), "Windows script must relaunch javaw.exe");
      } finally {
        serverRunning.set(false);
      }
    }
  }

  private static void testNt4IdleTimeoutReconnectsAndDisconnectClearsDisplayedStatus()
      throws Exception {
    assertEquals(
        TrayController.TrayStatus.DISCONNECTED,
        TrayController.computeTrayStatus(false, true, false, false),
        "Disconnected NT4 must show Gray DISCONNECTED (never stuck Red ENABLED)");
    assertEquals(
        TrayController.TrayStatus.DISCONNECTED,
        TrayController.computeTrayStatus(false, false, true, false),
        "Disconnected NT4 must show Gray DISCONNECTED (never stuck Red FMS)");
    assertEquals(
        TrayController.TrayStatus.ENABLED,
        TrayController.computeTrayStatus(true, true, false, false),
        "Connected Enabled robot shows Red ENABLED");
    assertEquals(
        TrayController.TrayStatus.READY,
        TrayController.computeTrayStatus(true, false, false, false),
        "Connected Disabled idle robot shows Green READY");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    AtomicInteger acceptedConnections = new AtomicInteger(0);
    CountDownLatch firstConnected = new CountDownLatch(1);
    CountDownLatch disconnectedAfterSilence = new CountDownLatch(1);
    CountDownLatch secondDisabledReceived = new CountDownLatch(1);

    try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      int port = server.getLocalPort();
      AtomicBoolean serverStop = new AtomicBoolean(false);
      Thread serverThread =
          new Thread(
              () -> {
                while (!serverStop.get()) {
                  try {
                    Socket client = server.accept();
                    int connNum = acceptedConnections.incrementAndGet();
                    Thread handler =
                        new Thread(
                            () -> {
                              try (Socket s = client) {
                                performWsServerHandshake(s);
                                OutputStream out = s.getOutputStream();
                                String announce =
                                    "[{\"method\":\"announce\",\"params\":{\"name\":\"/FMSInfo/FMSControlData\",\"id\":7,\"type\":\"int\",\"properties\":{}}}]";
                                sendWsFrame(out, 0x01, announce.getBytes(StandardCharsets.UTF_8));
                                if (connNum == 1) {
                                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 1_000_000L, 0x21));
                                  // Go completely silent: ignore pings and never send pong.
                                  Thread.sleep(3_000L);
                                } else {
                                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 2_000_000L, 0x20));
                                  secondDisabledReceived.await(3, TimeUnit.SECONDS);
                                }
                              } catch (Exception ignored) {
                              }
                            },
                            "silent-nt4-conn-" + connNum);
                    handler.setDaemon(true);
                    handler.start();
                  } catch (IOException ignored) {
                    break;
                  }
                }
              },
              "silent-nt4-server");
      serverThread.setDaemon(true);
      serverThread.start();

      try (Nt4RobotStateClient ntClient =
          new Nt4RobotStateClient(
              List.of("127.0.0.1"),
              port,
              lockout,
              (enabled, fms, word, host, ts) -> {
                if (enabled && word == 0x21) {
                  firstConnected.countDown();
                } else if (!enabled && word == 0x20 && acceptedConnections.get() >= 2) {
                  secondDisabledReceived.countDown();
                }
              },
              System::currentTimeMillis,
              100L,
              300L,
              50L)) {
        AtomicBoolean sawConn = new AtomicBoolean(false);
        ntClient.setConnectionChangeListener(() -> {
          if (ntClient.isConnected()) {
            sawConn.set(true);
          } else if (sawConn.get()) {
            disconnectedAfterSilence.countDown();
          }
        });
        ntClient.start();

        assertTrue(
            firstConnected.await(4, TimeUnit.SECONDS), "Initial NT4 connection received Enabled");
        assertTrue(
            disconnectedAfterSilence.await(4, TimeUnit.SECONDS),
            "Silent half-open NT4 socket must abort after idle timeout");
        assertTrue(
            secondDisabledReceived.await(4, TimeUnit.SECONDS),
            "NT4 client must reconnect cleanly after idle timeout and receive Disabled");
        assertTrue(
            acceptedConnections.get() >= 2,
            "Expected >= 2 connections after silent socket abort, got "
                + acceptedConnections.get());
      } finally {
        serverStop.set(true);
      }
    }
  }

  private static void testUtcRobotLogNamesAndLocalDsLogWindowWithMtimeGuard() throws IOException {
    Path temp = createTempDir("fluxtray-tz-window-");
    // 18:00:00 UTC on 2026-11-20 equals 13:00:00 EST in America/New_York (UTC-5).
    ZoneId nyZone = ZoneId.of("America/New_York");
    long utcTargetMs = Instant.parse("2026-11-20T18:00:00Z").toEpochMilli();
    assertEquals(
        utcTargetMs,
        DsLogWindow.parseRobotLogNameEpochMs("akit_26-11-20_18-00-00.wpilog"),
        "AdvantageKit robot log filename must parse in UTC regardless of laptop timezone");
    assertEquals(
        utcTargetMs,
        DsLogWindow.parseDsLogNameEpochMs("2026_11_20_13_00_00.dslog", nyZone),
        "NI Driver Station .dslog filename must parse in local timezone");

    Path runDirDefaultTz = temp.resolve("run-default-tz");
    Path dsDirDefaultTz = temp.resolve("ds-default-tz");
    Files.createDirectories(runDirDefaultTz);
    Files.createDirectories(dsDirDefaultTz);
    Path robotWpilog = runDirDefaultTz.resolve("akit_26-11-20_18-00-00.wpilog");
    Files.writeString(robotWpilog, "WPILOG", StandardCharsets.UTF_8);
    FileTime stale2024 = FileTime.from(Instant.parse("2024-12-18T14:08:00Z"));
    Files.setLastModifiedTime(robotWpilog, stale2024);

    DateTimeFormatter dsFmt = DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss", Locale.US);
    LocalDateTime expectedLocal =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(utcTargetMs), ZoneId.systemDefault());
    Path matchingLocalDs = dsDirDefaultTz.resolve(expectedLocal.format(dsFmt) + ".dslog");
    Path shiftedFiveHoursDs =
        dsDirDefaultTz.resolve(expectedLocal.plusHours(5).format(dsFmt) + ".dslog");
    Files.writeString(matchingLocalDs, "MATCH_LOCAL", StandardCharsets.UTF_8);
    Files.writeString(shiftedFiveHoursDs, "SHIFTED_5H", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(matchingLocalDs, stale2024);
    Files.setLastModifiedTime(shiftedFiveHoursDs, stale2024);

    int copiedDefault =
        DsLogWindow.copyWindowedLocalDsLogs(
            dsDirDefaultTz, runDirDefaultTz, 0L, 0L, 0L, ZoneId.systemDefault());
    assertEquals(1, copiedDefault, "Exactly 1 local .dslog matches UTC robot log under default TZ");
    assertTrue(
        Files.isRegularFile(runDirDefaultTz.resolve(matchingLocalDs.getFileName())),
        "Matching local-time .dslog copied");
    assertTrue(
        !Files.isRegularFile(runDirDefaultTz.resolve(shiftedFiveHoursDs.getFileName())),
        "5-hour-shifted .dslog excluded");

    Path runDirNy = temp.resolve("run-ny");
    Path dsDirNy = temp.resolve("ds-ny");
    Files.createDirectories(runDirNy);
    Files.createDirectories(dsDirNy);
    Path nyRobotLog = runDirNy.resolve("akit_26-11-20_18-00-00.wpilog");
    Files.writeString(nyRobotLog, "WPILOG", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(nyRobotLog, stale2024);
    Path ny1300 = dsDirNy.resolve("2026_11_20_13_00_00.dslog");
    Path ny1800 = dsDirNy.resolve("2026_11_20_18_00_00.dslog");
    Files.writeString(ny1300, "EST_1300", StandardCharsets.UTF_8);
    Files.writeString(ny1800, "EST_1800_WRONG", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(ny1300, stale2024);
    Files.setLastModifiedTime(ny1800, stale2024);
    int copiedNy = DsLogWindow.copyWindowedLocalDsLogs(dsDirNy, runDirNy, 0L, 0L, 0L, nyZone);
    assertEquals(1, copiedNy, "America/New_York matches 13:00 EST .dslog for 18:00 UTC .wpilog");
    assertTrue(
        Files.isRegularFile(runDirNy.resolve("2026_11_20_13_00_00.dslog")), "13:00 EST kept");
    assertTrue(
        !Files.isRegularFile(runDirNy.resolve("2026_11_20_18_00_00.dslog")), "18:00 EST excluded");

    Path runDir2024 = temp.resolve("run-unsynced-2024");
    Path dsDir2024 = temp.resolve("ds-unsynced-2024");
    Files.createDirectories(runDir2024);
    Files.createDirectories(dsDir2024);
    Path unsyncedLog = runDir2024.resolve("akit_24-12-18_14-08-00.wpilog");
    Files.writeString(unsyncedLog, "UNSYNCED_2024", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(unsyncedLog, stale2024);
    Path old2024Ds = dsDir2024.resolve("2024_12_18_09_08_00.dslog");
    Path old2025Ds = dsDir2024.resolve("2025_06_01_12_00_00.dslog");
    Path current2026Ds = dsDir2024.resolve("2026_11_20_13_00_00.dslog");
    Files.writeString(old2024Ds, "OLD2024", StandardCharsets.UTF_8);
    Files.writeString(old2025Ds, "OLD2025", StandardCharsets.UTF_8);
    Files.writeString(current2026Ds, "CUR2026", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(old2024Ds, stale2024);
    Files.setLastModifiedTime(old2025Ds, FileTime.from(Instant.parse("2025-06-01T16:00:00Z")));
    Files.setLastModifiedTime(current2026Ds, FileTime.fromMillis(utcTargetMs));

    int copiedFallback =
        DsLogWindow.copyWindowedLocalDsLogs(dsDir2024, runDir2024, utcTargetMs, 0L, 0L, nyZone);
    assertEquals(
        1, copiedFallback, "Guarded mtime falls back to 2026 nowMs without sweeping 2024/2025");
    assertTrue(
        Files.isRegularFile(runDir2024.resolve("2026_11_20_13_00_00.dslog")),
        "Only 2026 .dslog copied");
    assertTrue(
        !Files.isRegularFile(runDir2024.resolve("2024_12_18_09_08_00.dslog")),
        "2024 .dslog excluded");
    assertTrue(
        !Files.isRegularFile(runDir2024.resolve("2025_06_01_12_00_00.dslog")),
        "2025 .dslog excluded");

    long audioEnable = Instant.parse("2026-11-20T18:00:00Z").toEpochMilli();
    long audioDisable = audioEnable + 15_000L;
    long[] audioWindow =
        DsLogWindow.resolveRunTimeWindowMs(
            runDir2024,
            Instant.parse("2026-11-21T10:00:00Z").toEpochMilli(),
            audioEnable,
            audioDisable);
    assertEquals(audioEnable, audioWindow[0], "Local audio enable timestamp preferred");
    assertEquals(audioDisable, audioWindow[1], "Local audio disable timestamp preferred");

    // NI FRC Driver Station 2026 uses a space and weekday suffix (e.g. "2026_12_30 17_31_45 Wed").
    long dec30Utc = Instant.parse("2026-12-30T22:31:45Z").toEpochMilli();
    assertEquals(
        dec30Utc,
        DsLogWindow.parseDsLogNameEpochMs("2026_12_30 17_31_45 Wed.dslog", nyZone),
        "NI DS space+weekday .dslog parses in local timezone");
    assertEquals(
        dec30Utc,
        DsLogWindow.parseDsLogNameEpochMs("2026_12_30 17_31_45 Wed.dsevents", nyZone),
        "NI DS space+weekday .dsevents parses in local timezone");

    // Stale queued audio (>30 min away) must not override a valid 2026 robot-log timestamp.
    long staleAudioStart = Instant.parse("2026-11-19T22:36:24Z").toEpochMilli();
    long staleAudioEnd = Instant.parse("2026-11-19T22:38:54Z").toEpochMilli();
    long[] dec31Window =
        DsLogWindow.resolveRunTimeWindowMs(
            runDirNy, utcTargetMs + 60_000L, staleAudioStart, staleAudioEnd);
    assertEquals(utcTargetMs, dec31Window[0], "Stale audio ignored when robot log is valid");
    assertEquals(utcTargetMs, dec31Window[1], "Stale audio end ignored when robot log is valid");

    // Nearby audio (<=30 min away) expands the valid robot-log window to cover both boot and match.
    long nearAudioStart = utcTargetMs + 10L * 60L * 1_000L;
    long nearAudioEnd = nearAudioStart + 150_000L;
    long[] mergedWindow =
        DsLogWindow.resolveRunTimeWindowMs(runDirNy, nearAudioEnd, nearAudioStart, nearAudioEnd);
    assertEquals(utcTargetMs, mergedWindow[0], "Merged window keeps robot-log start");
    assertEquals(nearAudioEnd, mergedWindow[1], "Merged window includes nearby audio end");

    // Yesterday's .dslog with today's modification time (e.g. copied file) must be excluded,
    // while an active DS log started 15 min before the window and written into it stays included.
    Path dsDirCopy = temp.resolve("ds-copied-mtime");
    Path runDirCopy = temp.resolve("run-copied-mtime");
    Files.createDirectories(dsDirCopy);
    Files.createDirectories(runDirCopy);
    Files.writeString(
        runDirCopy.resolve("akit_26-11-20_18-00-00.wpilog"), "WPILOG", StandardCharsets.UTF_8);
    Path yesterdayCopied = dsDirCopy.resolve("2026_11_19_13_00_00.dslog");
    Path activeSpan = dsDirCopy.resolve("2026_11_20_12_45_00.dslog");
    Files.writeString(yesterdayCopied, "YESTERDAY_COPIED", StandardCharsets.UTF_8);
    Files.writeString(activeSpan, "ACTIVE_SPAN", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(yesterdayCopied, FileTime.fromMillis(utcTargetMs));
    Files.setLastModifiedTime(activeSpan, FileTime.fromMillis(utcTargetMs + 60_000L));
    int copiedSpan = DsLogWindow.copyWindowedLocalDsLogs(dsDirCopy, runDirCopy, 0L, 0L, 0L, nyZone);
    assertEquals(1, copiedSpan, "Active span copied; yesterday's touched/copied .dslog excluded");
    assertTrue(
        !Files.isRegularFile(runDirCopy.resolve("2026_11_19_13_00_00.dslog")),
        "Yesterday's .dslog with today's mtime must be excluded");
    assertTrue(
        Files.isRegularFile(runDirCopy.resolve("2026_11_20_12_45_00.dslog")),
        "Active .dslog started 15 min earlier and still written into window stays included");
  }

  private static void testTrayActionCoordinatorSerializesDrivePollsAndOnlySetsBusyOnTransfer()
      throws Exception {
    Path temp = createTempDir("fluxtray-coordinator-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.seedSimulatedMatchLogs("2026-11-20_18-00-00", "FUEL", "11223344");

    CountDownLatch pullEnteredDownload = new CountDownLatch(1);
    CountDownLatch releasePullDownload = new CountDownLatch(1);
    List<String> timeline = new CopyOnWriteArrayList<>();

    RobotTransport blockingTransport =
        new DelegatingRobotTransport(rioServer) {
          private final AtomicBoolean blockedOnce = new AtomicBoolean(false);

          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (blockedOnce.compareAndSet(false, true)) {
              timeline.add("PULL_START");
              pullEnteredDownload.countDown();
              try {
                releasePullDownload.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              ExecResult res = super.get(remotePath, localTargetFile, preCommand, timeout);
              timeline.add("PULL_END");
              return res;
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps blockingRobot = new RobotFileOps(blockingTransport, lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<Boolean> busyTransitions = new CopyOnWriteArrayList<>();

    try (TrayController coordinator =
        new TrayController(
            blockingRobot,
            deployer,
            runMgr,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            CLOCK,
            (lvl, title, msg) -> {},
            (status, host) -> busyTransitions.add(status == TrayController.TrayStatus.SYNCING))) {

      DriveWatcher watcher =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              blockingRobot,
              deployer,
              runMgr,
              lockout,
              (lvl, title, msg) -> {},
              stateDir,
              DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
              coordinator::setBusySyncing);
      watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
      coordinator.setDriveWatcher(watcher);

      // Idle Drive poll must NEVER flip busySyncing to true (no Yellow strobe).
      Future<?> idlePoll = coordinator.submitDrivePollIfIdle(1_763_650_000_000L);
      idlePoll.get(5, TimeUnit.SECONDS);
      assertTrue(
          busyTransitions.isEmpty(),
          "Idle Drive poll must never set busySyncing/Yellow, got " + busyTransitions);

      // Submit manual pull; while it is blocked in get(), fire Drive polls.
      Future<?> pullFuture = coordinator.submitManualPull();
      assertTrue(
          pullEnteredDownload.await(5, TimeUnit.SECONDS), "Manual pull entered download phase");
      Future<?> queuedPoll = coordinator.submitDrivePollIfIdle(1_763_650_001_000L);
      Future<?> coalescedPoll = coordinator.submitDrivePollIfIdle(1_763_650_002_000L);
      assertEquals(null, coalescedPoll, "Duplicate queued Drive poll coalesced");
      Future<?> markerAfterPoll = coordinator.submit(() -> timeline.add("AFTER_POLL"));

      Thread.sleep(150L);
      assertTrue(
          !timeline.contains("AFTER_POLL"),
          "Drive poll must NOT execute concurrently between PULL_START and PULL_END: " + timeline);

      releasePullDownload.countDown();
      pullFuture.get(5, TimeUnit.SECONDS);
      queuedPoll.get(5, TimeUnit.SECONDS);
      markerAfterPoll.get(5, TimeUnit.SECONDS);

      int startIdx = timeline.indexOf("PULL_START");
      int endIdx = timeline.indexOf("PULL_END");
      int afterIdx = timeline.indexOf("AFTER_POLL");
      assertTrue(
          startIdx >= 0 && endIdx > startIdx && afterIdx > endIdx,
          "Expected PULL_START -> PULL_END -> AFTER_POLL strictly serialized, got " + timeline);

      // Actual Drive package deploy MUST turn busySyncing true during transfer and false after.
      busyTransitions.clear();
      Path cfg = createSampleFluxFigConfigs(temp.resolve("coord-cfg"), "Drivetrain", 60.0);
      Path jar = writeMinimalJar(temp.resolve("coord.jar"), "COORD_DEPLOY_JAR");
      PackageDeployer.createFluxPkgZip(
          codeDir.resolve("STABLE_coord_roborio-2026_fluxpkg.zip"),
          new PackageManifest(
              "STABLE_coord",
              "roborio-2026",
              "STABLE",
              "abc1234",
              false,
              configShaOf(cfg),
              "boris"),
          jar,
          cfg);
      coordinator.submitDrivePollIfIdle(1_763_650_010_000L).get(5, TimeUnit.SECONDS);
      assertTrue(
          busyTransitions.isEmpty(), "Stabilizing poll 1 (no transfer) must not set busySyncing");
      coordinator.submitDrivePollIfIdle(1_763_650_011_000L).get(5, TimeUnit.SECONDS);
      assertEquals(
          List.of(Boolean.TRUE, Boolean.FALSE),
          busyTransitions,
          "Actual Drive deploy must set busySyncing=true during transfer and false afterward");
    }
    audio.close();
  }

  private static void testAudioRecorderReEnableInsideDebriefClosesRun1AndStartsRun2()
      throws Exception {
    Path temp = createTempDir("fluxtray-reenable-debrief-");
    Path spoolRoot = temp.resolve("pending-audio");
    byte[] run1Pcm = generateSinePcm16kHz(0.20, 440.0);
    byte[] run2Pcm = generateSinePcm16kHz(0.25, 880.0);
    AtomicInteger openCount = new AtomicInteger(0);

    MultiMicAudioRecorder recorder =
        new MultiMicAudioRecorder(
            fmt -> {
              byte[] source = openCount.incrementAndGet() == 1 ? run1Pcm : run2Pcm;
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= source.length) {
                    return -1;
                  }
                  int n = Math.min(length, source.length - cur);
                  System.arraycopy(source, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);
    recorder.setSpoolRootDir(spoolRoot);

    long t1Enable = 1_763_650_000_000L;
    long t2Disable = t1Enable + 10_000L;
    long t3ReEnable = t2Disable + 4_000L; // Inside the 15 s debrief window!
    long t4Disable = t3ReEnable + 8_000L;

    recorder.onRobotStateChanged(true, t1Enable);
    Thread.sleep(60L);
    recorder.onRobotStateChanged(false, t2Disable);
    assertEquals(
        11_000L, recorder.remainingPostDisableMs(t3ReEnable), "Run 1 still inside debrief");

    // Re-enable inside 15 s debrief: Run 1 must flush to spool and Run 2 must start fresh.
    recorder.onRobotStateChanged(true, t3ReEnable);
    Thread.sleep(60L);

    Path run1Spool = spoolRoot.resolve(Long.toString(t1Enable));
    assertTrue(
        Files.isRegularFile(run1Spool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME))
            && Files.size(run1Spool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME)) > 44L,
        "Run 1 audio flushed safely to durable spool on re-enable");
    String run1Sync =
        Files.readString(
            run1Spool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME), StandardCharsets.UTF_8);
    assertTrue(
        run1Sync.contains("\"enableEpochMs\": " + t1Enable)
            && run1Sync.contains("\"disableEpochMs\": " + t2Disable),
        "Run 1 audio-sync.json preserves Run 1 enable/disable timestamps: " + run1Sync);

    assertTrue(recorder.isRecording(), "Run 2 actively recording");
    assertEquals(t3ReEnable, recorder.enableStartEpochMs(), "Run 2 has fresh enableEpochMs");
    assertEquals(0L, recorder.disableStartEpochMs(), "Run 2 has reset disableStartEpochMs=0");

    recorder.onRobotStateChanged(false, t4Disable);
    assertEquals(
        MultiMicAudioRecorder.POST_DISABLE_DEBRIEF_WINDOW_MS,
        recorder.remainingPostDisableMs(t4Disable),
        "Run 2 gets full 15 s debrief window");
    assertTrue(
        !recorder.isPostDisableWindowComplete(t4Disable + 5_000L),
        "Run 2 debrief not complete at +5s");
    assertTrue(
        recorder.isPostDisableWindowComplete(t4Disable + 15_000L),
        "Run 2 debrief completes at +15s");

    Path run2Out = temp.resolve("run2");
    Path run2Wav = recorder.flushAudioFile(run2Out);
    assertTrue(Files.size(run2Wav) > 44L, "Run 2 WAV has real PCM payload");
    String run2Sync =
        Files.readString(
            run2Out.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME), StandardCharsets.UTF_8);
    assertTrue(
        run2Sync.contains("\"enableEpochMs\": " + t3ReEnable)
            && run2Sync.contains("\"disableEpochMs\": " + t4Disable),
        "Run 2 audio-sync.json contains exact Run 2 timestamps: " + run2Sync);
  }

  private static void testUsbLogRootDeduplicationAndUsbRunMetaHydration() throws Exception {
    Path temp = createTempDir("fluxtray-usb-dedup-");
    long nowSec = 1_763_650_000L;
    AtomicReference<String> probeCommandSeen = new AtomicReference<>("");
    String usbProbeStdout =
        "/U/logs|/media/sda1/logs|/media/sda1/logs/akit_26-11-20_18-00-00.wpilog|2048|"
            + nowSec
            + "\n"
            + "/U/logs|/media/sda1/logs|/media/sda1/logs/run-meta.json|220|"
            + nowSec
            + "\n"
            + "/media/sda1|/media/sda1|/media/sda1/logs/akit_26-11-20_18-00-00.wpilog|2048|"
            + nowSec
            + "\n"
            + "/media/sda1|/media/sda1|/media/sda1/logs/run-meta.json|220|"
            + nowSec
            + "\n";
    SshRobotTransport.ProcessRunner runner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          if ("ssh".equals(argv.get(0)) && cmd.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(
                0,
                "REMOTE_EPOCH_SEC="
                    + nowSec
                    + "\n"
                    + "ROBOT_JVM_RUNNING=1\n"
                    + "HEARTBEAT_PRESENT=1\n"
                    + "STATE=DISABLED\n"
                    + "ENABLED=false\n"
                    + "FMS=false\n"
                    + "EPOCH_MS="
                    + (nowSec * 1_000L)
                    + "\nROBOT_ID=CORAL\nPID=99\n",
                "");
          }
          if ("ssh".equals(argv.get(0)) && cmd.contains("readlink -f")) {
            probeCommandSeen.set(cmd);
            return new SshRobotTransport.ProcessResult(0, usbProbeStdout, "");
          }
          return new SshRobotTransport.ProcessResult(0, "", "");
        };

    RobotFileOps ssh =
        new RobotFileOps(
            new SshRobotTransport(List.of("10.104.13.2"), false, runner),
            new RobotSafetyLockout(),
            CLOCK,
            false);
    List<RobotFileOps.RemoteLogEntry> entries = ssh.listRemoteLogEntries();
    assertTrue(
        probeCommandSeen.get().contains("readlink -f"),
        "listRemoteLogEntries must canonicalize roots/files with readlink -f");
    assertEquals(2, entries.size(), "Duplicate /U/logs and /media/sda1 entries deduplicated to 2");
    assertEquals(
        "usb_U/akit_26-11-20_18-00-00.wpilog", entries.get(0).relativeKey(), "1x USB wpilog");
    assertEquals(
        "usb_U/" + FluxContracts.RUN_META_FILENAME,
        entries.get(1).relativeKey(),
        "1x USB run-meta.json");

    // Verify RunPullPipeline preserves usb_U/run-meta.json unmodified and hydrates
    // tray-run-meta.json.
    String rawUsbMeta =
        "{\"robotId\":\"CORAL\",\"profile\":\"CORAL\",\"gitSha\":\"7777777\",\"configSha256\":\"deadbeef\",\"batteryName\":\"2026-B09\",\"loopPeriodMs\":20,\"bootTimestampIso\":\"2026-11-20T18:00:00Z\"}\n";
    MockRobotServer baseRio = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    baseRio.setRobotStateFile(false, false, "CORAL");
    RobotTransport usbOnlyTransport =
        new DelegatingRobotTransport(baseRio) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null && remoteCommand.contains("seen_roots='|'")) {
              return new ExecResult(0, usbProbeStdout, "");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }

          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            Files.createDirectories(localTargetFile.getParent());
            if (remotePath.endsWith(".wpilog")) {
              Files.writeString(localTargetFile, "USB_WPILOG_BYTES", StandardCharsets.UTF_8);
            } else if (remotePath.endsWith(FluxContracts.RUN_META_FILENAME)) {
              Files.writeString(localTargetFile, rawUsbMeta, StandardCharsets.UTF_8);
            } else {
              return new ExecResult(1, "", "unexpected file " + remotePath);
            }
            return new ExecResult(0, "", "");
          }
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps usbOnlyOps = new RobotFileOps(usbOnlyTransport, lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"),
            temp.resolve("state"),
            lockout,
            audio,
            CLOCK,
            ZoneId.systemDefault(),
            null);
    Path logsOut = temp.resolve("drive-logs");
    CompletedRunBundle bundle =
        runMgr.pullRun(
            new PullOptions(
                "usb_run",
                null,
                "",
                "",
                temp.resolve("empty-ds"),
                logsOut,
                null,
                null,
                nowSec * 1_000L,
                false,
                true,
                false),
            usbOnlyOps);
    assertTrue(
        bundle.zipArchive().getFileName().toString().endsWith("_CORAL.zip"),
        "ZIP filename hydrated robotId=CORAL from usb_U/run-meta.json: "
            + bundle.zipArchive().getFileName());
    String preservedUsbMeta =
        readZipEntryText(bundle.zipArchive(), "usb_run/usb_U/" + FluxContracts.RUN_META_FILENAME);
    assertEquals(rawUsbMeta, preservedUsbMeta, "Robot usb_U/run-meta.json preserved byte-for-byte");
    String trayMeta =
        readZipEntryText(bundle.zipArchive(), "usb_run/" + FluxContracts.TRAY_RUN_META_FILENAME);
    assertTrue(
        trayMeta.contains("\"robotId\": \"CORAL\"")
            && trayMeta.contains("\"gitSha\": \"7777777\"")
            && trayMeta.contains("\"configSha256\": \"deadbeef\"")
            && trayMeta.contains("\"robotIdSource\": \"robot\""),
        "tray-run-meta.json hydrated from usb_U/run-meta.json: " + trayMeta);
    audio.close();
  }

  private static void testDriveWatcherStatePersistenceRejectedLatchPartialConfigsAndDebounce()
      throws Exception {
    Path temp = createTempDir("fluxtray-dw-persist-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg-ok"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("ok.jar"), "PERSIST_STABLE_JAR");
    Path validPkg =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_persist_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_persist",
                "roborio-2026",
                "STABLE",
                "aaa1111",
                false,
                configShaOf(cfg),
                "boris"),
            jar,
            cfg);

    List<String> toasts1 = new ArrayList<>();
    DriveWatcher watcher1 =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> toasts1.add(lvl + ":" + title + ":" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher1.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_763_650_000_000L;
    assertEquals(ActionType.NONE, watcher1.pollOnce(t).action(), "Poll 1 stabilizes");
    assertEquals(
        ActionType.DEPLOYED_PACKAGE, watcher1.pollOnce(t + 1_000L).action(), "Poll 2 deploys");
    assertEquals(1, rioServer.restartCount(), "1 restart after initial deploy");
    assertTrue(Files.isRegularFile(watcher1.stateFile()), "drive-watcher-state.json persisted");

    // Simulate laptop reboot: new DriveWatcher on same code/ and stateDir must NOT redeploy.
    List<String> toasts2 = new ArrayList<>();
    DriveWatcher watcher2 =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> toasts2.add(lvl + ":" + title + ":" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher2.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    for (int i = 0; i < 4; i++) {
      assertEquals(
          ActionType.NONE,
          watcher2.pollOnce(t + 10_000L + i * 1_000L).action(),
          "New DriveWatcher after reboot must not redeploy same package");
    }
    assertEquals(1, rioServer.restartCount(), "Still 1 restart after reboot polls");

    // Corrupt ZIP fires ONE error toast and stays latched across polls and reboots.
    Path corruptPkg = codeDir.resolve("CORRUPT_roborio-2026_fluxpkg.zip");
    Files.writeString(corruptPkg, "NOT_A_VALID_ZIP_ARCHIVE", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(corruptPkg, FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
    assertEquals(
        ActionType.NONE, watcher2.pollOnce(t + 20_000L).action(), "Corrupt poll 1 stabilizes");
    assertEquals(
        ActionType.REJECTED_INVALID_PACKAGE,
        watcher2.pollOnce(t + 21_000L).action(),
        "Corrupt ZIP rejected once");
    assertEquals(1, toasts2.size(), "Corrupt ZIP emitted exactly 1 error toast");
    assertEquals(
        ActionType.NONE, watcher2.pollOnce(t + 22_000L).action(), "Corrupt ZIP latched poll 3");
    assertEquals(
        ActionType.NONE, watcher2.pollOnce(t + 23_000L).action(), "Corrupt ZIP latched poll 4");
    assertEquals(1, toasts2.size(), "No toast spam while corrupt ZIP remains in code/");

    List<String> toasts3 = new ArrayList<>();
    DriveWatcher watcher3 =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> toasts3.add(lvl + ":" + title + ":" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher3.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    watcher3.pollOnce(t + 30_000L);
    watcher3.pollOnce(t + 31_000L);
    assertTrue(
        toasts3.isEmpty(), "Rejected corrupt ZIP hash remains latched across reboot: " + toasts3);

    // Partial code/configs/ without parameters.csv emits ONE loud error toast and latches.
    Path partialConfigs = codeDir.resolve("configs");
    Files.createDirectories(partialConfigs);
    Files.writeString(
        partialConfigs.resolve("range_table.csv"),
        "distanceMeters,shooterRps,hoodRotations,timeOfFlightSec\n2.0,35.0,0.15,0.32\n",
        StandardCharsets.UTF_8);
    assertEquals(
        ActionType.NONE, watcher3.pollOnce(t + 40_000L).action(), "Partial cfg poll 1 stabilizes");
    PollOutcome partialOutcome = watcher3.pollOnce(t + 41_000L);
    assertEquals(
        ActionType.REJECTED_INVALID_CONFIG,
        partialOutcome.action(),
        "Partial code/configs/ without parameters.csv rejected loudly");
    assertEquals(
        DriveWatcher.PARTIAL_CONFIGS_ERROR_MESSAGE,
        partialOutcome.summary(),
        "Exact partial code/configs/ toast message");
    assertEquals(1, toasts3.size(), "Partial config emitted exactly 1 error toast");
    assertEquals(
        ActionType.NONE, watcher3.pollOnce(t + 42_000L).action(), "Partial config latched");
    assertEquals(1, toasts3.size(), "No toast spam on latched partial config");

    // TRAY-UX-04: Emptying code/ must never auto-restore prev_stable.
    Files.deleteIfExists(corruptPkg);
    Files.deleteIfExists(validPkg);
    deleteCsvsInDir(partialConfigs);
    assertEquals(ActionType.NONE, watcher3.pollOnce(t + 50_000L).action(), "Empty poll at +0s");
    assertEquals(ActionType.NONE, watcher3.pollOnce(t + 52_000L).action(), "Empty poll at +2s");
    assertEquals(ActionType.NONE, watcher3.pollOnce(t + 70_000L).action(), "Empty poll at +20s");
    PollOutcome restored = watcher3.pollOnce(t + 75_000L);
    assertEquals(
        ActionType.NONE, restored.action(), "Empty code/ never triggers automatic Restore STABLE");
    assertEquals(1, rioServer.restartCount(), "Robot not restarted when code/ is emptied");
    assertEquals(
        1L,
        toasts3.stream().filter(m -> m.startsWith("WARN:FluxTray Code Folder Empty:")).count(),
        "Strictly 1 empty-folder WARN toast emitted");
    audio.close();
  }

  private static void testFailedPullKeepsMentorAudio() throws Exception {
    Path temp = createTempDir("fluxtray-pt1-audio-spool-");
    Path logsDir = temp.resolve("drive-logs");
    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-20_18-00-00", "FUEL", "cafebabe");

    byte[] realPcm = generateSinePcm16kHz(0.30, 520.0);
    MultiMicAudioRecorder audio =
        new MultiMicAudioRecorder(
            fmt -> {
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= realPcm.length) {
                    return -1;
                  }
                  int n = Math.min(length, realPcm.length - cur);
                  System.arraycopy(realPcm, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);

    long nowMs = Instant.parse("2026-11-20T18:01:00Z").toEpochMilli();
    audio.onRobotStateChanged(true, nowMs - 20_000L);
    Thread.sleep(60L);
    audio.onRobotStateChanged(false, nowMs - 5_000L);

    AtomicInteger downloadAttempts = new AtomicInteger(0);
    RobotTransport flakyTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (downloadAttempts.incrementAndGet() == 1) {
              throw new IOException("Simulated Wi-Fi drop mid-ssh-stream");
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }

          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND.equals(remoteCommand)) {
              throw new IOException("Simulated non-fatal snapshot SSH timeout");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps flakyRobot = new RobotFileOps(flakyTransport, lockout, CLOCK, false);

    boolean attempt1Failed = false;
    try {
      runMgr.pullRun(
          new PullOptions(
              "attempt1", null, "", "", dsDir, logsDir, null, null, nowMs, false, true, false),
          flakyRobot);
    } catch (IOException expected) {
      attempt1Failed = true;
    }
    assertTrue(attempt1Failed, "Attempt 1 failed inside downloadSelectedLogs");

    // Durable spool MUST retain mentor-audio.wav (> 44 B) after failed pull!
    List<Path> spooledDirs;
    try (Stream<Path> s = Files.list(runMgr.pendingAudioSpoolDir())) {
      spooledDirs = s.filter(Files::isDirectory).toList();
    }
    assertEquals(
        1, spooledDirs.size(), "Durable pending-audio spool kept Run 1 audio after failure");
    Path spooledWav = spooledDirs.get(0).resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME);
    assertTrue(
        Files.isRegularFile(spooledWav) && Files.size(spooledWav) > 44L,
        "Spooled mentor-audio.wav exceeds 44-byte WAV header");

    // Attempt 2 succeeds (even with non-fatal captureSystemSnapshotRaw throwing!) and packages
    // audio.
    CompletedRunBundle retryBundle =
        runMgr.pullRun(
            new PullOptions(
                "attempt2",
                null,
                "",
                "",
                dsDir,
                logsDir,
                null,
                null,
                nowMs + 2_000L,
                false,
                true,
                false),
            flakyRobot);
    assertTrue(
        retryBundle != null && Files.isRegularFile(retryBundle.zipArchive()),
        "Retry pull succeeded even when captureSystemSnapshotRaw threw");
    byte[] wavInZip =
        readZipEntryBytes(
            retryBundle.zipArchive(), "attempt2/" + MultiMicAudioRecorder.AUDIO_FILE_NAME);
    assertTrue(
        wavInZip.length > 44,
        "Retry ZIP contains full mentor-audio.wav > 44 bytes (got " + wavInZip.length + " bytes)");
    String snapInZip =
        readZipEntryText(
            retryBundle.zipArchive(), "attempt2/" + FluxContracts.SYSTEM_SNAPSHOT_FILENAME);
    assertTrue(
        snapInZip.contains("non-fatal"),
        "Non-fatal snapshot failure logged cleanly in system-snapshot.txt");

    List<Path> remainingSpool;
    try (Stream<Path> s = Files.list(runMgr.pendingAudioSpoolDir())) {
      remainingSpool = s.filter(Files::isDirectory).toList();
    }
    assertEquals(0, remainingSpool.size(), "Spool deleted only after finished ZIP moved to logs/");
    audio.close();
  }

  private static void testManualRestoreStablePullsLogsFirst() throws Exception {
    Path temp = createTempDir("fluxtray-manual-restore-");
    Path logsDir = temp.resolve("drive-logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("stable.jar"), "STABLE_BASELINE_JAR");
    Path stablePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_base",
                "roborio-2026",
                "STABLE",
                "1111111",
                false,
                configShaOf(cfg),
                "boris"),
            jar,
            cfg);
    deployer.deployPackage(stablePkg, rio, true);

    rioServer.seedSimulatedMatchLogs("2026-11-20_18-05-00", "FUEL", "cfg11111");
    int opsBeforeRestore = rioServer.operationLog().size();

    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);

    try (TrayController coordinator =
        new TrayController(
            rio,
            deployer,
            runMgr,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            CLOCK,
            (lvl, title, msg) -> {},
            (status, host) -> {})) {
      coordinator.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
    }

    List<String> restoreOps =
        rioServer.operationLog().subList(opsBeforeRestore, rioServer.operationLog().size());
    int pullIdx = indexOfPrefix(restoreOps, "get:");
    int copyStableIdx = indexOfPrefix(restoreOps, "copyFile:jars/prev_stable.jar->");
    int restartIdx = indexOfPrefix(restoreOps, "restart:");
    assertTrue(
        pullIdx >= 0 && copyStableIdx > pullIdx && restartIdx > copyStableIdx,
        "Manual Restore STABLE must pull logs before restoring prev_stable.jar and restarting: "
            + restoreOps);
    List<Path> zips;
    try (Stream<Path> s = Files.list(logsDir)) {
      zips = s.filter(p -> p.getFileName().toString().endsWith(".zip")).toList();
    }
    assertEquals(1, zips.size(), "Manual Restore STABLE saved pending logs ZIP before restoring");
    audio.close();
  }

  private static void testZipBuiltInTempBeforeMoveAndAudioFailureNotifies() throws Exception {
    Path temp = createTempDir("fluxtray-tray10-");
    Path logsDir = temp.resolve("drive-logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-20_18-10-00", "FUEL", "12345678");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder silentAudio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"),
            stateDir,
            lockout,
            silentAudio,
            CLOCK,
            ZoneId.systemDefault(),
            null);

    long sameSecondMs = Instant.parse("2026-11-20T18:10:05Z").toEpochMilli();
    CompletedRunBundle first =
        runMgr.pullRun(
            new PullOptions(
                "runA",
                null,
                "",
                "",
                dsDir,
                logsDir,
                null,
                null,
                sameSecondMs,
                false,
                false,
                false),
            rio);
    CompletedRunBundle second =
        runMgr.pullRun(
            new PullOptions(
                "runB",
                null,
                "",
                "",
                dsDir,
                logsDir,
                null,
                null,
                sameSecondMs,
                false,
                false,
                false),
            rio);

    assertTrue(
        !first.zipArchive().equals(second.zipArchive()),
        "Same-second pulls must receive collision-safe suffix instead of overwriting");
    assertTrue(
        Files.isRegularFile(first.zipArchive()) && Files.isRegularFile(second.zipArchive()),
        "Both same-second ZIP archives preserved");
    assertTrue(
        second.zipArchive().getFileName().toString().endsWith("_FUEL_1.zip"),
        "Second same-second ZIP gets _1 suffix: " + second.zipArchive().getFileName());
    List<Path> children;
    try (Stream<Path> s = Files.list(logsDir)) {
      children = s.toList();
    }
    assertTrue(
        children.stream().noneMatch(p -> p.getFileName().toString().endsWith(".part")),
        "No .part files left inside Drive logs/");

    // LineUnavailableException must notify loudly via errorListener (never silently swallowed).
    List<String> audioErrors = new CopyOnWriteArrayList<>();
    MultiMicAudioRecorder failingAudio =
        new MultiMicAudioRecorder(
            fmt -> {
              throw new LineUnavailableException("USB headset mic disconnected");
            },
            CLOCK);
    failingAudio.setErrorListener(audioErrors::add);
    failingAudio.onRobotStateChanged(true, sameSecondMs);
    assertTrue(
        !failingAudio.isMicAvailable(), "micAvailable is false after LineUnavailableException");
    assertTrue(
        audioErrors.size() == 1 && audioErrors.get(0).contains("USB headset mic disconnected"),
        "Audio failure listener notified loudly: " + audioErrors);

    // Temp .pcm file must be cleaned up when close() is called mid-recording.
    CountDownLatch startedRead = new CountDownLatch(1);
    MultiMicAudioRecorder activeAudio =
        new MultiMicAudioRecorder(
            fmt ->
                new MultiMicAudioRecorder.PcmCapturePort() {
                  @Override
                  public int read(byte[] buf, int off, int len) {
                    startedRead.countDown();
                    try {
                      Thread.sleep(50L);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return -1;
                    }
                    return 0;
                  }

                  @Override
                  public void close() {}
                },
            CLOCK);
    activeAudio.onRobotStateChanged(true, sameSecondMs);
    assertTrue(startedRead.await(3, TimeUnit.SECONDS), "Capture thread started");
    Path pcmPath = activeAudio.currentTempPcmFile();
    assertTrue(
        pcmPath != null && Files.isRegularFile(pcmPath), "Temp .pcm file exists while recording");
    activeAudio.close();
    assertTrue(!Files.exists(pcmPath), "Temp .pcm file deleted on close()/shutdown");
    silentAudio.close();
    failingAudio.close();
  }

  private static void testMalformedManifestFailsClosedAndRollbackChecksDeployCopy()
      throws Exception {
    Path temp = createTempDir("fluxtray-tray09-");
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    Path validCfg = createSampleFluxFigConfigs(temp.resolve("valid-cfg"), "Drivetrain", 60.0);
    String validCfgSha = configShaOf(validCfg);
    Path jarV1 = writeMinimalJar(temp.resolve("stable.jar"), "STABLE_JAR_BASE");
    Path jarExp = writeMinimalJar(temp.resolve("exp.jar"), "EXP_SINGLE_LINE_JAR");

    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("stable_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_base", "roborio-2026", "STABLE", "1111111", false, validCfgSha, "boris"),
            jarV1,
            validCfg);
    deployer.deployPackage(stableZip, rio, true);

    String singleLineExpManifest =
        "{\"packageName\":\"EXP_one_line\",\"targetPlatform\":\"roborio-2026\",\"channel\":\"EXPERIMENTAL\",\"gitSha\":\"9999999\",\"gitDirty\":true,\"configSha\":\""
            + validCfgSha
            + "\",\"authorLaptop\":\"boris\"}";
    Path singleLineZip =
        createCustomFluxPkgZip(
            temp.resolve("single_line_exp_fluxpkg.zip"), singleLineExpManifest, jarExp, validCfg);
    PackageDeployer.DeployStamp expStamp = deployer.deployPackage(singleLineZip, rio, true);
    assertEquals("EXPERIMENTAL", expStamp.channel(), "Single-line manifest parsed EXPERIMENTAL");
    assertEquals(
        "STABLE_JAR_BASE",
        readJarMarker(rioServer.rootDir().resolve("jars/prev_stable.jar")),
        "Single-line dirty EXPERIMENTAL package must NOT overwrite prev_stable.jar");

    Path malformedManifestZip =
        createCustomFluxPkgZip(
            temp.resolve("malformed_manifest_fluxpkg.zip"),
            "{\"packageName\":\"BAD_MANIFEST\",\"gitSha\":\"0000000\"}",
            jarExp,
            validCfg);
    boolean malformedBlocked = false;
    try {
      deployer.deployPackage(malformedManifestZip, rio, true);
    } catch (PackageDeployer.PackageValidationException | IOException expected) {
      malformedBlocked = true;
    }
    assertTrue(malformedBlocked, "Malformed manifest missing required fields must fail closed");

    Path noParamsCfg = temp.resolve("no-params-cfg");
    Files.createDirectories(noParamsCfg);
    Files.writeString(
        noParamsCfg.resolve("range_table.csv"),
        "distanceMeters,shooterRps,hoodRotations,timeOfFlightSec\n2.0,35.0,0.15,0.32\n",
        StandardCharsets.UTF_8);
    Path noParamsZip =
        createCustomFluxPkgZip(
            temp.resolve("no_params_fluxpkg.zip"), singleLineExpManifest, jarExp, noParamsCfg);
    boolean missingParamsBlocked = false;
    try {
      deployer.deployPackage(noParamsZip, rio, true);
    } catch (PackageDeployer.PackageValidationException | IOException expected) {
      missingParamsBlocked = expected.getMessage().contains("parameters.csv");
    }
    assertTrue(
        missingParamsBlocked, "Package without deploy/configs/parameters.csv must fail closed");

    int restartsBefore = rioServer.restartCount();
    RobotTransport failDeployCopyTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null
                && remoteCommand.contains("cp -r ")
                && remoteCommand.contains("echo COPIED")) {
              return new ExecResult(0, "", "");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps failDeployCopyRobot =
        new RobotFileOps(failDeployCopyTransport, lockout, CLOCK, false);
    boolean restoreFailed = false;
    try {
      deployer.restoreStable(failDeployCopyRobot);
    } catch (IOException expected) {
      restoreFailed = true;
    }
    assertTrue(
        restoreFailed, "restoreStable must fail loudly when copyRemoteDirectory returns false");
    boolean slotFailed = false;
    try {
      deployer.rollbackToSlot(1, failDeployCopyRobot);
    } catch (IOException expected) {
      slotFailed = true;
    }
    assertTrue(
        slotFailed, "rollbackToSlot must fail loudly when copyRemoteDirectory returns false");
    assertEquals(
        restartsBefore,
        rioServer.restartCount(),
        "Robot must NOT restart when rollback deploy/ copy fails");
  }

  private static void testTruncatedMsgPackFrameNeverMarksDisabled() {
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    Nt4RobotStateClient ntClient =
        new Nt4RobotStateClient(List.of("127.0.0.1"), 5810, lockout, null, () -> 50_000L);
    ntClient.handleJsonControlMessage(
        "[{\"method\":\"announce\",\"params\":{\"name\":\"/FMSInfo/FMSControlData\",\"id\":7,\"type\":\"int\",\"properties\":{}}}]");

    // Put robot into ENABLED state (0x21).
    ntClient.handleBinaryMessage(encodeNt4IntFrame(7, 1_000_000L, 0x21), "127.0.0.1");
    assertTrue(lockout.isEnabled(), "Robot is ENABLED after valid 0x21 frame");
    assertEquals(0x21, ntClient.lastControlWord(), "Control word is 0x21");

    // Truncated uint8 value: [7, uint64_ts, 1, 0xCC] missing the trailing uint8 byte.
    byte[] truncatedUint8Value = new byte[] {(byte) 0x94, 7, 1, 1, (byte) 0xCC};
    boolean threwUint8 = false;
    try {
      Nt4RobotStateClient.decodeMsgPackFrames(truncatedUint8Value);
    } catch (IllegalArgumentException expected) {
      threwUint8 = true;
    }
    assertTrue(threwUint8, "decodeMsgPackFrames must throw on unexpected EOF in readU8()");

    // Truncated uint64 timestamp inside 4-element array.
    byte[] truncatedTs = new byte[] {(byte) 0x94, 7, (byte) 0xCF, 0, 0, 1};
    boolean threwTs = false;
    try {
      Nt4RobotStateClient.decodeMsgPackFrames(truncatedTs);
    } catch (IllegalArgumentException expected) {
      threwTs = true;
    }
    assertTrue(threwTs, "decodeMsgPackFrames must throw on truncated uint64 timestamp");

    // Truncated 4-element array with only 3 elements present.
    byte[] truncatedArray = new byte[] {(byte) 0x94, 7, 1, 1};
    boolean threwArr = false;
    try {
      Nt4RobotStateClient.decodeMsgPackFrames(truncatedArray);
    } catch (IllegalArgumentException expected) {
      threwArr = true;
    }
    assertTrue(threwArr, "decodeMsgPackFrames must throw on truncated array");

    // Feeding any truncated frame to handleBinaryMessage must discard it without clearing ENABLED.
    ntClient.handleBinaryMessage(truncatedUint8Value, "127.0.0.1");
    ntClient.handleBinaryMessage(truncatedTs, "127.0.0.1");
    ntClient.handleBinaryMessage(truncatedArray, "127.0.0.1");
    assertTrue(
        lockout.isEnabled(), "Truncated MsgPack frames must NEVER flip ENABLED robot to DISABLED");
    assertEquals(0x21, ntClient.lastControlWord(), "Last control word remains 0x21");
  }

  private static Path createCustomFluxPkgZip(
      Path outputZip, String manifestJson, Path jarFile, Path configDir) throws IOException {
    Files.createDirectories(outputZip.getParent());
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputZip))) {
      zos.putNextEntry(new ZipEntry("manifest.json"));
      zos.write(manifestJson.getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("frcUserProgram.jar"));
      Files.copy(jarFile, zos);
      zos.closeEntry();
      if (configDir != null && Files.isDirectory(configDir)) {
        try (Stream<Path> walk = Files.walk(configDir)) {
          for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
            String rel = configDir.relativize(file).toString().replace('\\', '/');
            String entryName =
                (!rel.contains("/") && rel.endsWith(".csv"))
                    ? "deploy/configs/" + rel
                    : "deploy/" + rel;
            zos.putNextEntry(new ZipEntry(entryName));
            Files.copy(file, zos);
            zos.closeEntry();
          }
        }
      }
    }
    return outputZip;
  }

  private static Map<String, String> parseUstarTextEntries(byte[] tarBytes) {
    Map<String, String> entries = new LinkedHashMap<>();
    int pos = 0;
    while (pos + 512 <= tarBytes.length) {
      boolean allZero = true;
      for (int i = 0; i < 512; i++) {
        if (tarBytes[pos + i] != 0) {
          allZero = false;
          break;
        }
      }
      if (allZero) {
        break;
      }
      String name = readNullTerminated(tarBytes, pos, 100);
      String prefix = readNullTerminated(tarBytes, pos + 345, 155);
      String fullName = prefix.isEmpty() ? name : prefix + "/" + name;
      String sizeOctal = readNullTerminated(tarBytes, pos + 124, 12).trim();
      int size = sizeOctal.isEmpty() ? 0 : Integer.parseInt(sizeOctal, 8);
      byte typeFlag = tarBytes[pos + 156];
      long storedSum = Long.parseLong(readNullTerminated(tarBytes, pos + 148, 8).trim(), 8);
      long computedSum = 0L;
      for (int i = 0; i < 512; i++) {
        computedSum += (i >= 148 && i < 156) ? ' ' : (tarBytes[pos + i] & 0xFF);
      }
      assertEquals(computedSum, storedSum, "Valid USTAR header checksum for " + fullName);
      pos += 512;
      if (typeFlag != (byte) '5') {
        String content = new String(tarBytes, pos, size, StandardCharsets.UTF_8);
        entries.put(fullName, content);
      }
      int blocks = (size + 511) / 512;
      pos += blocks * 512;
    }
    return entries;
  }

  private static String readNullTerminated(byte[] buf, int off, int maxLen) {
    int end = off;
    while (end < off + maxLen && buf[end] != 0) {
      end++;
    }
    return new String(buf, off, end - off, StandardCharsets.UTF_8);
  }

  private static byte[] readZipEntryBytes(Path zipPath, String entryName) throws IOException {
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      ZipEntry ze = zf.getEntry(entryName);
      assertTrue(ze != null, "Expected ZIP entry " + entryName + " in " + zipPath);
      return zf.getInputStream(ze).readAllBytes();
    }
  }

  private static String readZipEntryText(Path zipPath, String entryName) throws IOException {
    return new String(readZipEntryBytes(zipPath, entryName), StandardCharsets.UTF_8);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalState(ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(
          "Assertion failed (" + msg + "): expected IllegalStateException, got " + other, other);
    }
    throw new AssertionError("Assertion failed (" + msg + "): did not throw IllegalStateException");
  }

  private static byte[] generateSinePcm16kHz(double seconds, double freqHz) {
    int samples = (int) Math.round(seconds * MultiMicAudioRecorder.SAMPLE_RATE_HZ);
    ByteBuffer buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < samples; i++) {
      short s =
          (short)
              Math.round(
                  12_000.0
                      * Math.sin(
                          2.0 * Math.PI * freqHz * i / MultiMicAudioRecorder.SAMPLE_RATE_HZ));
      buf.putShort(s);
    }
    return buf.array();
  }

  private static int indexOfPrefix(List<String> list, String prefix) {
    for (int i = 0; i < list.size(); i++) {
      if (list.get(i).startsWith(prefix)) {
        return i;
      }
    }
    return -1;
  }

  private static void performWsServerHandshake(Socket client) throws Exception {
    BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
    String key = "";
    String protocol = "v4.1.networktables.first.wpi.edu";
    String line;
    while ((line = reader.readLine()) != null && !line.isEmpty()) {
      if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
        key = line.substring(line.indexOf(':') + 1).trim();
      } else if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-protocol:")) {
        protocol = line.substring(line.indexOf(':') + 1).split(",")[0].trim();
      }
    }
    String acceptSeed = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    byte[] sha1 =
        MessageDigest.getInstance("SHA-1").digest(acceptSeed.getBytes(StandardCharsets.US_ASCII));
    String accept = Base64.getEncoder().encodeToString(sha1);
    String response =
        "HTTP/1.1 101 Switching Protocols\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: "
            + accept
            + "\r\n"
            + "Sec-WebSocket-Protocol: "
            + protocol
            + "\r\n\r\n";
    OutputStream out = client.getOutputStream();
    out.write(response.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  private static void sendWsFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    frame.write(0x80 | (opcode & 0x0F));
    if (payload.length < 126) {
      frame.write(payload.length);
    } else {
      frame.write(126);
      frame.write((payload.length >> 8) & 0xFF);
      frame.write(payload.length & 0xFF);
    }
    frame.write(payload);
    out.write(frame.toByteArray());
    out.flush();
  }

  private static void testInspectRobotCodeDistinguishesLegacyFromFlux2027() throws Exception {
    Path workDir = createTempDir("fluxtray-inspect-code-");
    MockRobotServer server = new MockRobotServer(workDir.resolve("mock-robot"), "roborio-2026");
    server.setSimulateRebootOnRestart(true);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = server.fileOps(lockout, CLOCK);

    server.setReachable(false);
    PackageDeployer.RobotCodeStatus unreachable = PackageDeployer.inspectRobotCode(robot);
    assertEquals(
        PackageDeployer.CodeGeneration.UNREACHABLE,
        unreachable.generation(),
        "Unreachable robot must report UNREACHABLE");

    server.setReachable(true);
    server.clearRobotStateFile();
    server.setRobotCommand("/usr/local/frc/JRE/bin/java -jar /home/lvuser/frcUserProgram.jar\n");
    Path mockLogs = workDir.resolve("mock-robot").resolve("logs");
    Files.createDirectories(mockLogs);
    Files.write(mockLogs.resolve("akit_legacy.wpilog"), new byte[2048]);
    Files.write(mockLogs.resolve("Drivetrain_legacy.hoot"), new byte[1024]);
    PackageDeployer.RobotCodeStatus legacy = PackageDeployer.inspectRobotCode(robot);
    assertEquals(
        PackageDeployer.CodeGeneration.LEGACY_OR_NON_FLUX,
        legacy.generation(),
        "Missing heartbeat and deploy-stamp must report LEGACY_OR_NON_FLUX");
    assertTrue(legacy.isLegacyOrNonFlux(), "isLegacyOrNonFlux() must be true");
    assertEquals("frcUserProgram.jar", legacy.activeJar(), "Active JAR parsed from robotCommand");
    assertTrue(
        legacy.diagnostics().internalFreeMb() >= 0L,
        "Legacy robot diagnostics must report internal free space");
    assertEquals(1, legacy.diagnostics().wpilogCount(), "Legacy .wpilog count");
    assertEquals(1, legacy.diagnostics().hootCount(), "Legacy .hoot count");

    server.setRobotStateFile(false, false, "FUEL");
    PackageDeployer.RobotCodeStatus unstamped = PackageDeployer.inspectRobotCode(robot);
    assertEquals(
        PackageDeployer.CodeGeneration.FLUX_2027_UNSTAMPED,
        unstamped.generation(),
        "Heartbeat present without deploy-stamp must report FLUX_2027_UNSTAMPED");
    assertTrue(!unstamped.isLegacyOrNonFlux(), "Unstamped 2027 code is not legacy");

    Path pkgDir = createTempDir("fluxtray-inspect-pkg-");
    Path cfgDir = createSampleFluxFigConfigs(pkgDir.resolve("configs"), "Drivetrain", 50.0);
    Path fakeJar = writeMinimalJar(pkgDir.resolve("Flux-RoboRIO-2027.jar"), "FAKE_JAR");
    Path pkgZip =
        PackageDeployer.createFluxPkgZip(
            pkgDir.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2027.1.0_roborio-2026",
                "roborio-2026",
                "STABLE",
                "abc1234",
                false,
                configShaOf(cfgDir),
                "test-laptop"),
            fakeJar,
            cfgDir);
    PackageDeployer deployer = new PackageDeployer(lockout, "test-laptop", CLOCK);
    deployer.deployPackage(pkgZip, robot, true);
    PackageDeployer.RobotCodeStatus packaged = PackageDeployer.inspectRobotCode(robot);
    assertEquals(
        PackageDeployer.CodeGeneration.FLUX_2027_PACKAGE,
        packaged.generation(),
        "Deployed package must report FLUX_2027_PACKAGE");
    assertTrue(packaged.hasPrevStable(), "STABLE deploy must record prev_stable.jar");
    assertEquals("abc1234", packaged.deployStamp().gitSha(), "gitSha read from deploy-stamp.json");
  }

  private static void testHb08SshAsyncStdinLockoutExit42AndTimeout() throws Exception {
    SshRobotTransport ssh = new SshRobotTransport(List.of("127.0.0.1"), false);
    byte[] largePayload = new byte[3 * 1024 * 1024];
    for (int i = 0; i < largePayload.length; i++) {
      largePayload[i] = (byte) (i & 0xFF);
    }

    // Large (>2 MB) stdin payload with child exiting 42 early must not hang or mask lockout as
    // Broken pipe.
    long startMs = System.currentTimeMillis();
    SshRobotTransport.ProcessResult res =
        ssh.runLocalProcess(
            List.of(
                "/bin/sh",
                "-c",
                "echo 'LOCKOUT: state=ENABLED enabled=true fms=false' >&2; exit 42"),
            largePayload,
            Duration.ofSeconds(5));
    long elapsedMs = System.currentTimeMillis() - startMs;
    assertTrue(elapsedMs < 4_000L, "Early exit-42 child with 3 MB stdin must finish quickly");
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        res.exitCode(),
        "Exact exit code 42 preserved despite large unread stdin");
    assertTrue(
        res.stderr().contains("LOCKOUT:"), "Stderr lockout reason preserved: " + res.stderr());

    SshRobotTransport exit42Transport =
        new SshRobotTransport(
            List.of("127.0.0.1"),
            false,
            (argv, stdin, timeout) ->
                ssh.runLocalProcess(
                    List.of("/bin/sh", "-c", "echo 'LOCKOUT: state=ENABLED' >&2; exit 42"),
                    largePayload,
                    Duration.ofSeconds(5)));
    RobotFileOps exit42Ops =
        new RobotFileOps(exit42Transport, new RobotSafetyLockout(), CLOCK, true);
    boolean threwLockout = false;
    try {
      exit42Ops.readRemoteText("any.txt");
    } catch (IllegalStateException expected) {
      threwLockout = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(
        threwLockout,
        "RobotFileOps must throw IllegalStateException LOCKOUT on exit 42 (never Broken pipe)");

    // Stalled child that ignores 3 MB stdin must abort promptly at timeout and terminate.
    long timeoutStartMs = System.currentTimeMillis();
    boolean timedOut = false;
    try {
      // Trailing "; true" prevents bash implicit exec so both bash and dash fork a child sleep.
      ssh.runLocalProcess(
          List.of("/bin/sh", "-c", "sleep 30; true"), largePayload, Duration.ofMillis(400));
    } catch (IOException expected) {
      timedOut = expected.getMessage().toLowerCase(Locale.ROOT).contains("timed out");
    }
    long timeoutElapsedMs = System.currentTimeMillis() - timeoutStartMs;
    assertTrue(timedOut, "Stalled child must throw timeout IOException");
    assertTrue(
        timeoutElapsedMs < 3_500L,
        "Stalled child timeout must abort promptly (elapsed=" + timeoutElapsedMs + " ms)");
  }

  private static void testHb09AudioSpoolBeforeSshFailureAndAutoStopCaps() throws Exception {
    Path temp = createTempDir("fluxtray-hb09-");
    Path logsDir = temp.resolve("logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    byte[] realPcm = generateSinePcm16kHz(0.25, 440.0);
    MultiMicAudioRecorder audio =
        new MultiMicAudioRecorder(
            fmt -> {
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= realPcm.length) {
                    return -1;
                  }
                  int n = Math.min(length, realPcm.length - cur);
                  System.arraycopy(realPcm, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);

    long nowMs = Instant.parse("2026-11-20T18:30:00Z").toEpochMilli();
    audio.onRobotStateChanged(true, nowMs - 20_000L);
    Thread.sleep(60L);
    audio.onRobotStateChanged(false, nowMs - 5_000L);
    assertTrue(audio.isRecording(), "Audio recording active before pull");

    MockRobotServer baseRio = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    RobotTransport breakerOffTransport =
        new DelegatingRobotTransport(baseRio) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null && remoteCommand.contains("HEARTBEAT_PRESENT=")) {
              throw new IOException("Robot breaker switched off: connection refused");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps breakerOffRobot = new RobotFileOps(breakerOffTransport, lockout, CLOCK, false);

    boolean threwSsh = false;
    try {
      runMgr.pullRun(
          new PullOptions(
              "breaker_off", null, "", "", dsDir, logsDir, null, null, nowMs, false, true, false),
          breakerOffRobot);
    } catch (IOException expected) {
      threwSsh = true;
    }
    assertTrue(threwSsh, "pullRun must propagate SSH breaker-off failure");
    assertTrue(
        !audio.isRecording(),
        "Capture must stop cleanly even when assertRobotDisabledForTransfer throws");
    List<Path> spooledDirs;
    try (Stream<Path> s = Files.list(runMgr.pendingAudioSpoolDir())) {
      spooledDirs = s.filter(Files::isDirectory).toList();
    }
    assertEquals(
        1, spooledDirs.size(), "Durable spool must preserve mentor narration before SSH failure");
    Path spooledWav = spooledDirs.get(0).resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME);
    assertTrue(
        Files.isRegularFile(spooledWav) && Files.size(spooledWav) > 44L,
        "Spooled mentor-audio.wav must exceed 44-byte WAV header");
    audio.close();

    // Post-disable auto-stop timer must stop recording and spool automatically without any pull
    // call.
    Path autoSpoolDir = temp.resolve("auto-spool");
    MultiMicAudioRecorder timedAudio =
        new MultiMicAudioRecorder(
            fmt -> {
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= realPcm.length) {
                    try {
                      Thread.sleep(20L);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return -1;
                    }
                    return 0;
                  }
                  int n = Math.min(length, realPcm.length - cur);
                  System.arraycopy(realPcm, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK,
            150L,
            MultiMicAudioRecorder.MAX_RECORDING_BYTES,
            MultiMicAudioRecorder.MAX_RECORDING_DURATION_MS);
    timedAudio.setSpoolRootDir(autoSpoolDir);
    try {
      timedAudio.onRobotStateChanged(true, nowMs);
      Thread.sleep(40L);
      timedAudio.onRobotStateChanged(false, nowMs + 5_000L);
      for (int i = 0; i < 40 && timedAudio.isRecording(); i++) {
        Thread.sleep(25L);
      }
      assertTrue(!timedAudio.isRecording(), "Post-disable timer must auto-stop recording");
      List<Path> autoSpooled;
      try (Stream<Path> s = Files.list(autoSpoolDir)) {
        autoSpooled = s.filter(Files::isDirectory).toList();
      }
      assertEquals(1, autoSpooled.size(), "Post-disable auto-stop must write durable spool");
      assertTrue(
          Files.size(autoSpooled.get(0).resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME)) > 44L,
          "Auto-spooled mentor-audio.wav must contain PCM payload");
    } finally {
      timedAudio.close();
    }

    // Max recording byte cap must halt unbounded capture and spool safely.
    Path capSpoolDir = temp.resolve("cap-spool");
    List<String> capErrors = new CopyOnWriteArrayList<>();
    MultiMicAudioRecorder cappedAudio =
        new MultiMicAudioRecorder(
            fmt ->
                new MultiMicAudioRecorder.PcmCapturePort() {
                  @Override
                  public int read(byte[] buf, int offset, int length) {
                    int n = Math.min(length, 2048);
                    Arrays.fill(buf, offset, offset + n, (byte) 0x2A);
                    return n;
                  }

                  @Override
                  public void close() {}
                },
            CLOCK,
            15_000L,
            8192L,
            MultiMicAudioRecorder.MAX_RECORDING_DURATION_MS);
    cappedAudio.setSpoolRootDir(capSpoolDir);
    cappedAudio.setErrorListener(capErrors::add);
    try {
      cappedAudio.onRobotStateChanged(true, nowMs + 10_000L);
      for (int i = 0; i < 40 && cappedAudio.isRecording(); i++) {
        Thread.sleep(25L);
      }
      assertTrue(!cappedAudio.isRecording(), "Recording cap must auto-stop capture");
      assertTrue(!capErrors.isEmpty(), "Recording cap must notify errorListener");
      List<Path> capSpooled;
      try (Stream<Path> s = Files.list(capSpoolDir)) {
        capSpooled = s.filter(Files::isDirectory).toList();
      }
      assertEquals(1, capSpooled.size(), "Capped recording must spool cleanly");
      long cappedWavSize =
          Files.size(capSpooled.get(0).resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME));
      assertTrue(
          cappedWavSize == 44L + 8192L,
          "Capped WAV size must match header + cap (got " + cappedWavSize + ")");
    } finally {
      cappedAudio.close();
    }
  }

  private static void testHb10AudioZeroByteReadSpinExitsQuicklyAndNotifies() throws Exception {
    AtomicBoolean closed = new AtomicBoolean(false);
    TargetDataLine zeroReturningLine =
        (TargetDataLine)
            Proxy.newProxyInstance(
                TargetDataLine.class.getClassLoader(),
                new Class<?>[] {TargetDataLine.class},
                (proxy, method, args) -> {
                  return switch (method.getName()) {
                    case "read" -> 0;
                    case "isOpen", "isActive" -> !closed.get();
                    case "close" -> {
                      closed.set(true);
                      yield null;
                    }
                    case "stop", "start", "flush", "drain", "open" -> null;
                    case "available", "getBufferSize", "getFramePosition" -> 0;
                    case "getLongFramePosition", "getMicrosecondPosition" -> 0L;
                    case "getLevel" -> 0.0f;
                    case "isRunning" -> !closed.get();
                    default -> null;
                  };
                });

    List<String> errors = new CopyOnWriteArrayList<>();
    MultiMicAudioRecorder recorder =
        new MultiMicAudioRecorder(
            fmt -> MultiMicAudioRecorder.wrapTargetDataLine(zeroReturningLine), CLOCK);
    recorder.setErrorListener(errors::add);
    try {
      long startMs = System.currentTimeMillis();
      recorder.onRobotStateChanged(true, startMs);
      while (recorder.isCaptureThreadAlive() && (System.currentTimeMillis() - startMs) < 2_000L) {
        Thread.sleep(15L);
      }
      long elapsedMs = System.currentTimeMillis() - startMs;
      assertTrue(
          !recorder.isCaptureThreadAlive(), "0-byte read spin capture thread must exit cleanly");
      assertTrue(
          elapsedMs < 1_000L, "0-byte read spin must abort in < 1 s (got " + elapsedMs + " ms)");
      assertTrue(
          !errors.isEmpty() && errors.get(0).toLowerCase(Locale.ROOT).contains("0-byte"),
          "Error listener must be notified on 0-byte stall: " + errors);
      assertTrue(closed.get(), "Stalled TargetDataLine must be closed on abort");
    } finally {
      recorder.close();
    }
  }

  private static void testHb11SshStreamingBinaryDownloadDirectToDisk() throws Exception {
    Path temp = createTempDir("fluxtray-hb11-");
    Path srcFile = temp.resolve("sample_2560kb.wpilog");
    byte[] binaryData = new byte[2 * 1024 * 1024 + 513];
    for (int i = 0; i < binaryData.length; i++) {
      binaryData[i] = (byte) ((i * 31 + 0x80) & 0xFF);
    }
    Files.write(srcFile, binaryData);

    SshRobotTransport ssh = new SshRobotTransport(List.of("127.0.0.1"), false);
    Path dstFile = temp.resolve("streamed.wpilog");
    SshRobotTransport.ProcessResult res =
        ssh.runLocalProcessToFile(
            List.of("/bin/cat", srcFile.toAbsolutePath().toString()),
            null,
            dstFile,
            Duration.ofSeconds(10));
    assertEquals(0, res.exitCode(), "Streaming binary download must exit 0");
    assertEquals("", res.stdout(), "Streaming download must not decode stdout to UTF-8 String");
    assertEquals(
        0, res.stdoutBytes().length, "Streaming download must not buffer stdout in byte[]");
    assertTrue(
        Arrays.equals(binaryData, Files.readAllBytes(dstFile)),
        "Streamed binary .wpilog must match source byte-for-byte");

    Path failedDst = temp.resolve("failed.wpilog");
    SshRobotTransport.ProcessResult failRes =
        ssh.runLocalProcessToFile(
            List.of("/bin/sh", "-c", "printf 'PARTIAL'; echo 'LOCKOUT: enabled' >&2; exit 42"),
            null,
            failedDst,
            Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        failRes.exitCode(),
        "Streaming download must preserve exit 42");
    assertTrue(!Files.exists(failedDst), "Partial target file must be deleted on non-zero exit");
  }

  private static void testHb12UpdaterOptInTimeoutSemVerTransientRetryAndWindowsQuoting()
      throws Exception {
    String prevAutoProp = System.getProperty("flux.autoupdate");
    try {
      System.clearProperty("flux.autoupdate");
      assertTrue(
          !FluxTrayMain.isAutoUpdateEnabled(FluxTrayCli.parse(new String[] {"--tray"})),
          "Auto-update must be OFF by default");
      assertTrue(
          FluxTrayMain.isAutoUpdateEnabled(
              FluxTrayCli.parse(new String[] {"--tray", "--auto-update"})),
          "--auto-update must opt in");
      System.setProperty("flux.autoupdate", "true");
      assertTrue(
          !FluxTrayMain.isAutoUpdateEnabled(
              FluxTrayCli.parse(new String[] {"--tray", "--no-auto-update"})),
          "--no-auto-update must override -Dflux.autoupdate=true");
      boolean conflictingAutoRejected = false;
      try {
        FluxTrayCli.parse(new String[] {"--tray", "--auto-update", "--no-auto-update"});
      } catch (FluxTrayCli.CliUsageException expected) {
        conflictingAutoRejected = true;
      }
      assertTrue(
          conflictingAutoRejected, "Combining --auto-update and --no-auto-update must fail closed");
    } finally {
      if (prevAutoProp != null) {
        System.setProperty("flux.autoupdate", prevAutoProp);
      } else {
        System.clearProperty("flux.autoupdate");
      }
    }

    assertTrue(
        ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff", "v2027.2.0-ct-handoff-2"),
        "Suffixed upgrade ct-handoff -> ct-handoff-2 must be detected as newer");
    assertTrue(
        !ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff-2", "v2027.2.0-ct-handoff"),
        "Reverse suffixed downgrade must return false");
    assertTrue(
        ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff-2", "v2027.2.0-ct-handoff-10"),
        "Numeric prerelease token comparison must treat 10 > 2");
    assertTrue(
        !ReleaseVersionHelper.isNewerVersion("2027.2.0+build.1", "v2027.2.0+build.2"),
        "+build metadata must be ignored for SemVer precedence");
    assertTrue(
        !ReleaseVersionHelper.isNewerVersion("2027.2.0", "v2027.2.0+build.99"),
        "+build metadata must never trigger false upgrade on same core");
    assertTrue(
        ReleaseVersionHelper.isNewerVersion("2027.2.0+build.1", "v2027.2.1"),
        "Higher patch after stripping +build must be newer");

    String trickyJson =
        "{\"tag_name\":\"v2027.3.0\",\"body\":\"Notes: \\\"assets\\\":"
            + " [{\\\"name\\\":\\\"FluxTray.jar\\\",\\\"browser_download_url\\\":\\\"https://evil.invalid/bad.jar\\\"}]\",\"draft\":false,\"prerelease\":false,"
            + "\"assets\":[{\"name\":\"FluxTray.jar\",\"browser_download_url\":\"https://good.invalid/FluxTray.jar\"},"
            + "{\"name\":\"FluxTray.jar.sha256\",\"browser_download_url\":\"https://good.invalid/FluxTray.jar.sha256\"}]}";
    var parsed = ReleaseVersionHelper.parseLatestReleaseJson(trickyJson);
    assertTrue(parsed.isPresent(), "Tricky release JSON must parse");
    assertEquals(
        "https://good.invalid/FluxTray.jar",
        parsed.get().jarDownloadUrl(),
        "Real top-level assets array must win over \"assets\" inside body string");

    assertTrue(
        !GitHubReleaseUpdater.isSameOrigin(
            URI.create("https://api.github.com/repos/a/b"),
            URI.create("https://objects.githubusercontent.com/file")),
        "Different host must not be same origin");

    Path temp = createTempDir("fluxtray-hb12-");
    Path hangingJava = temp.resolve("hanging-java.sh");
    Files.writeString(
        hangingJava,
        "#!/bin/sh\necho 'starting hung self-test'\nsleep 30\ntrue\n",
        StandardCharsets.UTF_8);
    hangingJava.toFile().setExecutable(true);
    Path dummyJar = temp.resolve("dummy.jar");
    Files.writeString(dummyJar, "DUMMY", StandardCharsets.UTF_8);
    long stStart = System.currentTimeMillis();
    boolean stPassed =
        UpdateSwapLauncher.runJarSelfTest(hangingJava, dummyJar, Duration.ofMillis(400));
    long stElapsed = System.currentTimeMillis() - stStart;
    assertTrue(!stPassed, "Hanging --self-test process must fail closed");
    assertTrue(
        stElapsed < 3_500L,
        "Hanging --self-test must time out promptly (elapsed=" + stElapsed + " ms)");

    Path oldJar = temp.resolve("FluxTray.jar");
    Files.writeString(oldJar, "OLD_JAR", StandardCharsets.UTF_8);
    Path validNewJar = temp.resolve("valid.jar");
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(validNewJar))) {
      zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      zos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("frc/flux/tray/FluxTrayMain.class"));
      zos.write(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
      zos.closeEntry();
    }
    byte[] jarBytes = Files.readAllBytes(validNewJar);
    String sha = ReleaseVersionHelper.sha256Hex(jarBytes);
    AtomicInteger jarDownloadAttempts = new AtomicInteger(0);
    GitHubReleaseUpdater.HttpGetPort flakyHttp =
        (url, accept, token, timeout) -> {
          if (url.endsWith("/releases/latest")) {
            return new GitHubReleaseUpdater.HttpResult(
                200,
                ("{\"tag_name\":\"v2027.2.0-ct-handoff-2\",\"draft\":false,\"prerelease\":false,\"assets\":["
                     + "{\"name\":\"FluxTray.jar\",\"browser_download_url\":\"https://api.example/jar\"},"
                     + "{\"name\":\"FluxTray.jar.sha256\",\"browser_download_url\":\"https://api.example/sha\"}]}")
                    .getBytes(StandardCharsets.UTF_8));
          }
          if (url.endsWith("/sha")) {
            return new GitHubReleaseUpdater.HttpResult(
                200, (sha + "  FluxTray.jar\n").getBytes(StandardCharsets.UTF_8));
          }
          if (jarDownloadAttempts.incrementAndGet() == 1) {
            throw new IOException("Simulated transient socket reset");
          }
          return new GitHubReleaseUpdater.HttpResult(200, jarBytes);
        };
    GitHubReleaseUpdater transientUpdater =
        new GitHubReleaseUpdater(
            "FRC-Flux-Robotics/FluxTray",
            "https://api.example",
            "2027.2.0-ct-handoff",
            "secret-token",
            flakyHttp,
            (javaExe, staged) -> true,
            (pid, tgt, stg, bak, javaExe, args) -> {});
    boolean threwTransient = false;
    try {
      transientUpdater.checkAndStageUpdate(oldJar, List.of("--tray"), false, () -> true);
    } catch (IOException expected) {
      threwTransient = expected.getMessage().contains("transient socket reset");
    }
    assertTrue(threwTransient, "Transient download failure must throw IOException");
    assertEquals(
        null,
        transientUpdater.lastFailedTag(),
        "Transient download IOException must NOT permanently latch lastFailedTag");
    var retryOutcome =
        transientUpdater.checkAndStageUpdate(oldJar, List.of("--tray"), false, () -> true);
    assertTrue(
        retryOutcome.stagedForRestart(),
        "Subsequent update attempt after transient error must retry and succeed");

    String winCmd =
        UpdateSwapLauncher.buildWindowsSwapScript(
            4321L,
            Path.of("C:\\Users\\Jane 100% Doe\\FluxTray.jar"),
            Path.of("C:\\Users\\Jane 100% Doe\\FluxTray.jar.new"),
            Path.of("C:\\Users\\Jane 100% Doe\\FluxTray.jar.bak"),
            Path.of("C:\\Program Files\\Eclipse Adoptium\\jdk-17\\bin\\javaw.exe"),
            List.of("--tray", "--code-dir", "G:\\My Drive\\100% Team\\code\\"),
            Map.of("flux.state.dir", "C:\\Users\\Jane 100% Doe\\.fluxtray\\"));
    assertTrue(
        winCmd.contains("setlocal DisableDelayedExpansion"),
        "Windows swap script must disable delayed expansion");
    assertTrue(
        winCmd.contains("Jane 100%% Doe"), "Windows swap script must double % to %% in paths");
    assertTrue(
        winCmd.contains("\"G:\\My Drive\\100%% Team\\code\\\\\""),
        "Windows arg quoting must escape % and trailing backslash safely: " + winCmd);
    assertTrue(
        winCmd.contains("\"-Dflux.state.dir=C:\\Users\\Jane 100%% Doe\\.fluxtray\\\\\""),
        "Windows swap script must preserve -Dflux.* JVM properties: " + winCmd);
    assertTrue(
        winCmd.contains("del /F /Q \"%~f0\""),
        "Windows swap script must self-clean temp .cmd file");
    List<String> winLaunchCmd =
        UpdateSwapLauncher.buildWindowsHelperLaunchCommand(
            Path.of("C:\\Users\\Jane Doe\\AppData\\Local\\Temp\\fluxtray-apply.cmd"));
    assertTrue(
        winLaunchCmd.stream().noneMatch(a -> "start".equalsIgnoreCase(a)),
        "Windows helper launcher must not use cmd /c start /B");

    FluxTrayMain.runSelfTest(CLOCK);
  }

  private static void testHb13SingleInstanceLockContentionAndRelease() throws Exception {
    Path temp = createTempDir("fluxtray-hb13-");
    Path lockFile = temp.resolve(TrayUi.SingleInstanceLock.LOCK_FILE_NAME);

    var firstOpt = TrayUi.SingleInstanceLock.tryAcquire(lockFile);
    assertTrue(firstOpt.isPresent(), "First single-instance lock acquisition must succeed");
    try (TrayUi.SingleInstanceLock first = firstOpt.get()) {
      assertEquals(lockFile, first.lockFile(), "Lock file path matches requested stateDir lock");
      var secondOpt = TrayUi.SingleInstanceLock.tryAcquire(lockFile);
      assertTrue(
          secondOpt.isEmpty(),
          "Second single-instance lock acquisition on same lock file must fail cleanly");
    }

    var thirdOpt = TrayUi.SingleInstanceLock.tryAcquire(lockFile);
    assertTrue(thirdOpt.isPresent(), "Lock must be re-acquirable after clean release");
    thirdOpt.get().close();
  }

  private static void testHb14LockedDriverStationLogSkippedWithoutAbortingPull() throws Exception {
    Path temp = createTempDir("fluxtray-hb14-");
    Path logsDir = temp.resolve("drive-logs");
    Path dsDir = temp.resolve("ds-logs");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-20_19-00-00", "FUEL", "feedface");

    byte[] realPcm = generateSinePcm16kHz(0.20, 440.0);
    MultiMicAudioRecorder audio =
        new MultiMicAudioRecorder(
            fmt -> {
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= realPcm.length) {
                    return -1;
                  }
                  int n = Math.min(length, realPcm.length - cur);
                  System.arraycopy(realPcm, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);

    long nowMs = Instant.parse("2026-11-20T19:00:30Z").toEpochMilli();
    audio.onRobotStateChanged(true, nowMs - 20_000L);
    Thread.sleep(60L);
    audio.onRobotStateChanged(false, nowMs - 5_000L);

    Path unlockedDs = dsDir.resolve("2026_11_20_19_00_00.dslog");
    Path lockedDs = dsDir.resolve("2026_11_20_19_00_15.dslog");
    Files.writeString(unlockedDs, "UNLOCKED_DSLOG", StandardCharsets.UTF_8);
    Files.writeString(lockedDs, "LOCKED_DSLOG", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(unlockedDs, FileTime.fromMillis(nowMs));
    Files.setLastModifiedTime(lockedDs, FileTime.fromMillis(nowMs));

    try {
      Files.setPosixFilePermissions(lockedDs, Set.of());
      assertTrue(!Files.isReadable(lockedDs), "Locked .dslog must be unreadable in test");

      RobotSafetyLockout lockout = new RobotSafetyLockout();
      RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
      RunPullPipeline runMgr =
          new RunPullPipeline(
              temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
      CompletedRunBundle bundle =
          runMgr.pullRun(
              new PullOptions(
                  "hb14_run", null, "", "", dsDir, logsDir, null, null, nowMs, false, true, false),
              rio);
      assertTrue(
          bundle != null && Files.isRegularFile(bundle.zipArchive()),
          "Pull must succeed despite locked active .dslog");
      byte[] wavBytes =
          readZipEntryBytes(
              bundle.zipArchive(), "hb14_run/" + MultiMicAudioRecorder.AUDIO_FILE_NAME);
      assertTrue(wavBytes.length > 44, "Audio preserved when locked .dslog is skipped");
      String wpilog =
          readZipEntryText(bundle.zipArchive(), "hb14_run/akit_2026-11-20_19-00-00.wpilog");
      assertTrue(
          wpilog.contains("WPILOG_SIMULATED"), ".wpilog intact when locked .dslog is skipped");
      String unlockedContent =
          readZipEntryText(bundle.zipArchive(), "hb14_run/2026_11_20_19_00_00.dslog");
      assertEquals("UNLOCKED_DSLOG", unlockedContent, "Unlocked .dslog still bundled");
      try (ZipFile zf = new ZipFile(bundle.zipArchive().toFile())) {
        assertEquals(
            null,
            zf.getEntry("hb14_run/2026_11_20_19_00_15.dslog"),
            "Locked unreadable .dslog must be cleanly skipped");
      }
    } finally {
      Files.setPosixFilePermissions(
          lockedDs, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      audio.close();
    }
  }

  private static void testHb15DriveWatcherCachesValidationAndBacksOffWhenUnreachable()
      throws Exception {
    Path temp = createTempDir("fluxtray-hb15-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setReachable(false);

    AtomicInteger reachableProbes = new AtomicInteger(0);
    RobotTransport countingTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public boolean isReachable() {
            reachableProbes.incrementAndGet();
            return super.isReachable();
          }
        };

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("hb15.jar"), "HB15_PACKAGE_JAR");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_hb15_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_hb15", "roborio-2026", "STABLE", "abc1234", false, configShaOf(cfg), "boris"),
        jar,
        cfg);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps countingRobot = new RobotFileOps(countingTransport, lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            countingRobot,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long baseMs = 1_763_660_000_000L;
    for (int i = 0; i < 20; i++) {
      PollOutcome out = watcher.pollOnce(baseMs + i * 1_000L);
      assertEquals(ActionType.NONE, out.action(), "Unreachable poll " + i + " must stay NONE");
    }
    assertEquals(
        1,
        watcher.packageValidationExtractCount(),
        "20 unreachable polls must extract pending ZIP at most once");
    assertTrue(
        reachableProbes.get() <= 5,
        "Exponential backoff must bound unreachable probes over 20s (got "
            + reachableProbes.get()
            + ")");

    rioServer.setReachable(true);
    watcher.resetUnreachableBackoff();
    PollOutcome deployed = watcher.pollOnce(baseMs + 21_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE, deployed.action(), "Package deploys once robot returns");
    assertEquals(
        1,
        watcher.packageValidationExtractCount(),
        "Cached validation avoids redundant ZIP re-extraction on reconnect");
    audio.close();
  }

  private static void testCrashBootRecoveryAllowsDeployAndRestoreWhenNoRobotJvmRunning()
      throws Exception {
    long remoteNowSec = 1_763_660_000L;
    AtomicReference<String> probeResponse = new AtomicReference<>("");
    SshRobotTransport.ProcessRunner stubRunner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          if (cmd.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(0, probeResponse.get(), "");
          }
          return new SshRobotTransport.ProcessResult(0, "OK\n", "");
        };
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport sshTransport =
        new SshRobotTransport(List.of("10.104.13.2"), false, stubRunner);
    RobotFileOps transport =
        new RobotFileOps(
            sshTransport, lockout, CLOCK, false, FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);

    probeResponse.set(
        "REMOTE_EPOCH_SEC=" + remoteNowSec + "\nROBOT_JVM_RUNNING=0\nHEARTBEAT_PRESENT=0\n");
    transport.assertRobotDisabledForTransfer("crashRecoveryAbsent");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=0\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=DISABLED\n"
            + "ENABLED=false\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=FUEL\n");
    transport.assertRobotDisabledForTransfer("crashRecoveryStale");

    probeResponse.set(
        "REMOTE_EPOCH_SEC=" + remoteNowSec + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=0\n");
    boolean blockedLiveAbsent = false;
    try {
      transport.assertRobotDisabledForTransfer("liveJvmAbsent");
    } catch (IllegalStateException expected) {
      blockedLiveAbsent = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(blockedLiveAbsent, "Absent heartbeat with live robot JVM must still fail closed");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=DISABLED\n"
            + "ENABLED=false\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=FUEL\n");
    boolean blockedLiveStale = false;
    try {
      transport.assertRobotDisabledForTransfer("liveJvmStale");
    } catch (IllegalStateException expected) {
      blockedLiveStale = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(blockedLiveStale, "Stale heartbeat with live robot JVM must still fail closed");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=0\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=ENABLED\n"
            + "ENABLED=true\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=FUEL\n");
    boolean blockedFreshEnabled = false;
    try {
      transport.assertRobotDisabledForTransfer("freshEnabled");
    } catch (IllegalStateException expected) {
      blockedFreshEnabled = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(blockedFreshEnabled, "Fresh ENABLED heartbeat must always block transfers");

    String inlineGuard = transport.buildInlineHeartbeatGuard();
    assertTrue(
        inlineGuard.contains("/proc/[0-9]*/comm") && inlineGuard.contains("_jvm"),
        "Inline guard must check /proc/[0-9]*/comm for running Java processes");
    SshRobotTransport.ProcessResult syntaxCheck =
        sshTransport.runLocalProcess(
            List.of("/bin/sh", "-n", "-c", inlineGuard + " && echo OK"),
            null,
            Duration.ofSeconds(5));
    assertEquals(
        0, syntaxCheck.exitCode(), "Inline heartbeat guard must pass POSIX sh -n syntax check");
  }

  private static void testPreDeployAndPreRestoreLogPullFailureIsNonFatalExceptLockout()
      throws Exception {
    Path temp = createTempDir("fluxtray-nonfatal-prepull-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-21_12-00-00", "FUEL", "cafebabe");

    AtomicBoolean failDownloadIo = new AtomicBoolean(true);
    AtomicBoolean failListLockout = new AtomicBoolean(false);
    RobotTransport flakyLogTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (failListLockout.get()
                && remoteCommand != null
                && remoteCommand.contains("seen_roots='|'")) {
              throw new IllegalStateException("LOCKOUT [/tmp/flux-robot-state]: Robot is ENABLED");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }

          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (failDownloadIo.get()) {
              throw new IOException("Simulated Drive/SSH log download failure");
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }
        };

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path jar = writeMinimalJar(temp.resolve("fix.jar"), "FIXED_PACKAGE_JAR");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_fix_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_fix", "roborio-2026", "STABLE", "def5678", false, cfgSha, "boris"),
        jar,
        cfg);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps flakyLogRobot = new RobotFileOps(flakyLogTransport, lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<String> notifications = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            flakyLogRobot,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> notifications.add(lvl + ":" + title + ":" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    // TRAY-UX-04: Routine deploy MUST hold on failed pre-deploy log backup without touching robot.
    long baseMs = 1_763_660_100_000L;
    watcher.pollOnce(baseMs);
    PollOutcome held = watcher.pollOnce(baseMs + 1_000L);
    assertEquals(
        ActionType.HELD_BACKUP_FAILED,
        held.action(),
        "Routine package deploy must hold when pre-deploy log backup hits IOException");
    assertEquals(0, rioServer.restartCount(), "Live robot untouched when backup fails");
    assertTrue(
        notifications.stream().anyMatch(n -> n.contains("Backup Failed")),
        "Backup failure notification must be emitted");

    // Once downloads succeed, deploy passes and seeds prev_stable.jar for crash recovery check.
    failDownloadIo.set(false);
    PollOutcome deployed = watcher.pollOnce(baseMs + 5_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        deployed.action(),
        "Package deploy succeeds once pre-deploy log backup recovers");

    // Deliberate Restore STABLE still proceeds on failed log pull with an evidence warning.
    rioServer.seedSimulatedMatchLogs("2026-11-21_12-05-00", "FUEL", "cafebabe");
    failDownloadIo.set(true);
    int restartsBeforeRestore = rioServer.restartCount();
    try (TrayController coord =
        new TrayController(
            flakyLogRobot,
            deployer,
            runMgr,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            CLOCK,
            (lvl, title, msg) -> notifications.add(lvl + ":" + title + ":" + msg),
            (status, host) -> {})) {
      coord.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
    }
    assertEquals(
        restartsBeforeRestore + 1,
        rioServer.restartCount(),
        "Manual Restore STABLE must still restore prev_stable and restart despite log pull"
            + " IOException");
    assertTrue(
        notifications.stream()
            .anyMatch(
                n -> n.contains("Pre-Restore Log Pull Skipped") && n.contains("EVIDENCE WARNING")),
        "Evidence warning toast must be emitted when pre-restore log pull is skipped");

    failDownloadIo.set(false);
    failListLockout.set(true);
    writeMinimalJar(jar, "LOCKOUT_TEST_JAR");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_fix2_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_fix2", "roborio-2026", "STABLE", "abc9999", false, cfgSha, "boris"),
        jar,
        cfg);
    watcher.pollOnce(baseMs + 10_000L);
    boolean lockoutAborted = false;
    try {
      watcher.pollOnce(baseMs + 11_000L);
    } catch (IllegalStateException expected) {
      lockoutAborted = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(lockoutAborted, "Live LOCKOUT during pre-deploy log pull must abort deploy");
    audio.close();
  }

  private static void testReadDiagnosticsUsesBusyBoxSafeDfKilobytes() throws Exception {
    AtomicReference<String> capturedScript = new AtomicReference<>("");
    SshRobotTransport.ProcessRunner runner =
        (argv, stdin, timeout) -> {
          String script = argv.get(argv.size() - 1);
          capturedScript.set(script);
          return new SshRobotTransport.ProcessResult(
              0,
              "INT=285|450\nUSB=1|14800|15200\nWPI=3|4096\nHOOT=0|0\nPID=4321\nUP=up 5 min\n",
              "");
        };
    SshRobotTransport sshTransport = new SshRobotTransport(List.of("10.104.13.2"), false, runner);
    RobotFileOps ops = new RobotFileOps(sshTransport, null, CLOCK, false);
    RobotFileOps.RobotDiagnostics diag = ops.readDiagnostics();
    assertTrue(
        !capturedScript.get().contains("df -Pm"), "readDiagnostics must not use GNU-only df -Pm");
    assertTrue(
        capturedScript.get().contains("df -k "), "readDiagnostics must use BusyBox-safe df -k");
    assertEquals(285L, diag.internalFreeMb(), "Parsed internal free MB");
    assertEquals(450L, diag.internalTotalMb(), "Parsed internal total MB");
    assertTrue(diag.usbMounted(), "Parsed USB mounted flag");
    assertEquals(14800L, diag.usbFreeMb(), "Parsed USB free MB");

    String awkTest =
        "printf 'Filesystem 1K-blocks Used Available Use%% Mounted on\\n"
            + "/dev/ubi0_0\\n"
            + "  512000 102400 409600 20%% /\\n' | "
            + "awk 'NR==1{next} NF==1{dev=$1; next} "
            + "{if(dev==\"\"){dev=$1}; avail=int($(NF-2)/1024); tot=int($(NF-4)/1024); "
            + "printf \"%s|%d|%d\\n\", dev, avail, tot; exit}'";
    SshRobotTransport.ProcessResult awkRes =
        sshTransport.runLocalProcess(
            List.of("/bin/sh", "-c", awkTest), null, Duration.ofSeconds(5));
    assertEquals(0, awkRes.exitCode(), "Wrapped BusyBox df -k awk parser exits 0");
    assertEquals("/dev/ubi0_0|400|500", awkRes.stdout().trim(), "Wrapped BusyBox df -k parses MB");
  }

  private static void testDriveWatcherOfflineSyncAndPerRobotMultiChassisUpdates() throws Exception {
    Path temp = createTempDir("fluxtray-offline-multirobot-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer fuel = new MockRobotServer(temp.resolve("rio-fuel"), "roborio-2026");
    fuel.setSimulateRebootOnRestart(true);
    fuel.setRobotIdentityFile("FUEL");
    fuel.setRobotStateFile(false, false, "FUEL");
    fuel.setReachable(false);

    MockRobotServer coral = new MockRobotServer(temp.resolve("rio-coral"), "roborio-2026");
    coral.setSimulateRebootOnRestart(true);
    coral.setRobotIdentityFile("CORAL");
    coral.setRobotStateFile(false, false, "CORAL");
    coral.setReachable(true);

    MockRobotServer chassis3 = new MockRobotServer(temp.resolve("rio-chassis3"), "roborio-2026");
    chassis3.setSimulateRebootOnRestart(true);
    chassis3.setRobotIdentityFile("CHASSIS_3");
    chassis3.setRobotStateFile(false, false, "CHASSIS_3");
    chassis3.setReachable(true);

    AtomicReference<MockRobotServer> activeRobot = new AtomicReference<>(fuel);
    RobotTransport switchableTransport = new DelegatingRobotTransport(activeRobot::get);

    Path pkgCfg = createSampleFluxFigConfigs(temp.resolve("pkg-cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("v2.jar"), "V2_OFFLINE_SYNC_JAR");
    Path pkgZip =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2",
                "roborio-2026",
                "STABLE",
                "abc2222",
                false,
                configShaOf(pkgCfg),
                "boris"),
            jar,
            pkgCfg);
    createSampleFluxFigConfigs(codeDir.resolve("configs"), "Drivetrain", 55.0);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps switchableRobot = new RobotFileOps(switchableTransport, lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            switchableRobot,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_763_670_000_000L;
    for (int i = 0; i < 6; i++) {
      assertEquals(
          ActionType.NONE,
          watcher.pollOnce(t + i * 1_000L).action(),
          "Offline home-Wi-Fi poll " + i + " must stay NONE while robot disconnected");
    }
    assertEquals(1, watcher.packageValidationExtractCount(), "Offline ZIP validated once");
    assertEquals(0, fuel.restartCount(), "FUEL untouched while disconnected");

    fuel.setReachable(true);
    watcher.onRobotConnected();
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        watcher.pollOnce(t + 7_000L).action(),
        "Connecting FUEL deploys queued offline package");
    assertEquals(
        ActionType.NONE,
        watcher.pollOnce(t + 8_000L).action(),
        "Queued configs stabilize poll 1 on FUEL");
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        watcher.pollOnce(t + 9_000L).action(),
        "Queued configs push on FUEL");
    assertEquals(
        ActionType.NONE,
        watcher.pollOnce(t + 10_000L).action(),
        "FUEL stays idle once both package and configs are applied");
    assertEquals(2, fuel.restartCount(), "FUEL restarted once for package and once for configs");

    watcher.onRobotDisconnected();
    activeRobot.set(coral);
    DriveWatcher rebootedWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            switchableRobot,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    rebootedWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 20_000L).action(),
        "Fresh watcher poll 1 stabilizes package for CORAL");
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        rebootedWatcher.pollOnce(t + 21_000L).action(),
        "CORAL receives the same offline package already deployed to FUEL");
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 22_000L).action(),
        "CORAL configs stabilize poll 1");
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        rebootedWatcher.pollOnce(t + 23_000L).action(),
        "CORAL receives the same offline configs already pushed to FUEL");
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 24_000L).action(),
        "CORAL stays idle once updated");
    assertEquals(2, coral.restartCount(), "CORAL restarted once for package and once for configs");

    rebootedWatcher.onRobotDisconnected();
    activeRobot.set(fuel);
    rebootedWatcher.onRobotConnected();
    for (int i = 0; i < 4; i++) {
      assertEquals(
          ActionType.NONE,
          rebootedWatcher.pollOnce(t + 30_000L + i * 1_000L).action(),
          "Reconnecting FUEL must not redeploy already-applied package/configs");
    }
    assertEquals(2, fuel.restartCount(), "FUEL restart count unchanged on reconnect");

    Files.deleteIfExists(pkgZip);
    deleteCsvsInDir(codeDir.resolve("configs"));
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 40_000L).action(),
        "Empty code/ stays idle for FUEL");
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 66_000L).action(),
        "FUEL never auto-restores on empty code/");
    assertEquals(2, fuel.restartCount(), "FUEL restart count unchanged on empty code/");

    rebootedWatcher.onRobotDisconnected();
    activeRobot.set(coral);
    rebootedWatcher.onRobotConnected();
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 70_000L).action(),
        "Empty code/ stays idle for CORAL");
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 96_000L).action(),
        "CORAL never auto-restores on empty code/");
    assertEquals(2, coral.restartCount(), "CORAL restart count unchanged on empty code/");

    rebootedWatcher.onRobotDisconnected();
    activeRobot.set(chassis3);
    rebootedWatcher.onRobotConnected();
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 100_000L).action(),
        "Untouched CHASSIS_3 does not trigger spurious rollback");
    assertEquals(
        ActionType.NONE,
        rebootedWatcher.pollOnce(t + 130_000L).action(),
        "Untouched CHASSIS_3 stays idle after 30 s");
    assertEquals(0, chassis3.restartCount(), "CHASSIS_3 was never restarted");
    audio.close();
  }

  private static void testFailedDeployBacksOffAndRotatesRollbackRingOnce() throws Exception {
    Path temp = createTempDir("fluxtray-tray-f1-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio-a"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    String activeJar = rioServer.fileOps(lockout, CLOCK).resolveActiveJarRemotePath();

    Files.writeString(rioServer.rootDir().resolve(activeJar), "JAR_V6", StandardCharsets.UTF_8);
    Files.writeString(
        rioServer.rootDir().resolve("deploy/version.txt"), "DEPLOY_V6", StandardCharsets.UTF_8);
    for (int slot = 1; slot <= 5; slot++) {
      String tag = "V" + (6 - slot);
      Files.writeString(
          rioServer.rootDir().resolve("jars/prev_" + slot + ".jar"),
          "JAR_" + tag,
          StandardCharsets.UTF_8);
      Path slotDeploy = rioServer.rootDir().resolve("jars/prev_" + slot + "_deploy");
      Files.createDirectories(slotDeploy);
      Files.writeString(slotDeploy.resolve("version.txt"), "DEPLOY_" + tag, StandardCharsets.UTF_8);
    }

    AtomicBoolean failRestart = new AtomicBoolean(true);
    AtomicInteger restartAttempts = new AtomicInteger(0);
    AtomicInteger jarUploads = new AtomicInteger(0);
    RobotTransport restartFailTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult put(
              Path localFile, String remotePath, String preCommand, Duration timeout)
              throws IOException {
            if (remotePath != null && remotePath.contains(activeJar)) {
              jarUploads.incrementAndGet();
            }
            return super.put(localFile, remotePath, preCommand, timeout);
          }

          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null && remoteCommand.contains("frcKillRobot.sh")) {
              restartAttempts.incrementAndGet();
              if (failRestart.get()) {
                throw new IOException("Simulated frcKillRobot.sh failure");
              }
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps restartFailRobot = new RobotFileOps(restartFailTransport, lockout, CLOCK, false);

    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("cfg-v7"), "Drivetrain", 60.0);
    Path jarV7 = writeMinimalJar(temp.resolve("v7.jar"), "JAR_V7");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_v7_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_v7", "roborio-2026", "STABLE", "7777777", false, configShaOf(cfgDir), "boris"),
        jarV7,
        cfgDir);

    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<String> errorToasts = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            restartFailRobot,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {
              if ("ERROR".equalsIgnoreCase(lvl)) {
                errorToasts.add(title + ":" + msg);
              }
            },
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long baseMs = 1_763_700_000_000L;
    assertEquals(ActionType.NONE, watcher.pollOnce(baseMs).action(), "Poll 0 stabilizes package");
    for (int i = 1; i <= 6; i++) {
      PollOutcome out = watcher.pollOnce(baseMs + i * 1_000L);
      assertEquals(ActionType.NONE, out.action(), "Failing deploy poll " + i + " backs off");
    }
    assertTrue(
        restartAttempts.get() <= 2,
        "Exponential backoff must limit 6 1s polls to <= 2 attempts (got "
            + restartAttempts.get()
            + ")");
    assertEquals(1, jarUploads.get(), "Retry must resume at restart without re-uploading JAR");
    assertEquals(
        1, errorToasts.size(), "Identical repeated deploy failures must toast strictly once");
    assertEquals(
        "JAR_V6",
        Files.readString(rioServer.rootDir().resolve("jars/prev_1.jar"), StandardCharsets.UTF_8),
        "prev_1 holds previous active JAR_V6");
    assertEquals(
        "JAR_V5",
        Files.readString(rioServer.rootDir().resolve("jars/prev_2.jar"), StandardCharsets.UTF_8),
        "prev_2 must remain JAR_V5 (ring rotated once)");
    assertEquals(
        "JAR_V4",
        Files.readString(rioServer.rootDir().resolve("jars/prev_3.jar"), StandardCharsets.UTF_8),
        "prev_3 must remain JAR_V4 (ring rotated once)");
    assertEquals(
        "JAR_V3",
        Files.readString(rioServer.rootDir().resolve("jars/prev_4.jar"), StandardCharsets.UTF_8),
        "prev_4 must remain JAR_V3 (ring rotated once)");
    assertEquals(
        "JAR_V2",
        Files.readString(rioServer.rootDir().resolve("jars/prev_5.jar"), StandardCharsets.UTF_8),
        "prev_5 must remain JAR_V2 (ring rotated once)");

    failRestart.set(false);
    PollOutcome recovered = watcher.pollOnce(baseMs + 10_000L);
    assertEquals(ActionType.DEPLOYED_PACKAGE, recovered.action(), "Retry succeeds after recovery");
    assertEquals(1, jarUploads.get(), "Recovery retry still does not re-upload JAR");
    assertEquals(
        "JAR_V7", readJarMarker(rioServer.rootDir().resolve(activeJar)), "Active JAR is V7");
    assertEquals(
        "JAR_V5",
        Files.readString(rioServer.rootDir().resolve("jars/prev_2.jar"), StandardCharsets.UTF_8),
        "prev_2 still JAR_V5 after recovery");

    MockRobotServer rioB = new MockRobotServer(temp.resolve("rio-b"), "roborio-2026");
    rioB.setSimulateRebootOnRestart(true);
    rioB.setRobotIdentityFile("CORAL");
    rioB.setRobotStateFile(false, false, "CORAL");
    Files.writeString(rioB.rootDir().resolve(activeJar), "JAR_V6", StandardCharsets.UTF_8);
    for (int slot = 1; slot <= 5; slot++) {
      String tag = "V" + (6 - slot);
      Files.writeString(
          rioB.rootDir().resolve("jars/prev_" + slot + ".jar"),
          "JAR_" + tag,
          StandardCharsets.UTF_8);
      Path slotDeploy = rioB.rootDir().resolve("jars/prev_" + slot + "_deploy");
      Files.createDirectories(slotDeploy);
      Files.writeString(slotDeploy.resolve("version.txt"), "DEPLOY_" + tag, StandardCharsets.UTF_8);
    }
    AtomicInteger uploadAttemptsB = new AtomicInteger(0);
    RobotTransport uploadFailTransport =
        new DelegatingRobotTransport(rioB) {
          @Override
          public ExecResult put(
              Path localFile, String remotePath, String preCommand, Duration timeout)
              throws IOException {
            if (remotePath.contains(activeJar)) {
              uploadAttemptsB.incrementAndGet();
              throw new IOException("Simulated SSH drop mid-JAR upload");
            }
            return super.put(localFile, remotePath, preCommand, timeout);
          }
        };
    RobotFileOps uploadFailRobot = new RobotFileOps(uploadFailTransport, lockout, CLOCK, false);
    List<String> errorToastsB = new CopyOnWriteArrayList<>();
    DriveWatcher watcherB =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            uploadFailRobot,
            new PackageDeployer(lockout, "ct-laptop", CLOCK),
            runMgr,
            lockout,
            (lvl, title, msg) -> {
              if ("ERROR".equalsIgnoreCase(lvl)) {
                errorToastsB.add(title + ":" + msg);
              }
            },
            temp.resolve("state-b"),
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcherB.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    watcherB.pollOnce(baseMs);
    for (int i = 1; i <= 6; i++) {
      assertEquals(
          ActionType.NONE,
          watcherB.pollOnce(baseMs + i * 1_000L).action(),
          "Upload fail backs off");
    }
    assertTrue(uploadAttemptsB.get() <= 2, "Upload failure must also back off to <= 2 attempts");
    assertEquals(1, errorToastsB.size(), "Repeated upload failure must toast strictly once");
    assertEquals(
        "JAR_V6",
        Files.readString(rioB.rootDir().resolve(activeJar), StandardCharsets.UTF_8),
        "Active JAR remains V6");
    assertEquals(
        "JAR_V5",
        Files.readString(rioB.rootDir().resolve("jars/prev_2.jar"), StandardCharsets.UTF_8),
        "prev_2 stays JAR_V5 on upload retry");
    assertEquals(
        "JAR_V2",
        Files.readString(rioB.rootDir().resolve("jars/prev_5.jar"), StandardCharsets.UTF_8),
        "prev_5 stays JAR_V2 on upload retry");
    audio.close();
  }

  private static void testUnidentifiedRobotIsNotDeployedUnderGuessedName() throws Exception {
    Path temp = createTempDir("fluxtray-tray-f4-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioA = new MockRobotServer(temp.resolve("rio-a"), "roborio-2026");
    rioA.setSimulateRebootOnRestart(true);
    rioA.setRobotStateFile(false, false, "UNKNOWN");
    MockRobotServer rioB = new MockRobotServer(temp.resolve("rio-b"), "roborio-2026");
    rioB.setSimulateRebootOnRestart(true);
    rioB.setRobotStateFile(false, false, "UNKNOWN");

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rioAOps = rioA.fileOps(lockout, CLOCK);
    RobotFileOps rioBOps = rioB.fileOps(lockout, CLOCK);

    assertEquals(
        RobotFileOps.UNKNOWN_ROBOT_IDENTITY,
        rioAOps.detectRobotIdentity(),
        "Unidentified roboRIO must report 'unknown' instead of guessing FUEL");
    assertEquals(
        RobotFileOps.UNKNOWN_ROBOT_IDENTITY,
        rioBOps.detectRobotIdentity(),
        "Second unidentified roboRIO must also report 'unknown'");

    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("robot.jar"), "UNIDENTIFIED_GUARD_JAR");
    PackageDeployer.createFluxPkgZip(
        codeDir.resolve("STABLE_guard_roborio-2026_fluxpkg.zip"),
        new PackageManifest(
            "STABLE_guard",
            "roborio-2026",
            "STABLE",
            "abc1234",
            false,
            configShaOf(cfgDir),
            "boris"),
        jar,
        cfgDir);
    createSampleFluxFigConfigs(codeDir.resolve("configs"), "Drivetrain", 55.0);

    AtomicReference<MockRobotServer> current = new AtomicReference<>(rioA);
    RobotTransport switchableTransport = new DelegatingRobotTransport(current::get);
    RobotFileOps switchable = new RobotFileOps(switchableTransport, lockout, CLOCK, false);

    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<String> errorToasts = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            switchable,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {
              if ("ERROR".equalsIgnoreCase(lvl)) {
                errorToasts.add(title + ":" + msg);
              }
            },
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_763_710_000_000L;
    for (int i = 0; i < 4; i++) {
      assertEquals(
          ActionType.NONE,
          watcher.pollOnce(t + i * 1_000L).action(),
          "Unidentified rioA must not deploy");
    }
    current.set(rioB);
    for (int i = 4; i < 8; i++) {
      assertEquals(
          ActionType.NONE,
          watcher.pollOnce(t + i * 1_000L).action(),
          "Unidentified rioB must not deploy");
    }
    assertEquals(0, rioA.restartCount(), "Unidentified rioA must have 0 restarts");
    assertEquals(0, rioB.restartCount(), "Unidentified rioB must have 0 restarts");
    assertEquals(1, errorToasts.size(), "Unidentified robot must emit strictly 1 ERROR toast");
    assertTrue(
        errorToasts.get(0).contains("robot-identity.txt"),
        "ERROR toast must instruct writing robot-identity.txt: " + errorToasts.get(0));
    assertTrue(
        !Files.exists(watcher.stateFile()),
        "State file must not be persisted for unidentified robots");

    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    assertThrowsIllegalState(
        () -> switcher.pushFluxFigConfigs(cfgDir, null, FluxFig.Mode.PRODUCTION, rioAOps),
        "pushFluxFigConfigs without explicit profile must fail closed on unidentified robot");
    assertThrowsIllegalState(
        () -> switcher.switchToLiveTuning(rioAOps),
        "switchToLiveTuning must fail closed on unidentified robot");

    // Explicit bootstrap opt-in permits deploying to an unidentified robot without recording FUEL.
    current.set(rioA);
    RobotFileOps bootstrapOps = new RobotFileOps(switchableTransport, lockout, CLOCK, true);
    DriveWatcher bootstrapWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            bootstrapOps,
            deployer,
            runMgr,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    bootstrapWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    assertEquals(
        ActionType.NONE, bootstrapWatcher.pollOnce(t + 9_000L).action(), "Bootstrap stabilizes");
    PollOutcome bootstrapped = bootstrapWatcher.pollOnce(t + 10_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        bootstrapped.action(),
        "Explicit bootstrap flag allows package deploy on unidentified robot");
    assertEquals(1, rioA.restartCount(), "Bootstrapped rioA restarted once");
    assertTrue(
        !Files.exists(watcher.stateFile())
            || !Files.readString(watcher.stateFile(), StandardCharsets.UTF_8).contains("FUEL"),
        "State file must never record guessed FUEL key");

    // Writing robot-identity.txt on rioB unlocks normal keyed deploy under CHASSIS_3.
    rioB.setRobotIdentityFile("CHASSIS_3");
    rioB.setRobotStateFile(false, false, "CHASSIS_3");
    current.set(rioB);
    watcher.onRobotConnected();
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        watcher.pollOnce(t + 15_000L).action(),
        "CHASSIS_3 deploys once identified");
    String persisted = Files.readString(watcher.stateFile(), StandardCharsets.UTF_8);
    assertTrue(
        persisted.contains("\"robotPkg.CHASSIS_3\""),
        "State must key under CHASSIS_3: " + persisted);
    assertTrue(
        !persisted.contains("\"robotPkg.FUEL\""),
        "State must never contain guessed FUEL: " + persisted);
    audio.close();
  }

  private static void testM130SwitchConfigPresetsLiveTuningTunedSnapshotPosixPathAndRestoreStable()
      throws Exception {
    Path temp = createTempDir("fluxtray-m130-");
    Path codeDir = temp.resolve("drive/code");
    Path presetsDir = codeDir.resolve("configs/presets");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(presetsDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer chassis3 = new MockRobotServer(temp.resolve("rio-chassis3"), "roborio-2026");
    chassis3.setSimulateRebootOnRestart(true);
    chassis3.setRobotIdentityFile("CHASSIS_3");
    chassis3.setRobotStateFile(false, false, "CHASSIS_3");

    Path baseCfg = temp.resolve("base-configs");
    Files.createDirectories(baseCfg);
    Files.writeString(
        baseCfg.resolve("parameters.csv"),
        "key,DEFAULT,FUEL,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20,20\n"
            + "swerveCanBus,Drivetrain,Drivetrain,rio\n"
            + "mechCanBus,Mech,Mech,rio\n"
            + "auxCanBus,rio,rio,rio\n"
            + "maxLinearSpeedMps,4.5,,\n"
            + "maxAngularSpeedRadPerSec,4.71,,\n"
            + "driveStatorLimitAmps,60.0,,\n"
            + "driveSupplyLimitAmps,40.0,,\n"
            + "driveSlipCurrentAmps,60.0,,\n"
            + "joystickSensitivity,0.80,,\n"
            + "rotationSensitivity,1.00,,\n"
            + "pigeonId,20,20,24\n"
            + "trackWidthMeters,0.56515,0.56515,0.5969\n"
            + "wheelBaseMeters,0.56515,0.56515,0.5969\n"
            + "wheelRadiusMeters,0.0508,0.0508,0.0508\n"
            + "driveGearRatio,6.394736842105262,6.394736842105262,6.394736842105262\n"
            + "turnGearRatio,12.1,12.1,12.1\n",
        StandardCharsets.UTF_8);
    String swerveModulesBaseline =
        "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
            + "CHASSIS_3,FL,7,8,23,0.121337890625,false,false\n"
            + "CHASSIS_3,FR,1,2,20,-0.294921875,true,false\n"
            + "CHASSIS_3,BL,5,6,22,0.0234375,false,false\n"
            + "CHASSIS_3,BR,3,4,21,0.4716796875,true,false\n";
    Files.writeString(
        baseCfg.resolve("swerve_modules.csv"), swerveModulesBaseline, StandardCharsets.UTF_8);
    Files.writeString(
        baseCfg.resolve("mechanisms.csv"),
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + "CHASSIS_3,SwerveDriveFL,1,rio,60.0,40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,6.3947\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        baseCfg.resolve("cameras.csv"),
        "robot,cameraName,portIndex,xMeters,yMeters,zMeters,rollDeg,pitchDeg,yawDeg,stdDevScalar\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        baseCfg.resolve("range_table.csv"),
        "distanceMeters,shooterRps,hoodRotations,timeOfFlightSec\n2.0,35.0,0.15,0.32\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        baseCfg.resolve("batteries.csv"),
        "batteryName,qrCode,purchaseYear,nominalRintMilliOhms,maxAllowedRintMilliOhms\n"
            + "2026-B01,FLUX-BAT-2026-B01,2026,15.2,22.0\n",
        StandardCharsets.UTF_8);

    Path fakeJar = writeMinimalJar(temp.resolve("Flux-RoboRIO-2027.jar"), "STABLE_CHASSIS3_JAR");
    Path stablePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_m130_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_m130",
                "roborio-2026",
                "STABLE",
                "abc9999",
                false,
                configShaOf(baseCfg),
                "boris"),
            fakeJar,
            baseCfg);

    List<String> remoteReadCmds = new CopyOnWriteArrayList<>();
    RobotTransport spyTransport =
        new DelegatingRobotTransport(chassis3) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null
                && remoteCommand.startsWith("if [ -f ")
                && remoteCommand.contains("; then cat ")) {
              remoteReadCmds.add(remoteCommand);
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps spyRobot = new RobotFileOps(spyTransport, lockout, CLOCK, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    deployer.deployPackage(stablePkg, spyRobot, true);
    String prevStableParamsBaseline =
        Files.readString(
            chassis3.rootDir().resolve("jars/prev_stable_deploy/configs/parameters.csv"),
            StandardCharsets.UTF_8);

    Path crawlPreset = presetsDir.resolve("01_crawl_1p5mps.csv");
    Files.writeString(
        crawlPreset,
        "key,DEFAULT\n"
            + "maxLinearSpeedMps,1.5\n"
            + "maxAngularSpeedRadPerSec,2.5\n"
            + "joystickSensitivity,0.65\n",
        StandardCharsets.UTF_8);
    Path normalPreset = presetsDir.resolve("02_normal_3p5mps.csv");
    Files.writeString(
        normalPreset,
        "key,DEFAULT\n"
            + "maxLinearSpeedMps,3.5\n"
            + "maxAngularSpeedRadPerSec,4.0\n"
            + "joystickSensitivity,0.80\n",
        StandardCharsets.UTF_8);
    Path illegalBusPreset = temp.resolve("bad_bus.csv");
    Files.writeString(
        illegalBusPreset, "key,DEFAULT\nswerveCanBus,Drivetrain\n", StandardCharsets.UTF_8);

    List<ConfigSwitcher.ConfigPresetInfo> discovered =
        ConfigSwitcher.discoverBehavioralPresets(codeDir);
    assertEquals(2, discovered.size(), "Two presets discovered under code/configs/presets/");
    assertEquals("01_crawl_1p5mps", discovered.get(0).name(), "First preset sorted by name");
    assertEquals("02_normal_3p5mps", discovered.get(1).name(), "Second preset sorted by name");

    boolean rejectedIllegalPreset = false;
    try {
      switcher.switchToBehavioralPreset(illegalBusPreset, FluxFig.Mode.PRODUCTION, spyRobot);
    } catch (IllegalArgumentException expected) {
      rejectedIllegalPreset =
          expected.getMessage().contains("structural/hardware")
              && expected.getMessage().contains("swerveCanBus");
    }
    assertTrue(rejectedIllegalPreset, "Preset modifying swerveCanBus must be rejected");

    chassis3.seedSimulatedMatchLogs("2026-11-21_14-00-00", "CHASSIS_3", "base1111");
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    List<String> toasts = new CopyOnWriteArrayList<>();
    try (TrayController coord =
        new TrayController(
            spyRobot,
            deployer,
            runMgr,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            CLOCK,
            (lvl, title, msg) -> toasts.add(lvl + ":" + title + ":" + msg),
            (status, host) -> {})) {
      coord.submitSwitchToPreset(crawlPreset, FluxFig.Mode.PRODUCTION).get(5, TimeUnit.SECONDS);

      assertTrue(
          Files.list(logsDir).anyMatch(p -> p.toString().endsWith(".zip")),
          "Switching config must pull pending logs first");
      FluxFig liveCfg = new FluxFig(chassis3.rootDir().resolve("deploy/configs"));
      liveCfg.setActiveProfile("CHASSIS_3");
      assertEquals(1.5, liveCfg.getDouble("maxLinearSpeedMps"), "Crawl preset speed applied");
      assertEquals(
          2.5, liveCfg.getDouble("maxAngularSpeedRadPerSec"), "Crawl preset angular speed");
      assertEquals(0.65, liveCfg.getDouble("joystickSensitivity"), "Crawl preset stick scale");
      assertEquals("rio", liveCfg.getString("swerveCanBus"), "CHASSIS_3 swerveCanBus preserved");
      assertEquals(24, liveCfg.getInt("pigeonId"), "CHASSIS_3 pigeonId preserved");
      assertEquals(
          swerveModulesBaseline,
          Files.readString(
              chassis3.rootDir().resolve("deploy/configs/swerve_modules.csv"),
              StandardCharsets.UTF_8),
          "swerve_modules.csv offsets must remain untouched by behavioral preset");
      assertEquals(
          prevStableParamsBaseline,
          Files.readString(
              chassis3.rootDir().resolve("jars/prev_stable_deploy/configs/parameters.csv"),
              StandardCharsets.UTF_8),
          "jars/prev_stable_deploy/ must remain untouched by EXPERIMENTAL preset");
      FluxFig.ActiveProfileDirective presetDir =
          FluxFig.parseActiveProfileDirective(
              Files.readString(
                  chassis3.rootDir().resolve("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE),
                  StandardCharsets.UTF_8));
      assertEquals("EXPERIMENTAL", presetDir.channel(), "Preset sets channel=EXPERIMENTAL");
      assertEquals(
          "01_crawl_1p5mps", presetDir.preset(), "Preset name stamped into active-profile.txt");

      // PT-19: Enabling Live Tuning after selecting a behavioral preset preserves the preset name.
      coord.submitSwitchToLiveTuning().get(5, TimeUnit.SECONDS);
      FluxFig.ActiveProfileDirective tuneDir =
          FluxFig.parseActiveProfileDirective(
              Files.readString(
                  chassis3.rootDir().resolve("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE),
                  StandardCharsets.UTF_8));
      assertEquals(FluxFig.Mode.TUNING, tuneDir.mode(), "Live Tuning sets mode=TUNING");
      assertEquals("EXPERIMENTAL", tuneDir.channel(), "Live Tuning sets channel=EXPERIMENTAL");
      assertEquals(
          "01_crawl_1p5mps",
          tuneDir.preset(),
          "PT-19: Live Tuning preserves active behavioral preset name");

      String fakeTunedSnapshot =
          "# FluxFig Effective Snapshot\n# Mode: TUNING\n# ActiveProfile: CHASSIS_3\n"
              + "# RuntimeOverrides:\n#   CHASSIS_3.maxLinearSpeedMps: 1.5 -> 2.1\n";
      spyRobot.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, fakeTunedSnapshot);
      chassis3.seedSimulatedMatchLogs(
          "2026-11-21_14-05-00", "CHASSIS_3", liveCfg.getConfigSha256());

      remoteReadCmds.clear();
      CompletedRunBundle pulled =
          runMgr.pullRun(
              new PullOptions(
                  "tuning_run_1",
                  null,
                  "",
                  "",
                  dsDir,
                  logsDir,
                  null,
                  null,
                  Instant.parse("2026-11-21T14:06:00Z").toEpochMilli(),
                  false,
                  true,
                  false),
              spyRobot);
      assertTrue(pulled != null && pulled.zipArchive() != null, "Live tuning run ZIP pulled");
      assertTrue(
          remoteReadCmds.stream()
              .anyMatch(c -> c.contains("'" + FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH + "'")),
          "TRAY-D01: must request exact POSIX /tmp/fluxfig-tuned-snapshot.txt");
      assertTrue(
          remoteReadCmds.stream().noneMatch(c -> c.contains("\\")),
          "Remote paths must never contain Windows backslashes");
      String bundledSnapshot =
          readZipEntryText(pulled.zipArchive(), "tuning_run_1/tuned-snapshot.txt");
      assertTrue(
          bundledSnapshot.contains("CHASSIS_3.maxLinearSpeedMps: 1.5 -> 2.1"),
          "Pulled ZIP must include unmerged tuned-snapshot.txt");
      String bundledMeta =
          readZipEntryText(
              pulled.zipArchive(), "tuning_run_1/" + FluxContracts.TRAY_RUN_META_FILENAME);
      assertTrue(
          bundledMeta.contains("\"configChannel\": \"EXPERIMENTAL\""),
          "tray-run-meta.json must record configChannel=EXPERIMENTAL: " + bundledMeta);
      assertTrue(
          bundledMeta.contains("\"configPreset\": \"01_crawl_1p5mps\""),
          "tray-run-meta.json must preserve active preset name: " + bundledMeta);

      deployer.restoreStable(spyRobot);
      assertTrue(
          !spyRobot.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
          "Restore STABLE must wipe /tmp/fluxfig-tuned-snapshot.txt");
      FluxFig restoredCfg = FluxFig.load(chassis3.rootDir().resolve("deploy/configs"), "CHASSIS_3");
      assertEquals(
          FluxFig.Mode.PRODUCTION, restoredCfg.getMode(), "Restore STABLE returns to PRODUCTION");
      assertEquals(
          4.5, restoredCfg.getDouble("maxLinearSpeedMps"), "Restore STABLE returns 4.5 m/s base");
    }
    audio.close();
  }

  private static void testR1LockoutConcurrencyNt4DisconnectAndSnapshotLockoutRethrow()
      throws Exception {
    // Throwing abort listener must never skip downstream listeners or hold the lockout monitor.
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    AtomicBoolean secondListenerRan = new AtomicBoolean(false);
    AtomicBoolean listenerHeldLockoutMonitor = new AtomicBoolean(false);
    lockout.addAbortListener(() -> {
      listenerHeldLockoutMonitor.set(Thread.holdsLock(lockout));
      throw new RuntimeException("Simulated failing abort listener");
    });
    lockout.addAbortListener(() -> secondListenerRan.set(true));
    lockout.updateState(true, false, 1_000L);
    assertTrue(
        secondListenerRan.get(), "Downstream abort listener must still run if earlier throws");
    assertTrue(
        !listenerHeldLockoutMonitor.get(),
        "Abort listeners must run outside the RobotSafetyLockout monitor");

    // Aborted transfer's stale lease close must never decrement a subsequent transfer's count.
    lockout.updateState(false, false, 2_000L);
    RobotSafetyLockout.TransferLease leaseA = lockout.beginTransferLeaseOrThrow("transferA");
    assertEquals(1, lockout.activeTransferCount(), "Transfer A active");
    lockout.updateState(true, false, 3_000L);
    assertEquals(0, lockout.activeTransferCount(), "Enable aborts active Transfer A");
    assertEquals(1, lockout.abortedTransferCount(), "Aborted count incremented once");
    lockout.updateState(false, false, 4_000L);
    RobotSafetyLockout.TransferLease leaseB = lockout.beginTransferLeaseOrThrow("transferB");
    assertEquals(1, lockout.activeTransferCount(), "Transfer B active");
    leaseA.close();
    assertEquals(
        1,
        lockout.activeTransferCount(),
        "Stale Transfer A lease close must not decrement Transfer B active count");
    leaseB.close();
    assertEquals(0, lockout.activeTransferCount(), "Transfer B lease close clears active count");

    // NT4 disconnect while Enabled must clear stale lockout and prevent bogus cold-boot auto-pull.
    RobotSafetyLockout ntLockout = new RobotSafetyLockout();
    AtomicInteger connCount = new AtomicInteger(0);
    CountDownLatch sawEnabled = new CountDownLatch(1);
    CountDownLatch sawDisconnect = new CountDownLatch(1);
    CountDownLatch sawColdBootDisabled = new CountDownLatch(1);
    AtomicBoolean lockoutEnabledOnDisconnect = new AtomicBoolean(true);
    try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      int port = server.getLocalPort();
      AtomicBoolean stop = new AtomicBoolean(false);
      Thread serverThread =
          new Thread(
              () -> {
                while (!stop.get()) {
                  try {
                    Socket client = server.accept();
                    int idx = connCount.incrementAndGet();
                    Thread h =
                        new Thread(
                            () -> {
                              try (Socket s = client) {
                                performWsServerHandshake(s);
                                OutputStream out = s.getOutputStream();
                                String announce =
                                    "[{\"method\":\"announce\",\"params\":{\"name\":\"/FMSInfo/FMSControlData\",\"id\":7,\"type\":\"int\",\"properties\":{}}}]";
                                sendWsFrame(out, 0x01, announce.getBytes(StandardCharsets.UTF_8));
                                if (idx == 1) {
                                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 1_000_000L, 0x21));
                                  sawEnabled.await(3, TimeUnit.SECONDS);
                                  // Drop socket immediately while Enabled (simulating breaker cut).
                                } else {
                                  sendWsFrame(out, 0x02, encodeNt4IntFrame(7, 2_000_000L, 0x20));
                                  sawColdBootDisabled.await(3, TimeUnit.SECONDS);
                                }
                              } catch (Exception ignored) {
                              }
                            },
                            "r1-nt4-conn-" + idx);
                    h.setDaemon(true);
                    h.start();
                  } catch (IOException ignored) {
                    break;
                  }
                }
              },
              "r1-nt4-server");
      serverThread.setDaemon(true);
      serverThread.start();

      try (Nt4RobotStateClient ntClient =
          new Nt4RobotStateClient(
              List.of("127.0.0.1"),
              port,
              ntLockout,
              (enabled, fms, word, host, ts) -> {
                if (enabled && word == 0x21) {
                  sawEnabled.countDown();
                } else if (!enabled && word == 0x20 && connCount.get() >= 2) {
                  sawColdBootDisabled.countDown();
                }
              },
              () -> 100_000L,
              100L,
              300L,
              50L,
              true)) {
        AtomicBoolean hadConn = new AtomicBoolean(false);
        ntClient.setConnectionChangeListener(() -> {
          if (ntClient.isConnected()) {
            hadConn.set(true);
          } else if (hadConn.get()) {
            lockoutEnabledOnDisconnect.set(ntLockout.isEnabled());
            sawDisconnect.countDown();
          }
        });
        ntClient.start();
        assertTrue(sawEnabled.await(4, TimeUnit.SECONDS), "Initial Enabled frame observed");
        assertTrue(
            sawDisconnect.await(4, TimeUnit.SECONDS), "Disconnect observed after breaker drop");
        assertTrue(
            !lockoutEnabledOnDisconnect.get(),
            "NT4 disconnect while Enabled must clear stuck-Enabled in-memory lockout");
        assertTrue(
            sawColdBootDisabled.await(4, TimeUnit.SECONDS),
            "Reconnected cold-boot Disabled frame observed");
        assertTrue(
            !ntLockout.isReadyForAutoLogPull(120_000L),
            "Cold-boot Disabled after disconnect-while-Enabled must NOT arm bogus auto-pull");
      } finally {
        stop.set(true);
      }
    }

    // captureSystemSnapshotNonFatal must rethrow LOCKOUT without writing ZIP or updating ledger.
    Path temp = createTempDir("fluxtray-r1-snap-lockout-");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("CHASSIS_3");
    rioServer.seedSimulatedMatchLogs("2026-11-22_03-00-00", "CHASSIS_3", "a1b2c3d4");
    RobotTransport lockoutOnSnapshotTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND.equals(remoteCommand)) {
              throw new IllegalStateException("LOCKOUT [/tmp/flux-robot-state]: Robot is ENABLED");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotSafetyLockout pullLockout = new RobotSafetyLockout();
    RobotFileOps lockoutOnSnapshotRobot =
        new RobotFileOps(lockoutOnSnapshotTransport, pullLockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    Path ledgerFile = stateDir.resolve(SyncedLedger.LEDGER_FILE_NAME);
    RunPullPipeline runMgr =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, pullLockout, audio, CLOCK, ZoneId.systemDefault(), null);
    boolean threwLockout = false;
    try {
      runMgr.pullRun(
          new PullOptions(
              "r1_lockout_snap",
              null,
              "",
              "",
              dsDir,
              logsDir,
              null,
              null,
              Instant.parse("2026-11-22T03:01:00Z").toEpochMilli(),
              false,
              true,
              false),
          lockoutOnSnapshotRobot);
    } catch (IllegalStateException expected) {
      threwLockout = expected.getMessage().contains("LOCKOUT");
    }
    assertTrue(threwLockout, "captureSystemSnapshotNonFatal must rethrow LOCKOUT safety errors");
    assertTrue(
        !Files.exists(ledgerFile),
        "Synced ledger must NOT advance when snapshot capture hits safety LOCKOUT");
    try (Stream<Path> s = Files.list(logsDir)) {
      assertEquals(0L, s.count(), "No ZIP may be published when snapshot capture hits LOCKOUT");
    }
    audio.close();
  }

  private static void testR2ConfigSwitcherNoPrevStablePresetToPresetHashParityAndJarShaIntegrity()
      throws Exception {
    Path temp = createTempDir("fluxtray-r2-");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);

    MockRobotServer gradleRioServer =
        new MockRobotServer(temp.resolve("gradle-rio"), "roborio-2026");
    gradleRioServer.setRobotIdentityFile("CHASSIS_3");
    gradleRioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotFileOps gradleRio = gradleRioServer.fileOps(lockout, CLOCK);
    String baseParams =
        "key,DEFAULT,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20\n"
            + "swerveCanBus,rio,rio\n"
            + "mechCanBus,rio,rio\n"
            + "auxCanBus,rio,rio\n"
            + "maxLinearSpeedMps,4.5,\n"
            + "maxAngularSpeedRadPerSec,4.71,\n"
            + "driveStatorLimitAmps,60.0,\n"
            + "driveSupplyLimitAmps,40.0,\n"
            + "driveSlipCurrentAmps,60.0,\n"
            + "joystickSensitivity,0.80,\n";
    String baseMechs =
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + "CHASSIS_3,SwerveDriveFL,1,rio,60.0,40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,6.3947\n";
    gradleRio.writeRemoteText("deploy/configs/parameters.csv", baseParams);
    gradleRio.writeRemoteText("deploy/configs/mechanisms.csv", baseMechs);

    boolean failedWithoutBase = false;
    try {
      switcher.switchToStableConfig(gradleRio);
    } catch (IOException expected) {
      failedWithoutBase = expected.getMessage().contains("Cannot restore STABLE config");
    }
    assertTrue(
        failedWithoutBase,
        "switchToStableConfig must fail closed when neither prev_stable_deploy nor pre-preset"
            + " backup exists");

    Path presetA = temp.resolve("01_crawl_1p5mps.csv");
    Files.writeString(
        presetA,
        "key,DEFAULT\nmaxLinearSpeedMps,1.5\njoystickSensitivity,0.65\n",
        StandardCharsets.UTF_8);
    Path presetB = temp.resolve("02_normal_3p5mps.csv");
    Files.writeString(presetB, "key,DEFAULT\nmaxLinearSpeedMps,3.5\n", StandardCharsets.UTF_8);

    switcher.switchToBehavioralPreset(presetA, FluxFig.Mode.PRODUCTION, gradleRio);
    assertTrue(
        gradleRio.remoteFileExists(ConfigSwitcher.PRE_PRESET_BASE_DIR + "/parameters.csv"),
        "First preset switch without prev_stable_deploy must snapshot pre-preset base");
    FluxFig afterA = FluxFig.load(gradleRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(1.5, afterA.getDouble("maxLinearSpeedMps"), "Preset A linear speed applied");
    assertEquals(
        0.65, afterA.getDouble("joystickSensitivity"), "Preset A joystickSensitivity applied");

    switcher.switchToBehavioralPreset(presetB, FluxFig.Mode.PRODUCTION, gradleRio);
    FluxFig afterB = FluxFig.load(gradleRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(3.5, afterB.getDouble("maxLinearSpeedMps"), "Preset B linear speed applied");
    assertEquals(
        0.80,
        afterB.getDouble("joystickSensitivity"),
        "Preset B must revert joystickSensitivity to locked base 0.80 instead of leaking Preset A");

    int restartsBeforeMode = gradleRioServer.restartCount();
    FluxFig.ActiveProfileDirective modeDir =
        switcher.switchActiveMode(null, FluxFig.Mode.PRODUCTION, null, gradleRio);
    assertEquals(
        "EXPERIMENTAL", modeDir.channel(), "switchActiveMode keeps EXPERIMENTAL on preset");
    assertEquals("02_normal_3p5mps", modeDir.preset(), "switchActiveMode preserves active preset");
    assertEquals(
        restartsBeforeMode + 1,
        gradleRioServer.restartCount(),
        "switchActiveMode must restart robot code so boot-time FluxFig mode reloads");

    ConfigSwitcher.ConfigSwitchResult restoredNoStable = switcher.switchToStableConfig(gradleRio);
    assertEquals("STABLE", restoredNoStable.channel(), "Restored channel is STABLE");
    assertEquals("STABLE", restoredNoStable.preset(), "Restored preset is STABLE");
    FluxFig restoredGradleCfg =
        FluxFig.load(gradleRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(
        4.5,
        restoredGradleCfg.getDouble("maxLinearSpeedMps"),
        "switchToStableConfig without prev_stable_deploy must restore 4.5 m/s base");

    MockRobotServer stableRioServer =
        new MockRobotServer(temp.resolve("stable-rio"), "roborio-2026");
    stableRioServer.setSimulateRebootOnRestart(true);
    stableRioServer.setRobotIdentityFile("CHASSIS_3");
    stableRioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotFileOps stableRio = stableRioServer.fileOps(lockout, CLOCK);
    Path baseCfgDir = temp.resolve("base-cfg");
    Files.createDirectories(baseCfgDir);
    Files.writeString(baseCfgDir.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(baseCfgDir.resolve("mechanisms.csv"), baseMechs, StandardCharsets.UTF_8);
    Path validJar = writeMinimalJar(temp.resolve("stable.jar"), "STABLE_R2_JAR");
    Path stablePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_r2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_r2",
                "roborio-2026",
                "STABLE",
                "abc1234",
                false,
                configShaOf(baseCfgDir),
                "boris"),
            validJar,
            baseCfgDir);
    deployer.deployPackage(stablePkg, stableRio, true);

    List<String> stableOps = stableRioServer.operationLog();
    assertTrue(
        stableOps.stream().noneMatch(op -> op.equals("uploadAtomic:jars/prev_stable.jar")),
        "Clean STABLE deploy must remote-copy prev_stable.jar instead of re-uploading JAR: "
            + stableOps);
    assertTrue(
        stableOps.stream().anyMatch(op -> op.endsWith("->jars/prev_stable.jar")),
        "Clean STABLE deploy must snapshot prev_stable.jar via remote copy: " + stableOps);

    stableRio.writeRemoteText(
        "deploy/configs/mechanisms.csv", baseMechs.replace(",60.0,40.0,", ",50.0,40.0,"));
    ConfigSwitcher.ConfigSwitchResult presetRes =
        switcher.switchToBehavioralPreset(presetA, FluxFig.Mode.PRODUCTION, stableRio);
    FluxFig liveAfterPreset =
        FluxFig.load(stableRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(
        presetRes.configSha256(),
        liveAfterPreset.getConfigSha256(),
        "Preset active-profile.txt SHA must exactly match live deploy/configs SHA");
    assertEquals(
        1.5, liveAfterPreset.getDouble("maxLinearSpeedMps"), "Preset A active on stableRio");
    String liveMechsAfterPreset =
        Files.readString(
            stableRioServer.rootDir().resolve("deploy/configs/mechanisms.csv"),
            StandardCharsets.UTF_8);
    assertTrue(
        liveMechsAfterPreset.contains(",60.0,40.0,")
            && !liveMechsAfterPreset.contains(",50.0,40.0,"),
        "Preset switch must merge onto locked prev_stable_deploy/configs (60A)");
    assertTrue(
        !stableRio.remoteFileExists(ConfigSwitcher.PRE_PRESET_BASE_DIR + "/parameters.csv"),
        "Preset switch with prev_stable_deploy present must not snapshot drifted deploy/configs");

    switcher.switchToBehavioralPreset(presetB, FluxFig.Mode.PRODUCTION, stableRio);
    FluxFig liveAfterPresetB =
        FluxFig.load(stableRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(
        0.80,
        liveAfterPresetB.getDouble("joystickSensitivity"),
        "Preset B on stableRio must merge from prev_stable_deploy (0.80)");

    ConfigSwitcher.ConfigSwitchResult backToStable = switcher.switchToStableConfig(stableRio);
    assertEquals("STABLE", backToStable.channel(), "switchToStableConfig restores STABLE channel");
    FluxFig liveAfterStable =
        FluxFig.load(stableRioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(
        4.5,
        liveAfterStable.getDouble("maxLinearSpeedMps"),
        "switchToStableConfig must restore 4.5 m/s from jars/prev_stable_deploy/configs");
    assertEquals(
        backToStable.configSha256(),
        liveAfterStable.getConfigSha256(),
        "Restored STABLE SHA matches live deploy/configs");

    Path corruptJar = temp.resolve("corrupt.jar");
    Files.writeString(corruptJar, "NOT_A_ZIP_ARCHIVE", StandardCharsets.UTF_8);
    Path corruptJarPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("corrupt_jar_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_corrupt",
                "roborio-2026",
                "STABLE",
                "bad0001",
                false,
                configShaOf(baseCfgDir),
                "boris"),
            corruptJar,
            baseCfgDir);
    boolean corruptJarRejected = false;
    try {
      PackageDeployer.validatePackageArchiveLocally(corruptJarPkg, "roborio-2026");
    } catch (PackageDeployer.PackageValidationException | IOException expected) {
      corruptJarRejected = expected.getMessage().contains("Corrupt or non-ZIP");
    }
    assertTrue(corruptJarRejected, "Corrupt non-ZIP frcUserProgram.jar must fail validation");

    Path badShaPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("bad_sha_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_badsha", "roborio-2026", "STABLE", "bad0002", false, "deadbeef", "boris"),
            validJar,
            baseCfgDir);
    boolean badShaRejected = false;
    try {
      PackageDeployer.validatePackageArchiveLocally(badShaPkg, "roborio-2026");
    } catch (IllegalStateException expected) {
      badShaRejected = expected.getMessage().contains("Config SHA-256 mismatch");
    }
    assertTrue(badShaRejected, "Mismatched manifest.configSha must fail validation");

    // PT-16: 00000000 fallback is allowed only for EXPERIMENTAL packages, refused for STABLE.
    Path expFallbackShaPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("exp_fallback_sha_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_fallback",
                "roborio-2026",
                "EXPERIMENTAL",
                "ok00003",
                true,
                "00000000",
                "boris"),
            validJar,
            baseCfgDir);
    PackageDeployer.validatePackageArchiveLocally(expFallbackShaPkg, "roborio-2026");

    Path validJarV2 = writeMinimalJar(temp.resolve("stable-v2.jar"), "STABLE_R2_JAR_V2");
    Path stablePkgV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_r2_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_r2_v2",
                "roborio-2026",
                "STABLE",
                "abc9999",
                false,
                configShaOf(baseCfgDir),
                "boris"),
            validJarV2,
            baseCfgDir);
    RobotTransport failPrevStableDeployCopyTransport =
        new DelegatingRobotTransport(stableRioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (remoteCommand != null
                && remoteCommand.contains("cp -r ")
                && remoteCommand.contains("jars/prev_stable_deploy")) {
              return new ExecResult(0, "", "");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps failPrevStableDeployCopy =
        new RobotFileOps(failPrevStableDeployCopyTransport, lockout, CLOCK, false);
    boolean snapshotFailed = false;
    try {
      deployer.deployPackage(stablePkgV2, failPrevStableDeployCopy, true);
    } catch (IOException expected) {
      snapshotFailed = expected.getMessage().contains("prev_stable_deploy");
    }
    assertTrue(snapshotFailed, "Failed prev_stable_deploy snapshot must abort deploy");
    assertEquals(
        "STABLE_R2_JAR",
        readJarMarker(stableRioServer.rootDir().resolve("jars/prev_stable.jar")),
        "prev_stable.jar must stay on V1 when prev_stable_deploy snapshot fails");
  }

  private static void testR3SshLockoutMutantsCreatedDirsPoisoningOfflineStallAndSystemCoreRestart()
      throws Exception {
    Path temp = createTempDir("fluxtray-r3-");
    long remoteNowSec = 1_763_750_000L;
    AtomicReference<String> hbResponse = new AtomicReference<>("");
    AtomicInteger mkdirCalls = new AtomicInteger(0);
    AtomicBoolean failFirstMkdir = new AtomicBoolean(true);
    List<String> capturedCmds = new ArrayList<>();
    SshRobotTransport.ProcessRunner stubRunner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          capturedCmds.add(cmd);
          if (cmd.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(0, hbResponse.get(), "");
          }
          if (cmd.startsWith("mkdir -p ")) {
            mkdirCalls.incrementAndGet();
            if (failFirstMkdir.getAndSet(false)) {
              return new SshRobotTransport.ProcessResult(255, "", "Simulated SSH drop on mkdir");
            }
          }
          return new SshRobotTransport.ProcessResult(0, "OK\n", "");
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport sshTransport =
        new SshRobotTransport(List.of("10.104.13.2"), false, stubRunner);
    RobotFileOps ssh =
        new RobotFileOps(
            sshTransport, lockout, CLOCK, false, FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH);

    hbResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=ENABLED\n"
            + "ENABLED=true\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    assertThrowsIllegalState(
        () -> ssh.assertRobotDisabledForTransfer("staleEnabledLiveJvm"),
        "Stale ENABLED heartbeat with ROBOT_JVM_RUNNING=1 must fail closed");
    lockout.updateState(false, false, System.currentTimeMillis());

    hbResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=FMS\n"
            + "ENABLED=false\n"
            + "FMS=true\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    assertThrowsIllegalState(
        () -> ssh.assertRobotDisabledForTransfer("fmsAttachedLiveJvm"),
        "Fresh FMS heartbeat must fail closed");
    lockout.updateState(false, false, System.currentTimeMillis());

    Path hbFile = temp.resolve("flux-robot-state");
    SshRobotTransport realShellTransport =
        new SshRobotTransport(List.of("127.0.0.1"), false, stubRunner);
    RobotFileOps realShellSsh =
        new RobotFileOps(realShellTransport, lockout, CLOCK, false, hbFile.toString());
    String guard = realShellSsh.buildInlineHeartbeatGuard();

    Files.writeString(
        hbFile,
        "STATE=FMS\nENABLED=false\nFMS=true\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult fmsStateRes =
        realShellTransport.runLocalProcess(
            List.of("/bin/sh", "-c", guard), null, Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        fmsStateRes.exitCode(),
        "Inline guard must exit 42 on STATE=FMS");

    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=true\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult fmsFlagOnlyRes =
        realShellTransport.runLocalProcess(
            List.of("/bin/sh", "-c", guard), null, Duration.ofSeconds(5));
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        fmsFlagOnlyRes.exitCode(),
        "Inline guard must exit 42 on FMS=true even when STATE=DISABLED");

    hbResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\n"
            + "ROBOT_JVM_RUNNING=1\n"
            + "HEARTBEAT_PRESENT=1\n"
            + "STATE=DISABLED\n"
            + "ENABLED=false\n"
            + "FMS=false\n"
            + "EPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=FUEL\nPID=4321\n");
    Path sampleFile = temp.resolve("sample.txt");
    Files.writeString(sampleFile, "payload", StandardCharsets.UTF_8);
    boolean firstUploadFailed = false;
    try {
      ssh.uploadFileAtomic(sampleFile, "jars/sub/file.txt");
    } catch (IOException expected) {
      firstUploadFailed = true;
    }
    assertTrue(firstUploadFailed, "First upload fails on simulated mkdir -p error");
    ssh.uploadFileAtomic(sampleFile, "jars/sub/file.txt");
    assertEquals(2, mkdirCalls.get(), "Retry must re-run mkdir -p after earlier mkdir failure");
    ssh.uploadFileAtomic(sampleFile, "jars/sub/file2.txt");
    assertEquals(2, mkdirCalls.get(), "Subsequent upload reuses cached dir after mkdir succeeded");

    List<String> probedHosts = new ArrayList<>();
    AtomicInteger offlineSshCalls = new AtomicInteger(0);
    SshRobotTransport offlineSsh =
        new SshRobotTransport(
            List.of("10.104.13.2", "172.22.11.2", "roboRIO-10413-FRC.local"),
            false,
            (argv, stdin, timeout) -> {
              offlineSshCalls.incrementAndGet();
              return new SshRobotTransport.ProcessResult(0, "OK\n", "");
            },
            host -> {
              probedHosts.add(host);
              return false;
            });
    assertTrue(!offlineSsh.isReachable(), "Unreachable TCP:22 hosts return false");
    assertEquals(0, offlineSshCalls.get(), "Offline isReachable must invoke 0 ssh subprocesses");
    assertEquals(
        3,
        probedHosts.size(),
        "Offline isReachable must probe each candidate host at most once: " + probedHosts);
    offlineSsh.preferHost("172.22.11.2");
    assertEquals("172.22.11.2", offlineSsh.activeHost(), "preferHost switches activeHost");

    capturedCmds.clear();
    SshRobotTransport sysCoreTransport =
        new SshRobotTransport(List.of("10.104.13.2"), true, stubRunner);
    RobotFileOps sysCoreSsh =
        new RobotFileOps(sysCoreTransport, lockout, CLOCK, false, hbFile.toString());
    sysCoreSsh.restartRobotCode();
    String sysCoreRestartCmd = capturedCmds.get(capturedCmds.size() - 1);
    assertTrue(
        !sysCoreRestartCmd.contains("|| true"),
        "SystemCore restart command must never contain '|| true': " + sysCoreRestartCmd);
    assertTrue(
        sysCoreRestartCmd.contains("exit 1"),
        "SystemCore restart command must fail when no restart tool exists: " + sysCoreRestartCmd);

    Path fakeBin = temp.resolve("fake-bin");
    Files.createDirectories(fakeBin);
    Path fakeSystemctl = fakeBin.resolve("systemctl");
    Files.writeString(fakeSystemctl, "#!/bin/sh\nexit 1\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(
        fakeSystemctl,
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE));
    Path fakeSudo = fakeBin.resolve("sudo");
    Files.writeString(fakeSudo, "#!/bin/sh\nexit 1\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(
        fakeSudo,
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE));
    Files.writeString(
        hbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
            + System.currentTimeMillis()
            + "\nROBOT_ID=FUEL\n",
        StandardCharsets.UTF_8);
    SshRobotTransport.ProcessResult failedRestart =
        sysCoreTransport.runLocalProcess(
            List.of(
                "/bin/sh",
                "-c",
                "PATH="
                    + RobotFileOps.shQuote(fakeBin.toString() + ":/usr/bin:/bin")
                    + "; "
                    + sysCoreRestartCmd),
            null,
            Duration.ofSeconds(5));
    assertTrue(
        failedRestart.exitCode() != 0,
        "SystemCore restart must exit non-zero when systemctl fails");
  }

  private static void testSwitchConfigKeepsPushedCsvConfig() throws Exception {
    Path temp = createTempDir("fluxtray-pt12-");
    String baseParams =
        "key,DEFAULT,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20\n"
            + "swerveCanBus,Drivetrain,Drivetrain\n"
            + "mechCanBus,Mech,rio\n"
            + "auxCanBus,rio,rio\n"
            + "maxLinearSpeedMps,4.5,\n"
            + "maxAngularSpeedRadPerSec,4.71,\n"
            + "driveStatorLimitAmps,60.0,\n"
            + "driveSupplyLimitAmps,40.0,\n"
            + "driveSlipCurrentAmps,60.0,\n"
            + "joystickSensitivity,0.80,\n"
            + "rotationSensitivity,1.00,\n"
            + "pigeonId,20,24\n"
            + "trackWidthMeters,0.56515,0.5969\n"
            + "wheelBaseMeters,0.56515,0.5969\n"
            + "wheelRadiusMeters,0.0508,0.0508\n"
            + "driveGearRatio,6.394736842105262,6.394736842105262\n"
            + "turnGearRatio,12.1,12.1\n";
    String baseSwerve =
        "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
            + "CHASSIS_3,FL,7,8,23,0.121337890625,false,false\n"
            + "CHASSIS_3,FR,1,2,20,-0.294921875,true,false\n"
            + "CHASSIS_3,BL,5,6,22,0.0234375,false,false\n"
            + "CHASSIS_3,BR,3,4,21,0.4716796875,true,false\n";
    String baseMechs =
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + "CHASSIS_3,SwerveDriveFL,7,Drivetrain,60.0,40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,6.3947\n";
    String baseCams =
        "robot,cameraName,portIndex,xMeters,yMeters,zMeters,rollDeg,pitchDeg,yawDeg,stdDevScalar\n";
    String baseBatt =
        "batteryName,qrCode,purchaseYear,nominalRintMilliOhms,maxAllowedRintMilliOhms\n"
            + "2026-B01,FLUX-BAT-2026-B01,2026,15.2,22.0\n";

    Path pkgCfg = temp.resolve("pkg-cfg");
    Files.createDirectories(pkgCfg);
    Files.writeString(pkgCfg.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("swerve_modules.csv"), baseSwerve, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("mechanisms.csv"), baseMechs, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("cameras.csv"), baseCams, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("batteries.csv"), baseBatt, StandardCharsets.UTF_8);

    Path pushedCfg = temp.resolve("pushed-cfg");
    Files.createDirectories(pushedCfg);
    Files.writeString(
        pushedCfg.resolve("parameters.csv"),
        baseParams.replace("driveStatorLimitAmps,60.0,", "driveStatorLimitAmps,40.0,"),
        StandardCharsets.UTF_8);
    Files.writeString(
        pushedCfg.resolve("swerve_modules.csv"),
        baseSwerve.replace("0.4716796875", "0.25"),
        StandardCharsets.UTF_8);
    Files.writeString(pushedCfg.resolve("mechanisms.csv"), baseMechs, StandardCharsets.UTF_8);
    Files.writeString(pushedCfg.resolve("cameras.csv"), baseCams, StandardCharsets.UTF_8);
    Files.writeString(pushedCfg.resolve("batteries.csv"), baseBatt, StandardCharsets.UTF_8);

    Path presetCrawl = temp.resolve("01_crawl_1p5mps.csv");
    Files.writeString(
        presetCrawl,
        "key,DEFAULT\n"
            + "maxLinearSpeedMps,1.5\n"
            + "maxAngularSpeedRadPerSec,2.5\n"
            + "joystickSensitivity,0.65\n",
        StandardCharsets.UTF_8);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio-a"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("CHASSIS_3");
    rioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    Path jar = writeMinimalJar(temp.resolve("pt12.jar"), "PT12_JAR");
    Path stablePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_pt12_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_pt12",
                "roborio-2026",
                "STABLE",
                "abc1234",
                false,
                configShaOf(pkgCfg),
                "boris"),
            jar,
            pkgCfg);
    deployer.deployPackage(stablePkg, rio, true);

    String pushedSha = switcher.pushFluxFigConfigs(pushedCfg, null, FluxFig.Mode.PRODUCTION, rio);
    switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, rio);
    String swerveAfterPreset =
        Files.readString(
            rioServer.rootDir().resolve("deploy/configs/swerve_modules.csv"),
            StandardCharsets.UTF_8);
    assertTrue(
        swerveAfterPreset.contains("0.25") && !swerveAfterPreset.contains("0.4716796875"),
        "Behavioral preset must preserve pushed BR offset 0.25: " + swerveAfterPreset);
    FluxFig livePresetFig =
        FluxFig.load(rioServer.rootDir().resolve("deploy/configs"), "CHASSIS_3");
    assertEquals(
        40.0,
        livePresetFig.getDouble("driveStatorLimitAmps"),
        "Behavioral preset must preserve pushed 40 A stator limit");
    assertEquals(
        1.5, livePresetFig.getDouble("maxLinearSpeedMps"), "Crawl preset speed must apply");

    ConfigSwitcher.ConfigSwitchResult stableRes = switcher.switchToStableConfig(rio);
    assertEquals(
        pushedSha,
        stableRes.configSha256(),
        "switchToStableConfig must restore the validated pushed STABLE SHA, not old package SHA");
    String swerveAfterStable =
        Files.readString(
            rioServer.rootDir().resolve("deploy/configs/swerve_modules.csv"),
            StandardCharsets.UTF_8);
    assertTrue(
        swerveAfterStable.contains("0.25") && !swerveAfterStable.contains("0.4716796875"),
        "switchToStableConfig must preserve pushed BR offset 0.25: " + swerveAfterStable);

    MockRobotServer gradleRioServer = new MockRobotServer(temp.resolve("rio-b"), "roborio-2026");
    gradleRioServer.setRobotIdentityFile("CHASSIS_3");
    gradleRioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotFileOps gradleRio = gradleRioServer.fileOps(lockout, CLOCK);
    gradleRio.replaceRemoteDirectoryAtomic(pushedCfg, "deploy/configs");
    switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, gradleRio);

    Path pushedCfg2 = temp.resolve("pushed-cfg-2");
    Files.createDirectories(pushedCfg2);
    Files.writeString(pushedCfg2.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(
        pushedCfg2.resolve("swerve_modules.csv"),
        baseSwerve.replace("0.4716796875", "0.125"),
        StandardCharsets.UTF_8);
    Files.writeString(pushedCfg2.resolve("mechanisms.csv"), baseMechs, StandardCharsets.UTF_8);
    Files.writeString(pushedCfg2.resolve("cameras.csv"), baseCams, StandardCharsets.UTF_8);
    Files.writeString(pushedCfg2.resolve("batteries.csv"), baseBatt, StandardCharsets.UTF_8);
    switcher.pushFluxFigConfigs(pushedCfg2, null, FluxFig.Mode.PRODUCTION, gradleRio);
    switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, gradleRio);
    String swerveGradleAfter =
        Files.readString(
            gradleRioServer.rootDir().resolve("deploy/configs/swerve_modules.csv"),
            StandardCharsets.UTF_8);
    assertTrue(
        swerveGradleAfter.contains("0.125") && !swerveGradleAfter.contains("0.25"),
        "Preset switch without prev_stable must refresh PRE_PRESET_BASE_DIR to pushed 0.125: "
            + swerveGradleAfter);

    rio.writeRemoteText(
        "jars/prev_stable_deploy/configs/swerve_modules.csv",
        baseSwerve.replace("0.4716796875", "0.999"));
    boolean presetBlocked = false;
    try {
      switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, rio);
    } catch (IllegalStateException expected) {
      presetBlocked = expected.getMessage().toLowerCase(Locale.ROOT).contains("hash");
    }
    assertTrue(
        presetBlocked,
        "switchToBehavioralPreset must refuse when locked base hash differs from robot's STABLE"
            + " hash");
    boolean stableBlocked = false;
    try {
      switcher.switchToStableConfig(rio);
    } catch (IllegalStateException expected) {
      stableBlocked = expected.getMessage().toLowerCase(Locale.ROOT).contains("hash");
    }
    assertTrue(
        stableBlocked,
        "switchToStableConfig must refuse when locked base hash differs from robot's STABLE hash");

    // UT-03: running-STABLE hash guard must block alone when last_stable_config_sha.txt is absent
    // (robot seeded by an older tray).
    assertTrue(
        rio.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE).contains("STABLE"),
        "Precondition: robot active-profile.txt is on STABLE channel");
    rio.deleteRemoteFile(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE);
    assertTrue(
        !rio.remoteFileExists(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE),
        "Precondition: last_stable_config_sha.txt absent");
    int restartsBeforeHalf1 = rioServer.restartCount();
    boolean presetBlockedHalf1 = false;
    try {
      switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, rio);
    } catch (IllegalStateException expected) {
      presetBlockedHalf1 = expected.getMessage().contains("running STABLE config hash");
    }
    assertTrue(
        presetBlockedHalf1,
        "UT-03: switchToBehavioralPreset blocked by running STABLE hash without sha file");
    boolean stableBlockedHalf1 = false;
    try {
      switcher.switchToStableConfig(rio);
    } catch (IllegalStateException expected) {
      stableBlockedHalf1 = expected.getMessage().contains("running STABLE config hash");
    }
    assertTrue(
        stableBlockedHalf1,
        "UT-03: switchToStableConfig blocked by running STABLE hash without sha file");
    assertEquals(restartsBeforeHalf1, rioServer.restartCount(), "No restart when half 1 blocks");

    rio.writeRemoteText(
        "jars/prev_stable_deploy/configs/swerve_modules.csv",
        baseSwerve.replace("0.4716796875", "0.25"));
    rio.writeRemoteText(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE, "deadbeef\n");
    deployer.restoreStable(rio);
    ConfigSwitcher.ConfigSwitchResult postRestorePreset =
        switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, rio);
    assertEquals(
        "EXPERIMENTAL",
        postRestorePreset.channel(),
        "Switch Config must succeed cleanly after restoreStable() resyncs last stable hash");

    // UT-03: last_stable_config_sha.txt guard must block alone while an EXPERIMENTAL preset is
    // active (preset-to-preset runbook order, where the running-STABLE check does not fire).
    assertTrue(
        rio.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE)
            .contains("EXPERIMENTAL"),
        "Precondition: robot active-profile.txt is on EXPERIMENTAL channel");
    assertTrue(
        rio.remoteFileExists(ConfigSwitcher.LAST_STABLE_CONFIG_SHA_FILE),
        "Precondition: last_stable_config_sha.txt present");
    rio.writeRemoteText(
        "jars/prev_stable_deploy/configs/swerve_modules.csv",
        baseSwerve.replace("0.4716796875", "0.999"));
    int restartsBeforeHalf2 = rioServer.restartCount();
    boolean presetBlockedHalf2 = false;
    try {
      switcher.switchToBehavioralPreset(presetCrawl, FluxFig.Mode.PRODUCTION, rio);
    } catch (IllegalStateException expected) {
      presetBlockedHalf2 = expected.getMessage().contains("last STABLE config hash");
    }
    assertTrue(
        presetBlockedHalf2,
        "UT-03: preset-to-preset switch blocked by last STABLE hash while EXPERIMENTAL active");
    boolean stableBlockedHalf2 = false;
    try {
      switcher.switchToStableConfig(rio);
    } catch (IllegalStateException expected) {
      stableBlockedHalf2 = expected.getMessage().contains("last STABLE config hash");
    }
    assertTrue(
        stableBlockedHalf2,
        "UT-03: switchToStableConfig blocked by last STABLE hash while EXPERIMENTAL active");
    assertEquals(restartsBeforeHalf2, rioServer.restartCount(), "No restart when half 2 blocks");
  }

  private static void testDeployWarnsWhenPackageConfigDiffersFromLive() throws Exception {
    Path temp = createTempDir("fluxtray-pt20-");
    String baseParams =
        "key,DEFAULT,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20\n"
            + "swerveCanBus,Drivetrain,Drivetrain\n"
            + "mechCanBus,Mech,rio\n"
            + "auxCanBus,rio,rio\n"
            + "maxLinearSpeedMps,4.5,\n"
            + "maxAngularSpeedRadPerSec,4.71,\n"
            + "driveStatorLimitAmps,60.0,\n"
            + "driveSupplyLimitAmps,40.0,\n"
            + "driveSlipCurrentAmps,60.0,\n"
            + "pigeonId,20,24\n"
            + "trackWidthMeters,0.56515,0.5969\n"
            + "wheelBaseMeters,0.56515,0.5969\n"
            + "wheelRadiusMeters,0.0508,0.0508\n"
            + "driveGearRatio,6.394736842105262,6.394736842105262\n"
            + "turnGearRatio,12.1,12.1\n";
    String oldSwerve =
        "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
            + "CHASSIS_3,FL,7,8,23,0.121337890625,false,false\n"
            + "CHASSIS_3,FR,1,2,20,-0.294921875,true,false\n"
            + "CHASSIS_3,BL,5,6,22,0.0234375,false,false\n"
            + "CHASSIS_3,BR,3,4,21,0.4716796875,true,false\n";
    String zeroedSwerve = oldSwerve.replace("0.4716796875", "0.25");
    String mechs =
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + "CHASSIS_3,SwerveDriveFL,7,Drivetrain,60.0,40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,6.3947\n";

    Path liveCfg = temp.resolve("live-cfg");
    Files.createDirectories(liveCfg);
    Files.writeString(liveCfg.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(liveCfg.resolve("swerve_modules.csv"), zeroedSwerve, StandardCharsets.UTF_8);
    Files.writeString(liveCfg.resolve("mechanisms.csv"), mechs, StandardCharsets.UTF_8);

    Path pkgCfg = temp.resolve("pkg-cfg");
    Files.createDirectories(pkgCfg);
    Files.writeString(pkgCfg.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("swerve_modules.csv"), oldSwerve, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("mechanisms.csv"), mechs, StandardCharsets.UTF_8);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("CHASSIS_3");
    rioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    rio.replaceRemoteDirectoryAtomic(liveCfg, "deploy/configs");

    Path jar = writeMinimalJar(temp.resolve("pt20.jar"), "PT20_JAR");
    Path stalePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_pt20_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_pt20",
                "roborio-2026",
                "STABLE",
                "abc5678",
                false,
                configShaOf(pkgCfg),
                "boris"),
            jar,
            pkgCfg);

    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    java.io.PrintStream origErr = System.err;
    ByteArrayOutputStream errBuf1 = new ByteArrayOutputStream();
    try {
      System.setErr(new java.io.PrintStream(errBuf1, true, StandardCharsets.UTF_8));
      deployer.deployPackage(stalePkg, rio, true);
    } finally {
      System.setErr(origErr);
    }
    String warn1 = errBuf1.toString(StandardCharsets.UTF_8);
    assertTrue(
        warn1.contains("WARNING") && warn1.contains("swerve_modules.csv"),
        "Deploying a package whose CSVs differ from live robot configs must warn on stderr naming"
            + " swerve_modules.csv, got: "
            + warn1);
    assertTrue(
        deployer.getLastDeployConfigWarning().contains("swerve_modules.csv"),
        "getLastDeployConfigWarning() must record differing CSV filenames: "
            + deployer.getLastDeployConfigWarning());

    ByteArrayOutputStream errBuf2 = new ByteArrayOutputStream();
    try {
      System.setErr(new java.io.PrintStream(errBuf2, true, StandardCharsets.UTF_8));
      deployer.deployPackage(stalePkg, rio, true);
    } finally {
      System.setErr(origErr);
    }
    String warn2 = errBuf2.toString(StandardCharsets.UTF_8);
    assertTrue(
        !warn2.contains("WARNING") && deployer.getLastDeployConfigWarning().isEmpty(),
        "Deploying a package whose CSVs match live robot configs must not emit a mismatch warning,"
            + " got: "
            + warn2);
  }

  private static void testSnapshotAuditPrintsNoDataForFailedCapture() throws Exception {
    java.io.PrintStream origOut = System.out;
    String emptyAuditOut;
    String failedAuditOut;
    String headerOnlyAuditOut;
    try {
      FluxSystemSnapshot emptySnap = FluxSystemSnapshot.parse("");
      ByteArrayOutputStream emptyBuf = new ByteArrayOutputStream();
      System.setOut(new java.io.PrintStream(emptyBuf, true, StandardCharsets.UTF_8));
      FluxTrayMain.printSnapshotAudit("empty-snapshot", emptySnap);
      emptyAuditOut = emptyBuf.toString(StandardCharsets.UTF_8);

      FluxSystemSnapshot failedSnap =
          FluxSystemSnapshot.parse("# system-snapshot capture failed (non-fatal): SSH exit 255\n");
      ByteArrayOutputStream failedBuf = new ByteArrayOutputStream();
      System.setOut(new java.io.PrintStream(failedBuf, true, StandardCharsets.UTF_8));
      FluxTrayMain.printSnapshotAudit("failed-capture", failedSnap);
      failedAuditOut = failedBuf.toString(StandardCharsets.UTF_8);

      FluxSystemSnapshot rioHeaderOnly =
          FluxSystemSnapshot.parse(
              "[PLATFORM]\ncontrollerType=ROBORIO\nhostname=roboRIO-10413-FRC\n");
      assertEquals(0, rioHeaderOnly.measuredMetricCount(), "Header-only snapshot has 0 measured");
      assertEquals(8, rioHeaderOnly.applicableMetricCount(), "ROBORIO has 8 applicable metrics");
      ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
      System.setOut(new java.io.PrintStream(headerBuf, true, StandardCharsets.UTF_8));
      FluxTrayMain.printSnapshotAudit("roborio-header-only", rioHeaderOnly);
      headerOnlyAuditOut = headerBuf.toString(StandardCharsets.UTF_8);
    } finally {
      System.setOut(origOut);
    }

    assertTrue(
        emptyAuditOut.contains("NO DATA")
            && emptyAuditOut.contains("0/14")
            && !emptyAuditOut.contains("NOMINAL"),
        "Empty snapshot audit must print NO DATA (0/14) and never NOMINAL, got:\n" + emptyAuditOut);
    assertTrue(
        failedAuditOut.contains("NO DATA")
            && failedAuditOut.contains("0/14")
            && !failedAuditOut.contains("NOMINAL"),
        "Failed capture audit must print NO DATA (0/14) and never NOMINAL, got:\n"
            + failedAuditOut);
    assertTrue(
        headerOnlyAuditOut.contains("NO DATA")
            && headerOnlyAuditOut.contains("0/8")
            && !headerOnlyAuditOut.contains("NOMINAL"),
        "Header-only ROBORIO audit must print NO DATA (0/8) and never NOMINAL, got:\n"
            + headerOnlyAuditOut);

    Path temp = createTempDir("fluxtray-pt14-watch-verdict-");
    Path hubDir = temp.resolve("FLUX-10413-Hub");
    Path stateDir = temp.resolve("state");
    Path dsLogDir = temp.resolve("ds-logs");
    Files.createDirectories(dsLogDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.seedSimulatedMatchLogs("2026-12-03_14-30-00", "FUEL", "a1b2c3d4");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline mgr =
        new RunPullPipeline(hubDir, stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);

    rioServer.setNextSnapshotRaw("# system-snapshot capture failed (non-fatal): timeout\n");
    CompletedRunBundle noDataBundle =
        mgr.pullRun(
            new PullOptions(
                "run_pt14_nodata",
                "FUEL",
                "88b120c",
                "a1b2c3d4",
                dsLogDir,
                null,
                null,
                null,
                5_000L,
                false,
                false,
                false),
            rio);
    assertEquals(
        "NO DATA",
        noDataBundle.systemSnapshot().verdictSummary(noDataBundle.watchDecisions()),
        "Failed snapshot capture verdict must be NO DATA");
    String noDataMeta =
        readZipEntryText(
            noDataBundle.zipArchive(), "run_pt14_nodata/" + FluxContracts.TRAY_RUN_META_FILENAME);
    assertTrue(
        noDataMeta.contains("\"watchAlertCount\": 0")
            && noDataMeta.contains("\"watchVerdict\": \"NO DATA\""),
        "tray-run-meta.json must record watchVerdict=\"NO DATA\" for failed capture, got:\n"
            + noDataMeta);

    rioServer.setNextSnapshotRaw(
        "[PLATFORM]\ncontrollerType=ROBORIO\nhostname=roboRIO-10413-FRC\n"
            + "[CPU_AND_IRQ]\ntotalCpuPct=24.5\n[STORAGE]\nfreeStorageMb=480.0\n");
    CompletedRunBundle nominalBundle =
        mgr.pullRun(
            new PullOptions(
                "run_pt14_nominal",
                "FUEL",
                "88b120c",
                "a1b2c3d4",
                dsLogDir,
                null,
                null,
                null,
                10_000L,
                false,
                false,
                false),
            rio);
    assertEquals(
        "NOMINAL",
        nominalBundle.systemSnapshot().verdictSummary(nominalBundle.watchDecisions()),
        "Healthy measured snapshot verdict must be NOMINAL");
    String nominalMeta =
        readZipEntryText(
            nominalBundle.zipArchive(), "run_pt14_nominal/" + FluxContracts.TRAY_RUN_META_FILENAME);
    assertTrue(
        nominalMeta.contains("\"watchAlertCount\": 0")
            && nominalMeta.contains("\"watchVerdict\": \"NOMINAL\""),
        "tray-run-meta.json must record watchVerdict=\"NOMINAL\" for healthy measured snapshot,"
            + " got:\n"
            + nominalMeta);
    audio.close();
  }

  private static void testCliVerbIsPositionIndependent() throws Exception {
    FluxTrayCli.ParsedCommand noArg = FluxTrayCli.parse(new String[0]);
    assertEquals(FluxTrayCli.Verb.TRAY, noArg.verb(), "No-arg launch defaults to --tray");

    FluxTrayCli.ParsedCommand trayAfterOpts =
        FluxTrayCli.parse(new String[] {"--hub", "/tmp/hub", "--roborio", "--tray"});
    assertEquals(FluxTrayCli.Verb.TRAY, trayAfterOpts.verb(), "--tray parsed after flags");
    assertEquals("/tmp/hub", trayAfterOpts.optionOrNull("--hub"), "--hub parsed before verb");

    FluxTrayCli.ParsedCommand restoreAfterOpts =
        FluxTrayCli.parse(new String[] {"--roborio", "--host", "10.104.13.2", "--restore-stable"});
    assertEquals(
        FluxTrayCli.Verb.RESTORE_STABLE,
        restoreAfterOpts.verb(),
        "--restore-stable parsed after flags");
    assertEquals("10.104.13.2", restoreAfterOpts.optionOrNull("--host"), "--host parsed");

    FluxTrayCli.ParsedCommand deployMixed =
        FluxTrayCli.parse(
            new String[] {
              "--force", "--deploy", "pkg.fluxpkg.zip", "--systemcore", "--host", "172.30.0.1"
            });
    assertEquals(FluxTrayCli.Verb.DEPLOY, deployMixed.verb(), "--deploy parsed between flags");
    assertEquals("pkg.fluxpkg.zip", deployMixed.verbArg(), "--deploy argument preserved");
    assertTrue(deployMixed.hasFlag("--force"), "--force flag parsed before verb");
    assertTrue(deployMixed.hasFlag("--systemcore"), "--systemcore parsed after verb");

    // 0 verbs with flags -> usage exit 2.
    assertCliUsageRejected(
        new String[] {"--roborio", "--host", "10.104.13.2"}, "Flag-only 0 verbs must exit 2");
    // >1 verbs -> usage exit 2.
    assertCliUsageRejected(
        new String[] {"--roborio", "--restore-stable", "--rollback", "1"},
        "Two verbs must fail with exit 2");
    // Unknown flag -> usage exit 2.
    assertCliUsageRejected(
        new String[] {"--pull-logs", "--unknown-flag"}, "Unknown flag must fail with exit 2");
    // Conflicting platform flags -> usage exit 2.
    assertCliUsageRejected(
        new String[] {"--roborio", "--systemcore", "--restore-stable"},
        "Conflicting --roborio and --systemcore must exit 2");
  }

  private static void assertCliUsageRejected(String[] args, String msg) throws Exception {
    java.io.PrintStream origErr = System.err;
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    int exitCode;
    try {
      System.setErr(new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8));
      exitCode = FluxTrayMain.execute(args, CLOCK);
    } finally {
      System.setErr(origErr);
    }
    assertEquals(FluxTrayCli.USAGE_EXIT_CODE, exitCode, msg);
    String errText = errBuf.toString(StandardCharsets.UTF_8);
    assertTrue(
        errText.contains("ERROR:") && errText.contains("Usage"),
        "Usage text printed to stderr for: " + msg + " (got: " + errText + ")");
  }

  private static void testSshCommandStringsQuoteSpacesAndInlineGuard() throws Exception {
    assertTrue(
        SshRobotTransport.SYSTEMCORE_CANDIDATE_HOSTS.contains("172.30.0.1"),
        "TRAY-11: SYSTEMCORE_CANDIDATE_HOSTS must include 172.30.0.1");

    Path temp = createTempDir("fluxtray-pt3-ssh-");
    Path localFile = temp.resolve("sample.bin");
    Files.write(localFile, new byte[] {1, 2, 3, 4});
    long nowSec = 1_764_000_000L;
    AtomicReference<String> hbOut =
        new AtomicReference<>(
            "REMOTE_EPOCH_SEC="
                + nowSec
                + "\n"
                + "ROBOT_JVM_RUNNING=1\n"
                + "HEARTBEAT_PRESENT=1\n"
                + "STATE=DISABLED\n"
                + "ENABLED=false\n"
                + "FMS=false\n"
                + "EPOCH_MS="
                + (nowSec * 1_000L)
                + "\nROBOT_ID=FUEL\nPID=77\n");
    List<String> cmds = new ArrayList<>();
    SshRobotTransport.ProcessRunner runner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          cmds.add(cmd);
          if (cmd.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(0, hbOut.get(), "");
          }
          if (cmd.contains("seen_roots='|'")) {
            String probe =
                "/U/logs|/media/sda1/logs|/media/sda1/logs/Hub to Depot.wpilog|500|"
                    + nowSec
                    + "\n/media/sda1|/media/sda1|/media/sda1/logs/Hub to Depot.wpilog|500|"
                    + nowSec
                    + "\n";
            return new SshRobotTransport.ProcessResult(0, probe, "");
          }
          return new SshRobotTransport.ProcessResult(0, "COPIED\nDELETED\n", "");
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport transport =
        new SshRobotTransport(List.of("10.104.13.2", "172.30.0.1"), true, runner);
    transport.preferHost("172.30.0.1");
    assertEquals("172.30.0.1", transport.activeHost(), "preferHost updates SshRobotTransport host");

    RobotFileOps ops = new RobotFileOps(transport, lockout, () -> nowSec * 1_000L, false);
    ops.uploadFileAtomic(localFile, "dir with space/driver's file.jar");
    assertTrue(
        cmds.stream()
            .anyMatch(c ->
                c.contains("${_ep%???}")
                    && c.contains(
                        "cat > '/home/systemcore/dir with space/driver'\\''s"
                            + " file.jar.fluxtray.tmp'")),
        "put() must inline BusyBox guard and POSIX-quote spaces and single quotes: " + cmds);
    assertTrue(
        cmds.stream()
            .anyMatch(c ->
                c.contains("${_ep%???}")
                    && c.contains(
                        "mv -f '/home/systemcore/dir with space/driver'\\''s file.jar.fluxtray.tmp'"
                            + " '/home/systemcore/dir with space/driver'\\''s file.jar'")),
        "Atomic swap must inline guard and quote spaces + single quotes: " + cmds);

    List<RobotFileOps.RemoteLogEntry> dedupLogs = ops.listRemoteLogEntries();
    assertEquals(1, dedupLogs.size(), "/U and /media/sda1 deduplicated to 1 canonical entry");
    assertEquals(
        "usb_U/Hub to Depot.wpilog", dedupLogs.get(0).relativeKey(), "Canonical usb_U key");

    cmds.clear();
    ops.downloadSelectedLogs(dedupLogs, temp.resolve("dl"));
    assertTrue(
        cmds.stream()
            .anyMatch(c ->
                c.contains("${_ep%???}")
                    && c.contains("cat '/media/sda1/logs/Hub to Depot.wpilog'")),
        "get() must inline BusyBox guard and quote remote log path with spaces: " + cmds);

    // Verify all fail-closed heartbeat states via real SshRobotTransport + RobotFileOps.
    for (String badHb :
        List.of(
            "REMOTE_EPOCH_SEC="
                + nowSec
                + "\n"
                + "ROBOT_JVM_RUNNING=1\n"
                + "HEARTBEAT_PRESENT=1\n"
                + "STATE=ENABLED\n"
                + "ENABLED=true\n"
                + "FMS=false\n"
                + "EPOCH_MS="
                + (nowSec * 1_000L)
                + "\nROBOT_ID=FUEL\n",
            "REMOTE_EPOCH_SEC="
                + nowSec
                + "\n"
                + "ROBOT_JVM_RUNNING=1\n"
                + "HEARTBEAT_PRESENT=1\n"
                + "STATE=FMS\n"
                + "ENABLED=false\n"
                + "FMS=true\n"
                + "EPOCH_MS="
                + (nowSec * 1_000L)
                + "\nROBOT_ID=FUEL\n",
            "REMOTE_EPOCH_SEC="
                + nowSec
                + "\n"
                + "ROBOT_JVM_RUNNING=1\n"
                + "HEARTBEAT_PRESENT=1\n"
                + "STATE=DISABLED\n"
                + "ENABLED=false\n"
                + "FMS=false\n"
                + "EPOCH_MS="
                + ((nowSec - 15L) * 1_000L)
                + "\nROBOT_ID=FUEL\n",
            "REMOTE_EPOCH_SEC="
                + nowSec
                + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nBAD_PAYLOAD\n",
            "REMOTE_EPOCH_SEC=" + nowSec + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=0\n")) {
      lockout.updateState(false, false, nowSec * 1_000L);
      hbOut.set(badHb);
      assertThrowsIllegalState(
          () -> ops.assertRobotDisabledForTransfer("guardCheck"),
          "Heartbeat must fail closed: " + badHb);
    }
  }

  private static void testTrayControllerSerializesPollAndPull() throws Exception {
    Path temp = createTempDir("fluxtray-pt4-controller-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.seedSimulatedMatchLogs("2026-11-25_10-00-00", "FUEL", "11223344");

    AtomicLong fakeClock = new AtomicLong(1_764_100_000_000L);
    CountDownLatch pullStarted = new CountDownLatch(1);
    CountDownLatch releasePull = new CountDownLatch(1);
    List<String> events = new CopyOnWriteArrayList<>();

    RobotTransport blockingTransport =
        new DelegatingRobotTransport(rioServer) {
          private final AtomicBoolean first = new AtomicBoolean(true);

          @Override
          public ExecResult get(
              String remotePath, Path localTargetFile, String preCommand, Duration timeout)
              throws IOException {
            if (first.compareAndSet(true, false)) {
              events.add("PULL_BEGIN");
              pullStarted.countDown();
              try {
                releasePull.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              ExecResult r = super.get(remotePath, localTargetFile, preCommand, timeout);
              events.add("PULL_END");
              return r;
            }
            return super.get(remotePath, localTargetFile, preCommand, timeout);
          }
        };

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps robot = new RobotFileOps(blockingTransport, lockout, fakeClock::get, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, fakeClock::get);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            temp.resolve("hub"),
            stateDir,
            lockout,
            audio,
            fakeClock::get,
            ZoneId.systemDefault(),
            null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", fakeClock::get);
    List<TrayController.TrayStatus> statuses = new CopyOnWriteArrayList<>();
    AtomicReference<String> lastHost = new AtomicReference<>("");

    try (TrayController controller =
        new TrayController(
            robot,
            deployer,
            pipeline,
            audio,
            lockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            fakeClock::get,
            (lvl, title, msg) -> {},
            (status, host) -> {
              statuses.add(status);
              lastHost.set(host);
            })) {
      DriveWatcher watcher =
          new DriveWatcher(
              codeDir,
              logsDir,
              dsDir,
              robot,
              deployer,
              pipeline,
              lockout,
              (lvl, title, msg) -> {},
              stateDir,
              DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
              controller::setBusySyncing);
      controller.setDriveWatcher(watcher);

      // TRAY-11: NT4 connection update syncs preferred SSH host.
      controller.onNt4ConnectionChanged(true, "172.22.11.2");
      assertEquals("172.22.11.2", robot.activeHost(), "NT4 host sync propagated to RobotFileOps");
      assertEquals("172.22.11.2", lastHost.get(), "StatusSink received synchronized activeHost");

      // Observe Enabled -> Disabled and advance clock >= 3s so tick() triggers auto-pull + Drive
      // poll.
      lockout.updateState(true, false, fakeClock.get());
      lockout.updateState(false, false, fakeClock.addAndGet(1_000L));
      long tickTime = fakeClock.addAndGet(4_000L);
      controller.tick(tickTime);
      assertTrue(pullStarted.await(5, TimeUnit.SECONDS), "tick() triggered serialized auto-pull");

      // Queue an explicit action via submit(action) while auto-pull is still running.
      Future<?> afterFuture = controller.submit(() -> events.add("QUEUED_ACTION"));
      Thread.sleep(100L);
      assertTrue(
          !events.contains("QUEUED_ACTION"),
          "Queued action must wait until auto-pull completes on single action worker");

      releasePull.countDown();
      afterFuture.get(5, TimeUnit.SECONDS);
      assertEquals(
          List.of("PULL_BEGIN", "PULL_END", "QUEUED_ACTION"),
          events,
          "Auto-pull and queued action strictly serialized on single worker");
      assertTrue(
          statuses.contains(TrayController.TrayStatus.SYNCING),
          "StatusSink observed SYNCING during pull");
      assertEquals(
          TrayController.TrayStatus.READY,
          controller.currentStatus(),
          "Controller returned to READY after pull");
    }
    audio.close();
  }

  private static void testDeployReadsGradleWrittenManifestFixture() throws Exception {
    Path temp = createTempDir("fluxtray-pt6-gradle-manifest-");
    String fixtureManifest;
    try (InputStream in = FluxTrayTest.class.getResourceAsStream("/manifest-roborio.json")) {
      assertTrue(in != null, "Classpath resource /manifest-roborio.json must exist");
      fixtureManifest = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    PackageManifest parsed = PackageManifest.fromJson(fixtureManifest);
    assertEquals("roborio-2026", parsed.targetPlatform(), "Gradle fixture targetPlatform");
    assertEquals("STABLE", parsed.channel(), "Gradle fixture channel");
    assertEquals("9f3a1c2e", parsed.gitSha(), "Gradle fixture gitSha");
    assertTrue(!parsed.gitDirty(), "Gradle fixture gitDirty=false");

    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("roborio-cfg"), "Drivetrain", 60.0);
    assertEquals(
        parsed.configSha(),
        configShaOf(cfgDir),
        "Gradle fixture configSha matches roboRIO sample configs");
    Path jarFile = writeMinimalJar(temp.resolve("gradle-built.jar"), "GRADLE_FIXTURE_JAR");
    Path pkgZip =
        createCustomFluxPkgZip(
            temp.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            fixtureManifest,
            jarFile,
            cfgDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    PackageDeployer.DeployStamp stamp = deployer.deployPackage(pkgZip, rio, true);
    assertEquals("STABLE_v2027.1.0_roborio-2026", stamp.packageName(), "Deployed fixture name");
    assertEquals("9f3a1c2e", stamp.gitSha(), "Deployed fixture gitSha");
    assertEquals(parsed.configSha(), stamp.configSha(), "Deployed fixture configSha");
    assertEquals(
        "GRADLE_FIXTURE_JAR",
        readJarMarker(rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Gradle fixture JAR deployed cleanly");
    assertEquals(
        "GRADLE_FIXTURE_JAR",
        readJarMarker(rioServer.rootDir().resolve("jars/prev_stable.jar")),
        "Clean STABLE Gradle fixture snapshotted into prev_stable.jar");
  }

  private static void testStableManifestWithZeroHashesIsRejected() throws Exception {
    Path temp = createTempDir("fluxtray-pt16-zero-hashes-");
    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String validCfgSha = configShaOf(cfgDir);
    Path jar = writeMinimalJar(temp.resolve("zero.jar"), "ZERO_HASH_JAR");

    Path zeroGitPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_zero_git_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_zero_git", "roborio-2026", "STABLE", "00000000", false, validCfgSha, "ci"),
            jar,
            cfgDir);
    boolean rejectedZeroGit = false;
    try {
      PackageDeployer.validatePackageArchiveLocally(zeroGitPkg, "roborio-2026");
    } catch (PackageDeployer.PackageValidationException expected) {
      rejectedZeroGit = expected.getMessage().contains("gitSha");
    }
    assertTrue(rejectedZeroGit, "PT-16: STABLE manifest with all-zero gitSha must be rejected");

    Path zeroCfgPkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_zero_cfg_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_zero_cfg", "roborio-2026", "STABLE", "a1b2c3d4", false, "00000000", "ci"),
            jar,
            cfgDir);
    boolean rejectedZeroCfg = false;
    try {
      PackageDeployer.validatePackageArchiveLocally(zeroCfgPkg, "roborio-2026");
    } catch (PackageDeployer.PackageValidationException expected) {
      rejectedZeroCfg = expected.getMessage().contains("configSha");
    }
    assertTrue(rejectedZeroCfg, "PT-16: STABLE manifest with all-zero configSha must be rejected");

    // Verify deployPackage also blocks before touching robot or prev_stable.jar.
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    assertThrowsIllegalState(
        () -> deployer.deployPackage(zeroGitPkg, rio, true),
        "deployPackage must reject STABLE all-zero gitSha before touching robot");
    assertEquals(0, rioServer.restartCount(), "Robot untouched on rejected STABLE zero-hash");
    assertTrue(!rio.remoteFileExists("jars/prev_stable.jar"), "prev_stable untouched");
  }

  private static void testLiveTuningPreservesActiveBehavioralPresetName() throws Exception {
    Path temp = createTempDir("fluxtray-pt19-preset-tuning-");
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);

    Path baseCfg = createSampleFluxFigConfigs(temp.resolve("base-cfg"), "Drivetrain", 60.0);
    switcher.pushFluxFigConfigs(baseCfg, "FUEL", FluxFig.Mode.PRODUCTION, rio);

    // Enabling Live Tuning from STABLE sets preset="live-tuning".
    ConfigSwitcher.ConfigSwitchResult fromStable = switcher.switchToLiveTuning(rio);
    assertEquals("live-tuning", fromStable.preset(), "Live Tuning from STABLE uses live-tuning");
    assertEquals(FluxFig.Mode.TUNING, fromStable.mode(), "Mode is TUNING");

    // Selecting a behavioral preset then enabling Live Tuning MUST preserve the preset name.
    Path crawlPreset = temp.resolve("01_crawl_1p5mps.csv");
    Files.writeString(crawlPreset, "key,DEFAULT\nmaxLinearSpeedMps,1.5\n", StandardCharsets.UTF_8);
    switcher.switchToBehavioralPreset(crawlPreset, FluxFig.Mode.PRODUCTION, rio);
    ConfigSwitcher.ConfigSwitchResult fromPreset = switcher.switchToLiveTuning(rio);
    assertEquals(
        "01_crawl_1p5mps",
        fromPreset.preset(),
        "PT-19: Live Tuning after behavioral preset preserves preset name");
    assertEquals("EXPERIMENTAL", fromPreset.channel(), "Channel remains EXPERIMENTAL");
    assertEquals(FluxFig.Mode.TUNING, fromPreset.mode(), "Mode switched to TUNING");
    FluxFig.ActiveProfileDirective persisted =
        FluxFig.parseActiveProfileDirective(
            rio.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE));
    assertEquals("01_crawl_1p5mps", persisted.preset(), "active-profile.txt retains preset name");
    FluxFig live = FluxFig.load(rioServer.rootDir().resolve("deploy/configs"), "FUEL");
    assertEquals(1.5, live.getDouble("maxLinearSpeedMps"), "Preset parameter value preserved");
  }

  private static void testFailedDeployAcrossRestartsPreservesRollbackRingSlots() throws Exception {
    Path temp = createTempDir("fluxtray-pt24-ring-");
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    String activeJar = rioServer.fileOps(lockout, CLOCK).resolveActiveJarRemotePath();

    // Seed active JAR v6 and rollback slots prev_1..5 = v5..v1.
    Files.writeString(rioServer.rootDir().resolve(activeJar), "JAR_V6", StandardCharsets.UTF_8);
    Files.writeString(
        rioServer.rootDir().resolve("deploy/version.txt"), "DEPLOY_V6", StandardCharsets.UTF_8);
    for (int slot = 1; slot <= 5; slot++) {
      String tag = "V" + (6 - slot);
      Files.writeString(
          rioServer.rootDir().resolve("jars/prev_" + slot + ".jar"),
          "JAR_" + tag,
          StandardCharsets.UTF_8);
      Path slotDeploy = rioServer.rootDir().resolve("jars/prev_" + slot + "_deploy");
      Files.createDirectories(slotDeploy);
      Files.writeString(slotDeploy.resolve("version.txt"), "DEPLOY_" + tag, StandardCharsets.UTF_8);
    }

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg-v7"), "Drivetrain", 60.0);
    Path jarV7 = writeMinimalJar(temp.resolve("v7.jar"), "JAR_V7_BYTES");
    Path pkgV7 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v7_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v7", "roborio-2026", "STABLE", "abc7777", false, configShaOf(cfg), "boris"),
            jarV7,
            cfg);

    AtomicBoolean failDeploySwap = new AtomicBoolean(true);
    RobotTransport flakyTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (failDeploySwap.get()
                && remoteCommand != null
                && remoteCommand.contains("tar -xf - -C ")) {
              throw new IOException("Simulated deploy/ swap failure across tray restart");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps flakyOps = new RobotFileOps(flakyTransport, lockout, CLOCK, false);

    // Retry 3 times using a BRAND-NEW PackageDeployer each time (simulating tray restarts).
    for (int attempt = 0; attempt < 3; attempt++) {
      PackageDeployer freshDeployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
      boolean threw = false;
      try {
        freshDeployer.deployPackage(pkgV7, flakyOps, true);
      } catch (IOException expected) {
        threw = true;
      }
      assertTrue(threw, "Attempt " + attempt + " expected to fail on deploy/ swap");
    }

    assertEquals(
        "JAR_V6",
        Files.readString(rioServer.rootDir().resolve("jars/prev_1.jar"), StandardCharsets.UTF_8),
        "PT-24: prev_1 holds original active JAR_V6");
    assertEquals(
        "JAR_V5",
        Files.readString(rioServer.rootDir().resolve("jars/prev_2.jar"), StandardCharsets.UTF_8),
        "PT-24: prev_2 never clobbered across restarts");
    assertEquals(
        "JAR_V2",
        Files.readString(rioServer.rootDir().resolve("jars/prev_5.jar"), StandardCharsets.UTF_8),
        "PT-24: prev_5 never clobbered across restarts");

    // Once swap recovers, deploy succeeds AND a second clean STABLE deploy with identical JAR skips
    // prev_stable.jar copy.
    failDeploySwap.set(false);
    new PackageDeployer(lockout, "ct-laptop", CLOCK).deployPackage(pkgV7, flakyOps, true);
    assertEquals(
        "JAR_V7_BYTES", readJarMarker(rioServer.rootDir().resolve(activeJar)), "Active JAR is V7");

    int opsBeforeRedundant = rioServer.operationLog().size();
    new PackageDeployer(lockout, "ct-laptop", CLOCK).deployPackage(pkgV7, flakyOps, true);
    List<String> secondDeployOps =
        rioServer.operationLog().subList(opsBeforeRedundant, rioServer.operationLog().size());
    assertTrue(
        secondDeployOps.stream().noneMatch(op -> op.contains("->jars/prev_stable.jar")),
        "TRAY-09: redundant prev_stable.jar copy skipped when remote SHA-256 already matches: "
            + secondDeployOps);
  }

  private static void testConfigSwitchBlockedByStrictValidationAndEnabledHeartbeat()
      throws Exception {
    Path temp = createTempDir("fluxtray-tg12-");
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);

    Path baseCfg = createSampleFluxFigConfigs(temp.resolve("base-cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("tg12.jar"), "TG12_STABLE_JAR");
    Path stablePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_tg12_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_tg12",
                "roborio-2026",
                "STABLE",
                "abc1234",
                false,
                configShaOf(baseCfg),
                "boris"),
            jar,
            baseCfg);
    deployer.deployPackage(stablePkg, rio, true);

    // Preset overriding maxLinearSpeedMps to out-of-bounds 9.5 m/s fails validateStrict() BEFORE
    // any write.
    Path unsafePreset = temp.resolve("99_unsafe_speed.csv");
    Files.writeString(unsafePreset, "key,DEFAULT\nmaxLinearSpeedMps,9.5\n", StandardCharsets.UTF_8);
    int opsBeforeUnsafe = rioServer.operationLog().size();
    assertThrowsIllegalState(
        () -> switcher.switchToBehavioralPreset(unsafePreset, FluxFig.Mode.PRODUCTION, rio),
        "TG-12: Unsafe behavioral preset must fail validateStrict()");
    List<String> unsafeOps =
        rioServer.operationLog().subList(opsBeforeUnsafe, rioServer.operationLog().size());
    assertTrue(
        unsafeOps.stream()
            .noneMatch(op ->
                op.startsWith("replaceDirAtomic:")
                    || op.startsWith("uploadAtomic:")
                    || op.startsWith("restart:")),
        "TG-12: Zero remote writes or restarts when validateStrict() fails: " + unsafeOps);

    // PackageDeployer blocks validateStrict() failure BEFORE any remote write.
    Path unsafePkgCfg = createSampleFluxFigConfigs(temp.resolve("unsafe-pkg-cfg"), "can_s1", 120.0);
    Path unsafePkg =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_unsafe_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_unsafe",
                "roborio-2026",
                "STABLE",
                "abc9999",
                false,
                configShaOf(unsafePkgCfg),
                "boris"),
            jar,
            unsafePkgCfg);
    int opsBeforeUnsafePkg = rioServer.operationLog().size();
    assertThrowsIllegalState(
        () -> deployer.deployPackage(unsafePkg, rio, true),
        "TG-12: PackageDeployer must block validateStrict() failure");
    List<String> unsafePkgOps =
        rioServer.operationLog().subList(opsBeforeUnsafePkg, rioServer.operationLog().size());
    assertTrue(
        unsafePkgOps.stream()
            .noneMatch(op -> op.startsWith("uploadAtomic:") || op.startsWith("replaceDirAtomic:")),
        "TG-12: PackageDeployer made zero remote writes on validateStrict() failure: "
            + unsafePkgOps);

    // Snapshot wipe asserted across switchToBehavioralPreset, switchToLiveTuning,
    // switchToStableConfig, pushFluxFigConfigs.
    Path safePreset = temp.resolve("01_safe_crawl.csv");
    Files.writeString(safePreset, "key,DEFAULT\nmaxLinearSpeedMps,1.8\n", StandardCharsets.UTF_8);
    rio.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, "# stale\n");
    switcher.switchToBehavioralPreset(safePreset, FluxFig.Mode.PRODUCTION, rio);
    assertTrue(
        !rio.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
        "switchToBehavioralPreset wipes tuned snapshot");

    rio.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, "# stale\n");
    switcher.switchToLiveTuning(rio);
    assertTrue(
        !rio.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
        "switchToLiveTuning wipes tuned snapshot");

    rio.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, "# stale\n");
    switcher.switchToStableConfig(rio);
    assertTrue(
        !rio.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
        "switchToStableConfig wipes tuned snapshot");

    rio.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, "# stale\n");
    switcher.pushFluxFigConfigs(baseCfg, "FUEL", FluxFig.Mode.PRODUCTION, rio);
    assertTrue(
        !rio.remoteFileExists(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH),
        "pushFluxFigConfigs wipes tuned snapshot");

    // Enabled heartbeat blocks every mutating ConfigSwitcher and PackageDeployer call before any
    // write.
    rioServer.setRobotStateFile(true, false, "FUEL");
    int opsBeforeEnabled = rioServer.operationLog().size();
    for (ThrowingRunnable mutatingCall :
        List.<ThrowingRunnable>of(
            () -> switcher.switchToStableConfig(rio),
            () -> switcher.switchToBehavioralPreset(safePreset, FluxFig.Mode.PRODUCTION, rio),
            () -> switcher.switchToLiveTuning(rio),
            () -> switcher.switchActiveMode("FUEL", FluxFig.Mode.TUNING, null, rio),
            () -> switcher.pushFluxFigConfigs(baseCfg, "FUEL", FluxFig.Mode.PRODUCTION, rio),
            () -> deployer.deployPackage(stablePkg, rio, true))) {
      lockout.updateState(false, false, CLOCK.getAsLong());
      assertThrowsIllegalState(
          mutatingCall, "TG-12: Enabled heartbeat must block mutating config/deploy operation");
    }
    List<String> enabledOps =
        rioServer.operationLog().subList(opsBeforeEnabled, rioServer.operationLog().size());
    assertTrue(
        enabledOps.isEmpty(),
        "TG-12: Enabled heartbeat allowed zero remote mutations, got " + enabledOps);
  }

  private static void testEmptyCodeWithoutPrevStableNotifiesAndKeepsState() throws Exception {
    Path temp = createTempDir("fluxtray-tray-f2-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    // Deploy an EXPERIMENTAL package so jars/prev_stable.jar does NOT exist on robot.
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    Path jar = writeMinimalJar(temp.resolve("exp.jar"), "EXP_ONLY_JAR");
    Path expZip =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("EXP_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_v1_only",
                "roborio-2026",
                "EXPERIMENTAL",
                "exp1234",
                true,
                configShaOf(cfg),
                "boris"),
            jar,
            cfg);

    List<String> warnToasts = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> {
              if ("WARN".equalsIgnoreCase(lvl)) {
                warnToasts.add(title + ":" + msg);
              }
            },
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_764_200_000_000L;
    watcher.pollOnce(t);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        watcher.pollOnce(t + 1_000L).action(),
        "EXPERIMENTAL package deployed without creating prev_stable.jar");
    assertTrue(!rio.remoteFileExists("jars/prev_stable.jar"), "prev_stable.jar absent");
    String stateBeforeEmpty = Files.readString(watcher.stateFile(), StandardCharsets.UTF_8);

    // TRAY-UX-04: Empty code/ emits one WARN and preserves state without attempting restore.
    Files.delete(expZip);
    PollOutcome empty1 = watcher.pollOnce(t + 5_000L);
    assertEquals(ActionType.NONE, empty1.action(), "Empty code/ does not restore");
    PollOutcome empty2 = watcher.pollOnce(t + 35_000L);
    assertEquals(ActionType.NONE, empty2.action(), "Still NONE past 25 s");
    assertEquals(1, warnToasts.size(), "Emits strictly ONE WARN notification per empty period");
    assertTrue(
        warnToasts.get(0).contains("FluxTray Code Folder Empty"),
        "WARN toast explains code/ is empty: " + warnToasts.get(0));
    assertEquals(
        stateBeforeEmpty,
        Files.readString(watcher.stateFile(), StandardCharsets.UTF_8),
        "Active state preserved unchanged when code/ is emptied");
    assertEquals(1, rioServer.restartCount(), "Robot not restarted when code/ is emptied");

    // Repeated empty polls in the same empty period must NOT spam WARN notifications.
    assertEquals(ActionType.NONE, watcher.pollOnce(t + 40_000L).action(), "Still NONE");
    assertEquals(1, warnToasts.size(), "Still strictly 1 WARN toast per empty period");
    audio.close();
  }

  private static void testTransientValidationIoErrorIsRetriedNotLatched() throws Exception {
    Path temp = createTempDir("fluxtray-tray-f7-");
    Path codeDir = temp.resolve("drive/code");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    Path rioCfg = createSampleFluxFigConfigs(temp.resolve("rio-cfg"), "Drivetrain", 60.0);
    Path rioJar = writeMinimalJar(temp.resolve("rio.jar"), "RIO_TRANSIENT_JAR");
    Path rioZip =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_rio_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_rio",
                "roborio-2026",
                "STABLE",
                "abc1234",
                false,
                configShaOf(rioCfg),
                "boris"),
            rioJar,
            rioCfg);
    // Also drop a NEWER SystemCore package in code/ to prove per-platform selection picks roboRIO!
    Path scCfg = createSampleFluxFigConfigs(temp.resolve("sc-cfg"), "can_s0", 60.0);
    Path scJar = writeMinimalJar(temp.resolve("sc.jar"), "SC_NEWER_JAR");
    Path scZip =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_sc_systemcore-2027_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_sc",
                "systemcore-2027",
                "STABLE",
                "def5678",
                false,
                configShaOf(scCfg),
                "boris"),
            scJar,
            scCfg);
    Files.setLastModifiedTime(
        scZip, FileTime.fromMillis(Files.getLastModifiedTime(rioZip).toMillis() + 5_000L));

    AtomicInteger validateCalls = new AtomicInteger(0);
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null,
            (zip, expectedPlatform) -> {
              if (validateCalls.incrementAndGet() == 1) {
                throw new IOException("Transient Drive file lock sharing violation");
              }
              return PackageDeployer.validatePackageArchiveLocally(zip, expectedPlatform);
            });
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_764_300_000_000L;
    assertEquals(
        ActionType.NONE, watcher.pollOnce(t).action(), "Poll 1 stabilizes roboRIO package");
    PollOutcome transientOut = watcher.pollOnce(t + 1_000L);
    assertEquals(
        ActionType.NONE,
        transientOut.action(),
        "TRAY-F7: Transient validation IOException must NOT return REJECTED_INVALID_PACKAGE");
    assertTrue(
        !Files.exists(watcher.stateFile()),
        "TRAY-F7: Transient I/O error must NOT latch rejection in drive-watcher-state.json");
    // Inside 2s backoff, does not re-validate yet.
    assertEquals(ActionType.NONE, watcher.pollOnce(t + 2_000L).action(), "Respects backoff");
    assertEquals(1, validateCalls.get(), "No premature retry inside backoff window");

    // After backoff expires, retries validation and deploys the roboRIO package (ignoring newer
    // SystemCore ZIP).
    PollOutcome deployed = watcher.pollOnce(t + 4_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        deployed.action(),
        "TRAY-F7: Retries after transient IOException and deploys matching platform package");
    assertEquals(2, validateCalls.get(), "Validator invoked twice (1 transient fail + 1 success)");
    assertEquals(
        "RIO_TRANSIENT_JAR",
        readJarMarker(rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "TRAY-F7: Picked newest matching roborio-2026 package over newer systemcore-2027 package");

    // Platform mismatch rejection is keyed by platform so a SystemCore controller still deploys
    // scZip.
    Files.delete(rioZip);
    Path stateDir2 = temp.resolve("state2");
    DriveWatcher rioOnlyWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> {},
            stateDir2,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    rioOnlyWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    rioOnlyWatcher.pollOnce(t + 10_000L);
    assertEquals(
        ActionType.REJECTED_INVALID_PACKAGE,
        rioOnlyWatcher.pollOnce(t + 11_000L).action(),
        "roboRIO rejects SystemCore-only package");
    MockRobotServer scServer = new MockRobotServer(temp.resolve("sc"), "systemcore-2027");
    scServer.setSimulateRebootOnRestart(true);
    scServer.setRobotIdentityFile("COMP_2027");
    RobotFileOps scOps = scServer.fileOps(lockout, CLOCK);
    DriveWatcher scWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            scOps,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> {},
            stateDir2,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    scWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    scWatcher.pollOnce(t + 12_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        scWatcher.pollOnce(t + 13_000L).action(),
        "TRAY-F7: Platform-keyed rejection on roborio-2026 does not block systemcore-2027");
    audio.close();
  }

  private static void testMultiRobotIdenticalDropAndAlignedEmptyConfigsDebounce() throws Exception {
    Path temp = createTempDir("fluxtray-tray-17-");
    Path codeDir = temp.resolve("drive/code");
    Path configsDrop = codeDir.resolve("configs");
    Path logsDir = temp.resolve("drive/logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);

    MockRobotServer fuel = new MockRobotServer(temp.resolve("rio-fuel"), "roborio-2026");
    fuel.setSimulateRebootOnRestart(true);
    fuel.setRobotIdentityFile("FUEL");
    fuel.setRobotStateFile(false, false, "FUEL");
    MockRobotServer coral = new MockRobotServer(temp.resolve("rio-coral"), "roborio-2026");
    coral.setSimulateRebootOnRestart(true);
    coral.setRobotIdentityFile("CORAL");
    coral.setRobotStateFile(false, false, "CORAL");
    MockRobotServer chassis3 = new MockRobotServer(temp.resolve("rio-c3"), "roborio-2026");
    chassis3.setSimulateRebootOnRestart(true);
    chassis3.setRobotIdentityFile("CHASSIS_3");
    chassis3.setRobotStateFile(false, false, "CHASSIS_3");

    // Seed base configs on all 3 robots so switchToStableConfig has a locked base on empty
    // code/configs/.
    Path initialCfg = createSampleFluxFigConfigs(temp.resolve("init-cfg"), "Drivetrain", 60.0);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    for (MockRobotServer s : List.of(fuel, coral, chassis3)) {
      switcher.pushFluxFigConfigs(
          initialCfg, null, FluxFig.Mode.PRODUCTION, s.fileOps(lockout, CLOCK));
    }

    AtomicReference<MockRobotServer> active = new AtomicReference<>(fuel);
    RobotFileOps switchable =
        new RobotFileOps(new DelegatingRobotTransport(active::get), lockout, CLOCK, false);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    // Drop identical configs into code/configs/ and apply to FUEL, CORAL, and CHASSIS_3.
    createSampleFluxFigConfigs(configsDrop, "Drivetrain", 52.0);
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            switchable,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> {},
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_764_400_000_000L;
    watcher.pollOnce(t);
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        watcher.pollOnce(t + 1_000L).action(),
        "TRAY-17: Identical code/configs/ drop applied to FUEL");

    watcher.onRobotDisconnected();
    active.set(coral);
    watcher.onRobotConnected();
    watcher.pollOnce(t + 2_000L);
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        watcher.pollOnce(t + 3_000L).action(),
        "TRAY-17: Identical code/configs/ drop applied to CORAL");

    watcher.onRobotDisconnected();
    active.set(chassis3);
    watcher.onRobotConnected();
    watcher.pollOnce(t + 4_000L);
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        watcher.pollOnce(t + 5_000L).action(),
        "TRAY-17: Identical code/configs/ drop applied to CHASSIS_3");

    // TRAY-UX-04: Emptying code/configs/ must never auto-restore on CHASSIS_3.
    deleteCsvsInDir(configsDrop);
    int restartsBeforeEmpty = chassis3.restartCount();
    assertEquals(ActionType.NONE, watcher.pollOnce(t + 10_000L).action(), "Empty configs idle");
    assertEquals(ActionType.NONE, watcher.pollOnce(t + 25_000L).action(), "Empty configs +15s");
    PollOutcome restored = watcher.pollOnce(t + 36_000L);
    assertEquals(ActionType.NONE, restored.action(), "Emptying code/configs/ never auto-restores");
    assertEquals(restartsBeforeEmpty, chassis3.restartCount(), "CHASSIS_3 not restarted");
    audio.close();
  }

  private static void testAudioRecorderFallbackFormatNegotiation() throws Exception {
    Path temp = createTempDir("fluxtray-tray-18-audio-");
    List<Float> triedRates = new CopyOnWriteArrayList<>();
    byte[] pcm48k = new byte[48_000 / 5 * 2]; // 0.2s of 48 kHz 16-bit mono PCM
    for (int i = 0; i < pcm48k.length / 2; i++) {
      short sample = (short) Math.round(10_000.0 * Math.sin(2.0 * Math.PI * 440.0 * i / 48_000.0));
      pcm48k[i * 2] = (byte) (sample & 0xFF);
      pcm48k[i * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
    }

    MultiMicAudioRecorder recorder =
        new MultiMicAudioRecorder(
            fmt -> {
              triedRates.add(fmt.getSampleRate());
              if (Math.round(fmt.getSampleRate()) != 48_000 || fmt.getChannels() != 1) {
                throw new LineUnavailableException("Format unsupported: " + fmt);
              }
              AtomicInteger off = new AtomicInteger(0);
              return new MultiMicAudioRecorder.PcmCapturePort() {
                @Override
                public int read(byte[] buf, int offset, int length) {
                  int cur = off.get();
                  if (cur >= pcm48k.length) {
                    return -1;
                  }
                  int n = Math.min(length, pcm48k.length - cur);
                  System.arraycopy(pcm48k, cur, buf, offset, n);
                  off.addAndGet(n);
                  return n;
                }

                @Override
                public void close() {}
              };
            },
            CLOCK);
    try {
      long nowMs = Instant.parse("2026-11-26T12:00:00Z").toEpochMilli();
      recorder.onRobotStateChanged(true, nowMs);
      Thread.sleep(60L);
      recorder.onRobotStateChanged(false, nowMs + 5_000L);
      assertTrue(recorder.isMicAvailable(), "TRAY-18: Mic available via 48 kHz fallback");
      assertEquals(
          List.of(16_000.0f, 44_100.0f, 48_000.0f),
          triedRates,
          "TRAY-18: Negotiated 16 kHz -> 44.1 kHz -> 48 kHz fallback order");
      Path outDir = temp.resolve("audio-out");
      Path wav = recorder.flushAudioFile(outDir);
      byte[] wavBytes = Files.readAllBytes(wav);
      int wavRate = ByteBuffer.wrap(wavBytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
      assertEquals(48_000, wavRate, "TRAY-18: WAV header records negotiated 48000 Hz sample rate");
      String syncJson =
          Files.readString(
              outDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME), StandardCharsets.UTF_8);
      assertTrue(
          syncJson.contains("\"sampleRateHz\": 48000") && syncJson.contains("\"channels\": 1"),
          "TRAY-18: audio-sync.json records negotiated 48000 Hz / 1 ch: " + syncJson);
    } finally {
      recorder.close();
    }
  }

  private static void testPipelineCrossVolumePartMoveDedupFmsSyncAndUnmodifiedRobotRunMeta()
      throws Exception {
    Path temp = createTempDir("fluxtray-pt5-pipeline-");
    Path hubDir = temp.resolve("hub");
    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds");
    Files.createDirectories(dsDir);

    // TRAY-D02: Force cross-volume .part staging + atomic rename leaves zero .part files.
    Path tmpZip = temp.resolve("completed.zip");
    Files.writeString(tmpZip, "ZIP_DATA_BYTES", StandardCharsets.UTF_8);
    Path targetDir = temp.resolve("drive-logs");
    Path published =
        RunPullPipeline.publishCompletedZip(tmpZip, targetDir, "match-logs_xvol.zip", false, true);
    assertEquals(targetDir.resolve("match-logs_xvol.zip"), published, "Cross-volume ZIP published");
    assertEquals(
        "ZIP_DATA_BYTES", Files.readString(published, StandardCharsets.UTF_8), "ZIP intact");
    assertTrue(!Files.exists(tmpZip), "Temp ZIP deleted after cross-volume copy");
    try (Stream<Path> s = Files.list(targetDir)) {
      List<Path> files = s.toList();
      assertEquals(1, files.size(), "Target dir has strictly 1 file (zero leftover .part)");
      assertTrue(
          !files.get(0).getFileName().toString().endsWith(".part"),
          "No .part file left after cross-volume publish");
    }

    // TRAY-D03 + M6.2: syncPendingFmsRuns probes robot logs ONCE across 3 pending field runs,
    // downloads each file ONCE, and routes each match's telemetry only into its own bundle.
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("FUEL");
    long baseMatchMs = Instant.parse("2026-11-27T15:00:00Z").toEpochMilli();
    String[] matchPrefixes = {"2026-11-27_15-00-00", "2026-11-27_15-30-00", "2026-11-27_16-00-00"};
    for (int i = 0; i < matchPrefixes.length; i++) {
      rioServer.seedSimulatedMatchLogs(matchPrefixes[i], "FUEL", "cafebabe");
      FileTime ft = FileTime.fromMillis(baseMatchMs + i * 30L * 60_000L + 120_000L);
      Files.setLastModifiedTime(
          rioServer.rootDir().resolve("logs/akit_" + matchPrefixes[i] + ".wpilog"), ft);
      Files.setLastModifiedTime(
          rioServer.rootDir().resolve("logs/Drivetrain_" + matchPrefixes[i] + ".hoot"), ft);
    }
    String originalRobotRunMeta =
        Files.readString(
            rioServer.rootDir().resolve("logs/" + FluxContracts.RUN_META_FILENAME),
            StandardCharsets.UTF_8);

    AtomicLong fmsClock = new AtomicLong(baseMatchMs);
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, fmsClock::get);
    rioServer.setRobotStateFile(false, false, "FUEL");
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, fmsClock::get);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            hubDir, stateDir, lockout, audio, fmsClock::get, ZoneId.of("UTC"), null);

    for (int i = 1; i <= 3; i++) {
      long start = baseMatchMs + (i - 1) * 30L * 60_000L;
      fmsClock.set(start + 150_000L);
      pipeline.captureFieldSideFmsRun(
          "Qual_" + i + "_FUEL", "FUEL", "1111111", "22222222", dsDir, start, start + 150_000L);
    }
    fmsClock.set(baseMatchMs + 95L * 60_000L);
    int opsBeforeFmsSync = rioServer.operationLog().size();
    List<CompletedRunBundle> synced = pipeline.syncPendingFmsRuns(rio);
    assertEquals(3, synced.size(), "Synced all 3 pending FMS runs");
    List<String> fmsOps =
        rioServer.operationLog().subList(opsBeforeFmsSync, rioServer.operationLog().size());
    long listLogCount = fmsOps.stream().filter("listLogs"::equals).count();
    assertEquals(
        1L, listLogCount, "TRAY-D03: 3 pending FMS runs must probe robot logs ONCE: " + fmsOps);
    for (int i = 0; i < matchPrefixes.length; i++) {
      String expectedWpiGet = "get:logs/akit_" + matchPrefixes[i] + ".wpilog";
      String expectedHootGet = "get:logs/Drivetrain_" + matchPrefixes[i] + ".hoot";
      assertEquals(
          1L,
          fmsOps.stream().filter(expectedWpiGet::equals).count(),
          "Each match wpilog downloaded strictly once: " + expectedWpiGet);
      assertEquals(
          1L,
          fmsOps.stream().filter(expectedHootGet::equals).count(),
          "Each match hoot downloaded strictly once: " + expectedHootGet);
      String folder = "Qual_" + (i + 1) + "_FUEL/";
      assertTrue(
          Files.isRegularFile(
              synced.get(i).runDir().resolve("akit_" + matchPrefixes[i] + ".wpilog")),
          "Qual_" + (i + 1) + " received its own wpilog");
      String other = matchPrefixes[(i + 1) % matchPrefixes.length];
      assertTrue(
          !Files.exists(synced.get(i).runDir().resolve("akit_" + other + ".wpilog")),
          "Qual_" + (i + 1) + " must not contain " + other);
      try (ZipFile zf = new ZipFile(synced.get(i).zipArchive().toFile(), StandardCharsets.UTF_8)) {
        assertTrue(
            zf.getEntry(folder + "akit_" + matchPrefixes[i] + ".wpilog") != null
                && zf.getEntry(folder + "Drivetrain_" + matchPrefixes[i] + ".hoot") != null,
            "Qual_" + (i + 1) + " ZIP contains its own wpilog and hoot");
        assertTrue(
            zf.getEntry(folder + "akit_" + other + ".wpilog") == null,
            "Qual_" + (i + 1) + " ZIP excludes " + other);
      }
    }

    // PT-6: Robot run-meta.json preserved byte-for-byte unmodified while tray-run-meta.json parses
    // via FluxContracts.RunMeta.
    Path syncedRunDir = synced.get(0).runDir();
    assertEquals(
        originalRobotRunMeta,
        Files.readString(
            syncedRunDir.resolve(FluxContracts.RUN_META_FILENAME), StandardCharsets.UTF_8),
        "PT-6: Robot run-meta.json preserved byte-for-byte unmodified");
    String trayMetaRaw =
        Files.readString(
            syncedRunDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME), StandardCharsets.UTF_8);
    FluxContracts.RunMeta parsed = FluxContracts.RunMeta.fromJson(trayMetaRaw);
    assertEquals("FUEL", parsed.robotId(), "tray-run-meta robotId=FUEL");
    assertEquals(FluxContracts.SOURCE_ROBOT, parsed.robotIdSource(), "robotIdSource tagged robot");

    // TRAY-09: pushFluxFigConfigs snapshots rollback ring before replacing deploy/configs.
    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg-push"), "Drivetrain", 60.0);
    Files.writeString(
        rioServer.rootDir().resolve("Flux-RoboRIO-2027.jar"),
        "ACTIVE_JAR_SNAP",
        StandardCharsets.UTF_8);
    Files.writeString(
        rioServer.rootDir().resolve("deploy/marker.txt"), "BEFORE_PUSH", StandardCharsets.UTF_8);
    Files.copy(
        cfg.resolve("parameters.csv"),
        rioServer.rootDir().resolve("deploy/configs/parameters.csv"));
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    switcher.pushFluxFigConfigs(cfg, "FUEL", FluxFig.Mode.PRODUCTION, rio);
    assertEquals(
        "BEFORE_PUSH",
        rio.readRemoteText("jars/prev_1_deploy/marker.txt"),
        "TRAY-09: pushFluxFigConfigs snapshots rollback ring deploy/ into prev_1_deploy/");
    assertEquals(
        "ACTIVE_JAR_SNAP",
        Files.readString(rioServer.rootDir().resolve("jars/prev_1.jar"), StandardCharsets.UTF_8),
        "TRAY-09: pushFluxFigConfigs snapshots active JAR into prev_1.jar");
    audio.close();
  }

  private static void testStateFileErrorsReportedOnceAndCliMainExecution() throws Exception {
    Path temp = createTempDir("fluxtray-tray-f8-");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(stateDir);

    // Corrupt drive-watcher-state.json & synced-remote-files.json report WARN once through
    // NotificationSink.
    Path corruptDwState = stateDir.resolve(DriveWatcher.STATE_FILE_NAME);
    Files.writeString(corruptDwState, "{NOT_VALID_JSON", StandardCharsets.UTF_8);
    List<String> dwWarns = new ArrayList<>();
    DriveWatcherStateStore store =
        new DriveWatcherStateStore(
            corruptDwState, (lvl, title, msg) -> dwWarns.add(lvl + ":" + title));
    store.load();
    assertEquals(
        1, dwWarns.size(), "Corrupt drive-watcher-state.json reported strictly once: " + dwWarns);

    Path corruptLedger = stateDir.resolve(SyncedLedger.LEDGER_FILE_NAME);
    Files.writeString(corruptLedger, "{BROKEN_LEDGER", StandardCharsets.UTF_8);
    List<String> ledgerWarns = new ArrayList<>();
    SyncedLedger ledger =
        new SyncedLedger(corruptLedger, (lvl, title, msg) -> ledgerWarns.add(lvl + ":" + title));
    ledger.load();
    ledger.load();
    assertEquals(1, ledgerWarns.size(), "Corrupt synced-remote-files.json reported strictly once");

    // TRAY-D04: -Dflux.state.dir honored by resolveStateDir when --state-dir is omitted.
    String prevStateProp = System.getProperty("flux.state.dir");
    try {
      Path customPropDir = temp.resolve("prop-state");
      System.setProperty("flux.state.dir", customPropDir.toString());
      assertEquals(
          customPropDir,
          FluxTrayMain.resolveStateDir(FluxTrayCli.parse(new String[] {"--tray"})),
          "TRAY-D04: -Dflux.state.dir honored in tray mode");
      Path cliOverride = temp.resolve("cli-state");
      assertEquals(
          cliOverride,
          FluxTrayMain.resolveStateDir(
              FluxTrayCli.parse(new String[] {"--tray", "--state-dir", cliOverride.toString()})),
          "--state-dir overrides -Dflux.state.dir");
    } finally {
      if (prevStateProp != null) {
        System.setProperty("flux.state.dir", prevStateProp);
      } else {
        System.clearProperty("flux.state.dir");
      }
    }

    assertEquals(0, FluxTrayMain.execute(new String[] {"--version"}, CLOCK), "--version exits 0");
    assertEquals(0, FluxTrayMain.execute(new String[] {"--help"}, CLOCK), "--help exits 0");
    assertEquals(
        0, FluxTrayMain.execute(new String[] {"--self-test"}, CLOCK), "--self-test exits 0");
  }

  private static void testPt22RecoveryRestoreUnblocksBootCrashWhileBlockingEnabledAndFms()
      throws Exception {
    Path temp = createTempDir("fluxtray-pt22-recovery-");
    long remoteNowSec = System.currentTimeMillis() / 1_000L;
    AtomicReference<String> probeResponse = new AtomicReference<>("");
    SshRobotTransport.ProcessRunner stubRunner =
        (argv, stdin, timeout) -> {
          String cmd = argv.get(argv.size() - 1);
          if (cmd.contains("HEARTBEAT_PRESENT=")) {
            return new SshRobotTransport.ProcessResult(0, probeResponse.get(), "");
          }
          return new SshRobotTransport.ProcessResult(0, "OK\n", "");
        };
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    SshRobotTransport sshTransport =
        new SshRobotTransport(List.of("10.104.13.2"), false, stubRunner);
    Path realHbFile = temp.resolve("flux-robot-state");
    RobotFileOps normalOps =
        new RobotFileOps(sshTransport, lockout, CLOCK, false, realHbFile.toString());
    RobotFileOps recoveryOps = normalOps.forRecoveryRestore();
    assertTrue(!normalOps.isRecoveryRestore(), "Default RobotFileOps is not recovery-scoped");
    assertTrue(recoveryOps.isRecoveryRestore(), "forRecoveryRestore() sets recovery mode");

    // Absent heartbeat with running JVM: normal blocks, recovery allows.
    probeResponse.set(
        "REMOTE_EPOCH_SEC=" + remoteNowSec + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=0\n");
    assertThrowsLockout(
        () -> normalOps.assertRobotDisabledForTransfer("normalAbsent"),
        "Normal mode blocks absent heartbeat while JVM runs");
    recoveryOps.assertRobotDisabledForTransfer("recoveryAbsent");

    // Corrupt heartbeat with running JVM: normal blocks, recovery allows.
    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nBROKEN=garbage\n");
    assertThrowsLockout(
        () -> normalOps.assertRobotDisabledForTransfer("normalCorrupt"),
        "Normal mode blocks corrupt heartbeat while JVM runs");
    recoveryOps.assertRobotDisabledForTransfer("recoveryCorrupt");

    // Stale DISABLED heartbeat with running JVM: normal blocks, recovery allows.
    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=DISABLED\nENABLED=false\n"
            + "FMS=false\nEPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    assertThrowsLockout(
        () -> normalOps.assertRobotDisabledForTransfer("normalStaleDisabled"),
        "Normal mode blocks stale DISABLED while JVM runs");
    recoveryOps.assertRobotDisabledForTransfer("recoveryStaleDisabled");

    // Missing remote clock with DISABLED heartbeat: recovery allows.
    probeResponse.set(
        "REMOTE_EPOCH_SEC=-1\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=DISABLED\n"
            + "ENABLED=false\nFMS=false\nEPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    recoveryOps.assertRobotDisabledForTransfer("recoveryMissingClock");

    // Fresh ENABLED, fresh FMS, stale ENABLED+JVM, and stale FMS+JVM MUST ALWAYS block recovery.
    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=ENABLED\nENABLED=true\n"
            + "FMS=false\nEPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    assertThrowsLockout(
        () -> recoveryOps.assertRobotDisabledForTransfer("recoveryFreshEnabled"),
        "Recovery mode must block fresh ENABLED");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=FMS\nENABLED=false\n"
            + "FMS=true\nEPOCH_MS="
            + (remoteNowSec * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    assertThrowsLockout(
        () -> recoveryOps.assertRobotDisabledForTransfer("recoveryFreshFms"),
        "Recovery mode must block fresh FMS");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=ENABLED\nENABLED=true\n"
            + "FMS=false\nEPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    assertThrowsLockout(
        () -> recoveryOps.assertRobotDisabledForTransfer("recoveryStaleEnabled"),
        "Recovery mode must block stale ENABLED while JVM runs");

    probeResponse.set(
        "REMOTE_EPOCH_SEC="
            + remoteNowSec
            + "\nROBOT_JVM_RUNNING=1\nHEARTBEAT_PRESENT=1\nSTATE=FMS\nENABLED=false\n"
            + "FMS=true\nEPOCH_MS="
            + ((remoteNowSec - 30L) * 1_000L)
            + "\nROBOT_ID=CHASSIS_3\n");
    assertThrowsLockout(
        () -> recoveryOps.assertRobotDisabledForTransfer("recoveryStaleFms"),
        "Recovery mode must block stale FMS while JVM runs");

    // Reset lockout back to DISABLED after the lockout updates above, then verify real /bin/sh
    // execution of the inline recovery shell guard across all matrix rows.
    lockout.updateState(false, false, CLOCK.getAsLong());
    String recoveryShellGuard = recoveryOps.buildInlineHeartbeatGuard();
    assertEquals(
        0,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-n", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery shell guard passes /bin/sh -n");

    Files.deleteIfExists(realHbFile);
    assertEquals(
        0,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard allows ABSENT heartbeat file");

    Files.writeString(realHbFile, "CORRUPT_PAYLOAD\n", StandardCharsets.UTF_8);
    assertEquals(
        0,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard allows CORRUPT heartbeat file");

    long nowMs = System.currentTimeMillis();
    Files.writeString(
        realHbFile,
        "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS=" + (nowMs - 60_000L) + "\n",
        StandardCharsets.UTF_8);
    assertEquals(
        0,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard allows STALE DISABLED heartbeat");

    Files.writeString(
        realHbFile,
        "STATE=ENABLED\nENABLED=true\nFMS=false\nEPOCH_MS=" + nowMs + "\n",
        StandardCharsets.UTF_8);
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard blocks fresh ENABLED with exit 42");

    Files.writeString(
        realHbFile,
        "STATE=FMS\nENABLED=false\nFMS=true\nEPOCH_MS=" + nowMs + "\n",
        StandardCharsets.UTF_8);
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard blocks fresh FMS with exit 42");

    Files.writeString(
        realHbFile,
        "STATE=ENABLED\nENABLED=true\nFMS=false\nEPOCH_MS=" + (nowMs - 60_000L) + "\n",
        StandardCharsets.UTF_8);
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard blocks STALE ENABLED while JVM runs with exit 42");

    Files.writeString(
        realHbFile,
        "STATE=FMS\nENABLED=false\nFMS=true\nEPOCH_MS=" + (nowMs - 60_000L) + "\n",
        StandardCharsets.UTF_8);
    assertEquals(
        RobotFileOps.LOCKOUT_EXIT_CODE,
        sshTransport
            .runLocalProcess(
                List.of("/bin/sh", "-c", recoveryShellGuard + " && echo OK"),
                null,
                Duration.ofSeconds(5))
            .exitCode(),
        "Inline recovery guard blocks STALE FMS while JVM runs with exit 42");

    // End-to-end TrayController.submitManualRestoreStable() during a boot-crash loop (absent
    // heartbeat + running JVM) restores prev_stable, while ENABLED and FMS still abort cleanly.
    MockRobotServer rio = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rio.setSimulateRebootOnRestart(true);
    rio.setRobotIdentityFile("CHASSIS_3");
    rio.setRobotStateFile(false, false, "CHASSIS_3");
    RobotSafetyLockout rioLockout = new RobotSafetyLockout();
    RobotFileOps rioOps = rio.fileOps(rioLockout, CLOCK);
    PackageDeployer deployer = new PackageDeployer(rioLockout, "ct-laptop", CLOCK);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableJar = writeMinimalJar(temp.resolve("stable.jar"), "PT22_STABLE_JAR");
    Path brokenJar = writeMinimalJar(temp.resolve("broken.jar"), "PT22_BROKEN_EXP_JAR");
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_pt22_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_pt22", "roborio-2026", "STABLE", "111aaaa", false, cfgSha, "boris"),
            stableJar,
            cfg);
    Path brokenZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("EXP_broken_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXP_broken", "roborio-2026", "EXPERIMENTAL", "222bbbb", false, cfgSha, "boris"),
            brokenJar,
            cfg);
    deployer.deployPackage(stableZip, rioOps, false);
    deployer.deployPackage(brokenZip, rioOps, false);
    assertEquals(
        "PT22_BROKEN_EXP_JAR",
        readJarMarker(rio.rootDir().resolve("Flux-RoboRIO-2027.jar")),
        "Broken EXP JAR active before crash-loop recovery");

    // Simulate boot-crash loop: JVM is alive but /tmp/flux-robot-state is absent.
    rio.setSimulateRebootOnRestart(false);
    rio.setRobotJvmRunning(true);
    rio.clearRobotStateFile();
    assertThrowsLockout(
        () -> rioOps.assertRobotDisabledForTransfer("normalDeployBlocked"),
        "Normal transfers stay blocked during absent-heartbeat JVM startup");

    Path stateDir = temp.resolve("state");
    Path dsDir = temp.resolve("ds");
    Path logsDir = temp.resolve("logs");
    Files.createDirectories(dsDir);
    Files.createDirectories(logsDir);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(
            temp.resolve("hub"), stateDir, rioLockout, audio, CLOCK, ZoneId.systemDefault(), null);
    List<String> notifications = new CopyOnWriteArrayList<>();
    try (TrayController ctrl =
        new TrayController(
            rioOps,
            deployer,
            pipeline,
            audio,
            rioLockout,
            dsDir,
            logsDir,
            stateDir.resolve("fluxtray.log"),
            CLOCK,
            (lvl, title, msg) -> notifications.add(lvl + ":" + title + ":" + msg),
            (status, host) -> {})) {
      ctrl.setVerificationTimings(100L, 20L);
      int restartsBefore = rio.restartCount();
      ctrl.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
      assertEquals(
          restartsBefore + 1,
          rio.restartCount(),
          "PT-22: Restore STABLE restarts robot during absent-heartbeat crash loop");
      assertEquals(
          "PT22_STABLE_JAR",
          readJarMarker(rio.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "PT-22: Active JAR restored to STABLE");
      assertTrue(
          notifications.stream().anyMatch(n -> n.contains("Installed, not verified")),
          "TRAY-UX-04: Unverified toast emitted when heartbeat stays ABSENT after restore: "
              + notifications);
      assertTrue(
          notifications.stream()
              .anyMatch(n ->
                  n.contains("Pre-Restore Log Pull Skipped") && n.contains("EVIDENCE WARNING")),
          "Pre-restore evidence warning emitted on absent-heartbeat lockout: " + notifications);

      // Re-deploy broken JAR, then simulate stale DISABLED while JVM runs -> recovery succeeds.
      rio.setRobotStateFile(false, false, "CHASSIS_3");
      deployer.deployPackage(brokenZip, rioOps, false);
      rio.setRobotStateFile(false, false, "CHASSIS_3", CLOCK.getAsLong() - 60_000L);
      int restartsBeforeStale = rio.restartCount();
      ctrl.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
      assertEquals(
          restartsBeforeStale + 1,
          rio.restartCount(),
          "PT-22: Restore STABLE succeeds on stale DISABLED heartbeat");
      assertEquals(
          "PT22_STABLE_JAR",
          readJarMarker(rio.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Active JAR restored to STABLE on stale DISABLED");

      // Re-deploy broken JAR, then mark robot ENABLED -> Restore STABLE MUST ABORT.
      rio.setRobotStateFile(false, false, "CHASSIS_3");
      deployer.deployPackage(brokenZip, rioOps, false);
      rio.setRobotStateFile(true, false, "CHASSIS_3");
      int restartsBeforeEnabled = rio.restartCount();
      ctrl.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
      assertEquals(
          restartsBeforeEnabled,
          rio.restartCount(),
          "PT-22: Restore STABLE must NEVER restart an ENABLED robot");
      assertEquals(
          "PT22_BROKEN_EXP_JAR",
          readJarMarker(rio.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Active JAR untouched when ENABLED");

      // Reset lockout then mark robot FMS -> Restore STABLE MUST ABORT.
      rioLockout.updateState(false, false, CLOCK.getAsLong());
      rio.setRobotStateFile(false, true, "CHASSIS_3");
      ctrl.submitManualRestoreStable().get(5, TimeUnit.SECONDS);
      assertEquals(
          restartsBeforeEnabled,
          rio.restartCount(),
          "PT-22: Restore STABLE must NEVER restart an FMS-attached robot");
    } finally {
      audio.close();
    }
  }

  private static void testBootstrapRoboRioInstallsKeyWritesIdentityRestartsAndSeedsStablePackage()
      throws Exception {
    Path temp = createTempDir("fluxtray-bootstrap-");

    // CLI parsing: valid position-independent flags + invalid verb combinations.
    FluxTrayCli.ParsedCommand parsed =
        FluxTrayCli.parse(
            new String[] {
              "--host",
              "172.22.11.2",
              "--bootstrap-roborio",
              "CHASSIS_3",
              "--package",
              "/tmp/stable.fluxpkg.zip",
              "--skip-ssh-key"
            });
    assertEquals(FluxTrayCli.Verb.BOOTSTRAP_ROBORIO, parsed.verb(), "Parsed BOOTSTRAP_ROBORIO");
    assertEquals("CHASSIS_3", parsed.verbArg(), "Parsed robotId arg");
    assertEquals("/tmp/stable.fluxpkg.zip", parsed.optionOrNull("--package"), "Parsed --package");
    assertTrue(parsed.hasFlag("--skip-ssh-key"), "Parsed --skip-ssh-key");

    boolean missingArgRejected = false;
    try {
      FluxTrayCli.parse(new String[] {"--bootstrap-roborio", "--host", "172.22.11.2"});
    } catch (FluxTrayCli.CliUsageException expected) {
      missingArgRejected = true;
    }
    assertTrue(missingArgRejected, "--bootstrap-roborio without ROBOT_ID must fail with usage");

    assertEquals("CHASSIS_3", RobotBootstrapper.normalizeAndValidateRobotId(" chassis_3 "), "Norm");
    for (String badId :
        List.of("", "unknown", "UNKNOWN", "bad id", "../evil", "BOGUS", "CHASSIS_4", "FEUL")) {
      boolean badRejected = false;
      try {
        RobotBootstrapper.normalizeAndValidateRobotId(badId);
      } catch (IllegalArgumentException expected) {
        badRejected = true;
      }
      assertTrue(badRejected, "Invalid robotId rejected: " + badId);
    }

    // Real /bin/sh verification of BusyBox-safe authorized_keys install command (idempotent +
    // perms).
    Path fakeHome = temp.resolve("fake-lvuser");
    Files.createDirectories(fakeHome);
    String testPubKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestBootstrapKey10413 ct-laptop";
    String installCmd =
        RobotFileOps.buildInstallAuthorizedKeyCommand(fakeHome.toString(), testPubKey);
    SshRobotTransport helperSsh = new SshRobotTransport(List.of("127.0.0.1"), false);
    assertEquals(
        0,
        helperSsh
            .runLocalProcess(List.of("/bin/sh", "-c", installCmd), null, Duration.ofSeconds(5))
            .exitCode(),
        "First authorized_keys install exits 0");
    assertEquals(
        0,
        helperSsh
            .runLocalProcess(List.of("/bin/sh", "-c", installCmd), null, Duration.ofSeconds(5))
            .exitCode(),
        "Second authorized_keys install is idempotent");
    Path authFile = fakeHome.resolve(".ssh/authorized_keys");
    assertEquals(
        List.of(testPubKey),
        Files.readAllLines(authFile, StandardCharsets.UTF_8),
        "authorized_keys contains exactly one deduped key line");
    assertEquals(
        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        Files.getPosixFilePermissions(authFile),
        "authorized_keys has 0600 permissions");

    // End-to-end virgin roboRIO bootstrap: initially unreachable via BatchMode=yes, absent
    // heartbeat, interactive key upload enables passwordless SSH, identity written, robot restarts
    // and emits CHASSIS_3 DISABLED heartbeat, and --package seeds jars/prev_stable.*.
    MockRobotServer rio = new MockRobotServer(temp.resolve("virgin-rio"), "roborio-2026");
    rio.setSimulateRebootOnRestart(true);
    rio.setReachable(false);
    rio.clearRobotStateFile();
    rio.setRobotJvmRunning(true);
    rio.setHardwareSerial("0x025cddcc");

    RobotTransport bootTransport = new DelegatingRobotTransport(rio);

    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rioOps = new RobotFileOps(bootTransport, lockout, CLOCK, false);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);

    Path cfg = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 60.0);
    String cfgSha = configShaOf(cfg);
    Path stableJar = writeMinimalJar(temp.resolve("stable.jar"), "BOOT_STABLE_JAR");
    Path stableZip =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2027.1.0", "roborio-2026", "STABLE", "abc1234", false, cfgSha, "boris"),
            stableJar,
            cfg);

    AtomicInteger interactiveInstalls = new AtomicInteger(0);
    RobotBootstrapper.LocalKeyInstaller stubKeyInstaller =
        new RobotBootstrapper.LocalKeyInstaller() {
          @Override
          public String ensureLocalEd25519PublicKey(Path privateKeyPath) throws IOException {
            Files.createDirectories(privateKeyPath.getParent());
            Files.writeString(
                Path.of(privateKeyPath.toString() + ".pub"),
                testPubKey + "\n",
                StandardCharsets.UTF_8);
            return testPubKey;
          }

          @Override
          public void installKeyInteractively(
              String host, String user, String remoteHomeDir, String publicKeyLine)
              throws IOException {
            interactiveInstalls.incrementAndGet();
            Path authKeys = rio.rootDir().resolve(".ssh/authorized_keys");
            Files.createDirectories(authKeys.getParent());
            Files.writeString(authKeys, publicKeyLine + "\n", StandardCharsets.UTF_8);
            rio.setReachable(true);
          }
        };

    Path localKey = temp.resolve("client-ssh/id_ed25519");
    RobotBootstrapper bootstrapper = new RobotBootstrapper(stubKeyInstaller, 2_000L, 25L);
    // Bootstrap refuses before installing a key when passwordless SSH is absent.
    boolean refusedBeforeKey = false;
    try {
      bootstrapper.bootstrap("chassis_3", rioOps, deployer, localKey, false, stableZip, false);
    } catch (RobotBootstrapper.SshAccessRequiredException expected) {
      refusedBeforeKey = true;
    }
    assertTrue(refusedBeforeKey, "Bootstrap requires separate mentor SSH prerequisite first");
    assertEquals(0, interactiveInstalls.get(), "Zero interactive key installs during bootstrap");
    assertTrue(
        !Files.exists(rio.rootDir().resolve(".ssh/authorized_keys")),
        "authorized_keys untouched when bootstrap refuses");

    // Separate mentor prerequisite installs and verifies SSH access without writing identity/code.
    assertTrue(
        bootstrapper.installSshAccessPrerequisite(rioOps, localKey, null),
        "Mentor prerequisite used interactive install");
    assertEquals(1, interactiveInstalls.get(), "Interactive install invoked once");
    assertTrue(
        !Files.exists(rio.rootDir().resolve("robot-identity.txt")),
        "Mentor prerequisite leaves robot-identity.txt untouched");

    RobotSetupStateStore bootStore = new RobotSetupStateStore(temp.resolve("boot-state"), CLOCK);
    bootStore.recordMentorHardwareClearance(
        "CHASSIS_3", "025CDDCC", true, "Test clearance", "mentor");
    RobotSetupStateStore.SetupGuardPolicy commissioningPolicy =
        RobotSetupStateStore.SetupGuardPolicy.strict(bootStore, true, true, false);
    RobotSetupStateStore.SetupGuardPolicy approvedPolicy =
        RobotSetupStateStore.SetupGuardPolicy.strict(bootStore, true, false, false);
    RobotBootstrapper.BootstrapResult first =
        bootstrapper.bootstrap(
            "chassis_3",
            rioOps,
            deployer,
            localKey,
            false,
            stableZip,
            false,
            RobotSetupStateStore.SetupMode.FULL_STABLE,
            false,
            "025CDDCC",
            null,
            null,
            null,
            commissioningPolicy);

    assertEquals("CHASSIS_3", first.robotId(), "Bootstrap normalized robotId");
    assertTrue(first.sshKeyInstalled(), "SSH key installed");
    assertTrue(!first.usedInteractiveKeyInstall(), "Bootstrap never runs interactive key install");
    assertEquals(1, interactiveInstalls.get(), "Interactive install still invoked once");
    assertTrue(first.heartbeatConfirmed(), "Matching CHASSIS_3 DISABLED heartbeat confirmed");
    assertEquals("025CDDCC", first.hardwareSerial(), "Hardware serial normalized without 0x");
    assertEquals(
        "CHASSIS_3\n",
        Files.readString(rio.rootDir().resolve("robot-identity.txt"), StandardCharsets.UTF_8),
        "robot-identity.txt written");
    assertTrue(first.seededStableStamp() != null, "Seeded STABLE package stamp returned");
    assertTrue(first.status().hasPrevStable(), "prev_stable.jar seeded");
    assertEquals(
        "BOOT_STABLE_JAR",
        readJarMarker(rio.rootDir().resolve("jars/prev_stable.jar")),
        "prev_stable.jar matches seeded STABLE package");

    // Re-running bootstrap once passwordless SSH is working skips interactive fallback and dedupes
    // authorized_keys cleanly.
    RobotBootstrapper.BootstrapResult second =
        bootstrapper.bootstrap(
            "CHASSIS_3",
            rioOps,
            deployer,
            localKey,
            false,
            null,
            false,
            RobotSetupStateStore.SetupMode.IDENTITY_ONLY,
            false,
            "025CDDCC",
            null,
            null,
            null,
            approvedPolicy);
    assertTrue(!second.usedInteractiveKeyInstall(), "Second run uses passwordless SSH directly");
    assertEquals(1, interactiveInstalls.get(), "Interactive install not called again");
    assertEquals(
        testPubKey + "\n", rio.authorizedKeysText(), "authorized_keys remains deduplicated");

    // Safety lockout: bootstrap refuses to mutate an ENABLED or FMS-attached controller.
    rio.setRobotStateFile(true, false, "CHASSIS_3");
    int restartsBeforeLockout = rio.restartCount();
    assertThrowsLockout(
        () -> bootstrapper.bootstrap("FUEL", rioOps, deployer, localKey, true, null, false),
        "Bootstrap must refuse ENABLED controller");
    assertEquals(restartsBeforeLockout, rio.restartCount(), "No restart on ENABLED lockout");
    assertEquals(
        "CHASSIS_3\n",
        Files.readString(rio.rootDir().resolve("robot-identity.txt"), StandardCharsets.UTF_8),
        "robot-identity.txt untouched on ENABLED lockout");

    lockout.updateState(false, false, CLOCK.getAsLong());
    rio.setRobotStateFile(false, true, "CHASSIS_3");
    assertThrowsLockout(
        () -> bootstrapper.bootstrap("FUEL", rioOps, deployer, localKey, true, null, false),
        "Bootstrap must refuse FMS-attached controller");
  }

  private static void testUt01PackageDropAfterCsvPushWarnsClearsStateAndRepushesConfigs()
      throws Exception {
    Path temp = createTempDir("fluxtray-ut01-");
    Path hubDir = temp.resolve("hub");
    Path codeDir = hubDir.resolve("code");
    Path configsDrop = codeDir.resolve("configs");
    Path logsDir = hubDir.resolve("logs");
    Path dsDir = temp.resolve("ds");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(codeDir);
    Files.createDirectories(logsDir);
    Files.createDirectories(dsDir);
    Files.createDirectories(stateDir);

    String baseParams =
        "key,DEFAULT,CHASSIS_3\n"
            + "controllerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
            + "loopPeriodMs,20,20\n"
            + "swerveCanBus,Drivetrain,Drivetrain\n"
            + "mechCanBus,Mech,rio\n"
            + "auxCanBus,rio,rio\n"
            + "maxLinearSpeedMps,4.5,\n"
            + "maxAngularSpeedRadPerSec,4.71,\n"
            + "driveStatorLimitAmps,60.0,\n"
            + "driveSupplyLimitAmps,40.0,\n"
            + "driveSlipCurrentAmps,60.0,\n"
            + "rotationSensitivity,1.00,\n"
            + "pigeonId,20,12\n"
            + "trackWidthMeters,0.56515,0.6812788\n"
            + "wheelBaseMeters,0.56515,0.4780788\n"
            + "wheelRadiusMeters,0.0508,0.0508\n"
            + "driveGearRatio,6.394736842105262,6.394736842105262\n"
            + "turnGearRatio,12.1,12.1\n";
    String pushedParams =
        baseParams.replace("rotationSensitivity,1.00,", "rotationSensitivity,0.90,");
    String swerve =
        "robot,corner,driveMotorId,turnMotorId,cancoderId,encoderOffsetRot,invertDrive,invertTurn\n"
            + "CHASSIS_3,FL,5,4,3,0.12,false,false\n"
            + "CHASSIS_3,FR,2,1,0,-0.29,true,false\n"
            + "CHASSIS_3,BL,11,10,9,0.02,false,false\n"
            + "CHASSIS_3,BR,8,7,6,0.47,true,false\n";
    String mechs =
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + "CHASSIS_3,SwerveDriveFL,5,Drivetrain,60.0,40.0,60.0,NONE,0.90,0.0,0.0,0.14,0.79,0.10,0.0,-10000.0,10000.0,-1,false,false,6.3947\n";

    Path pkgCfg = temp.resolve("pkg-cfg");
    Files.createDirectories(pkgCfg);
    Files.writeString(pkgCfg.resolve("parameters.csv"), baseParams, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("swerve_modules.csv"), swerve, StandardCharsets.UTF_8);
    Files.writeString(pkgCfg.resolve("mechanisms.csv"), mechs, StandardCharsets.UTF_8);
    String pkgCfgSha = configShaOf(pkgCfg);

    Path jarV1 = writeMinimalJar(temp.resolve("v1.jar"), "UT01_V1");
    Path jarV2 = writeMinimalJar(temp.resolve("v2.jar"), "UT01_V2");
    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "11111111", false, pkgCfgSha, "local"),
            jarV1,
            pkgCfg);
    Files.setLastModifiedTime(pkgV1, FileTime.fromMillis(1_766_000_000_000L));

    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setSimulateRebootOnRestart(true);
    rioServer.setRobotIdentityFile("CHASSIS_3");
    rioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK);
    MultiMicAudioRecorder audio = new MultiMicAudioRecorder(fmt -> null, CLOCK);
    RunPullPipeline pipeline =
        new RunPullPipeline(hubDir, stateDir, lockout, audio, CLOCK, ZoneId.systemDefault(), null);
    PackageDeployer deployer = new PackageDeployer(lockout, "ct-laptop", CLOCK);
    List<String> toasts = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            deployer,
            pipeline,
            lockout,
            (lvl, title, msg) -> toasts.add(lvl + "|" + title + "|" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);

    long t = 1_766_000_010_000L;
    watcher.pollOnce(t);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        watcher.pollOnce(t + 1_000L).action(),
        "Initial package v1 deploys");

    Files.createDirectories(configsDrop);
    Files.writeString(configsDrop.resolve("parameters.csv"), pushedParams, StandardCharsets.UTF_8);
    Files.writeString(configsDrop.resolve("swerve_modules.csv"), swerve, StandardCharsets.UTF_8);
    Files.writeString(configsDrop.resolve("mechanisms.csv"), mechs, StandardCharsets.UTF_8);
    watcher.pollOnce(t + 2_000L);
    assertEquals(
        ActionType.PUSHED_CONFIGS,
        watcher.pollOnce(t + 3_000L).action(),
        "code/configs/ CSV drop pushes rotationSensitivity=0.90");
    assertTrue(
        rio.readRemoteText("deploy/configs/parameters.csv").contains("rotationSensitivity,0.90,"),
        "Robot must hold pushed 0.90 before v2 drop");
    String stateBeforeV2 = Files.readString(watcher.stateFile(), StandardCharsets.UTF_8);
    assertTrue(
        stateBeforeV2.contains("robotCfg.CHASSIS_3")
            && stateBeforeV2.contains("robotActiveCfg.CHASSIS_3"),
        "State file must record applied config before v2: " + stateBeforeV2);

    Path pkgV2 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2", "roborio-2026", "STABLE", "22222222", false, pkgCfgSha, "local"),
            jarV2,
            pkgCfg);
    Files.setLastModifiedTime(pkgV2, FileTime.fromMillis(1_766_000_005_000L));

    watcher.pollOnce(t + 4_000L);
    PollOutcome v2Outcome = watcher.pollOnce(t + 5_000L);
    assertEquals(ActionType.DEPLOYED_PACKAGE, v2Outcome.action(), "Newer package v2 deploys");
    String stateRightAfterV2 = Files.readString(watcher.stateFile(), StandardCharsets.UTF_8);
    assertTrue(
        !stateRightAfterV2.contains("robotCfg.CHASSIS_3")
            && !stateRightAfterV2.contains("robotActiveCfg.CHASSIS_3"),
        "Package deploy must clear applied config state for CHASSIS_3: " + stateRightAfterV2);

    boolean repushed = false;
    for (int i = 0; i < 4; i++) {
      PollOutcome out = watcher.pollOnce(t + (6 + i) * 1_000L);
      if (out.action() == ActionType.PUSHED_CONFIGS) {
        repushed = true;
      }
    }
    assertTrue(repushed, "DriveWatcher must re-push active code/configs/ after package v2 deploy");
    assertTrue(
        rio.readRemoteText("deploy/configs/parameters.csv").contains("rotationSensitivity,0.90,"),
        "Final live robot parameters.csv must match Drive code/configs/ (0.90)");
    assertTrue(
        rio.readRemoteText("jars/prev_stable_deploy/configs/parameters.csv")
            .contains("rotationSensitivity,0.90,"),
        "Locked prev_stable_deploy parameters.csv must also match re-pushed 0.90");

    List<String> warnToasts = toasts.stream().filter(s -> s.startsWith("WARN|")).toList();
    assertEquals(1, warnToasts.size(), "Expected exactly one WARN toast, got: " + toasts);
    String warnBody = warnToasts.get(0).split("\\|", 3)[2];
    assertTrue(
        warnBody.contains("parameters.csv")
            && warnBody.length() <= 255
            && warnBody.indexOf("parameters.csv") < 80,
        "WARN toast must fit Win32 255-char limit and name parameters.csv up front: " + warnBody);
    assertTrue(
        toasts.stream().noneMatch(s -> s.startsWith("INFO|") && s.contains("STABLE_v2")),
        "v2 deploy with CSV diff must not emit a green INFO toast: " + toasts);

    // Matching-CSV package v3 must not warn, clear applied config state, or trigger a re-push.
    Path jarV3 = writeMinimalJar(temp.resolve("v3.jar"), "UT01_V3");
    Path pkgV3 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v3_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v3",
                "roborio-2026",
                "STABLE",
                "33333333",
                false,
                configShaOf(configsDrop),
                "local"),
            jarV3,
            configsDrop);
    Files.setLastModifiedTime(pkgV3, FileTime.fromMillis(1_766_000_010_000L));
    watcher.pollOnce(t + 10_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        watcher.pollOnce(t + 11_000L).action(),
        "Matching-CSV package v3 deploys");
    assertEquals(
        1L,
        toasts.stream().filter(s -> s.startsWith("WARN|")).count(),
        "Matching-CSV package v3 must not emit a WARN toast: " + toasts);
    assertTrue(
        Files.readString(watcher.stateFile(), StandardCharsets.UTF_8)
            .contains("robotCfg.CHASSIS_3"),
        "Matching-CSV package v3 must preserve applied config state");
    for (int i = 0; i < 3; i++) {
      assertTrue(
          watcher.pollOnce(t + (12 + i) * 1_000L).action() != ActionType.PUSHED_CONFIGS,
          "Matching-CSV package v3 must not trigger redundant config re-push");
    }

    // Post-swap failure (snapshot fails after deploy/ is replaced) must still emit WARN and
    // persist cleared applied-config state so deleting pkgV4 + restarting tray re-pushes CSVs.
    AtomicBoolean failSnapshot = new AtomicBoolean(true);
    RobotTransport flakyTransport =
        new DelegatingRobotTransport(rioServer) {
          @Override
          public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout)
              throws IOException {
            if (failSnapshot.get()
                && remoteCommand != null
                && remoteCommand.contains("cp -r ")
                && remoteCommand.contains("jars/prev_stable_deploy")) {
              return new ExecResult(0, "", "");
            }
            return super.exec(remoteCommand, stdin, timeout);
          }
        };
    RobotFileOps flakyRio = new RobotFileOps(flakyTransport, lockout, CLOCK, false);
    List<String> failToasts = new CopyOnWriteArrayList<>();
    DriveWatcher failWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            flakyRio,
            new PackageDeployer(lockout, "ct-laptop", CLOCK),
            pipeline,
            lockout,
            (lvl, title, msg) -> failToasts.add(lvl + "|" + title + "|" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    failWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    Path jarV4 = writeMinimalJar(temp.resolve("v4.jar"), "UT01_V4");
    Path pkgV4 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("STABLE_v4_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v4", "roborio-2026", "STABLE", "44444444", false, pkgCfgSha, "local"),
            jarV4,
            pkgCfg);
    Files.setLastModifiedTime(pkgV4, FileTime.fromMillis(1_766_000_015_000L));
    failWatcher.pollOnce(t + 20_000L);
    assertEquals(
        ActionType.NONE,
        failWatcher.pollOnce(t + 21_000L).action(),
        "Post-swap snapshot failure must back off");
    String stateAfterFail = Files.readString(failWatcher.stateFile(), StandardCharsets.UTF_8);
    assertTrue(
        !stateAfterFail.contains("robotCfg.CHASSIS_3")
            && !stateAfterFail.contains("robotActiveCfg.CHASSIS_3"),
        "Post-swap failure must persist cleared applied config state: " + stateAfterFail);
    assertTrue(
        failToasts.stream().anyMatch(s -> s.startsWith("WARN|") && s.contains("parameters.csv")),
        "Post-swap failure must still emit WARN naming parameters.csv: " + failToasts);

    Files.delete(pkgV4);
    failSnapshot.set(false);
    List<String> restartToasts = new CopyOnWriteArrayList<>();
    DriveWatcher restartedWatcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            dsDir,
            rio,
            new PackageDeployer(lockout, "ct-laptop", CLOCK),
            pipeline,
            lockout,
            (lvl, title, msg) -> restartToasts.add(lvl + "|" + title + "|" + msg),
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    restartedWatcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    boolean repushedAfterRestart = false;
    for (int i = 0; i < 4; i++) {
      if (restartedWatcher.pollOnce(t + (25 + i) * 1_000L).action() == ActionType.PUSHED_CONFIGS) {
        repushedAfterRestart = true;
      }
    }
    assertTrue(
        repushedAfterRestart
            && rio.readRemoteText("deploy/configs/parameters.csv")
                .contains("rotationSensitivity,0.90,"),
        "Fresh DriveWatcher must re-push 0.90 after failed post-swap pkgV4 is removed");

    // When code/configs/ has no CSVs (hasConfigs=false), WARN must not promise a re-push.
    deleteCsvsInDir(configsDrop);
    Path jarV5 = writeMinimalJar(temp.resolve("v5.jar"), "UT01_V5");
    Path pkgV5 =
        PackageDeployer.createFluxPkgZip(
            codeDir.resolve("EXPERIMENTAL_v5_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "EXPERIMENTAL_v5",
                "roborio-2026",
                "EXPERIMENTAL",
                "55555555",
                true,
                pkgCfgSha,
                "local"),
            jarV5,
            pkgCfg);
    Files.setLastModifiedTime(pkgV5, FileTime.fromMillis(1_766_000_020_000L));
    restartedWatcher.pollOnce(t + 30_000L);
    assertEquals(
        ActionType.DEPLOYED_PACKAGE,
        restartedWatcher.pollOnce(t + 31_000L).action(),
        "EXPERIMENTAL v5 deploys with empty code/configs/");
    List<String> v5Warns = restartToasts.stream().filter(s -> s.startsWith("WARN|")).toList();
    assertTrue(
        v5Warns.size() == 1
            && v5Warns.get(0).contains("parameters.csv")
            && v5Warns.get(0).contains("Commit live CSVs")
            && !v5Warns.get(0).contains("re-pushes"),
        "hasConfigs=false WARN must not promise re-push: " + restartToasts);
  }

  private static void testUt07RejectsUnknownAndContradictingRobotIdentitiesBeforeSsh()
      throws Exception {
    Path temp = createTempDir("fluxtray-ut07-");
    for (String valid : FluxContracts.KNOWN_ROBOT_IDS) {
      assertEquals(
          valid,
          RobotBootstrapper.normalizeAndValidateRobotId(" " + valid.toLowerCase(Locale.ROOT) + " "),
          "Known robot ID must normalize: " + valid);
    }
    for (String bad : List.of("BOGUS", "CHASSIS_4", "FEUL", "DEFAULT", "COMP", "PRACTICE")) {
      boolean threw = false;
      try {
        RobotBootstrapper.normalizeAndValidateRobotId(bad);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      assertTrue(threw, "normalizeAndValidateRobotId must throw for: " + bad);
    }

    AtomicInteger transportCalls = new AtomicInteger();
    RobotTransport countingTransport =
        (RobotTransport)
            Proxy.newProxyInstance(
                RobotTransport.class.getClassLoader(),
                new Class<?>[] {RobotTransport.class},
                (proxy, method, args) -> {
                  if ("abortActiveOperations".equals(method.getName())) {
                    return null;
                  }
                  transportCalls.incrementAndGet();
                  throw new AssertionError(
                      "SSH transport must not be called for invalid robot ID: " + method.getName());
                });
    RobotSafetyLockout lockout = new RobotSafetyLockout();
    RobotFileOps noSshOps = new RobotFileOps(countingTransport, lockout, CLOCK, false);
    AtomicInteger keyCalls = new AtomicInteger();
    RobotBootstrapper bootstrapper =
        new RobotBootstrapper(
            new RobotBootstrapper.LocalKeyInstaller() {
              @Override
              public String ensureLocalEd25519PublicKey(Path privateKeyPath) {
                keyCalls.incrementAndGet();
                throw new AssertionError("Key installer must not run for invalid robot ID");
              }

              @Override
              public void installKeyInteractively(
                  String host, String user, String remoteHomeDir, String publicKeyLine) {
                keyCalls.incrementAndGet();
                throw new AssertionError("Interactive SSH must not run for invalid robot ID");
              }
            },
            50L,
            10L);
    boolean bootRejected = false;
    try {
      bootstrapper.bootstrap(
          "BOGUS", noSshOps, null, temp.resolve("id_ed25519"), false, null, false);
    } catch (IllegalArgumentException expected) {
      bootRejected = true;
    }
    assertTrue(bootRejected, "bootstrap(BOGUS) must throw before any keygen or SSH");
    assertEquals(0, keyCalls.get(), "Zero keygen calls on BOGUS");
    assertEquals(0, transportCalls.get(), "Zero SSH calls on BOGUS bootstrap");

    Path cfgDir = createSampleFluxFigConfigs(temp.resolve("cfg"), "Drivetrain", 50.0);
    ConfigSwitcher switcher = new ConfigSwitcher(lockout);
    for (String badProfile :
        List.of("BOGUS", "CHASSIS_4", "FEUL:snappy", "FUEL:", "FUEL:bad\nline", "FUEL:bad\rline")) {
      boolean pushRejected = false;
      try {
        switcher.pushFluxFigConfigs(cfgDir, badProfile, FluxFig.Mode.PRODUCTION, noSshOps);
      } catch (IllegalArgumentException expected) {
        pushRejected = true;
      }
      assertTrue(pushRejected, "pushFluxFigConfigs must reject before SSH: " + badProfile);

      boolean modeRejected = false;
      try {
        switcher.switchActiveMode(badProfile, FluxFig.Mode.TUNING, null, noSshOps);
      } catch (IllegalArgumentException expected) {
        modeRejected = true;
      }
      assertTrue(modeRejected, "switchActiveMode must reject before SSH: " + badProfile);
    }
    assertEquals(0, transportCalls.get(), "Zero SSH calls on invalid explicit profile");

    // Unknown token in robot-identity.txt (even with allowMissingHeartbeat=true) fails closed.
    MockRobotServer rioServer = new MockRobotServer(temp.resolve("rio"), "roborio-2026");
    rioServer.setRobotIdentityFile("CHASSIS_4");
    rioServer.setRobotStateFile(false, false, "CHASSIS_3");
    RobotFileOps rio = rioServer.fileOps(lockout, CLOCK, true);
    assertEquals(
        RobotFileOps.UNKNOWN_ROBOT_IDENTITY, rio.detectRobotIdentity(), "CHASSIS_4 unknown");
    assertThrowsIllegalState(
        () -> switcher.pushFluxFigConfigs(cfgDir, null, FluxFig.Mode.PRODUCTION, rio),
        "CHASSIS_4 in robot-identity.txt must block config push");

    // Contradicting robot-identity.txt (CORAL) vs heartbeat (CHASSIS_3) fails closed.
    rioServer.setRobotIdentityFile("CORAL");
    rioServer.setRobotStateFile(false, false, "CHASSIS_3");
    assertEquals(
        RobotFileOps.UNKNOWN_ROBOT_IDENTITY,
        rio.detectRobotIdentity(),
        "Contradicting file/heartbeat must return unknown");
    assertThrowsIllegalState(
        () -> switcher.pushFluxFigConfigs(cfgDir, null, FluxFig.Mode.PRODUCTION, rio),
        "CORAL file vs CHASSIS_3 heartbeat must block config push");

    // DriveWatcher must refuse to push and emit an ERROR toast without falling back to BOOTSTRAP.
    Path hub = temp.resolve("hub");
    Path codeDir = hub.resolve("code");
    Path drop = codeDir.resolve("configs");
    createSampleFluxFigConfigs(drop, "Drivetrain", 50.0);
    Path logsDir = hub.resolve("logs");
    Path stateDir = temp.resolve("state");
    Files.createDirectories(logsDir);
    Files.createDirectories(stateDir);
    List<String> errors = new CopyOnWriteArrayList<>();
    DriveWatcher watcher =
        new DriveWatcher(
            codeDir,
            logsDir,
            temp.resolve("ds"),
            rio,
            new PackageDeployer(lockout, "ct-laptop", CLOCK),
            new RunPullPipeline(
                hub,
                stateDir,
                lockout,
                new MultiMicAudioRecorder(fmt -> null, CLOCK),
                CLOCK,
                ZoneId.systemDefault(),
                null),
            lockout,
            (lvl, title, msg) -> {
              if ("ERROR".equalsIgnoreCase(lvl)) {
                errors.add(title + "|" + msg);
              }
            },
            stateDir,
            DriveWatcher.DEFAULT_EMPTY_CODE_ROLLBACK_DELAY_MS,
            null);
    watcher.setApplyMode(DriveWatcher.ApplyMode.SUPERVISED_AUTO);
    watcher.pollOnce(1_766_000_000_000L);
    assertEquals(
        ActionType.NONE,
        watcher.pollOnce(1_766_000_001_000L).action(),
        "DriveWatcher must not push on identity mismatch");
    assertTrue(
        errors.size() == 1
            && errors.get(0).contains("CORAL")
            && errors.get(0).contains("CHASSIS_3"),
        "Expected one mismatch ERROR toast naming CORAL and CHASSIS_3, got: " + errors);
    assertTrue(
        !rio.remoteFileExists("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE),
        "active-profile.txt must not be written on mismatch");

    // Matching overlay succeeds and normalizes base; contradicting explicit profile is rejected.
    rioServer.setRobotIdentityFile("FUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");
    assertEquals(
        "FUEL:snappy",
        rio.resolveIdentifiedProfileOrThrow(" fuel:snappy "),
        "Matching overlay base normalizes to FUEL:snappy");
    assertThrowsIllegalState(
        () -> switcher.pushFluxFigConfigs(cfgDir, "CORAL:snappy", FluxFig.Mode.PRODUCTION, rio),
        "Explicit CORAL:snappy must be rejected on FUEL robot");

    // Multi-line and literal UNKNOWN robot-identity.txt fail closed (matching RobotIdentity).
    for (String badFile : List.of("CHASSIS_3\nCORAL", "UNKNOWN")) {
      rioServer.setRobotIdentityFile(badFile);
      rioServer.setRobotStateFile(false, false, "UNKNOWN");
      RobotFileOps.IdentityResolution badRes = rio.inspectRobotIdentity();
      assertTrue(
          !badRes.error().isEmpty() && RobotFileOps.UNKNOWN_ROBOT_IDENTITY.equals(badRes.robotId()),
          "Invalid robot-identity.txt must be rejected: " + badFile);
      assertThrowsIllegalState(
          () -> switcher.pushFluxFigConfigs(cfgDir, null, FluxFig.Mode.PRODUCTION, rio),
          "Invalid robot-identity.txt must block push: " + badFile);
    }

    // UTF-8 BOM on a valid identity file is tolerated, and switchActiveMode(null) upgrades a
    // legacy/bootstrap DEFAULT directive to the verified robot identity.
    rioServer.setRobotIdentityFile("\uFEFFFUEL");
    rioServer.setRobotStateFile(false, false, "FUEL");
    assertEquals("FUEL", rio.detectRobotIdentity(), "UTF-8 BOM on FUEL tag must resolve to FUEL");
    rio.writeRemoteText(
        "deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE,
        FluxFig.formatActiveProfileDirective(
            "DEFAULT", FluxFig.Mode.PRODUCTION, configShaOf(cfgDir), "STABLE", "STABLE"));
    FluxFig.ActiveProfileDirective upgraded =
        switcher.switchActiveMode(null, FluxFig.Mode.TUNING, null, rio);
    assertEquals("FUEL", upgraded.profile(), "DEFAULT directive upgrades to verified FUEL");

    // promoteRemoteTuningSnapshot rejects unknown, DEFAULT, or contradicting snapshot profiles
    // before mutating hubConfigsDir or remote active-profile.txt.
    Path promoteHub = createSampleFluxFigConfigs(temp.resolve("promote-hub"), "Drivetrain", 50.0);
    String paramsBefore =
        Files.readString(promoteHub.resolve("parameters.csv"), StandardCharsets.UTF_8);
    FluxFig snapFig = new FluxFig(promoteHub);
    snapFig.setActiveProfile("FUEL");
    String validSnap = snapFig.getEffectiveSnapshot();
    for (String badSnapProfile : List.of("BOGUS", "DEFAULT", "CORAL")) {
      String tampered =
          validSnap.replaceFirst("(?m)^# ActiveProfile:.*$", "# ActiveProfile: " + badSnapProfile);
      assertTrue(!tampered.equals(validSnap), "Snapshot header must be replaced");
      rio.writeRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH, tampered);
      boolean rejected = false;
      try {
        switcher.promoteRemoteTuningSnapshot(promoteHub, "mentor", "bad profile", rio);
      } catch (IllegalArgumentException | IllegalStateException expected) {
        rejected = true;
      }
      assertTrue(rejected, "promoteRemoteTuningSnapshot must reject profile: " + badSnapProfile);
      assertTrue(
          !Files.exists(promoteHub.resolve("releases.csv")),
          "Rejected snapshot must not write releases.csv for " + badSnapProfile);
      assertEquals(
          paramsBefore,
          Files.readString(promoteHub.resolve("parameters.csv"), StandardCharsets.UTF_8),
          "Rejected snapshot must not mutate parameters.csv for " + badSnapProfile);
    }
  }

  private static void testUt06InterruptRecoveryUt09BuildBatAndSc12DefaultLoop() throws Exception {
    Path temp = createTempDir("fluxtray-ut06-ut09-sc12-");
    Path cfgV0 = createSampleFluxFigConfigs(temp.resolve("cfg-v0"), "Drivetrain", 40.0);
    Path cfgV1 = createSampleFluxFigConfigs(temp.resolve("cfg-v1"), "Drivetrain", 45.0);
    Path cfgV1b = createSampleFluxFigConfigs(temp.resolve("cfg-v1b"), "Drivetrain", 50.0);
    Path cfgV2 = createSampleFluxFigConfigs(temp.resolve("cfg-v2"), "Drivetrain", 55.0);
    Path jarV0 = writeMinimalJar(temp.resolve("v0.jar"), "JAR_V0");
    Path jarV1 = writeMinimalJar(temp.resolve("v1.jar"), "JAR_V1");
    Path jarV2 = writeMinimalJar(temp.resolve("v2.jar"), "JAR_V2");
    Path pkgV0 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v0_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v0", "roborio-2026", "STABLE", "a0000000", false, configShaOf(cfgV0), "a"),
            jarV0,
            cfgV0);
    Path pkgV1 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v1_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v1", "roborio-2026", "STABLE", "11111111", false, configShaOf(cfgV1), "a"),
            jarV1,
            cfgV1);
    Path pkgV2 =
        PackageDeployer.createFluxPkgZip(
            temp.resolve("STABLE_v2_roborio-2026_fluxpkg.zip"),
            new PackageManifest(
                "STABLE_v2", "roborio-2026", "STABLE", "22222222", false, configShaOf(cfgV2), "a"),
            jarV2,
            cfgV2);

    // Cut permanently at every transport op so even in-flight rollback fails before retry.
    MockRobotServer cleanServer = new MockRobotServer(temp.resolve("clean"), "roborio-2026");
    cleanServer.setSimulateRebootOnRestart(true);
    cleanServer.setRobotIdentityFile("FUEL");
    RobotSafetyLockout cleanLockout = new RobotSafetyLockout();
    RobotFileOps cleanOps = cleanServer.fileOps(cleanLockout, CLOCK);
    new PackageDeployer(cleanLockout, "a", CLOCK).deployPackage(pkgV1, cleanOps, true);
    AtomicInteger cleanCount = new AtomicInteger(0);
    RobotTransport countingTransport =
        new DelegatingRobotTransport(cleanServer) {
          @Override
          public ExecResult exec(String c, byte[] s, Duration t) throws IOException {
            cleanCount.incrementAndGet();
            return super.exec(c, s, t);
          }

          @Override
          public ExecResult put(Path l, String r, String p, Duration t) throws IOException {
            cleanCount.incrementAndGet();
            return super.put(l, r, p, t);
          }

          @Override
          public ExecResult get(String r, Path l, String p, Duration t) throws IOException {
            cleanCount.incrementAndGet();
            return super.get(r, l, p, t);
          }
        };
    new PackageDeployer(cleanLockout, "a", CLOCK)
        .deployPackage(
            pkgV2, new RobotFileOps(countingTransport, cleanLockout, CLOCK, false), true);
    int totalOps = cleanCount.get();
    String expectedActiveJar = "JAR_V2";
    String expectedPrev1Params =
        Files.readString(
            cleanServer.rootDir().resolve("jars/prev_1_deploy/configs/parameters.csv"),
            StandardCharsets.UTF_8);
    String expectedActiveParams =
        Files.readString(
            cleanServer.rootDir().resolve("deploy/configs/parameters.csv"), StandardCharsets.UTF_8);
    String expectedPrev1Mech =
        Files.readString(
            cleanServer.rootDir().resolve("jars/prev_1_deploy/configs/mechanisms.csv"),
            StandardCharsets.UTF_8);
    String expectedActiveMech =
        Files.readString(
            cleanServer.rootDir().resolve("deploy/configs/mechanisms.csv"), StandardCharsets.UTF_8);
    assertTrue(!expectedPrev1Mech.equals(expectedActiveMech), "V1 and V2 mechanisms.csv differ");
    assertTrue(totalOps >= 20, "Expected realistic deploy op count (got " + totalOps + ")");

    for (int cutAt = 1; cutAt <= totalOps; cutAt++) {
      MockRobotServer cutServer = new MockRobotServer(temp.resolve("cut-" + cutAt), "roborio-2026");
      cutServer.setSimulateRebootOnRestart(true);
      cutServer.setRobotIdentityFile("FUEL");
      RobotSafetyLockout lockout = new RobotSafetyLockout();
      RobotFileOps healthyOps = cutServer.fileOps(lockout, CLOCK);
      new PackageDeployer(lockout, "a", CLOCK).deployPackage(pkgV1, healthyOps, true);

      final int limit = cutAt;
      AtomicInteger seen = new AtomicInteger(0);
      RobotTransport cutTransport =
          new DelegatingRobotTransport(cutServer) {
            private void checkCut() throws IOException {
              if (seen.incrementAndGet() >= limit) {
                throw new IOException("Simulated power cut at op " + limit);
              }
            }

            @Override
            public ExecResult exec(String c, byte[] s, Duration t) throws IOException {
              checkCut();
              return super.exec(c, s, t);
            }

            @Override
            public ExecResult put(Path l, String r, String p, Duration t) throws IOException {
              checkCut();
              return super.put(l, r, p, t);
            }

            @Override
            public ExecResult get(String r, Path l, String p, Duration t) throws IOException {
              checkCut();
              return super.get(r, l, p, t);
            }
          };
      boolean cutThrew = false;
      try {
        PackageDeployer cutDeployer = new PackageDeployer(lockout, "a", CLOCK);
        cutDeployer.setStablePromoteVerifyTiming(150L, 10L);
        cutDeployer.deployPackage(
            pkgV2, new RobotFileOps(cutTransport, lockout, CLOCK, false), true);
      } catch (IOException expected) {
        cutThrew = true;
      }
      assertTrue(cutThrew, "Cut at op " + cutAt + " must throw");

      new PackageDeployer(lockout, "a", CLOCK).deployPackage(pkgV2, healthyOps, true);
      assertEquals(
          expectedActiveJar,
          readJarMarker(cutServer.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Cut " + cutAt + ": active JAR is V2");
      assertEquals(
          expectedActiveParams,
          Files.readString(
              cutServer.rootDir().resolve("deploy/configs/parameters.csv"), StandardCharsets.UTF_8),
          "Cut " + cutAt + ": active deploy params match clean deploy");
      assertEquals(
          expectedActiveMech,
          Files.readString(
              cutServer.rootDir().resolve("deploy/configs/mechanisms.csv"), StandardCharsets.UTF_8),
          "Cut " + cutAt + ": active deploy mechanisms.csv is V2");
      assertEquals(
          "JAR_V1",
          readJarMarker(cutServer.rootDir().resolve("jars/prev_1.jar")),
          "Cut " + cutAt + ": prev_1.jar is V1");
      assertEquals(
          expectedPrev1Params,
          Files.readString(
              cutServer.rootDir().resolve("jars/prev_1_deploy/configs/parameters.csv"),
              StandardCharsets.UTF_8),
          "Cut " + cutAt + ": prev_1_deploy matches V1");
      assertEquals(
          expectedPrev1Mech,
          Files.readString(
              cutServer.rootDir().resolve("jars/prev_1_deploy/configs/mechanisms.csv"),
              StandardCharsets.UTF_8),
          "Cut " + cutAt + ": prev_1_deploy mechanisms.csv is V1");
      assertTrue(
          !Files.exists(cutServer.rootDir().resolve("jars/prev_2.jar")),
          "Cut " + cutAt + ": prev_2 must remain absent (no double shift)");
    }

    // Populated-ring cuts across slot-1/slot-2 boundaries must resume without double-shifting V0.
    for (int phase : new int[] {0, 1, 2, 3}) {
      MockRobotServer srv = new MockRobotServer(temp.resolve("pop-" + phase), "roborio-2026");
      srv.setSimulateRebootOnRestart(true);
      srv.setRobotIdentityFile("FUEL");
      RobotSafetyLockout lockout = new RobotSafetyLockout();
      RobotFileOps ops = srv.fileOps(lockout, CLOCK);
      PackageDeployer d = new PackageDeployer(lockout, "a", CLOCK);
      d.deployPackage(pkgV0, ops, true);
      d.deployPackage(pkgV1, ops, true);

      AtomicBoolean armed = new AtomicBoolean(false);
      AtomicBoolean cut = new AtomicBoolean(false);
      RobotTransport flaky =
          new DelegatingRobotTransport(srv) {
            @Override
            public ExecResult exec(String c, byte[] s, Duration t) throws IOException {
              if (armed.get()) {
                if (phase != 2
                    || (c != null
                        && c.contains("prev_1_deploy.fluxtray.tmp")
                        && c.contains("cp -r "))) {
                  cut.set(true);
                }
                if (cut.get()) {
                  throw new IOException("Cut during populated-ring rotation (phase " + phase + ")");
                }
              }
              ExecResult res = super.exec(c, s, t);
              if (c != null) {
                if (phase == 0 && c.contains("prev_2.jar.fluxtray.tmp") && c.contains("cp -f ")) {
                  armed.set(true);
                } else if ((phase == 1 || phase == 2)
                    && c.contains("prev_1.jar.fluxtray.tmp")
                    && c.contains("cp -f ")) {
                  armed.set(true);
                } else if (phase == 3
                    && c.contains("prev_2_deploy.fluxtray.tmp")
                    && c.contains("cp -r ")) {
                  armed.set(true);
                }
              }
              return res;
            }
          };
      boolean threw = false;
      try {
        PackageDeployer popDeployer = new PackageDeployer(lockout, "a", CLOCK);
        popDeployer.setStablePromoteVerifyTiming(150L, 10L);
        popDeployer.deployPackage(pkgV2, new RobotFileOps(flaky, lockout, CLOCK, false), true);
      } catch (IOException expected) {
        threw = true;
      }
      assertTrue(threw, "Populated-ring cut phase " + phase + " must fail");
      new PackageDeployer(lockout, "a", CLOCK).deployPackage(pkgV2, ops, true);
      assertEquals(
          "JAR_V1",
          readJarMarker(srv.rootDir().resolve("jars/prev_1.jar")),
          "Populated phase " + phase + ": prev_1 JAR is V1");
      assertEquals(
          expectedPrev1Mech,
          Files.readString(
              srv.rootDir().resolve("jars/prev_1_deploy/configs/mechanisms.csv"),
              StandardCharsets.UTF_8),
          "Populated phase " + phase + ": prev_1 deploy is V1 (not stale V0)");
      assertEquals(
          "JAR_V0",
          readJarMarker(srv.rootDir().resolve("jars/prev_2.jar")),
          "Populated phase " + phase + ": prev_2 JAR stays V0");
      assertTrue(
          Files.readString(
                  srv.rootDir().resolve("jars/prev_2_deploy/configs/mechanisms.csv"),
                  StandardCharsets.UTF_8)
              .contains(",40.0,"),
          "Populated phase " + phase + ": prev_2 deploy stays V0");
      assertTrue(
          !Files.exists(srv.rootDir().resolve("jars/prev_3.jar")),
          "Populated phase " + phase + ": prev_3 stays absent (no double shift)");
    }

    // Distinct config-only history (same JAR, deploy differs from prev_2) must still rotate.
    MockRobotServer cfgSrv = new MockRobotServer(temp.resolve("cfg-only"), "roborio-2026");
    cfgSrv.setSimulateRebootOnRestart(true);
    cfgSrv.setRobotIdentityFile("FUEL");
    RobotSafetyLockout cfgLockout = new RobotSafetyLockout();
    RobotFileOps cfgOps = cfgSrv.fileOps(cfgLockout, CLOCK);
    PackageDeployer cfgDeployer = new PackageDeployer(cfgLockout, "a", CLOCK);
    cfgDeployer.deployPackage(pkgV0, cfgOps, true);
    cfgDeployer.deployPackage(pkgV1, cfgOps, true);
    new ConfigSwitcher(cfgLockout)
        .pushFluxFigConfigs(cfgV1b, "FUEL", FluxFig.Mode.PRODUCTION, cfgOps);
    String v1bMech =
        Files.readString(
            cfgSrv.rootDir().resolve("deploy/configs/mechanisms.csv"), StandardCharsets.UTF_8);
    assertTrue(v1bMech.contains(",50.0,"), "V1b mechanisms.csv carries 50.0 A");
    cfgDeployer.deployPackage(pkgV2, cfgOps, true);
    assertEquals(
        "JAR_V1",
        readJarMarker(cfgSrv.rootDir().resolve("jars/prev_1.jar")),
        "Config-only history: prev_1 JAR is V1");
    assertEquals(
        v1bMech,
        Files.readString(
            cfgSrv.rootDir().resolve("jars/prev_1_deploy/configs/mechanisms.csv"),
            StandardCharsets.UTF_8),
        "Config-only history: prev_1 deploy holds V1b");
    assertEquals(
        "JAR_V1",
        readJarMarker(cfgSrv.rootDir().resolve("jars/prev_2.jar")),
        "Config-only history: prev_2 preserves V1 JAR");
    assertEquals(
        expectedPrev1Mech,
        Files.readString(
            cfgSrv.rootDir().resolve("jars/prev_2_deploy/configs/mechanisms.csv"),
            StandardCharsets.UTF_8),
        "Config-only history: prev_2 deploy preserves V1");
    assertEquals(
        "JAR_V0",
        readJarMarker(cfgSrv.rootDir().resolve("jars/prev_3.jar")),
        "Config-only history: prev_3 preserves V0 JAR");

    int restartsBefore = cfgSrv.restartCount();
    Files.deleteIfExists(cfgSrv.rootDir().resolve("jars/prev_1_deploy/configs/parameters.csv"));
    for (int mode = 0; mode < 2; mode++) {
      if (mode == 1) {
        PackageDeployer.deleteRecursively(cfgSrv.rootDir().resolve("jars/prev_1_deploy"));
      }
      boolean refused = false;
      try {
        cfgDeployer.rollbackToSlot(1, cfgOps);
      } catch (IOException expected) {
        refused = expected.getMessage() != null && expected.getMessage().contains("parameters.csv");
      }
      assertTrue(refused, "rollbackToSlot must refuse missing parameters.csv (mode " + mode + ")");
      assertEquals(restartsBefore, cfgSrv.restartCount(), "No restart on refused rollback");
      assertEquals(
          "JAR_V2",
          readJarMarker(cfgSrv.rootDir().resolve("Flux-RoboRIO-2027.jar")),
          "Active JAR untouched on refused rollback");
      assertTrue(
          Files.isRegularFile(cfgSrv.rootDir().resolve("deploy/configs/parameters.csv")),
          "Live parameters.csv untouched on refused rollback");
      assertTrue(
          !Files.exists(cfgSrv.rootDir().resolve("jars/rollback_stage.jar")),
          "No rollback stage JAR left behind");
    }

    Path shDir = temp.resolve("sh-manifest/deploy");
    Files.createDirectories(shDir.resolve("sub dir"));
    Files.writeString(shDir.resolve("sub dir/a file.txt"), "hello", StandardCharsets.UTF_8);
    Files.writeString(shDir.resolve("root.csv"), "k,v\n1,2\n", StandardCharsets.UTF_8);
    Path emptyDir = Files.createDirectories(temp.resolve("sh-manifest/empty"));
    if (Files.isExecutable(Path.of("/bin/sh"))) {
      Process proc =
          new ProcessBuilder(
                  "/bin/sh", "-c", RobotFileOps.buildDirectoryManifestCommand(shDir.toString()))
              .start();
      String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(0, proc.waitFor(), "Manifest shell command exits 0");
      assertTrue(
          stdout.contains("  ./root.csv") && stdout.contains("  ./sub dir/a file.txt"),
          "Manifest lists nested files with spaces: " + stdout);
      MockRobotServer paritySrv = new MockRobotServer(temp.resolve("parity"), "roborio-2026");
      Files.createDirectories(paritySrv.rootDir().resolve("deploy/sub dir"));
      Files.writeString(
          paritySrv.rootDir().resolve("deploy/sub dir/a file.txt"),
          "hello",
          StandardCharsets.UTF_8);
      Files.writeString(
          paritySrv.rootDir().resolve("deploy/root.csv"), "k,v\n1,2\n", StandardCharsets.UTF_8);
      RobotFileOps parityOps = paritySrv.fileOps(new RobotSafetyLockout(), CLOCK);
      String mockHash = parityOps.remoteDirectorySha256("deploy");
      RobotTransport shTransport =
          new DelegatingRobotTransport(paritySrv) {
            @Override
            public ExecResult exec(String c, byte[] s, Duration t) {
              return new ExecResult(0, stdout, "");
            }
          };
      String shHash =
          new RobotFileOps(shTransport, new RobotSafetyLockout(), CLOCK, false)
              .remoteDirectorySha256("deploy");
      assertEquals(shHash, mockHash, "MockRobotServer and real /bin/sh directory hashes match");

      Process emptyProc =
          new ProcessBuilder(
                  "/bin/sh", "-c", RobotFileOps.buildDirectoryManifestCommand(emptyDir.toString()))
              .start();
      String emptyOut =
          new String(emptyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(0, emptyProc.waitFor(), "Empty dir manifest exits 0");
      assertEquals("", emptyOut, "Empty dir yields empty output");

      Process missingProc =
          new ProcessBuilder(
                  "/bin/sh",
                  "-c",
                  RobotFileOps.buildDirectoryManifestCommand(
                      temp.resolve("sh-manifest/does-not-exist").toString()))
              .start();
      assertEquals(0, missingProc.waitFor(), "Missing dir manifest exits 0");
      assertEquals(
          "",
          new String(missingProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8),
          "Missing dir yields empty output");

      RobotTransport badManifestTransport =
          new DelegatingRobotTransport(paritySrv) {
            @Override
            public ExecResult exec(String c, byte[] s, Duration t) {
              return new ExecResult(0, "not-a-valid-sha-line\n", "");
            }
          };
      boolean badManifestThrew = false;
      try {
        new RobotFileOps(badManifestTransport, new RobotSafetyLockout(), CLOCK, false)
            .remoteDirectorySha256("deploy");
      } catch (IOException expected) {
        badManifestThrew = true;
      }
      assertTrue(badManifestThrew, "Malformed sha256sum manifest line must throw IOException");
    }

    Path buildBat = Path.of("scripts/build.bat");
    if (Files.isRegularFile(buildBat)) {
      String batText = Files.readString(buildBat, StandardCharsets.UTF_8);
      assertTrue(
          !batText.contains("echo \"%%~fF\""),
          "build.bat must not write quoted backslash paths into javac @argfiles");
      assertTrue(
          batText.contains("!SRC_PATH:\\=/!"),
          "build.bat must convert backslashes to forward slashes for javac @argfiles");
    }

    MockRobotServer scSrv = new MockRobotServer(temp.resolve("sc-loop"), "systemcore-2027");
    RobotFileOps scOps = scSrv.fileOps(new RobotSafetyLockout(), CLOCK);
    RunMetaJson.TrayRunMetadata guessed =
        RunMetaJson.buildTrayRunMetadata(
            "run-1",
            "COMP_2027",
            "abc",
            "def",
            Map.of(),
            Map.of(),
            scOps,
            false,
            "COMPLETE",
            0,
            "PASS",
            0L,
            0L,
            0L);
    assertEquals(20, guessed.contract().loopPeriodMs(), "SC-12: SystemCore default loop is 20 ms");
    assertEquals(
        FluxContracts.SOURCE_GUESSED,
        guessed.loopPeriodMsSource(),
        "SC-12: omitted loopPeriodMs tagged GUESSED");
    RunMetaJson.TrayRunMetadata explicit =
        RunMetaJson.buildTrayRunMetadata(
            "run-2",
            "COMP_2027",
            "abc",
            "def",
            Map.of("loopPeriodMs", "5"),
            Map.of(),
            scOps,
            false,
            "COMPLETE",
            0,
            "PASS",
            0L,
            0L,
            0L);
    assertEquals(5, explicit.contract().loopPeriodMs(), "Explicit robot loopPeriodMs preserved");
    assertEquals(
        FluxContracts.SOURCE_ROBOT,
        explicit.loopPeriodMsSource(),
        "Explicit robot loopPeriodMs tagged ROBOT");
  }

  private static void assertThrowsLockout(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      assertTrue(
          expected.getMessage() != null && expected.getMessage().contains("LOCKOUT"),
          message + " (unexpected message: " + expected.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected LOCKOUT IllegalStateException: " + message);
  }

  private static void deleteCsvsInDir(Path dir) throws IOException {
    if (dir == null || !Files.isDirectory(dir)) {
      return;
    }
    try (Stream<Path> s = Files.list(dir)) {
      for (Path p : s.toList()) {
        if (Files.isRegularFile(p)
            && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv")) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  static Path writeMinimalJar(Path jarPath, String marker) throws IOException {
    if (jarPath.getParent() != null) {
      Files.createDirectories(jarPath.getParent());
    }
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jarPath))) {
      zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      zos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("MARKER.txt"));
      zos.write(marker.getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }
    return jarPath;
  }

  static String readJarMarker(Path jarPath) throws IOException {
    return readZipEntryText(jarPath, "MARKER.txt");
  }

  static String configShaOf(Path configDir) throws IOException {
    return new FluxFig(configDir).getConfigSha256();
  }

  private static byte[] encodeNt4IntFrame(int topicId, long timestampUs, int intVal) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x94); // 4-element fixarray: [topicId, timestampUs, typeId(1=int), value]
    out.write(topicId & 0x7F);
    out.write(0xCF); // uint64 timestamp
    for (int shift = 56; shift >= 0; shift -= 8) {
      out.write((int) ((timestampUs >>> shift) & 0xFF));
    }
    out.write(1); // NT4 int type ID
    out.write(intVal & 0x7F);
    return out.toByteArray();
  }

  static Path createSampleFluxFigConfigs(Path dir, String swerveBus, double statorLimitAmps)
      throws IOException {
    Files.createDirectories(dir);
    boolean isRoboRio = !"can_s0".equals(swerveBus) && !"can_s1".equals(swerveBus);
    String ctrl = isRoboRio ? "ROBORIO_CANIVORE_2026" : "SYSTEMCORE_2027";
    String mechBus = isRoboRio ? "Mech" : "can_s2";
    String robotProfile = isRoboRio ? "FUEL" : "COMP_2027";
    Files.writeString(
        dir.resolve("parameters.csv"),
        "Key,DEFAULT,"
            + robotProfile
            + "\n"
            + "controllerProfile,"
            + ctrl
            + ","
            + ctrl
            + "\n"
            + "swerveCanBus,"
            + swerveBus
            + ","
            + swerveBus
            + "\n"
            + "mechCanBus,"
            + mechBus
            + ","
            + mechBus
            + "\n"
            + "loopPeriodMs,"
            + (isRoboRio ? "20,20" : "5,5")
            + "\n"
            + "maxLinearSpeedMps,4.5,4.5\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("mechanisms.csv"),
        "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,invertFollower,motorInverted,gearRatio\n"
            + robotProfile
            + ",Elevator,10,"
            + mechBus
            + ","
            + statorLimitAmps
            + ",40.0,60.0,Elevator_Static,2.4,0.0,0.1,0.18,0.12,0.01,0.35,0.0,48.0,11,false,false,1.0\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("cameras.csv"),
        "robot,cameraName,portIndex,xMeters,yMeters,zMeters,rollDeg,pitchDeg,yawDeg,stdDevScalar\n"
            + robotProfile
            + ",limelightsc0,0,0.28,0.25,0.52,0.0,15.0,0.0,1.0\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("range_table.csv"),
        "distanceMeters,shooterRps,hoodRotations,timeOfFlightSec\n" + "2.0,35.0,0.15,0.32\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("batteries.csv"),
        "batteryName,qrCode,purchaseYear,nominalRintMilliOhms,maxAllowedRintMilliOhms\n"
            + "2026-B03,FLUX-2026-B03,2026,14.5,20.0\n"
            + "2026-B07,FLUX-2026-B07,2026,15.0,20.0\n",
        StandardCharsets.UTF_8);
    return dir;
  }

  static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }

  static void assertEquals(Object expected, Object actual, String msg) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(
          "Assertion failed (" + msg + "): expected='" + expected + "', actual='" + actual + "'");
    }
  }
}
