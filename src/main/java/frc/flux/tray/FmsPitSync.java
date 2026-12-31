package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.flux.tray.RobotFileOps.RemoteLogEntry;
import frc.flux.tray.RobotSafetyLockout.FmsRunWindow;
import frc.flux.tray.RunPullPipeline.CompletedRunBundle;
import frc.flux.tray.RunPullPipeline.FmsSyncResult;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Pure headless helper for competition FMS "Capture on Field, Sync in Pit": discovers pending local
 * field bundles, resolves each bundle's run time window, assigns remote robot telemetry logs to the
 * single closest matching run without cross-contamination, and tracks auto-sync retry backoff.
 */
final class FmsPitSync {

  static final String PENDING_STATUS = "PENDING_ROBOT_LOGS";
  static final String COMPLETE_STATUS = "COMPLETE";
  static final String PENDING_FMS_DIR_NAME = "pending-fms";
  static final long MATCH_PAD_BEFORE_MS = 10L * 60L * 1_000L;
  static final long MATCH_PAD_AFTER_MS = DsLogWindow.DSLOG_WINDOW_PAD_MS;
  static final long MAX_SINGLE_BOOT_SPAN_MS = 4L * 60L * 60L * 1_000L;
  static final long INITIAL_BACKOFF_MS = DriveWatcherApplyStep.INITIAL_BACKOFF_MS;
  static final long MAX_BACKOFF_MS = DriveWatcherApplyStep.MAX_BACKOFF_MS;

  private static final DateTimeFormatter RUN_ID_TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss", Locale.US);

  record PendingRun(
      Path runDir,
      String runId,
      Map<String, String> fieldMeta,
      long windowStartMs,
      long windowEndMs,
      long capturedAtMs) {}

  record MatchPlan(
      Map<Path, List<RemoteLogEntry>> telemetryByRunDir,
      List<RemoteLogEntry> sharedAuxiliary,
      List<RemoteLogEntry> allToDownload,
      Map<Path, String> skipReasons) {}

  /** Exponential retry backoff (2 s to 60 s) with once-per-distinct-message deduplication. */
  static final class SyncBackoff {
    private long nextAllowedMs = 0L;
    private long currentDelayMs = INITIAL_BACKOFF_MS;
    private String lastMessageKey = null;

    synchronized boolean isBackedOff(long nowMs) {
      return nowMs < nextAllowedMs;
    }

    /** Records a retry delay and returns {@code true} when {@code messageKey} is newly seen. */
    synchronized boolean recordDelay(long nowMs, String messageKey) {
      nextAllowedMs = nowMs + currentDelayMs;
      currentDelayMs = Math.min(MAX_BACKOFF_MS, currentDelayMs * 2L);
      if (messageKey != null && !messageKey.equals(lastMessageKey)) {
        lastMessageKey = messageKey;
        return true;
      }
      return false;
    }

    synchronized void reset() {
      nextAllowedMs = 0L;
      currentDelayMs = INITIAL_BACKOFF_MS;
      lastMessageKey = null;
    }
  }

  private FmsPitSync() {}

