package frc.flux.tray;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure Driver Station {@code .dslog}/{@code .dsevents} {@code ±4 min} time-window filter with
 * explicit {@link ZoneId} and UTC robot-log filename parsing.
 */
public final class DsLogWindow {

  public static final long DSLOG_WINDOW_PAD_MS = 4L * 60L * 1_000L;
  public static final long AUDIO_CORRELATION_MAX_GAP_MS = 30L * 60L * 1_000L;
  public static final long MAX_ACTIVE_DSLOG_SPAN_MS = 2L * 60L * 60L * 1_000L;

  // Match both underscore format (YYYY_MM_DD_HH_MM_SS) and NI FRC DS 2026 (YYYY_MM_DD HH_MM_SS
  // Wed).
  private static final Pattern DSLOG_TS_PATTERN =
      Pattern.compile(
          "(?i)(\\d{4})_(\\d{2})_(\\d{2})[_"
              + " ](\\d{2})_(\\d{2})_(\\d{2})(?:\\s+[a-z]{3,9})?\\.(dslog|dsevents)$");
  private static final Pattern AKIT_TS_PATTERN =
      Pattern.compile("(?i)akit_(\\d{2})-(\\d{2})-(\\d{2})_(\\d{2})-(\\d{2})-(\\d{2})");
  private static final Pattern ISO_LOG_TS_PATTERN =
      Pattern.compile("(?i)(\\d{4})-(\\d{2})-(\\d{2})_(\\d{2})-(\\d{2})-(\\d{2})");

  private DsLogWindow() {}

