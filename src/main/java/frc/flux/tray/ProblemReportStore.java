package frc.flux.tray;

import frc.flux.tray.AttemptJournal.AttemptRecord;
import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Offline problem-report store ({@code TRAY-UX-02}) backed by {@code <stateDir>/problem-reports/}.
 *
 * <p>Auto-saves terminal failures, builds driver-flagged sanitized reports excluding private paths,
 * secrets, keys, and audio/video by default, queues delivery to a team folder strictly outside the
 * {@code code/} deployment inbox, distinguishes {@code LOCAL}, {@code QUEUED}, {@code COPIED}, and
 * {@code VERIFIED} delivery states, guarantees one copy per incident on reconnect, and supports
 * verified USB ZIP fallback export.
 */
public final class ProblemReportStore {

  public static final String REPORTS_DIR_NAME = "problem-reports";
  static final String INCIDENT_JSON = "incident.json";
  static final String SUMMARY_TXT = "SUMMARY.txt";

  public static final List<String> SYMPTOM_OPTIONS =
      List.of(
          "Robot did not move",
          "Felt sluggish or slow",
          "Wrong direction or drift",
          "Disconnected or lagged",
          "Update or config issue",
          "Logs or audio missing",
          "Other");

  private static final DateTimeFormatter ID_FMT =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

  public enum DeliveryState {
    LOCAL("Evidence saved locally"),
    QUEUED("Queued"),
    COPIED("Queued"),
    VERIFIED("Copied to team folder"),
    MENTOR_CONFIRMED("Mentor confirmed"),
    FAILED("Delivery blocked");

    private final String displayLabel;

    DeliveryState(String displayLabel) {
      this.displayLabel = displayLabel;
    }

    /**
     * Plain-language delivery label; only {@link #MENTOR_CONFIRMED} means another device opened it.
     */
    public String displayLabel() {
      return displayLabel;
    }
  }

  public record ReportContext(
      String robotName,
      String statusHeadline,
      long lastContactEpochMs,
      String runningCode,
      String drivingPreset,
      String lastVerifiedChange,
      List<String> missingFiles,
      List<AttemptRecord> recentAttempts) {}

  public record ReportPreview(
      String summaryText,
      List<String> symptoms,
      String note,
      String lastVerifiedChange,
      String statusWithAge,
      List<String> missingFiles,
      int attemptCount) {}

  public record ProblemReport(
      String incidentId,
      String sourceAttemptId,
      boolean autoSaved,
      DeliveryState deliveryState,
      long createdAtEpochMs,
      long updatedAtEpochMs,
      String robotName,
      String symptoms,
      String localZipSha256,
      String deliveredFileName,
      String deliveryDetail,
      Path reportDir,
      Path localZip) {

    public String zipFileName() {
      return "problem-report_" + incidentId + ".zip";
    }
  }

  private static final long INITIAL_RETRY_DELAY_MS = 2_000L;
  private static final long MAX_RETRY_DELAY_MS = 60_000L;

  private final Path reportsRoot;
  private final LongSupplier clockMs;
  private final NotificationSink notifications;
  private final String userHome;
  private final String laptopHost;
  private final LocalFileSupport.WritePort writer;
  private final AtomicBoolean pendingDeliveryHint = new AtomicBoolean(true);
  private final Object deliveryLock = new Object();
  private long nextRetryEpochMs = 0L;
  private long retryDelayMs = INITIAL_RETRY_DELAY_MS;

  public ProblemReportStore(
      Path stateDir,
      LongSupplier clockMs,
      NotificationSink notifications,
      String userHome,
      String laptopHost) {
    this(stateDir, clockMs, notifications, userHome, laptopHost, LocalFileSupport.DEFAULT_WRITER);
  }

