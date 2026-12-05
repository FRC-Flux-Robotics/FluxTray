package frc.flux.tray;

import frc.flux.tray.RobotFileOps.RemoteLogEntry;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxJson;
import frc.lib.fluxfig.FluxSystemSnapshot;
import frc.lib.fluxfig.FluxSystemSnapshot.WatchDecision;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Single staged run-log pull and ZIP publishing pipeline shared by tray auto-pulls, pre-deploy
 * pulls, CLI {@code --pull-logs}, and FMS pit sync. Stages runs in {@code %TEMP%}, preserves robot
 * {@link FluxContracts#RUN_META_FILENAME} unmodified, writes tray additions to {@link
 * FluxContracts#TRAY_RUN_META_FILENAME}, publishes completed ZIPs cross-volume-safely via a target
 * {@code .part} copy + atomic rename, and deduplicates multi-run FMS downloads.
 */
public final class RunPullPipeline {

  public static final String DEFAULT_HUB_DIR_NAME = "FLUX-10413-Hub";
  public static final String DEFAULT_LOGS_SUBDIR_NAME = "logs";
  public static final String PENDING_AUDIO_SPOOL_DIR_NAME = "pending-audio";
  public static final String SYNCED_LEDGER_FILE_NAME = SyncedLedger.LEDGER_FILE_NAME;

  private static final DateTimeFormatter ZIP_TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss", Locale.US);

  public record CompletedRunBundle(
      String runId,
      Path runDir,
      Path zipArchive,
      String syncStatus,
      FluxSystemSnapshot systemSnapshot,
      List<WatchDecision> watchDecisions) {}

  public record PullOptions(
      String runId,
      String explicitRobotName,
      String explicitGitSha,
      String explicitConfigSha,
      Path localDsLogDir,
      Path outputDir,
      String customZipFileName,
      Path optionalUsbMirrorDir,
      long nowMs,
      boolean enforcePostDisableWindow,
      boolean incrementalOnly,
      boolean skipIfNoNewFiles) {}

  private final Path hubRootDir;
  private final Path stateDir;
  private final SyncedLedger ledger;
  private final Path pendingAudioSpoolDir;
  private final RobotSafetyLockout lockout;
  private final MultiMicAudioRecorder audioRecorder;
  private final LongSupplier clockMs;
  private final ZoneId localZone;

  public RunPullPipeline(
      Path hubRootDir,
      Path stateDir,
      RobotSafetyLockout lockout,
      MultiMicAudioRecorder audioRecorder,
      LongSupplier clockMs,
      ZoneId localZone,
      DriveWatcher.NotificationSink notifications) {
    this.hubRootDir = Objects.requireNonNull(hubRootDir, "hubRootDir must not be null");
    this.stateDir = Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.ledger = new SyncedLedger(stateDir.resolve(SYNCED_LEDGER_FILE_NAME), notifications);
    this.pendingAudioSpoolDir = stateDir.resolve(PENDING_AUDIO_SPOOL_DIR_NAME);
    this.lockout = Objects.requireNonNull(lockout, "lockout must not be null");
    this.audioRecorder = Objects.requireNonNull(audioRecorder, "audioRecorder must not be null");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.localZone = localZone != null ? localZone : ZoneId.systemDefault();
    if (this.audioRecorder.spoolRootDir() == null) {
      this.audioRecorder.setSpoolRootDir(this.pendingAudioSpoolDir);
    }
  }

  public Path stateDir() {
    return stateDir;
  }

  public Path pendingAudioSpoolDir() {
    return pendingAudioSpoolDir;
  }

  public SyncedLedger ledger() {
    return ledger;
  }

  public List<RemoteLogEntry> findUnsyncedRemoteLogs(RobotFileOps robot) throws IOException {
    return ledger.findUnsynced(robot.listRemoteLogEntries());
  }

  /**
   * Executes one staged pull using the unified pipeline: spools active audio, downloads selected or
   * all remote logs into {@code %TEMP%}, copies windowed {@code .dslog}/{@code .dsevents}, captures
   * raw {@code system-snapshot.txt} + tuned snapshot, writes {@code tray-run-meta.json} without
   * modifying {@code run-meta.json}, zips inside {@code %TEMP%}, and publishes collision-safely
   * into {@code outputDir}.
   */
  public CompletedRunBundle pullRun(PullOptions options, RobotFileOps robot) throws IOException {
    Objects.requireNonNull(options, "options must not be null");
    Objects.requireNonNull(robot, "robot must not be null");
    if (options.enforcePostDisableWindow()
        && !lockout.isDisabledStabilizedForAutoPull(options.nowMs())) {
      throw new IllegalStateException(
          "Robot must be Disabled for >= 3.0 seconds after Enabled -> Disabled and off-FMS before"
              + " auto log pull.");
    }
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("pullRun:" + options.runId());
    Path tempStageRoot = null;
    try (lease) {
      tempStageRoot = Files.createTempDirectory("fluxtray-run-stage-");
      long audioEnableMs = audioRecorder.enableStartEpochMs();
      long audioDisableMs = audioRecorder.disableStartEpochMs();
      if (audioRecorder.isRecording()) {
        audioRecorder.flushToSpool(pendingAudioSpoolDir);
      }
      robot.assertRobotDisabledForTransfer("pullRun:" + options.runId());
      List<RemoteLogEntry> toDownload =
          options.incrementalOnly() ? findUnsyncedRemoteLogs(robot) : robot.listRemoteLogEntries();
      List<Path> existingSpoolDirs = listPendingAudioSpoolDirs();
      if (options.skipIfNoNewFiles() && toDownload.isEmpty() && existingSpoolDirs.isEmpty()) {
        return null;
      }

      Path runStageDir = tempStageRoot.resolve(options.runId());
      Files.createDirectories(runStageDir);

      if (!existingSpoolDirs.isEmpty()) {
        Path latestSpool = existingSpoolDirs.get(existingSpoolDirs.size() - 1);
        copySpoolAudioIntoRunDir(latestSpool, runStageDir);
        long[] spooledEpochs =
            readAudioSyncEpochs(runStageDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME));
        if (audioEnableMs <= 0L && spooledEpochs[0] > 0L) {
          audioEnableMs = spooledEpochs[0];
        }
        if (audioDisableMs <= 0L && spooledEpochs[1] > 0L) {
          audioDisableMs = spooledEpochs[1];
        }
        for (int i = 0; i < existingSpoolDirs.size() - 1; i++) {
          Path prior = existingSpoolDirs.get(i);
          copySpoolAudioIntoRunDir(
              prior, runStageDir.resolve("prior-audio").resolve(prior.getFileName()));
        }
      } else {
        audioRecorder.flushAudioFile(runStageDir);
      }

      if (!toDownload.isEmpty()) {
        robot.downloadSelectedLogs(toDownload, runStageDir);
      }
      DsLogWindow.copyWindowedLocalDsLogs(
          options.localDsLogDir(),
          runStageDir,
          options.nowMs(),
          audioEnableMs,
          audioDisableMs,
          localZone);

      archiveRemoteTunedSnapshotIfPresent(robot, runStageDir);

      String rawSnapshot = captureSystemSnapshotNonFatal(robot);
      Files.writeString(
          runStageDir.resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME),
          rawSnapshot,
          StandardCharsets.UTF_8);
      FluxSystemSnapshot snapshot = FluxSystemSnapshot.parse(rawSnapshot);
      List<WatchDecision> decisions = snapshot.evaluate();

      Map<String, String> robotMeta = RunMetaJson.readDownloadedRobotMeta(runStageDir);
      RunMetaJson.TrayRunMetadata trayMeta =
          RunMetaJson.buildTrayRunMetadata(
              options.runId(),
              options.explicitRobotName(),
              options.explicitGitSha(),
              options.explicitConfigSha(),
              robotMeta,
              Map.of(),
              robot,
              false,
              "COMPLETE",
              decisions.size(),
              snapshot.verdictSummary(decisions));
      RunMetaJson.writeTrayRunMeta(runStageDir, trayMeta);

      Path targetDir =
          options.outputDir() != null
              ? options.outputDir()
              : hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);
      Files.createDirectories(targetDir);
      boolean hasCustomZip =
          options.customZipFileName() != null && !options.customZipFileName().isBlank();
      String zipName =
          hasCustomZip
              ? (options.customZipFileName().toLowerCase(Locale.ROOT).endsWith(".zip")
                  ? options.customZipFileName()
                  : options.customZipFileName() + ".zip")
              : defaultZipFileName(trayMeta.contract().robotId(), options.nowMs(), localZone);
      Path tempZip = tempStageRoot.resolve("bundle.zip");
      writeDirectoryToZip(runStageDir, tempZip);
      Path finalZip = publishCompletedZip(tempZip, targetDir, zipName, hasCustomZip);

      if (options.optionalUsbMirrorDir() != null) {
        Files.createDirectories(options.optionalUsbMirrorDir());
        Files.copy(
            finalZip,
            options.optionalUsbMirrorDir().resolve(finalZip.getFileName()),
            StandardCopyOption.REPLACE_EXISTING);
      }

      if (!toDownload.isEmpty()) {
        ledger.recordSynced(toDownload);
      }
      for (Path sp : existingSpoolDirs) {
        deleteRecursivelyQuietly(sp);
      }

      return new CompletedRunBundle(
          options.runId(), null, finalZip, "COMPLETE", snapshot, decisions);
    } finally {
      deleteRecursivelyQuietly(tempStageRoot);
    }
  }

  /**
   * Competition FMS Step 1 ("Capture on Field"): Saves {@code mentor-audio.wav}, windowed {@code
   * .dslog}/{@code .dsevents}, and {@link FluxContracts#TRAY_RUN_META_FILENAME} ({@code
   * PENDING_ROBOT_LOGS}).
   */
  public CompletedRunBundle captureFieldSideFmsRun(
      String runId, String robotName, String gitSha, String configSha, Path localDsLogDir)
      throws IOException {
    Path runDir = hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME).resolve(runId);
    Files.createDirectories(runDir);
    long nowMs = clockMs.getAsLong();
    long audioEnableMs = audioRecorder.enableStartEpochMs();
    long audioDisableMs = audioRecorder.disableStartEpochMs();
    audioRecorder.flushAudioFile(runDir);
    DsLogWindow.copyWindowedLocalDsLogs(
        localDsLogDir, runDir, nowMs, audioEnableMs, audioDisableMs, localZone);

    RunMetaJson.TrayRunMetadata meta =
        RunMetaJson.buildTrayRunMetadata(
            runId,
            robotName,
            gitSha,
            configSha,
            Map.of(),
            Map.of(),
            null,
            true,
            "PENDING_ROBOT_LOGS",
            0,
            "NO DATA");
    RunMetaJson.writeTrayRunMeta(runDir, meta);
    return new CompletedRunBundle(runId, runDir, null, "PENDING_ROBOT_LOGS", null, List.of());
  }

  /**
   * Competition FMS Step 2 ("Sync in Pit"): Downloads robot logs and captures system snapshot ONCE
   * across all pending field runs, merges them into each pending run, preserves robot {@code
   * run-meta.json}, writes {@code tray-run-meta.json}, and publishes each ZIP safely.
   */
  public List<CompletedRunBundle> syncPendingFmsRuns(RobotFileOps robot) throws IOException {
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("syncPendingFmsRuns");
    Path sharedStage = null;
    try (lease) {
      robot.assertRobotDisabledForTransfer("syncPendingFmsRuns");
      Path logsRoot = hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);
      if (!Files.isDirectory(logsRoot)) {
        return List.of();
      }
      List<PendingFmsRun> pendingRuns = discoverPendingFmsRuns(logsRoot);
      if (pendingRuns.isEmpty()) {
        return List.of();
      }

      sharedStage = Files.createTempDirectory("fluxtray-fms-sync-");
      Path sharedRobotLogsDir = sharedStage.resolve("robot-logs");
      Files.createDirectories(sharedRobotLogsDir);
      robot.downloadAllLogs(sharedRobotLogsDir);
      archiveRemoteTunedSnapshotIfPresent(robot, sharedRobotLogsDir);
      String rawSnapshot = captureSystemSnapshotNonFatal(robot);
      FluxSystemSnapshot snapshot = FluxSystemSnapshot.parse(rawSnapshot);
      List<WatchDecision> decisions = snapshot.evaluate();
      String verdict = snapshot.verdictSummary(decisions);

      List<CompletedRunBundle> synced = new ArrayList<>();
      for (PendingFmsRun pending : pendingRuns) {
        Path runDir = pending.runDir();
        copyDirectoryContents(sharedRobotLogsDir, runDir);
        Files.writeString(
            runDir.resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME),
            rawSnapshot,
            StandardCharsets.UTF_8);

        Map<String, String> robotMeta = RunMetaJson.readDownloadedRobotMeta(runDir);
        String runId =
            FluxJson.optionalString(pending.fieldMeta(), "runId", runDir.getFileName().toString());
        RunMetaJson.TrayRunMetadata merged =
            RunMetaJson.buildTrayRunMetadata(
                runId,
                pending.fieldMeta().get("robotId"),
                pending.fieldMeta().get("gitSha"),
                pending.fieldMeta().get(FluxContracts.CONFIG_SHA256_KEY),
                robotMeta,
                pending.fieldMeta(),
                robot,
                true,
                "COMPLETE",
                decisions.size(),
                verdict);
        RunMetaJson.writeTrayRunMeta(runDir, merged);

        Path tempZip = sharedStage.resolve("fms_" + runId + ".zip");
        writeDirectoryToZip(runDir, tempZip);
        Path zipPath =
            publishCompletedZip(
                tempZip,
                logsRoot,
                defaultZipFileName(merged.contract().robotId(), clockMs.getAsLong(), localZone),
                false);
        synced.add(new CompletedRunBundle(runId, runDir, zipPath, "COMPLETE", snapshot, decisions));
      }
      return Collections.unmodifiableList(synced);
    } finally {
      deleteRecursivelyQuietly(sharedStage);
    }
  }

  private record PendingFmsRun(Path runDir, Map<String, String> fieldMeta) {}

  private static List<PendingFmsRun> discoverPendingFmsRuns(Path logsRoot) throws IOException {
    List<PendingFmsRun> pending = new ArrayList<>();
    try (Stream<Path> dirs = Files.list(logsRoot)) {
      for (Path runDir : dirs.filter(Files::isDirectory).sorted().toList()) {
        Path trayMetaPath = runDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME);
        Path candidatePath =
            Files.isRegularFile(trayMetaPath)
                ? trayMetaPath
                : runDir.resolve(FluxContracts.RUN_META_FILENAME);
        if (!Files.isRegularFile(candidatePath)) {
          continue;
        }
        String raw = Files.readString(candidatePath, StandardCharsets.UTF_8);
        Map<String, String> parsed;
        try {
          parsed = FluxJson.parseFlatObject(raw);
        } catch (IllegalArgumentException malformed) {
          continue;
        }
        if ("PENDING_ROBOT_LOGS".equals(parsed.get("syncStatus"))) {
          pending.add(new PendingFmsRun(runDir, parsed));
        }
      }
    }
    return pending;
  }

  /** Returns {@code match-logs_<yyyy-MM-dd>_<HHmmss>_<ROBOT>.zip}. */
  public static String defaultZipFileName(String robotId, long timestampMs, ZoneId zone) {
    ZoneId effectiveZone = zone != null ? zone : ZoneId.systemDefault();
    LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), effectiveZone);
    String cleanRobot =
        (robotId == null || robotId.isBlank())
            ? "ROBOT"
            : robotId.trim().replaceAll("[^A-Za-z0-9_-]", "_");
    return "match-logs_" + ldt.format(ZIP_TS_FMT) + "_" + cleanRobot + ".zip";
  }

  /**
   * Publishes a completed temporary ZIP into {@code targetDir} atomically even across volumes:
   * tries same-volume atomic move first; on cross-volume move, stages a hidden {@code .part} copy
   * on {@code targetDir} and atomically renames it into place with collision-safe suffixes.
   */
  public static Path publishCompletedZip(
      Path completedTempZip, Path targetDir, String baseZipName, boolean allowOverwrite)
      throws IOException {
    return publishCompletedZip(
        completedTempZip,
        targetDir,
        baseZipName,
        allowOverwrite,
        !isSameFileStore(completedTempZip, targetDir));
  }

  static Path publishCompletedZip(
      Path completedTempZip,
      Path targetDir,
      String baseZipName,
      boolean allowOverwrite,
      boolean forceCrossVolumeCopy)
      throws IOException {
    Files.createDirectories(targetDir);
    Path sourceToMove = completedTempZip;
    Path targetPart = null;
    try {
      if (forceCrossVolumeCopy) {
        targetPart = targetDir.resolve(".fluxtray-stage-" + UUID.randomUUID() + ".zip.part");
        Files.copy(completedTempZip, targetPart, StandardCopyOption.REPLACE_EXISTING);
        sourceToMove = targetPart;
      }

      if (allowOverwrite) {
        Path target = targetDir.resolve(baseZipName);
        moveSameDirAtomicOrCopy(sourceToMove, target, targetDir);
        if (sourceToMove != completedTempZip) {
          Files.deleteIfExists(completedTempZip);
        }
        return target;
      }

      String stem =
          baseZipName.endsWith(".zip")
              ? baseZipName.substring(0, baseZipName.length() - 4)
              : baseZipName;
      String ext = baseZipName.endsWith(".zip") ? ".zip" : "";
      for (int attempt = 0; attempt < 10_000; attempt++) {
        String candidateName = attempt == 0 ? baseZipName : stem + "_" + attempt + ext;
        Path candidate = targetDir.resolve(candidateName);
        if (Files.exists(candidate)) {
          continue;
        }
        try {
          try {
            Files.move(sourceToMove, candidate, StandardCopyOption.ATOMIC_MOVE);
          } catch (AtomicMoveNotSupportedException crossVol) {
            if (targetPart == null) {
              targetPart = targetDir.resolve(".fluxtray-stage-" + UUID.randomUUID() + ".zip.part");
              Files.copy(completedTempZip, targetPart, StandardCopyOption.REPLACE_EXISTING);
              sourceToMove = targetPart;
              try {
                Files.move(sourceToMove, candidate, StandardCopyOption.ATOMIC_MOVE);
              } catch (AtomicMoveNotSupportedException stillUnsupported) {
                Files.move(sourceToMove, candidate);
              }
            } else {
              Files.move(sourceToMove, candidate);
            }
          }
          if (sourceToMove != completedTempZip) {
            Files.deleteIfExists(completedTempZip);
          }
          return candidate;
        } catch (FileAlreadyExistsException race) {
        }
      }
      throw new IOException("Exhausted collision-safe ZIP names for " + baseZipName);
    } finally {
      if (targetPart != null) {
        try {
          Files.deleteIfExists(targetPart);
        } catch (IOException ignored) {
        }
      }
    }
  }

  private static void moveSameDirAtomicOrCopy(Path src, Path dst, Path targetDir)
      throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      if (!src.getParent().equals(targetDir)) {
        Path part = targetDir.resolve(".fluxtray-stage-" + UUID.randomUUID() + ".zip.part");
        try {
          Files.copy(src, part, StandardCopyOption.REPLACE_EXISTING);
          try {
            Files.move(
                part, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
          } catch (AtomicMoveNotSupportedException stillUnsupported) {
            Files.move(part, dst, StandardCopyOption.REPLACE_EXISTING);
          }
        } finally {
          Files.deleteIfExists(part);
        }
      } else {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static boolean isSameFileStore(Path a, Path b) {
    try {
      FileStore sa = Files.getFileStore(a);
      FileStore sb = Files.getFileStore(b);
      return sa.equals(sb);
    } catch (IOException e) {
      return false;
    }
  }

  private static void writeDirectoryToZip(Path runDir, Path tempZipFile) throws IOException {
    String rootPrefix = runDir.getFileName().toString() + "/";
    try (OutputStream fos = Files.newOutputStream(tempZipFile);
        ZipOutputStream zos = new ZipOutputStream(fos, StandardCharsets.UTF_8);
        Stream<Path> walk = Files.walk(runDir)) {
      for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
        String rel = runDir.relativize(p).toString().replace('\\', '/');
        ZipEntry entry = new ZipEntry(rootPrefix + rel);
        entry.setLastModifiedTime(Files.getLastModifiedTime(p));
        zos.putNextEntry(entry);
        Files.copy(p, zos);
        zos.closeEntry();
      }
      zos.finish();
    }
  }

  private List<Path> listPendingAudioSpoolDirs() throws IOException {
    if (pendingAudioSpoolDir == null || !Files.isDirectory(pendingAudioSpoolDir)) {
      return List.of();
    }
    try (Stream<Path> s = Files.list(pendingAudioSpoolDir)) {
      return s.filter(Files::isDirectory)
          .filter(d ->
              Files.isRegularFile(d.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME))
                  || Files.isRegularFile(d.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME)))
          .sorted(Comparator.comparing(d -> d.getFileName().toString()))
          .toList();
    }
  }

  private static void copySpoolAudioIntoRunDir(Path spoolDir, Path destDir) throws IOException {
    Files.createDirectories(destDir);
    Path wav = spoolDir.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME);
    if (Files.isRegularFile(wav)) {
      Files.copy(
          wav,
          destDir.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME),
          StandardCopyOption.REPLACE_EXISTING);
    }
    Path sync = spoolDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME);
    if (Files.isRegularFile(sync)) {
      Files.copy(
          sync,
          destDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME),
          StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static long[] readAudioSyncEpochs(Path syncFile) {
    if (!Files.isRegularFile(syncFile)) {
      return new long[] {0L, 0L};
    }
    try {
      Map<String, String> parsed =
          FluxJson.parseFlatObject(Files.readString(syncFile, StandardCharsets.UTF_8));
      long en = FluxJson.optionalLong(parsed, "enableEpochMs", 0L);
      long dis = FluxJson.optionalLong(parsed, "disableEpochMs", 0L);
      return new long[] {en, dis};
    } catch (IOException | IllegalArgumentException ignored) {
      return new long[] {0L, 0L};
    }
  }

  private String captureSystemSnapshotNonFatal(RobotFileOps robot) {
    try {
      String raw = robot.captureSystemSnapshotRaw();
      return raw != null ? raw : "";
    } catch (IllegalStateException ex) {
      if (isSafetyLockoutError(ex)) {
        throw ex;
      }
      String detail = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      return "# system-snapshot capture failed (non-fatal): " + detail + "\n";
    } catch (IOException | RuntimeException ex) {
      String detail = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      return "# system-snapshot capture failed (non-fatal): " + detail + "\n";
    }
  }

  private boolean isSafetyLockoutError(IllegalStateException ex) {
    if (lockout.isEnabled() || lockout.isFmsAttached()) {
      return true;
    }
    String msg = ex.getMessage();
    return msg != null && msg.toUpperCase(Locale.ROOT).contains("LOCKOUT");
  }

  private static void archiveRemoteTunedSnapshotIfPresent(RobotFileOps robot, Path runDir)
      throws IOException {
    String tunedSnapshot = robot.readRemoteText(FluxContracts.TUNED_SNAPSHOT_REMOTE_PATH);
    if (tunedSnapshot != null && !tunedSnapshot.isBlank()) {
      Files.writeString(
          runDir.resolve("tuned-snapshot.txt"), tunedSnapshot, StandardCharsets.UTF_8);
    }
  }

  private static void copyDirectoryContents(Path srcDir, Path dstDir) throws IOException {
    Files.createDirectories(dstDir);
    try (Stream<Path> s = Files.walk(srcDir)) {
      for (Path p : s.filter(Files::isRegularFile).toList()) {
        Path rel = srcDir.relativize(p);
        Path target = dstDir.resolve(rel);
        Files.createDirectories(target.getParent());
        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static void deleteRecursivelyQuietly(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
      }
    } catch (IOException ignored) {
    }
  }
}
