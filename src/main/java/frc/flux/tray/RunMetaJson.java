package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.RunMeta;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
      String loopPeriodMsSource) {

    public String toJson() {
      return "{\n"
          + "  \"runId\": "
          + FluxJson.quote(runId)
          + ",\n"
          + "  \"robotId\": "
          + FluxJson.quote(contract.robotId())
          + ",\n"
          + "  \"profile\": "
          + FluxJson.quote(contract.profile())
          + ",\n"
          + "  \""
          + FluxContracts.CONFIG_SHA256_KEY
          + "\": "
          + FluxJson.quote(contract.configSha256())
          + ",\n"
          + "  \"gitSha\": "
          + FluxJson.quote(contract.gitSha())
          + ",\n"
          + "  \"configChannel\": "
          + FluxJson.quote(contract.configChannel())
          + ",\n"
          + "  \"configPreset\": "
          + FluxJson.quote(contract.configPreset())
          + ",\n"
          + "  \"loopPeriodMs\": "
          + contract.loopPeriodMs()
          + ",\n"
          + "  \"batteryId\": "
          + FluxJson.quote(contract.batteryId())
          + ",\n"
          + "  \"namedBattery\": "
          + FluxJson.quote(contract.namedBattery())
          + ",\n"
          + "  \"watchVerdict\": "
          + FluxJson.quote(contract.watchVerdict())
          + ",\n"
          + "  \"watchAlertCount\": "
          + watchAlertCount
          + ",\n"
          + "  \"bootTimestampIso\": "
          + FluxJson.quote(bootTimestampIso != null ? bootTimestampIso : "")
          + ",\n"
          + "  \"isFmsMatch\": "
          + isFmsMatch
          + ",\n"
          + "  \"syncStatus\": "
          + FluxJson.quote(syncStatus)
          + ",\n"
          + "  \"source\": "
          + FluxJson.quote(contract.source())
          + ",\n"
          + "  \"robotIdSource\": "
          + FluxJson.quote(contract.robotIdSource())
          + ",\n"
          + "  \"profileSource\": "
          + FluxJson.quote(profileSource)
          + ",\n"
          + "  \"configSha256Source\": "
          + FluxJson.quote(configSha256Source)
          + ",\n"
          + "  \"gitShaSource\": "
          + FluxJson.quote(gitShaSource)
          + ",\n"
          + "  \"configChannelSource\": "
          + FluxJson.quote(configChannelSource)
          + ",\n"
          + "  \"configPresetSource\": "
          + FluxJson.quote(configPresetSource)
          + ",\n"
          + "  \"loopPeriodMsSource\": "
          + FluxJson.quote(loopPeriodMsSource)
          + "\n}\n";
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
        loopPeriodMsSource);
  }

  /** Writes {@link FluxContracts#TRAY_RUN_META_FILENAME} inside {@code runDir}. */
  public static Path writeTrayRunMeta(Path runDir, TrayRunMetadata metadata) throws IOException {
    Path out = runDir.resolve(FluxContracts.TRAY_RUN_META_FILENAME);
    Files.writeString(out, metadata.toJson(), StandardCharsets.UTF_8);
    return out;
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
