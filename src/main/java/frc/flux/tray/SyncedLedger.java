package frc.flux.tray;

import frc.flux.tray.RobotFileOps.RemoteLogEntry;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Persists incremental remote log sync state ({@code synced-remote-files.json}) using {@link
 * FluxJson}, reporting state-file read/write errors once through an optional notification sink.
 */
public final class SyncedLedger {

  public static final String LEDGER_FILE_NAME = "synced-remote-files.json";

  public record SyncedFileRecord(long sizeBytes, long mtimeEpochSec) {}

  private final Path ledgerFile;
  private final DriveWatcher.NotificationSink notifications;
  private String lastReportedErrorKey = null;

  public SyncedLedger(Path ledgerFile) {
    this(ledgerFile, null);
  }

  public SyncedLedger(Path ledgerFile, DriveWatcher.NotificationSink notifications) {
    this.ledgerFile = Objects.requireNonNull(ledgerFile, "ledgerFile must not be null");
    this.notifications = notifications != null ? notifications : (lvl, title, msg) -> {};
  }

  public Path ledgerFile() {
    return ledgerFile;
  }

  /** Returns remote log entries not yet recorded (or changed in size/mtime) in the ledger. */
  public synchronized List<RemoteLogEntry> findUnsynced(List<RemoteLogEntry> remote) {
    if (remote == null || remote.isEmpty()) {
      return List.of();
    }
    Map<String, SyncedFileRecord> ledger = load();
    List<RemoteLogEntry> changed = new ArrayList<>();
    for (RemoteLogEntry entry : remote) {
      SyncedFileRecord prev = ledger.get(entry.remoteFullPath());
      if (prev == null
          || prev.sizeBytes() != entry.sizeBytes()
          || prev.mtimeEpochSec() != entry.mtimeEpochSec()) {
        changed.add(entry);
      }
    }
    if (changed.isEmpty()) {
      return List.of();
    }
    for (RemoteLogEntry entry : remote) {
      if (entry.relativeKey().endsWith(FluxContracts.RUN_META_FILENAME)
          && !changed.contains(entry)) {
        changed.add(entry);
      }
    }
    return changed;
  }

  public synchronized Map<String, SyncedFileRecord> load() {
    Map<String, SyncedFileRecord> map = new LinkedHashMap<>();
    if (!Files.isRegularFile(ledgerFile)) {
      return map;
    }
    try {
      String raw = Files.readString(ledgerFile, StandardCharsets.UTF_8);
      Map<String, String> root = FluxJson.parseFlatObject(raw);
      for (Map.Entry<String, String> entry : root.entrySet()) {
        String val = entry.getValue();
        if (val == null || !val.trim().startsWith("{")) {
          continue;
        }
        Map<String, String> meta = FluxJson.parseFlatObject(val);
        long size = FluxJson.requireLong(meta, "size");
        long mtime = FluxJson.requireLong(meta, "mtime");
        map.put(entry.getKey(), new SyncedFileRecord(size, mtime));
      }
      if ("read".equals(lastReportedErrorKey)) {
        lastReportedErrorKey = null;
      }
    } catch (IOException | IllegalArgumentException ex) {
      reportErrorOnce(
          "read",
          "FluxTray Sync Ledger Warning",
          "Failed to read " + ledgerFile.getFileName() + ": " + ex.getMessage());
    }
    return map;
  }

  public synchronized void recordSynced(List<RemoteLogEntry> entries) throws IOException {
    if (entries == null || entries.isEmpty()) {
      return;
    }
    Map<String, SyncedFileRecord> ledger = load();
    for (RemoteLogEntry entry : entries) {
      ledger.put(
          entry.remoteFullPath(), new SyncedFileRecord(entry.sizeBytes(), entry.mtimeEpochSec()));
    }
    try {
      if (ledgerFile.getParent() != null) {
        Files.createDirectories(ledgerFile.getParent());
      }
      StringBuilder sb = new StringBuilder(512);
      sb.append("{\n");
      int idx = 0;
      for (Map.Entry<String, SyncedFileRecord> e : ledger.entrySet()) {
        idx++;
        sb.append("  ")
            .append(FluxJson.quote(e.getKey()))
            .append(": {\"size\": ")
            .append(e.getValue().sizeBytes())
            .append(", \"mtime\": ")
            .append(e.getValue().mtimeEpochSec())
            .append("}")
            .append(idx < ledger.size() ? "," : "")
            .append('\n');
      }
      sb.append("}\n");
      Path tmp = ledgerFile.resolveSibling(ledgerFile.getFileName().toString() + ".tmp");
      Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
      try {
        Files.move(
            tmp, ledgerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, ledgerFile, StandardCopyOption.REPLACE_EXISTING);
      }
      if ("write".equals(lastReportedErrorKey)) {
        lastReportedErrorKey = null;
      }
    } catch (IOException ex) {
      reportErrorOnce(
          "write",
          "FluxTray Sync Ledger Warning",
          "Failed to write " + ledgerFile.getFileName() + ": " + ex.getMessage());
      throw ex;
    }
  }

  private void reportErrorOnce(String key, String title, String message) {
    if (!key.equals(lastReportedErrorKey)) {
      lastReportedErrorKey = key;
      notifications.notify("WARN", title, message);
    }
  }
}
