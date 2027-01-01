package frc.flux.tray;

import frc.flux.tray.RobotFileOps.RemoteLogEntry;
import frc.flux.tray.RobotFileOps.RobotDiagnostics;
import frc.lib.fluxfig.FluxContracts;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure POSIX probe-script builders and output parsers for remote log discovery ({@code ~/logs},
 * {@code /U}, {@code /U/logs}, {@code /media/sda1} canonicalized deduplication) and controller
 * storage/process diagnostics.
 */
final class RemoteDiagnosticsParser {

  private RemoteDiagnosticsParser() {}

  static String buildLogProbeScript(String homeDir) {
    String runMetaName = FluxContracts.RUN_META_FILENAME;
    String homeLogs = RobotFileOps.shQuote(homeDir + "/logs");
    return "probe_err=0; seen_roots='|'; "
        + "if [ -e "
        + homeLogs
        + " ] && [ ! -d "
        + homeLogs
        + " ]; then printf 'PROBE_ERR|NOT_DIR|%s\\n' "
        + homeLogs
        + "; probe_err=1; fi; "
        + "for root in "
        + homeLogs
        + " /U/logs /U /media/sda1; do "
        + "  [ -d \"$root\" ] || continue; "
        + "  canon=$(readlink -f \"$root\" 2>/dev/null || printf '%s' \"$root\"); "
        + "  case \"$seen_roots\" in *\"|$canon|\"*) continue ;; esac; "
        + "  seen_roots=\"${seen_roots}${canon}|\"; "
        + "  if [ ! -r \"$canon\" ] || [ ! -x \"$canon\" ]; then "
        + "    printf 'PROBE_ERR|UNREADABLE|%s\\n' \"$root\"; probe_err=1; continue; "
        + "  fi; "
        + "  found=$(find -L \"$canon\" -maxdepth 3 -type f "
        + "    \\( -name '*.wpilog' -o -name '*.hoot' -o -name "
        + RobotFileOps.shQuote(runMetaName)
        + " -o -name 'FRC_UserProgram*' -o -name '*.jpg' -o -name '*.png' \\) 2>/dev/null); "
        + "  frc=$?; "
        + "  if [ \"$frc\" -ne 0 ]; then "
        + "    printf 'PROBE_ERR|FIND_FAILED|%s|%d\\n' \"$root\" \"$frc\"; probe_err=1; "
        + "  fi; "
        + "  [ -n \"$found\" ] || continue; "
        + "  printf '%s\\n' \"$found\" | while IFS= read -r f; do "
        + "      [ -n \"$f\" ] || continue; "
        + "      cf=$(readlink -f \"$f\" 2>/dev/null || printf '%s' \"$f\"); "
        + "      meta=$(stat -c '%s|%Y' \"$cf\" 2>/dev/null"
        + " || ls -ln \"$cf\" 2>/dev/null | awk '{print $5\"|0\"}'); "
        + "      printf '%s|%s|%s|%s\\n' \"$root\" \"$canon\" \"$cf\" \"$meta\"; "
        + "    done; "
        + "done; "
        + "if [ -f "
        + RobotFileOps.shQuote(homeDir + "/FRC_UserProgram.log")
        + " ]; then "
        + "  f="
        + RobotFileOps.shQuote(homeDir + "/FRC_UserProgram.log")
        + "; "
        + "  cf=$(readlink -f \"$f\" 2>/dev/null || printf '%s' \"$f\"); "
        + "  meta=$(stat -c '%s|%Y' \"$cf\" 2>/dev/null"
        + " || ls -ln \"$cf\" 2>/dev/null | awk '{print $5\"|0\"}'); "
        + "  printf '%s|%s|%s|%s\\n' "
        + RobotFileOps.shQuote(homeDir)
        + " "
        + RobotFileOps.shQuote(homeDir)
        + " \"$cf\" \"$meta\"; "
        + "fi; "
        + "exit \"$probe_err\"";
  }

