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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.WindowConstants;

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
  private final Runnable onRestoreStable;
  private final Runnable onOpenProblemReport;
  private final JFrame frame;
  private final JLabel statusLabel = new JLabel("Disconnected");
  private final JLabel guidanceLabel = new JLabel("");
  private final JLabel robotLabel = new JLabel("Robot: unknown");
  private final JLabel contactLabel = new JLabel("Last contact: none");
  private final JLabel codeLabel = new JLabel("Running code: unknown");
  private final JLabel presetLabel = new JLabel("Driving preset: unknown");
  private final JLabel micLabel = new JLabel("Microphone: unknown");
  private final JLabel phaseLabel = new JLabel("Capture: IDLE");
  private final JLabel nextActionLabel = new JLabel("Next action: connect robot");
  private final JLabel journalWarnLabel = new JLabel("");
  private final JTextArea receiptArea = new JTextArea(12, 68);
  private final JTextArea updatesArea = new JTextArea(12, 68);
  private final JTextArea attemptsArea = new JTextArea(12, 68);
  private final JButton applyStagedBtn = new JButton("Review & Apply Staged Update...");
  private final JButton dismissStagedBtn = new JButton("Dismiss Staged");
  private final JButton retryReceiptBtn = new JButton("Retry Pull & Resolve");
  private final JButton dismissReceiptBtn = new JButton("Dismiss Alert");
  private volatile StagedChange currentStaged = null;
  private volatile String currentAttentionReceiptId = null;

  RobotStatusWindow(
      TrayController controller,
      Path logFile,
      Runnable onRestoreStable,
      Runnable onOpenProblemReport) {
    this.controller = controller;
    this.logFile = logFile;
    this.onRestoreStable = onRestoreStable;
    this.onOpenProblemReport = onOpenProblemReport;

    frame = new JFrame("FLUX 10413 — Robot");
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
    header.add(micLabel);
    header.add(phaseLabel);
    header.add(nextActionLabel);
    header.add(journalWarnLabel);

    configureReadOnly(receiptArea);
    configureReadOnly(updatesArea);
    configureReadOnly(attemptsArea);

    JTabbedPane tabs = new JTabbedPane();
    JPanel receiptsPanel = new JPanel(new BorderLayout(6, 6));
    receiptsPanel.add(new JScrollPane(receiptArea), BorderLayout.CENTER);
    JPanel receiptBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    retryReceiptBtn.setEnabled(false);
    dismissReceiptBtn.setEnabled(false);
    retryReceiptBtn.addActionListener(e -> {
      String id = currentAttentionReceiptId;
      if (id != null) {
        controller.submitManualPullAndResolve(id);
      }
    });
    dismissReceiptBtn.addActionListener(e -> {
      String id = currentAttentionReceiptId;
      if (id != null) {
        controller.receiptStore().acknowledge(id);
        refreshNow(System.currentTimeMillis());
      }
    });
    receiptBtns.add(retryReceiptBtn);
    receiptBtns.add(dismissReceiptBtn);
    receiptsPanel.add(receiptBtns, BorderLayout.SOUTH);
    tabs.addTab("Runs & Receipts", receiptsPanel);

    JPanel updatesPanel = new JPanel(new BorderLayout(6, 6));
    updatesPanel.add(new JScrollPane(updatesArea), BorderLayout.CENTER);
    JPanel updateBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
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
    updateBtns.add(applyStagedBtn);
    updateBtns.add(dismissStagedBtn);
    updatesPanel.add(updateBtns, BorderLayout.SOUTH);
    tabs.addTab("Updates", updatesPanel);

    JPanel helpPanel = new JPanel(new BorderLayout(6, 6));
    helpPanel.add(new JScrollPane(attemptsArea), BorderLayout.CENTER);
    JPanel helpBtns = new JPanel(new FlowLayout(FlowLayout.LEFT));
    JButton openAttemptsBtn = new JButton("Open Attempts Folder");
    openAttemptsBtn.addActionListener(e -> openFolder(controller.attemptJournal().attemptsRoot()));
    JButton openLogBtn = new JButton("Open Log");
    openLogBtn.addActionListener(e -> TrayDialogs.openLogFile(this.logFile));
    helpBtns.add(openAttemptsBtn);
    helpBtns.add(openLogBtn);
    helpPanel.add(helpBtns, BorderLayout.SOUTH);
    tabs.addTab("Help & Attempts", helpPanel);

    JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT));
    JButton refreshBtn = new JButton("Refresh");
    refreshBtn.addActionListener(e -> refreshNow(System.currentTimeMillis()));
    JButton reportBtn = new JButton("Report a Problem...");
    reportBtn.addActionListener(e -> this.onOpenProblemReport.run());
    JButton pullBtn = new JButton("Pull Logs Now");
    pullBtn.addActionListener(e -> controller.submitManualPull());
    JButton restoreBtn = new JButton("Restore stable code and settings");
    restoreBtn.addActionListener(e -> this.onRestoreStable.run());
    footer.add(refreshBtn);
    footer.add(pullBtn);
    footer.add(reportBtn);
    footer.add(restoreBtn);

    frame.add(header, BorderLayout.NORTH);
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
    presetLabel.setText("Driving preset: " + snap.drivingPreset());
    micLabel.setText(
        "Microphone: "
            + (snap.micRecording()
                ? "Recording"
                : (snap.micAvailable() ? "Attached (idle)" : "Not detected")));
    String phaseText = "Capture: " + snap.capturePhase();
    if (snap.debriefRemainingMs() > 0L) {
      phaseText += " (" + ((snap.debriefRemainingMs() + 999L) / 1_000L) + " s debrief left)";
    } else if (!snap.savingDetail().isBlank()) {
      phaseText += " — " + snap.savingDetail();
    }
    phaseLabel.setText(phaseText);
    nextActionLabel.setText("Next action: " + computeNextAction(snap));
    AttemptJournal.SaveStatus js = snap.lastJournalSaveStatus();
    journalWarnLabel.setText(js != null && !js.saved() ? js.warning() : "");

    StringBuilder rb = new StringBuilder();
    if (!snap.attentionReceipts().isEmpty()) {
      rb.append("ATTENTION — Incomplete / Failed Captures (")
          .append(snap.attentionReceipts().size())
          .append(")\n========================================\n");
      for (RunReceipt r : snap.attentionReceipts()) {
        rb.append(r.formatPlainSummary()).append('\n');
      }
    }
    if (snap.latestReceipt() != null) {
      rb.append("Latest Receipt\n--------------\n")
          .append(snap.latestReceipt().formatPlainSummary());
    } else if (rb.length() == 0) {
      rb.append("No run receipts recorded yet.\n");
    }
    receiptArea.setText(rb.toString());
    receiptArea.setCaretPosition(0);
    currentAttentionReceiptId =
        snap.attentionReceipts().isEmpty() ? null : snap.attentionReceipts().get(0).receiptId();
    retryReceiptBtn.setEnabled(currentAttentionReceiptId != null);
    dismissReceiptBtn.setEnabled(currentAttentionReceiptId != null);

    currentStaged = snap.stagedChange();
    applyStagedBtn.setEnabled(currentStaged != null);
    dismissStagedBtn.setEnabled(currentStaged != null);
    StringBuilder ub = new StringBuilder();
    ub.append("Update mode: ")
        .append(
            snap.applyMode() == DriveWatcher.ApplyMode.SUPERVISED_AUTO
                ? "Supervised Auto-Apply (explicit practice opt-in)"
                : "Stage & Confirm (default)")
        .append(snap.autoDeployPaused() ? " [PAUSED]" : "")
        .append('\n');
    ub.append("Pending FMS matches: ").append(snap.pendingFmsCount()).append("\n\n");
    if (currentStaged != null) {
      ub.append("Staged Update Waiting for Confirmation\n--------------------------------------\n")
          .append(currentStaged.formatPreview());
    } else {
      ub.append(
          "No staged update waiting. Empty or partially synced folders never auto-apply or"
              + " auto-restore.\n");
    }
    updatesArea.setText(ub.toString());
    updatesArea.setCaretPosition(0);

    StringBuilder ab = new StringBuilder();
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

  private static String computeNextAction(LiveStatusSnapshot snap) {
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
    return snap.statusGuidance();
  }

  /** Opens the 2-click sanitized problem-report preview dialog (click 2 queues or saves USB). */
  static void showProblemReportDialog(TrayController controller, Path defaultUsbDir) {
    JDialog dialog = new JDialog((java.awt.Frame) null, "Report a Problem", false);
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

    JButton queueBtn = new JButton("Queue for Mentor");
    queueBtn.addActionListener(e -> {
      try {
        ProblemReport saved =
            controller.saveProblemReport(selectedSymptoms(boxes), noteField.getText(), true);
        JOptionPane.showMessageDialog(
            dialog,
            "Report "
                + saved.incidentId()
                + " — state: "
                + saved.deliveryState()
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

    JButton usbBtn = new JButton("Save to USB ZIP...");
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

    JButton refreshPreviewBtn = new JButton("Update Preview");
    refreshPreviewBtn.addActionListener(e -> updatePreview.run());
    JButton cancelBtn = new JButton("Close");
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
    Object[] options = {"Apply Now", "Dismiss", "Cancel"};
    JTextArea area = new JTextArea(change.formatPreview(), 12, 68);
    configureReadOnly(area);
    int choice =
        JOptionPane.showOptionDialog(
            null,
            new JScrollPane(area),
            "Confirm Staged Update — " + change.sourceName(),
            JOptionPane.YES_NO_CANCEL_OPTION,
            JOptionPane.WARNING_MESSAGE,
            null,
            options,
            options[2]);
    if (choice == 0 && onConfirmHash != null) {
      onConfirmHash.accept(change.contentHash());
    } else if (choice == 1 && onDismissHash != null) {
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
}