  /**
   * Copies local Driver Station {@code .dslog}/{@code .dsevents} files falling within {@code ±4
   * minutes} of the run's audio or robot-log timestamps, skipping locked/unreadable files cleanly.
   */
  public static int copyWindowedLocalDsLogs(
      Path localDsLogDir,
      Path runDir,
      long fallbackNowMs,
      long audioEnableMs,
      long audioDisableMs,
      ZoneId localZone)
      throws IOException {
    Objects.requireNonNull(localZone, "localZone must not be null");
    if (localDsLogDir == null || !Files.isDirectory(localDsLogDir)) {
      return 0;
    }
    long[] window = resolveRunTimeWindowMs(runDir, fallbackNowMs, audioEnableMs, audioDisableMs);
    long winStart = window[0] - DSLOG_WINDOW_PAD_MS;
    long winEnd = window[1] + DSLOG_WINDOW_PAD_MS;
    int copied = 0;

    try (Stream<Path> s = Files.walk(localDsLogDir, 2)) {
      for (Path f :
          s.filter(Files::isRegularFile)
              .filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".dslog") || n.endsWith(".dsevents");
              })
              .sorted()
              .toList()) {
        try {
          long mtimeMs = Files.getLastModifiedTime(f).toMillis();
          long nameTsMs = parseDsLogNameEpochMs(f.getFileName().toString(), localZone);
          boolean hasValidNameTs = nameTsMs > 0L && isYearAtLeast2025(nameTsMs);
          boolean mtimeValid = isYearAtLeast2025(mtimeMs);
          boolean matches;
          if (hasValidNameTs) {
            boolean nameInWindow = nameTsMs >= winStart && nameTsMs <= winEnd;
            // Allow an active DS log that opened shortly before the run and was still written into
            // the window, while rejecting older logs whose mtime was bumped later by copying.
            boolean activeSessionSpan =
                mtimeValid
                    && nameTsMs < winStart
                    && mtimeMs >= winStart
                    && (mtimeMs - nameTsMs) <= MAX_ACTIVE_DSLOG_SPAN_MS;
            matches = nameInWindow || activeSessionSpan;
          } else {
            matches = mtimeValid && mtimeMs >= winStart && mtimeMs <= winEnd;
          }
          if (matches) {
            Path dest = runDir.resolve(f.getFileName());
            try {
              Files.copy(f, dest, StandardCopyOption.REPLACE_EXISTING);
              copied++;
            } catch (IOException copyEx) {
              try {
                Files.deleteIfExists(dest);
              } catch (IOException ignored) {
              }
              System.err.println(
                  "FluxTray WARN: Skipping locked/unreadable DS log "
                      + f.getFileName()
                      + ": "
                      + copyEx.getMessage());
            }
          }
        } catch (IOException metaEx) {
          System.err.println(
              "FluxTray WARN: Skipping unreadable DS log "
                  + f.getFileName()
                  + ": "
                  + metaEx.getMessage());
        }
      }
    }
    return copied;
  }

  public static long[] resolveRunTimeWindowMs(
      Path runDir, long fallbackNowMs, long audioEnableMs, long audioDisableMs) throws IOException {
    long audioMin = Long.MAX_VALUE;
    long audioMax = Long.MIN_VALUE;
    if (isYearAtLeast2025(audioEnableMs)) {
      audioMin = Math.min(audioMin, audioEnableMs);
      audioMax = Math.max(audioMax, audioEnableMs);
    }
    if (isYearAtLeast2025(audioDisableMs)) {
      audioMin = Math.min(audioMin, audioDisableMs);
      audioMax = Math.max(audioMax, audioDisableMs);
    }
    boolean hasAudio = audioMin != Long.MAX_VALUE;

    long minTs = Long.MAX_VALUE;
    long maxTs = Long.MIN_VALUE;
    if (runDir != null && Files.isDirectory(runDir)) {
      try (Stream<Path> walk = Files.walk(runDir, 3)) {
        for (Path p : walk.filter(Files::isRegularFile).toList()) {
          String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
          if (!n.endsWith(".wpilog") && !n.endsWith(".hoot")) {
            continue;
          }
          long parsedNameMs = parseRobotLogNameEpochMs(p.getFileName().toString());
          long mtimeMs = Files.getLastModifiedTime(p).toMillis();
          long refMs = -1L;
          if (parsedNameMs > 0L && isYearAtLeast2025(parsedNameMs)) {
            refMs = parsedNameMs;
          } else if (isYearAtLeast2025(mtimeMs)) {
            refMs = mtimeMs;
          }
          if (refMs > 0L) {
            minTs = Math.min(minTs, refMs);
            maxTs = Math.max(maxTs, refMs);
          }
        }
      }
    }
    if (minTs != Long.MAX_VALUE) {
      // Only include audio that overlaps/sits near the robot log so leftover spools from prior
      // failed pulls never shift the DS log window to an earlier session.
      if (hasAudio
          && audioMax >= minTs - AUDIO_CORRELATION_MAX_GAP_MS
          && audioMin <= maxTs + AUDIO_CORRELATION_MAX_GAP_MS) {
        return new long[] {Math.min(minTs, audioMin), Math.max(maxTs, audioMax)};
      }
      return new long[] {minTs, maxTs};
    }
    if (hasAudio) {
      return new long[] {audioMin, audioMax};
    }
    return new long[] {fallbackNowMs, fallbackNowMs};
  }

  public static boolean isYearAtLeast2025(long epochMs) {
    if (epochMs <= 0L) {
      return false;
    }
    return Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC).getYear() >= 2025;
  }

  public static long parseDsLogNameEpochMs(String fileName, ZoneId localZone) {
    Objects.requireNonNull(localZone, "localZone must not be null");
    Matcher m = DSLOG_TS_PATTERN.matcher(fileName);
    if (!m.find()) {
      return -1L;
    }
    return toEpochMs(
        Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)),
        Integer.parseInt(m.group(3)),
        Integer.parseInt(m.group(4)),
        Integer.parseInt(m.group(5)),
        Integer.parseInt(m.group(6)),
        localZone);
  }

  public static long parseRobotLogNameEpochMs(String fileName) {
    Matcher akit = AKIT_TS_PATTERN.matcher(fileName);
    if (akit.find()) {
      return toEpochMs(
          2000 + Integer.parseInt(akit.group(1)),
          Integer.parseInt(akit.group(2)),
          Integer.parseInt(akit.group(3)),
          Integer.parseInt(akit.group(4)),
          Integer.parseInt(akit.group(5)),
          Integer.parseInt(akit.group(6)),
          ZoneOffset.UTC);
    }
    Matcher iso = ISO_LOG_TS_PATTERN.matcher(fileName);
    if (iso.find()) {
      return toEpochMs(
          Integer.parseInt(iso.group(1)),
          Integer.parseInt(iso.group(2)),
          Integer.parseInt(iso.group(3)),
          Integer.parseInt(iso.group(4)),
          Integer.parseInt(iso.group(5)),
          Integer.parseInt(iso.group(6)),
          ZoneOffset.UTC);
    }
    return -1L;
  }

  private static long toEpochMs(int y, int mo, int d, int h, int mi, int s, ZoneId zone) {
    try {
      return LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toInstant().toEpochMilli();
    } catch (Exception e) {
      return -1L;
    }
  }
}