  static List<RemoteLogEntry> parseLogProbeOutput(String out) {
    Map<String, RemoteLogEntry> dedupByCanonPath = new LinkedHashMap<>();
    Map<String, RemoteLogEntry> dedupByRelKey = new LinkedHashMap<>();
    for (String line : out.split("\\R")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("PROBE_ERR|")) {
        continue;
      }
      String[] parts = trimmed.split("\\|", -1);
      if (parts.length < 4) {
        continue;
      }
      String root;
      String canonRoot;
      String fullPath;
      long size;
      long mtime;
      if (parts.length >= 5) {
        root = parts[0];
        canonRoot = parts[1];
        fullPath = parts[2];
        size = parseLongSafe(parts[3], 0L);
        mtime = parseLongSafe(parts[4], 0L);
      } else {
        root = parts[0];
        canonRoot = parts[0];
        fullPath = parts[1];
        size = parseLongSafe(parts[2], 0L);
        mtime = parseLongSafe(parts[3], 0L);
      }
      if (dedupByCanonPath.containsKey(fullPath)) {
        continue;
      }
      String rel;
      if (fullPath.startsWith(canonRoot + "/")) {
        rel = fullPath.substring(canonRoot.length() + 1);
      } else if (fullPath.startsWith(root + "/")) {
        rel = fullPath.substring(root.length() + 1);
      } else {
        rel = Path.of(fullPath).getFileName().toString();
      }
      if ("/U".equals(root) || root.startsWith("/U/")) {
        rel = "usb_U/" + rel;
      } else if ("/media/sda1".equals(root) || root.startsWith("/media/sda1/")) {
        rel = "usb_sda1/" + rel;
      }
      RemoteLogEntry entry = new RemoteLogEntry(fullPath, rel, size, mtime);
      dedupByCanonPath.put(fullPath, entry);
      dedupByRelKey.putIfAbsent(rel, entry);
    }
    return new ArrayList<>(dedupByRelKey.values());
  }

  static String buildDiagnosticsScript(String homeDir) {
    String homeLogs = RobotFileOps.shQuote(homeDir + "/logs");
    String dfParseAwk =
        "awk 'NR==1{next} NF==1{dev=$1; next} "
            + "{if(dev==\"\"){dev=$1}; avail=int($(NF-2)/1024); tot=int($(NF-4)/1024); "
            + "printf \"%s|%d|%d\\n\", dev, avail, tot; exit}'";
    return "hinfo=$(df -k "
        + RobotFileOps.shQuote(homeDir)
        + " 2>/dev/null | "
        + dfParseAwk
        + "); "
        + "hdev=${hinfo%%|*}; "
        + "hrest=${hinfo#*|}; "
        + "[ -n \"$hinfo\" ] && printf 'INT=%s\\n' \"$hrest\"; "
        + "usb='0|-1|-1'; "
        + "for u in /U /media/sda1; do "
        + "  [ -d \"$u\" ] || continue; "
        + "  uinfo=$(df -k \"$u\" 2>/dev/null | "
        + dfParseAwk
        + "); "
        + "  udev=${uinfo%%|*}; urest=${uinfo#*|}; "
        + "  if [ -n \"$udev\" ] && [ \"$udev\" != \"$hdev\" ]; then "
        + "    usb=\"1|${urest}\"; "
        + "    break; "
        + "  fi; "
        + "done; "
        + "printf 'USB=%s\\n' \"$usb\"; "
        + "w=$(find -L "
        + homeLogs
        + " /U/logs /media/sda1 -maxdepth 3 -type f -name '*.wpilog' -exec ls -ln {} +"
        + " 2>/dev/null | awk '{c++; s+=$5} END{printf \"%d|%d\", c+0, s+0}'); "
        + "printf 'WPI=%s\\n' \"${w:-0|0}\"; "
        + "h=$(find -L "
        + homeLogs
        + " /U/logs /media/sda1 -maxdepth 3 -type f -name '*.hoot' -exec ls -ln {} +"
        + " 2>/dev/null | awk '{c++; s+=$5} END{printf \"%d|%d\", c+0, s+0}'); "
        + "printf 'HOOT=%s\\n' \"${h:-0|0}\"; "
        + "jpid=''; "
        + "for _c in /proc/[0-9]*/comm; do [ -r \"$_c\" ] || continue; "
        + "  case \"$(cat \"$_c\" 2>/dev/null)\" in java*) _p=${_c#/proc/}; jpid=${_p%/comm};"
        + " break;; esac; "
        + "done; "
        + "if [ -z \"$jpid\" ]; then "
        + "  jpid=$(ps 2>/dev/null | awk '$4 ~ /(^|\\/)java$/ {print $1; exit}'); "
        + "fi; "
        + "printf 'PID=%s\\n' \"${jpid:--1}\"; "
        + "printf 'UP=%s\\n' \"$(uptime 2>/dev/null || true)\"";
  }

  static RobotDiagnostics parseDiagnosticsOutput(String out) {
    long intFree = -1L;
    long intTotal = -1L;
    boolean usbMounted = false;
    long usbFree = -1L;
    long usbTotal = -1L;
    int wpiCount = 0;
    long wpiBytes = 0L;
    int hootCount = 0;
    long hootBytes = 0L;
    long javaPid = -1L;
    String uptime = "";
    for (String line : out.split("\\R")) {
      if (line.startsWith("INT=")) {
        String[] p = line.substring(4).split("\\|");
        if (p.length >= 2) {
          intFree = parseLongSafe(p[0], -1L);
          intTotal = parseLongSafe(p[1], -1L);
        }
      } else if (line.startsWith("USB=")) {
        String[] p = line.substring(4).split("\\|");
        if (p.length >= 3) {
          usbMounted = "1".equals(p[0]);
          usbFree = parseLongSafe(p[1], -1L);
          usbTotal = parseLongSafe(p[2], -1L);
        }
      } else if (line.startsWith("WPI=")) {
        String[] p = line.substring(4).split("\\|");
        if (p.length >= 2) {
          wpiCount = (int) parseLongSafe(p[0], 0L);
          wpiBytes = parseLongSafe(p[1], 0L);
        }
      } else if (line.startsWith("HOOT=")) {
        String[] p = line.substring(5).split("\\|");
        if (p.length >= 2) {
          hootCount = (int) parseLongSafe(p[0], 0L);
          hootBytes = parseLongSafe(p[1], 0L);
        }
      } else if (line.startsWith("PID=")) {
        javaPid = parseLongSafe(line.substring(4), -1L);
      } else if (line.startsWith("UP=")) {
        uptime = line.substring(3).trim();
      }
    }
    return new RobotDiagnostics(
        intFree,
        intTotal,
        usbMounted,
        usbFree,
        usbTotal,
        wpiCount,
        wpiBytes,
        hootCount,
        hootBytes,
        javaPid,
        uptime);
  }

  static long parseLongSafe(String s, long fallback) {
    if (s == null || s.isBlank()) {
      return fallback;
    }
    try {
      return Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