  ProblemReportStore(
      Path stateDir,
      LongSupplier clockMs,
      NotificationSink notifications,
      String userHome,
      String laptopHost,
      LocalFileSupport.WritePort writer) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.reportsRoot = stateDir.resolve(REPORTS_DIR_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.notifications = notifications != null ? notifications : (lvl, t, m) -> {};
    this.userHome = userHome != null ? userHome : System.getProperty("user.home", "");
    this.laptopHost = laptopHost != null ? laptopHost : FluxTrayMain.resolveLaptopId();
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
  }

  public Path reportsRoot() {
    return reportsRoot;
  }

  /**
   * Fast non-blocking hint indicating whether {@link #flushQueued} should scan for pending work.
   */
  public boolean hasPendingDelivery() {
    return pendingDeliveryHint.get();
  }

  /** Resolves the team destination folder outside {@code code/}, rejecting paths inside it. */
  public static Path resolveSafeTeamReportsDir(Path hubDir, Path logsDir, Path codeDir) {
    Path candidate;
    if (hubDir != null && Files.isDirectory(hubDir)) {
      candidate = hubDir.resolve(REPORTS_DIR_NAME);
    } else if (logsDir != null && logsDir.getParent() != null) {
      candidate = logsDir.getParent().resolve(REPORTS_DIR_NAME);
    } else if (hubDir != null) {
      candidate = hubDir.resolve(REPORTS_DIR_NAME);
    } else {
      throw new IllegalArgumentException("No team folder configured for problem reports.");
    }
    if (LocalFileSupport.isInsideDirectory(candidate, codeDir)) {
      throw new IllegalArgumentException(
          "Problem report folder must stay outside the code/ deployment inbox: " + candidate);
    }
    return candidate;
  }

  /** Builds the sanitized preview shown before the driver confirms queueing or USB export. */
  public ReportPreview buildPreview(
      List<String> symptoms, String note, ReportContext ctx, long nowMs) {
    List<String> cleanSymptoms = symptoms != null ? symptoms : List.of();
    String cleanNote = sanitize(note != null ? note : "");
    String statusWithAge = formatStatusWithAge(ctx, nowMs);
    List<String> missing =
        ctx.missingFiles() != null
            ? ctx.missingFiles().stream().map(this::sanitize).toList()
            : List.of();
    List<AttemptRecord> attempts = ctx.recentAttempts() != null ? ctx.recentAttempts() : List.of();

    StringBuilder sb = new StringBuilder(1536);
    sb.append("FLUX 10413 — Problem Report\n");
    sb.append("===========================\n");
    sb.append("Created (UTC)        : ").append(Instant.ofEpochMilli(nowMs)).append('\n');
    sb.append("Robot                : ")
        .append(sanitize(nonEmpty(ctx.robotName(), "unknown")))
        .append('\n');
    sb.append("Last Status          : ").append(sanitize(statusWithAge)).append('\n');
    sb.append("Running Code         : ")
        .append(sanitize(nonEmpty(ctx.runningCode(), "unknown")))
        .append('\n');
    sb.append("Driving Preset       : ")
        .append(sanitize(nonEmpty(ctx.drivingPreset(), "unknown")))
        .append('\n');
    sb.append("Last Verified Change : ")
        .append(sanitize(nonEmpty(ctx.lastVerifiedChange(), "none recorded")))
        .append('\n');
    sb.append(
        "Privacy Filter       : Private paths, secrets/keys, and audio/video excluded by"
            + " default.\n");
    sb.append("\nSymptoms Selected\n");
    sb.append("-----------------\n");
    if (cleanSymptoms.isEmpty()) {
      sb.append("(none selected)\n");
    } else {
      for (String sym : cleanSymptoms) {
        sb.append("- ").append(sanitize(sym)).append('\n');
      }
    }
    if (!cleanNote.isBlank()) {
      sb.append("\nDriver / Crew Note\n");
      sb.append("------------------\n");
      sb.append(cleanNote).append('\n');
    }
    sb.append("\nMissing Files (Latest / Incomplete Runs)\n");
    sb.append("----------------------------------------\n");
    if (missing.isEmpty()) {
      sb.append("(none)\n");
    } else {
      for (String m : missing) {
        sb.append("- ").append(m).append('\n');
      }
    }
    sb.append("\nRecent Attempts (Newest First)\n");
    sb.append("------------------------------\n");
    if (attempts.isEmpty()) {
      sb.append("(none recorded)\n");
    } else {
      int shown = Math.min(10, attempts.size());
      for (int i = 0; i < shown; i++) {
        AttemptRecord a = attempts.get(i);
        sb.append("- ")
            .append(a.startedAtIso())
            .append(" | ")
            .append(a.kind())
            .append(" | ")
            .append(a.result())
            .append(" | intended=")
            .append(sanitize(nonEmpty(a.intendedRobot(), "-")))
            .append(" observed=")
            .append(sanitize(nonEmpty(a.observedRobot(), "-")))
            .append(" | ")
            .append(sanitize(a.summary()))
            .append('\n');
      }
    }
    return new ReportPreview(
        sb.toString(),
        List.copyOf(cleanSymptoms),
        cleanNote,
        sanitize(nonEmpty(ctx.lastVerifiedChange(), "none recorded")),
        sanitize(statusWithAge),
        missing,
        attempts.size());
  }

