package frc.flux.tray;

import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Persistent run-capture receipt store ({@code TRAY-UX-03}) under {@code <stateDir>/receipts/}.
 *
 * <p>Records explicit {@code VERIFIED}, {@code MISSING}, {@code SKIPPED}, {@code PENDING}, or
 * {@code FAILED} status for all six run outputs (robot logs, laptop logs, audio, snapshot, archive,
 * and upload). Incomplete receipts stay flagged in {@link #listAttentionReceipts()} across
 * reconnects, restarts, and later successful pulls until resolved or dismissed.
 */
public final class RunReceiptStore {

  public static final String RECEIPTS_DIR_NAME = "receipts";
  private static final int MAX_COMPLETED_RETAINED = 50;
  private static final DateTimeFormatter ID_FMT =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter LIST_TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);
  private static final Pattern MATCH_LABEL_PATTERN =
      Pattern.compile("(?i)(Qual|Practice|Playoff|Elim|Match|SF|QF|F)[-_ ]?(\\d+(?:[-_]\\d+)?)");
  static final Set<String> VIDEO_EXTENSIONS =
      Set.of(".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v");

  public enum ArtifactState {
    VERIFIED,
    MISSING,
    SKIPPED,
    PENDING,
    FAILED
  }

  /**
   * Plain-language delivery stage; only {@link #MENTOR_CONFIRMED} means another device opened it.
   */
  public enum EvidenceState {
    SAVED_LOCALLY("Evidence saved locally"),
    QUEUED("Queued"),
    COPIED_TO_TEAM_FOLDER("Copied to team folder"),
    MENTOR_CONFIRMED("Mentor confirmed");

    private final String label;

    EvidenceState(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  public record ArtifactStatus(ArtifactState state, String detail) {
    public ArtifactStatus {
      state = state != null ? state : ArtifactState.PENDING;
      detail = detail != null ? detail : "";
    }
  }

  public record RunReceipt(
      String receiptId,
      String runId,
      String attemptId,
      String kind,
      String robotId,
      String preset,
      long createdAtEpochMs,
      long updatedAtEpochMs,
      ArtifactStatus robotLogs,
      ArtifactStatus laptopLogs,
      ArtifactStatus audio,
      ArtifactStatus snapshot,
      ArtifactStatus archive,
      ArtifactStatus upload,
      boolean needsAttention,
      boolean robotPowerNeeded,
      String retryWhen,
      String errorSummary,
      String zipFileName,
      boolean dismissed,
      String matchLabel,
      String note,
      String linkedVideoPath,
      boolean mentorConfirmed,
      long mentorConfirmedAtEpochMs,
      String mentorConfirmedNote) {

    public RunReceipt(
        String receiptId,
        String runId,
        String attemptId,
        String kind,
        String robotId,
        String preset,
        long createdAtEpochMs,
        long updatedAtEpochMs,
        ArtifactStatus robotLogs,
        ArtifactStatus laptopLogs,
        ArtifactStatus audio,
        ArtifactStatus snapshot,
        ArtifactStatus archive,
        ArtifactStatus upload,
        boolean needsAttention,
        boolean robotPowerNeeded,
        String retryWhen,
        String errorSummary,
        String zipFileName,
        boolean dismissed,
        String matchLabel,
        String note,
        String linkedVideoPath) {
      this(
          receiptId,
          runId,
          attemptId,
          kind,
          robotId,
          preset,
          createdAtEpochMs,
          updatedAtEpochMs,
          robotLogs,
          laptopLogs,
          audio,
          snapshot,
          archive,
          upload,
          needsAttention,
          robotPowerNeeded,
          retryWhen,
          errorSummary,
          zipFileName,
          dismissed,
          matchLabel,
          note,
          linkedVideoPath,
          false,
          0L,
          "");
    }

    public RunReceipt {
      matchLabel =
          (matchLabel == null || matchLabel.isBlank())
              ? inferMatchLabel(runId, kind)
              : matchLabel.trim();
      note = note != null ? note : "";
      linkedVideoPath = linkedVideoPath != null ? linkedVideoPath : "";
      mentorConfirmedNote = mentorConfirmedNote != null ? mentorConfirmedNote : "";
    }

    public EvidenceState evidenceState() {
      if (mentorConfirmed) {
        return EvidenceState.MENTOR_CONFIRMED;
      }
      if (archive.state() == ArtifactState.VERIFIED && upload.state() == ArtifactState.VERIFIED) {
        return EvidenceState.COPIED_TO_TEAM_FOLDER;
      }
      if (archive.state() == ArtifactState.VERIFIED
          && (upload.state() == ArtifactState.PENDING
              || upload.state() == ArtifactState.MISSING
              || upload.state() == ArtifactState.FAILED)) {
        return EvidenceState.QUEUED;
      }
      return EvidenceState.SAVED_LOCALLY;
    }

    public String evidenceStateLabel() {
      return evidenceState().label();
    }

    public String linkedVideoFileName() {
      if (linkedVideoPath.isBlank()) {
        return "";
      }
      int slash = Math.max(linkedVideoPath.lastIndexOf('/'), linkedVideoPath.lastIndexOf('\\'));
      return slash >= 0 ? linkedVideoPath.substring(slash + 1) : linkedVideoPath;
    }

    public String completenessLabel() {
      ArtifactStatus[] all = {robotLogs, laptopLogs, audio, snapshot, archive, upload};
      int verified = 0;
      int applicable = 0;
      int missing = 0;
      int pending = 0;
      for (ArtifactStatus st : all) {
        if (st.state() == ArtifactState.SKIPPED) {
          continue;
        }
        applicable++;
        if (st.state() == ArtifactState.VERIFIED) {
          verified++;
        } else if (st.state() == ArtifactState.MISSING || st.state() == ArtifactState.FAILED) {
          missing++;
        } else if (st.state() == ArtifactState.PENDING) {
          pending++;
        }
      }
      if ("FMS_FIELD_CAPTURE".equals(kind) && missing == 0 && pending > 0 && !dismissed) {
        return "Pending pit sync (" + verified + "/" + applicable + ")";
      }
      if (!needsAttention && missing == 0) {
        return "Complete (" + verified + "/" + applicable + ")";
      }
      if (dismissed) {
        return "Dismissed (" + verified + "/" + applicable + ")";
      }
      return "Incomplete (" + verified + "/" + applicable + ", " + missing + " missing)";
    }

    public boolean hasRetryableMissing() {
      if ("FMS_FIELD_CAPTURE".equals(kind)
          && (robotLogs.state() == ArtifactState.PENDING
              || archive.state() == ArtifactState.PENDING)) {
        return true;
      }
      return isMissingOrFailed(robotLogs)
          || isMissingOrFailed(laptopLogs)
          || isMissingOrFailed(audio)
          || isMissingOrFailed(snapshot)
          || isMissingOrFailed(archive)
          || isMissingOrFailed(upload);
    }

    public String formatListRow(ZoneId zone) {
      ZoneId z = zone != null ? zone : ZoneId.systemDefault();
      String when =
          createdAtEpochMs > 0L
              ? LIST_TIME_FMT.format(Instant.ofEpochMilli(createdAtEpochMs).atZone(z))
              : "unknown-time";
      String robot = robotId.isBlank() ? "unknown" : robotId;
      String presetPlain =
          preset.isBlank() ? "default" : ConfigSwitcher.formatPlainPresetName(preset);
      StringBuilder sb = new StringBuilder();
      sb.append(when)
          .append(" | ")
          .append(robot)
          .append(" | ")
          .append(presetPlain)
          .append(" | ")
          .append(matchLabel)
          .append(" | ")
          .append(completenessLabel());
      if (!note.isBlank()) {
        String snippet = note.length() <= 36 ? note : note.substring(0, 33) + "...";
        sb.append(" | \"").append(snippet).append('"');
      }
      String videoName = linkedVideoFileName();
      if (!videoName.isBlank()) {
        sb.append(" | video: ").append(videoName);
      }
      return sb.toString();
    }

    public List<String> missingItems() {
      List<String> out = new ArrayList<>();
      addIfMissing(out, "Robot logs (.wpilog/.hoot)", robotLogs);
      addIfMissing(out, "Laptop logs (.dslog/.dsevents)", laptopLogs);
      addIfMissing(out, "Audio (mentor-audio.wav)", audio);
      addIfMissing(out, "System snapshot", snapshot);
      addIfMissing(out, "Run archive (.zip)", archive);
      addIfMissing(out, "Team folder copy / upload", upload);
      return out;
    }

    public String formatPlainSummary() {
      StringBuilder sb = new StringBuilder(384);
      sb.append("Run ")
          .append(runId)
          .append(" (")
          .append(kind)
          .append(") — ")
          .append(needsAttention && !dismissed ? "INCOMPLETE" : "SAVED")
          .append('\n');
      if (createdAtEpochMs > 0L) {
        sb.append("Time       : ")
            .append(
                LIST_TIME_FMT.format(
                    Instant.ofEpochMilli(createdAtEpochMs).atZone(ZoneId.systemDefault())))
            .append('\n');
      }
      if (!robotId.isBlank()) {
        sb.append("Robot      : ").append(robotId).append('\n');
      }
      if (!preset.isBlank()) {
        sb.append("Preset     : ")
            .append(ConfigSwitcher.formatPlainPresetName(preset))
            .append('\n');
      }
      sb.append("Match      : ").append(matchLabel).append('\n');
      sb.append("Status     : ").append(completenessLabel()).append('\n');
      EvidenceState ev = evidenceState();
      sb.append("Evidence   : ").append(ev.label());
      if (ev == EvidenceState.COPIED_TO_TEAM_FOLDER) {
        sb.append(" (not yet confirmed by a mentor on another device)");
      } else if (ev == EvidenceState.MENTOR_CONFIRMED) {
        if (mentorConfirmedAtEpochMs > 0L) {
          sb.append(" (")
              .append(
                  LIST_TIME_FMT.format(
                      Instant.ofEpochMilli(mentorConfirmedAtEpochMs)
                          .atZone(ZoneId.systemDefault())))
              .append(')');
        }
        if (!mentorConfirmedNote.isBlank()) {
          sb.append(" — ").append(mentorConfirmedNote);
        }
      }
      sb.append('\n');
      if (!attemptId.isBlank()) {
        sb.append("Attempt ID : ").append(attemptId).append('\n');
      }
      sb.append("Robot logs : ").append(fmt(robotLogs)).append('\n');
      sb.append("Laptop logs: ").append(fmt(laptopLogs)).append('\n');
      sb.append("Audio      : ").append(fmt(audio)).append('\n');
      sb.append("Snapshot   : ").append(fmt(snapshot)).append('\n');
      sb.append("Archive    : ").append(fmt(archive)).append('\n');
      sb.append("Upload     : ").append(fmt(upload)).append('\n');
      if (needsAttention && !dismissed) {
        sb.append("Robot power needed: ").append(robotPowerNeeded ? "Yes" : "No").append('\n');
        sb.append("When to retry     : ").append(retryWhen).append('\n');
      }
      if (!errorSummary.isBlank()) {
        sb.append("Reason            : ").append(errorSummary).append('\n');
      }
      if (!note.isBlank()) {
        sb.append("Note              : ").append(note).append('\n');
      }
      if (!linkedVideoPath.isBlank()) {
        boolean exists = false;
        try {
          exists = Files.isRegularFile(Path.of(linkedVideoPath));
        } catch (RuntimeException ignored) {
        }
        sb.append("Phone video       : ")
            .append(linkedVideoFileName())
            .append(exists ? " (linked)" : " (linked — file missing on disk)")
            .append('\n');
      }
      return sb.toString();
    }

    private static void addIfMissing(List<String> out, String label, ArtifactStatus status) {
      if (status.state() == ArtifactState.MISSING || status.state() == ArtifactState.FAILED) {
        out.add(label + " (" + status.state() + ")");
      }
    }

    private static String fmt(ArtifactStatus st) {
      return st.detail().isBlank() ? st.state().name() : st.state() + " — " + st.detail();
    }
  }

  private record CachedReceipts(String signature, List<RunReceipt> receipts) {}

  private final Path receiptsRoot;
  private final LongSupplier clockMs;
  private final LocalFileSupport.WritePort writer;
  private volatile CachedReceipts cachedReceipts = null;

  public RunReceiptStore(Path stateDir, LongSupplier clockMs) {
    this(stateDir, clockMs, LocalFileSupport.DEFAULT_WRITER);
  }

  RunReceiptStore(Path stateDir, LongSupplier clockMs, LocalFileSupport.WritePort writer) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.receiptsRoot = stateDir.resolve(RECEIPTS_DIR_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
  }

  public Path receiptsRoot() {
    return receiptsRoot;
  }

  public ReceiptDraft startDraft(String runId, String attemptId, String kind, String robotId) {
    long now = clockMs.getAsLong();
    String id =
        ID_FMT.format(Instant.ofEpochMilli(now))
            + "_"
            + UUID.randomUUID().toString().substring(0, 8);
    return new ReceiptDraft(this, id, safe(runId), safe(attemptId), safe(kind), safe(robotId), now);
  }

  public RunReceipt save(RunReceipt receipt) {
    try {
      return saveStrict(receipt);
    } catch (IOException ex) {
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (receipt "
              + (receipt != null ? receipt.receiptId() : "null")
              + "): "
              + ex.getMessage());
      return receipt;
    }
  }

  /** Persists {@code receipt} atomically with fsync, throwing {@link IOException} on failure. */
  public RunReceipt saveStrict(RunReceipt receipt) throws IOException {
    Objects.requireNonNull(receipt, "receipt must not be null");
    writer.createDirectories(receiptsRoot);
    Path target = receiptsRoot.resolve(receipt.receiptId() + ".json");
    writer.writeStringAtomic(target, formatJson(receipt), true);
    cachedReceipts = null;
    pruneOldCompletedQuietly();
    return receipt;
  }

  public static String inferMatchLabel(String runId, String kind) {
    if (runId != null && !runId.isBlank()) {
      Matcher m = MATCH_LABEL_PATTERN.matcher(runId);
      if (m.find()) {
        String raw = m.group(1);
        String prefix =
            Character.toUpperCase(raw.charAt(0))
                + (raw.length() > 1 ? raw.substring(1).toLowerCase(Locale.ROOT) : "");
        if ("Sf".equals(prefix) || "Qf".equals(prefix) || "F".equals(prefix)) {
          prefix = prefix.toUpperCase(Locale.ROOT);
        }
        return prefix + "-" + m.group(2).replace('_', '-');
      }
    }
    return (kind != null && kind.startsWith("FMS")) ? "FMS Match" : "Practice";
  }

  public static boolean isMissingOrFailed(ArtifactStatus st) {
    return st != null
        && (st.state() == ArtifactState.MISSING || st.state() == ArtifactState.FAILED);
  }

  public Optional<RunReceipt> findById(String receiptId) {
    Path file = resolveReceiptFile(receiptId);
    return file != null ? read(file) : Optional.empty();
  }

  public Optional<RunReceipt> acknowledge(String receiptId) {
    Optional<RunReceipt> existing = findById(receiptId);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    RunReceipt r = existing.get();
    return Optional.of(save(copyWith(r, r.matchLabel(), r.note(), r.linkedVideoPath(), true)));
  }

  /** Attaches a sanitized offline note so crew can distinguish similar runs without audio. */
  public Optional<RunReceipt> attachNote(String receiptId, String note) {
    Optional<RunReceipt> existing = findById(receiptId);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    String sanitized =
        LocalFileSupport.sanitizeForSharing(
                note == null ? "" : note.replace('\r', ' ').replace('\n', ' '),
                System.getProperty("user.home", ""),
                "")
            .trim();
    RunReceipt r = existing.get();
    return Optional.of(
        save(copyWith(r, r.matchLabel(), sanitized, r.linkedVideoPath(), r.dismissed())));
  }

  /** Links a local phone video file to the receipt without copying large media bytes. */
  public Optional<RunReceipt> linkPhoneVideo(String receiptId, Path videoFile) throws IOException {
    if (videoFile == null || !Files.isRegularFile(videoFile)) {
      throw new IOException("Selected phone video file does not exist: " + videoFile);
    }
    String name = videoFile.getFileName().toString().toLowerCase(Locale.ROOT);
    boolean allowed = VIDEO_EXTENSIONS.stream().anyMatch(name::endsWith);
    if (!allowed) {
      throw new IOException(
          "Unsupported video file type (" + videoFile.getFileName() + "); choose a video file.");
    }
    Optional<RunReceipt> existing = findById(receiptId);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    RunReceipt r = existing.get();
    String normalized = videoFile.toAbsolutePath().normalize().toString();
    return Optional.of(save(copyWith(r, r.matchLabel(), r.note(), normalized, r.dismissed())));
  }

  /** Offline case-insensitive search across time, robot, preset, match, note, zip, and status. */
  public List<RunReceipt> searchReceipts(String query, ZoneId zone, int limit) {
    List<RunReceipt> all = listReceipts(Math.max(limit, 200));
    if (query == null || query.isBlank()) {
      return all.size() <= limit ? all : List.copyOf(all.subList(0, limit));
    }
    String needle = query.trim().toLowerCase(Locale.ROOT);
    List<RunReceipt> matched = new ArrayList<>();
    for (RunReceipt r : all) {
      String hay =
          (r.formatListRow(zone) + " " + r.runId() + " " + r.preset() + " " + r.zipFileName())
              .toLowerCase(Locale.ROOT);
      if (hay.contains(needle)) {
        matched.add(r);
        if (matched.size() >= limit) {
          break;
        }
      }
    }
    return List.copyOf(matched);
  }

  /**
   * Manually records that a mentor on another device opened the same receipt/archive. Never set
   * automatically by local disk or mounted Drive folder copies.
   */
  public Optional<RunReceipt> confirmMentorReceipt(String receiptId, String note) {
    Optional<RunReceipt> existing = findById(receiptId);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    String sanitized =
        LocalFileSupport.sanitizeForSharing(
                note == null ? "" : note.replace('\r', ' ').replace('\n', ' '),
                System.getProperty("user.home", ""),
                "")
            .trim();
    RunReceipt r = existing.get();
    long now = clockMs.getAsLong();
    return Optional.of(
        save(
            new RunReceipt(
                r.receiptId(),
                r.runId(),
                r.attemptId(),
                r.kind(),
                r.robotId(),
                r.preset(),
                r.createdAtEpochMs(),
                now,
                r.robotLogs(),
                r.laptopLogs(),
                r.audio(),
                r.snapshot(),
                r.archive(),
                r.upload(),
                r.needsAttention(),
                r.robotPowerNeeded(),
                r.retryWhen(),
                r.errorSummary(),
                r.zipFileName(),
                r.dismissed(),
                r.matchLabel(),
                r.note(),
                r.linkedVideoPath(),
                true,
                now,
                sanitized)));
  }

  /** Marks a queued local-outbox archive as copied to the team folder (not mentor confirmed). */
  public Optional<RunReceipt> markCopiedToTeamFolder(
      String receiptId, String zipFileName, String detail) {
    try {
      return markCopiedToTeamFolderStrict(receiptId, zipFileName, detail);
    } catch (IOException ex) {
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (receipt update "
              + receiptId
              + "): "
              + ex.getMessage());
      return Optional.empty();
    }
  }

  /** Strict variant of {@link #markCopiedToTeamFolder} that throws if persistence fails. */
  public Optional<RunReceipt> markCopiedToTeamFolderStrict(
      String receiptId, String zipFileName, String detail) throws IOException {
    Optional<RunReceipt> existing = findById(receiptId);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    RunReceipt r = existing.get();
    ArtifactStatus newUpload =
        new ArtifactStatus(
            ArtifactState.VERIFIED,
            (detail != null && !detail.isBlank())
                ? detail
                : "Copied to team folder (SHA-256 matched locally; not yet mentor confirmed)");
    boolean stillNeedsRobot = isMissingOrFailed(r.robotLogs()) || isMissingOrFailed(r.snapshot());
    boolean stillNeedsAttention =
        stillNeedsRobot
            || isMissingOrFailed(r.archive())
            || r.audio().state() == ArtifactState.FAILED
            || r.laptopLogs().state() == ArtifactState.FAILED;
    String retryWhen =
        !stillNeedsAttention
            ? "No retry needed."
            : (stillNeedsRobot
                ? "Retry when robot is powered on, connected, Disabled, and off FMS."
                : "Retry anytime on this laptop (robot power not needed).");
    return Optional.of(
        saveStrict(
            new RunReceipt(
                r.receiptId(),
                r.runId(),
                r.attemptId(),
                r.kind(),
                r.robotId(),
                r.preset(),
                r.createdAtEpochMs(),
                clockMs.getAsLong(),
                r.robotLogs(),
                r.laptopLogs(),
                r.audio(),
                r.snapshot(),
                r.archive(),
                newUpload,
                stillNeedsAttention,
                stillNeedsRobot,
                retryWhen,
                stillNeedsAttention ? r.errorSummary() : "",
                (zipFileName != null && !zipFileName.isBlank()) ? zipFileName : r.zipFileName(),
                r.dismissed(),
                r.matchLabel(),
                r.note(),
                r.linkedVideoPath(),
                r.mentorConfirmed(),
                r.mentorConfirmedAtEpochMs(),
                r.mentorConfirmedNote())));
  }

  private RunReceipt copyWith(
      RunReceipt r, String matchLabel, String note, String linkedVideoPath, boolean dismissed) {
    return new RunReceipt(
        r.receiptId(),
        r.runId(),
        r.attemptId(),
        r.kind(),
        r.robotId(),
        r.preset(),
        r.createdAtEpochMs(),
        clockMs.getAsLong(),
        r.robotLogs(),
        r.laptopLogs(),
        r.audio(),
        r.snapshot(),
        r.archive(),
        r.upload(),
        r.needsAttention(),
        r.robotPowerNeeded(),
        r.retryWhen(),
        r.errorSummary(),
        r.zipFileName(),
        dismissed,
        matchLabel,
        note,
        linkedVideoPath,
        r.mentorConfirmed(),
        r.mentorConfirmedAtEpochMs(),
        r.mentorConfirmedNote());
  }

  private Path resolveReceiptFile(String receiptId) {
    if (receiptId == null || receiptId.isBlank()) {
      return null;
    }
    String id = receiptId.trim();
    if (id.contains("/") || id.contains("\\") || id.contains("..")) {
      return null;
    }
    Path root = receiptsRoot.toAbsolutePath().normalize();
    Path file = root.resolve(id + ".json").normalize();
    return file.startsWith(root) ? file : null;
  }

  public Optional<RunReceipt> latestReceipt() {
    List<RunReceipt> all = listReceipts(1);
    return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
  }

  public List<RunReceipt> listAttentionReceipts() {
    return listReceipts(200).stream().filter(r -> r.needsAttention() && !r.dismissed()).toList();
  }

  public List<RunReceipt> listReceipts(int limit) {
    if (limit <= 0 || !Files.isDirectory(receiptsRoot)) {
      return List.of();
    }
    List<Path> files;
    try (Stream<Path> s = Files.list(receiptsRoot)) {
      files =
          s.filter(Files::isRegularFile)
              .filter(f -> f.getFileName().toString().endsWith(".json"))
              .sorted(Comparator.comparing(f -> f.getFileName().toString()))
              .toList();
    } catch (IOException ignored) {
      return List.of();
    }
    StringBuilder sig = new StringBuilder(files.size() * 48);
    for (Path p : files) {
      try {
        sig.append(p.getFileName())
            .append(':')
            .append(Files.size(p))
            .append(':')
            .append(Files.getLastModifiedTime(p).toMillis())
            .append(';');
      } catch (IOException ignored) {
        sig.append(p.getFileName()).append(":err;");
      }
    }
    String fingerprint = sig.toString();
    CachedReceipts cached = cachedReceipts;
    if (cached != null && fingerprint.equals(cached.signature())) {
      List<RunReceipt> all = cached.receipts();
      return all.size() <= limit ? all : List.copyOf(all.subList(0, limit));
    }
    List<RunReceipt> list = new ArrayList<>(files.size());
    for (Path p : files) {
      read(p).ifPresent(list::add);
    }
    list.sort(
        Comparator.comparingLong(RunReceipt::createdAtEpochMs)
            .reversed()
            .thenComparing(RunReceipt::receiptId, Comparator.reverseOrder()));
    List<RunReceipt> immutable = List.copyOf(list);
    cachedReceipts = new CachedReceipts(fingerprint, immutable);
    return immutable.size() <= limit ? immutable : List.copyOf(immutable.subList(0, limit));
  }

  private void pruneOldCompletedQuietly() {
    List<RunReceipt> all = listReceipts(500);
    int completedSeen = 0;
    boolean deleted = false;
    for (RunReceipt r : all) {
      if (r.needsAttention() && !r.dismissed()) {
        continue;
      }
      completedSeen++;
      if (completedSeen > MAX_COMPLETED_RETAINED) {
        try {
          if (Files.deleteIfExists(receiptsRoot.resolve(r.receiptId() + ".json"))) {
            deleted = true;
          }
        } catch (IOException ignored) {
        }
      }
    }
    if (deleted) {
      cachedReceipts = null;
    }
  }

  private Optional<RunReceipt> read(Path file) {
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      Map<String, String> m =
          FluxJson.parseFlatObject(Files.readString(file, StandardCharsets.UTF_8));
      return Optional.of(
          new RunReceipt(
              FluxJson.optionalString(m, "receiptId", ""),
              FluxJson.optionalString(m, "runId", ""),
              FluxJson.optionalString(m, "attemptId", ""),
              FluxJson.optionalString(m, "kind", ""),
              FluxJson.optionalString(m, "robotId", ""),
              FluxJson.optionalString(m, "preset", ""),
              FluxJson.optionalLong(m, "createdAtEpochMs", 0L),
              FluxJson.optionalLong(m, "updatedAtEpochMs", 0L),
              readArtifact(m, "robotLogs"),
              readArtifact(m, "laptopLogs"),
              readArtifact(m, "audio"),
              readArtifact(m, "snapshot"),
              readArtifact(m, "archive"),
              readArtifact(m, "upload"),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "needsAttention", "false")),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "robotPowerNeeded", "false")),
              FluxJson.optionalString(m, "retryWhen", ""),
              FluxJson.optionalString(m, "errorSummary", ""),
              FluxJson.optionalString(m, "zipFileName", ""),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "dismissed", "false")),
              FluxJson.optionalString(m, "matchLabel", ""),
              FluxJson.optionalString(m, "note", ""),
              FluxJson.optionalString(m, "linkedVideoPath", ""),
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "mentorConfirmed", "false")),
              FluxJson.optionalLong(m, "mentorConfirmedAtEpochMs", 0L),
              FluxJson.optionalString(m, "mentorConfirmedNote", "")));
    } catch (IOException | IllegalArgumentException ex) {
      return Optional.empty();
    }
  }

  private static ArtifactStatus readArtifact(Map<String, String> m, String key) {
    ArtifactState st =
        ArtifactState.valueOf(
            FluxJson.optionalString(m, key + "State", "PENDING").toUpperCase(Locale.ROOT));
    return new ArtifactStatus(st, FluxJson.optionalString(m, key + "Detail", ""));
  }

  private static String formatJson(RunReceipt r) {
    StringBuilder sb = new StringBuilder(768);
    sb.append("{\n");
    field(sb, "receiptId", r.receiptId(), true);
    field(sb, "runId", r.runId(), true);
    field(sb, "attemptId", r.attemptId(), true);
    field(sb, "kind", r.kind(), true);
    field(sb, "robotId", r.robotId(), true);
    field(sb, "preset", r.preset(), true);
    sb.append("  \"createdAtEpochMs\": ").append(r.createdAtEpochMs()).append(",\n");
    sb.append("  \"updatedAtEpochMs\": ").append(r.updatedAtEpochMs()).append(",\n");
    artifactFields(sb, "robotLogs", r.robotLogs());
    artifactFields(sb, "laptopLogs", r.laptopLogs());
    artifactFields(sb, "audio", r.audio());
    artifactFields(sb, "snapshot", r.snapshot());
    artifactFields(sb, "archive", r.archive());
    artifactFields(sb, "upload", r.upload());
    sb.append("  \"needsAttention\": ").append(r.needsAttention()).append(",\n");
    sb.append("  \"robotPowerNeeded\": ").append(r.robotPowerNeeded()).append(",\n");
    field(sb, "retryWhen", r.retryWhen(), true);
    field(sb, "errorSummary", r.errorSummary(), true);
    field(sb, "zipFileName", r.zipFileName(), true);
    sb.append("  \"dismissed\": ").append(r.dismissed()).append(",\n");
    field(sb, "matchLabel", r.matchLabel(), true);
    field(sb, "note", r.note(), true);
    field(sb, "linkedVideoPath", r.linkedVideoPath(), true);
    sb.append("  \"mentorConfirmed\": ").append(r.mentorConfirmed()).append(",\n");
    sb.append("  \"mentorConfirmedAtEpochMs\": ")
        .append(r.mentorConfirmedAtEpochMs())
        .append(",\n");
    field(sb, "mentorConfirmedNote", r.mentorConfirmedNote(), false);
    sb.append("}\n");
    return sb.toString();
  }

  private static void artifactFields(StringBuilder sb, String key, ArtifactStatus st) {
    field(sb, key + "State", st.state().name(), true);
    field(sb, key + "Detail", st.detail(), true);
  }

  private static void field(StringBuilder sb, String key, String value, boolean comma) {
    sb.append("  ")
        .append(FluxJson.quote(key))
        .append(": ")
        .append(FluxJson.quote(value != null ? value : ""));
    if (comma) {
      sb.append(',');
    }
    sb.append('\n');
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }

  /** Step-by-step mutable builder persisted on completion or mid-pull failure. */
  public static final class ReceiptDraft {
    private final RunReceiptStore store;
    private final String receiptId;
    private final String runId;
    private final String attemptId;
    private final String kind;
    private final long createdAtEpochMs;
    private String robotId;
    private String preset = "";
    private ArtifactStatus robotLogs = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private ArtifactStatus laptopLogs = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private ArtifactStatus audio = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private ArtifactStatus snapshot = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private ArtifactStatus archive = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private ArtifactStatus upload = new ArtifactStatus(ArtifactState.PENDING, "Not started");
    private String zipFileName = "";
    private String errorSummary = "";

    private ReceiptDraft(
        RunReceiptStore store,
        String receiptId,
        String runId,
        String attemptId,
        String kind,
        String robotId,
        long createdAtEpochMs) {
      this.store = store;
      this.receiptId = receiptId;
      this.runId = runId;
      this.attemptId = attemptId;
      this.kind = kind;
      this.robotId = robotId;
      this.createdAtEpochMs = createdAtEpochMs;
    }

    public String receiptId() {
      return receiptId;
    }

    public ReceiptDraft robot(String robotId, String preset) {
      if (robotId != null && !robotId.isBlank()) {
        this.robotId = robotId.trim();
      }
      if (preset != null && !preset.isBlank()) {
        this.preset = preset.trim();
      }
      return this;
    }

    public ReceiptDraft robotLogs(ArtifactState state, String detail) {
      this.robotLogs = new ArtifactStatus(state, detail);
      return this;
    }

    public ReceiptDraft laptopLogs(ArtifactState state, String detail) {
      this.laptopLogs = new ArtifactStatus(state, detail);
      return this;
    }

    public ReceiptDraft audio(ArtifactState state, String detail) {
      this.audio = new ArtifactStatus(state, detail);
      return this;
    }

    public ReceiptDraft snapshot(ArtifactState state, String detail) {
      this.snapshot = new ArtifactStatus(state, detail);
      return this;
    }

    public ReceiptDraft archive(ArtifactState state, String detail, String zipFileName) {
      this.archive = new ArtifactStatus(state, detail);
      if (zipFileName != null && !zipFileName.isBlank()) {
        this.zipFileName = zipFileName;
      }
      return this;
    }

    public ReceiptDraft upload(ArtifactState state, String detail) {
      this.upload = new ArtifactStatus(state, detail);
      return this;
    }

    public RunReceipt commitFailure(String reason, boolean fmsFieldOnly) {
      this.errorSummary = LocalFileSupport.sanitizeLine(safe(reason));
      if (robotLogs.state() == ArtifactState.PENDING) {
        robotLogs =
            new ArtifactStatus(
                fmsFieldOnly ? ArtifactState.PENDING : ArtifactState.MISSING,
                fmsFieldOnly ? "Waiting for pit sync" : "Not downloaded before failure");
      }
      if (laptopLogs.state() == ArtifactState.PENDING) {
        laptopLogs = new ArtifactStatus(ArtifactState.MISSING, "Not copied before failure");
      }
      if (audio.state() == ArtifactState.PENDING) {
        audio = new ArtifactStatus(ArtifactState.MISSING, "Not saved before failure");
      }
      if (snapshot.state() == ArtifactState.PENDING) {
        snapshot =
            new ArtifactStatus(
                fmsFieldOnly ? ArtifactState.SKIPPED : ArtifactState.MISSING,
                fmsFieldOnly ? "Captured during pit sync" : "Not captured before failure");
      }
      if (archive.state() == ArtifactState.PENDING) {
        archive = new ArtifactStatus(ArtifactState.MISSING, "Archive not created before failure");
      }
      if (upload.state() == ArtifactState.PENDING) {
        upload =
            new ArtifactStatus(ArtifactState.MISSING, "Not copied to team folder before failure");
      }
      return commit(true);
    }

    public RunReceipt commitSuccess() {
      return commit(false);
    }

    /** Persists a successful receipt atomically, throwing {@link IOException} if writing fails. */
    public RunReceipt commitSuccessStrict() throws IOException {
      return store.saveStrict(buildReceipt(false));
    }

    private RunReceipt commit(boolean failed) {
      return store.save(buildReceipt(failed));
    }

    private RunReceipt buildReceipt(boolean failed) {
      boolean needsRobot =
          isProblemOrPending(robotLogs.state())
              || isProblemOrPending(snapshot.state())
              || (!"FMS_FIELD_CAPTURE".equals(kind) && isProblem(archive.state()));
      boolean needsAttention =
          failed
              || isProblem(robotLogs.state())
              || isProblem(snapshot.state())
              || isProblem(archive.state())
              || isProblem(upload.state())
              || audio.state() == ArtifactState.FAILED
              || laptopLogs.state() == ArtifactState.FAILED;
      String retryWhen;
      if (!needsAttention) {
        retryWhen = "No retry needed.";
      } else if (needsRobot) {
        retryWhen = "Retry when robot is powered on, connected, Disabled, and off FMS.";
      } else {
        retryWhen = "Retry anytime on this laptop (robot power not needed).";
      }
      RunReceipt receipt =
          new RunReceipt(
              receiptId,
              runId,
              attemptId,
              kind,
              robotId,
              preset,
              createdAtEpochMs,
              store.clockMs.getAsLong(),
              robotLogs,
              laptopLogs,
              audio,
              snapshot,
              archive,
              upload,
              needsAttention,
              needsRobot,
              retryWhen,
              errorSummary,
              zipFileName,
              false,
              inferMatchLabel(runId, kind),
              "",
              "");
      return receipt;
    }

    private static boolean isProblem(ArtifactState st) {
      return st == ArtifactState.MISSING || st == ArtifactState.FAILED;
    }

    private static boolean isProblemOrPending(ArtifactState st) {
      return st == ArtifactState.MISSING
          || st == ArtifactState.FAILED
          || st == ArtifactState.PENDING;
    }
  }
}
