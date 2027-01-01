package frc.flux.tray;

import frc.flux.tray.DriveWatcher.StagedChange;
import frc.flux.tray.ProblemReportStore.ProblemReport;
import frc.flux.tray.ProblemReportStore.ReportPreview;
import frc.flux.tray.RunReceiptStore.RunReceipt;
import frc.flux.tray.TrayController.LiveStatusSnapshot;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * Single non-focus-stealing Swing <b>Robot</b> window and preview dialogs ({@code M6.4}, {@code
 * TRAY-UX-02}, {@code TRAY-UX-03}, {@code TRAY-UX-04}).
 *
 * <p>Uses {@code setAutoRequestFocus(false)} so opening or updating status never steals driving
 * focus from the FRC Driver Station.
 */
final class RobotStatusWindow {

  private final TrayController controller;
  private final Path logFile;
  private final Runnable onResetSettings;
  private final Runnable onRestoreStable;
  private final Runnable onOpenProblemReport;
  private final Runnable onOpenSetup;
  private final Runnable onCheckLaptop;
  private final JFrame frame;
  private final JLabel statusLabel = new JLabel("Disconnected");
  private final JLabel guidanceLabel = new JLabel("");
  private final JLabel robotLabel = new JLabel("Robot: unknown");
  private final JLabel contactLabel = new JLabel("Last contact: none");
  private final JLabel codeLabel = new JLabel("Running code: unknown");
  private final JLabel presetLabel = new JLabel("Driving settings: Unknown");
  private final JLabel micLabel = new JLabel("Microphone: unknown");
  private final JButton checkMicBtn = new JButton(TrayLabels.BTN_CHECK_MIC);
  private final JLabel phaseLabel = new JLabel("Capture: IDLE");
  private final JPanel progressRow = new JPanel(new BorderLayout(8, 0));
  private final JProgressBar headerProgressBar = new JProgressBar(0, 100);
  private final JLabel headerEtaLabel = new JLabel("");
  private final JLabel nextActionLabel = new JLabel("Next action: connect robot");
  private final JButton openSetupHeaderBtn = new JButton(TrayLabels.ITEM_INITIALIZE_ROBOT);
  private final JLabel journalWarnLabel = new JLabel("");
  private final JTextField runFilterField = new JTextField(32);
  private final DefaultListModel<String> runListModel = new DefaultListModel<>();
  private final JList<String> runList = new JList<>(runListModel);
  private final JTextArea receiptArea = new JTextArea(10, 68);
  private final JTextArea settingsArea = new JTextArea(12, 68);
  private final JTextArea laptopUpdateArea = new JTextArea(10, 68);
  private final JTextArea updatesArea = new JTextArea(10, 68);
  private final JTextArea attemptsArea = new JTextArea(12, 68);
  private final JButton checkLaptopUpdateBtn = new JButton(TrayLabels.BTN_CHECK_NOW);
  private final JButton stageLaptopUpdateBtn = new JButton(TrayLabels.BTN_DOWNLOAD_STAGE);
  private final JButton installLaptopUpdateBtn = new JButton(TrayLabels.BTN_INSTALL_RESTART);
  private final JButton recoverLaptopBackupBtn = new JButton(TrayLabels.BTN_RECOVER_BACKUP);
  private final JButton checkDriveNowBtn = new JButton(TrayLabels.BTN_CHECK_DRIVE_NOW);
  private final JButton applyStagedBtn = new JButton(TrayLabels.ITEM_REVIEW_STAGED_UPDATE);
  private final JButton dismissStagedBtn = new JButton(TrayLabels.BTN_DISMISS_STAGED);
  private final JButton openArchiveBtn = new JButton(TrayLabels.BTN_OPEN_ARCHIVE);
  private final JButton attachNoteBtn = new JButton(TrayLabels.BTN_ATTACH_NOTE);
  private final JButton linkVideoBtn = new JButton(TrayLabels.BTN_LINK_VIDEO);
  private final JButton retryReceiptBtn = new JButton(TrayLabels.BTN_RETRY_MISSING);
  private final JButton confirmMentorBtn = new JButton(TrayLabels.BTN_CONFIRM_MENTOR);
  private final JButton dismissReceiptBtn = new JButton(TrayLabels.BTN_DISMISS_ALERT);
  private final JButton dismissAlertsBtn = new JButton(TrayLabels.BTN_DISMISS_ALERTS);
  private volatile StagedChange currentStaged = null;
  private List<RunReceipt> displayedRuns = List.of();
  private String selectedReceiptId = null;
  private boolean micCheckInFlight = false;
  private boolean updatingRunList = false;
  private Boolean lastSeenMicAvailable = null;
  private MultiMicAudioRecorder.MicLevelResult lastRenderedMicCheck = null;
  private boolean showLastMicCheck = false;

  RobotStatusWindow(
      TrayController controller,
      Path logFile,
      Runnable onResetSettings,
      Runnable onRestoreStable,
      Runnable onOpenProblemReport) {
    this(controller, logFile, onResetSettings, onRestoreStable, onOpenProblemReport, null, null);
  }

