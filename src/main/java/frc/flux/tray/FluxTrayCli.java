package frc.flux.tray;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Two-pass position-independent CLI verb and flag parser for {@code FluxTray.jar}.
 *
 * <p>No-argument launch defaults consistently to {@link Verb#TRAY}. Any invocation with arguments
 * must specify exactly one CLI verb anywhere in {@code args}; invocations with 0 verbs, &gt;1
 * verbs, conflicting platform flags, missing flag values, or unknown flags fail closed with {@link
 * CliUsageException} (exit code {@code 2}).
 */
public final class FluxTrayCli {

  public static final int USAGE_EXIT_CODE = 2;

  public enum Verb {
    HELP("--help", ArgKind.NONE),
    TRAY("--tray", ArgKind.NONE),
    PULL_LOGS("--pull-logs", ArgKind.OPTIONAL),
    INSPECT_SNAPSHOT("--inspect-snapshot", ArgKind.REQUIRED),
    DEPLOY("--deploy", ArgKind.REQUIRED),
    PUSH_CONFIGS("--push-configs", ArgKind.REQUIRED),
    SWITCH_STABLE_CONFIG("--switch-stable-config", ArgKind.NONE),
    SWITCH_PRESET("--switch-preset", ArgKind.REQUIRED),
    SWITCH_LIVE_TUNING("--switch-live-tuning", ArgKind.NONE),
    SET_MODE("--set-mode", ArgKind.REQUIRED),
    PROMOTE_TUNING("--promote-tuning", ArgKind.REQUIRED),
    RESTORE_STABLE("--restore-stable", ArgKind.NONE),
    ROLLBACK("--rollback", ArgKind.REQUIRED),
    SYNC_PENDING("--sync-pending", ArgKind.OPTIONAL),
    SELF_TEST("--self-test", ArgKind.NONE),
    ROBOT_STATUS("--robot-status", ArgKind.NONE),
    INSTALL_SSH_KEY("--install-ssh-key", ArgKind.NONE),
    BOOTSTRAP_ROBORIO("--bootstrap-roborio", ArgKind.REQUIRED),
    VERSION("--version", ArgKind.NONE),
    CHECK_UPDATE("--check-update", ArgKind.NONE),
    SELF_UPDATE("--self-update", ArgKind.NONE),
    PRINT_SSH_CAPTURE_CMD("--print-ssh-capture-cmd", ArgKind.NONE),
    PRINT_UI_LABELS("--print-ui-labels", ArgKind.NONE),
    HARDWARE_CLEARANCE("--hardware-clearance", ArgKind.REQUIRED);

    private final String flag;
    private final ArgKind argKind;

    Verb(String flag, ArgKind argKind) {
      this.flag = flag;
      this.argKind = argKind;
    }

    public String flag() {
      return flag;
    }

    ArgKind argKind() {
      return argKind;
    }
  }

  private enum ArgKind {
    NONE,
    OPTIONAL,
    REQUIRED
  }

  private static final Map<String, Verb> VERB_BY_TOKEN = buildVerbMap();

  private static final Set<String> BOOLEAN_FLAGS =
      Set.of(
          "--roborio",
          "--systemcore",
          "--allow-missing-heartbeat",
          "--force",
          "--skip-ssh-key",
          "--identity-only",
          "--allow-serial-replacement",
          "--open-setup",
          "--auto-update",
          "--no-auto-update",
          "--supervised-auto-apply",
          "--quick",
          "--verify",
          "--json",
          "--record-baseline",
          "--mentor-approved",
          "--mentor-commissioning",
          "--cleared",
          "--hold",
          "--get-ready",
          "--init-repair");

  private static final Set<String> VALUE_FLAGS =
      Set.of(
          "--host",
          "--hub",
          "--code-dir",
          "--logs-dir",
          "--ds-logs",
          "--log-file",
          "--state-dir",
          "--dir",
          "--file",
          "--zip",
          "--out",
          "--output",
          "--run-id",
          "--robot",
          "--profile",
          "--config-sha",
          "--mode",
          "--author",
          "--notes",
          "--package",
          "--ssh-key",
          "--update-repo",
          "--attempt-id",
          "--setup-request-id",
          "--expected-serial",
          "--deadline-ms",
          "--result-file",
          "--laptop-id",
          "--serial",
          "--mentor",
          "--reason");

  /** Raised for any CLI syntax, verb-count, or unknown-flag error (maps to exit code 2). */
  public static final class CliUsageException extends IllegalArgumentException {
    public CliUsageException(String message) {
      super(message);
    }
  }

  /** Validated CLI parse output with exactly one verb, optional verb argument, and options. */
  public record ParsedCommand(
      Verb verb, String verbArg, Map<String, String> options, Set<String> flags) {

    public boolean hasFlag(String flag) {
      return flags.contains(flag.toLowerCase(Locale.ROOT));
    }

    public String optionOrNull(String flag) {
      return options.get(flag.toLowerCase(Locale.ROOT));
    }

    public String optionOrDefault(String flag, String defaultValue) {
      String val = optionOrNull(flag);
      return val != null ? val : defaultValue;
    }
  }

  private FluxTrayCli() {}

  private static Map<String, Verb> buildVerbMap() {
    Map<String, Verb> map = new LinkedHashMap<>();
    for (Verb v : Verb.values()) {
      map.put(v.flag(), v);
    }
    map.put("-h", Verb.HELP);
    return Collections.unmodifiableMap(map);
  }

  /**
   * Two-pass position-independent CLI parser: Pass 1 tokenizes verbs (consuming required/optional
   * verb arguments) and options anywhere in {@code args}; Pass 2 validates verb count (strictly 1),
   * required values, and mutually exclusive flags.
   */
  public static ParsedCommand parse(String[] args) {
    if (args == null || args.length == 0) {
      return new ParsedCommand(Verb.TRAY, null, Map.of(), Set.of());
    }

    Verb foundVerb = null;
    String foundVerbArg = null;
    Map<String, String> options = new LinkedHashMap<>();
    Set<String> flags = new LinkedHashSet<>();

    int i = 0;
    while (i < args.length) {
      String token = args[i];
      if (token == null || token.isBlank()) {
        throw new CliUsageException("Empty CLI argument at index " + i);
      }
      String norm = token.toLowerCase(Locale.ROOT);

      Verb verb = VERB_BY_TOKEN.get(norm);
      if (verb != null) {
        if (foundVerb != null) {
          throw new CliUsageException(
              "Multiple CLI verbs specified: " + foundVerb.flag() + " and " + verb.flag());
        }
        foundVerb = verb;
        i++;
        if (verb.argKind() == ArgKind.REQUIRED) {
          if (i >= args.length || isKnownOptionOrVerb(args[i])) {
            throw new CliUsageException("Missing required argument for " + verb.flag());
          }
          foundVerbArg = args[i++];
        } else if (verb.argKind() == ArgKind.OPTIONAL) {
          if (i < args.length && !args[i].startsWith("-")) {
            foundVerbArg = args[i++];
          }
        }
        continue;
      }

      if (BOOLEAN_FLAGS.contains(norm)) {
        flags.add(norm);
        i++;
        continue;
      }

      if (VALUE_FLAGS.contains(norm)) {
        if (i + 1 >= args.length) {
          throw new CliUsageException("Missing value for option " + token);
        }
        options.put(norm, args[i + 1]);
        i += 2;
        continue;
      }

      throw new CliUsageException("Unknown CLI option or argument: " + token);
    }

    if (foundVerb == null) {
      throw new CliUsageException(
          "No CLI verb specified (pass --tray, --pull-logs, --deploy, --restore-stable, etc., or"
              + " --help).");
    }
    if (flags.contains("--roborio") && flags.contains("--systemcore")) {
      throw new CliUsageException("Cannot combine --roborio and --systemcore.");
    }
    if (flags.contains("--auto-update") && flags.contains("--no-auto-update")) {
      throw new CliUsageException("Cannot combine --auto-update and --no-auto-update.");
    }
    if (flags.contains("--quick") && flags.contains("--verify")) {
      throw new CliUsageException("Cannot combine --quick and --verify.");
    }
    if (flags.contains("--get-ready") && flags.contains("--init-repair")) {
      throw new CliUsageException("Cannot combine --get-ready and --init-repair.");
    }
    if (flags.contains("--cleared") && flags.contains("--hold")) {
      throw new CliUsageException("Cannot combine --cleared and --hold.");
    }
    if (flags.contains("--mentor-commissioning") && !flags.contains("--mentor-approved")) {
      throw new CliUsageException(
          "--mentor-commissioning requires --mentor-approved (mentor-only blank controller"
              + " setup).");
    }
    if (flags.contains("--allow-serial-replacement") && !flags.contains("--mentor-approved")) {
      throw new CliUsageException(
          "--allow-serial-replacement requires --mentor-approved (mentor-only controller"
              + " replacement).");
    }

    return new ParsedCommand(
        foundVerb,
        foundVerbArg,
        Collections.unmodifiableMap(options),
        Collections.unmodifiableSet(flags));
  }

  private static boolean isKnownOptionOrVerb(String token) {
    if (token == null) {
      return false;
    }
    String norm = token.toLowerCase(Locale.ROOT);
    return VERB_BY_TOKEN.containsKey(norm)
        || BOOLEAN_FLAGS.contains(norm)
        || VALUE_FLAGS.contains(norm);
  }

  public static String usageText() {
    return """
    FluxTray.jar — FRC Team 10413 (FLUX Robotics) Driver Station Tray Agent & Remote Ops Daemon
    Default Launch (no arguments):
      Starts --tray (color-coded system tray agent: Green=Connected · Disabled, Red=Enabled /
      Field-Connected, Amber=Saving / Stale Contact, Gray=Disconnected) watching Google Drive
      code/ + logs/ with live NT4 lockout, staged confirmation by default (pass
      --supervised-auto-apply only for supervised practice), automatic post-disable log pulls,
      PCM mentor-audio.wav recording, and atomic roboRIO deploy + restart.
      On headless environments without a desktop tray, specify an explicit CLI verb below.

    Usage (verbs and flags may appear in any order; specify exactly one verb):
      java -jar dist/FluxTray.jar --tray [--hub <dir>] [--code-dir <drive/code>] [--logs-dir <drive/logs>] [--ds-logs <dir>] [--state-dir <dir>] [--laptop-id <id>] [--host <ip>] [--robot <id>] [--roborio|--systemcore] [--allow-missing-heartbeat] [--supervised-auto-apply] [--open-setup] [--attempt-id <id>] [--setup-request-id <id>] [--auto-update|--no-auto-update] [--update-repo <owner/repo>] [--log-file <fluxtray.log>]
      java -jar dist/FluxTray.jar --pull-logs [<dir>] [--dir <output-dir>] [--file <filename.zip>] [--out <dir-or-zip-path>] [--run-id <id>] [--robot <name>] [--ds-logs <dir>] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --inspect-snapshot <system-snapshot.txt>
      java -jar dist/FluxTray.jar --deploy <package.fluxpkg.zip> [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat] [--force]
      java -jar dist/FluxTray.jar --push-configs <config-dir> [--profile <id>] [--mode PRODUCTION|TUNING] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --switch-stable-config [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --switch-preset <preset.csv> [--mode PRODUCTION|TUNING] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --switch-live-tuning [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --set-mode <PRODUCTION|TUNING> [--profile <id>] [--config-sha <sha>] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --promote-tuning <config-dir> [--author <name>] [--notes <text>] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --restore-stable [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --rollback <1..5> [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --sync-pending [<FLUX-10413-Hub-dir>] [--hub <dir>] [--logs-dir <dir>] [--state-dir <dir>] [--host <ip>] [--roborio|--systemcore] [--allow-missing-heartbeat]
      java -jar dist/FluxTray.jar --check-update [--update-repo <owner/repo>]
      java -jar dist/FluxTray.jar --self-update [--update-repo <owner/repo>]
      java -jar dist/FluxTray.jar --robot-status [--host <ip>] [--robot <id>] [--package <stable.fluxpkg.zip>] [--quick|--verify] [--record-baseline] [--deadline-ms <ms>] [--result-file <path>] [--json] [--laptop-id <id>] [--attempt-id <id>] [--state-dir <dir>] [--roborio|--systemcore]
      java -jar dist/FluxTray.jar --install-ssh-key [--host <ip>] [--roborio|--systemcore] [--ssh-key <path>] [--state-dir <dir>] [--attempt-id <id>]
      java -jar dist/FluxTray.jar --bootstrap-roborio <ROBOT_ID> [--host <ip>] [--roborio|--systemcore] [--package <stable.fluxpkg.zip> | --identity-only] [--mentor-approved] [--mentor-commissioning] [--allow-serial-replacement] [--expected-serial <hex>] [--laptop-id <id>] [--hub <dir>] [--logs-dir <dir>] [--ds-logs <dir>] [--state-dir <dir>] [--attempt-id <id>] [--ssh-key <path>] [--skip-ssh-key] [--force]
      java -jar dist/FluxTray.jar --hardware-clearance <ROBOT_ID> --serial <hex> (--cleared|--hold) --mentor <name> --reason <text> [--state-dir <dir>]
      java -jar dist/FluxTray.jar --version
      java -jar dist/FluxTray.jar --print-ssh-capture-cmd
      java -jar dist/FluxTray.jar --print-ui-labels
      java -jar dist/FluxTray.jar --self-test
    """;
  }
}
