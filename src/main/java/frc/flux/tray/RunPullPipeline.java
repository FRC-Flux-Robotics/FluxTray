package frc.flux.tray;

import frc.flux.tray.RobotFileOps.RemoteLogEntry;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxJson;
import frc.lib.fluxfig.FluxSystemSnapshot;
import frc.lib.fluxfig.FluxSystemSnapshot.WatchDecision;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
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
  public static final String LOGS_OUTBOX_DIR_NAME = "logs-outbox";
  public static final String PENDING_FMS_DIR_NAME = FmsPitSync.PENDING_FMS_DIR_NAME;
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

  /** Outcome of a pit-side FMS sync pass, including any runs left pending for retry. */
  public record FmsSyncResult(
      List<CompletedRunBundle> synced, int remainingPending, List<String> skippedReasons) {}

  /** Outcome of a pre-mutation backup before routine setup/initialization writes. */
  public enum PreMutationBackupStatus {
    NO_PENDING_LOGS("No pending logs"),
    SAVED_LOCALLY("Saved locally"),
    COPIED_TO_TEAM_FOLDER("Copied to team folder");

    private final String label;

    PreMutationBackupStatus(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  public record PreMutationBackupResult(
      PreMutationBackupStatus status,
      CompletedRunBundle bundle,
      boolean savedToOutbox,
      String message) {}

  /** Outcome of flushing verified local-outbox log archives into the team logs folder. */
  public record OutboxFlushResult(int copiedCount, int remainingCount, List<String> notes) {}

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

  @FunctionalInterface
  interface ZipVerifier {
    void verify(Path zipFile, String expectedSha256, java.util.Collection<String> requiredEntries)
        throws IOException;
  }

  static final String PUBLISHED_ZIP_MARKER_FILE = ".published-zip.json";

  private final Path hubRootDir;
  private final Path stateDir;
  private final SyncedLedger ledger;
  private final Path pendingAudioSpoolDir;
  private final Path logsOutboxDir;
  private final Path pendingFmsDir;
  private final Object outboxLock = new Object();
  private final RobotSafetyLockout lockout;
  private final MultiMicAudioRecorder audioRecorder;
  private final LongSupplier clockMs;
  private final ZoneId localZone;
  private final DriveWatcher.NotificationSink notifications;
  private volatile RunReceiptStore receiptStore = null;
  private volatile ZipVerifier zipVerifier = LocalFileSupport::verifyZipReadableAndSha;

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
    this.notifications = notifications != null ? notifications : (lvl, title, msg) -> {};
    this.ledger = new SyncedLedger(stateDir.resolve(SYNCED_LEDGER_FILE_NAME), this.notifications);
    this.pendingAudioSpoolDir = stateDir.resolve(PENDING_AUDIO_SPOOL_DIR_NAME);
    this.logsOutboxDir = stateDir.resolve(LOGS_OUTBOX_DIR_NAME);
    this.pendingFmsDir = stateDir.resolve(PENDING_FMS_DIR_NAME);
    this.lockout = Objects.requireNonNull(lockout, "lockout must not be null");
    this.audioRecorder = Objects.requireNonNull(audioRecorder, "audioRecorder must not be null");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.localZone = localZone != null ? localZone : ZoneId.systemDefault();
    if (this.audioRecorder.spoolRootDir() == null) {
      this.audioRecorder.setSpoolRootDir(this.pendingAudioSpoolDir);
    }
  }

  public Path hubRootDir() {
    return hubRootDir;
  }

  public Path stateDir() {
    return stateDir;
  }

  public Path pendingAudioSpoolDir() {
    return pendingAudioSpoolDir;
  }

  public Path logsOutboxDir() {
    return logsOutboxDir;
  }

  public Path pendingFmsDir() {
    return pendingFmsDir;
  }

  public ZoneId localZone() {
    return localZone;
  }

  public SyncedLedger ledger() {
    return ledger;
  }

  public void setReceiptStore(RunReceiptStore receiptStore) {
    this.receiptStore = receiptStore;
  }

  void setZipVerifier(ZipVerifier zipVerifier) {
    this.zipVerifier =
        zipVerifier != null ? zipVerifier : LocalFileSupport::verifyZipReadableAndSha;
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
    return pullRun(options, robot, "PULL", "");
  }

  public CompletedRunBundle pullRun(
      PullOptions options, RobotFileOps robot, String receiptKind, String attemptId)
      throws IOException {
    return pullRunInternal(options, robot, receiptKind, attemptId, false, false, null);
  }

  /**
   * Shared pre-mutation backup used by both guided setup and CLI bootstrap: writes a verified ZIP
   * to the team logs folder (strictly outside {@code code/}), or falls back to the durable local
   * outbox under {@code <stateDir>/logs-outbox/} when the team folder is offline/unmounted. Throws
   * {@link IOException} if listing fails, the destination is inside {@code code/}, the ZIP cannot
   * be read back, or no writable destination exists.
   */
  public PreMutationBackupResult pullPreMutationLogs(
      PullOptions options,
      RobotFileOps robot,
      String receiptKind,
      String attemptId,
      Path forbiddenCodeDir,
      boolean preferOutboxOnly)
      throws IOException {
    CompletedRunBundle bundle =
        pullRunInternal(
            options, robot, receiptKind, attemptId, true, preferOutboxOnly, forbiddenCodeDir);
    if (bundle == null || bundle.zipArchive() == null) {
      return new PreMutationBackupResult(
          PreMutationBackupStatus.NO_PENDING_LOGS, null, false, "No pending logs.");
    }
    boolean outbox = "QUEUED_LOCAL_OUTBOX".equals(bundle.syncStatus());
    String name = bundle.zipArchive().getFileName().toString();
    if (outbox) {
      return new PreMutationBackupResult(
          PreMutationBackupStatus.SAVED_LOCALLY,
          bundle,
          true,
          "Saved locally (" + name + "; queued for team folder, not yet mentor confirmed).");
    }
    return new PreMutationBackupResult(
        PreMutationBackupStatus.COPIED_TO_TEAM_FOLDER,
        bundle,
        false,
        "Saved locally and copied to team folder (" + name + "; not yet mentor confirmed).");
  }

  private CompletedRunBundle pullRunInternal(
      PullOptions options,
      RobotFileOps robot,
      String receiptKind,
      String attemptId,
      boolean allowOutboxFallback,
      boolean preferOutboxOnly,
      Path forbiddenCodeDir)
      throws IOException {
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
    RunReceiptStore rStore = this.receiptStore;
    if (allowOutboxFallback && rStore == null) {
      throw new IOException(
          "Backup blocked — No receipt store configured; cannot guarantee a durable backup"
              + " receipt.");
    }
    RunReceiptStore.ReceiptDraft draft =
        rStore != null
            ? rStore.startDraft(
                options.runId(),
                attemptId,
                receiptKind != null && !receiptKind.isBlank() ? receiptKind : "PULL",
                options.explicitRobotName())
            : null;
    boolean receiptCommitted = false;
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
        receiptCommitted = true;
        return null;
      }

      Path runStageDir = tempStageRoot.resolve(options.runId());
      Files.createDirectories(runStageDir);

      DrainedAudio drained =
          copySpoolsOrFlushAudio(
              existingSpoolDirs, runStageDir, audioEnableMs, audioDisableMs, true);
      audioEnableMs = drained.enableMs();
      audioDisableMs = drained.disableMs();
      recordAudioReceipt(
          draft, runStageDir, receiptKind, audioEnableMs, !existingSpoolDirs.isEmpty());

      if (!toDownload.isEmpty()) {
        try {
          robot.downloadSelectedLogs(toDownload, runStageDir);
          if (draft != null) {
            int landed = countLandedRemoteFiles(toDownload, runStageDir);
            if (landed == toDownload.size()) {
              draft.robotLogs(
                  RunReceiptStore.ArtifactState.VERIFIED, landed + " robot file(s) downloaded");
            } else {
              draft.robotLogs(
                  RunReceiptStore.ArtifactState.MISSING,
                  landed + " of " + toDownload.size() + " robot file(s) downloaded");
            }
          }
          if (allowOutboxFallback) {
            int landed = countLandedRemoteFiles(toDownload, runStageDir);
            if (landed != toDownload.size()) {
              throw new IOException(
                  "Downloaded only "
                      + landed
                      + " of "
                      + toDownload.size()
                      + " pending robot log file(s).");
            }
          }
        } catch (IOException | RuntimeException dlEx) {
          if (draft != null) {
            int landed = countLandedRemoteFiles(toDownload, runStageDir);
            draft.robotLogs(
                RunReceiptStore.ArtifactState.MISSING,
                "Downloaded "
                    + landed
                    + " of "
                    + toDownload.size()
                    + " before error: "
                    + dlEx.getMessage());
          }
          throw dlEx;
        }
      } else if (draft != null) {
        draft.robotLogs(RunReceiptStore.ArtifactState.SKIPPED, "No new robot logs");
      }

      int dsCopied =
          DsLogWindow.copyWindowedLocalDsLogs(
              options.localDsLogDir(),
              runStageDir,
              options.nowMs(),
              audioEnableMs,
              audioDisableMs,
              localZone);
      if (draft != null) {
        if (dsCopied > 0) {
          draft.laptopLogs(
              RunReceiptStore.ArtifactState.VERIFIED, dsCopied + " DS log file(s) copied");
        } else if (options.localDsLogDir() == null || !Files.isDirectory(options.localDsLogDir())) {
          draft.laptopLogs(
              RunReceiptStore.ArtifactState.SKIPPED, "Driver Station log folder not present");
        } else {
          draft.laptopLogs(
              RunReceiptStore.ArtifactState.MISSING, "No matching .dslog/.dsevents in window");
        }
      }

      archiveRemoteTunedSnapshotIfPresent(robot, runStageDir);

      String rawSnapshot = captureSystemSnapshotNonFatal(robot);
      Files.writeString(
          runStageDir.resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME),
          rawSnapshot,
          StandardCharsets.UTF_8);
      if (draft != null) {
        if (rawSnapshot.startsWith("# system-snapshot capture failed") || rawSnapshot.isBlank()) {
          draft.snapshot(RunReceiptStore.ArtifactState.FAILED, "Snapshot capture failed");
        } else {
          draft.snapshot(RunReceiptStore.ArtifactState.VERIFIED, "system-snapshot.txt captured");
        }
      }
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
      if (draft != null) {
        draft.robot(trayMeta.contract().robotId(), trayMeta.contract().configPreset());
      }

      Path targetDir =
          options.outputDir() != null
              ? options.outputDir()
              : hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);
      Path effectiveCodeGuard =
          forbiddenCodeDir != null ? forbiddenCodeDir : hubRootDir.resolve("code");
      if (allowOutboxFallback
          && !preferOutboxOnly
          && LocalFileSupport.isInsideDirectory(targetDir, effectiveCodeGuard)) {
        throw new IOException(
            "Backup destination must stay outside the code/ deploy inbox: " + targetDir);
      }
      boolean hasCustomZip =
          options.customZipFileName() != null && !options.customZipFileName().isBlank();
      String zipName =
          hasCustomZip
              ? (options.customZipFileName().toLowerCase(Locale.ROOT).endsWith(".zip")
                  ? options.customZipFileName()
                  : options.customZipFileName() + ".zip")
              : defaultZipFileName(trayMeta.contract().robotId(), options.nowMs(), localZone);
      Path tempZip = tempStageRoot.resolve("bundle.zip");
      List<String> writtenEntries = writeDirectoryToZip(runStageDir, tempZip);
      String expectedSha = LocalFileSupport.sha256Hex(tempZip);
      Path finalZip = null;
      boolean savedToOutbox = false;
      boolean teamDirAvailable =
          !preferOutboxOnly
              && (!allowOutboxFallback
                  || (!Files.isRegularFile(targetDir)
                      && (Files.isDirectory(targetDir)
                          || (targetDir.getParent() != null
                              && Files.isDirectory(targetDir.getParent())))));
      IOException teamPublishError = null;
      if (teamDirAvailable) {
        try {
          Files.createDirectories(targetDir);
          finalZip = publishCompletedZip(tempZip, targetDir, zipName, hasCustomZip);
          zipVerifier.verify(finalZip, expectedSha, writtenEntries);
        } catch (IOException | RuntimeException pubEx) {
          if (finalZip != null) {
            try {
              Files.deleteIfExists(finalZip);
            } catch (IOException delEx) {
              pubEx.addSuppressed(delEx);
            }
            finalZip = null;
          }
          if (!allowOutboxFallback) {
            if (draft != null) {
              draft.archive(RunReceiptStore.ArtifactState.FAILED, pubEx.getMessage(), zipName);
              draft.upload(RunReceiptStore.ArtifactState.FAILED, "Not copied to team folder");
            }
            throw pubEx;
          }
          teamPublishError =
              pubEx instanceof IOException io ? io : new IOException(pubEx.getMessage(), pubEx);
        }
      }
      if (finalZip == null) {
        if (!allowOutboxFallback) {
          throw new IOException("No writable log backup destination: " + targetDir);
        }
        try {
          if (Files.isRegularFile(logsOutboxDir)) {
            throw new IOException("Local outbox path is blocked by a file: " + logsOutboxDir);
          }
          if (!Files.isRegularFile(tempZip)) {
            writeDirectoryToZip(runStageDir, tempZip);
            expectedSha = LocalFileSupport.sha256Hex(tempZip);
          }
          Files.createDirectories(logsOutboxDir);
          finalZip = publishCompletedZip(tempZip, logsOutboxDir, zipName, false);
          zipVerifier.verify(finalZip, expectedSha, writtenEntries);
          writeOutboxMetaStrict(
              finalZip,
              expectedSha,
              draft != null ? draft.receiptId() : "",
              options.runId(),
              attemptId != null ? attemptId : "",
              options.nowMs());
          savedToOutbox = true;
        } catch (IOException | RuntimeException outboxEx) {
          if (finalZip != null) {
            try {
              Files.deleteIfExists(finalZip);
              Files.deleteIfExists(
                  finalZip.resolveSibling(finalZip.getFileName().toString() + ".meta.json"));
            } catch (IOException delEx) {
              outboxEx.addSuppressed(delEx);
            }
          }
          if (teamPublishError != null) {
            outboxEx.addSuppressed(teamPublishError);
          }
          if (draft != null) {
            draft.archive(RunReceiptStore.ArtifactState.FAILED, outboxEx.getMessage(), zipName);
            draft.upload(RunReceiptStore.ArtifactState.FAILED, "No writable backup destination");
          }
          throw outboxEx;
        }
      }

      if (draft != null) {
        if (savedToOutbox) {
          draft.archive(
              RunReceiptStore.ArtifactState.VERIFIED,
              "Saved locally in outbox (" + writtenEntries.size() + " entry ZIP verified)",
              finalZip.getFileName().toString());
          draft.upload(
              RunReceiptStore.ArtifactState.PENDING,
              "Queued — team folder unavailable; will copy on reconnect");
        } else {
          draft.archive(
              RunReceiptStore.ArtifactState.VERIFIED,
              writtenEntries.size() + " entry ZIP verified",
              finalZip.getFileName().toString());
          draft.upload(
              RunReceiptStore.ArtifactState.VERIFIED,
              "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
        }
        if (allowOutboxFallback) {
          try {
            draft.commitSuccessStrict();
            receiptCommitted = true;
          } catch (IOException recEx) {
            receiptCommitted = true;
            try {
              Files.deleteIfExists(finalZip);
              if (savedToOutbox) {
                Files.deleteIfExists(
                    finalZip.resolveSibling(finalZip.getFileName().toString() + ".meta.json"));
              }
            } catch (IOException delEx) {
              recEx.addSuppressed(delEx);
            }
            throw new IOException(
                "Could not persist durable backup receipt: " + recEx.getMessage(), recEx);
          }
        } else {
          draft.commitSuccess();
          receiptCommitted = true;
        }
      }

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
          options.runId(),
          null,
          finalZip,
          savedToOutbox ? "QUEUED_LOCAL_OUTBOX" : "COMPLETE",
          snapshot,
          decisions);
    } catch (IOException | RuntimeException ex) {
      if (draft != null && !receiptCommitted) {
        draft.commitFailure(ex.getMessage(), false);
      }
      throw ex;
    } finally {
      deleteRecursivelyQuietly(tempStageRoot);
    }
  }

  /**
   * Copies verified ZIP archives saved in {@link #logsOutboxDir()} into {@code targetLogsDir} once
   * the team folder is reachable, skipping duplicates whose SHA-256 already matches on disk.
   */
  public OutboxFlushResult flushPendingLogsOutbox(Path targetLogsDir, Path forbiddenCodeDir) {
    synchronized (outboxLock) {
      if (targetLogsDir == null) {
        return new OutboxFlushResult(
            0, countOutboxZips(), List.of("No team logs folder configured."));
      }
      Path codeGuard = forbiddenCodeDir != null ? forbiddenCodeDir : hubRootDir.resolve("code");
      if (LocalFileSupport.isInsideDirectory(targetLogsDir, codeGuard)) {
        return new OutboxFlushResult(
            0,
            countOutboxZips(),
            List.of("Refused to flush logs inside code/ deploy inbox: " + targetLogsDir));
      }
      if (!Files.isDirectory(logsOutboxDir)) {
        return new OutboxFlushResult(0, 0, List.of());
      }
      List<Path> zips;
      try (Stream<Path> s = Files.list(logsOutboxDir)) {
        zips =
            s.filter(Files::isRegularFile)
                .filter(p -> {
                  String n = p.getFileName().toString();
                  return n.endsWith(".zip") && !n.startsWith(".");
                })
                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                .toList();
      } catch (IOException ex) {
        return new OutboxFlushResult(0, 0, List.of("Could not list outbox: " + ex.getMessage()));
      }
      if (zips.isEmpty()) {
        return new OutboxFlushResult(0, 0, List.of());
      }
      boolean available =
          !Files.isRegularFile(targetLogsDir)
              && (Files.isDirectory(targetLogsDir)
                  || (targetLogsDir.getParent() != null
                      && Files.isDirectory(targetLogsDir.getParent())));
      if (!available) {
        return new OutboxFlushResult(
            0,
            zips.size(),
            List.of("Team folder unavailable; " + zips.size() + " archive(s) queued."));
      }
      int copied = 0;
      int remaining = 0;
      List<String> notes = new ArrayList<>();
      for (Path zip : zips) {
        String name = zip.getFileName().toString();
        Path metaFile = zip.resolveSibling(name + ".meta.json");
        String metaSha = "";
        String receiptId = "";
        if (Files.isRegularFile(metaFile)) {
          try {
            Map<String, String> m =
                FluxJson.parseFlatObject(Files.readString(metaFile, StandardCharsets.UTF_8));
            metaSha = FluxJson.optionalString(m, "sha256", "");
            receiptId = FluxJson.optionalString(m, "receiptId", "");
          } catch (IOException | IllegalArgumentException ignored) {
          }
        }
        try {
          String expectedSha = !metaSha.isBlank() ? metaSha : LocalFileSupport.sha256Hex(zip);
          zipVerifier.verify(zip, expectedSha, null);
          Files.createDirectories(targetLogsDir);
          Path existingDest = targetLogsDir.resolve(name);
          String publishedName = name;
          boolean alreadyPresent = false;
          if (Files.isRegularFile(existingDest)) {
            try {
              zipVerifier.verify(existingDest, expectedSha, null);
              alreadyPresent = true;
            } catch (IOException ignored) {
              alreadyPresent = false;
            }
          }
          if (!alreadyPresent) {
            String stem = name.endsWith(".zip") ? name.substring(0, name.length() - 4) : name;
            long srcSize = Files.size(zip);
            try (Stream<Path> ds = Files.list(targetLogsDir)) {
              for (Path cand : ds.filter(Files::isRegularFile).toList()) {
                String cn = cand.getFileName().toString();
                if (!cn.equals(name)
                    && cn.startsWith(stem + "_")
                    && cn.endsWith(".zip")
                    && Files.size(cand) == srcSize) {
                  try {
                    zipVerifier.verify(cand, expectedSha, null);
                    publishedName = cn;
                    alreadyPresent = true;
                    break;
                  } catch (IOException ignored) {
                  }
                }
              }
            }
          }
          if (!alreadyPresent) {
            Path tmpCopy = logsOutboxDir.resolve(".flush-" + UUID.randomUUID() + ".zip.tmp");
            Path published = null;
            try {
              Files.copy(zip, tmpCopy, StandardCopyOption.REPLACE_EXISTING);
              published = publishCompletedZip(tmpCopy, targetLogsDir, name, false);
              zipVerifier.verify(published, expectedSha, null);
              publishedName = published.getFileName().toString();
            } catch (IOException | RuntimeException ex) {
              if (published != null) {
                try {
                  Files.deleteIfExists(published);
                } catch (IOException delEx) {
                  ex.addSuppressed(delEx);
                }
              }
              throw ex;
            } finally {
              try {
                Files.deleteIfExists(tmpCopy);
              } catch (IOException ignored) {
              }
            }
          }
          RunReceiptStore rStore = this.receiptStore;
          if (!receiptId.isBlank()) {
            if (rStore == null) {
              throw new IOException(
                  "Backup receipt store is unavailable for receipt "
                      + receiptId
                      + "; retaining outbox entry for retry without duplicating ZIP.");
            }
            Optional<RunReceiptStore.RunReceipt> updated =
                rStore.markCopiedToTeamFolderStrict(
                    receiptId,
                    publishedName,
                    "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
            if (updated.isEmpty()) {
              throw new IOException(
                  "Backup receipt "
                      + receiptId
                      + " not found; retaining outbox entry for retry without duplicating ZIP.");
            }
          }
          Files.deleteIfExists(metaFile);
          Files.deleteIfExists(zip);
          copied++;
          notes.add(
              alreadyPresent
                  ? publishedName + " already present in team folder (duplicate skipped)."
                  : "Copied " + publishedName + " to team folder (not yet mentor confirmed).");
        } catch (IOException | RuntimeException ex) {
          remaining++;
          notes.add("Deferred " + name + ": " + ex.getMessage());
        }
      }
      return new OutboxFlushResult(copied, remaining, List.copyOf(notes));
    }
  }

  public boolean hasPendingLogsOutbox() {
    return countOutboxZips() > 0;
  }

  private int countOutboxZips() {
    if (!Files.isDirectory(logsOutboxDir)) {
      return 0;
    }
    try (Stream<Path> s = Files.list(logsOutboxDir)) {
      return (int)
          s.filter(Files::isRegularFile)
              .filter(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(".zip") && !n.startsWith(".");
              })
              .count();
    } catch (IOException ex) {
      return 0;
    }
  }

  private static void writeOutboxMetaStrict(
      Path zipFile,
      String sha256,
      String receiptId,
      String runId,
      String attemptId,
      long createdAtEpochMs)
      throws IOException {
    String json =
        "{\n"
            + "  \"zipFileName\": "
            + FluxJson.quote(zipFile.getFileName().toString())
            + ",\n"
            + "  \"sha256\": "
            + FluxJson.quote(sha256)
            + ",\n"
            + "  \"receiptId\": "
            + FluxJson.quote(receiptId != null ? receiptId : "")
            + ",\n"
            + "  \"runId\": "
            + FluxJson.quote(runId != null ? runId : "")
            + ",\n"
            + "  \"attemptId\": "
            + FluxJson.quote(attemptId != null ? attemptId : "")
            + ",\n"
            + "  \"createdAtEpochMs\": "
            + createdAtEpochMs
            + "\n}\n";
    LocalFileSupport.writeStringAtomic(
        zipFile.resolveSibling(zipFile.getFileName().toString() + ".meta.json"), json, true);
  }

  /** Outcome of a targeted missing-artifact retry for one saved receipt ({@code TRAY-UX-10}). */
  public record RetryMissingResult(
      RunReceiptStore.RunReceipt receipt, boolean recoveredAny, String summary) {}

  /**
   * Retries only artifacts marked {@code MISSING} or {@code FAILED} (or pending FMS pit sync) for
   * {@code receipt}. Skips already-verified artifacts and performs zero robot SSH when only laptop
   * or archive/upload outputs are missing. Enforces Enabled/FMS lockout whenever the robot is
   * needed.
   */
  public RetryMissingResult retryMissingForReceipt(
      RunReceiptStore.RunReceipt receipt,
      Path localDsLogDir,
      Path outputLogsDir,
      RobotFileOps robot)
      throws IOException {
    Objects.requireNonNull(receipt, "receipt must not be null");
    Path targetDir =
        outputLogsDir != null ? outputLogsDir : hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);

    boolean pendingFmsPitSync =
        "FMS_FIELD_CAPTURE".equals(receipt.kind())
            && (receipt.robotLogs().state() == RunReceiptStore.ArtifactState.PENDING
                || receipt.archive().state() == RunReceiptStore.ArtifactState.PENDING);
    if (pendingFmsPitSync) {
      Objects.requireNonNull(robot, "robot must not be null");
      FmsSyncResult sync = syncPendingFmsRunsDetailed(robot, targetDir, Set.of(receipt.runId()));
      for (CompletedRunBundle b : sync.synced()) {
        if (receipt.runId().equals(b.runId()) && b.zipArchive() != null) {
          RunReceiptStore.RunReceipt updated =
              new RunReceiptStore.RunReceipt(
                  receipt.receiptId(),
                  receipt.runId(),
                  receipt.attemptId(),
                  receipt.kind(),
                  receipt.robotId(),
                  receipt.preset(),
                  receipt.createdAtEpochMs(),
                  clockMs.getAsLong(),
                  new RunReceiptStore.ArtifactStatus(
                      RunReceiptStore.ArtifactState.VERIFIED, "Synced during pit retry"),
                  receipt.laptopLogs(),
                  receipt.audio(),
                  b.systemSnapshot() != null
                      ? new RunReceiptStore.ArtifactStatus(
                          RunReceiptStore.ArtifactState.VERIFIED, "Captured during pit retry")
                      : receipt.snapshot(),
                  new RunReceiptStore.ArtifactStatus(
                      RunReceiptStore.ArtifactState.VERIFIED, "ZIP verified"),
                  new RunReceiptStore.ArtifactStatus(
                      RunReceiptStore.ArtifactState.VERIFIED,
                      "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)"),
                  RunReceiptStore.isMissingOrFailed(receipt.audio()),
                  false,
                  RunReceiptStore.isMissingOrFailed(receipt.audio())
                      ? "Audio is missing or empty; retry anytime on this laptop."
                      : "No retry needed.",
                  "",
                  b.zipArchive().getFileName().toString(),
                  false,
                  receipt.matchLabel(),
                  receipt.note(),
                  receipt.linkedVideoPath());
          if (receiptStore != null) {
            receiptStore.save(updated);
          }
          return new RetryMissingResult(
              updated, true, "Synced pending FMS run to " + b.zipArchive().getFileName());
        }
      }
      String reason =
          sync.skippedReasons().stream()
              .filter(s -> s.startsWith(receipt.runId() + ":"))
              .findFirst()
              .orElse("Still waiting for matching robot logs in pit.");
      RunReceiptStore.RunReceipt stillPending =
          new RunReceiptStore.RunReceipt(
              receipt.receiptId(),
              receipt.runId(),
              receipt.attemptId(),
              receipt.kind(),
              receipt.robotId(),
              receipt.preset(),
              receipt.createdAtEpochMs(),
              clockMs.getAsLong(),
              receipt.robotLogs(),
              receipt.laptopLogs(),
              receipt.audio(),
              receipt.snapshot(),
              receipt.archive(),
              receipt.upload(),
              true,
              true,
              "Retry in the pit when robot is powered on, connected, Disabled, and off FMS.",
              LocalFileSupport.sanitizeLine(reason),
              receipt.zipFileName(),
              false,
              receipt.matchLabel(),
              receipt.note(),
              receipt.linkedVideoPath());
      if (receiptStore != null) {
        receiptStore.save(stillPending);
      }
      return new RetryMissingResult(stillPending, false, reason);
    }

    boolean needRobotLogs = RunReceiptStore.isMissingOrFailed(receipt.robotLogs());
    boolean needSnapshot = RunReceiptStore.isMissingOrFailed(receipt.snapshot());
    boolean needLaptopLogs = RunReceiptStore.isMissingOrFailed(receipt.laptopLogs());
    boolean needAudio = RunReceiptStore.isMissingOrFailed(receipt.audio());
    boolean needArchive = RunReceiptStore.isMissingOrFailed(receipt.archive());
    boolean needUpload = RunReceiptStore.isMissingOrFailed(receipt.upload());
    boolean needRobot = needRobotLogs || needSnapshot;
    if (!needRobotLogs
        && !needSnapshot
        && !needLaptopLogs
        && !needAudio
        && !needArchive
        && !needUpload) {
      return new RetryMissingResult(receipt, false, "Nothing missing for this run.");
    }

    RobotSafetyLockout.TransferLease lease = null;
    Path tempStageRoot = null;
    try {
      if (needRobot) {
        Objects.requireNonNull(robot, "robot must not be null");
        lease = lockout.beginTransferLeaseOrThrow("retryMissing:" + receipt.runId());
        robot.assertRobotDisabledForTransfer("retryMissing:" + receipt.runId());
      }
      tempStageRoot = Files.createTempDirectory("fluxtray-retry-missing-");
      Path fetchedDir = Files.createDirectories(tempStageRoot.resolve("fetched"));
      List<String> recovered = new ArrayList<>();
      List<String> notes = new ArrayList<>();
      List<RemoteLogEntry> newlySynced = List.of();
      List<Path> consumedSpools = List.of();
      boolean addedFiles = false;

      RunReceiptStore.ArtifactStatus robotLogs = receipt.robotLogs();
      RunReceiptStore.ArtifactStatus laptopLogs = receipt.laptopLogs();
      RunReceiptStore.ArtifactStatus audio = receipt.audio();
      RunReceiptStore.ArtifactStatus snapshot = receipt.snapshot();
      RunReceiptStore.ArtifactStatus archive = receipt.archive();
      RunReceiptStore.ArtifactStatus upload = receipt.upload();
      String zipName = receipt.zipFileName() != null ? receipt.zipFileName().trim() : "";

      if (needRobotLogs) {
        List<RemoteLogEntry> unsynced = findUnsyncedRemoteLogs(robot);
        if (!unsynced.isEmpty()) {
          robot.downloadSelectedLogs(unsynced, fetchedDir);
          int landed = countLandedRemoteFiles(unsynced, fetchedDir);
          if (landed == unsynced.size()) {
            robotLogs =
                new RunReceiptStore.ArtifactStatus(
                    RunReceiptStore.ArtifactState.VERIFIED,
                    landed + " missing robot file(s) downloaded");
            newlySynced = unsynced;
            recovered.add("robot logs");
            addedFiles = true;
          } else {
            robotLogs =
                new RunReceiptStore.ArtifactStatus(
                    RunReceiptStore.ArtifactState.MISSING,
                    "Downloaded " + landed + " of " + unsynced.size() + " missing robot file(s)");
            notes.add("Only " + landed + "/" + unsynced.size() + " robot files landed.");
          }
        } else {
          notes.add("No unsynced robot logs currently on robot.");
        }
      }

      if (needSnapshot) {
        String rawSnap = captureSystemSnapshotNonFatal(robot);
        if (!rawSnap.isBlank() && !rawSnap.startsWith("# system-snapshot capture failed")) {
          Files.writeString(
              fetchedDir.resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME),
              rawSnap,
              StandardCharsets.UTF_8);
          snapshot =
              new RunReceiptStore.ArtifactStatus(
                  RunReceiptStore.ArtifactState.VERIFIED, "system-snapshot.txt captured on retry");
          recovered.add("snapshot");
          addedFiles = true;
        } else {
          notes.add("System snapshot capture still failed.");
        }
      }

      if (needLaptopLogs) {
        long anchorMs =
            receipt.createdAtEpochMs() > 0L ? receipt.createdAtEpochMs() : clockMs.getAsLong();
        int copied =
            DsLogWindow.copyWindowedLocalDsLogs(
                localDsLogDir, fetchedDir, anchorMs, 0L, 0L, localZone);
        if (copied > 0) {
          laptopLogs =
              new RunReceiptStore.ArtifactStatus(
                  RunReceiptStore.ArtifactState.VERIFIED, copied + " DS log file(s) copied");
          recovered.add("laptop logs");
          addedFiles = true;
        } else if (localDsLogDir == null || !Files.isDirectory(localDsLogDir)) {
          notes.add("Driver Station log folder not present.");
        } else {
          notes.add("No matching .dslog/.dsevents found in window.");
        }
      }

      if (needAudio) {
        Path matchedSpool = findMatchingAudioSpool(receipt.createdAtEpochMs());
        if (matchedSpool != null) {
          Path spoolWav = matchedSpool.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME);
          if (Files.isRegularFile(spoolWav) && Files.size(spoolWav) > 44L) {
            copySpoolAudioIntoRunDir(matchedSpool, fetchedDir);
            audio =
                new RunReceiptStore.ArtifactStatus(
                    RunReceiptStore.ArtifactState.VERIFIED, "Recovered from audio spool");
            consumedSpools = List.of(matchedSpool);
            recovered.add("audio");
            addedFiles = true;
          } else if (Files.isRegularFile(spoolWav)) {
            long emptySize = Files.size(spoolWav);
            String detail = "mentor-audio.wav is empty (" + emptySize + " B, no PCM samples)";
            audio =
                new RunReceiptStore.ArtifactStatus(RunReceiptStore.ArtifactState.MISSING, detail);
            notes.add("Pending audio spool " + detail + ".");
          } else {
            notes.add("Pending audio spool is missing mentor-audio.wav.");
          }
        } else {
          notes.add("No matching pending audio spool found.");
        }
      }

      Path existingZip = resolveSafeExistingZip(targetDir, zipName);
      if (existingZip == null) {
        existingZip = resolveSafeExistingZip(logsOutboxDir, zipName);
      }
      if (addedFiles) {
        Path mergedDir = Files.createDirectories(tempStageRoot.resolve("merged"));
        String rootFolder =
            (receipt.runId() != null && !receipt.runId().isBlank())
                ? receipt.runId().replaceAll("[^A-Za-z0-9._-]", "_")
                : "run_" + clockMs.getAsLong();
        if (existingZip != null) {
          String detectedRoot = extractZipSafely(existingZip, mergedDir);
          if (detectedRoot != null && !detectedRoot.isBlank()) {
            rootFolder = detectedRoot;
          }
        }
        copyTreeInto(fetchedDir, mergedDir);
        if (!Files.isRegularFile(mergedDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME))) {
          Map<String, String> rMeta = RunMetaJson.readDownloadedRobotMeta(mergedDir);
          RunMetaJson.TrayRunMetadata trayMeta =
              RunMetaJson.buildTrayRunMetadata(
                  receipt.runId(),
                  receipt.robotId(),
                  "",
                  "",
                  rMeta,
                  Map.of(),
                  needRobot ? robot : null,
                  false,
                  "COMPLETE",
                  0,
                  "NO DATA");
          RunMetaJson.writeTrayRunMeta(mergedDir, trayMeta);
        }
        Path tempZip = tempStageRoot.resolve("rebuilt.zip");
        List<String> writtenEntries = writeDirectoryToZip(mergedDir, rootFolder, tempZip);
        String expectedSha = LocalFileSupport.sha256Hex(tempZip);
        zipVerifier.verify(tempZip, expectedSha, writtenEntries);

        Files.createDirectories(targetDir);
        Path finalZip;
        if (existingZip != null) {
          Path backup = tempStageRoot.resolve("existing.zip.bak");
          Files.copy(existingZip, backup, StandardCopyOption.REPLACE_EXISTING);
          try {
            finalZip =
                publishCompletedZip(tempZip, targetDir, existingZip.getFileName().toString(), true);
            zipVerifier.verify(finalZip, expectedSha, writtenEntries);
          } catch (IOException | RuntimeException pubEx) {
            try {
              Files.copy(backup, existingZip, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException restoreEx) {
              pubEx.addSuppressed(restoreEx);
            }
            throw pubEx;
          }
        } else {
          String baseName =
              (!zipName.isBlank()
                      && !zipName.contains("/")
                      && !zipName.contains("\\")
                      && !zipName.contains(".."))
                  ? zipName
                  : defaultZipFileName(receipt.robotId(), clockMs.getAsLong(), localZone);
          finalZip = publishCompletedZip(tempZip, targetDir, baseName, false);
          try {
            zipVerifier.verify(finalZip, expectedSha, writtenEntries);
          } catch (IOException | RuntimeException verifyEx) {
            Files.deleteIfExists(finalZip);
            throw verifyEx;
          }
        }
        zipName = finalZip.getFileName().toString();
        archive =
            new RunReceiptStore.ArtifactStatus(
                RunReceiptStore.ArtifactState.VERIFIED,
                writtenEntries.size() + " entry ZIP verified");
        upload =
            new RunReceiptStore.ArtifactStatus(
                RunReceiptStore.ArtifactState.VERIFIED,
                "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
        if (!newlySynced.isEmpty()) {
          ledger.recordSynced(newlySynced);
        }
        for (Path sp : consumedSpools) {
          deleteRecursivelyQuietly(sp);
        }
      } else if (needUpload && !needArchive && existingZip != null) {
        try (ZipFile zf = new ZipFile(existingZip.toFile())) {
          if (zf.size() > 0) {
            upload =
                new RunReceiptStore.ArtifactStatus(
                    RunReceiptStore.ArtifactState.VERIFIED,
                    "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
            recovered.add("upload");
          }
        }
      } else if ((needArchive || needUpload) && existingZip == null) {
        notes.add(
            "Original ZIP not found on disk; run a manual pull if robot logs are still on robot.");
      }

      boolean stillNeedsRobot =
          RunReceiptStore.isMissingOrFailed(robotLogs)
              || RunReceiptStore.isMissingOrFailed(snapshot);
      boolean stillNeedsAttention =
          stillNeedsRobot
              || RunReceiptStore.isMissingOrFailed(archive)
              || RunReceiptStore.isMissingOrFailed(upload)
              || RunReceiptStore.isMissingOrFailed(audio)
              || laptopLogs.state() == RunReceiptStore.ArtifactState.FAILED
              || (needLaptopLogs && RunReceiptStore.isMissingOrFailed(laptopLogs));
      String retryWhen =
          !stillNeedsAttention
              ? "No retry needed."
              : (stillNeedsRobot
                  ? "Retry when robot is powered on, connected, Disabled, and off FMS."
                  : "Retry anytime on this laptop (robot power not needed).");
      String errSummary =
          !stillNeedsAttention
              ? ""
              : LocalFileSupport.sanitizeLine(
                  notes.isEmpty() ? receipt.errorSummary() : String.join(" ", notes));
      RunReceiptStore.RunReceipt updated =
          new RunReceiptStore.RunReceipt(
              receipt.receiptId(),
              receipt.runId(),
              receipt.attemptId(),
              receipt.kind(),
              receipt.robotId(),
              receipt.preset(),
              receipt.createdAtEpochMs(),
              clockMs.getAsLong(),
              robotLogs,
              laptopLogs,
              audio,
              snapshot,
              archive,
              upload,
              stillNeedsAttention,
              stillNeedsRobot,
              retryWhen,
              errSummary,
              zipName,
              false,
              receipt.matchLabel(),
              receipt.note(),
              receipt.linkedVideoPath());
      if (receiptStore != null) {
        receiptStore.save(updated);
      }
      String summary =
          !recovered.isEmpty()
              ? "Recovered: "
                  + String.join(", ", recovered)
                  + (stillNeedsAttention ? " (some items still missing)." : ".")
              : (notes.isEmpty() ? "No missing files were recovered." : String.join(" ", notes));
      return new RetryMissingResult(updated, !recovered.isEmpty(), summary);
    } finally {
      if (lease != null) {
        lease.close();
      }
      deleteRecursivelyQuietly(tempStageRoot);
    }
  }

  private static Path resolveSafeExistingZip(Path targetDir, String zipName) {
    if (targetDir == null
        || zipName == null
        || zipName.isBlank()
        || zipName.contains("/")
        || zipName.contains("\\")
        || zipName.contains("..")) {
      return null;
    }
    Path root = targetDir.toAbsolutePath().normalize();
    Path candidate = root.resolve(zipName).normalize();
    return candidate.startsWith(root) && Files.isRegularFile(candidate) ? candidate : null;
  }

  private Path findMatchingAudioSpool(long receiptCreatedMs) throws IOException {
    List<Path> spools = listPendingAudioSpoolDirs();
    if (spools.isEmpty()) {
      return null;
    }
    if (receiptCreatedMs <= 0L) {
      return spools.size() == 1 ? spools.get(0) : null;
    }
    long maxDeltaMs = 10L * 60_000L;
    Path best = null;
    long bestDelta = Long.MAX_VALUE;
    for (Path spool : spools) {
      long[] epochs =
          readAudioSyncEpochs(spool.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME));
      long ref = epochs[1] > 0L ? epochs[1] : epochs[0];
      if (ref <= 0L) {
        continue;
      }
      long delta = Math.abs(ref - receiptCreatedMs);
      if (delta <= maxDeltaMs && delta < bestDelta) {
        bestDelta = delta;
        best = spool;
      }
    }
    return best;
  }

  private static String extractZipSafely(Path zipPath, Path destDir) throws IOException {
    Path normDest = destDir.toAbsolutePath().normalize();
    String singleRoot = null;
    boolean multipleRoots = false;
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      Enumeration<? extends ZipEntry> entries = zf.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        String rawName = e.getName();
        if (rawName.contains("\\") || rawName.startsWith("/")) {
          throw new IOException("Unsafe ZIP entry path: " + rawName);
        }
        Path rawOut = normDest.resolve(rawName).normalize();
        if (!rawOut.startsWith(normDest) || (!e.isDirectory() && rawOut.equals(normDest))) {
          throw new IOException("Unsafe ZIP entry path: " + rawName);
        }
        for (String seg : rawName.split("/")) {
          if ("..".equals(seg)) {
            throw new IOException("Unsafe ZIP entry path: " + rawName);
          }
        }
        if (e.isDirectory()) {
          continue;
        }
        int slash = rawName.indexOf('/');
        if (slash <= 0) {
          multipleRoots = true;
          continue;
        }
        String prefix = rawName.substring(0, slash);
        if (".".equals(prefix) || "..".equals(prefix) || !prefix.matches("[A-Za-z0-9._-]+")) {
          multipleRoots = true;
          continue;
        }
        if (singleRoot == null) {
          singleRoot = prefix;
        } else if (!singleRoot.equals(prefix)) {
          multipleRoots = true;
        }
      }
      String stripPrefix = (!multipleRoots && singleRoot != null) ? singleRoot + "/" : "";
      entries = zf.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        if (e.isDirectory()) {
          continue;
        }
        String rel =
            !stripPrefix.isEmpty() && e.getName().startsWith(stripPrefix)
                ? e.getName().substring(stripPrefix.length())
                : e.getName();
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains("\\")) {
          throw new IOException("Unsafe ZIP entry path: " + e.getName());
        }
        Path out = normDest.resolve(rel).normalize();
        if (!out.startsWith(normDest) || out.equals(normDest)) {
          throw new IOException("Unsafe ZIP entry path: " + e.getName());
        }
        Files.createDirectories(out.getParent());
        try (InputStream in = zf.getInputStream(e)) {
          Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
    return multipleRoots ? null : singleRoot;
  }

  private static void copyTreeInto(Path srcDir, Path dstDir) throws IOException {
    try (Stream<Path> walk = Files.walk(srcDir)) {
      for (Path p : walk.filter(Files::isRegularFile).toList()) {
        Path rel = srcDir.relativize(p);
        Path target = dstDir.resolve(rel);
        Files.createDirectories(target.getParent());
        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  /**
   * Competition FMS Step 1 ("Capture on Field"): Saves spooled/active {@code mentor-audio.wav},
   * windowed {@code .dslog}/{@code .dsevents}, and atomic {@link
   * FluxContracts#TRAY_RUN_META_FILENAME} ({@code PENDING_ROBOT_LOGS}) into durable local storage
   * ({@link #pendingFmsDir()}) with zero robot network access.
   */
  public CompletedRunBundle captureFieldSideFmsRun(
      String runId, String robotName, String gitSha, String configSha, Path localDsLogDir)
      throws IOException {
    return captureFieldSideFmsRun(runId, robotName, gitSha, configSha, localDsLogDir, 0L, 0L);
  }

  /**
   * Competition FMS Step 1 with explicit observed match start/end epoch bounds for accurate {@code
   * .dslog} filtering and pit-side robot log matching across auto-to-teleop transitions.
   */
  public CompletedRunBundle captureFieldSideFmsRun(
      String runId,
      String robotName,
      String gitSha,
      String configSha,
      Path localDsLogDir,
      long observedStartEpochMs,
      long observedEndEpochMs)
      throws IOException {
    return captureFieldSideFmsRun(
        runId,
        robotName,
        gitSha,
        configSha,
        localDsLogDir,
        observedStartEpochMs,
        observedEndEpochMs,
        true);
  }

  CompletedRunBundle captureFieldSideFmsRun(
      String runId,
      String robotName,
      String gitSha,
      String configSha,
      Path localDsLogDir,
      long observedStartEpochMs,
      long observedEndEpochMs,
      boolean flushActiveAudio)
      throws IOException {
    long nowMs = clockMs.getAsLong();
    long audioEnableMs = flushActiveAudio ? audioRecorder.enableStartEpochMs() : 0L;
    long audioDisableMs = flushActiveAudio ? audioRecorder.disableStartEpochMs() : 0L;
    // If a new enable was observed while audioRecorder is still in the prior run's post-disable
    // debrief (disableStartEpochMs > 0), flush that finished run without touching a new recording.
    boolean flushPriorDebrief =
        !flushActiveAudio
            && audioRecorder.isRecording()
            && audioRecorder.disableStartEpochMs() > 0L;
    if ((flushActiveAudio && audioRecorder.isRecording()) || flushPriorDebrief) {
      audioRecorder.flushToSpool(pendingAudioSpoolDir);
    }
    List<Path> existingSpoolDirs =
        filterSpoolsForFmsCapture(
            listPendingAudioSpoolDirs(), observedEndEpochMs, flushActiveAudio);
    Files.createDirectories(pendingFmsDir);
    Path runDir = FmsPitSync.resolveUniqueRunDir(pendingFmsDir, runId);
    String effectiveRunId = runDir.getFileName().toString();
    boolean committed = false;
    try {
      Files.createDirectories(runDir);
      DrainedAudio drained =
          copySpoolsOrFlushAudio(
              existingSpoolDirs, runDir, audioEnableMs, audioDisableMs, flushActiveAudio);
      long[] bounds =
          FmsPitSync.combineValidEpochs(
              observedStartEpochMs,
              observedEndEpochMs,
              drained.earliestEnableMs(),
              drained.latestDisableMs(),
              audioEnableMs,
              audioDisableMs);
      long winStart =
          bounds[0] > 0L ? bounds[0] : (DsLogWindow.isYearAtLeast2025(nowMs) ? nowMs : 0L);
      long winEnd = bounds[1] > 0L ? bounds[1] : winStart;

      DsLogWindow.copyWindowedLocalDsLogs(
          localDsLogDir, runDir, nowMs, winStart, winEnd, localZone);

      RunMetaJson.TrayRunMetadata meta =
          RunMetaJson.buildTrayRunMetadata(
              effectiveRunId,
              robotName,
              gitSha,
              configSha,
              Map.of(),
              Map.of(),
              null,
              true,
              FmsPitSync.PENDING_STATUS,
              0,
              "NO DATA",
              winStart,
              winEnd,
              nowMs);
      RunMetaJson.writeTrayRunMeta(runDir, meta);
      committed = true;
    } finally {
      if (!committed) {
        deleteRecursivelyQuietly(runDir);
      }
    }
    for (Path sp : existingSpoolDirs) {
      deleteRecursivelyQuietly(sp);
    }
    recordFmsFieldCaptureReceipt(effectiveRunId, runDir, robotName);
    return new CompletedRunBundle(
        effectiveRunId, runDir, null, FmsPitSync.PENDING_STATUS, null, List.of());
  }

  /** Counts pending {@code PENDING_ROBOT_LOGS} folders without touching the robot over SSH. */
  public int countPendingFmsRuns(Path outputLogsDir) throws IOException {
    Path targetLogs =
        outputLogsDir != null ? outputLogsDir : hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);
    return FmsPitSync.discoverPendingRuns(localZone, pendingFmsDir, targetLogs).size();
  }

  /** Competition FMS Step 2 ("Sync in Pit") publishing to {@code <hub>/logs}. */
  public List<CompletedRunBundle> syncPendingFmsRuns(RobotFileOps robot) throws IOException {
    return syncPendingFmsRunsDetailed(robot, null).synced();
  }

  /** Competition FMS Step 2 publishing completed ZIPs into {@code outputLogsDir}. */
  public List<CompletedRunBundle> syncPendingFmsRuns(RobotFileOps robot, Path outputLogsDir)
      throws IOException {
    return syncPendingFmsRunsDetailed(robot, outputLogsDir).synced();
  }

  /**
   * Competition FMS Step 2 ("Sync in Pit"): probes remote logs once, matches telemetry logs ({@code
   * .wpilog}/{@code .hoot}) to each pending run without cross-contamination, downloads only the
   * matched subset plus shared auxiliary files once, publishes each ZIP from staging, and marks a
   * pending run {@code COMPLETE} (and updates {@link SyncedLedger}) strictly after publication.
   */
  public FmsSyncResult syncPendingFmsRunsDetailed(RobotFileOps robot, Path outputLogsDir)
      throws IOException {
    return syncPendingFmsRunsDetailed(robot, outputLogsDir, Set.of());
  }

  private FmsSyncResult syncPendingFmsRunsDetailed(
      RobotFileOps robot, Path outputLogsDir, Set<String> skipReceiptRunIds) throws IOException {
    Objects.requireNonNull(robot, "robot must not be null");
    RobotSafetyLockout.TransferLease lease =
        lockout.beginTransferLeaseOrThrow("syncPendingFmsRuns");
    Path sharedStage = null;
    try (lease) {
      Path targetLogs =
          outputLogsDir != null ? outputLogsDir : hubRootDir.resolve(DEFAULT_LOGS_SUBDIR_NAME);
      List<FmsPitSync.PendingRun> pendingRuns =
          FmsPitSync.discoverPendingRuns(localZone, pendingFmsDir, targetLogs);
      if (pendingRuns.isEmpty()) {
        return new FmsSyncResult(List.of(), 0, List.of());
      }
      robot.assertRobotDisabledForTransfer("syncPendingFmsRuns");

      List<RemoteLogEntry> allRemote = robot.listRemoteLogEntries();
      Set<String> unsyncedPaths = new LinkedHashSet<>();
      for (RemoteLogEntry entry : ledger.findUnsynced(allRemote)) {
        unsyncedPaths.add(entry.remoteFullPath());
      }
      RobotFileOps.IdentityResolution identity = robot.inspectRobotIdentity();
      if (!identity.error().isEmpty()) {
        notifications.notify("WARN", "FluxTray Robot Identity Warning", identity.error());
        List<String> reasons = new ArrayList<>();
        for (FmsPitSync.PendingRun pending : pendingRuns) {
          reasons.add(pending.runId() + ": robot identity invalid (" + identity.error() + ")");
        }
        return new FmsSyncResult(List.of(), pendingRuns.size(), List.copyOf(reasons));
      }
      String normConnected =
          FluxContracts.isKnownRobotId(identity.robotId())
              ? FluxContracts.normalizeRobotId(identity.robotId())
              : null;
      FmsPitSync.MatchPlan plan =
          FmsPitSync.planMatches(pendingRuns, allRemote, unsyncedPaths, normConnected);
      if (plan.allToDownload().isEmpty()) {
        return new FmsSyncResult(
            List.of(), pendingRuns.size(), List.copyOf(plan.skipReasons().values()));
      }

      sharedStage = Files.createTempDirectory("fluxtray-fms-sync-");
      Path sharedRobotLogsDir = sharedStage.resolve("robot-logs");
      Files.createDirectories(sharedRobotLogsDir);
      robot.downloadSelectedLogs(plan.allToDownload(), sharedRobotLogsDir);
      archiveRemoteTunedSnapshotIfPresent(robot, sharedRobotLogsDir);
      String rawSnapshot = captureSystemSnapshotNonFatal(robot);
      FluxSystemSnapshot snapshot = FluxSystemSnapshot.parse(rawSnapshot);
      List<WatchDecision> decisions = snapshot.evaluate();
      String verdict = snapshot.verdictSummary(decisions);

      List<CompletedRunBundle> synced = new ArrayList<>();
      List<String> allSkipReasons = new ArrayList<>(plan.skipReasons().values());
      for (int i = 0; i < pendingRuns.size(); i++) {
        FmsPitSync.PendingRun pending = pendingRuns.get(i);
        List<RemoteLogEntry> matchedTelemetry = plan.telemetryByRunDir().get(pending.runDir());
        if (matchedTelemetry == null || matchedTelemetry.isEmpty()) {
          continue;
        }
        Path runDir = pending.runDir();
        Path runStage = sharedStage.resolve("bundle-" + i);
        copyDirectoryContentsExcludingMarker(runDir, runStage);
        copyMatchedRobotArtifacts(
            sharedRobotLogsDir, runStage, matchedTelemetry, plan.sharedAuxiliary(), rawSnapshot);

        Map<String, String> robotMeta = RunMetaJson.readDownloadedRobotMeta(runStage);
        String metaMismatch = checkRobotMetaConsistency(pending, robotMeta, normConnected);
        if (metaMismatch != null) {
          allSkipReasons.add(pending.runId() + ": " + metaMismatch);
          continue;
        }
        RunMetaJson.TrayRunMetadata merged =
            RunMetaJson.buildTrayRunMetadata(
                pending.runId(),
                pending.fieldMeta().get("robotId"),
                pending.fieldMeta().get("gitSha"),
                pending.fieldMeta().get(FluxContracts.CONFIG_SHA256_KEY),
                robotMeta,
                pending.fieldMeta(),
                robot,
                true,
                FmsPitSync.COMPLETE_STATUS,
                decisions.size(),
                verdict,
                pending.windowStartMs() > 0L ? pending.windowStartMs() : 0L,
                pending.windowEndMs() > 0L ? pending.windowEndMs() : 0L,
                pending.capturedAtMs());
        RunMetaJson.writeTrayRunMeta(runStage, merged);

        Path tempZip = sharedStage.resolve("fms_" + i + ".zip");
        List<String> writtenEntries =
            writeDirectoryToZip(runStage, runDir.getFileName().toString(), tempZip);
        String expectedSha = LocalFileSupport.sha256Hex(tempZip);
        long zipTs = pending.windowStartMs() > 0L ? pending.windowStartMs() : clockMs.getAsLong();
        String baseZipName = defaultZipFileName(merged.contract().robotId(), zipTs, localZone);

        Path zipPath =
            findAlreadyVerifiedPublishedZip(runDir, targetLogs, baseZipName, writtenEntries);
        if (zipPath == null) {
          zipPath = publishCompletedZip(tempZip, targetLogs, baseZipName, false);
          writePublishedZipMarkerQuietly(runDir, zipPath.getFileName().toString(), expectedSha);
          try {
            zipVerifier.verify(zipPath, expectedSha, writtenEntries);
          } catch (IOException | RuntimeException verifyEx) {
            try {
              Files.deleteIfExists(zipPath);
            } catch (IOException delEx) {
              verifyEx.addSuppressed(delEx);
            }
            try {
              Files.deleteIfExists(runDir.resolve(PUBLISHED_ZIP_MARKER_FILE));
            } catch (IOException delEx) {
              verifyEx.addSuppressed(delEx);
            }
            throw verifyEx;
          }
        }

        copyMatchedRobotArtifacts(
            sharedRobotLogsDir, runDir, matchedTelemetry, plan.sharedAuxiliary(), rawSnapshot);
        RunMetaJson.writeTrayRunMeta(runDir, merged);
        Files.deleteIfExists(runDir.resolve(PUBLISHED_ZIP_MARKER_FILE));

        List<RemoteLogEntry> syncedEntries = new ArrayList<>(matchedTelemetry);
        syncedEntries.addAll(plan.sharedAuxiliary());
        ledger.recordSynced(syncedEntries);
        if (!skipReceiptRunIds.contains(pending.runId())) {
          recordFmsSyncReceipt(
              pending, merged, matchedTelemetry, zipPath, writtenEntries.size(), rawSnapshot);
        }
        synced.add(
            new CompletedRunBundle(
                pending.runId(), runDir, zipPath, FmsPitSync.COMPLETE_STATUS, snapshot, decisions));
      }
      return new FmsSyncResult(
          Collections.unmodifiableList(synced),
          pendingRuns.size() - synced.size(),
          Collections.unmodifiableList(allSkipReasons));
    } finally {
      deleteRecursivelyQuietly(sharedStage);
    }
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

  private static List<String> writeDirectoryToZip(Path runDir, Path tempZipFile)
      throws IOException {
    return writeDirectoryToZip(runDir, runDir.getFileName().toString(), tempZipFile);
  }

  private static List<String> writeDirectoryToZip(
      Path runDir, String rootFolderName, Path tempZipFile) throws IOException {
    String rootPrefix = rootFolderName + "/";
    List<String> written = new ArrayList<>();
    try (OutputStream fos = Files.newOutputStream(tempZipFile);
        ZipOutputStream zos = new ZipOutputStream(fos, StandardCharsets.UTF_8);
        Stream<Path> walk = Files.walk(runDir)) {
      for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
        String rel = runDir.relativize(p).toString().replace('\\', '/');
        String entryName = rootPrefix + rel;
        written.add(entryName);
        ZipEntry entry = new ZipEntry(entryName);
        entry.setLastModifiedTime(Files.getLastModifiedTime(p));
        zos.putNextEntry(entry);
        Files.copy(p, zos);
        zos.closeEntry();
      }
      zos.finish();
    }
    return written;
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

  private record DrainedAudio(
      long enableMs, long disableMs, long earliestEnableMs, long latestDisableMs) {}

  private DrainedAudio copySpoolsOrFlushAudio(
      List<Path> existingSpoolDirs,
      Path destRunDir,
      long initialEnableMs,
      long initialDisableMs,
      boolean allowFlushActive)
      throws IOException {
    long enableMs = initialEnableMs;
    long disableMs = initialDisableMs;
    long earliestEnable = initialEnableMs > 0L ? initialEnableMs : Long.MAX_VALUE;
    long latestDisable = initialDisableMs > 0L ? initialDisableMs : 0L;
    if (!existingSpoolDirs.isEmpty()) {
      copySpoolAudioIntoRunDir(existingSpoolDirs.get(existingSpoolDirs.size() - 1), destRunDir);
      for (int i = 0; i < existingSpoolDirs.size(); i++) {
        Path sp = existingSpoolDirs.get(i);
        boolean isLast = i == existingSpoolDirs.size() - 1;
        Path dest =
            isLast ? destRunDir : destRunDir.resolve("prior-audio").resolve(sp.getFileName());
        if (!isLast) {
          copySpoolAudioIntoRunDir(sp, dest);
        }
        long[] epochs =
            readAudioSyncEpochs(dest.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME));
        if (epochs[0] > 0L) {
          earliestEnable = Math.min(earliestEnable, epochs[0]);
          if (isLast && enableMs <= 0L) {
            enableMs = epochs[0];
          }
        }
        if (epochs[1] > 0L) {
          latestDisable = Math.max(latestDisable, epochs[1]);
          if (isLast && disableMs <= 0L) {
            disableMs = epochs[1];
          }
        }
      }
    } else if (allowFlushActive) {
      audioRecorder.flushAudioFile(destRunDir);
    }
    return new DrainedAudio(
        enableMs, disableMs, earliestEnable == Long.MAX_VALUE ? 0L : earliestEnable, latestDisable);
  }

  private static List<Path> filterSpoolsForFmsCapture(
      List<Path> spools, long observedEndEpochMs, boolean flushActiveAudio) {
    if (flushActiveAudio || !DsLogWindow.isYearAtLeast2025(observedEndEpochMs)) {
      return spools;
    }
    List<Path> kept = new ArrayList<>();
    for (Path sp : spools) {
      long en = readAudioSyncEpochs(sp.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME))[0];
      if (!DsLogWindow.isYearAtLeast2025(en) || en <= observedEndEpochMs + 1_000L) {
        kept.add(sp);
      }
    }
    return kept;
  }

  private static void copyMatchedRobotArtifacts(
      Path sharedRobotLogsDir,
      Path destDir,
      List<RemoteLogEntry> telemetry,
      List<RemoteLogEntry> sharedAux,
      String rawSnapshot)
      throws IOException {
    copySelectedRelativeFiles(sharedRobotLogsDir, destDir, telemetry);
    copySelectedRelativeFiles(sharedRobotLogsDir, destDir, sharedAux);
    Path sharedTuned = sharedRobotLogsDir.resolve("tuned-snapshot.txt");
    if (Files.isRegularFile(sharedTuned)) {
      Files.copy(
          sharedTuned, destDir.resolve("tuned-snapshot.txt"), StandardCopyOption.REPLACE_EXISTING);
    }
    Files.writeString(
        destDir.resolve(FluxContracts.SYSTEM_SNAPSHOT_FILENAME),
        rawSnapshot,
        StandardCharsets.UTF_8);
  }

  private static void copySelectedRelativeFiles(
      Path srcRoot, Path dstRoot, List<RemoteLogEntry> entries) throws IOException {
    Path normSrc = srcRoot.toAbsolutePath().normalize();
    Path normDst = dstRoot.toAbsolutePath().normalize();
    for (RemoteLogEntry entry : entries) {
      Path src = normSrc.resolve(entry.relativeKey()).normalize();
      Path dst = normDst.resolve(entry.relativeKey()).normalize();
      if (!src.startsWith(normSrc) || !dst.startsWith(normDst) || !Files.isRegularFile(src)) {
        continue;
      }
      Files.createDirectories(dst.getParent());
      Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void copyDirectoryContentsExcludingMarker(Path srcDir, Path dstDir)
      throws IOException {
    Files.createDirectories(dstDir);
    try (Stream<Path> s = Files.walk(srcDir)) {
      for (Path p : s.filter(Files::isRegularFile).toList()) {
        if (PUBLISHED_ZIP_MARKER_FILE.equals(p.getFileName().toString())) {
          continue;
        }
        Path rel = srcDir.relativize(p);
        Path target = dstDir.resolve(rel);
        Files.createDirectories(target.getParent());
        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static String checkRobotMetaConsistency(
      FmsPitSync.PendingRun pending, Map<String, String> robotMeta, String normConnected) {
    if (robotMeta == null || robotMeta.isEmpty()) {
      return null;
    }
    String rawMetaRobot = robotMeta.get("robotId");
    if (FluxContracts.isKnownRobotId(rawMetaRobot)) {
      String normMeta = FluxContracts.normalizeRobotId(rawMetaRobot);
      if (normConnected != null && !normMeta.equals(normConnected)) {
        return "robot run-meta.json says " + normMeta + " but connected robot is " + normConnected;
      }
      String rawExpected = pending.fieldMeta().get("robotId");
      if (FluxContracts.isKnownRobotId(rawExpected)) {
        String normExpected = FluxContracts.normalizeRobotId(rawExpected);
        if (!normMeta.equals(normExpected)) {
          return "robot run-meta.json says " + normMeta + " but field capture says " + normExpected;
        }
      }
    }
    String expMatch = pending.fieldMeta().get("matchNumber");
    String metaMatch = robotMeta.get("matchNumber");
    if (expMatch != null
        && !expMatch.isBlank()
        && metaMatch != null
        && !metaMatch.isBlank()
        && !expMatch.trim().equals(metaMatch.trim())) {
      return "matchNumber mismatch (field=" + expMatch.trim() + ", robot=" + metaMatch.trim() + ")";
    }
    return null;
  }

  private Path findAlreadyVerifiedPublishedZip(
      Path runDir, Path targetLogs, String baseZipName, List<String> requiredEntries) {
    Path marker = runDir.resolve(PUBLISHED_ZIP_MARKER_FILE);
    String markerFileName = null;
    if (Files.isRegularFile(marker)) {
      try {
        Map<String, String> m =
            FluxJson.parseFlatObject(Files.readString(marker, StandardCharsets.UTF_8));
        String fileName = FluxJson.optionalString(m, "zipFileName", "");
        String sha = FluxJson.optionalString(m, "sha256", "");
        if (!fileName.isBlank() && !sha.isBlank() && FmsPitSync.isSafeRunId(fileName)) {
          markerFileName = fileName;
          Path candidate = targetLogs.resolve(fileName);
          if (Files.isRegularFile(candidate)) {
            zipVerifier.verify(candidate, sha, requiredEntries);
            return candidate;
          }
        }
      } catch (IOException | IllegalArgumentException ignored) {
      }
    }
    if (baseZipName.equals(markerFileName)) {
      return null;
    }
    Path direct = targetLogs.resolve(baseZipName);
    if (Files.isRegularFile(direct)) {
      try {
        zipVerifier.verify(direct, null, requiredEntries);
        return direct;
      } catch (IOException ignored) {
      }
    }
    return null;
  }

  private static void writePublishedZipMarkerQuietly(Path runDir, String fileName, String sha256) {
    try {
      String json =
          "{\n  \"zipFileName\": "
              + FluxJson.quote(fileName)
              + ",\n  \"sha256\": "
              + FluxJson.quote(sha256)
              + "\n}\n";
      LocalFileSupport.writeStringAtomic(runDir.resolve(PUBLISHED_ZIP_MARKER_FILE), json, true);
    } catch (IOException ignored) {
    }
  }

  private void recordAudioReceipt(RunReceiptStore.ReceiptDraft draft, Path runStageDir) {
    recordAudioReceipt(draft, runStageDir, "", 1L, true);
  }

  private void recordAudioReceipt(
      RunReceiptStore.ReceiptDraft draft,
      Path runStageDir,
      String receiptKind,
      long audioEnableMs,
      boolean hadSpooledAudio) {
    if (draft == null) {
      return;
    }
    Path wav = runStageDir.resolve(MultiMicAudioRecorder.AUDIO_FILE_NAME);
    try {
      boolean exists = Files.isRegularFile(wav);
      long size = exists ? Files.size(wav) : -1L;
      boolean syncNoMic = isSyncExplicitlyNoMic(runStageDir);
      if (exists && size > 44L) {
        draft.audio(
            RunReceiptStore.ArtifactState.VERIFIED, "mentor-audio.wav (" + (size / 1024L) + " KB)");
      } else if (exists && size == 0L) {
        draft.audio(RunReceiptStore.ArtifactState.MISSING, "mentor-audio.wav is empty (0 B)");
      } else if (exists && size <= 44L && (hadSpooledAudio || audioEnableMs > 0L) && !syncNoMic) {
        draft.audio(
            RunReceiptStore.ArtifactState.MISSING,
            "mentor-audio.wav is empty (" + size + " B, no PCM samples)");
      } else if (!exists
          && hadSpooledAudio
          && Files.isRegularFile(runStageDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME))
          && !syncNoMic) {
        draft.audio(
            RunReceiptStore.ArtifactState.MISSING,
            "mentor-audio.wav missing (no audio samples recorded)");
      } else if (!audioRecorder.isMicAvailable() || syncNoMic) {
        draft.audio(RunReceiptStore.ArtifactState.SKIPPED, "No microphone attached");
      } else if ("MANUAL_PULL".equals(receiptKind) && audioEnableMs <= 0L && !hadSpooledAudio) {
        draft.audio(
            RunReceiptStore.ArtifactState.SKIPPED, "No active run recording during manual pull");
      } else if (exists) {
        draft.audio(
            RunReceiptStore.ArtifactState.MISSING,
            "mentor-audio.wav is empty (" + size + " B, no PCM samples)");
      } else {
        draft.audio(
            RunReceiptStore.ArtifactState.MISSING,
            "mentor-audio.wav missing (no audio samples recorded)");
      }
    } catch (IOException ex) {
      draft.audio(RunReceiptStore.ArtifactState.FAILED, ex.getMessage());
    }
  }

  private static boolean isSyncExplicitlyNoMic(Path runDir) {
    Path syncFile = runDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME);
    if (!Files.isRegularFile(syncFile)) {
      return false;
    }
    try {
      Map<String, String> parsed =
          FluxJson.parseFlatObject(Files.readString(syncFile, StandardCharsets.UTF_8));
      return "false".equalsIgnoreCase(FluxJson.optionalString(parsed, "micAvailable", ""));
    } catch (IOException | IllegalArgumentException ignored) {
      return false;
    }
  }

  private static int countLandedRemoteFiles(List<RemoteLogEntry> expected, Path runStageDir) {
    int count = 0;
    Path normRoot = runStageDir.toAbsolutePath().normalize();
    for (RemoteLogEntry entry : expected) {
      Path p = normRoot.resolve(entry.relativeKey()).normalize();
      if (p.startsWith(normRoot) && Files.isRegularFile(p)) {
        count++;
      }
    }
    return count;
  }

  private void recordFmsFieldCaptureReceipt(String runId, Path runDir, String robotName) {
    RunReceiptStore rStore = this.receiptStore;
    if (rStore == null) {
      return;
    }
    boolean hasDs = hasAnyDsLog(runDir);
    RunReceiptStore.ReceiptDraft draft =
        rStore
            .startDraft(runId, "", "FMS_FIELD_CAPTURE", robotName)
            .robotLogs(RunReceiptStore.ArtifactState.PENDING, "Waiting for pit sync")
            .laptopLogs(
                hasDs
                    ? RunReceiptStore.ArtifactState.VERIFIED
                    : RunReceiptStore.ArtifactState.SKIPPED,
                hasDs ? "Saved locally for pit sync" : "No .dslog copied")
            .snapshot(RunReceiptStore.ArtifactState.SKIPPED, "Captured during pit sync")
            .archive(RunReceiptStore.ArtifactState.PENDING, "Built during pit sync", "")
            .upload(RunReceiptStore.ArtifactState.PENDING, "Waiting for pit sync");
    recordAudioReceipt(draft, runDir);
    draft.commitSuccess();
  }

  private void recordFmsSyncReceipt(
      FmsPitSync.PendingRun pending,
      RunMetaJson.TrayRunMetadata merged,
      List<RemoteLogEntry> matchedTelemetry,
      Path zipPath,
      int entryCount,
      String rawSnapshot) {
    RunReceiptStore rStore = this.receiptStore;
    if (rStore == null) {
      return;
    }
    boolean hasDs = hasAnyDsLog(pending.runDir());
    boolean snapOk =
        rawSnapshot != null
            && !rawSnapshot.isBlank()
            && !rawSnapshot.startsWith("# system-snapshot capture failed");
    RunReceiptStore.ReceiptDraft draft =
        rStore
            .startDraft(pending.runId(), "", "FMS_PIT_SYNC", merged.contract().robotId())
            .robot(merged.contract().robotId(), merged.contract().configPreset())
            .robotLogs(
                RunReceiptStore.ArtifactState.VERIFIED,
                matchedTelemetry.size() + " matched FMS log(s)")
            .laptopLogs(
                hasDs
                    ? RunReceiptStore.ArtifactState.VERIFIED
                    : RunReceiptStore.ArtifactState.SKIPPED,
                hasDs ? "Merged from field capture" : "No .dslog in field capture")
            .snapshot(
                snapOk
                    ? RunReceiptStore.ArtifactState.VERIFIED
                    : RunReceiptStore.ArtifactState.MISSING,
                snapOk ? "system-snapshot.txt captured" : "system-snapshot capture failed")
            .archive(
                RunReceiptStore.ArtifactState.VERIFIED,
                entryCount + " entry ZIP verified",
                zipPath.getFileName().toString())
            .upload(
                RunReceiptStore.ArtifactState.VERIFIED,
                "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
    recordAudioReceipt(draft, pending.runDir());
    draft.commitSuccess();
  }

  private static boolean hasAnyDsLog(Path dir) {
    if (dir == null || !Files.isDirectory(dir)) {
      return false;
    }
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(Files::isRegularFile)
          .anyMatch(p -> {
            String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
            return n.endsWith(".dslog") || n.endsWith(".dsevents");
          });
    } catch (IOException ex) {
      return false;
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
