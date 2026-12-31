package frc.flux.tray;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Groups repeated {@code WARN}/{@code ERROR} alerts by normalized cause with counts and first/last
 * timestamps ({@code TRAY-UX-12}).
 *
 * <p>Background alerts are suppressed from popping up while driving ({@code Enabled} or attached to
 * FMS) and deduplicated while unresolved, then surfaced once as a grouped summary on disable. Every
 * call retains sanitized evidence even when no pop-up is shown. Strictly headless.
 */
public final class AlertGrouper {

  static final int MAX_POPUP_CHARS = 250;
  private static final int MAX_GROUPS = 100;
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
  private static final Pattern ISO_TS =
      Pattern.compile(
          "\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d\\d:?\\d\\d)?");
  private static final Pattern HEX_RUN = Pattern.compile("\\b[0-9a-fA-F]{7,}\\b");
  private static final Pattern DIGITS = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  /** Immutable snapshot of one grouped alert cause. */
  public record AlertGroup(
      String causeKey,
      String level,
      String title,
      String latestMessage,
      int count,
      long firstSeenEpochMs,
      long lastSeenEpochMs,
      boolean unresolved) {

    public String formatTimeRange(ZoneId zone) {
      ZoneId z = zone != null ? zone : ZoneId.systemDefault();
      String first = TIME_FMT.format(Instant.ofEpochMilli(firstSeenEpochMs).atZone(z));
      if (firstSeenEpochMs == lastSeenEpochMs) {
        return first;
      }
      String last = TIME_FMT.format(Instant.ofEpochMilli(lastSeenEpochMs).atZone(z));
      return first.equals(last) ? first : first + "–" + last;
    }

    public String formatLine(ZoneId zone) {
      return "["
          + level
          + "] "
          + title
          + " (x"
          + count
          + ", "
          + formatTimeRange(zone)
          + "): "
          + latestMessage;
    }
  }

  /** Decision returned when recording an alert: retain evidence and optionally emit a pop-up. */
  public record RecordOutcome(AlertGroup group, boolean shouldPopUp) {}

  private static final class MutableGroup {
    final String causeKey;
    final String level;
    final String title;
    final long firstSeenEpochMs;
    String latestMessage;
    int count;
    int lastSurfacedCount;
    long lastSeenEpochMs;
    boolean unresolved;

    MutableGroup(String causeKey, String level, String title, String message, long nowMs) {
      this.causeKey = causeKey;
      this.level = level;
      this.title = title;
      this.latestMessage = message;
      this.count = 1;
      this.firstSeenEpochMs = nowMs;
      this.lastSeenEpochMs = nowMs;
      this.unresolved = true;
    }

    AlertGroup snapshot() {
      return new AlertGroup(
          causeKey,
          level,
          title,
          latestMessage,
          count,
          firstSeenEpochMs,
          lastSeenEpochMs,
          unresolved);
    }
  }

  private final Map<String, MutableGroup> groups = new LinkedHashMap<>();

  public static String normalizeCauseKey(String level, String title, String message) {
    String lvl = level == null ? "INFO" : level.trim().toUpperCase(Locale.ROOT);
    String ttl = title == null ? "" : title.trim().toLowerCase(Locale.ROOT);
    String sanitized =
        LocalFileSupport.sanitizeForSharing(
            message == null ? "" : message, System.getProperty("user.home", ""), "");
    String body = ISO_TS.matcher(sanitized).replaceAll("<ts>");
    body = HEX_RUN.matcher(body).replaceAll("<hex>");
    body = DIGITS.matcher(body).replaceAll("#");
    body = WHITESPACE.matcher(body.trim().toLowerCase(Locale.ROOT)).replaceAll(" ");
    return lvl + "|" + ttl + "|" + body;
  }

