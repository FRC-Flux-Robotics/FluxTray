package frc.flux.tray;

import frc.lib.fluxfig.FluxJson;
import java.util.List;
import java.util.Locale;

/**
 * Single source of truth for released {@code FluxTray} UI menu, window, dialog, and status labels
 * ({@code TRAY-UX-11}, {@code TRAY-UX-03}).
 *
 * <p>Strictly headless (zero AWT/Swing imports). Exported via {@code --print-ui-labels} so printed
 * quick cards and runbook checks read exact labels from the packaged {@code FluxTray.jar}.
 */
public final class TrayLabels {

  public static final int CATALOG_SCHEMA_VERSION = 1;

  public static final String MENU_ROOT_TITLE = "FLUX 10413 Tray";
  public static final String ITEM_GET_READY = "Get Ready...";
  public static final String ITEM_OPEN_ROBOT_WINDOW = "Open Robot Window";
  public static final String ITEM_REVIEW_STAGED_UPDATE = "Review & Apply Staged Update...";
  public static final String ITEM_PULL_LOGS_NOW = "Pull Logs Now";
  public static final String ITEM_SYNC_PENDING_FMS = "Sync Pending FMS Runs";
  public static final String ITEM_REPORT_PROBLEM = "Report a Problem...";
  public static final String ITEM_RESTORE_STABLE_FULL = "Restore Stable Code and Settings...";
  public static final String ITEM_CHECK_ROBOT_STATUS = "Check Robot Status";
  public static final String MENU_CODE = "Code (Advanced)";
  public static final String MENU_CONFIG = "Config";
  public static final String ITEM_OPEN_LOG = "Open Log";
  public static final String ITEM_EXIT = "Exit FluxTray";

  public static final String ITEM_DEPLOY_PACKAGE = "Deploy Package...";
  public static final String ITEM_PULL_ALL_LOGS = "Pull All Logs (Full)";
  public static final String MENU_ROLLBACK = "Rollback";
  public static final String ITEM_REFRESH_SLOTS = "Refresh Slots";
  public static final String ITEM_RESTORE_STABLE_SHORT = "Restore STABLE...";
  public static final String ITEM_INITIALIZE_ROBOT = "Initialize Robot...";
  public static final String ITEM_CHECK_LAPTOP = "Check or Repair Laptop...";
  public static final String ITEM_CHECK_APP_UPDATE = "Check for Laptop Update...";
  public static final String ITEM_PAUSE_UPDATES = "Pause Update Checking";
  public static final String ITEM_SUPERVISED_AUTO_APPLY = "Supervised Auto-Apply (Practice Only)";

  public static final String ITEM_RESET_SETTINGS_STABLE =
      "Reset Settings to STABLE (keeps code, ~30-60 s)...";
  public static final String MENU_OVERLAYS = "Overlays";
  public static final String ITEM_REFRESH_OVERLAYS = "Refresh Overlays";
  public static final String ITEM_PUSH_CONFIG_FOLDER = "Push Config Folder...";
  public static final String ITEM_LIVE_TUNING = "Live Tuning (EXPERIMENTAL)";
  public static final String ITEM_SAVE_LIVE_TUNING = "Save Live Tuning...";
  public static final String ITEM_REFRESH_PRESETS = "Refresh Presets";

  public static final String WINDOW_ROBOT_TITLE = "FLUX 10413 — Robot";
  public static final String TAB_RUNS = "Runs & Receipts";
  public static final String TAB_DRIVING_SETTINGS = "Driving Settings";
  public static final String TAB_UPDATES = "Updates";
  public static final String TAB_HELP = "Help & Attempts";
  public static final String SECTION_UPDATES_LAPTOP = "This laptop — FluxTray app";
  public static final String SECTION_UPDATES_ROBOT = "Robot code — Drive & packages";