  /**
   * Auto-saves one deduplicated {@code LOCAL} problem report for a failed/interrupted attempt so
   * failures are preserved even before a driver asks to share them.
   */
  public Optional<ProblemReport> autoSaveFailure(AttemptRecord failed, ReportContext ctx) {
    if (failed == null || !failed.result().shouldAutoSaveProblem()) {
      return Optional.empty();
    }
    String incidentId = "auto_" + sanitizeId(failed.attemptId());
    Path dir = reportsRoot.resolve(incidentId);
    if (Files.isRegularFile(dir.resolve(INCIDENT_JSON))) {
      return readReport(dir);
    }
    try {
      String note =
          "Automatic report saved after "
              + failed.kind()
              + " ended with "
              + failed.result()
              + ": "
              + failed.summary();
      return Optional.of(
          createReportInternal(
              incidentId,
              failed.attemptId(),
              true,
              DeliveryState.LOCAL,
              List.of(),
              note,
              ctx,
              List.of(failed)));
    } catch (IOException ex) {
      String alt = LocalFileSupport.pickAlternateReportDestination(reportsRoot);
      notifications.notify(
          "ERROR",
          LocalFileSupport.REPORT_NOT_SAVED,
          LocalFileSupport.REPORT_NOT_SAVED + " (" + ex.getMessage() + "). Save to " + alt + ".");
      return Optional.empty();
    }
  }

  /** Creates a sanitized report and marks it {@code QUEUED} (or {@code LOCAL}) in one step. */
  public ProblemReport createReport(
      List<String> symptoms,
      String note,
      ReportContext ctx,
      boolean queueForTeamFolder,
      List<Path> extraTextAttachments)
      throws IOException {
    long now = clockMs.getAsLong();
    String incidentId =
        "inc_"
            + ID_FMT.format(Instant.ofEpochMilli(now))
            + "_"
            + UUID.randomUUID().toString().substring(0, 8);
    List<AttemptRecord> attempts = ctx.recentAttempts() != null ? ctx.recentAttempts() : List.of();
    int attachCount = Math.min(5, attempts.size());
    ProblemReport report =
        createReportInternal(
            incidentId,
            "",
            false,
            queueForTeamFolder ? DeliveryState.QUEUED : DeliveryState.LOCAL,
            symptoms,
            note,
            ctx,
            attempts.subList(0, attachCount));
    if (extraTextAttachments != null && !extraTextAttachments.isEmpty()) {
      for (Path extra : extraTextAttachments) {
        if (extra == null || !Files.isRegularFile(extra)) {
          continue;
        }
        String name = extra.getFileName().toString();
        if (LocalFileSupport.isExcludedMediaFile(name)) {
          continue;
        }
        String raw = Files.readString(extra, StandardCharsets.UTF_8);
        Path dest = report.reportDir().resolve("attachments").resolve(sanitizeFileName(name));
        writer.writeStringAtomic(dest, sanitize(raw), true);
      }
      report = rebuildLocalZip(report);
    }
    if (queueForTeamFolder) {
      synchronized (deliveryLock) {
        nextRetryEpochMs = 0L;
        retryDelayMs = INITIAL_RETRY_DELAY_MS;
        pendingDeliveryHint.set(true);
      }
    }
    return report;
  }