  public synchronized RecordOutcome record(
      String level,
      String title,
      String message,
      long nowMs,
      boolean drivingNow,
      boolean userInitiated) {
    String lvl = level == null ? "INFO" : level.trim().toUpperCase(Locale.ROOT);
    String ttl = title == null ? "" : title.trim();
    String sanitized =
        LocalFileSupport.sanitizeForSharing(
                message == null ? "" : message, System.getProperty("user.home", ""), "")
            .trim();
    boolean isAlert = "WARN".equals(lvl) || "ERROR".equals(lvl);
    if (!isAlert) {
      boolean pop = userInitiated || !drivingNow;
      AlertGroup info = new AlertGroup("", lvl, ttl, sanitized, 1, nowMs, nowMs, false);
      return new RecordOutcome(info, pop);
    }

    String key = normalizeCauseKey(lvl, ttl, sanitized);
    MutableGroup g = groups.get(key);
    if (g == null || !g.unresolved) {
      g = new MutableGroup(key, lvl, ttl, sanitized, nowMs);
      groups.put(key, g);
      evictIfNeeded();
    } else {
      g.count++;
      g.lastSeenEpochMs = Math.max(g.lastSeenEpochMs, nowMs);
      g.latestMessage = sanitized;
    }

    boolean shouldPopUp;
    if (userInitiated) {
      shouldPopUp = true;
    } else if (drivingNow) {
      shouldPopUp = false;
    } else {
      shouldPopUp = g.count == 1;
    }
    if (shouldPopUp) {
      g.lastSurfacedCount = g.count;
    }
    return new RecordOutcome(g.snapshot(), shouldPopUp);
  }

  /**
   * Builds one concise summary for all unresolved alerts with unsurfaced occurrences since the
   * previous surface (typically called on {@code Enabled -> Disabled}), advancing their surfaced
   * counts so subsequent disables do not re-spam unchanged alerts.
   */
  public synchronized Optional<String> drainDisableSummary(ZoneId zone) {
    List<MutableGroup> pending = new ArrayList<>();
    for (MutableGroup g : groups.values()) {
      if (g.unresolved && g.count > g.lastSurfacedCount) {
        pending.add(g);
      }
    }
    if (pending.isEmpty()) {
      return Optional.empty();
    }
    pending.sort(Comparator.comparingLong((MutableGroup g) -> g.lastSeenEpochMs).reversed());
    int totalEvents = 0;
    for (MutableGroup g : pending) {
      totalEvents += g.count;
      g.lastSurfacedCount = g.count;
    }
    StringBuilder sb = new StringBuilder();
    sb.append(pending.size())
        .append(" unresolved ")
        .append(pending.size() == 1 ? "issue" : "issues")
        .append(" (")
        .append(totalEvents)
        .append(" total): ");
    int included = 0;
    for (MutableGroup g : pending) {
      String part = g.title + " (x" + g.count + ", " + g.snapshot().formatTimeRange(zone) + ")";
      if (included > 0 && sb.length() + part.length() + 14 > MAX_POPUP_CHARS) {
        int remaining = pending.size() - included;
        sb.append(" +").append(remaining).append(" more");
        break;
      }
      if (included > 0) {
        sb.append("; ");
      }
      sb.append(part);
      included++;
    }
    String result = sb.toString();
    if (result.length() > MAX_POPUP_CHARS) {
      result = result.substring(0, MAX_POPUP_CHARS - 3) + "...";
    }
    return Optional.of(result);
  }

  public synchronized List<AlertGroup> unresolvedAlerts() {
    List<AlertGroup> out = new ArrayList<>();
    for (MutableGroup g : groups.values()) {
      if (g.unresolved) {
        out.add(g.snapshot());
      }
    }
    out.sort(Comparator.comparingLong(AlertGroup::lastSeenEpochMs).reversed());
    return List.copyOf(out);
  }

  public synchronized int resolveByTitle(String title) {
    if (title == null || title.isBlank()) {
      return 0;
    }
    int resolved = 0;
    for (MutableGroup g : groups.values()) {
      if (g.unresolved && g.title.equalsIgnoreCase(title.trim())) {
        g.unresolved = false;
        g.lastSurfacedCount = g.count;
        resolved++;
      }
    }
    return resolved;
  }

  public synchronized int dismissAllUnresolved() {
    int count = 0;
    for (MutableGroup g : groups.values()) {
      if (g.unresolved) {
        g.unresolved = false;
        g.lastSurfacedCount = g.count;
        count++;
      }
    }
    return count;
  }

  private void evictIfNeeded() {
    while (groups.size() > MAX_GROUPS) {
      String victim = null;
      for (Map.Entry<String, MutableGroup> e : groups.entrySet()) {
        if (!e.getValue().unresolved) {
          victim = e.getKey();
          break;
        }
      }
      if (victim == null) {
        victim = groups.keySet().iterator().next();
      }
      groups.remove(victim);
    }
  }
}
