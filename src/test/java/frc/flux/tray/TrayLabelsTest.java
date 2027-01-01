package frc.flux.tray;

import static frc.flux.tray.FluxTrayTest.assertEquals;
import static frc.flux.tray.FluxTrayTest.assertTrue;
import static frc.flux.tray.FluxTrayTest.createTempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Headless contract tests for {@link TrayLabels} and {@code TRAY-UX-11} label catalog export. */
final class TrayLabelsTest {

  private static final Pattern STRING_CONST_RE =
      Pattern.compile("public\\s+static\\s+final\\s+String\\s+([A-Z0-9_]+)\\s*=");

  private TrayLabelsTest() {}

  static void testTrayUx11UiLabelsCatalogAndSingleSource() throws Exception {
    FluxTrayCli.ParsedCommand parsed = FluxTrayCli.parse(new String[] {"--print-ui-labels"});
    assertEquals(
        FluxTrayCli.Verb.PRINT_UI_LABELS, parsed.verb(), "CLI parses --print-ui-labels verb");
    assertTrue(
        FluxTrayCli.usageText().contains("--print-ui-labels"), "CLI usage lists --print-ui-labels");

    // Verify FluxTrayMain dispatch emits exact catalog JSON and stays strictly read-only.
    Path tmp = createTempDir("fluxtray-labels-");
    Path roState = tmp.resolve("readonly-state");
    Path seededState = tmp.resolve("seeded-state");
    AttemptJournal seedJournal =
        new AttemptJournal(
            seededState,
            () -> 1700000000000L,
            null,
            "2027.1.0",
            LocalFileSupport.DEFAULT_WRITER,
            (pid, start) -> false,
            0L,
            0L);
    seedJournal.startAttempt(
        AttemptJournal.AttemptKind.RESTORE_STABLE, "CHASSIS_3", "roborio-2026", "v1", "seed");
    Path attemptJson;
    try (var dirs = Files.list(seedJournal.attemptsRoot())) {
      attemptJson = dirs.findFirst().orElseThrow().resolve("attempt.json");
    }
    String attemptBefore = Files.readString(attemptJson, StandardCharsets.UTF_8);
    assertTrue(attemptBefore.contains("IN_PROGRESS"), "Seeded attempt starts IN_PROGRESS");
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream origOut = System.out;
    int exitCode;
    int seededExit;
    try {
      System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
      exitCode =
          FluxTrayMain.execute(
              new String[] {"--print-ui-labels", "--state-dir", roState.toString()},
              () -> 1700000000000L);
      seededExit =
          FluxTrayMain.execute(
              new String[] {"--print-ui-labels", "--state-dir", seededState.toString()},
              () -> 1700000001000L);
    } finally {
      System.setOut(origOut);
    }
    assertEquals(0, exitCode, "FluxTrayMain --print-ui-labels exits 0");
    assertEquals(0, seededExit, "FluxTrayMain --print-ui-labels exits 0 with seeded state");
    assertTrue(!Files.exists(roState), "--print-ui-labels must not create or touch state dir");
    assertEquals(
        attemptBefore,
        Files.readString(attemptJson, StandardCharsets.UTF_8),
        "--print-ui-labels must not reconcile leftover IN_PROGRESS attempts");

    String json = TrayLabels.toCatalogJson();
    assertEquals(
        json + json,
        captured.toString(StandardCharsets.UTF_8),
        "FluxTrayMain stdout matches TrayLabels.toCatalogJson()");
    assertTrue(json.startsWith("{\n") && json.endsWith("}\n"), "Catalog is JSON object");
    assertTrue(json.contains("  \"schemaVersion\": 1,\n"), "Literal schemaVersion 1 present");
    assertTrue(
        json.contains("  \"version\": \"" + ReleaseVersionHelper.detectCurrentVersion() + "\",\n"),
        "Catalog includes version");
    assertTrue(
        json.contains("  \"authoritativeUpdateRepo\": \"FRC-Flux-Robotics/FluxTray\",\n"),
        "Catalog includes literal authoritative update repo");
    assertTrue(
        json.contains("  \"unverifiedPrefix\": \"Installed, not verified\",\n"),
        "Catalog includes literal unverified prefix");
    assertTrue(
        json.contains("  \"laptopCheckLauncher\": \"check-laptop.cmd\",\n"),
        "Catalog includes literal laptop check launcher");
    assertTrue(
        json.contains("  \"driveEntryLauncher\": \"Start-Practice.cmd\",\n"),
        "Catalog includes literal Drive entry launcher");
    assertTrue(
        json.contains("  \"presetPracticeSuffix\": \"[Practice]\",\n"),
        "Catalog includes literal preset practice suffix");
    assertTrue(
        json.contains("      \"id\": \"READY\",\n")
            && json.contains("      \"label\": \"Connected · Disabled\",\n")
            && json.contains(
                "      \"guidance\": \"Connected and Disabled. Driver Station and crew checks"
                    + " govern enabling.\"\n")
            && !"Ready".equalsIgnoreCase(TrayController.TrayStatus.READY.label()),
        "TRAY-UX-03 status wording preserved (never Ready)");

    String topLevel = extractArrayBlock(json, "topLevel");
    String codeMenu = extractArrayBlock(json, "codeMenu");
    String rollbackMenu = extractArrayBlock(json, "rollbackMenu");
    String configMenu = extractArrayBlock(json, "configMenu");
    String overlaysMenu = extractArrayBlock(json, "overlaysMenu");
    String tabs = extractArrayBlock(json, "tabs");
    String updateSections = extractArrayBlock(json, "updateSections");
    assertTrue(
        topLevel.contains("\"Config\"")
            && topLevel.contains("\"Code (Advanced)\"")
            && topLevel.contains("\"Restore Stable Code and Settings...\"")
            && !topLevel.contains("\"Restore STABLE...\""),
        "Required top-level menu labels scoped correctly");
    assertTrue(
        codeMenu.contains("\"Restore STABLE...\"")
            && codeMenu.contains("\"Rollback\"")
            && !codeMenu.contains("\"Refresh Slots\""),
        "Required codeMenu labels scoped correctly (nested Rollback kept separate)");
    assertTrue(rollbackMenu.contains("\"Refresh Slots\""), "rollbackMenu holds Refresh Slots");
    assertTrue(
        configMenu.contains("\"Reset Settings to STABLE (keeps code, ~30-60 s)...\"")
            && configMenu.contains("\"Overlays\"")
            && !configMenu.contains("\"Refresh Overlays\""),
        "Required configMenu labels scoped correctly (nested Overlays kept separate)");
    assertTrue(
        overlaysMenu.contains("\"Refresh Overlays\""), "overlaysMenu holds Refresh Overlays");
    assertTrue(
        updateSections.contains("\"This laptop — FluxTray app\"")
            && updateSections.contains("\"Robot code — Drive & packages\""),
        "Required update-section labels scoped correctly");
    assertTrue(!json.contains("Switch Config"), "Catalog must not contain stale Switch Config");

    // Verify no duplicate entries within any catalog array.
    assertNoDuplicateStrings(topLevel, "trayMenu.topLevel");
    assertNoDuplicateStrings(codeMenu, "trayMenu.codeMenu");
    assertNoDuplicateStrings(rollbackMenu, "trayMenu.rollbackMenu");
    assertNoDuplicateStrings(configMenu, "trayMenu.configMenu");
    assertNoDuplicateStrings(overlaysMenu, "trayMenu.overlaysMenu");
    assertNoDuplicateStrings(tabs, "robotWindow.tabs");
    assertNoDuplicateStrings(updateSections, "robotWindow.updateSections");
    assertNoDuplicateStrings(extractArrayBlock(json, "buttons"), "robotWindow.buttons");
    assertNoDuplicateStrings(extractArrayBlock(json, "titles"), "dialogs.titles");

    // Verify every TrayLabels String constant is referenced by production UI/domain callers.
    Path traySrc = Path.of("src/main/java/frc/flux/tray");
    String labelsSrc = Files.readString(traySrc.resolve("TrayLabels.java"), StandardCharsets.UTF_8);
    StringBuilder callers = new StringBuilder();
    for (String file :
        List.of(
            "TrayUi.java",
            "RobotStatusWindow.java",
            "RobotSetupDialog.java",
            "TrayController.java",
            "ConfigSwitcher.java",
            "RobotSetupStateStore.java")) {
      callers.append(Files.readString(traySrc.resolve(file), StandardCharsets.UTF_8)).append('\n');
    }
    String allCallers = callers.toString();
    Matcher constMatcher = STRING_CONST_RE.matcher(labelsSrc);
    int constCount = 0;
    while (constMatcher.find()) {
      String name = constMatcher.group(1);
      constCount++;
      assertTrue(
          allCallers.contains("TrayLabels." + name),
          "TrayLabels." + name + " must be referenced by a production caller");
    }
    assertTrue(constCount >= 50, "Expected >= 50 TrayLabels constants, found " + constCount);

    // Verify all 4 cancellationExplanation states and installed Code (Advanced) submenu label.
    String cancelStill = RobotSetupStateStore.cancellationExplanation(false, true);
    assertTrue(
        cancelStill.contains("Code (Advanced) -> Pause Update Checking")
            && cancelStill.contains("STILL PAUSED")
            && !cancelStill.contains("'Code -> "),
        "Cancellation note uses installed Code (Advanced) label: " + cancelStill);
    String cancelAlready = RobotSetupStateStore.cancellationExplanation(true, true);
    assertTrue(
        cancelAlready.contains("already paused") && !cancelAlready.contains("'Code -> "),
        "Already-paused cancellation note: " + cancelAlready);
    String cancelResumedNew = RobotSetupStateStore.cancellationExplanation(false, false);
    String cancelResumedOld = RobotSetupStateStore.cancellationExplanation(true, false);
    assertTrue(
        cancelResumedNew.contains("resumed") && cancelResumedOld.contains("resumed"),
        "Resumed cancellation notes");

    // Preset formatter matches the starter quick-card/runbook display labels.
    Path crawl =
        Files.writeString(
            tmp.resolve("01_crawl_1p5mps.csv"),
            "key,value\nmaxLinearSpeedMps,1.5\njoystickSensitivity,0.65\n",
            StandardCharsets.UTF_8);
    Path normal =
        Files.writeString(
            tmp.resolve("02_normal_3p5mps.csv"),
            "key,value\nmaxLinearSpeedMps,3.5\njoystickSensitivity,0.80\n",
            StandardCharsets.UTF_8);
    assertEquals(
        "Crawl — max 1.5 m/s (~1.0 m/s full stick) [Practice]",
        ConfigSwitcher.inspectPresetFile("01_crawl_1p5mps", crawl).displayName(),
        "Crawl preset display label");
    assertEquals(
        "Normal — max 3.5 m/s (~2.8 m/s full stick) [Practice]",
        ConfigSwitcher.inspectPresetFile("02_normal_3p5mps", normal).displayName(),
        "Normal preset display label");
  }

  private static String extractArrayBlock(String json, String key) {
    String prefix = "    \"" + key + "\": [\n";
    int idx = json.indexOf(prefix);
    assertTrue(idx >= 0, "Missing array key: " + key);
    int end = json.indexOf("\n    ]", idx + prefix.length());
    assertTrue(end > idx, "Unterminated array key: " + key);
    return json.substring(idx, end + 6);
  }

  private static void assertNoDuplicateStrings(String block, String name) {
    Matcher m = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(block);
    Set<String> seen = new HashSet<>();
    boolean first = true;
    while (m.find()) {
      if (first) {
        first = false;
        continue;
      }
      String val = m.group(1);
      assertTrue(seen.add(val), "Duplicate label in " + name + ": " + val);
    }
  }
}