  public static final String BTN_CHECK_MIC = "Check Mic Level";
  public static final String BTN_OPEN_ARCHIVE = "Open Archive";
  public static final String BTN_ATTACH_NOTE = "Attach Note...";
  public static final String BTN_LINK_VIDEO = "Link Phone Video...";
  public static final String BTN_RETRY_MISSING = "Retry Missing Files";
  public static final String BTN_CONFIRM_MENTOR = "Confirm Mentor Received...";
  public static final String BTN_DISMISS_ALERT = "Dismiss Alert";
  public static final String BTN_DISMISS_ALERTS = "Dismiss Alerts";
  public static final String BTN_RESET_SETTINGS_STABLE = "Reset Settings to STABLE (keeps code)...";
  public static final String BTN_CHECK_NOW = "Check Now";
  public static final String BTN_DOWNLOAD_STAGE = "Download & Stage";
  public static final String BTN_INSTALL_RESTART = "Install & Restart...";
  public static final String BTN_RECOVER_BACKUP = "Recover Previous Version...";
  public static final String BTN_CHECK_DRIVE_NOW = "Check Drive Now";
  public static final String BTN_DISMISS_STAGED = "Dismiss Staged";
  public static final String BTN_OPEN_ATTEMPTS = "Open Attempts Folder";
  public static final String BTN_REFRESH = "Refresh";
  public static final String BTN_RESTORE_FOOTER = "Restore stable code and settings";

  public static final String DIALOG_RESTORE_FULL_TITLE = "Full Restore — Code and Settings?";
  public static final String DIALOG_RESET_SETTINGS_TITLE = "Reset Driving Settings Only?";
  public static final String DIALOG_SWITCH_PRESET_TITLE = "Switch Driving Preset?";
  public static final String DIALOG_REPORT_PROBLEM_TITLE = "Report a Problem";
  public static final String DIALOG_SETUP_TITLE = "FLUX 10413 — Initialize Robot";
  public static final String BTN_UPDATE_PREVIEW = "Update Preview";
  public static final String BTN_QUEUE_FOR_MENTOR = "Queue for Mentor";
  public static final String BTN_SAVE_USB_ZIP = "Save to USB ZIP...";
  public static final String BTN_APPLY_NOW = "Apply Now";
  public static final String BTN_DISMISS = "Dismiss";
  public static final String BTN_CANCEL = "Cancel";
  public static final String BTN_CLOSE = "Close";
  public static final String BTN_CHECK_TARGET = "Check Target";
  public static final String BTN_RUN_GUIDED_SETUP = "Run Guided Setup";
  public static final String BTN_OPEN_SSH_CONSOLE = "Open SSH Password Console (Mentor)...";
  public static final String BTN_REFRESH_SAVED = "Refresh Saved Progress";
  public static final String BTN_START_FRESH = "Start Fresh";
  public static final String BTN_RUN_GET_READY = "Run Get Ready";
  public static final String BTN_CANCEL_CLOSE = "Cancel / Close";
  public static final String BTN_DONE_CLOSE = "Done / Close";

  public static final String STATUS_READY = "Connected · Disabled";
  public static final String STATUS_ENABLED = "Enabled (Locked)";
  public static final String STATUS_FMS = "Field-Connected (FMS)";
  public static final String STATUS_STALE = "Stale Contact";
  public static final String STATUS_SYNCING = "Saving / Transferring";
  public static final String STATUS_DISCONNECTED = "Disconnected";

  public static final String GUIDANCE_READY =
      "Connected and Disabled. Driver Station and crew checks govern enabling.";
  public static final String GUIDANCE_ENABLED =
      "Robot is Enabled. File transfers and updates are locked.";
  public static final String GUIDANCE_FMS =
      "Attached to FMS. Robot transfers are locked; laptop logs capture locally for pit sync.";
  public static final String GUIDANCE_STALE =
      "Robot telemetry is stale. Wait for fresh contact before relying on status or transferring"
          + " files.";
  public static final String GUIDANCE_SYNCING =
      "Saving logs or updating robot. Wait until finished.";
  public static final String GUIDANCE_DISCONNECTED =
      "Not connected to robot. Connect over radio or USB.";

  public static final String PRESET_PRACTICE_SUFFIX = "[Practice]";

  private TrayLabels() {}

