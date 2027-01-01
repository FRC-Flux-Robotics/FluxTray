package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Persistent local attempt journal ({@code TRAY-UX-01}) stored under {@code <stateDir>/attempts/}.
 *
 * <p>Every attempt starts a brand-new folder containing {@code attempt.json}, append-only {@code
 * events.log}, and plain-English {@code report.txt} readable outside FluxTray. On startup, any
 * leftover {@code IN_PROGRESS} attempt whose process ended is marked {@code INTERRUPTED} and never
 * resumed. Write failures (such as a full disk) emit {@value LocalFileSupport#REPORT_NOT_SAVED}
 * with an alternate destination.
 */
public final class AttemptJournal {

  public static final String ATTEMPTS_DIR_NAME = "attempts";
  static final String ATTEMPT_JSON = "attempt.json";
  static final String EVENTS_LOG = "events.log";
  static final String REPORT_TXT = "report.txt";
  static final String LAST_VERIFIED_FILE = "last-verified-change.json";
  private static final int MAX_RETAINED_LINES = 400;
  private static final java.util.regex.Pattern SAFE_ATTEMPT_ID =
      java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{4,96}$");
  private static final DateTimeFormatter ID_FMT =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);

  public enum AttemptKind {
    LAPTOP_SETUP,
    INITIALIZE,
    APP_UPDATE,
    ROBOT_DEPLOY,
    CONFIG_CHANGE,
    RESTORE_STABLE,
    ROLLBACK,
    LOG_PULL,
    FMS_FIELD_CAPTURE,
    FMS_PIT_SYNC
  }

  public enum AttemptResult {
    IN_PROGRESS,
    SUCCESS,
    INSTALLED_NOT_VERIFIED,
    HELD,
    CANCELLED,
    FAILED,
    INTERRUPTED;

    public boolean isTerminal() {
      return this != IN_PROGRESS;
    }

    public boolean shouldAutoSaveProblem() {
      return this == FAILED
          || this == INTERRUPTED
          || this == HELD
          || this == INSTALLED_NOT_VERIFIED;
    }
  }

  public record SaveStatus(
      boolean saved, Path reportFile, String warning, String alternateDestination) {
    static SaveStatus ok(Path reportFile) {
      return new SaveStatus(true, reportFile, "", "");
    }

    static SaveStatus failed(Path dir, IOException ex) {
      String alt = LocalFileSupport.pickAlternateReportDestination(dir);
      String detail =
          (ex != null && ex.getMessage() != null && !ex.getMessage().isBlank())
              ? ex.getMessage().trim()
              : "disk write error";
      String warn =
          LocalFileSupport.REPORT_NOT_SAVED + " (" + detail + "). Save a copy to " + alt + ".";
      return new SaveStatus(false, null, warn, alt);
    }
  }

  public record AttemptRecord(
      String attemptId,
      AttemptKind kind,
      AttemptResult result,
      long startedAtEpochMs,
      long updatedAtEpochMs,
      long finishedAtEpochMs,
      long pid,
      long processStartEpochMs,
      String intendedRobot,
      String observedRobot,
      String platform,
      String appVersion,
      String targetVersion,
      String observedVersion,
      String lastVerifiedChange,
      String exitCode,
      String summary,
      Path attemptDir,
      Path reportFile,
      String parentAttemptId,
      String lastPhase,
      String nextAction) {

    public AttemptRecord(
        String attemptId,
        AttemptKind kind,
        AttemptResult result,
        long startedAtEpochMs,
        long updatedAtEpochMs,
        long finishedAtEpochMs,
        long pid,
        long processStartEpochMs,
        String intendedRobot,
        String observedRobot,
        String platform,
        String appVersion,
        String targetVersion,
        String observedVersion,
        String lastVerifiedChange,
        String exitCode,
        String summary,
        Path attemptDir,
        Path reportFile) {
      this(
          attemptId,
          kind,
          result,
          startedAtEpochMs,
          updatedAtEpochMs,
          finishedAtEpochMs,
          pid,
          processStartEpochMs,
          intendedRobot,
          observedRobot,
          platform,
          appVersion,
          targetVersion,
          observedVersion,
          lastVerifiedChange,
          exitCode,
          summary,
          attemptDir,
          reportFile,
          "",
          "",
          "");
    }

    public AttemptRecord {
      parentAttemptId = parentAttemptId != null ? parentAttemptId : "";
      lastPhase = lastPhase != null ? lastPhase : "";
      nextAction = nextAction != null ? nextAction : "";
    }

    public String startedAtIso() {
      return startedAtEpochMs > 0L ? Instant.ofEpochMilli(startedAtEpochMs).toString() : "";
    }

    public String finishedAtIso() {
      return finishedAtEpochMs > 0L ? Instant.ofEpochMilli(finishedAtEpochMs).toString() : "";
    }
  }

  private final Path attemptsRoot;
  private final LongSupplier clockMs;
  private final NotificationSink notifications;
  private final LocalFileSupport.WritePort writer;
  private final BiPredicate<Long, Long> isProcessAlive;
  private final long currentPid;
  private final long currentProcessStartMs;
  private final String appVersion;
  private final AtomicLong seq = new AtomicLong(0L);
  private volatile Consumer<AttemptRecord> terminalListener = null;
  private volatile SaveStatus lastSaveStatus = new SaveStatus(true, null, "", "");

  public AttemptJournal(
      Path stateDir, LongSupplier clockMs, NotificationSink notifications, String appVersion) {
    this(
        stateDir,
        clockMs,
        notifications,
        appVersion,
        LocalFileSupport.DEFAULT_WRITER,
        AttemptJournal::defaultIsProcessAlive,
        ProcessHandle.current().pid(),
        currentProcessStartEpochMs());
  }

  AttemptJournal(
      Path stateDir,
      LongSupplier clockMs,
      NotificationSink notifications,
      String appVersion,
      LocalFileSupport.WritePort writer,
      BiPredicate<Long, Long> isProcessAlive,
      long currentPid,
      long currentProcessStartMs) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.attemptsRoot = stateDir.resolve(ATTEMPTS_DIR_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.notifications = notifications != null ? notifications : (lvl, t, m) -> {};
    this.appVersion = appVersion != null ? appVersion : "unknown";
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
    this.isProcessAlive =
        isProcessAlive != null ? isProcessAlive : AttemptJournal::defaultIsProcessAlive;
    this.currentPid = currentPid;
    this.currentProcessStartMs = currentProcessStartMs;
  }

  public Path attemptsRoot() {
    return attemptsRoot;
  }

  public SaveStatus lastSaveStatus() {
    return lastSaveStatus;
  }

  public void setTerminalListener(Consumer<AttemptRecord> listener) {
    this.terminalListener = listener;
  }

  public static boolean isSafeAttemptId(String candidate) {
    if (candidate == null) {
      return false;
    }
    String trimmed = candidate.trim();
    return SAFE_ATTEMPT_ID.matcher(trimmed).matches() && !trimmed.contains("..");
  }

  /**
   * Starts a brand-new attempt record synchronously before the operation begins. Never reopens or
   * resumes a previous attempt folder.
   */
  public AttemptHandle startAttempt(
      AttemptKind kind,
      String intendedRobot,
      String platform,
      String targetVersion,
      String initialSummary) {
    return startAttempt(kind, intendedRobot, platform, targetVersion, initialSummary, "");
  }

  /**
   * Starts a brand-new attempt linked to an originating launcher/helper {@code parentAttemptId}.
   */
  public AttemptHandle startAttempt(
      AttemptKind kind,
      String intendedRobot,
      String platform,
      String targetVersion,
      String initialSummary,
      String parentAttemptId) {
    Objects.requireNonNull(kind, "kind must not be null");
    long now = clockMs.getAsLong();
    String id =
        ID_FMT.format(Instant.ofEpochMilli(now))
            + "_"
            + kind.name()
            + "_"
            + seq.incrementAndGet()
            + "_"
            + UUID.randomUUID().toString().substring(0, 8);
    Path dir = attemptsRoot.resolve(id);
    String lastVerified = readLastVerifiedChange();
    String cleanParent =
        (parentAttemptId != null && isSafeAttemptId(parentAttemptId)) ? parentAttemptId.trim() : "";
    AttemptHandle handle =
        new AttemptHandle(
            this,
            id,
            kind,
            now,
            safe(intendedRobot),
            safe(platform),
            appVersion,
            LocalFileSupport.sanitizeLine(safe(targetVersion)),
            lastVerified,
            LocalFileSupport.sanitizeLine(safe(initialSummary)),
            cleanParent,
            dir);
    handle.persistInitial();
    return handle;
  }

  /**
   * Appends a linked downstream phase/outcome into an existing launcher/helper attempt record so
   * launcher, helper, and setup result stay correlated under one attempt ID without clobbering the
   * launcher's own terminal result.
   */
  public synchronized boolean recordLinkedOutcome(
      String parentAttemptId, String phase, String outcome, String nextAction, String detail) {
    if (!isSafeAttemptId(parentAttemptId)) {
      return false;
    }
    Path root = attemptsRoot.toAbsolutePath().normalize();
    Path dir = root.resolve(parentAttemptId.trim()).normalize();
    if (!dir.startsWith(root) || !Files.isDirectory(dir)) {
      return false;
    }
    Path jsonFile = dir.resolve(ATTEMPT_JSON);
    if (!Files.isRegularFile(jsonFile)) {
      return false;
    }
    Optional<AttemptRecord> parsed = readAttempt(dir);
    if (parsed.isEmpty()) {
      return false;
    }
    AttemptRecord rec = parsed.get();
    long now = clockMs.getAsLong();
    String cleanPhase = LocalFileSupport.sanitizeLine(safe(phase));
    String cleanOutcome = LocalFileSupport.sanitizeLine(safe(outcome));
    String cleanNext = LocalFileSupport.sanitizeLine(safe(nextAction));
    String cleanDetail = LocalFileSupport.sanitizeLine(safe(detail));
    String line =
        Instant.ofEpochMilli(now)
            + " [PHASE] "
            + (cleanPhase.isEmpty() ? "linked-setup" : cleanPhase)
            + " ("
            + (cleanOutcome.isEmpty() ? "UPDATE" : cleanOutcome)
            + "): "
            + cleanDetail;
    AttemptRecord updated =
        new AttemptRecord(
            rec.attemptId(),
            rec.kind(),
            rec.result(),
            rec.startedAtEpochMs(),
            now,
            rec.finishedAtEpochMs(),
            rec.pid(),
            rec.processStartEpochMs(),
            rec.intendedRobot(),
            rec.observedRobot(),
            rec.platform(),
            rec.appVersion(),
            rec.targetVersion(),
            rec.observedVersion(),
            readLastVerifiedChange().equals("none recorded")
                ? rec.lastVerifiedChange()
                : readLastVerifiedChange(),
            rec.exitCode(),
            rec.summary(),
            dir,
            dir.resolve(REPORT_TXT),
            rec.parentAttemptId(),
            cleanPhase.isEmpty() ? rec.lastPhase() : cleanPhase,
            cleanNext.isEmpty() ? rec.nextAction() : cleanNext);
    try {
      writer.appendLine(dir.resolve(EVENTS_LOG), line, true);
      writer.writeStringAtomic(jsonFile, formatAttemptJson(updated, cleanOutcome), true);
      writer.writeStringAtomic(
          dir.resolve(REPORT_TXT), formatReportText(updated, readEvents(dir), cleanOutcome), true);
      return true;
    } catch (IOException ex) {
      recordSaveFailure(dir, ex);
      return false;
    }
  }

  /**
   * Marks any leftover {@code IN_PROGRESS} attempt whose originating process is gone as {@code
   * INTERRUPTED}, leaving a readable {@code report.txt} accessible outside FluxTray.
   */
  public List<AttemptRecord> reconcileInterruptedOnStartup() {
    List<AttemptRecord> interrupted = new ArrayList<>();
    if (!Files.isDirectory(attemptsRoot)) {
      return interrupted;
    }
    long now = clockMs.getAsLong();
    try (Stream<Path> dirs = Files.list(attemptsRoot)) {
      for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
        Optional<AttemptRecord> parsed = readAttempt(dir);
        if (parsed.isEmpty()) {
          continue;
        }
        AttemptRecord rec = parsed.get();
        if (rec.result() != AttemptResult.IN_PROGRESS) {
          continue;
        }
        boolean stillAlive =
            rec.pid() > 0L
                && !(rec.pid() == currentPid && rec.processStartEpochMs() != currentProcessStartMs)
                && isProcessAlive.test(rec.pid(), rec.processStartEpochMs());
        if (stillAlive) {
          continue;
        }
        AttemptRecord updated =
            new AttemptRecord(
                rec.attemptId(),
                rec.kind(),
                AttemptResult.INTERRUPTED,
                rec.startedAtEpochMs(),
                now,
                now,
                rec.pid(),
                rec.processStartEpochMs(),
                rec.intendedRobot(),
                rec.observedRobot(),
                rec.platform(),
                rec.appVersion(),
                rec.targetVersion(),
                rec.observedVersion(),
                rec.lastVerifiedChange(),
                "INTERRUPTED",
                "Interrupted before finishing (window closed or system restarted). Start a new"
                    + " attempt; this record is never resumed.",
                dir,
                dir.resolve(REPORT_TXT),
                rec.parentAttemptId(),
                rec.lastPhase().isEmpty() ? "interrupted" : rec.lastPhase(),
                "Start a fresh attempt (interrupted attempts are never resumed).");
        String eventLine =
            Instant.ofEpochMilli(now)
                + " [PHASE] startup-recovery: Process ended before completion; marked INTERRUPTED.";
        try {
          writer.appendLine(dir.resolve(EVENTS_LOG), eventLine, true);
          writer.writeStringAtomic(dir.resolve(ATTEMPT_JSON), formatAttemptJson(updated), true);
          writer.writeStringAtomic(
              dir.resolve(REPORT_TXT), formatReportText(updated, readEvents(dir)), true);
          lastSaveStatus = SaveStatus.ok(updated.reportFile());
        } catch (IOException ex) {
          recordSaveFailure(dir, ex);
        }
        interrupted.add(updated);
        notifyTerminal(updated);
      }
    } catch (IOException ex) {
      recordSaveFailure(attemptsRoot, ex);
    }
    return interrupted;
  }

  public List<AttemptRecord> listRecentAttempts(int limit) {
    if (!Files.isDirectory(attemptsRoot)) {
      return List.of();
    }
    int max = Math.max(1, limit);
    List<AttemptRecord> all = new ArrayList<>();
    try (Stream<Path> dirs = Files.list(attemptsRoot)) {
      for (Path dir : dirs.filter(Files::isDirectory).toList()) {
        readAttempt(dir).ifPresent(all::add);
      }
    } catch (IOException ignored) {
      return List.of();
    }
    all.sort(
        Comparator.comparingLong(AttemptRecord::startedAtEpochMs)
            .reversed()
            .thenComparing(AttemptRecord::attemptId, Comparator.reverseOrder()));
    return all.size() <= max ? List.copyOf(all) : List.copyOf(all.subList(0, max));
  }

  public Optional<AttemptRecord> readAttempt(Path attemptDir) {
    if (attemptDir == null) {
      return Optional.empty();
    }
    Path jsonFile = attemptDir.resolve(ATTEMPT_JSON);
    if (!Files.isRegularFile(jsonFile)) {
      return Optional.empty();
    }
    try {
      Map<String, String> m =
          FluxJson.parseFlatObject(Files.readString(jsonFile, StandardCharsets.UTF_8));
      AttemptKind kind =
          AttemptKind.valueOf(FluxJson.requireString(m, "kind").trim().toUpperCase(Locale.ROOT));
      AttemptResult result =
          AttemptResult.valueOf(
              FluxJson.requireString(m, "result").trim().toUpperCase(Locale.ROOT));
      return Optional.of(
          new AttemptRecord(
              FluxJson.optionalString(m, "attemptId", attemptDir.getFileName().toString()),
              kind,
              result,
              FluxJson.optionalLong(m, "startedAtEpochMs", 0L),
              FluxJson.optionalLong(m, "updatedAtEpochMs", 0L),
              FluxJson.optionalLong(m, "finishedAtEpochMs", 0L),
              FluxJson.optionalLong(m, "pid", 0L),
              FluxJson.optionalLong(m, "processStartEpochMs", 0L),
              FluxJson.optionalString(m, "intendedRobot", ""),
              FluxJson.optionalString(m, "observedRobot", ""),
              FluxJson.optionalString(m, "platform", ""),
              FluxJson.optionalString(m, "appVersion", ""),
              FluxJson.optionalString(m, "targetVersion", ""),
              FluxJson.optionalString(m, "observedVersion", ""),
              FluxJson.optionalString(m, "lastVerifiedChange", ""),
              FluxJson.optionalString(m, "exitCode", ""),
              FluxJson.optionalString(m, "summary", ""),
              attemptDir,
              attemptDir.resolve(REPORT_TXT),
              FluxJson.optionalString(m, "parentAttemptId", ""),
              FluxJson.optionalString(m, "lastPhase", ""),
              FluxJson.optionalString(m, "nextAction", "")));
    } catch (IOException | IllegalArgumentException ex) {
      return Optional.empty();
    }
  }

  public String readLastVerifiedChange() {
    Path file = attemptsRoot.resolve(LAST_VERIFIED_FILE);
    if (!Files.isRegularFile(file)) {
      return "none recorded";
    }
    try {
      Map<String, String> m =
          FluxJson.parseFlatObject(Files.readString(file, StandardCharsets.UTF_8));
      String summary = FluxJson.optionalString(m, "summary", "");
      return summary.isBlank() ? "none recorded" : summary;
    } catch (IOException | IllegalArgumentException ex) {
      return "none recorded";
    }
  }

  void recordVerifiedChange(AttemptKind kind, String robotId, String version, String summary) {
    long now = clockMs.getAsLong();
    String line =
        Instant.ofEpochMilli(now)
            + " "
            + kind
            + " robot="
            + (robotId != null && !robotId.isBlank() ? robotId : "unknown")
            + (version != null && !version.isBlank() ? " version=" + version : "")
            + (summary != null && !summary.isBlank() ? " — " + summary : "");
    String sanitized = LocalFileSupport.sanitizeLine(line);
    String json =
        "{\n  \"updatedAtEpochMs\": "
            + now
            + ",\n  \"summary\": "
            + FluxJson.quote(sanitized)
            + "\n}\n";
    try {
      writer.writeStringAtomic(attemptsRoot.resolve(LAST_VERIFIED_FILE), json, true);
    } catch (IOException ex) {
      recordSaveFailure(attemptsRoot, ex);
    }
  }

  void recordSaveFailure(Path dir, IOException ex) {
    SaveStatus status = SaveStatus.failed(dir, ex);
    lastSaveStatus = status;
    System.err.println("FluxTray ERROR: " + status.warning());
    notifications.notify("ERROR", LocalFileSupport.REPORT_NOT_SAVED, status.warning());
  }

  void notifyTerminal(AttemptRecord rec) {
    Consumer<AttemptRecord> listener = terminalListener;
    if (listener != null && rec.result().isTerminal()) {
      try {
        listener.accept(rec);
      } catch (RuntimeException ignored) {
      }
    }
  }

  private static List<String> readEvents(Path dir) {
    Path events = dir.resolve(EVENTS_LOG);
    if (!Files.isRegularFile(events)) {
      return List.of();
    }
    try {
      List<String> lines = Files.readAllLines(events, StandardCharsets.UTF_8);
      if (lines.size() > MAX_RETAINED_LINES) {
        return lines.subList(lines.size() - MAX_RETAINED_LINES, lines.size());
      }
      return lines;
    } catch (IOException ex) {
      return List.of();
    }
  }

  static String formatAttemptJson(AttemptRecord r) {
    return formatAttemptJson(r, "");
  }

  static String formatAttemptJson(AttemptRecord r, String linkedOutcome) {
    return "{\n"
        + "  \"attemptId\": "
        + FluxJson.quote(r.attemptId())
        + ",\n"
        + "  \"parentAttemptId\": "
        + FluxJson.quote(r.parentAttemptId())
        + ",\n"
        + "  \"kind\": "
        + FluxJson.quote(r.kind().name())
        + ",\n"
        + "  \"result\": "
        + FluxJson.quote(r.result().name())
        + ",\n"
        + "  \"lastPhase\": "
        + FluxJson.quote(r.lastPhase())
        + ",\n"
        + "  \"nextAction\": "
        + FluxJson.quote(r.nextAction())
        + (linkedOutcome != null && !linkedOutcome.isBlank()
            ? ",\n  \"linkedSetupOutcome\": " + FluxJson.quote(linkedOutcome)
            : "")
        + ",\n"
        + "  \"startedAtEpochMs\": "
        + r.startedAtEpochMs()
        + ",\n"
        + "  \"startedAtIso\": "
        + FluxJson.quote(r.startedAtIso())
        + ",\n"
        + "  \"updatedAtEpochMs\": "
        + r.updatedAtEpochMs()
        + ",\n"
        + "  \"finishedAtEpochMs\": "
        + r.finishedAtEpochMs()
        + ",\n"
        + "  \"pid\": "
        + r.pid()
        + ",\n"
        + "  \"processStartEpochMs\": "
        + r.processStartEpochMs()
        + ",\n"
        + "  \"intendedRobot\": "
        + FluxJson.quote(r.intendedRobot())
        + ",\n"
        + "  \"observedRobot\": "
        + FluxJson.quote(r.observedRobot())
        + ",\n"
        + "  \"platform\": "
        + FluxJson.quote(r.platform())
        + ",\n"
        + "  \"appVersion\": "
        + FluxJson.quote(r.appVersion())
        + ",\n"
        + "  \"targetVersion\": "
        + FluxJson.quote(r.targetVersion())
        + ",\n"
        + "  \"observedVersion\": "
        + FluxJson.quote(r.observedVersion())
        + ",\n"
        + "  \"lastVerifiedChange\": "
        + FluxJson.quote(r.lastVerifiedChange())
        + ",\n"
        + "  \"exitCode\": "
        + FluxJson.quote(r.exitCode())
        + ",\n"
        + "  \"summary\": "
        + FluxJson.quote(r.summary())
        + "\n}\n";
  }

  static String formatReportText(AttemptRecord r, List<String> events) {
    return formatReportText(r, events, "");
  }

  static String formatReportText(AttemptRecord r, List<String> events, String linkedOutcome) {
    StringBuilder sb = new StringBuilder(1024);
    sb.append("FLUX 10413 — FluxTray Attempt Report\n");
    sb.append("====================================\n");
    sb.append("Attempt ID           : ").append(r.attemptId()).append('\n');
    if (!r.parentAttemptId().isEmpty()) {
      sb.append("Launcher Attempt ID  : ").append(r.parentAttemptId()).append('\n');
    }
    sb.append("Operation            : ").append(r.kind()).append('\n');
    sb.append("Result               : ").append(r.result()).append('\n');
    if (!r.lastPhase().isEmpty()) {
      sb.append("Phase                : ").append(r.lastPhase()).append('\n');
    }
    if (linkedOutcome != null && !linkedOutcome.isBlank()) {
      sb.append("Linked Setup Outcome : ").append(linkedOutcome).append('\n');
    }
    sb.append("Started (UTC)        : ").append(r.startedAtIso()).append('\n');
    sb.append("Finished (UTC)       : ")
        .append(r.finishedAtIso().isEmpty() ? "(still running)" : r.finishedAtIso())
        .append('\n');
    sb.append("Intended Robot       : ")
        .append(r.intendedRobot().isEmpty() ? "(not specified)" : r.intendedRobot())
        .append('\n');
    sb.append("Observed Robot       : ")
        .append(r.observedRobot().isEmpty() ? "(unknown)" : r.observedRobot())
        .append('\n');
    sb.append("Platform             : ").append(r.platform()).append('\n');
    sb.append("FluxTray Version     : ").append(r.appVersion()).append('\n');
    sb.append("Target Version       : ")
        .append(r.targetVersion().isEmpty() ? "(none)" : r.targetVersion())
        .append('\n');
    sb.append("Observed Version     : ")
        .append(r.observedVersion().isEmpty() ? "(unknown)" : r.observedVersion())
        .append('\n');
    sb.append("Last Verified Change : ").append(r.lastVerifiedChange()).append('\n');
    sb.append("Exit Code            : ")
        .append(r.exitCode().isEmpty() ? "(none)" : r.exitCode())
        .append('\n');
    sb.append("Summary              : ").append(r.summary()).append('\n');
    if (!r.nextAction().isEmpty()) {
      sb.append("Next Action          : ").append(r.nextAction()).append('\n');
    }
    sb.append("\nTimeline & Sanitized Output\n");
    sb.append("---------------------------\n");
    for (String ev : events) {
      sb.append(ev).append('\n');
    }
    return sb.toString();
  }

  private static boolean defaultIsProcessAlive(long pid, long expectedStartEpochMs) {
    Optional<ProcessHandle> handle = ProcessHandle.of(pid);
    if (handle.isEmpty() || !handle.get().isAlive()) {
      return false;
    }
    if (expectedStartEpochMs <= 0L) {
      return true;
    }
    return handle
        .get()
        .info()
        .startInstant()
        .map(inst -> Math.abs(inst.toEpochMilli() - expectedStartEpochMs) <= 2_000L)
        .orElse(true);
  }

  private static long currentProcessStartEpochMs() {
    return ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }

  /** Mutable handle for one live attempt; refuses updates after reaching a terminal state. */
  public static final class AttemptHandle {
    private final AttemptJournal journal;
    private final String attemptId;
    private final AttemptKind kind;
    private final long startedAtEpochMs;
    private final String intendedRobot;
    private final String platform;
    private final String appVersion;
    private final String lastVerifiedChange;
    private final String parentAttemptId;
    private final Path attemptDir;
    private final List<String> events = new ArrayList<>();

    private String targetVersion;
    private String observedRobot = "";
    private String observedVersion = "";
    private String exitCode = "";
    private String lastPhase = "start";
    private String nextAction = "";
    private String summary;
    private long updatedAtEpochMs;
    private long finishedAtEpochMs = 0L;
    private AttemptResult result = AttemptResult.IN_PROGRESS;
    private SaveStatus saveStatus = new SaveStatus(true, null, "", "");

    private AttemptHandle(
        AttemptJournal journal,
        String attemptId,
        AttemptKind kind,
        long startedAtEpochMs,
        String intendedRobot,
        String platform,
        String appVersion,
        String targetVersion,
        String lastVerifiedChange,
        String summary,
        String parentAttemptId,
        Path attemptDir) {
      this.journal = journal;
      this.attemptId = attemptId;
      this.kind = kind;
      this.startedAtEpochMs = startedAtEpochMs;
      this.updatedAtEpochMs = startedAtEpochMs;
      this.intendedRobot = intendedRobot;
      this.platform = platform;
      this.appVersion = appVersion;
      this.targetVersion = targetVersion;
      this.lastVerifiedChange = lastVerifiedChange;
      this.summary = summary;
      this.parentAttemptId = parentAttemptId != null ? parentAttemptId : "";
      this.attemptDir = attemptDir;
    }

    public String attemptId() {
      return attemptId;
    }

    public String parentAttemptId() {
      return parentAttemptId;
    }

    public String effectiveAttemptId() {
      return parentAttemptId.isEmpty() ? attemptId : parentAttemptId;
    }

    public Path attemptDir() {
      return attemptDir;
    }

    public Path reportFile() {
      return attemptDir.resolve(REPORT_TXT);
    }

    public synchronized SaveStatus saveStatus() {
      return saveStatus;
    }

    public synchronized AttemptRecord snapshot() {
      return new AttemptRecord(
          attemptId,
          kind,
          result,
          startedAtEpochMs,
          updatedAtEpochMs,
          finishedAtEpochMs,
          journal.currentPid,
          journal.currentProcessStartMs,
          intendedRobot,
          observedRobot,
          platform,
          appVersion,
          targetVersion,
          observedVersion,
          lastVerifiedChange,
          exitCode,
          summary,
          attemptDir,
          attemptDir.resolve(REPORT_TXT),
          parentAttemptId,
          lastPhase,
          nextAction);
    }

    void persistInitial() {
      synchronized (this) {
        String initLine =
            Instant.ofEpochMilli(startedAtEpochMs)
                + " [PHASE] start: "
                + (summary.isEmpty() ? kind.name() : summary);
        events.add(initLine);
        try {
          journal.writer.createDirectories(attemptDir);
          writeAll(initLine);
        } catch (IOException ex) {
          saveStatus = SaveStatus.failed(attemptDir, ex);
          journal.recordSaveFailure(attemptDir, ex);
        }
      }
    }

    public synchronized void setObservedRobot(String robotId) {
      if (result.isTerminal() || robotId == null || robotId.isBlank()) {
        return;
      }
      this.observedRobot = LocalFileSupport.sanitizeLine(robotId);
      persistMetadataQuietly();
    }

    public synchronized void setTargetVersion(String version) {
      if (result.isTerminal() || version == null || version.isBlank()) {
        return;
      }
      this.targetVersion = LocalFileSupport.sanitizeLine(version);
      persistMetadataQuietly();
    }

    public synchronized void setObservedVersion(String version) {
      if (result.isTerminal() || version == null || version.isBlank()) {
        return;
      }
      this.observedVersion = LocalFileSupport.sanitizeLine(version);
      persistMetadataQuietly();
    }

    public synchronized void setNextAction(String nextAction) {
      if (result.isTerminal() || nextAction == null) {
        return;
      }
      this.nextAction = LocalFileSupport.sanitizeLine(nextAction);
      persistMetadataQuietly();
    }

    public synchronized void recordPhase(String phase, String detail) {
      if (result.isTerminal()) {
        return;
      }
      updatedAtEpochMs = journal.clockMs.getAsLong();
      String cleanPhase = LocalFileSupport.sanitizeLine(safe(phase));
      if (!cleanPhase.isEmpty()) {
        this.lastPhase = cleanPhase;
      }
      String line =
          Instant.ofEpochMilli(updatedAtEpochMs)
              + " [PHASE] "
              + cleanPhase
              + ": "
              + LocalFileSupport.sanitizeLine(safe(detail));
      appendAndPersist(line);
    }

    public synchronized void recordOutput(String rawLine) {
      if (result.isTerminal()) {
        return;
      }
      String clean = LocalFileSupport.sanitizeLine(rawLine);
      if (clean.isEmpty()) {
        return;
      }
      updatedAtEpochMs = journal.clockMs.getAsLong();
      String line = Instant.ofEpochMilli(updatedAtEpochMs) + " [OUT] " + clean;
      appendAndPersist(line);
    }

    public synchronized AttemptRecord finish(
        AttemptResult terminalResult, String exitCode, String finalSummary) {
      return finish(terminalResult, exitCode, finalSummary, isDefaultVerifiedChangeKind(kind));
    }

    public synchronized AttemptRecord finish(
        AttemptResult terminalResult,
        String exitCode,
        String finalSummary,
        boolean recordAsVerifiedChange) {
      if (result.isTerminal()) {
        return snapshot();
      }
      AttemptResult effective =
          (terminalResult == null || terminalResult == AttemptResult.IN_PROGRESS)
              ? AttemptResult.FAILED
              : terminalResult;
      long now = journal.clockMs.getAsLong();
      this.result = effective;
      this.updatedAtEpochMs = now;
      this.finishedAtEpochMs = now;
      this.exitCode = LocalFileSupport.sanitizeLine(safe(exitCode));
      this.summary = LocalFileSupport.sanitizeLine(safe(finalSummary));
      String line =
          Instant.ofEpochMilli(now)
              + " [PHASE] finish ("
              + effective
              + (this.exitCode.isEmpty() ? "" : ", exit=" + this.exitCode)
              + "): "
              + this.summary;
      appendAndPersist(line);
      AttemptRecord rec = snapshot();
      if (effective == AttemptResult.SUCCESS && recordAsVerifiedChange) {
        String ver = !observedVersion.isEmpty() ? observedVersion : targetVersion;
        String bot = !observedRobot.isEmpty() ? observedRobot : intendedRobot;
        journal.recordVerifiedChange(kind, bot, ver, this.summary);
      }
      journal.notifyTerminal(rec);
      return rec;
    }

    private static boolean isDefaultVerifiedChangeKind(AttemptKind kind) {
      return kind == AttemptKind.ROBOT_DEPLOY
          || kind == AttemptKind.CONFIG_CHANGE
          || kind == AttemptKind.RESTORE_STABLE
          || kind == AttemptKind.ROLLBACK
          || kind == AttemptKind.APP_UPDATE
          || kind == AttemptKind.INITIALIZE;
    }

    private void appendAndPersist(String eventLine) {
      events.add(eventLine);
      while (events.size() > MAX_RETAINED_LINES) {
        events.remove(0);
      }
      try {
        writeAll(eventLine);
      } catch (IOException ex) {
        saveStatus = SaveStatus.failed(attemptDir, ex);
        journal.recordSaveFailure(attemptDir, ex);
      }
    }

    private void persistMetadataQuietly() {
      updatedAtEpochMs = journal.clockMs.getAsLong();
      AttemptRecord rec = snapshot();
      try {
        journal.writer.writeStringAtomic(
            attemptDir.resolve(ATTEMPT_JSON), formatAttemptJson(rec), true);
        journal.writer.writeStringAtomic(
            attemptDir.resolve(REPORT_TXT), formatReportText(rec, events), true);
        saveStatus = SaveStatus.ok(rec.reportFile());
        journal.lastSaveStatus = saveStatus;
      } catch (IOException ex) {
        saveStatus = SaveStatus.failed(attemptDir, ex);
        journal.recordSaveFailure(attemptDir, ex);
      }
    }

    private void writeAll(String newEventLine) throws IOException {
      AttemptRecord rec = snapshot();
      journal.writer.appendLine(attemptDir.resolve(EVENTS_LOG), newEventLine, true);
      journal.writer.writeStringAtomic(
          attemptDir.resolve(ATTEMPT_JSON), formatAttemptJson(rec), true);
      journal.writer.writeStringAtomic(
          attemptDir.resolve(REPORT_TXT), formatReportText(rec, events), true);
      saveStatus = SaveStatus.ok(rec.reportFile());
      journal.lastSaveStatus = saveStatus;
    }
  }
}