  static String defaultFieldRunId(long timestampMs, ZoneId zone) {
    ZoneId effective = zone != null ? zone : ZoneId.systemDefault();
    LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), effective);
    return "fms_" + ldt.format(RUN_ID_TS_FMT);
  }

  static boolean isSafeRunId(String raw) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    String trimmed = raw.trim();
    if (".".equals(trimmed)
        || "..".equals(trimmed)
        || trimmed.contains("..")
        || trimmed.endsWith(".")) {
      return false;
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<'
          || c == '>' || c == '|' || c == '\0' || c < 0x20 || c == 0x7F) {
        return false;
      }
    }
    return true;
  }

  /**
   * Resolves a collision-safe, containment-checked directory for a new pending FMS capture under
   * {@code rootDir}. Appends {@code _1}, {@code _2}, ... rather than overwriting an existing match.
   */
  static Path resolveUniqueRunDir(Path rootDir, String rawRunId) throws IOException {
    if (!isSafeRunId(rawRunId)) {
      throw new IllegalArgumentException("Invalid FMS runId: '" + rawRunId + "'");
    }
    String base = rawRunId.trim();
    Path normalizedRoot = rootDir.toAbsolutePath().normalize();
    for (int suffix = 0; suffix < 10_000; suffix++) {
      String name = suffix == 0 ? base : base + "_" + suffix;
      Path candidate = normalizedRoot.resolve(name).normalize();
      if (!candidate.startsWith(normalizedRoot) || candidate.equals(normalizedRoot)) {
        throw new IllegalArgumentException("Unsafe FMS runId path: '" + rawRunId + "'");
      }
      if (!Files.exists(candidate)) {
        return candidate;
      }
    }
    throw new IOException("Exhausted collision-safe FMS run directory names for " + base);
  }

  /** Discovers all {@code PENDING_ROBOT_LOGS} run folders across one or more deduplicated roots. */
  static List<PendingRun> discoverPendingRuns(ZoneId localZone, Path... roots) throws IOException {
    List<PendingRun> pending = new ArrayList<>();
    Set<Path> seenDirs = new LinkedHashSet<>();
    if (roots == null) {
      return pending;
    }
    for (Path root : roots) {
      if (root == null || !Files.isDirectory(root)) {
        continue;
      }
      try (Stream<Path> dirs = Files.list(root)) {
        for (Path runDir : dirs.filter(Files::isDirectory).sorted().toList()) {
          Path key = canonicalOrNormalized(runDir);
          if (!seenDirs.add(key)) {
            continue;
          }
          Path trayMetaPath = runDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME);
          Path candidatePath =
              Files.isRegularFile(trayMetaPath)
                  ? trayMetaPath
                  : runDir.resolve(FluxContracts.RUN_META_FILENAME);
          if (!Files.isRegularFile(candidatePath)) {
            continue;
          }
          Map<String, String> parsed;
          try {
            parsed =
                FluxJson.parseFlatObject(Files.readString(candidatePath, StandardCharsets.UTF_8));
          } catch (IOException | IllegalArgumentException malformed) {
            continue;
          }
          if (!PENDING_STATUS.equals(parsed.get("syncStatus"))) {
            continue;
          }
          String folderName = runDir.getFileName().toString();
          String rawRunId = FluxJson.optionalString(parsed, "runId", folderName);
          String safeRunId = isSafeRunId(rawRunId) ? rawRunId.trim() : folderName;
          long capturedAt = FluxJson.optionalLong(parsed, "capturedAtEpochMs", 0L);
          long[] window = resolvePendingWindowMs(runDir, parsed, capturedAt, localZone);
          pending.add(new PendingRun(runDir, safeRunId, parsed, window[0], window[1], capturedAt));
        }
      }
    }
    pending.sort(
        Comparator.comparingLong(
                (PendingRun r) -> r.windowStartMs() > 0L ? r.windowStartMs() : Long.MAX_VALUE)
            .thenComparing(r -> r.runDir().getFileName().toString())
            .thenComparing(PendingRun::runId));
    return pending;
  }

  static boolean isTelemetryLog(RemoteLogEntry entry) {
    if (entry == null || entry.relativeKey() == null) {
      return false;
    }
    String lower = entry.relativeKey().toLowerCase(Locale.ROOT);
    return lower.endsWith(".wpilog") || lower.endsWith(".hoot");
  }

  /**
   * Computes a remote telemetry log's {@code [startMs, endMs]} interval using its UTC filename
   * timestamp and, when it stays within {@link #MAX_SINGLE_BOOT_SPAN_MS}, its remote {@code mtime}.
   * Returns {@code [-1, -1]} when neither timestamp is in or after 2025 (e.g. unsynced 1970 RTC).
   */
  static long[] resolveRemoteLogIntervalMs(RemoteLogEntry entry) {
    String key = entry.relativeKey();
    int slash = Math.max(key.lastIndexOf('/'), key.lastIndexOf('\\'));
    String fileName = slash >= 0 ? key.substring(slash + 1) : key;
    long nameMs = DsLogWindow.parseRobotLogNameEpochMs(fileName);
    boolean nameValid = DsLogWindow.isYearAtLeast2025(nameMs);
    long mtimeMs = entry.mtimeEpochSec() > 0L ? entry.mtimeEpochSec() * 1_000L : -1L;
    boolean mtimeValid = DsLogWindow.isYearAtLeast2025(mtimeMs);

    if (nameValid && mtimeValid) {
      if (mtimeMs >= nameMs && (mtimeMs - nameMs) <= MAX_SINGLE_BOOT_SPAN_MS) {
        return new long[] {nameMs, mtimeMs};
      }
      return new long[] {nameMs, nameMs};
    }
    if (nameValid) {
      return new long[] {nameMs, nameMs};
    }
    if (mtimeValid) {
      return new long[] {mtimeMs, mtimeMs};
    }
    return new long[] {-1L, -1L};
  }

  /**
   * Assigns each remote telemetry log to at most one eligible pending run (closest time-window
   * match), falling back to unsynced 1970-RTC logs strictly when a single eligible run is pending.
   * Downloads only the matched subset plus shared auxiliary files when at least one run matches.
   */
  static MatchPlan planMatches(
      List<PendingRun> pendingRuns,
      List<RemoteLogEntry> allRemote,
      Set<String> unsyncedFullPaths,
      String connectedRobotId) {
    Map<Path, List<RemoteLogEntry>> telemetryByRun = new LinkedHashMap<>();
    Map<Path, String> skipReasons = new LinkedHashMap<>();
    String normConnected =
        FluxContracts.isKnownRobotId(connectedRobotId)
            ? FluxContracts.normalizeRobotId(connectedRobotId)
            : null;

    if (normConnected == null) {
      for (PendingRun run : pendingRuns) {
        skipReasons.put(
            run.runDir(),
            run.runId()
                + ": connected robot identity is unknown; cannot attribute FMS logs safely");
      }
      return new MatchPlan(telemetryByRun, List.of(), List.of(), new LinkedHashMap<>(skipReasons));
    }

    List<PendingRun> eligible = new ArrayList<>();
    for (PendingRun run : pendingRuns) {
      String rawExpected = run.fieldMeta().get("robotId");
      boolean expectedSpecified =
          rawExpected != null
              && !rawExpected.isBlank()
              && !"unknown".equalsIgnoreCase(rawExpected.trim());
      String normExpected =
          FluxContracts.isKnownRobotId(rawExpected)
              ? FluxContracts.normalizeRobotId(rawExpected)
              : null;
      if (expectedSpecified && normExpected == null) {
        skipReasons.put(
            run.runDir(),
            run.runId()
                + ": expected robot '"
                + rawExpected.trim()
                + "' is unknown; cannot attribute FMS logs safely");
        continue;
      }
      if (normExpected != null && !normExpected.equals(normConnected)) {
        skipReasons.put(
            run.runDir(),
            run.runId() + ": expected robot " + normExpected + ", connected to " + normConnected);
        continue;
      }
      String fmsFlag = run.fieldMeta().get("isFmsMatch");
      if (!"true".equalsIgnoreCase(fmsFlag)) {
        skipReasons.put(
            run.runDir(),
            run.runId()
                + ": missing confirmed FMS match evidence (isFmsMatch="
                + (fmsFlag != null && !fmsFlag.isBlank() ? fmsFlag : "absent")
                + ")");
        continue;
      }
      if (run.windowStartMs() <= 0L) {
        skipReasons.put(
            run.runDir(), run.runId() + ": missing run time window; cannot attribute logs safely");
        continue;
      }
      eligible.add(run);
      telemetryByRun.put(run.runDir(), new ArrayList<>());
    }

    List<RemoteLogEntry> telemetry = new ArrayList<>();
    List<RemoteLogEntry> sharedAux = new ArrayList<>();
    if (allRemote != null) {
      List<RemoteLogEntry> sorted = new ArrayList<>(allRemote);
      sorted.sort(Comparator.comparing(RemoteLogEntry::relativeKey));
      for (RemoteLogEntry entry : sorted) {
        if (isTelemetryLog(entry)) {
          telemetry.add(entry);
        } else {
          sharedAux.add(entry);
        }
      }
    }

    List<RemoteLogEntry> untimedUnsynced = new ArrayList<>();
    Map<Path, List<String>> tieReasonsByRun = new LinkedHashMap<>();
    for (RemoteLogEntry entry : telemetry) {
      // Never reuse already-synced telemetry logs; a later match whose log is missing must stay
      // pending rather than stealing a prior match's log within the padding window.
      if (!unsyncedFullPaths.contains(entry.remoteFullPath())) {
        continue;
      }
      long[] interval = resolveRemoteLogIntervalMs(entry);
      if (interval[0] > 0L) {
        TimedMatch match = findClosestTimedRun(eligible, interval[0], interval[1]);
        if (match.isAmbiguous()) {
          String tiedNames =
              String.join(", ", match.tiedRuns().stream().map(PendingRun::runId).sorted().toList());
          String detail =
              "ambiguous timing tie for "
                  + entry.relativeKey()
                  + " across ["
                  + tiedNames
                  + "] (gap="
                  + match.gapMs()
                  + " ms, endDelta="
                  + match.endDeltaMs()
                  + " ms); left unassigned";
          for (PendingRun tied : match.tiedRuns()) {
            tieReasonsByRun.computeIfAbsent(tied.runDir(), k -> new ArrayList<>()).add(detail);
          }
          continue;
        }
        PendingRun best = match.best();
        if (best != null) {
          telemetryByRun.get(best.runDir()).add(entry);
        }
      } else {
        untimedUnsynced.add(entry);
      }
    }

    if (!untimedUnsynced.isEmpty()
        && eligible.size() == 1
        && "true".equalsIgnoreCase(eligible.get(0).fieldMeta().get("isFmsMatch"))) {
      telemetryByRun.get(eligible.get(0).runDir()).addAll(untimedUnsynced);
    }

    Set<RemoteLogEntry> toDownload = new LinkedHashSet<>();
    for (PendingRun run : eligible) {
      List<RemoteLogEntry> matched = telemetryByRun.get(run.runDir());
      if (matched.isEmpty()) {
        List<String> ties = tieReasonsByRun.get(run.runDir());
        if (ties != null && !ties.isEmpty()) {
          skipReasons.put(run.runDir(), run.runId() + ": " + String.join("; ", ties));
        } else if (!untimedUnsynced.isEmpty() && eligible.size() > 1) {
          skipReasons.put(
              run.runDir(),
              run.runId()
                  + ": "
                  + untimedUnsynced.size()
                  + " untimed robot log(s) cannot be uniquely matched across "
                  + eligible.size()
                  + " pending runs (use Pull Logs Now to archive raw logs)");
        } else {
          skipReasons.put(
              run.runDir(), run.runId() + ": no matching robot logs (.wpilog/.hoot) found yet");
        }
      } else {
        toDownload.addAll(matched);
      }
    }

    if (!toDownload.isEmpty()) {
      toDownload.addAll(sharedAux);
    }
    return new MatchPlan(
        telemetryByRun, sharedAux, new ArrayList<>(toDownload), new LinkedHashMap<>(skipReasons));
  }

  record TimedMatch(PendingRun best, List<PendingRun> tiedRuns, long gapMs, long endDeltaMs) {
    boolean isAmbiguous() {
      return tiedRuns.size() > 1;
    }
  }

  /**
   * Finds the single closest pending run within the padding window. Never breaks a timing tie by
   * run name; exact {@code (gap, endDelta)} ties return {@link TimedMatch#isAmbiguous()}.
   */
  static TimedMatch findClosestTimedRun(List<PendingRun> eligible, long logStartMs, long logEndMs) {
    PendingRun best = null;
    List<PendingRun> tied = new ArrayList<>();
    long bestGap = Long.MAX_VALUE;
    long bestEndDelta = Long.MAX_VALUE;
    for (PendingRun run : eligible) {
      if (run.windowStartMs() <= 0L) {
        continue;
      }
      long winStart = run.windowStartMs();
      long winEnd = Math.max(winStart, run.windowEndMs());
      if (logEndMs < winStart - MATCH_PAD_BEFORE_MS || logStartMs > winEnd + MATCH_PAD_AFTER_MS) {
        continue;
      }
      long gap = 0L;
      if (logEndMs < winStart) {
        gap = winStart - logEndMs;
      } else if (logStartMs > winEnd) {
        gap = logStartMs - winEnd;
      }
      long endDelta = Math.abs(logEndMs - winEnd);
      if (gap < bestGap || (gap == bestGap && endDelta < bestEndDelta)) {
        best = run;
        tied.clear();
        tied.add(run);
        bestGap = gap;
        bestEndDelta = endDelta;
      } else if (gap == bestGap && endDelta == bestEndDelta) {
        tied.add(run);
        best = null;
      }
    }
    return new TimedMatch(best, List.copyOf(tied), bestGap, bestEndDelta);
  }

  private static long[] resolvePendingWindowMs(
      Path runDir, Map<String, String> fieldMeta, long capturedAtMs, ZoneId localZone) {
    long metaStart = FluxJson.optionalLong(fieldMeta, "windowStartEpochMs", 0L);
    long metaEnd = FluxJson.optionalLong(fieldMeta, "windowEndEpochMs", 0L);
    long[] fromMeta = combineValidEpochs(metaStart, metaEnd);
    if (fromMeta[0] > 0L) {
      return fromMeta;
    }

    long minAudio = Long.MAX_VALUE;
    long maxAudio = Long.MIN_VALUE;
    List<Path> syncFiles = new ArrayList<>();
    Path mainSync = runDir.resolve(MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME);
    if (Files.isRegularFile(mainSync)) {
      syncFiles.add(mainSync);
    }
    Path priorDir = runDir.resolve("prior-audio");
    if (Files.isDirectory(priorDir)) {
      try (Stream<Path> walk = Files.walk(priorDir, 2)) {
        walk.filter(Files::isRegularFile)
            .filter(
                p -> MultiMicAudioRecorder.AUDIO_SYNC_FILE_NAME.equals(p.getFileName().toString()))
            .forEach(syncFiles::add);
      } catch (IOException ignored) {
      }
    }
    for (Path sf : syncFiles) {
      try {
        Map<String, String> parsed =
            FluxJson.parseFlatObject(Files.readString(sf, StandardCharsets.UTF_8));
        long[] bounds =
            combineValidEpochs(
                FluxJson.optionalLong(parsed, "enableEpochMs", 0L),
                FluxJson.optionalLong(parsed, "disableEpochMs", 0L));
        if (bounds[0] > 0L) {
          minAudio = Math.min(minAudio, bounds[0]);
          maxAudio = Math.max(maxAudio, bounds[1]);
        }
      } catch (IOException | IllegalArgumentException ignored) {
      }
    }
    if (minAudio != Long.MAX_VALUE) {
      return new long[] {minAudio, maxAudio};
    }

    long minDs = Long.MAX_VALUE;
    long maxDs = Long.MIN_VALUE;
    ZoneId zone = localZone != null ? localZone : ZoneId.systemDefault();
    try (Stream<Path> files = Files.list(runDir)) {
      for (Path p : files.filter(Files::isRegularFile).toList()) {
        String name = p.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".dslog") && !lower.endsWith(".dsevents")) {
          continue;
        }
        long nameMs = DsLogWindow.parseDsLogNameEpochMs(name, zone);
        long ref = DsLogWindow.isYearAtLeast2025(nameMs) ? nameMs : -1L;
        if (ref <= 0L) {
          long mtime = Files.getLastModifiedTime(p).toMillis();
          if (DsLogWindow.isYearAtLeast2025(mtime)) {
            ref = mtime;
          }
        }
        if (ref > 0L) {
          minDs = Math.min(minDs, ref);
          maxDs = Math.max(maxDs, ref);
        }
      }
    } catch (IOException ignored) {
    }
    if (minDs != Long.MAX_VALUE) {
      return new long[] {minDs, maxDs};
    }

    if (DsLogWindow.isYearAtLeast2025(capturedAtMs)) {
      return new long[] {capturedAtMs, capturedAtMs};
    }
    return new long[] {-1L, -1L};
  }

  static long[] combineValidEpochs(long... values) {
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    if (values != null) {
      for (long v : values) {
        if (DsLogWindow.isYearAtLeast2025(v)) {
          min = Math.min(min, v);
          max = Math.max(max, v);
        }
      }
    }
    return min == Long.MAX_VALUE ? new long[] {-1L, -1L} : new long[] {min, max};
  }

  private static Path canonicalOrNormalized(Path dir) {
    try {
      return dir.toRealPath();
    } catch (IOException e) {
      return dir.toAbsolutePath().normalize();
    }
  }

  /**
   * Completes local capture for an already-claimed FMS match. If the robot re-enables during the
   * debrief wait, saves this match immediately from already-spooled audio without stopping the new
   * run's live recording; on shutdown interrupt, defers restoring the interrupt flag until after
   * NIO writes so local persistence is not aborted.
   */
  static void captureClaimedFieldRun(
      FmsRunWindow window,
      long triggerNowMs,
      ExecutorService audioStateExecutor,
      MultiMicAudioRecorder audio,
      BooleanSupplier isActivelyEnabled,
      RunPullPipeline pullPipeline,
      Path dsLogDir,
      LongSupplier clockMs,
      SyncBackoff backoff,
      IntSupplier refreshPendingCount,
      NotificationSink notify,
      Runnable emitStatus,
      BiConsumer<String, String> log) {
    boolean interrupted = drainExecutor(audioStateExecutor);
    boolean reEnabled = false;
    try {
      while (!interrupted
          && audio.isRecording()
          && audio.isMicAvailable()
          && audio.remainingPostDisableMs(clockMs.getAsLong()) > 0L) {
        if (isActivelyEnabled.getAsBoolean()) {
          reEnabled = true;
          log.accept("INFO", "Ending FMS debrief wait early on re-enable; saving finished match.");
          break;
        }
        try {
          Thread.sleep(200L);
        } catch (InterruptedException ie) {
          interrupted = true;
        }
      }
      if (!reEnabled && isActivelyEnabled.getAsBoolean()) {
        reEnabled = true;
      }
      if (reEnabled) {
        interrupted |= drainExecutor(audioStateExecutor);
      }
      long endMs = window.endEpochMs() > 0L ? window.endEpochMs() : triggerNowMs;
      long startMs = window.startEpochMs() > 0L ? window.startEpochMs() : endMs;
      String runId = defaultFieldRunId(startMs, pullPipeline.localZone());
      CompletedRunBundle saved =
          pullPipeline.captureFieldSideFmsRun(
              runId, null, "", "", dsLogDir, startMs, endMs, !reEnabled);
      backoff.reset();
      int count = refreshPendingCount.getAsInt();
      notify.notify(
          "INFO",
          "FluxTray Field Run Saved",
          "Saved " + saved.runId() + " (" + count + " pending pit sync).");
      emitStatus.run();
    } catch (Exception ex) {
      String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      notify.notify("ERROR", "Field Run Capture Failed", truncateToast(msg));
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static boolean drainExecutor(ExecutorService executor) {
    try {
      executor.submit(() -> {}).get(2L, TimeUnit.SECONDS);
      return false;
    } catch (InterruptedException ie) {
      return true;
    } catch (Exception ignored) {
      return false;
    }
  }

  /**
   * Executes one pit-sync pass and formats bounded Win32-safe toast notifications while writing
   * full filenames and skip reasons via {@code log}.
   */
  static void runSyncAndNotify(
      RunPullPipeline pullPipeline,
      RobotFileOps robot,
      Path logsDir,
      SyncBackoff backoff,
      boolean manual,
      long nowMs,
      IntConsumer pendingCountSink,
      NotificationSink notify,
      BiConsumer<String, String> log) {
    try {
      FmsSyncResult res = pullPipeline.syncPendingFmsRunsDetailed(robot, logsDir);
      pendingCountSink.accept(res.remainingPending());
      for (String reason : res.skippedReasons()) {
        log.accept("WARN", "FMS pit sync skipped: " + reason);
      }
      if (!res.synced().isEmpty()) {
        List<String> names =
            res.synced().stream().map(b -> b.zipArchive().getFileName().toString()).toList();
        log.accept("INFO", "FMS pit sync published: " + String.join(", ", names));
        String msg = formatSyncedToast(names, res.remainingPending());
        if (res.remainingPending() > 0) {
          backoff.recordDelay(nowMs, "partial|" + String.join(";", res.skippedReasons()));
          notify.notify("WARN", "FluxTray FMS Pit Sync", msg);
        } else {
          backoff.reset();
          notify.notify("INFO", "FluxTray FMS Pit Sync", msg);
        }
      } else if (res.remainingPending() > 0) {
        String detail =
            res.skippedReasons().isEmpty()
                ? res.remainingPending() + " pending FMS run(s) waiting for matching robot logs."
                : String.join("; ", res.skippedReasons());
        boolean newlySeen = backoff.recordDelay(nowMs, "unmatched|" + detail);
        if (manual || newlySeen) {
          notify.notify("WARN", "FMS Pit Sync Pending", truncateToast(detail));
        }
      } else {
        backoff.reset();
        if (manual) {
          notify.notify("INFO", "FMS Pit Sync", "No pending FMS runs to sync.");
        }
      }
    } catch (Exception ex) {
      String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
      log.accept("ERROR", "FMS pit sync failed: " + msg);
      boolean newlySeen = backoff.recordDelay(nowMs, "err|" + msg);
      if (manual || newlySeen) {
        notify.notify("ERROR", "FMS Pit Sync Failed", truncateToast(msg));
      }
    }
  }

  static String formatSyncedToast(List<String> zipNames, int remainingPending) {
    int shown = Math.min(2, zipNames.size());
    StringBuilder sb = new StringBuilder();
    sb.append("Synced ").append(zipNames.size()).append(" FMS run(s): ");
    for (int i = 0; i < shown; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(zipNames.get(i));
    }
    if (zipNames.size() > shown) {
      sb.append(" +").append(zipNames.size() - shown).append(" more");
    }
    if (remainingPending > 0) {
      sb.append(" (").append(remainingPending).append(" still pending)");
    }
    return truncateToast(sb.toString());
  }

  private static String truncateToast(String text) {
    if (text == null || text.length() <= 240) {
      return text != null ? text : "";
    }
    return text.substring(0, 237) + "...";
  }
}