  /** Marks an existing {@code LOCAL} or {@code FAILED} report as {@code QUEUED} for delivery. */
  public ProblemReport queueReport(String incidentId) throws IOException {
    Path dir = reportsRoot.resolve(sanitizeId(incidentId));
    ProblemReport existing =
        readReport(dir)
            .orElseThrow(() -> new IOException("Problem report not found: " + incidentId));
    if (existing.deliveryState() == DeliveryState.VERIFIED
        || existing.deliveryState() == DeliveryState.MENTOR_CONFIRMED) {
      return existing;
    }
    ProblemReport updated =
        new ProblemReport(
            existing.incidentId(),
            existing.sourceAttemptId(),
            existing.autoSaved(),
            DeliveryState.QUEUED,
            existing.createdAtEpochMs(),
            clockMs.getAsLong(),
            existing.robotName(),
            existing.symptoms(),
            existing.localZipSha256(),
            existing.deliveredFileName(),
            "Queued locally; will copy and verify once team folder is reachable.",
            existing.reportDir(),
            existing.localZip());
    writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(updated), true);
    synchronized (deliveryLock) {
      nextRetryEpochMs = 0L;
      retryDelayMs = INITIAL_RETRY_DELAY_MS;
      pendingDeliveryHint.set(true);
    }
    return updated;
  }

  /**
   * Attempts delivery of all {@code QUEUED} and unverified {@code COPIED} reports into {@code
   * teamReportsDir} (must be outside {@code codeDir}). Leaves reports {@code QUEUED} when the team
   * folder's parent (e.g. Google Drive mount) is offline. Never writes a duplicate copy for an
   * already-delivered incident.
   */
  public List<ProblemReport> flushQueued(Path teamReportsDir, Path codeDir) {
    if (teamReportsDir == null || LocalFileSupport.isInsideDirectory(teamReportsDir, codeDir)) {
      throw new IllegalArgumentException(
          "Team report folder must stay outside the code/ deployment inbox: " + teamReportsDir);
    }
    synchronized (deliveryLock) {
      if (!Files.isDirectory(reportsRoot)) {
        pendingDeliveryHint.set(false);
        return List.of();
      }
      long now = clockMs.getAsLong();
      if (now < nextRetryEpochMs) {
        return List.of();
      }
      pendingDeliveryHint.set(false);
      List<ProblemReport> pending =
          listReports().stream()
              .filter(r ->
                  r.deliveryState() == DeliveryState.QUEUED
                      || r.deliveryState() == DeliveryState.COPIED)
              .toList();
      if (pending.isEmpty()) {
        nextRetryEpochMs = 0L;
        retryDelayMs = INITIAL_RETRY_DELAY_MS;
        return List.of();
      }
      Path mountParent = teamReportsDir.getParent();
      if (!Files.isDirectory(teamReportsDir)
          && (mountParent == null || !Files.isDirectory(mountParent))) {
        pendingDeliveryHint.set(true);
        return List.of();
      }
      List<ProblemReport> processed = new ArrayList<>();
      boolean anyDeferred = false;
      boolean anyVerified = false;
      for (ProblemReport report : pending) {
        ProblemReport res = deliverOne(report, teamReportsDir, null);
        if (res.deliveryState() == DeliveryState.QUEUED
            || res.deliveryState() == DeliveryState.COPIED) {
          anyDeferred = true;
          pendingDeliveryHint.set(true);
        } else if (res.deliveryState() == DeliveryState.VERIFIED) {
          anyVerified = true;
        }
        processed.add(res);
      }
      if (anyDeferred) {
        nextRetryEpochMs = now + retryDelayMs;
        retryDelayMs = Math.min(MAX_RETRY_DELAY_MS, retryDelayMs * 2L);
      } else if (anyVerified) {
        nextRetryEpochMs = 0L;
        retryDelayMs = INITIAL_RETRY_DELAY_MS;
      }
      return processed;
    }
  }

  /**
   * Test hook that stops after the {@code COPIED} transition so callers can inspect both states.
   */
  ProblemReport deliverOne(ProblemReport report, Path teamReportsDir, Runnable afterCopyHook) {
    synchronized (deliveryLock) {
      Path dir = report.reportDir();
      ProblemReport current = report;
      boolean copiedOnDisk = report.deliveryState() == DeliveryState.COPIED;
      try {
        Files.createDirectories(teamReportsDir);
        Path localZip = current.localZip();
        String expectedSha = current.localZipSha256();
        if (!Files.isRegularFile(localZip) || expectedSha.isBlank()) {
          current = rebuildLocalZip(current);
          localZip = current.localZip();
          expectedSha = current.localZipSha256();
        }
        String zipName = current.zipFileName();
        Path destZip = teamReportsDir.resolve(zipName);

        boolean alreadyPresentAndMatches = false;
        if (Files.isRegularFile(destZip)) {
          try {
            LocalFileSupport.verifyZipReadableAndSha(
                destZip, expectedSha, requiredEntries(current));
            alreadyPresentAndMatches = true;
          } catch (IOException corruptedOrPartial) {
            alreadyPresentAndMatches = false;
          }
        }

        ProblemReport copied = current;
        if (!alreadyPresentAndMatches) {
          copyAtomicViaPart(localZip, destZip);
          copied =
              new ProblemReport(
                  current.incidentId(),
                  current.sourceAttemptId(),
                  current.autoSaved(),
                  DeliveryState.COPIED,
                  current.createdAtEpochMs(),
                  clockMs.getAsLong(),
                  current.robotName(),
                  current.symptoms(),
                  expectedSha,
                  zipName,
                  "Copied to team folder; verifying ZIP integrity.",
                  dir,
                  localZip);
          writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(copied), true);
          current = copied;
          copiedOnDisk = true;
          if (afterCopyHook != null) {
            afterCopyHook.run();
          }
        }

        LocalFileSupport.verifyZipReadableAndSha(destZip, expectedSha, requiredEntries(copied));
        ProblemReport verified =
            new ProblemReport(
                copied.incidentId(),
                copied.sourceAttemptId(),
                copied.autoSaved(),
                DeliveryState.VERIFIED,
                copied.createdAtEpochMs(),
                clockMs.getAsLong(),
                copied.robotName(),
                copied.symptoms(),
                expectedSha,
                zipName,
                "Copied to team folder ("
                    + zipName
                    + ", SHA-256 matched locally; not yet mentor confirmed on another device).",
                dir,
                localZip);
        writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(verified), true);
        return verified;
      } catch (IOException ex) {
        // Keep transient I/O errors retryable so offline/flaky Drive reconnects deliver the copy.
        DeliveryState retryState = copiedOnDisk ? DeliveryState.COPIED : DeliveryState.QUEUED;
        ProblemReport deferred =
            new ProblemReport(
                current.incidentId(),
                current.sourceAttemptId(),
                current.autoSaved(),
                retryState,
                current.createdAtEpochMs(),
                clockMs.getAsLong(),
                current.robotName(),
                current.symptoms(),
                current.localZipSha256(),
                current.deliveredFileName(),
                "Delivery deferred (will retry): " + ex.getMessage(),
                dir,
                current.localZip());
        try {
          writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(deferred), true);
        } catch (IOException ignored) {
        }
        return deferred;
      } catch (RuntimeException ex) {
        ProblemReport failed =
            new ProblemReport(
                current.incidentId(),
                current.sourceAttemptId(),
                current.autoSaved(),
                DeliveryState.FAILED,
                current.createdAtEpochMs(),
                clockMs.getAsLong(),
                current.robotName(),
                current.symptoms(),
                current.localZipSha256(),
                current.deliveredFileName(),
                "Delivery failed: " + ex.getMessage(),
                dir,
                current.localZip());
        try {
          writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(failed), true);
        } catch (IOException ignored) {
        }
        return failed;
      }
    }
  }

  /**
   * Manually records that a mentor on another device opened this problem report archive. Never set
   * automatically from a local Drive folder copy.
   */
  public ProblemReport confirmMentorReceived(String incidentId, String note) throws IOException {
    Path dir = reportsRoot.resolve(sanitizeId(incidentId));
    ProblemReport existing =
        readReport(dir)
            .orElseThrow(() -> new IOException("Problem report not found: " + incidentId));
    if (existing.deliveryState() != DeliveryState.VERIFIED
        && existing.deliveryState() != DeliveryState.MENTOR_CONFIRMED) {
      throw new IOException(
          "Report must be copied to the team folder before marking mentor confirmed (current: "
              + existing.deliveryState().displayLabel()
              + ").");
    }
    String cleanNote = sanitize(note != null ? note.replace('\r', ' ').replace('\n', ' ') : "");
    String detail =
        cleanNote.isBlank()
            ? "Mentor confirmed opening the matching receipt on another device."
            : "Mentor confirmed: " + cleanNote;
    ProblemReport confirmed =
        new ProblemReport(
            existing.incidentId(),
            existing.sourceAttemptId(),
            existing.autoSaved(),
            DeliveryState.MENTOR_CONFIRMED,
            existing.createdAtEpochMs(),
            clockMs.getAsLong(),
            existing.robotName(),
            existing.symptoms(),
            existing.localZipSha256(),
            existing.deliveredFileName(),
            detail,
            existing.reportDir(),
            existing.localZip());
    writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(confirmed), true);
    return confirmed;
  }

  /** Exports a verified sanitized ZIP directly to a removable USB drive folder or ZIP path. */
  public Path exportToUsbZip(String incidentId, Path destinationDirOrZip) throws IOException {
    Objects.requireNonNull(destinationDirOrZip, "destination must not be null");
    Path dir = reportsRoot.resolve(sanitizeId(incidentId));
    ProblemReport report =
        readReport(dir)
            .orElseThrow(() -> new IOException("Problem report not found: " + incidentId));
    if (!Files.isRegularFile(report.localZip()) || report.localZipSha256().isBlank()) {
      report = rebuildLocalZip(report);
    }
    Path target =
        destinationDirOrZip.toString().toLowerCase(Locale.ROOT).endsWith(".zip")
            ? destinationDirOrZip
            : destinationDirOrZip.resolve(report.zipFileName());
    if (target.getParent() != null) {
      Files.createDirectories(target.getParent());
    }
    copyAtomicViaPart(report.localZip(), target);
    LocalFileSupport.verifyZipReadableAndSha(
        target, report.localZipSha256(), requiredEntries(report));
    return target;
  }

  public List<ProblemReport> listReports() {
    if (!Files.isDirectory(reportsRoot)) {
      return List.of();
    }
    List<ProblemReport> list = new ArrayList<>();
    try (Stream<Path> dirs = Files.list(reportsRoot)) {
      for (Path d : dirs.filter(Files::isDirectory).toList()) {
        readReport(d).ifPresent(list::add);
      }
    } catch (IOException ignored) {
      return List.of();
    }
    list.sort(
        Comparator.comparingLong(ProblemReport::createdAtEpochMs)
            .reversed()
            .thenComparing(ProblemReport::incidentId, Comparator.reverseOrder()));
    return List.copyOf(list);
  }

  public Optional<ProblemReport> readReport(Path dir) {
    if (dir == null) {
      return Optional.empty();
    }
    Path json = dir.resolve(INCIDENT_JSON);
    if (!Files.isRegularFile(json)) {
      return Optional.empty();
    }
    try {
      Map<String, String> m =
          FluxJson.parseFlatObject(Files.readString(json, StandardCharsets.UTF_8));
      String id = FluxJson.optionalString(m, "incidentId", dir.getFileName().toString());
      DeliveryState state =
          DeliveryState.valueOf(
              FluxJson.optionalString(m, "deliveryState", "LOCAL").toUpperCase(Locale.ROOT));
      return Optional.of(
          new ProblemReport(
              id,
              FluxJson.optionalString(m, "sourceAttemptId", ""),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "autoSaved", "false")),
              state,
              FluxJson.optionalLong(m, "createdAtEpochMs", 0L),
              FluxJson.optionalLong(m, "updatedAtEpochMs", 0L),
              FluxJson.optionalString(m, "robotName", "unknown"),
              FluxJson.optionalString(m, "symptoms", ""),
              FluxJson.optionalString(m, "localZipSha256", ""),
              FluxJson.optionalString(m, "deliveredFileName", ""),
              FluxJson.optionalString(m, "deliveryDetail", ""),
              dir,
              dir.resolve("problem-report_" + id + ".zip")));
    } catch (IOException | IllegalArgumentException ex) {
      return Optional.empty();
    }
  }

  private ProblemReport createReportInternal(
      String incidentId,
      String sourceAttemptId,
      boolean autoSaved,
      DeliveryState initialState,
      List<String> symptoms,
      String note,
      ReportContext ctx,
      List<AttemptRecord> attemptsToAttach)
      throws IOException {
    long now = clockMs.getAsLong();
    Path dir = reportsRoot.resolve(incidentId);
    writer.createDirectories(dir);
    ReportPreview preview = buildPreview(symptoms, note, ctx, now);
    writer.writeStringAtomic(dir.resolve(SUMMARY_TXT), preview.summaryText(), true);
    if (attemptsToAttach != null) {
      Path attemptsOut = dir.resolve("attempts");
      writer.createDirectories(attemptsOut);
      for (AttemptRecord a : attemptsToAttach) {
        if (a != null && a.reportFile() != null && Files.isRegularFile(a.reportFile())) {
          String raw = Files.readString(a.reportFile(), StandardCharsets.UTF_8);
          writer.writeStringAtomic(
              attemptsOut.resolve(sanitizeFileName(a.attemptId()) + ".txt"), sanitize(raw), true);
        }
      }
    }
    String symptomsJoined =
        symptoms == null || symptoms.isEmpty() ? "" : sanitize(String.join("; ", symptoms));
    ProblemReport draft =
        new ProblemReport(
            incidentId,
            sourceAttemptId != null ? sourceAttemptId : "",
            autoSaved,
            initialState,
            now,
            now,
            sanitize(nonEmpty(ctx.robotName(), "unknown")),
            symptomsJoined,
            "",
            "",
            initialState == DeliveryState.QUEUED
                ? "Queued locally; waiting for team folder."
                : "Saved locally on this laptop only.",
            dir,
            dir.resolve("problem-report_" + incidentId + ".zip"));
    writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(draft), true);
    return rebuildLocalZip(draft);
  }

  private ProblemReport rebuildLocalZip(ProblemReport report) throws IOException {
    Path dir = report.reportDir();
    Path localZip = report.localZip();
    Path tmpZip = dir.resolve(localZip.getFileName().toString() + ".part");
    String prefix = report.incidentId() + "/";
    Set<String> written = new LinkedHashSet<>();
    try (OutputStream fos = Files.newOutputStream(tmpZip);
        ZipOutputStream zos = new ZipOutputStream(fos, StandardCharsets.UTF_8);
        Stream<Path> walk = Files.walk(dir)) {
      for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
        String name = p.getFileName().toString();
        if (name.endsWith(".zip")
            || name.endsWith(".part")
            || name.endsWith(".tmp")
            || LocalFileSupport.isExcludedMediaFile(name)) {
          continue;
        }
        String rel = dir.relativize(p).toString().replace('\\', '/');
        String entryName = prefix + rel;
        written.add(entryName);
        zos.putNextEntry(new ZipEntry(entryName));
        Files.copy(p, zos);
        zos.closeEntry();
      }
      zos.finish();
    }
    moveReplacing(tmpZip, localZip);
    String sha = LocalFileSupport.sha256Hex(localZip);
    LocalFileSupport.verifyZipReadableAndSha(localZip, sha, written);
    ProblemReport updated =
        new ProblemReport(
            report.incidentId(),
            report.sourceAttemptId(),
            report.autoSaved(),
            report.deliveryState(),
            report.createdAtEpochMs(),
            clockMs.getAsLong(),
            report.robotName(),
            report.symptoms(),
            sha,
            report.deliveredFileName(),
            report.deliveryDetail(),
            dir,
            localZip);
    writer.writeStringAtomic(dir.resolve(INCIDENT_JSON), formatIncidentJson(updated), true);
    synchronized (deliveryLock) {
      nextRetryEpochMs = 0L;
      retryDelayMs = INITIAL_RETRY_DELAY_MS;
      pendingDeliveryHint.set(true);
    }
    return updated;
  }

  private static List<String> requiredEntries(ProblemReport report) {
    String prefix = report.incidentId() + "/";
    return List.of(prefix + SUMMARY_TXT, prefix + INCIDENT_JSON);
  }

  private static void copyAtomicViaPart(Path src, Path dst) throws IOException {
    Path part = dst.resolveSibling("." + dst.getFileName().toString() + ".part");
    try {
      Files.copy(src, part, StandardCopyOption.REPLACE_EXISTING);
      moveReplacing(part, dst);
    } finally {
      try {
        Files.deleteIfExists(part);
      } catch (IOException ignored) {
      }
    }
  }

  private static void moveReplacing(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private String formatStatusWithAge(ReportContext ctx, long nowMs) {
    String headline = nonEmpty(ctx.statusHeadline(), "Unknown");
    if (ctx.lastContactEpochMs() <= 0L) {
      return headline + " (no contact recorded)";
    }
    long ageSec = Math.max(0L, (nowMs - ctx.lastContactEpochMs()) / 1_000L);
    return headline + " (last contact " + ageSec + " s ago)";
  }

  private String sanitize(String raw) {
    return LocalFileSupport.sanitizeForSharing(raw, userHome, laptopHost);
  }

  private static String sanitizeId(String raw) {
    String s = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
    if (s.isEmpty() || s.contains("..") || ".".equals(s)) {
      throw new IllegalArgumentException("Invalid report identifier: '" + raw + "'");
    }
    return s;
  }

  private static String sanitizeFileName(String raw) {
    return sanitizeId(raw);
  }

  private static String nonEmpty(String s, String fallback) {
    return (s == null || s.isBlank()) ? fallback : s.trim();
  }

  private static String formatIncidentJson(ProblemReport r) {
    return "{\n"
        + "  \"incidentId\": "
        + FluxJson.quote(r.incidentId())
        + ",\n"
        + "  \"sourceAttemptId\": "
        + FluxJson.quote(r.sourceAttemptId())
        + ",\n"
        + "  \"autoSaved\": "
        + r.autoSaved()
        + ",\n"
        + "  \"deliveryState\": "
        + FluxJson.quote(r.deliveryState().name())
        + ",\n"
        + "  \"createdAtEpochMs\": "
        + r.createdAtEpochMs()
        + ",\n"
        + "  \"updatedAtEpochMs\": "
        + r.updatedAtEpochMs()
        + ",\n"
        + "  \"robotName\": "
        + FluxJson.quote(r.robotName())
        + ",\n"
        + "  \"symptoms\": "
        + FluxJson.quote(r.symptoms())
        + ",\n"
        + "  \"localZipSha256\": "
        + FluxJson.quote(r.localZipSha256())
        + ",\n"
        + "  \"deliveredFileName\": "
        + FluxJson.quote(r.deliveredFileName())
        + ",\n"
        + "  \"deliveryDetail\": "
        + FluxJson.quote(r.deliveryDetail())
        + "\n}\n";
  }
}