  RobotStatusWindow(
      TrayController controller,
      Path logFile,
      Runnable onResetSettings,
      Runnable onRestoreStable,
      Runnable onOpenProblemReport,
      Runnable onOpenSetup,
      Runnable onCheckLaptop) {
    this.controller = controller;
    this.logFile = logFile;
    this.onResetSettings = onResetSettings;
    this.onRestoreStable = onRestoreStable;
    this.onOpenProblemReport = onOpenProblemReport;
    this.onOpenSetup = onOpenSetup;
    this.onCheckLaptop = onCheckLaptop;

    frame = new JFrame(formatWindowTitle(controller.hubDir()));
    frame.setDefaultCloseOperation(WindowConstants.HIDE_ON_CLOSE);
    frame.setAutoRequestFocus(false);
    frame.setLayout(new BorderLayout(8, 8));

    JPanel header = new JPanel(new GridLayout(0, 1, 2, 2));
    header.setBorder(BorderFactory.createEmptyBorder(10, 12, 6, 12));
    statusLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
    journalWarnLabel.setForeground(new Color(0xB9, 0x1C, 0x1C));
    header.add(statusLabel);
    header.add(guidanceLabel);
    header.add(robotLabel);
    header.add(contactLabel);
    header.add(codeLabel);
    header.add(presetLabel);
    JPanel micRow = new JPanel(new BorderLayout(8, 0));
    micRow.add(micLabel, BorderLayout.CENTER);
    checkMicBtn.setFocusable(false);
    checkMicBtn.addActionListener(e -> {
      if (micCheckInFlight) {
        return;
      }
      micCheckInFlight = true;
      checkMicBtn.setEnabled(false);
      micLabel.setText("Microphone: Checking level (speak)...");
      controller.submitHeadsetLevelCheck(res ->
          SwingUtilities.invokeLater(() -> {
            micCheckInFlight = false;
            checkMicBtn.setEnabled(!controller.isDriving());
            micLabel.setText("Microphone: " + res.summary());
          }));
    });
    micRow.add(checkMicBtn, BorderLayout.EAST);
    header.add(micRow);
    header.add(phaseLabel);
    JPanel nextActionRow = new JPanel(new BorderLayout(8, 0));
    nextActionRow.add(nextActionLabel, BorderLayout.CENTER);
    openSetupHeaderBtn.setFocusable(false);
    openSetupHeaderBtn.setVisible(false);
    openSetupHeaderBtn.addActionListener(e -> {
      if (this.onOpenSetup != null) {
        this.onOpenSetup.run();
      }
    });
    nextActionRow.add(openSetupHeaderBtn, BorderLayout.EAST);
    header.add(nextActionRow);
    header.add(journalWarnLabel);

    headerProgressBar.setFocusable(false);
    headerProgressBar.setStringPainted(true);
    progressRow.setBorder(BorderFactory.createEmptyBorder(0, 12, 6, 12));
    progressRow.add(headerProgressBar, BorderLayout.CENTER);
    progressRow.add(headerEtaLabel, BorderLayout.EAST);
    progressRow.setVisible(false);
    JPanel northWrap = new JPanel(new BorderLayout());
    northWrap.add(header, BorderLayout.CENTER);
    northWrap.add(progressRow, BorderLayout.SOUTH);

    configureReadOnly(receiptArea);
    configureReadOnly(settingsArea);
    configureReadOnly(laptopUpdateArea);
    configureReadOnly(updatesArea);
    configureReadOnly(attemptsArea);

    JTabbedPane tabs = new JTabbedPane();
    JPanel receiptsPanel = new JPanel(new BorderLayout(6, 6));
    JPanel filterRow = new JPanel(new BorderLayout(6, 0));
    filterRow.setBorder(BorderFactory.createEmptyBorder(4, 6, 0, 6));
    filterRow.add(new JLabel("Find run (robot, preset, match, note):"), BorderLayout.WEST);
    runFilterField
        .getDocument()
        .addDocumentListener(
            new DocumentListener() {
              @Override
              public void insertUpdate(DocumentEvent e) {
                refreshRunList();
              }

              @Override
              public void removeUpdate(DocumentEvent e) {
                refreshRunList();
              }

              @Override
              public void changedUpdate(DocumentEvent e) {
                refreshRunList();
              }
            });
    filterRow.add(runFilterField, BorderLayout.CENTER);
    receiptsPanel.add(filterRow, BorderLayout.NORTH);

    runList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
    runList.setVisibleRowCount(6);
    runList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    runList.addListSelectionListener(e -> {
      if (!e.getValueIsAdjusting() && !updatingRunList) {
        int idx = runList.getSelectedIndex();
        selectedReceiptId =
            (idx >= 0 && idx < displayedRuns.size()) ? displayedRuns.get(idx).receiptId() : null;
        renderSelectedRun();
      }
    });
    JSplitPane runSplit =
        new JSplitPane(
            JSplitPane.VERTICAL_SPLIT, new JScrollPane(runList), new JScrollPane(receiptArea));
    runSplit.setResizeWeight(0.42);
    receiptsPanel.add(runSplit, BorderLayout.CENTER);

    JPanel receiptBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    openArchiveBtn.setEnabled(false);
    attachNoteBtn.setEnabled(false);
    linkVideoBtn.setEnabled(false);
    retryReceiptBtn.setEnabled(false);
    confirmMentorBtn.setEnabled(false);
    dismissReceiptBtn.setEnabled(false);
    openArchiveBtn.addActionListener(e -> openSelectedArchive());
    attachNoteBtn.addActionListener(e -> promptAttachNote());
    linkVideoBtn.addActionListener(e -> promptLinkVideo());
    retryReceiptBtn.addActionListener(e -> {
      RunReceipt sel = selectedRun();
      if (sel != null) {
        controller.submitRetryMissingForReceipt(sel.receiptId());
      }
    });
    dismissReceiptBtn.addActionListener(e -> {
      RunReceipt sel = selectedRun();
      if (sel != null) {
        controller.receiptStore().acknowledge(sel.receiptId());
        refreshNow(System.currentTimeMillis());
      }
    });
    confirmMentorBtn.addActionListener(e -> promptConfirmMentor());
    receiptBtns.add(openArchiveBtn);
    receiptBtns.add(attachNoteBtn);
    receiptBtns.add(linkVideoBtn);
    receiptBtns.add(retryReceiptBtn);
    receiptBtns.add(confirmMentorBtn);
    receiptBtns.add(dismissReceiptBtn);
    receiptsPanel.add(receiptBtns, BorderLayout.SOUTH);
    tabs.addTab(TrayLabels.TAB_RUNS, receiptsPanel);

    JPanel settingsPanel = new JPanel(new BorderLayout(6, 6));
    settingsPanel.add(new JScrollPane(settingsArea), BorderLayout.CENTER);
    JPanel settingsBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    JButton resetSettingsBtn = new JButton(TrayLabels.BTN_RESET_SETTINGS_STABLE);
    resetSettingsBtn.addActionListener(e -> {
      if (this.onResetSettings != null) {
        this.onResetSettings.run();
      }
    });
    settingsBtns.add(resetSettingsBtn);
    settingsPanel.add(settingsBtns, BorderLayout.SOUTH);
    tabs.addTab(TrayLabels.TAB_DRIVING_SETTINGS, settingsPanel);

    JPanel laptopUpdatePanel = new JPanel(new BorderLayout(4, 4));
    laptopUpdatePanel.setBorder(
        BorderFactory.createTitledBorder(TrayLabels.SECTION_UPDATES_LAPTOP));
    laptopUpdatePanel.add(new JScrollPane(laptopUpdateArea), BorderLayout.CENTER);
    JPanel laptopUpdateBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    stageLaptopUpdateBtn.setEnabled(false);
    installLaptopUpdateBtn.setEnabled(false);
    recoverLaptopBackupBtn.setEnabled(false);
    checkLaptopUpdateBtn.addActionListener(e -> controller.submitCheckLaptopUpdate(true, st -> {}));
    stageLaptopUpdateBtn.addActionListener(e -> controller.submitStageLaptopUpdate(true, st -> {}));
    installLaptopUpdateBtn.addActionListener(e -> confirmInstallLaptopUpdate());
    recoverLaptopBackupBtn.addActionListener(e -> confirmRecoverLaptopBackup());
    laptopUpdateBtns.add(checkLaptopUpdateBtn);
    laptopUpdateBtns.add(stageLaptopUpdateBtn);
    laptopUpdateBtns.add(installLaptopUpdateBtn);
    laptopUpdateBtns.add(recoverLaptopBackupBtn);
    laptopUpdatePanel.add(laptopUpdateBtns, BorderLayout.SOUTH);

    JPanel robotUpdatePanel = new JPanel(new BorderLayout(4, 4));
    robotUpdatePanel.setBorder(BorderFactory.createTitledBorder(TrayLabels.SECTION_UPDATES_ROBOT));
    robotUpdatePanel.add(new JScrollPane(updatesArea), BorderLayout.CENTER);
    JPanel updateBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    checkDriveNowBtn.addActionListener(e -> controller.submitManualDriveCheckNow());
    applyStagedBtn.setEnabled(false);
    dismissStagedBtn.setEnabled(false);
    applyStagedBtn.addActionListener(e -> {
      StagedChange sc = currentStaged;
      if (sc != null) {
        showStagedChangeDialog(
            sc,
            hash -> controller.submitConfirmStagedChange(hash),
            controller::dismissStagedChange);
      }
    });
    dismissStagedBtn.addActionListener(e -> {
      StagedChange sc = currentStaged;
      if (sc != null) {
        controller.dismissStagedChange(sc.contentHash());
      }
    });
    updateBtns.add(checkDriveNowBtn);
    updateBtns.add(applyStagedBtn);
    updateBtns.add(dismissStagedBtn);
    robotUpdatePanel.add(updateBtns, BorderLayout.SOUTH);

    JSplitPane updatesSplit =
        new JSplitPane(JSplitPane.VERTICAL_SPLIT, laptopUpdatePanel, robotUpdatePanel);
    updatesSplit.setResizeWeight(0.54);
    JPanel updatesPanel = new JPanel(new BorderLayout(6, 6));
    updatesPanel.add(updatesSplit, BorderLayout.CENTER);
    tabs.addTab(TrayLabels.TAB_UPDATES, updatesPanel);

    JPanel helpPanel = new JPanel(new BorderLayout(6, 6));
    helpPanel.add(new JScrollPane(attemptsArea), BorderLayout.CENTER);
    JPanel helpBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    JButton openAttemptsBtn = new JButton(TrayLabels.BTN_OPEN_ATTEMPTS);
    openAttemptsBtn.addActionListener(e -> openFolder(controller.attemptJournal().attemptsRoot()));
    JButton openLogBtn = new JButton(TrayLabels.ITEM_OPEN_LOG);
    openLogBtn.addActionListener(e -> TrayDialogs.openLogFile(this.logFile));
    dismissAlertsBtn.setEnabled(false);
    dismissAlertsBtn.addActionListener(e -> {
      controller.dismissUnresolvedAlerts();
      refreshNow(System.currentTimeMillis());
    });
    JButton openSetupBtn = new JButton(TrayLabels.ITEM_INITIALIZE_ROBOT);
    openSetupBtn.setEnabled(this.onOpenSetup != null);
    openSetupBtn.addActionListener(e -> {
      if (this.onOpenSetup != null) {
        this.onOpenSetup.run();
      }
    });
    JButton checkLaptopBtn = new JButton(TrayLabels.ITEM_CHECK_LAPTOP);
    checkLaptopBtn.setEnabled(this.onCheckLaptop != null);
    checkLaptopBtn.addActionListener(e -> {
      if (this.onCheckLaptop != null) {
        this.onCheckLaptop.run();
      }
    });
    helpBtns.add(openSetupBtn);
    helpBtns.add(checkLaptopBtn);
    helpBtns.add(dismissAlertsBtn);
    helpBtns.add(openAttemptsBtn);
    helpBtns.add(openLogBtn);
    helpPanel.add(helpBtns, BorderLayout.SOUTH);
    tabs.addTab(TrayLabels.TAB_HELP, helpPanel);

    JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT));
    JButton refreshBtn = new JButton(TrayLabels.BTN_REFRESH);
    refreshBtn.addActionListener(e -> refreshNow(System.currentTimeMillis()));
    JButton reportBtn = new JButton(TrayLabels.ITEM_REPORT_PROBLEM);
    reportBtn.addActionListener(e -> this.onOpenProblemReport.run());
    JButton pullBtn = new JButton(TrayLabels.ITEM_PULL_LOGS_NOW);
    pullBtn.addActionListener(e -> controller.submitManualPull());
    JButton restoreBtn = new JButton(TrayLabels.BTN_RESTORE_FOOTER);
    restoreBtn.addActionListener(e -> this.onRestoreStable.run());
    footer.add(refreshBtn);
    footer.add(pullBtn);
    footer.add(reportBtn);
    footer.add(restoreBtn);

    frame.add(northWrap, BorderLayout.NORTH);
    frame.add(tabs, BorderLayout.CENTER);
    frame.add(footer, BorderLayout.SOUTH);
    frame.pack();
    frame.setLocationRelativeTo(null);
  }

  void showWindow(long nowMs) {
    refresh(controller.liveStatusSnapshot(nowMs));
    frame.setVisible(true);
  }

  boolean isVisible() {
    return frame.isVisible();
  }

  void refreshNow(long nowMs) {
    if (frame.isVisible()) {
      refresh(controller.liveStatusSnapshot(nowMs));
    }
  }

  void dispose() {
    frame.dispose();
  }

  private void refresh(LiveStatusSnapshot snap) {
    statusLabel.setText(snap.statusHeadline());
    statusLabel.setForeground(new Color(snap.status().rgb()).darker());
    guidanceLabel.setText(snap.statusGuidance());
    robotLabel.setText("Robot: " + snap.robotName() + " (" + snap.host() + ")");
    contactLabel.setText(
        snap.lastContactAgeMs() >= 0L
            ? "Last contact: " + (snap.lastContactAgeMs() / 1_000L) + " s ago"
            : "Last contact: none");
    codeLabel.setText("Running code: " + snap.runningCode());
    presetLabel.setText("Driving settings: " + snap.drivingSettings().formatHeaderLine());
    if (lastSeenMicAvailable != null && lastSeenMicAvailable != snap.micAvailable()) {
      showLastMicCheck = false;
    }
    lastSeenMicAvailable = snap.micAvailable();
    if (snap.lastMicCheck() != null && !snap.lastMicCheck().equals(lastRenderedMicCheck)) {
      lastRenderedMicCheck = snap.lastMicCheck();
      showLastMicCheck = true;
    }
    if (snap.micRecording()) {
      micLabel.setText("Microphone: Recording");
      checkMicBtn.setEnabled(false);
    } else if (micCheckInFlight) {
      micLabel.setText("Microphone: Checking level (speak)...");
      checkMicBtn.setEnabled(false);
    } else if (showLastMicCheck && snap.lastMicCheck() != null) {
      micLabel.setText("Microphone: " + snap.lastMicCheck().summary());
      checkMicBtn.setEnabled(!controller.isDriving());
    } else {
      micLabel.setText("Microphone: " + (snap.micAvailable() ? "Attached (idle)" : "Not detected"));
      checkMicBtn.setEnabled(!controller.isDriving());
    }
    String phaseText = "Capture: " + snap.capturePhase();
    if (snap.debriefRemainingMs() > 0L) {
      phaseText += " (" + ((snap.debriefRemainingMs() + 999L) / 1_000L) + " s debrief left)";
    } else if (!snap.savingDetail().isBlank()) {
      phaseText += " — " + snap.savingDetail();
    }
    phaseLabel.setText(phaseText);
    PhaseProgressTracker.ProgressSnapshot prog = controller.currentProgress();
    boolean showProg = snap.capturePhase() == TrayController.CapturePhase.SAVING && prog != null;
    if (showProg) {
      int pct = prog.overallPercent();
      if (prog.indeterminate() || pct < 0) {
        headerProgressBar.setIndeterminate(true);
        headerProgressBar.setString(prog.formatStepLine());
      } else {
        headerProgressBar.setIndeterminate(false);
        headerProgressBar.setValue(pct);
        headerProgressBar.setString(pct + "% — " + prog.formatStepLine());
      }
      headerEtaLabel.setText(prog.formatTimingLine());
    }
    if (progressRow.isVisible() != showProg) {
      progressRow.setVisible(showProg);
      frame.revalidate();
    }
    nextActionLabel.setText("Next action: " + computeNextAction(snap));
    boolean interruptedSetup =
        snap.setupSession() != null
            && snap.setupSession().status() == RobotSetupStateStore.SessionStatus.INTERRUPTED;
    openSetupHeaderBtn.setVisible(interruptedSetup && onOpenSetup != null);
    AttemptJournal.SaveStatus js = snap.lastJournalSaveStatus();
    journalWarnLabel.setText(js != null && !js.saved() ? js.warning() : "");

    refreshRunList();
    setTextIfChanged(settingsArea, snap.drivingSettings().formatPlainSummary());

    LaptopUpdateStateStore.LaptopUpdateView luv = snap.laptopUpdate();
    boolean driving = controller.isDriving();
    setTextIfChanged(laptopUpdateArea, luv.formatPlainSummary(System.currentTimeMillis()));
    checkLaptopUpdateBtn.setEnabled(luv.canCheckNow(driving));
    stageLaptopUpdateBtn.setEnabled(luv.canStageNow(driving));
    installLaptopUpdateBtn.setEnabled(luv.canInstallNow());
    recoverLaptopBackupBtn.setEnabled(luv.canRecoverBackupNow());

    currentStaged = snap.stagedChange();
    checkDriveNowBtn.setEnabled(!driving);
    applyStagedBtn.setEnabled(currentStaged != null);
    dismissStagedBtn.setEnabled(currentStaged != null);
    setTextIfChanged(updatesArea, formatRobotUpdatesSummary(snap, System.currentTimeMillis()));

    StringBuilder ab = new StringBuilder();
    ZoneId zone = ZoneId.systemDefault();
    List<AlertGrouper.AlertGroup> alerts = snap.unresolvedAlerts();
    dismissAlertsBtn.setEnabled(!alerts.isEmpty());
    if (!alerts.isEmpty()) {
      ab.append("Unresolved Alerts (").append(alerts.size()).append(")\n---------------------\n");
      for (AlertGrouper.AlertGroup ag : alerts) {
        ab.append(ag.formatLine(zone)).append('\n');
      }
      ab.append('\n');
    }
    if (snap.setupSession() != null
        && snap.setupSession().status() != RobotSetupStateStore.SessionStatus.IDLE) {
      ab.append("Robot Setup Progress\n--------------------\n")
          .append(snap.setupSession().formatResumeSummary())
          .append('\n');
    }
    ab.append("Last verified change: ")
        .append(controller.attemptJournal().readLastVerifiedChange())
        .append("\n\nRecent Attempts\n---------------\n");
    for (AttemptJournal.AttemptRecord rec : controller.attemptJournal().listRecentAttempts(12)) {
      ab.append(rec.startedAtIso())
          .append(" | ")
          .append(rec.kind())
          .append(" | ")
          .append(rec.result())
          .append(" | ")
          .append(rec.summary())
          .append('\n');
    }
    attemptsArea.setText(ab.toString());
    attemptsArea.setCaretPosition(0);
  }

  static String formatWindowTitle(Path hubDir) {
    if (hubDir == null || hubDir.getFileName() == null) {
      return TrayLabels.WINDOW_ROBOT_TITLE;
    }
    String name = hubDir.getFileName().toString();
    if (RunPullPipeline.DEFAULT_HUB_DIR_NAME.equalsIgnoreCase(name)) {
      return TrayLabels.WINDOW_ROBOT_TITLE;
    }
    Path parent = hubDir.getParent();
    String label =
        parent != null && parent.getFileName() != null
            ? parent.getFileName().toString() + "/" + name
            : name;
    return TrayLabels.WINDOW_ROBOT_TITLE + " [Hub: " + label + "]";
  }

  static String formatRobotUpdatesSummary(LiveStatusSnapshot snap, long nowMs) {
    StringBuilder ub = new StringBuilder();
    if (snap.hubDir() != null) {
      ub.append("Hub folder: ").append(snap.hubDir()).append('\n');
    }
    DriveWatcher.WatcherDiagnostics diag = snap.driveDiagnostics();
    if (diag != null && diag.codeDir() != null) {
      ub.append("Watched folder: ")
          .append(diag.codeDir())
          .append(" (")
          .append(diag.packageCount())
          .append(" package(s), ")
          .append(diag.configCsvCount())
          .append(" config CSV(s))\n");
    }
    ub.append("Update mode: ")
        .append(
            snap.applyMode() == DriveWatcher.ApplyMode.SUPERVISED_AUTO
                ? "Supervised Auto-Apply (explicit practice opt-in)"
                : "Stage & Confirm (default)")
        .append(snap.autoDeployPaused() ? " [PAUSED]" : "")
        .append('\n');
    String note = snap.drivePollStatusNote();
    if (note != null && !note.isBlank()) {
      ub.append("Check status: ").append(note).append('\n');
    } else if (diag != null) {
      String ageText =
          diag.lastPollEpochMs() > 0L
              ? Math.max(0L, (nowMs - diag.lastPollEpochMs()) / 1_000L) + " s ago"
              : "Not checked yet";
      ub.append("Last check: ")
          .append(ageText)
          .append(" — ")
          .append(diag.lastSummary())
          .append('\n');
    }
    ub.append("Pending FMS matches: ").append(snap.pendingFmsCount()).append("\n\n");
    StagedChange staged = snap.stagedChange();
    if (staged != null) {
      ub.append("Staged Update Waiting for Confirmation\n--------------------------------------\n")
          .append(staged.formatPreview());
    } else {
      ub.append(
          "No staged update waiting. Empty or partially synced folders never auto-apply or"
              + " auto-restore.\n");
    }
    return ub.toString();
  }

  static String computeNextAction(LiveStatusSnapshot snap) {
    if (!snap.attentionReceipts().isEmpty()) {
      RunReceipt first = snap.attentionReceipts().get(0);
      return first.retryWhen();
    }
    if (snap.stagedChange() != null) {
      return "Review and confirm staged update: " + snap.stagedChange().sourceName();
    }
    if (snap.pendingFmsCount() > 0) {
      return "Connect off-FMS in the pit to sync " + snap.pendingFmsCount() + " pending match(es).";
    }
    if (snap.missingHeartbeat()) {
      return "No robot heartbeat detected — check cable or radio and retry, or ask a mentor (do"
          + " not reinstall for a crash or disconnect).";
    }
    if (snap.laptopUpdate() != null) {
      LaptopUpdateStateStore.RelaunchStatus rs = snap.laptopUpdate().state().relaunchStatus();
      if (rs == LaptopUpdateStateStore.RelaunchStatus.FAILED_VERSION_MISMATCH
          || rs == LaptopUpdateStateStore.RelaunchStatus.RECOVERY_FAILED) {
        return "Laptop update or recovery did not verify — open Updates -> This laptop.";
      }
    }
    return snap.statusGuidance();
  }

  private void confirmInstallLaptopUpdate() {
    if (controller.isDriving()) {
      return;
    }
    LaptopUpdateStateStore.LaptopUpdateView luv =
        controller.liveStatusSnapshot(System.currentTimeMillis()).laptopUpdate();
    LaptopUpdateStateStore.StagedRelease staged = luv.state().staged();
    if (!luv.canInstallNow() || staged == null) {
      String reason =
          staged == null
              ? "No staged laptop update is ready. Click 'Download & Stage' while online first."
              : ("Cannot install right now: " + luv.installBlockReason() + ".");
      JOptionPane.showMessageDialog(
          frame, reason, "Install Laptop Update", JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    String msg =
        "Install FluxTray "
            + staged.version()
            + " (sha256="
            + staged.shortSha()
            + ") on THIS LAPTOP?\n\n"
            + "Installed: "
            + luv.state().installedVersion()
            + "\nSource: "
            + GitHubReleaseUpdater.formatAuthoritativeSource(luv.state().sourceRepo())
            + "\n\nThis does NOT modify robot code. The current FluxTray.jar is backed up to"
            + " FluxTray.jar.bak, the staged JAR is re-verified, and FluxTray will restart and"
            + " verify on launch.";
    int pick =
        JOptionPane.showConfirmDialog(
            frame,
            msg,
            "Install Laptop Update?",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE);
    if (pick == JOptionPane.YES_OPTION && !controller.isDriving()) {
      controller.submitInstallStagedLaptopUpdate(true);
    }
  }

  private void confirmRecoverLaptopBackup() {
    if (controller.isDriving()) {
      return;
    }
    LaptopUpdateStateStore.LaptopUpdateView luv =
        controller.liveStatusSnapshot(System.currentTimeMillis()).laptopUpdate();
    if (!luv.canRecoverBackupNow()) {
      String reason =
          !luv.backupPresent()
              ? "No FluxTray.jar.bak backup was found next to FluxTray.jar."
              : ("Cannot recover backup right now: " + luv.installBlockReason() + ".");
      JOptionPane.showMessageDialog(
          frame, reason, "Recover Previous FluxTray Version", JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    String msg =
        "Restore FluxTray.jar from FluxTray.jar.bak on THIS LAPTOP?\n\n"
            + "This does NOT modify robot code. The backup JAR will be validated with"
            + " --self-test before swapping, and FluxTray will restart and verify on launch.";
    int pick =
        JOptionPane.showConfirmDialog(
            frame,
            msg,
            "Recover Previous FluxTray Version?",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE);
    if (pick == JOptionPane.YES_OPTION && !controller.isDriving()) {
      controller.submitRecoverLaptopUpdateBackup(true);
    }
  }

  /** Opens the 2-click sanitized problem-report preview dialog (click 2 queues or saves USB). */
  static void showProblemReportDialog(TrayController controller, Path defaultUsbDir) {
    JDialog dialog =
        new JDialog((java.awt.Frame) null, TrayLabels.DIALOG_REPORT_PROBLEM_TITLE, false);
    dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    dialog.setAutoRequestFocus(false);
    dialog.setLayout(new BorderLayout(8, 8));

    JPanel top = new JPanel(new BorderLayout(4, 4));
    top.setBorder(BorderFactory.createEmptyBorder(8, 10, 4, 10));
    JPanel checksPanel = new JPanel(new GridLayout(0, 2, 4, 2));
    List<JCheckBox> boxes = new ArrayList<>();
    for (String sym : ProblemReportStore.SYMPTOM_OPTIONS) {
      JCheckBox cb = new JCheckBox(sym);
      boxes.add(cb);
      checksPanel.add(cb);
    }
    JTextField noteField = new JTextField(44);
    JPanel noteRow = new JPanel(new BorderLayout(4, 0));
    noteRow.add(new JLabel("Short note (optional): "), BorderLayout.WEST);
    noteRow.add(noteField, BorderLayout.CENTER);
    top.add(
        new JLabel("Optional symptoms (private paths, secrets, audio/video excluded):"),
        BorderLayout.NORTH);
    top.add(checksPanel, BorderLayout.CENTER);
    top.add(noteRow, BorderLayout.SOUTH);

    JTextArea previewArea = new JTextArea(16, 72);
    configureReadOnly(previewArea);
    Runnable updatePreview =
        () -> {
          List<String> selected = selectedSymptoms(boxes);
          ReportPreview p = controller.previewProblemReport(selected, noteField.getText());
          previewArea.setText(p.summaryText());
          previewArea.setCaretPosition(0);
        };
    for (JCheckBox cb : boxes) {
      cb.addActionListener(e -> updatePreview.run());
    }
    updatePreview.run();

    JButton queueBtn = new JButton(TrayLabels.BTN_QUEUE_FOR_MENTOR);
    queueBtn.addActionListener(e -> {
      try {
        ProblemReport saved =
            controller.saveProblemReport(selectedSymptoms(boxes), noteField.getText(), true);
        JOptionPane.showMessageDialog(
            dialog,
            "Report "
                + saved.incidentId()
                + " — state: "
                + saved.deliveryState().displayLabel()
                + "\n"
                + saved.deliveryDetail(),
            "Problem Report Saved",
            JOptionPane.INFORMATION_MESSAGE);
        dialog.dispose();
      } catch (IOException ex) {
        JOptionPane.showMessageDialog(
            dialog,
            LocalFileSupport.REPORT_NOT_SAVED + ": " + ex.getMessage(),
            LocalFileSupport.REPORT_NOT_SAVED,
            JOptionPane.ERROR_MESSAGE);
      }
    });

    JButton usbBtn = new JButton(TrayLabels.BTN_SAVE_USB_ZIP);
    usbBtn.addActionListener(e ->
        TrayDialogs.chooseDirectory("Select USB or Export Folder", defaultUsbDir)
            .ifPresent(dir -> {
              try {
                ProblemReport saved =
                    controller.saveProblemReport(
                        selectedSymptoms(boxes), noteField.getText(), false);
                Path exported = controller.problemReports().exportToUsbZip(saved.incidentId(), dir);
                JOptionPane.showMessageDialog(
                    dialog,
                    "Exported verified ZIP:\n" + exported.toAbsolutePath(),
                    "USB Export Complete",
                    JOptionPane.INFORMATION_MESSAGE);
                dialog.dispose();
              } catch (IOException ex) {
                JOptionPane.showMessageDialog(
                    dialog,
                    LocalFileSupport.REPORT_NOT_SAVED + ": " + ex.getMessage(),
                    LocalFileSupport.REPORT_NOT_SAVED,
                    JOptionPane.ERROR_MESSAGE);
              }
            }));

    JButton refreshPreviewBtn = new JButton(TrayLabels.BTN_UPDATE_PREVIEW);
    refreshPreviewBtn.addActionListener(e -> updatePreview.run());
    JButton cancelBtn = new JButton(TrayLabels.BTN_CLOSE);
    cancelBtn.addActionListener(e -> dialog.dispose());

    JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
    buttons.add(refreshPreviewBtn);
    buttons.add(usbBtn);
    buttons.add(queueBtn);
    buttons.add(cancelBtn);

    dialog.add(top, BorderLayout.NORTH);
    dialog.add(new JScrollPane(previewArea), BorderLayout.CENTER);
    dialog.add(buttons, BorderLayout.SOUTH);
    dialog.pack();
    dialog.setLocationRelativeTo(null);
    dialog.setVisible(true);
  }

  /** Shows the 7-field staged-change preview and confirms or dismisses by exact content hash. */
  static void showStagedChangeDialog(
      StagedChange change, Consumer<String> onConfirmHash, Consumer<String> onDismissHash) {
    boolean targetConfirmed = change.hasConfirmedTarget();
    Object[] options =
        targetConfirmed
            ? new Object[] {TrayLabels.BTN_APPLY_NOW, TrayLabels.BTN_DISMISS, TrayLabels.BTN_CANCEL}
            : new Object[] {TrayLabels.BTN_DISMISS, TrayLabels.BTN_CANCEL};
    String body =
        targetConfirmed
            ? change.formatPreview()
            : "Connect and identify the target robot before applying.\n\n" + change.formatPreview();
    JTextArea area = new JTextArea(body, 12, 68);
    configureReadOnly(area);
    int choice =
        JOptionPane.showOptionDialog(
            null,
            new JScrollPane(area),
            "Confirm Staged Update — " + change.sourceName(),
            targetConfirmed ? JOptionPane.YES_NO_CANCEL_OPTION : JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE,
            null,
            options,
            options[options.length - 1]);
    if (targetConfirmed && choice == 0 && onConfirmHash != null) {
      onConfirmHash.accept(change.contentHash());
    } else if (((targetConfirmed && choice == 1) || (!targetConfirmed && choice == 0))
        && onDismissHash != null) {
      onDismissHash.accept(change.contentHash());
    }
  }

  private static List<String> selectedSymptoms(List<JCheckBox> boxes) {
    List<String> out = new ArrayList<>();
    for (JCheckBox cb : boxes) {
      if (cb.isSelected()) {
        out.add(cb.getText());
      }
    }
    return out;
  }

  private static void configureReadOnly(JTextArea area) {
    area.setEditable(false);
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
  }

  private static void openFolder(Path dir) {
    try {
      if (dir != null) {
        Files.createDirectories(dir);
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
          Desktop.getDesktop().open(dir.toFile());
          return;
        }
      }
    } catch (Exception ignored) {
    }
    TrayDialogs.showCopyableText("Attempts Folder", "Folder: " + dir);
  }

  private void refreshRunList() {
    ZoneId zone = ZoneId.systemDefault();
    displayedRuns = controller.receiptStore().searchReceipts(runFilterField.getText(), zone, 50);
    List<String> rows = new ArrayList<>(displayedRuns.size());
    int newSel = -1;
    for (int i = 0; i < displayedRuns.size(); i++) {
      RunReceipt r = displayedRuns.get(i);
      rows.add(r.formatListRow(zone));
      if (selectedReceiptId != null && selectedReceiptId.equals(r.receiptId())) {
        newSel = i;
      }
    }
    boolean modelChanged = rows.size() != runListModel.getSize();
    if (!modelChanged) {
      for (int i = 0; i < rows.size(); i++) {
        if (!rows.get(i).equals(runListModel.getElementAt(i))) {
          modelChanged = true;
          break;
        }
      }
    }
    updatingRunList = true;
    try {
      if (modelChanged) {
        runListModel.clear();
        for (String row : rows) {
          runListModel.addElement(row);
        }
      }
      if (newSel < 0 && !displayedRuns.isEmpty()) {
        newSel = 0;
        selectedReceiptId = displayedRuns.get(0).receiptId();
      } else if (displayedRuns.isEmpty()) {
        selectedReceiptId = null;
      }
      if (newSel >= 0 && runList.getSelectedIndex() != newSel) {
        runList.setSelectedIndex(newSel);
      }
    } finally {
      updatingRunList = false;
    }
    renderSelectedRun();
  }

  private static void setTextIfChanged(JTextArea area, String text) {
    if (!text.equals(area.getText())) {
      area.setText(text);
      area.setCaretPosition(0);
    }
  }

  private RunReceipt selectedRun() {
    if (selectedReceiptId == null) {
      return null;
    }
    for (RunReceipt r : displayedRuns) {
      if (selectedReceiptId.equals(r.receiptId())) {
        return r;
      }
    }
    return null;
  }

  private void renderSelectedRun() {
    RunReceipt sel = selectedRun();
    if (sel == null) {
      setTextIfChanged(receiptArea, "No matching run receipts recorded yet.\n");
      openArchiveBtn.setEnabled(false);
      attachNoteBtn.setEnabled(false);
      linkVideoBtn.setEnabled(false);
      retryReceiptBtn.setEnabled(false);
      confirmMentorBtn.setEnabled(false);
      dismissReceiptBtn.setEnabled(false);
      return;
    }
    setTextIfChanged(receiptArea, sel.formatPlainSummary());
    openArchiveBtn.setEnabled(controller.resolveRunArchivePath(sel).isPresent());
    attachNoteBtn.setEnabled(true);
    linkVideoBtn.setEnabled(true);
    retryReceiptBtn.setEnabled(sel.hasRetryableMissing());
    confirmMentorBtn.setEnabled(
        sel.evidenceState() == RunReceiptStore.EvidenceState.COPIED_TO_TEAM_FOLDER);
    dismissReceiptBtn.setEnabled(sel.needsAttention() && !sel.dismissed());
  }

  private void openSelectedArchive() {
    RunReceipt sel = selectedRun();
    Optional<Path> zip = controller.resolveRunArchivePath(sel);
    if (zip.isEmpty()) {
      JOptionPane.showMessageDialog(
          frame,
          "Archive ZIP is not present on disk yet.",
          "Open Archive",
          JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    try {
      if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
        Desktop.getDesktop().open(zip.get().toFile());
        return;
      }
    } catch (Exception ignored) {
    }
    TrayDialogs.showCopyableText("Run Archive", zip.get().toAbsolutePath().toString());
  }

  private void promptConfirmMentor() {
    RunReceipt sel = selectedRun();
    if (sel == null) {
      return;
    }
    Object res =
        JOptionPane.showInputDialog(
            frame,
            "Only confirm after a mentor on another device opened "
                + (sel.zipFileName().isBlank() ? sel.runId() : sel.zipFileName())
                + ".\nOptional note (e.g. mentor name / date):",
            "Confirm Mentor Received",
            JOptionPane.PLAIN_MESSAGE,
            null,
            null,
            sel.mentorConfirmedNote());
    if (res instanceof String text) {
      controller.receiptStore().confirmMentorReceipt(sel.receiptId(), text);
      refreshRunList();
    }
  }

  private void promptAttachNote() {
    RunReceipt sel = selectedRun();
    if (sel == null) {
      return;
    }
    Object res =
        JOptionPane.showInputDialog(
            frame,
            "Short note for " + sel.runId() + " (private paths and secrets are redacted):",
            "Attach Run Note",
            JOptionPane.PLAIN_MESSAGE,
            null,
            null,
            sel.note());
    if (res instanceof String text) {
      controller.receiptStore().attachNote(sel.receiptId(), text);
      refreshRunList();
    }
  }

  private void promptLinkVideo() {
    RunReceipt sel = selectedRun();
    if (sel == null) {
      return;
    }
    Path startDir = controller.logsDir().resolve("video");
    if (!Files.isDirectory(startDir)) {
      startDir = controller.logsDir();
    }
    TrayDialogs.chooseVideoFile("Link Phone Video to " + sel.runId(), startDir)
        .ifPresent(file -> {
          try {
            controller.receiptStore().linkPhoneVideo(sel.receiptId(), file);
            refreshRunList();
          } catch (IOException ex) {
            JOptionPane.showMessageDialog(
                frame, ex.getMessage(), "Link Phone Video Failed", JOptionPane.ERROR_MESSAGE);
          }
        });
  }
}
