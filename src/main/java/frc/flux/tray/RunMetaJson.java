package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.RunMeta;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Reads robot-written {@link FluxContracts#RUN_META_FILENAME} unmodified and writes FluxTray
 * run-bundle additions to {@link FluxContracts#TRAY_RUN_META_FILENAME} using {@link FluxContracts}
 * and {@link FluxJson} with explicit {@code "robot"} vs. {@code "guessed"} provenance tags.
 */
public final class RunMetaJson {

  private RunMetaJson() {}

  /** Provenance-tagged metadata assembled for {@link FluxContracts#TRAY_RUN_META_FILENAME}. */
  public record TrayRunMetadata(
      RunMeta contract,
      String runId,
      String bootTimestampIso,
      boolean isFmsMatch,
      String syncStatus,
      int watchAlertCount,
      String profileSource,
      String configSha256Source,
      String gitShaSource,
      String configChannelSource,
      String configPresetSource,
      String loopPeriodMsSource,
      long windowStartEpochMs,
      long windowEndEpochMs,
      long capturedAtEpochMs) {

    public String toJson() {
      StringBuilder sb = new StringBuilder(512);
      sb.append("{\n")
          .append("  \"runId\": ")
          .append(FluxJson.quote(runId))
          .append(",\n")
          .append("  \"robotId\": ")
          .append(FluxJson.quote(contract.robotId()))
          .append(",\n")
          .append("  \"profile\": ")
          .append(FluxJson.quote(contract.profile()))
          .append(",\n")
          .append("  \"")
          .append(FluxContracts.CONFIG_SHA256_KEY)
          .append("\": ")
          .append(FluxJson.quote(contract.configSha256()))
          .append(",\n")
          .append("  \"gitSha\": ")
          .append(FluxJson.quote(contract.gitSha()))
          .append(",\n")
          .append("  \"configChannel\": ")
          .append(FluxJson.quote(contract.configChannel()))
          .append(",\n")
          .append("  \"configPreset\": ")
          .append(FluxJson.quote(contract.configPreset()))
          .append(",\n")
          .append("  \"loopPeriodMs\": ")
          .append(contract.loopPeriodMs())
          .append(",\n")
          .append("  \"batteryId\": ")
          .append(FluxJson.quote(contract.batteryId()))
          .append(",\n")
          .append("  \"namedBattery\": ")
          .append(FluxJson.quote(contract.namedBattery()))
          .append(",\n")
          .append("  \"watchVerdict\": ")
          .append(FluxJson.quote(contract.watchVerdict()))
          .append(",\n")
          .append("  \"watchAlertCount\": ")
          .append(watchAlertCount)
          .append(",\n")
          .append("  \"bootTimestampIso\": ")
          .append(FluxJson.quote(bootTimestampIso != null ? bootTimestampIso : ""))
          .append(",\n")
          .append("  \"isFmsMatch\": ")
          .append(isFmsMatch)
          .append(",\n")
          .append("  \"syncStatus\": ")
          .append(FluxJson.quote(syncStatus))
          .append(",\n");
      if (windowStartEpochMs > 0L) {
        sb.append("  \"windowStartEpochMs\": ").append(windowStartEpochMs).append(",\n");
      }
      if (windowEndEpochMs > 0L) {
        sb.append("  \"windowEndEpochMs\": ").append(windowEndEpochMs).append(",\n");
      }
      if (capturedAtEpochMs > 0L) {
        sb.append("  \"capturedAtEpochMs\": ").append(capturedAtEpochMs).append(",\n");
      }
      sb.append("  \"source\": ")
          .append(FluxJson.quote(contract.source()))
          .append(",\n")
          .append("  \"robotIdSource\": ")
          .append(FluxJson.quote(contract.robotIdSource()))
          .append(",\n")
          .append("  \"profileSource\": ")
          .append(FluxJson.quote(profileSource))
          .append(",\n")
          .append("  \"configSha256Source\": ")
          .append(FluxJson.quote(configSha256Source))
          .append(",\n")
          .append("  \"gitShaSource\": ")
          .append(FluxJson.quote(gitShaSource))
          .append(",\n")
          .append("  \"configChannelSource\": ")
          .append(FluxJson.quote(configChannelSource))
          .append(",\n")
          .append("  \"configPresetSource\": ")
          .append(FluxJson.quote(configPresetSource))
          .append(",\n")
          .append("  \"loopPeriodMsSource\": ")
          .append(FluxJson.quote(loopPeriodMsSource))
          .append("\n}\n");
      return sb.toString();
    }
  }

  /** Reads the newest downloaded robot {@code run-meta.json} without modifying it. */
  public static Map<String, String> readDownloadedRobotMeta(Path runDir) throws IOException {
    List<Path> candidates = new ArrayList<>();
    String name = FluxContracts.RUN_META_FILENAME;
    for (String rel : List.of(name, "usb_U/" + name, "usb_sda1/" + name)) {
      Path p = runDir.resolve(rel);
      if (Files.isRegularFile(p)) {
        candidates.add(p);
      }
    }
    if (candidates.isEmpty() && Files.isDirectory(runDir)) {
      try (Stream<Path> walk = Files.walk(runDir, 3)) {
        walk.filter(Files::isRegularFile)
            .filter(p -> name.equals(p.getFileName().toString()))
            .sorted()
            .forEach(candidates::add);
      }
    }
    Map<String, String> best = Map.of();
    long bestMtime = Long.MIN_VALUE;
    for (Path candidate : candidates) {
      Map<String, String> parsed;
      try {
        parsed = FluxJson.parseFlatObject(Files.readString(candidate, StandardCharsets.UTF_8));
      } catch (IllegalArgumentException malformed) {
        continue;
      }
      if (parsed.isEmpty()) {
        continue;
      }
      long mtime = Files.getLastModifiedTime(candidate).toMillis();
      if (best.isEmpty() || mtime > bestMtime) {
        best = parsed;
        bestMtime = mtime;
      }
    }
    return best;
  }

  /** Builds provenance-tagged metadata combining robot {@code run-meta.json} with tray context. */
  public static TrayRunMetadata buildTrayRunMetadata(
      String runId,
      String explicitRobotName,
      String explicitGitSha,
      String explicitConfigSha,
      Map<String, String> robotMeta,
      Map<String, String> priorTrayMeta,
      RobotFileOps robot,
      boolean isFmsMatch,
      String syncStatus,
      int watchAlertCount,
      String watchVerdict) {
    return buildTrayRunMetadata(
        runId,
        explicitRobotName,
        explicitGitSha,
        explicitConfigSha,
        robotMeta,
        priorTrayMeta,
        robot,
        isFmsMatch,
        syncStatus,
        watchAlertCount,
        watchVerdict,
        0L,
        0L,
        0L);
  }

  /** Builds provenance-tagged metadata including optional run-window and capture epoch stamps. */
  public static TrayRunMetadata buildTrayRunMetadata(
      String runId,
      String explicitRobotName,
      String explicitGitSha,
      String explicitConfigSha,
      Map<String, String> robotMeta,
      Map<String, String> priorTrayMeta,
      RobotFileOps robot,
      boolean isFmsMatch,
      String syncStatus,
      int watchAlertCount,
      String watchVerdict,
      long windowStartEpochMs,
      long windowEndEpochMs,
      long capturedAtEpochMs) {
    Map<String, String> rMeta = robotMeta != null ? robotMeta : Map.of();
    Map<String, String> pMeta = priorTrayMeta != null ? priorTrayMeta : Map.of();

    String robotId;
    String robotIdSource;
    String metaRobotId = nonBlankNonUnknown(rMeta.get("robotId"));
    String explicitId = nonBlankNonUnknown(explicitRobotName);
    String priorId = nonBlankNonUnknown(pMeta.get("robotId"));
    if (metaRobotId != null) {
      robotId = metaRobotId;
      robotIdSource = FluxContracts.SOURCE_ROBOT;
    } else if (explicitId != null) {
      robotId = explicitId;
      robotIdSource = FluxContracts.SOURCE_GUESSED;
    } else if (priorId != null) {
      robotId = priorId;
      robotIdSource = FluxContracts.SOURCE_GUESSED;
    } else {
      String detected = null;
      if (robot != null) {
        try {
          detected = nonBlankNonUnknown(robot.detectRobotIdentity());
        } catch (IOException ignored) {
        }
      }
      if (detected != null) {
        robotId = detected;
        robotIdSource = FluxContracts.SOURCE_ROBOT;
      } else {
        robotId = RobotFileOps.UNKNOWN_ROBOT_IDENTITY;
        robotIdSource = FluxContracts.SOURCE_GUESSED;
      }
    }

    String metaProfile = nonBlank(rMeta.get("profile"));
    String profile = metaProfile != null ? metaProfile : robotId;
    String profileSource =
        metaProfile != null ? FluxContracts.SOURCE_ROBOT : FluxContracts.SOURCE_GUESSED;

    String metaConfigSha = nonBlankNonUnknown(rMeta.get(FluxContracts.CONFIG_SHA256_KEY));
    String configSha256;
    String configSha256Source;
    if (metaConfigSha != null) {
      configSha256 = metaConfigSha;
      configSha256Source = FluxContracts.SOURCE_ROBOT;
    } else if (nonBlankNonUnknown(explicitConfigSha) != null) {
      configSha256 = explicitConfigSha.trim();
      configSha256Source = FluxContracts.SOURCE_GUESSED;
    } else if (nonBlankNonUnknown(pMeta.get(FluxContracts.CONFIG_SHA256_KEY)) != null) {
      configSha256 = pMeta.get(FluxContracts.CONFIG_SHA256_KEY).trim();
      configSha256Source = FluxContracts.SOURCE_GUESSED;
    } else {
      configSha256 = "unknown";
      configSha256Source = FluxContracts.SOURCE_GUESSED;
    }

    String metaGitSha = nonBlankNonUnknown(rMeta.get("gitSha"));
    String gitSha;
    String gitShaSource;
    if (metaGitSha != null) {
      gitSha = metaGitSha;
      gitShaSource = FluxContracts.SOURCE_ROBOT;
    } else if (nonBlankNonUnknown(explicitGitSha) != null) {
      gitSha = explicitGitSha.trim();
      gitShaSource = FluxContracts.SOURCE_GUESSED;
    } else if (nonBlankNonUnknown(pMeta.get("gitSha")) != null) {
      gitSha = pMeta.get("gitSha").trim();
      gitShaSource = FluxContracts.SOURCE_GUESSED;
    } else {
      gitSha = "unknown";
      gitShaSource = FluxContracts.SOURCE_GUESSED;
    }

    String metaChannel = nonBlank(rMeta.get("configChannel"));
    String metaPreset = nonBlank(rMeta.get("configPreset"));
    String channel = metaChannel;
    String preset = metaPreset;
    String channelSource =
        metaChannel != null ? FluxContracts.SOURCE_ROBOT : FluxContracts.SOURCE_GUESSED;
    String presetSource =
        metaPreset != null ? FluxContracts.SOURCE_ROBOT : FluxContracts.SOURCE_GUESSED;
    if ((channel == null || preset == null) && robot != null) {
      try {
        String activeRaw = robot.readRemoteText("deploy/configs/" + FluxFig.ACTIVE_PROFILE_FILE);
        if (activeRaw != null && !activeRaw.isBlank()) {
          FluxFig.ActiveProfileDirective dir = FluxFig.parseActiveProfileDirective(activeRaw);
          if (channel == null && nonBlank(dir.channel()) != null) {
            channel = dir.channel().trim();
            channelSource = FluxContracts.SOURCE_ROBOT;
          }
          if (preset == null && nonBlank(dir.preset()) != null) {
            preset = dir.preset().trim();
            presetSource = FluxContracts.SOURCE_ROBOT;
          }
        }
      } catch (IOException | RuntimeException ignored) {
      }
    }
    if (channel == null
        || (!"STABLE".equalsIgnoreCase(channel) && !"EXPERIMENTAL".equalsIgnoreCase(channel))) {
      channel = "STABLE";
      channelSource = FluxContracts.SOURCE_GUESSED;
    }
    if (preset == null) {
      preset = "STABLE";
      presetSource = FluxContracts.SOURCE_GUESSED;
    }

    int defaultLoopMs =
        (robot != null && "systemcore-2027".equalsIgnoreCase(robot.controllerPlatform())) ? 5 : 20;
    int parsedRobotLoop = parsePositiveInt(rMeta.get("loopPeriodMs"), -1);
    int loopPeriodMs;
    String loopPeriodMsSource;
    if (parsedRobotLoop > 0) {
      loopPeriodMs = parsedRobotLoop;
      loopPeriodMsSource = FluxContracts.SOURCE_ROBOT;
    } else {
      loopPeriodMs = parsePositiveInt(pMeta.get("loopPeriodMs"), defaultLoopMs);
      loopPeriodMsSource = FluxContracts.SOURCE_GUESSED;
    }

    String batteryId = FluxJson.optionalString(rMeta, "batteryId", "");
    String namedBattery =
        FluxJson.optionalString(rMeta, "namedBattery")
            .or(() -> FluxJson.optionalString(rMeta, "batteryName"))
            .orElse("");
    String bootTimestampIso =
        FluxJson.optionalString(rMeta, "bootTimestampIso")
            .or(() -> FluxJson.optionalString(pMeta, "bootTimestampIso"))
            .orElse("");
    String effectiveVerdict =
        (watchVerdict == null || watchVerdict.isBlank()) ? "NO DATA" : watchVerdict.trim();
    String overallSource =
        !rMeta.isEmpty() ? FluxContracts.SOURCE_ROBOT : FluxContracts.SOURCE_GUESSED;

    RunMeta contract =
        new RunMeta(
            robotId,
            profile,
            configSha256,
            gitSha,
            channel,
            preset,
            loopPeriodMs,
            batteryId,
            namedBattery,
            effectiveVerdict,
            overallSource,
            robotIdSource);
    long effectiveStart =
        windowStartEpochMs > 0L
            ? windowStartEpochMs
            : FluxJson.optionalLong(pMeta, "windowStartEpochMs", 0L);
    long effectiveEnd =
        windowEndEpochMs > 0L
            ? windowEndEpochMs
            : FluxJson.optionalLong(pMeta, "windowEndEpochMs", 0L);
    long effectiveCaptured =
        capturedAtEpochMs > 0L
            ? capturedAtEpochMs
            : FluxJson.optionalLong(pMeta, "capturedAtEpochMs", 0L);
    return new TrayRunMetadata(
        contract,
        runId,
        bootTimestampIso,
        isFmsMatch,
        syncStatus,
        watchAlertCount,
        profileSource,
        configSha256Source,
        gitShaSource,
        channelSource,
        presetSource,
        loopPeriodMsSource,
        effectiveStart,
        effectiveEnd,
        effectiveCaptured);
  }

  /** Atomically writes {@link FluxContracts#TRAY_RUN_META_FILENAME} inside {@code runDir}. */
  public static Path writeTrayRunMeta(Path runDir, TrayRunMetadata metadata) throws IOException {
    Files.createDirectories(runDir);
    Path out = runDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME);
    Path tmp = runDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME + ".tmp");
    try {
      Files.writeString(tmp, metadata.toJson(), StandardCharsets.UTF_8);
      try {
        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
      }
      return out;
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static String nonBlank(String s) {
    return (s == null || s.isBlank()) ? null : s.trim();
  }

  private static String nonBlankNonUnknown(String s) {
    if (s == null || s.isBlank() || RobotFileOps.isUnknownRobotIdentity(s)) {
      return null;
    }
    return s.trim();
  }

  private static int parsePositiveInt(String val, int fallback) {
    if (val == null || val.isBlank()) {
      return fallback;
    }
    try {
      int parsed = (int) Math.round(Double.parseDouble(val.trim()));
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
