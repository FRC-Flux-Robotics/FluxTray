package frc.flux.tray;

import frc.flux.tray.DriveWatcher.NotificationSink;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Per-robot and per-platform persisted applied/rejected/active hash ledger for {@link DriveWatcher}
 * backed by {@code drive-watcher-state.json} via {@link FluxJson}, reporting state-file I/O errors
 * once through {@link NotificationSink}.
 */
final class DriveWatcherStateStore {

  static final String STATE_FILE_NAME = "drive-watcher-state.json";
  private static final String ROBOT_PKG_KEY_PREFIX = "robotPkg.";
  private static final String ROBOT_CFG_KEY_PREFIX = "robotCfg.";
  private static final String ROBOT_ACTIVE_PKG_PREFIX = "robotActivePkg.";
  private static final String ROBOT_ACTIVE_CFG_PREFIX = "robotActiveCfg.";
  private static final String PLATFORM_REJ_PKG_PREFIX = "platformRejPkg.";
  private static final String ROBOT_REJ_PKG_PREFIX = "robotRejPkg.";
  private static final String ROBOT_REJ_CFG_PREFIX = "robotRejCfg.";
  private static final String ROBOT_UNVERIFIED_PKG_PREFIX = "robotUnverifiedPkg.";

  private final Path stateFile;
  private final NotificationSink notifications;

  final Map<String, String> appliedPackageHashByRobot = new LinkedHashMap<>();
  final Map<String, Boolean> hadActivePackageByRobot = new LinkedHashMap<>();
  final Map<String, String> rejectedPackageHashByPlatform = new LinkedHashMap<>();
  final Map<String, String> rejectedPackageHashByRobot = new LinkedHashMap<>();

  final Map<String, String> appliedConfigsHashByRobot = new LinkedHashMap<>();
  final Map<String, Boolean> hadActiveConfigsByRobot = new LinkedHashMap<>();
  final Map<String, String> rejectedConfigsHashByRobot = new LinkedHashMap<>();
  final Map<String, String> unverifiedPackageByRobot = new LinkedHashMap<>();

  private String lastStateIoErrorKey = null;

  DriveWatcherStateStore(Path stateFile, NotificationSink notifications) {
    this.stateFile = stateFile;
    this.notifications = notifications != null ? notifications : (lvl, title, msg) -> {};
    load();
  }

  Path stateFile() {
    return stateFile;
  }

  boolean hasAnyActiveDrop() {
    for (Boolean active : hadActivePackageByRobot.values()) {
      if (Boolean.TRUE.equals(active)) {
        return true;
      }
    }
    for (Boolean active : hadActiveConfigsByRobot.values()) {
      if (Boolean.TRUE.equals(active)) {
        return true;
      }
    }
    return false;
  }

  boolean isPackageAlreadyApplied(String pkgHash, String robotId) {
    return robotId != null && pkgHash.equals(appliedPackageHashByRobot.get(robotId));
  }

  boolean isPackageRejectedForScope(String pkgHash, String platform, String robotId) {
    if (pkgHash.equals(rejectedPackageHashByPlatform.get(platform))) {
      return true;
    }
    return robotId != null && pkgHash.equals(rejectedPackageHashByRobot.get(robotId));
  }

  boolean isConfigsAlreadyApplied(String cfgHash, String robotId) {
    return robotId != null && cfgHash.equals(appliedConfigsHashByRobot.get(robotId));
  }

  static String configRejectionScope(String robotId, String platform) {
    return robotId != null ? robotId : platformScopeKey(platform);
  }