  /** Returns the deterministic JSON catalog of all released UI labels for doc generation/audits. */
  public static String toCatalogJson() {
    StringBuilder sb = new StringBuilder(3072);
    sb.append("{\n");
    sb.append("  \"schemaVersion\": ").append(CATALOG_SCHEMA_VERSION).append(",\n");
    kv(sb, "version", ReleaseVersionHelper.detectCurrentVersion(), true, "  ");
    kv(sb, "authoritativeUpdateRepo", GitHubReleaseUpdater.DEFAULT_REPO, true, "  ");
    kv(sb, "unverifiedPrefix", PostRestartVerifier.UNVERIFIED_PREFIX, true, "  ");
    kv(sb, "laptopCheckLauncher", TrayBootstrapConsole.LAPTOP_CHECK_LAUNCHER_NAME, true, "  ");
    kv(sb, "driveEntryLauncher", TrayBootstrapConsole.DRIVE_ENTRY_LAUNCHER_NAME, true, "  ");
    kv(sb, "presetPracticeSuffix", PRESET_PRACTICE_SUFFIX, true, "  ");

    sb.append("  \"statuses\": [\n");
    statusEntry(sb, TrayController.TrayStatus.READY, "Green", GUIDANCE_READY, true);
    statusEntry(sb, TrayController.TrayStatus.ENABLED, "Red", GUIDANCE_ENABLED, true);
    statusEntry(sb, TrayController.TrayStatus.FMS_CONNECTED, "Red", GUIDANCE_FMS, true);
    statusEntry(sb, TrayController.TrayStatus.STALE, "Amber", GUIDANCE_STALE, true);
    statusEntry(sb, TrayController.TrayStatus.SYNCING, "Yellow", GUIDANCE_SYNCING, true);
    statusEntry(sb, TrayController.TrayStatus.DISCONNECTED, "Gray", GUIDANCE_DISCONNECTED, false);
    sb.append("  ],\n");

    sb.append("  \"trayMenu\": {\n");
    kv(sb, "title", MENU_ROOT_TITLE, true, "    ");
    strList(
        sb,
        "topLevel",
        List.of(
            ITEM_GET_READY,
            ITEM_OPEN_ROBOT_WINDOW,
            ITEM_REVIEW_STAGED_UPDATE,
            ITEM_PULL_LOGS_NOW,
            ITEM_SYNC_PENDING_FMS,
            ITEM_REPORT_PROBLEM,
            ITEM_RESTORE_STABLE_FULL,
            ITEM_CHECK_ROBOT_STATUS,
            MENU_CODE,
            MENU_CONFIG,
            ITEM_OPEN_LOG,
            ITEM_EXIT),
        true);
    kv(sb, "codeMenuTitle", MENU_CODE, true, "    ");
    strList(
        sb,
        "codeMenu",
        List.of(
            ITEM_DEPLOY_PACKAGE,
            ITEM_PULL_ALL_LOGS,
            MENU_ROLLBACK,
            ITEM_RESTORE_STABLE_SHORT,
            ITEM_INITIALIZE_ROBOT,
            ITEM_CHECK_LAPTOP,
            ITEM_CHECK_APP_UPDATE,
            ITEM_PAUSE_UPDATES,
            ITEM_SUPERVISED_AUTO_APPLY),
        true);
    strList(sb, "rollbackMenu", List.of(ITEM_REFRESH_SLOTS), true);
    kv(sb, "configMenuTitle", MENU_CONFIG, true, "    ");
    strList(
        sb,
        "configMenu",
        List.of(
            ITEM_RESET_SETTINGS_STABLE,
            MENU_OVERLAYS,
            ITEM_PUSH_CONFIG_FOLDER,
            ITEM_LIVE_TUNING,
            ITEM_SAVE_LIVE_TUNING,
            ITEM_REFRESH_PRESETS),
        true);
    strList(sb, "overlaysMenu", List.of(ITEM_REFRESH_OVERLAYS), false);
    sb.append("  },\n");

    sb.append("  \"robotWindow\": {\n");
    kv(sb, "title", WINDOW_ROBOT_TITLE, true, "    ");
    strList(sb, "tabs", List.of(TAB_RUNS, TAB_DRIVING_SETTINGS, TAB_UPDATES, TAB_HELP), true);
    strList(sb, "updateSections", List.of(SECTION_UPDATES_LAPTOP, SECTION_UPDATES_ROBOT), true);
    strList(
        sb,
        "buttons",
        List.of(
            BTN_CHECK_MIC,
            ITEM_INITIALIZE_ROBOT,
            BTN_OPEN_ARCHIVE,
            BTN_ATTACH_NOTE,
            BTN_LINK_VIDEO,
            BTN_RETRY_MISSING,
            BTN_CONFIRM_MENTOR,
            BTN_DISMISS_ALERT,
            BTN_RESET_SETTINGS_STABLE,
            BTN_CHECK_NOW,
            BTN_DOWNLOAD_STAGE,
            BTN_INSTALL_RESTART,
            BTN_RECOVER_BACKUP,
            BTN_CHECK_DRIVE_NOW,
            ITEM_REVIEW_STAGED_UPDATE,
            BTN_DISMISS_STAGED,
            ITEM_CHECK_LAPTOP,
            BTN_DISMISS_ALERTS,
            BTN_OPEN_ATTEMPTS,
            ITEM_OPEN_LOG,
            BTN_REFRESH,
            ITEM_PULL_LOGS_NOW,
            ITEM_REPORT_PROBLEM,
            BTN_RESTORE_FOOTER),
        false);
    sb.append("  },\n");

    sb.append("  \"dialogs\": {\n");
    strList(
        sb,
        "titles",
        List.of(
            DIALOG_RESTORE_FULL_TITLE,
            DIALOG_RESET_SETTINGS_TITLE,
            DIALOG_SWITCH_PRESET_TITLE,
            DIALOG_REPORT_PROBLEM_TITLE,
            DIALOG_SETUP_TITLE),
        true);
    strList(
        sb,
        "buttons",
        List.of(
            BTN_UPDATE_PREVIEW,
            BTN_QUEUE_FOR_MENTOR,
            BTN_SAVE_USB_ZIP,
            BTN_APPLY_NOW,
            BTN_DISMISS,
            BTN_CANCEL,
            BTN_CLOSE,
            BTN_CHECK_TARGET,
            BTN_RUN_GUIDED_SETUP,
            BTN_OPEN_SSH_CONSOLE,
            BTN_REFRESH_SAVED,
            BTN_START_FRESH,
            BTN_RUN_GET_READY,
            BTN_CANCEL_CLOSE,
            BTN_DONE_CLOSE),
        false);
    sb.append("  }\n");
    sb.append("}\n");
    return sb.toString();
  }

