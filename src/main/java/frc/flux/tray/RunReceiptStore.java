package frc.flux.tray;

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
import java.util.function.LongSupplier;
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

  public enum ArtifactState {
    VERIFIED,
    MISSING,
    SKIPPED,
    PENDING,
    FAILED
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
      boolean dismissed) {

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

  private final Path receiptsRoot;
  private final LongSupplier clockMs;
  private final LocalFileSupport.WritePort writer;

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
    Objects.requireNonNull(receipt, "receipt must not be null");
    try {
      writer.createDirectories(receiptsRoot);
      writer.writeStringAtomic(
          receiptsRoot.resolve(receipt.receiptId() + ".json"), formatJson(receipt), true);
      pruneOldCompletedQuietly();
    } catch (IOException ex) {
      System.err.println(
          "FluxTray ERROR: "
              + LocalFileSupport.REPORT_NOT_SAVED
              + " (receipt "
              + receipt.receiptId()
              + "): "
              + ex.getMessage());
    }
    return receipt;
  }

  public Optional<RunReceipt> acknowledge(String receiptId) {
    if (receiptId == null || receiptId.isBlank()) {
      return Optional.empty();
    }
    Path file = receiptsRoot.resolve(receiptId.trim() + ".json");
    Optional<RunReceipt> existing = read(file);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    RunReceipt r = existing.get();
    RunReceipt updated =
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
            r.upload(),
            r.needsAttention(),
            r.robotPowerNeeded(),
            r.retryWhen(),
            r.errorSummary(),
            r.zipFileName(),
            true);
    return Optional.of(save(updated));
  }

  public Optional<RunReceipt> latestReceipt() {
    List<RunReceipt> all = listReceipts(1);
    return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
  }

  public List<RunReceipt> listAttentionReceipts() {
    return listReceipts(200).stream().filter(r -> r.needsAttention() && !r.dismissed()).toList();
  }

  public List<RunReceipt> listReceipts(int limit) {
    if (!Files.isDirectory(receiptsRoot)) {
      return List.of();
    }
    List<RunReceipt> list = new ArrayList<>();
    try (Stream<Path> s = Files.list(receiptsRoot)) {
      for (Path p :
          s.filter(Files::isRegularFile)
              .filter(f -> f.getFileName().toString().endsWith(".json"))
              .toList()) {
        read(p).ifPresent(list::add);
      }
    } catch (IOException ignored) {
      return List.of();
    }
    list.sort(
        Comparator.comparingLong(RunReceipt::createdAtEpochMs)
            .reversed()
            .thenComparing(RunReceipt::receiptId, Comparator.reverseOrder()));
    return list.size() <= limit ? List.copyOf(list) : List.copyOf(list.subList(0, limit));
  }

  private void pruneOldCompletedQuietly() {
    List<RunReceipt> all = listReceipts(500);
    int completedSeen = 0;
    for (RunReceipt r : all) {
      if (r.needsAttention() && !r.dismissed()) {
        continue;
      }
      completedSeen++;
      if (completedSeen > MAX_COMPLETED_RETAINED) {
        try {
          Files.deleteIfExists(receiptsRoot.resolve(r.receiptId() + ".json"));
        } catch (IOException ignored) {
        }
      }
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
              "true".equalsIgnoreCase(FluxJson.optionalString(m, "dismissed", "false"))));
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
    sb.append("  \"dismissed\": ").append(r.dismissed()).append("\n}\n");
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

    private RunReceipt commit(boolean failed) {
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
              false);
      return store.save(receipt);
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
