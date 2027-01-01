package frc.flux.tray;

import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Tracks active setup/transfer phase progress with rolling-median phase durations persisted to
 * {@value #TIMINGS_FILE_NAME}. Strictly headless (zero AWT/Swing imports).
 */
public final class PhaseProgressTracker {

  public static final String TIMINGS_FILE_NAME = "phase-timings.json";
  static final int MAX_SAMPLES_PER_PHASE = 7;
  static final long MIN_BYTE_ETA_ELAPSED_MS = 2_000L;
  private static final double RATE_SMOOTH_ALPHA = 0.35;
  private static final int MAX_TIME_ESTIMATE_PERCENT = 95;
  private static final long MIN_EXPECTED_MS = 500L;
  private static final long MAX_RECORDED_MS = 600_000L;

  private static final Map<String, Long> DEFAULT_EXPECTED_MS =
      Map.of(
          "probe", 4_000L,
          "backup", 20_000L,
          "ssh_key", 2_000L,
          "identity", 1_500L,
          "upload", 10_000L,
          "deploy_swap", 3_000L,
          "restart", 40_000L,
          "verify", 6_000L,
          "pull", 15_000L);

  /** Immutable snapshot rendered by Swing progress bars and ETA labels. */
  public record ProgressSnapshot(
      String phaseKey,
      String label,
      int stepIndex,
      int totalSteps,
      long elapsedMs,
      long estimatedRemainingMs,
      long maxExpectedMs,
      long bytesDone,
      long bytesTotal,
      int percent,
      boolean indeterminate,
      boolean overEstimate) {

    /** Formats the primary step line including byte counts when the current phase is sized. */
    public String formatStepLine() {
      StringBuilder sb = new StringBuilder(64);
      if (totalSteps > 0 && stepIndex > 0) {
        sb.append("Step ")
            .append(Math.min(stepIndex, totalSteps))
            .append(" of ")
            .append(totalSteps)
            .append(": ");
      }
      sb.append(label);
      if (bytesTotal > 0L) {
        long clamped = Math.max(0L, Math.min(bytesDone, bytesTotal));
        sb.append(" (")
            .append(formatBytes(clamped))
            .append(" / ")
            .append(formatBytes(bytesTotal))
            .append(')');
      }
      return sb.toString();
    }

    /** Formats honest elapsed and remaining time without pinning a fake estimate at 99%. */
    public String formatTimingLine() {
      if (overEstimate) {
        long elapsedSec = Math.max(1L, elapsedMs / 1_000L);
        if (maxExpectedMs > 0L) {
          long maxSec = Math.max(elapsedSec, (maxExpectedMs + 999L) / 1_000L);
          return "Still waiting (" + elapsedSec + " / " + maxSec + " s max)...";
        }
        return "Still working (" + formatDuration(elapsedMs) + ")...";
      }
      String elapsed = formatDuration(elapsedMs);
      if (estimatedRemainingMs >= 0L) {
        return "Elapsed " + elapsed + " · ~" + formatDuration(estimatedRemainingMs) + " left";
      }
      return "Elapsed " + elapsed + " · estimating...";
    }

    /**
     * Returns an overall percentage across multi-step operations, or {@code -1} if indeterminate.
     */
    public int overallPercent() {
      if (indeterminate) {
        return -1;
      }
      if (totalSteps <= 1 || stepIndex <= 0) {
        return Math.max(0, Math.min(100, percent));
      }
      double phaseFrac = Math.max(0.0, Math.min(1.0, percent / 100.0));
      double overall = ((Math.min(stepIndex, totalSteps) - 1) + phaseFrac) / totalSteps;
      int pct = (int) Math.round(overall * 100.0);
      return (stepIndex < totalSteps || percent < 100) ? Math.min(99, pct) : Math.min(100, pct);
    }
  }

  private final Path timingsFile;
  private final LongSupplier clockMs;
  private final Map<String, Deque<Long>> historyByPhase = new LinkedHashMap<>();

  private boolean active = false;
  private String phaseKey = "";
  private String label = "";
  private int stepIndex = 0;
  private int totalSteps = 0;
  private long startedAtMs = 0L;
  private long expectedMs = 5_000L;
  private long maxExpectedMs = 0L;
  private long bytesDone = 0L;
  private long bytesTotal = 0L;
  private long lastByteSampleMs = 0L;
  private long lastByteSampleDone = 0L;
  private double smoothedBytesPerSec = 0.0;

  public PhaseProgressTracker(Path stateDir, LongSupplier clockMs) {
    this.timingsFile = stateDir != null ? stateDir.resolve(TIMINGS_FILE_NAME) : null;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    loadHistoryQuietly();
  }

  public synchronized void beginPhase(
      String key,
      String phaseLabel,
      int stepIdx,
      int totalStepCount,
      long totalBytes,
      long maxHintMs) {
    String normKey = normalizeKey(key);
    this.active = true;
    this.phaseKey = normKey;
    this.label = phaseLabel != null ? phaseLabel.trim() : "";
    this.stepIndex = Math.max(0, stepIdx);
    this.totalSteps = Math.max(0, totalStepCount);
    this.startedAtMs = clockMs.getAsLong();
    this.expectedMs = Math.max(MIN_EXPECTED_MS, medianDurationOrDefaultMs(normKey));
    this.maxExpectedMs = Math.max(0L, maxHintMs);
    this.bytesDone = 0L;
    this.bytesTotal = Math.max(0L, totalBytes);
    this.lastByteSampleMs = this.startedAtMs;
    this.lastByteSampleDone = 0L;
    this.smoothedBytesPerSec = 0.0;
  }

  public synchronized void updateBytes(long done, long total, String updatedLabel) {
    if (!active) {
      return;
    }
    long now = clockMs.getAsLong();
    long clampedDone = Math.max(0L, done);
    long clampedTotal = Math.max(clampedDone, Math.max(0L, total));
    long dtMs = now - lastByteSampleMs;
    long dBytes = clampedDone - lastByteSampleDone;
    if (dtMs >= 200L && dBytes > 0L) {
      double instBps = (dBytes * 1_000.0) / dtMs;
      smoothedBytesPerSec =
          smoothedBytesPerSec <= 0.0
              ? instBps
              : (RATE_SMOOTH_ALPHA * instBps + (1.0 - RATE_SMOOTH_ALPHA) * smoothedBytesPerSec);
      lastByteSampleMs = now;
      lastByteSampleDone = clampedDone;
    } else if (clampedDone < lastByteSampleDone) {
      lastByteSampleMs = now;
      lastByteSampleDone = clampedDone;
    }
    this.bytesDone = clampedDone;
    this.bytesTotal = clampedTotal;
    if (updatedLabel != null && !updatedLabel.isBlank()) {
      this.label = updatedLabel.trim();
    }
  }

  public void finishCurrentPhase(boolean recordSample) {
    String jsonToWrite = null;
    synchronized (this) {
      if (!active) {
        return;
      }
      if (recordSample && bytesTotal <= 0L && !phaseKey.isEmpty()) {
        long elapsed = clockMs.getAsLong() - startedAtMs;
        if (elapsed >= 50L && elapsed <= MAX_RECORDED_MS) {
          recordDurationInternal(phaseKey, elapsed);
          jsonToWrite = serializeHistoryLocked();
        }
      }
      active = false;
    }
    writeHistoryQuietly(jsonToWrite);
  }

  public synchronized void clear() {
    active = false;
    phaseKey = "";
    label = "";
    stepIndex = 0;
    totalSteps = 0;
    bytesDone = 0L;
    bytesTotal = 0L;
    smoothedBytesPerSec = 0.0;
  }

  public void recordDuration(String key, long durationMs) {
    String normKey = normalizeKey(key);
    if (normKey.isEmpty() || durationMs < 50L || durationMs > MAX_RECORDED_MS) {
      return;
    }
    String jsonToWrite;
    synchronized (this) {
      recordDurationInternal(normKey, durationMs);
      jsonToWrite = serializeHistoryLocked();
    }
    writeHistoryQuietly(jsonToWrite);
  }

  public synchronized long medianDurationOrDefaultMs(String key) {
    String normKey = normalizeKey(key);
    Deque<Long> samples = historyByPhase.get(normKey);
    if (samples != null && !samples.isEmpty()) {
      List<Long> sorted = new ArrayList<>(samples);
      Collections.sort(sorted);
      return sorted.get(sorted.size() / 2);
    }
    return DEFAULT_EXPECTED_MS.getOrDefault(normKey, 5_000L);
  }

  public synchronized ProgressSnapshot snapshot() {
    if (!active) {
      return null;
    }
    long elapsed = Math.max(0L, clockMs.getAsLong() - startedAtMs);
    if (bytesTotal > 0L) {
      long clamped = Math.min(bytesDone, bytesTotal);
      double frac = (double) clamped / (double) bytesTotal;
      int pct = (int) Math.round(frac * 100.0);
      if (clamped < bytesTotal) {
        pct = Math.min(99, pct);
      } else {
        pct = 100;
      }
      long remaining = -1L;
      if (clamped >= bytesTotal) {
        remaining = 0L;
      } else if (elapsed >= MIN_BYTE_ETA_ELAPSED_MS && clamped > 0L) {
        double avgBps = (clamped * 1_000.0) / elapsed;
        double rate = smoothedBytesPerSec > 0.0 ? smoothedBytesPerSec : avgBps;
        if (rate > 0.0) {
          remaining = Math.max(0L, (long) Math.ceil(((bytesTotal - clamped) * 1_000.0) / rate));
        }
      }
      return new ProgressSnapshot(
          phaseKey,
          label,
          stepIndex,
          totalSteps,
          elapsed,
          remaining,
          maxExpectedMs,
          clamped,
          bytesTotal,
          pct,
          false,
          false);
    }

    long exp = Math.max(MIN_EXPECTED_MS, expectedMs);
    if (elapsed <= exp) {
      int pct =
          Math.min(
              MAX_TIME_ESTIMATE_PERCENT,
              (int) Math.round((elapsed * (double) MAX_TIME_ESTIMATE_PERCENT) / exp));
      long remaining = Math.max(0L, exp - elapsed);
      return new ProgressSnapshot(
          phaseKey,
          label,
          stepIndex,
          totalSteps,
          elapsed,
          remaining,
          maxExpectedMs,
          0L,
          0L,
          pct,
          false,
          false);
    }
    return new ProgressSnapshot(
        phaseKey,
        label,
        stepIndex,
        totalSteps,
        elapsed,
        -1L,
        maxExpectedMs,
        0L,
        0L,
        -1,
        true,
        true);
  }

  private void recordDurationInternal(String normKey, long durationMs) {
    Deque<Long> q = historyByPhase.computeIfAbsent(normKey, k -> new ArrayDeque<>());
    q.addLast(durationMs);
    while (q.size() > MAX_SAMPLES_PER_PHASE) {
      q.removeFirst();
    }
  }

  private void loadHistoryQuietly() {
    if (timingsFile == null || !Files.isRegularFile(timingsFile)) {
      return;
    }
    try {
      String raw = Files.readString(timingsFile, StandardCharsets.UTF_8);
      Map<String, String> flat = FluxJson.parseFlatObject(raw);
      for (Map.Entry<String, String> e : flat.entrySet()) {
        String key = normalizeKey(e.getKey());
        if (key.isEmpty() || e.getValue() == null || e.getValue().isBlank()) {
          continue;
        }
        for (String tok : e.getValue().split(",")) {
          long val = RemoteDiagnosticsParser.parseLongSafe(tok.trim(), -1L);
          if (val >= 50L && val <= MAX_RECORDED_MS) {
            recordDurationInternal(key, val);
          }
        }
      }
    } catch (IOException | IllegalArgumentException ignored) {
    }
  }

  private String serializeHistoryLocked() {
    if (timingsFile == null) {
      return null;
    }
    StringBuilder sb = new StringBuilder(256);
    sb.append("{\n");
    int idx = 0;
    for (Map.Entry<String, Deque<Long>> e : historyByPhase.entrySet()) {
      if (e.getValue().isEmpty()) {
        continue;
      }
      if (idx++ > 0) {
        sb.append(",\n");
      }
      sb.append("  \"").append(FluxJson.escape(e.getKey())).append("\": \"");
      boolean first = true;
      for (Long v : e.getValue()) {
        if (!first) {
          sb.append(',');
        }
        sb.append(v);
        first = false;
      }
      sb.append('"');
    }
    sb.append("\n}\n");
    return sb.toString();
  }

  private void writeHistoryQuietly(String json) {
    if (timingsFile == null || json == null) {
      return;
    }
    try {
      LocalFileSupport.writeStringAtomic(timingsFile, json, false);
    } catch (IOException ignored) {
    }
  }

  private static String normalizeKey(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
  }

  static String formatDuration(long ms) {
    long totalSec = Math.max(0L, ms / 1_000L);
    long mins = totalSec / 60L;
    long secs = totalSec % 60L;
    return mins + ":" + (secs < 10L ? "0" : "") + secs;
  }

  static String formatBytes(long bytes) {
    long b = Math.max(0L, bytes);
    if (b >= 1_048_576L) {
      return String.format(Locale.ROOT, "%.1f MB", b / 1_048_576.0);
    }
    if (b >= 1_024L) {
      return (b / 1_024L) + " KB";
    }
    return b + " B";
  }
}