  private static void statusEntry(
      StringBuilder sb,
      TrayController.TrayStatus status,
      String colorName,
      String guidance,
      boolean comma) {
    sb.append("    {\n");
    kv(sb, "id", status.name(), true, "      ");
    kv(sb, "color", colorName, true, "      ");
    kv(sb, "hex", String.format(Locale.ROOT, "#%06X", status.rgb() & 0xFFFFFF), true, "      ");
    kv(sb, "label", status.label(), true, "      ");
    kv(sb, "guidance", guidance, false, "      ");
    sb.append(comma ? "    },\n" : "    }\n");
  }

  private static void kv(StringBuilder sb, String key, String value, boolean comma, String indent) {
    sb.append(indent)
        .append('"')
        .append(key)
        .append("\": \"")
        .append(FluxJson.escape(value != null ? value : ""))
        .append(comma ? "\",\n" : "\"\n");
  }

  private static void strList(StringBuilder sb, String key, List<String> items, boolean comma) {
    sb.append("    \"").append(key).append("\": [\n");
    for (int i = 0; i < items.size(); i++) {
      sb.append("      \"")
          .append(FluxJson.escape(items.get(i)))
          .append(i + 1 < items.size() ? "\",\n" : "\"\n");
    }
    sb.append(comma ? "    ],\n" : "    ]\n");
  }
}