  static String platformScopeKey(String platform) {
    return "PLATFORM_" + platform.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_-]", "_");
  }

  void latchRejectedPackage(String pkgHash, String platform, String robotId) {
    if (robotId != null) {
      rejectedPackageHashByRobot.put(robotId, pkgHash);
    } else {
      rejectedPackageHashByPlatform.put(platform, pkgHash);
    }
  }

  void load() {
    if (stateFile == null || !Files.isRegularFile(stateFile)) {
      return;
    }
    try {
      Map<String, String> m =
          FluxJson.parseFlatObject(Files.readString(stateFile, StandardCharsets.UTF_8));
      for (Map.Entry<String, String> entry : m.entrySet()) {
        String key = entry.getKey();
        String val = blankToNull(entry.getValue());
        if (val == null) {
          continue;
        }
        if (key.startsWith(ROBOT_PKG_KEY_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(key.substring(ROBOT_PKG_KEY_PREFIX.length()));
          if (robotKey != null && !DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)) {
            appliedPackageHashByRobot.put(robotKey, val);
          }
        } else if (key.startsWith(ROBOT_CFG_KEY_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(key.substring(ROBOT_CFG_KEY_PREFIX.length()));
          if (robotKey != null && !DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)) {
            appliedConfigsHashByRobot.put(robotKey, val);
          }
        } else if (key.startsWith(ROBOT_ACTIVE_PKG_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(
                  key.substring(ROBOT_ACTIVE_PKG_PREFIX.length()));
          if (robotKey != null
              && !DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)
              && "true".equalsIgnoreCase(val)) {
            hadActivePackageByRobot.put(robotKey, Boolean.TRUE);
          }
        } else if (key.startsWith(ROBOT_ACTIVE_CFG_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(
                  key.substring(ROBOT_ACTIVE_CFG_PREFIX.length()));
          if (robotKey != null
              && !DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)
              && "true".equalsIgnoreCase(val)) {
            hadActiveConfigsByRobot.put(robotKey, Boolean.TRUE);
          }
        } else if (key.startsWith(PLATFORM_REJ_PKG_PREFIX)) {
          rejectedPackageHashByPlatform.put(
              key.substring(PLATFORM_REJ_PKG_PREFIX.length()).trim(), val);
        } else if (key.startsWith(ROBOT_REJ_PKG_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(key.substring(ROBOT_REJ_PKG_PREFIX.length()));
          if (robotKey != null) {
            rejectedPackageHashByRobot.put(robotKey, val);
          }
        } else if (key.startsWith(ROBOT_REJ_CFG_PREFIX)) {
          rejectedConfigsHashByRobot.put(key.substring(ROBOT_REJ_CFG_PREFIX.length()).trim(), val);
        } else if (key.startsWith(ROBOT_UNVERIFIED_PKG_PREFIX)) {
          String robotKey =
              DriveWatcherApplyStep.normalizeRobotKey(
                  key.substring(ROBOT_UNVERIFIED_PKG_PREFIX.length()));
          if (robotKey != null && !DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)) {
            unverifiedPackageByRobot.put(robotKey, val);
          }
        }
      }
      for (String robotKey : appliedPackageHashByRobot.keySet()) {
        hadActivePackageByRobot.putIfAbsent(robotKey, Boolean.TRUE);
      }
      if ("read".equals(lastStateIoErrorKey)) {
        lastStateIoErrorKey = null;
      }
    } catch (IOException | IllegalArgumentException ex) {
      reportStateIoErrorOnce(
          "read", "Failed to read " + stateFile.getFileName() + ": " + ex.getMessage());
    }
  }

  void persist() {
    if (stateFile == null) {
      return;
    }
    try {
      if (stateFile.getParent() != null) {
        Files.createDirectories(stateFile.getParent());
      }
      StringBuilder sb = new StringBuilder(512);
      sb.append("{\n");
      sb.append("  \"hadActivePackage\": ").append(hasAnyActiveDrop());
      TreeSet<String> allRobots = new TreeSet<>();
      allRobots.addAll(appliedPackageHashByRobot.keySet());
      allRobots.addAll(appliedConfigsHashByRobot.keySet());
      allRobots.addAll(hadActivePackageByRobot.keySet());
      allRobots.addAll(hadActiveConfigsByRobot.keySet());
      allRobots.addAll(rejectedPackageHashByRobot.keySet());
      allRobots.addAll(unverifiedPackageByRobot.keySet());
      for (String robotKey : allRobots) {
        if (DriveWatcherApplyStep.BOOTSTRAP_ROBOT_KEY.equals(robotKey)
            || RobotFileOps.isUnknownRobotIdentity(robotKey)) {
          continue;
        }
        appendJsonField(
            sb, ROBOT_PKG_KEY_PREFIX + robotKey, appliedPackageHashByRobot.get(robotKey));
        appendJsonField(
            sb, ROBOT_CFG_KEY_PREFIX + robotKey, appliedConfigsHashByRobot.get(robotKey));
        appendJsonField(
            sb, ROBOT_REJ_PKG_PREFIX + robotKey, rejectedPackageHashByRobot.get(robotKey));
        appendJsonField(
            sb, ROBOT_UNVERIFIED_PKG_PREFIX + robotKey, unverifiedPackageByRobot.get(robotKey));
        if (Boolean.TRUE.equals(hadActivePackageByRobot.get(robotKey))) {
          sb.append(",\n  ")
              .append(FluxJson.quote(ROBOT_ACTIVE_PKG_PREFIX + robotKey))
              .append(": true");
        }
        if (Boolean.TRUE.equals(hadActiveConfigsByRobot.get(robotKey))) {
          sb.append(",\n  ")
              .append(FluxJson.quote(ROBOT_ACTIVE_CFG_PREFIX + robotKey))
              .append(": true");
        }
      }
      for (String plat : new TreeSet<>(rejectedPackageHashByPlatform.keySet())) {
        appendJsonField(
            sb, PLATFORM_REJ_PKG_PREFIX + plat, rejectedPackageHashByPlatform.get(plat));
      }
      for (String scope : new TreeSet<>(rejectedConfigsHashByRobot.keySet())) {
        appendJsonField(sb, ROBOT_REJ_CFG_PREFIX + scope, rejectedConfigsHashByRobot.get(scope));
      }
      sb.append("\n}\n");

      Path tmp = stateFile.resolveSibling(stateFile.getFileName().toString() + ".tmp");
      Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
      try {
        Files.move(
            tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
      }
      if ("write".equals(lastStateIoErrorKey)) {
        lastStateIoErrorKey = null;
      }
    } catch (IOException ex) {
      reportStateIoErrorOnce(
          "write", "Failed to write " + stateFile.getFileName() + ": " + ex.getMessage());
    }
  }

  private void reportStateIoErrorOnce(String key, String message) {
    if (!key.equals(lastStateIoErrorKey)) {
      lastStateIoErrorKey = key;
      notifications.notify("WARN", "FluxTray State File Warning", message);
    }
  }

  private static void appendJsonField(StringBuilder sb, String key, String value) {
    if (value != null && !value.isBlank()) {
      sb.append(",\n  ").append(FluxJson.quote(key)).append(": ").append(FluxJson.quote(value));
    }
  }

  static String sha256File(Path file) throws IOException {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[16 * 1024];
      try (InputStream in = Files.newInputStream(file)) {
        int n;
        while ((n = in.read(buf)) >= 0) {
          if (n > 0) {
            md.update(buf, 0, n);
          }
        }
      }
      return toHex(md.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static String csvDirectoryMetadataSignature(Path dir) throws IOException {
    StringBuilder sb = new StringBuilder(256);
    try (Stream<Path> s = Files.list(dir)) {
      for (Path p :
          s.filter(Files::isRegularFile)
              .filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
              .sorted(Comparator.comparing(f -> f.getFileName().toString()))
              .toList()) {
        sb.append(p.getFileName().toString())
            .append('|')
            .append(Files.size(p))
            .append('|')
            .append(lastModifiedSafe(p))
            .append('\n');
      }
    }
    return sb.toString();
  }

  static String sha256CsvDirectory(Path dir) throws IOException {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      try (Stream<Path> s = Files.list(dir)) {
        for (Path p :
            s.filter(Files::isRegularFile)
                .filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                .sorted(Comparator.comparing(f -> f.getFileName().toString()))
                .toList()) {
          md.update(p.getFileName().toString().getBytes(StandardCharsets.UTF_8));
          md.update((byte) 0);
          md.update(Files.readAllBytes(p));
          md.update((byte) 0);
        }
      }
      return toHex(md.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static long lastModifiedSafe(Path p) {
    try {
      return Files.getLastModifiedTime(p).toMillis();
    } catch (IOException e) {
      return 0L;
    }
  }

  private static String blankToNull(String s) {
    return (s == null || s.isBlank()) ? null : s.trim();
  }

  private static String toHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(String.format(Locale.US, "%02x", b));
    }
    return sb.toString();
  }
}
