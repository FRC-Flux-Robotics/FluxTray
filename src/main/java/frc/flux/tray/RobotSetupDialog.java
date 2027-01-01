package frc.flux.tray;

import frc.flux.tray.PhaseProgressTracker.ProgressSnapshot;
import frc.flux.tray.RobotSetupStateStore.SessionStatus;
import frc.flux.tray.RobotSetupStateStore.SetupSession;
import frc.flux.tray.RobotSetupStateStore.TargetMatchVerdict;
import frc.flux.tray.RobotSetupStateStore.TargetProbeResult;
import frc.lib.fluxfig.FluxContracts;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Frame;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * 4-step {@link CardLayout} guided wizard for first robot setup and controller replacement ({@code
 * TRAY-UX-08}). Hosted in a {@link JFrame} so Windows shows it on the taskbar while keeping {@code
 * setAutoRequestFocus(false)} whenever the robot is Enabled or attached to FMS.
 */
final class RobotSetupDialog {

  private static final String CARD_PICK = "pick";
  private static final String CARD_CHECK = "check";
  private static final String CARD_INSTALL = "install";
  private static final String CARD_DONE = "done";

  private static final String INSTALL_SUB_CONFIRM = "confirm";
  private static final String INSTALL_SUB_RUNNING = "running";

  static final String[] STEP_TITLES = {
    "Step 1 of 4 — Pick Robot",
    "Step 2 of 4 — Check Robot (Read-Only)",
    "Step 3 of 4 — Confirm & Install",
    "Step 4 of 4 — Done"
  };

  private static final Color COLOR_GREEN_BG = new Color(0xDC, 0xFC, 0xE7);
  private static final Color COLOR_GREEN_FG = new Color(0x16, 0x65, 0x34);
  private static final Color COLOR_INFO_BG = new Color(0xE0, 0xF2, 0xFE);
  private static final Color COLOR_INFO_FG = new Color(0x07, 0x59, 0x85);
  private static final Color COLOR_AMBER_BG = new Color(0xFE, 0xF3, 0xC7);
  private static final Color COLOR_AMBER_FG = new Color(0x92, 0x40, 0x0E);
  private static final Color COLOR_RED_BG = new Color(0xFE, 0xE2, 0xE2);
  private static final Color COLOR_RED_FG = new Color(0x99, 0x1B, 0x1B);

  private final TrayController controller;
  private final Path runningJarPath;
  private final Path stateDir;
  private final Path browseDir;
  private final Consumer<Boolean> setAutoDeployPausedUi;
  private final DriveWatcher.NotificationSink notify;
  private final Runnable onRunGetReady;

  private final JFrame frame;
  private final JLabel stepTitleLabel = new JLabel(STEP_TITLES[0]);
  private final CardLayout wizardCards = new CardLayout();
  private final JPanel cardHost = new JPanel(wizardCards);

  // Step 1: Pick Robot
  private final JComboBox<String> robotBox;
  private final JTextField hostField = new JTextField(20);
  private final JTextField pkgField = new JTextField(32);
  private final JButton browseBtn = new JButton("Browse...");
  private final JButton usbHostBtn = new JButton("USB");
  private final JButton wifiHostBtn = new JButton("Wi-Fi");
  private final JLabel savedLineLabel = new JLabel("No saved setup session yet.");
  private final JTextArea resumeArea = new JTextArea(4, 56);
  private final JToggleButton savedToggle = new JToggleButton("Saved progress ▸");
  private final JPanel savedDetailsPanel = new JPanel(new BorderLayout(4, 4));
  private final JToggleButton mentorToggle = new JToggleButton("Mentor options ▸");
  private final JPanel mentorPanel = new JPanel();
  private final JCheckBox skipSshCheck = new JCheckBox("Skip SSH key step (already configured)");
  private final JCheckBox identityOnlyCheck =
      new JCheckBox(
          "Identity & SSH key only (mentor/advanced — no STABLE install or restore copy)");
  private final JCheckBox allowReplacementCheck =
      new JCheckBox("Supervised controller replacement (mentor — allow new/unregistered serial)");
  private final JCheckBox mentorCommissioningCheck =
      new JCheckBox(
          "Blank controller commissioning (mentor only — allows absent safety signal on first"
              + " setup)");
  private final JButton refreshSavedBtn = new JButton(TrayLabels.BTN_REFRESH_SAVED);
  private final JButton startFreshBtn = new JButton(TrayLabels.BTN_START_FRESH);

  // Step 2: Check Robot (Read-Only)
  private final JLabel checkBadgeLabel = new JLabel("Checking robot...");
  private final JProgressBar checkProgressBar = new JProgressBar(0, 100);
  private final JLabel checkTimingLabel = new JLabel("");
  private final JLabel checkRobotVal = new JLabel("—");
  private final JLabel checkStateVal = new JLabel("—");
  private final JLabel checkHeartbeatVal = new JLabel("—");
  private final JLabel checkSerialVal = new JLabel("—");
  private final JLabel checkBuildVal = new JLabel("—");
  private final JLabel checkRecoveryVal = new JLabel("—");
  private final JLabel checkPkgVal = new JLabel("—");
  private final JLabel checkHardwareVal = new JLabel("—");
  private final JLabel checkExplainLabel = new JLabel("");
  private final JToggleButton techDetailsToggle = new JToggleButton("Show technical details ▸");
  private final JTextArea probeArea = new JTextArea(10, 62);
  private final JScrollPane probeScroll = new JScrollPane(probeArea);

  // Step 3: Confirm & Install
  private final CardLayout installSubCards = new CardLayout();
  private final JPanel installBody = new JPanel(installSubCards);
  private final JTextArea installSummaryArea = new JTextArea(3, 56);
  private final JLabel installSshHintLabel = new JLabel("");
  private final JCheckBox confirmTargetCheck =
      new JCheckBox(
          "I confirmed the physical robot label and serial match, and the robot is on blocks /"
              + " Disabled.");
  private final JCheckBox mentorApprovalCheck =
      new JCheckBox(
          "Mentor approval confirmed for controller writes/restarts (software repair cannot clear"
              + " a hardware hold).");
  private final JProgressBar installProgressBar = new JProgressBar(0, 100);
  private final JLabel installStepLabel = new JLabel("Preparing...");
  private final JLabel installTimingLabel = new JLabel("");
  private final JTextArea checklistArea = new JTextArea(6, 56);
  private final JToggleButton logToggle = new JToggleButton("Show log ▸");
  private final JTextArea progressArea = new JTextArea(8, 56);
  private final JScrollPane progressScroll = new JScrollPane(progressArea);

  // Step 4: Done
  private final JLabel doneBadgeLabel = new JLabel("Robot setup verified");
  private final JLabel doneRobotVal = new JLabel("—");
  private final JLabel doneBuildVal = new JLabel("—");
  private final JLabel doneConfigVal = new JLabel("—");
  private final JLabel doneRecoveryVal = new JLabel("—");
  private final JTextArea doneMessageArea = new JTextArea(3, 56);
  private final JToggleButton doneLogToggle = new JToggleButton("Show log ▸");
  private final JTextArea doneLogArea = new JTextArea(8, 56);
  private final JScrollPane doneLogScroll = new JScrollPane(doneLogArea);

  // Footer
  private final JButton backBtn = new JButton("Back");
  private final JButton checkTargetBtn = new JButton(TrayLabels.BTN_CHECK_TARGET);
  private final JButton nextBtn = new JButton("Next");
  private final JButton consoleBtn = new JButton(TrayLabels.BTN_OPEN_SSH_CONSOLE);
  private final JButton runSetupBtn = new JButton(TrayLabels.BTN_RUN_GUIDED_SETUP);
  private final JButton runGetReadyBtn = new JButton(TrayLabels.BTN_RUN_GET_READY);
  private final JButton closeBtn = new JButton(TrayLabels.BTN_CANCEL_CLOSE);

  private final Timer progressTimer;
  private int currentStep = 0;
  private boolean autoDeployWasPausedBefore = false;
  private boolean setupRunning = false;
  private boolean closingHandled = false;
  private TargetProbeResult lastProbe = null;
  private SetupSession lastSession = null;
  private String activeAttemptId = "";
  private String lastObservedEffectiveCfg = "";
  private String lastObservedRecovery = "";

  RobotSetupDialog(
      TrayController controller,
      Path runningJarPath,
      Path stateDir,
      Path defaultStablePkg,
      Path browseDir,
      Consumer<Boolean> setAutoDeployPausedUi,
      DriveWatcher.NotificationSink notify) {
    this(
        controller,
        runningJarPath,
        stateDir,
        defaultStablePkg,
        browseDir,
        null,
        null,
        null,
        setAutoDeployPausedUi,
        notify);
  }

  RobotSetupDialog(
      TrayController controller,
      Path runningJarPath,
      Path stateDir,
      Path defaultStablePkg,
      Path browseDir,
      String initialRobotId,
      String initialHost,
      Consumer<Boolean> setAutoDeployPausedUi,
      DriveWatcher.NotificationSink notify) {
    this(
        controller,
        runningJarPath,
        stateDir,
        defaultStablePkg,
        browseDir,
        initialRobotId,
        initialHost,
        null,
        setAutoDeployPausedUi,
        notify);
  }

  RobotSetupDialog(
      TrayController controller,
      Path runningJarPath,
      Path stateDir,
      Path defaultStablePkg,
      Path browseDir,
      String initialRobotId,
      String initialHost,
      String initialAttemptId,
      Consumer<Boolean> setAutoDeployPausedUi,
      DriveWatcher.NotificationSink notify) {
    this(
        controller,
        runningJarPath,
        stateDir,
        defaultStablePkg,
        browseDir,
        initialRobotId,
        initialHost,
        initialAttemptId,
        setAutoDeployPausedUi,
        notify,
        null);
  }

  RobotSetupDialog(
      TrayController controller,
      Path runningJarPath,
      Path stateDir,
      Path defaultStablePkg,
      Path browseDir,
      String initialRobotId,
      String initialHost,
      String initialAttemptId,
      Consumer<Boolean> setAutoDeployPausedUi,
      DriveWatcher.NotificationSink notify,
      Runnable onRunGetReady) {
    this.controller = controller;
    this.runningJarPath = runningJarPath;
    this.stateDir = stateDir;
    this.browseDir = browseDir;
    this.activeAttemptId =
        AttemptJournal.isSafeAttemptId(initialAttemptId) ? initialAttemptId.trim() : "";
    this.setAutoDeployPausedUi = setAutoDeployPausedUi;
    this.notify = notify != null ? notify : (lvl, t, m) -> {};
    this.onRunGetReady = onRunGetReady;

    List<String> ids = new ArrayList<>(FluxContracts.KNOWN_ROBOT_IDS);
    ids.sort(Comparator.naturalOrder());
    this.robotBox = new JComboBox<>(ids.toArray(new String[0]));
    selectInitialRobot(ids, initialRobotId);

    String hostInit =
        (initialHost != null && !initialHost.isBlank())
            ? initialHost.trim()
            : ((controller.activeHost() != null && !controller.activeHost().isBlank())
                ? controller.activeHost()
                : "172.22.11.2");
    hostField.setText(hostInit);
    if (defaultStablePkg != null) {
      pkgField.setText(defaultStablePkg.toAbsolutePath().toString());
    }

    frame = new JFrame(TrayLabels.DIALOG_SETUP_TITLE);
    frame.setAutoRequestFocus(shouldRequestFocusOnOpen(controller.isDriving()));
    frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
    frame.addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosing(WindowEvent e) {
            handleCloseOrCancel();
          }
        });

    JPanel root = new JPanel(new BorderLayout(10, 10));
    root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

    JPanel header = new JPanel();
    header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
    stepTitleLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
    stepTitleLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    JLabel banner =
        new JLabel(
            "Auto-deploy is paused while initializing. Wrong target stops before any write.");
    banner.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
    banner.setForeground(COLOR_AMBER_FG);
    banner.setAlignmentX(Component.LEFT_ALIGNMENT);
    header.add(stepTitleLabel);
    header.add(Box.createVerticalStrut(2));
    header.add(banner);
    root.add(header, BorderLayout.NORTH);

    cardHost.add(buildPickCard(), CARD_PICK);
    cardHost.add(buildCheckCard(), CARD_CHECK);
    cardHost.add(buildInstallCard(), CARD_INSTALL);
    cardHost.add(buildDoneCard(), CARD_DONE);
    root.add(cardHost, BorderLayout.CENTER);
    root.add(buildFooter(), BorderLayout.SOUTH);

    wireInputListeners();
    progressTimer = new Timer(250, e -> refreshProgressUi());
    goToStep(0);

    frame.setContentPane(root);
    frame.setMinimumSize(new Dimension(660, 440));
    frame.pack();
    frame.setLocationRelativeTo(null);
  }

  /** Requests focus only when the robot is not Enabled or attached to FMS. */
  static boolean shouldRequestFocusOnOpen(boolean driving) {
    return !driving;
  }

  /** Formats the prominent Step 2 verdict banner from a completed target probe. */
  static String formatBadgeText(TargetProbeResult res) {
    if (res == null) {
      return "Checking robot (read-only)...";
    }
    if (res.verdict() == TargetMatchVerdict.MATCH && res.alreadyVerifiedStable()) {
      return "Already up to date — nothing to install";
    }
    return switch (res.verdict()) {
      case MATCH -> "Match — ready to install";
      case UNIDENTIFIED_VIRGIN -> "New controller — confirm label";
      case UNREACHABLE_NEEDS_SSH -> "Needs mentor SSH key setup";
      default -> "Blocked — " + oneLineReason(res.explanation());
    };
  }

  /** Formats the plain 1-sentence action summary shown on Step 3 before confirmation. */
  static String buildInstallActionSummary(TargetProbeResult probe, boolean identityOnly) {
    if (probe == null) {
      return "Confirm the target check first.";
    }
    if (probe.alreadyVerifiedStable()) {
      return "Controller already matches "
          + probe.packageFileName()
          + ". Clicking '"
          + TrayLabels.BTN_RUN_GUIDED_SETUP
          + "' confirms status with no reinstall or restart.";
    }
    if (probe.requiresInteractiveSsh()) {
      return "Passwordless SSH is not configured yet on "
          + probe.host()
          + ". Have a mentor open the SSH Password Console to install the key, then re-check.";
    }
    if (identityOnly) {
      return "Write robot identity '"
          + probe.intendedRobotId()
          + "' and restart if needed (no STABLE package will be installed).";
    }
    String pkg =
        !probe.packageFileName().isBlank() ? probe.packageFileName() : "selected STABLE package";
    return "Back up pending logs, install "
        + pkg
        + ", restart robot (~40 s), and verify the recovery copy.";
  }

  static String oneLineReason(String explanation) {
    if (explanation == null || explanation.isBlank()) {
      return "check technical details";
    }
    String clean = explanation.replace('\r', ' ').replace('\n', ' ').trim();
    if (clean.startsWith("STOP:")) {
      clean = clean.substring(5).trim();
    }
    int dot = clean.indexOf(". ");
    if (dot > 0 && dot < 96) {
      clean = clean.substring(0, dot);
    }
    return clean.length() > 110 ? clean.substring(0, 107) + "..." : clean;
  }

  private void selectInitialRobot(List<String> ids, String initialRobotId) {
    if (initialRobotId != null && !initialRobotId.isBlank()) {
      String norm = initialRobotId.trim().toUpperCase(Locale.ROOT);
      if (ids.contains(norm)) {
        robotBox.setSelectedItem(norm);
        return;
      }
    }
    if (ids.contains("CHASSIS_3")) {
      robotBox.setSelectedItem("CHASSIS_3");
    }
  }

  private JPanel buildPickCard() {
    JPanel panel = new JPanel();
    panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));

    JPanel form = new JPanel(new GridBagLayout());
    form.setBorder(BorderFactory.createTitledBorder("Target & STABLE Package"));
    JPanel hostBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
    hostBtns.add(usbHostBtn);
    hostBtns.add(wifiHostBtn);
    addRow(form, 0, "Physical robot label:", robotBox, null);
    addRow(form, 1, "Controller host / IP:", hostField, hostBtns);
    addRow(form, 2, "STABLE ZIP (required):", pkgField, browseBtn);
    form.setAlignmentX(Component.LEFT_ALIGNMENT);
    panel.add(form);
    panel.add(Box.createVerticalStrut(8));

    JPanel savedBar = new JPanel(new BorderLayout(8, 0));
    savedBar.add(savedLineLabel, BorderLayout.CENTER);
    savedBar.add(savedToggle, BorderLayout.EAST);
    savedBar.setAlignmentX(Component.LEFT_ALIGNMENT);
    savedBar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
    panel.add(savedBar);

    configureReadOnly(resumeArea, true);
    savedDetailsPanel.setBorder(BorderFactory.createTitledBorder("Saved Setup Progress"));
    savedDetailsPanel.add(new JScrollPane(resumeArea), BorderLayout.CENTER);
    JPanel resumeBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
    resumeBtns.add(refreshSavedBtn);
    resumeBtns.add(startFreshBtn);
    savedDetailsPanel.add(resumeBtns, BorderLayout.SOUTH);
    savedDetailsPanel.setVisible(false);
    savedDetailsPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
    panel.add(savedDetailsPanel);
    panel.add(Box.createVerticalStrut(8));

    mentorToggle.setAlignmentX(Component.LEFT_ALIGNMENT);
    panel.add(mentorToggle);
    mentorPanel.setLayout(new BoxLayout(mentorPanel, BoxLayout.Y_AXIS));
    mentorPanel.setBorder(
        BorderFactory.createTitledBorder("Mentor-Only Options (Leave Unchecked for Students)"));
    mentorPanel.add(skipSshCheck);
    mentorPanel.add(identityOnlyCheck);
    mentorPanel.add(allowReplacementCheck);
    mentorPanel.add(mentorCommissioningCheck);
    JTextArea mentorNotes = new JTextArea(4, 56);
    configureReadOnly(mentorNotes, false);
    StringBuilder mb = new StringBuilder("Explicit mentor-only steps:\n");
    for (String item : RobotSetupStateStore.explicitMentorSteps()) {
      mb.append("- ").append(item).append('\n');
    }
    mentorNotes.setText(mb.toString());
    mentorNotes.setCaretPosition(0);
    mentorPanel.add(Box.createVerticalStrut(4));
    mentorPanel.add(new JScrollPane(mentorNotes));
    mentorPanel.setVisible(false);
    mentorPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
    panel.add(mentorPanel);
    panel.add(Box.createVerticalGlue());

    savedToggle.addActionListener(
        e -> toggleSection(savedToggle, savedDetailsPanel, "Saved progress"));
    mentorToggle.addActionListener(e -> toggleSection(mentorToggle, mentorPanel, "Mentor options"));
    return panel;
  }

  private JPanel buildCheckCard() {
    JPanel panel = new JPanel(new BorderLayout(8, 8));

    JPanel top = new JPanel();
    top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
    styleBadge(checkBadgeLabel, COLOR_AMBER_BG, COLOR_AMBER_FG);
    top.add(checkBadgeLabel);
    top.add(Box.createVerticalStrut(6));
    checkProgressBar.setStringPainted(true);
    checkProgressBar.setAlignmentX(Component.LEFT_ALIGNMENT);
    checkTimingLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    top.add(checkProgressBar);
    top.add(checkTimingLabel);
    panel.add(top, BorderLayout.NORTH);

    JPanel facts = new JPanel(new GridBagLayout());
    facts.setBorder(BorderFactory.createTitledBorder("Read-Only Robot Check"));
    addFactRow(facts, 0, "Robot picked:", checkRobotVal);
    addFactRow(facts, 1, "Robot state:", checkStateVal);
    addFactRow(facts, 2, "Heartbeat:", checkHeartbeatVal);
    addFactRow(facts, 3, "Hardware serial:", checkSerialVal);
    addFactRow(facts, 4, "Running build:", checkBuildVal);
    addFactRow(facts, 5, "Recovery copy:", checkRecoveryVal);
    addFactRow(facts, 6, "STABLE package:", checkPkgVal);
    addFactRow(facts, 7, "Hardware clearance:", checkHardwareVal);

    JPanel mid = new JPanel();
    mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
    facts.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(facts);
    mid.add(Box.createVerticalStrut(6));
    checkExplainLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(checkExplainLabel);
    mid.add(Box.createVerticalStrut(6));
    techDetailsToggle.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(techDetailsToggle);
    configureReadOnly(probeArea, true);
    probeScroll.setVisible(false);
    probeScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(probeScroll);
    panel.add(mid, BorderLayout.CENTER);

    techDetailsToggle.addActionListener(
        e -> toggleSection(techDetailsToggle, probeScroll, "Show technical details"));
    return panel;
  }

  private JPanel buildInstallCard() {
    JPanel confirmPanel = new JPanel();
    confirmPanel.setLayout(new BoxLayout(confirmPanel, BoxLayout.Y_AXIS));
    configureReadOnly(installSummaryArea, false);
    installSummaryArea.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
    installSummaryArea.setOpaque(false);
    installSummaryArea.setBorder(BorderFactory.createTitledBorder("What Will Happen"));
    installSummaryArea.setAlignmentX(Component.LEFT_ALIGNMENT);
    installSummaryArea.setMaximumSize(new Dimension(Integer.MAX_VALUE, 110));
    confirmPanel.add(installSummaryArea);
    confirmPanel.add(Box.createVerticalStrut(8));
    installSshHintLabel.setForeground(COLOR_AMBER_FG);
    installSshHintLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    installSshHintLabel.setVisible(false);
    confirmPanel.add(installSshHintLabel);
    confirmPanel.add(Box.createVerticalStrut(8));
    confirmTargetCheck.setEnabled(false);
    confirmTargetCheck.setAlignmentX(Component.LEFT_ALIGNMENT);
    confirmPanel.add(confirmTargetCheck);
    confirmPanel.add(Box.createVerticalStrut(4));
    mentorApprovalCheck.setEnabled(false);
    mentorApprovalCheck.setAlignmentX(Component.LEFT_ALIGNMENT);
    confirmPanel.add(mentorApprovalCheck);
    confirmPanel.add(Box.createVerticalGlue());

    JPanel runPanel = new JPanel();
    runPanel.setLayout(new BoxLayout(runPanel, BoxLayout.Y_AXIS));
    installStepLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
    installStepLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    installProgressBar.setStringPainted(true);
    installProgressBar.setAlignmentX(Component.LEFT_ALIGNMENT);
    installTimingLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    runPanel.add(installStepLabel);
    runPanel.add(Box.createVerticalStrut(6));
    runPanel.add(installProgressBar);
    runPanel.add(Box.createVerticalStrut(4));
    runPanel.add(installTimingLabel);
    runPanel.add(Box.createVerticalStrut(8));
    configureReadOnly(checklistArea, true);
    JScrollPane checkScroll = new JScrollPane(checklistArea);
    checkScroll.setBorder(BorderFactory.createTitledBorder("Verified Steps"));
    checkScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
    runPanel.add(checkScroll);
    runPanel.add(Box.createVerticalStrut(6));
    logToggle.setAlignmentX(Component.LEFT_ALIGNMENT);
    runPanel.add(logToggle);
    configureReadOnly(progressArea, true);
    progressScroll.setVisible(false);
    progressScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
    runPanel.add(progressScroll);

    logToggle.addActionListener(e -> toggleSection(logToggle, progressScroll, "Show log"));

    installBody.add(confirmPanel, INSTALL_SUB_CONFIRM);
    installBody.add(runPanel, INSTALL_SUB_RUNNING);
    return installBody;
  }

  private JPanel buildDoneCard() {
    JPanel panel = new JPanel(new BorderLayout(8, 8));
    styleBadge(doneBadgeLabel, COLOR_GREEN_BG, COLOR_GREEN_FG);
    panel.add(doneBadgeLabel, BorderLayout.NORTH);

    JPanel mid = new JPanel();
    mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
    JPanel facts = new JPanel(new GridBagLayout());
    facts.setBorder(BorderFactory.createTitledBorder("Verified Facts"));
    addFactRow(facts, 0, "Robot & serial:", doneRobotVal);
    addFactRow(facts, 1, "Running build:", doneBuildVal);
    addFactRow(facts, 2, "Effective settings:", doneConfigVal);
    addFactRow(facts, 3, "Recovery copy:", doneRecoveryVal);
    facts.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(facts);
    mid.add(Box.createVerticalStrut(8));

    JLabel enableNotice = new JLabel(RobotSetupStateStore.ENABLE_NOTICE);
    enableNotice.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
    enableNotice.setForeground(COLOR_AMBER_FG);
    enableNotice.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(enableNotice);
    mid.add(Box.createVerticalStrut(6));

    configureReadOnly(doneMessageArea, false);
    doneMessageArea.setOpaque(false);
    doneMessageArea.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(doneMessageArea);
    mid.add(Box.createVerticalStrut(6));

    doneLogToggle.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(doneLogToggle);
    configureReadOnly(doneLogArea, true);
    doneLogScroll.setVisible(false);
    doneLogScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
    mid.add(doneLogScroll);
    panel.add(mid, BorderLayout.CENTER);

    doneLogToggle.addActionListener(e -> toggleSection(doneLogToggle, doneLogScroll, "Show log"));
    return panel;
  }

  private JPanel buildFooter() {
    JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
    backBtn.addActionListener(e -> {
      if (setupRunning || currentStep <= 0) {
        return;
      }
      if (currentStep == 3) {
        invalidateProbe();
        goToStep(0);
      } else {
        goToStep(currentStep - 1);
      }
    });
    checkTargetBtn.addActionListener(e -> {
      goToStep(1);
      onCheckTarget();
    });
    nextBtn.addActionListener(e -> {
      if (!setupRunning && lastProbe != null && lastProbe.allowsProceed()) {
        populateInstallConfirmCard();
        goToStep(2);
      }
    });
    consoleBtn.setVisible(false);
    consoleBtn.setEnabled(false);
    consoleBtn.addActionListener(e -> onOpenConsole());
    runSetupBtn.setEnabled(false);
    runSetupBtn.addActionListener(e -> onRunSetup());
    runGetReadyBtn.setVisible(false);
    runGetReadyBtn.addActionListener(e -> {
      if (this.onRunGetReady != null) {
        this.onRunGetReady.run();
      }
    });
    closeBtn.addActionListener(e -> handleCloseOrCancel());

    footer.add(backBtn);
    footer.add(checkTargetBtn);
    footer.add(nextBtn);
    footer.add(consoleBtn);
    footer.add(runSetupBtn);
    footer.add(runGetReadyBtn);
    footer.add(closeBtn);
    return footer;
  }

  private void wireInputListeners() {
    usbHostBtn.addActionListener(e -> hostField.setText("172.22.11.2"));
    wifiHostBtn.addActionListener(e -> hostField.setText("10.104.13.2"));
    browseBtn.addActionListener(e ->
        TrayDialogs.chooseFluxPkg(frame, "Select Clean STABLE Package", this.browseDir)
            .ifPresent(p -> {
              pkgField.setText(p.toAbsolutePath().toString());
              invalidateProbe();
            }));
    DocumentListener resetOnEdit =
        new DocumentListener() {
          @Override
          public void insertUpdate(DocumentEvent e) {
            invalidateProbe();
          }

          @Override
          public void removeUpdate(DocumentEvent e) {
            invalidateProbe();
          }

          @Override
          public void changedUpdate(DocumentEvent e) {
            invalidateProbe();
          }
        };
    robotBox.addActionListener(e -> {
      allowReplacementCheck.setSelected(false);
      invalidateProbe();
    });
    hostField.getDocument().addDocumentListener(resetOnEdit);
    pkgField.getDocument().addDocumentListener(resetOnEdit);
    skipSshCheck.addActionListener(e -> updateButtonStates());
    identityOnlyCheck.addActionListener(e -> {
      if (identityOnlyCheck.isSelected()) {
        pkgField.setText("");
      }
      invalidateProbe();
    });
    allowReplacementCheck.addActionListener(e -> invalidateProbe());
    mentorCommissioningCheck.addActionListener(e -> updateButtonStates());
    confirmTargetCheck.addActionListener(e -> updateButtonStates());
    mentorApprovalCheck.addActionListener(e -> updateButtonStates());
    refreshSavedBtn.addActionListener(e -> reloadSavedSession(true));
    startFreshBtn.addActionListener(e -> onStartFresh());
  }

  private void onStartFresh() {
    if (setupRunning) {
      return;
    }
    Optional<Path> archived = controller.setupStore().archiveAndClear("start-fresh");
    if (Files.isRegularFile(controller.setupStore().sessionFile())) {
      JOptionPane.showMessageDialog(
          frame,
          LocalFileSupport.REPORT_NOT_SAVED
              + ": could not archive prior setup history before starting fresh. Existing record was"
              + " kept.",
          LocalFileSupport.REPORT_NOT_SAVED,
          JOptionPane.ERROR_MESSAGE);
      return;
    }
    lastProbe = null;
    lastSession = null;
    activeAttemptId = "";
    lastObservedEffectiveCfg = "";
    lastObservedRecovery = "";
    confirmTargetCheck.setSelected(false);
    mentorApprovalCheck.setSelected(false);
    probeArea.setText(
        archived.isPresent()
            ? "Archived prior setup session ("
                + archived.get().getFileName()
                + "; history retained).\n"
            : "Started fresh setup session.\n");
    progressArea.setText("");
    doneLogArea.setText("");
    reloadSavedSession(false);
    updateButtonStates();
  }

  private void goToStep(int step) {
    currentStep = Math.max(0, Math.min(3, step));
    stepTitleLabel.setText(STEP_TITLES[currentStep]);
    String card =
        switch (currentStep) {
          case 0 -> CARD_PICK;
          case 1 -> CARD_CHECK;
          case 2 -> CARD_INSTALL;
          default -> CARD_DONE;
        };
    wizardCards.show(cardHost, card);
    if (currentStep == 2) {
      installSubCards.show(installBody, setupRunning ? INSTALL_SUB_RUNNING : INSTALL_SUB_CONFIRM);
    }
    updateButtonStates();
  }

  boolean isBusy() {
    return setupRunning;
  }

  /** Applies a new wizard request when idle; returns {@code false} if a setup is already active. */
  boolean setActiveRequest(String robotId, String host, String attemptId) {
    if (setupRunning) {
      return false;
    }
    boolean targetChanged = false;
    if (AttemptJournal.isSafeAttemptId(attemptId)) {
      this.activeAttemptId = attemptId.trim();
    }
    if (robotId != null && !robotId.isBlank()) {
      String norm = robotId.trim().toUpperCase(Locale.ROOT);
      if (FluxContracts.KNOWN_ROBOT_IDS.contains(norm)
          && !norm.equals(robotBox.getSelectedItem())) {
        robotBox.setSelectedItem(norm);
        targetChanged = true;
      }
    }
    if (host != null && !host.isBlank() && !host.trim().equals(hostField.getText().trim())) {
      hostField.setText(host.trim());
      targetChanged = true;
    }
    if (targetChanged) {
      invalidateProbe();
      goToStep(0);
    }
    return true;
  }

  boolean isOpen() {
    return frame.isDisplayable() && frame.isVisible();
  }

  void showAndPauseAutoDeploy() {
    boolean focus = shouldRequestFocusOnOpen(controller.isDriving());
    frame.setAutoRequestFocus(focus);
    if (isOpen()) {
      reloadSavedSession(false);
      updateButtonStates();
      if (focus) {
        frame.setState(Frame.NORMAL);
        frame.toFront();
        frame.requestFocus();
      }
      return;
    }
    autoDeployWasPausedBefore = controller.isAutoDeployPaused();
    if (!autoDeployWasPausedBefore) {
      applyAutoDeployPause(true);
    }
    closingHandled = false;
    lastProbe = null;
    confirmTargetCheck.setSelected(false);
    mentorApprovalCheck.setSelected(false);
    lastObservedEffectiveCfg = "";
    lastObservedRecovery = "";
    reloadSavedSession(true);
    goToStep(0);
    frame.setVisible(true);
    if (focus) {
      frame.setState(Frame.NORMAL);
      frame.toFront();
      frame.requestFocus();
    }
  }

  private void applyAutoDeployPause(boolean paused) {
    controller.setAutoDeployPaused(paused);
    if (setAutoDeployPausedUi != null) {
      setAutoDeployPausedUi.accept(paused);
    }
  }

  private void invalidateProbe() {
    if (lastProbe != null) {
      lastProbe = null;
      confirmTargetCheck.setSelected(false);
      mentorApprovalCheck.setSelected(false);
      updateButtonStates();
    }
  }

  private Optional<Path> parsePackagePathOrWarn() {
    String raw = pkgField.getText().trim();
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Path.of(raw));
    } catch (InvalidPathException ex) {
      JOptionPane.showMessageDialog(
          frame,
          "Invalid STABLE package path: " + ex.getMessage(),
          "Initialize Robot",
          JOptionPane.ERROR_MESSAGE);
      return null;
    }
  }

  private void onCheckTarget() {
    if (setupRunning) {
      return;
    }
    String robotId = (String) robotBox.getSelectedItem();
    String host = hostField.getText().trim();
    Optional<Path> pkgOpt = parsePackagePathOrWarn();
    if (pkgOpt == null) {
      goToStep(0);
      return;
    }
    setupRunning = true;
    confirmTargetCheck.setSelected(false);
    mentorApprovalCheck.setSelected(false);
    lastProbe = null;
    checkBadgeLabel.setText("Checking " + host + " (read-only)...");
    styleBadge(checkBadgeLabel, COLOR_AMBER_BG, COLOR_AMBER_FG);
    checkProgressBar.setVisible(true);
    checkProgressBar.setIndeterminate(true);
    checkProgressBar.setString("Checking robot...");
    checkTimingLabel.setVisible(true);
    checkTimingLabel.setText("Elapsed 0:00 · estimating...");
    checkRobotVal.setText(robotId + " (" + host + ")");
    checkStateVal.setText("Checking...");
    checkHeartbeatVal.setText("Checking...");
    checkSerialVal.setText("—");
    checkBuildVal.setText("—");
    checkRecoveryVal.setText("—");
    checkPkgVal.setText("—");
    checkHardwareVal.setText("—");
    checkExplainLabel.setText("");
    probeArea.setText("Checking " + host + " against physical label " + robotId + "...\n");
    updateButtonStates();
    progressTimer.start();
    try {
      RobotSetupStateStore.SetupMode mode =
          identityOnlyCheck.isSelected()
              ? RobotSetupStateStore.SetupMode.IDENTITY_ONLY
              : RobotSetupStateStore.SetupMode.FULL_STABLE;
      controller.submitProbeSetupTarget(
          robotId,
          host,
          pkgOpt.orElse(null),
          mode,
          allowReplacementCheck.isSelected(),
          res ->
              SwingUtilities.invokeLater(() -> {
                progressTimer.stop();
                setupRunning = false;
                lastProbe = res;
                renderProbeResult(res);
                reloadSavedSession(false);
                updateButtonStates();
              }));
    } catch (RuntimeException ex) {
      progressTimer.stop();
      setupRunning = false;
      checkProgressBar.setVisible(false);
      checkTimingLabel.setVisible(false);
      updateButtonStates();
      JOptionPane.showMessageDialog(
          frame,
          "Could not start target check: " + ex.getMessage(),
          "Initialize Robot",
          JOptionPane.ERROR_MESSAGE);
    }
  }

  private void renderProbeResult(TargetProbeResult res) {
    checkProgressBar.setVisible(false);
    checkTimingLabel.setVisible(false);
    checkBadgeLabel.setText(formatBadgeText(res));
    if (res.verdict() == TargetMatchVerdict.MATCH) {
      styleBadge(checkBadgeLabel, COLOR_GREEN_BG, COLOR_GREEN_FG);
    } else if (res.verdict() == TargetMatchVerdict.UNIDENTIFIED_VIRGIN
        || res.verdict() == TargetMatchVerdict.UNREACHABLE_NEEDS_SSH) {
      styleBadge(checkBadgeLabel, COLOR_AMBER_BG, COLOR_AMBER_FG);
    } else {
      styleBadge(checkBadgeLabel, COLOR_RED_BG, COLOR_RED_FG);
    }
    checkRobotVal.setText(res.intendedRobotId() + " (" + res.host() + ")");
    checkStateVal.setText(res.plainRobotState());
    checkHeartbeatVal.setText(res.plainHeartbeatState());
    checkSerialVal.setText(
        !res.hardwareSerial().isBlank()
            ? res.hardwareSerial()
            : (res.reachable() ? "Unknown (unreadable)" : "Not read"));
    checkBuildVal.setText(
        !res.currentCodeSummary().isBlank() ? res.currentCodeSummary() : "Not read");
    checkRecoveryVal.setText(
        !res.recoveryCopySummary().isBlank() ? res.recoveryCopySummary() : "Not read");
    checkPkgVal.setText(
        !res.packageFileName().isBlank()
            ? res.packageFileName() + (res.packageValid() ? " (valid)" : " (invalid)")
            : (identityOnlyCheck.isSelected() ? "None (identity only)" : "Missing"));
    RobotSetupStateStore.HardwareClearance hw =
        controller.setupStore().loadHardwareClearance(res.intendedRobotId());
    boolean hwCleared = hw.isClearedFor(res.intendedRobotId(), res.hardwareSerial());
    checkHardwareVal.setText(
        hwCleared
            ? "Cleared (" + hw.mentorName() + ")"
            : "Hardware hold (" + hw.status() + " — software repair cannot clear)");
    checkExplainLabel.setText(oneLineReason(res.explanation()));
    probeArea.setText(res.formatPlainSummary());
    probeArea.setCaretPosition(0);
    if (!res.effectiveConfigSummary().isBlank()) {
      lastObservedEffectiveCfg = res.effectiveConfigSummary();
    }
    if (!res.recoveryCopySummary().isBlank()) {
      lastObservedRecovery = res.recoveryCopySummary();
    }
  }

  private void populateInstallConfirmCard() {
    installSummaryArea.setText(
        buildInstallActionSummary(lastProbe, identityOnlyCheck.isSelected()));
    installSummaryArea.setCaretPosition(0);
    boolean needsConsole =
        lastProbe != null && lastProbe.requiresInteractiveSsh() && !skipSshCheck.isSelected();
    installSshHintLabel.setVisible(needsConsole);
    if (needsConsole) {
      installSshHintLabel.setText(
          "After installing the SSH key, click Back and re-check the robot before running setup.");
    }
    installSubCards.show(installBody, INSTALL_SUB_CONFIRM);
  }

  private void onRunSetup() {
    if (setupRunning || lastProbe == null || !lastProbe.allowsProceed()) {
      return;
    }
    String robotId = (String) robotBox.getSelectedItem();
    String host = hostField.getText().trim();
    Optional<Path> pkgOpt = parsePackagePathOrWarn();
    if (pkgOpt == null) {
      return;
    }
    setupRunning = true;
    lastObservedEffectiveCfg = lastProbe.effectiveConfigSummary();
    lastObservedRecovery = lastProbe.recoveryCopySummary();
    progressArea.setText("Starting guided setup for " + robotId + " @ " + host + "...\n");
    installStepLabel.setText("Step 1: Checking robot target...");
    installProgressBar.setIndeterminate(true);
    installProgressBar.setString("Starting...");
    installTimingLabel.setText("Elapsed 0:00 · estimating...");
    installSubCards.show(installBody, INSTALL_SUB_RUNNING);
    updateButtonStates();
    progressTimer.start();
    try {
      RobotSetupStateStore.SetupMode mode =
          identityOnlyCheck.isSelected()
              ? RobotSetupStateStore.SetupMode.IDENTITY_ONLY
              : RobotSetupStateStore.SetupMode.FULL_STABLE;
      String expectedSerial = lastProbe.hardwareSerial();
      controller.submitRunGuidedRobotSetup(
          robotId,
          host,
          pkgOpt.orElse(null),
          skipSshCheck.isSelected(),
          false,
          autoDeployWasPausedBefore,
          mode,
          allowReplacementCheck.isSelected(),
          expectedSerial,
          activeAttemptId,
          mentorApprovalCheck.isSelected(),
          mentorCommissioningCheck.isSelected(),
          line ->
              SwingUtilities.invokeLater(() -> {
                progressArea.append(line + "\n");
                progressArea.setCaretPosition(progressArea.getDocument().getLength());
                if (line.startsWith("Effective config : ")) {
                  lastObservedEffectiveCfg = line.substring("Effective config : ".length()).trim();
                } else if (line.startsWith("Recovery copy    : ")) {
                  lastObservedRecovery = line.substring("Recovery copy    : ".length()).trim();
                }
                reloadSavedSession(false);
                refreshProgressUi();
              }),
          session ->
              SwingUtilities.invokeLater(() -> {
                progressTimer.stop();
                setupRunning = false;
                lastSession = session;
                renderSession(session);
                populateDoneCard(session);
                goToStep(3);
              }),
          null,
          null);
    } catch (RuntimeException ex) {
      progressTimer.stop();
      setupRunning = false;
      installSubCards.show(installBody, INSTALL_SUB_CONFIRM);
      updateButtonStates();
      JOptionPane.showMessageDialog(
          frame,
          "Could not start guided setup: " + ex.getMessage(),
          "Initialize Robot",
          JOptionPane.ERROR_MESSAGE);
    }
  }

  private void populateDoneCard(SetupSession session) {
    SessionStatus st = session != null ? session.status() : SessionStatus.FAILED;
    doneBadgeLabel.setText(st.displayLabel());
    if (st == SessionStatus.COMPLETE) {
      doneBadgeLabel.setText("Setup verified — Run Get Ready next");
      styleBadge(doneBadgeLabel, COLOR_INFO_BG, COLOR_INFO_FG);
    } else if (st == SessionStatus.IDENTITY_ONLY_COMPLETE
        || st == SessionStatus.COMPLETE_UNVERIFIED) {
      styleBadge(doneBadgeLabel, COLOR_AMBER_BG, COLOR_AMBER_FG);
    } else {
      styleBadge(doneBadgeLabel, COLOR_RED_BG, COLOR_RED_FG);
    }
    String robotId =
        session != null && !session.intendedRobotId().isBlank()
            ? session.intendedRobotId()
            : String.valueOf(robotBox.getSelectedItem());
    String serial =
        session != null && !session.hardwareSerial().isBlank()
            ? session.hardwareSerial()
            : (lastProbe != null ? lastProbe.hardwareSerial() : "");
    doneRobotVal.setText(robotId + (serial.isBlank() ? "" : " (serial " + serial + ")"));
    doneBuildVal.setText(
        session != null && !session.seededVersion().isBlank()
            ? session.seededVersion()
            : (st == SessionStatus.IDENTITY_ONLY_COMPLETE
                ? "Identity only (no STABLE seeded)"
                : "Unverified"));
    doneConfigVal.setText(
        !lastObservedEffectiveCfg.isBlank() ? lastObservedEffectiveCfg : "See log");
    doneRecoveryVal.setText(!lastObservedRecovery.isBlank() ? lastObservedRecovery : "See log");
    doneMessageArea.setText(session != null ? session.lastMessage() : "");
    doneMessageArea.setCaretPosition(0);
    doneLogArea.setText(progressArea.getText());
    doneLogArea.setCaretPosition(0);
  }

  private void refreshProgressUi() {
    if (!setupRunning) {
      return;
    }
    ProgressSnapshot snap = controller.currentProgress();
    if (snap == null) {
      return;
    }
    if (currentStep == 1) {
      applySnapshotToBar(snap, checkProgressBar, null, checkTimingLabel);
    } else if (currentStep == 2) {
      applySnapshotToBar(snap, installProgressBar, installStepLabel, installTimingLabel);
    }
  }

  private static void applySnapshotToBar(
      ProgressSnapshot snap, JProgressBar bar, JLabel stepLbl, JLabel timingLbl) {
    if (stepLbl != null) {
      stepLbl.setText(snap.formatStepLine());
    }
    int pct = snap.overallPercent();
    if (snap.indeterminate() || pct < 0) {
      bar.setIndeterminate(true);
      bar.setString("Working...");
    } else {
      bar.setIndeterminate(false);
      bar.setValue(pct);
      bar.setString(pct + "%");
    }
    if (timingLbl != null) {
      timingLbl.setText(snap.formatTimingLine());
    }
  }

  private void onOpenConsole() {
    String host = hostField.getText().trim();
    Path displayJar = runningJarPath != null ? runningJarPath : Path.of("FluxTray.jar");
    Path javaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    try {
      if (TrayBootstrapConsole.isWindows() && runningJarPath != null) {
        TrayBootstrapConsole.launchInstallSshKeyInWindowsConsole(
            runningJarPath, host, controller.robotPlatform(), stateDir, activeAttemptId);
        notify.notify(
            "INFO",
            "Initialize Robot — Mentor SSH Prerequisite",
            "Opened mentor SSH access console for "
                + host
                + " (installs key only; no identity/package changes). Return to Step 2 and click '"
                + TrayLabels.BTN_CHECK_TARGET
                + "' again when finished.");
        return;
      }
      String cmd =
          TrayBootstrapConsole.formatInstallSshKeyCommand(
              javaExe, displayJar, host, controller.robotPlatform(), stateDir, activeAttemptId);
      TrayDialogs.showCopyableText(
          "Initialize Robot — Mentor SSH Prerequisite",
          "Run this mentor-only command in a terminal so SSH can prompt for the initial password"
              + " (installs the SSH key only; no robot identity, package, or backup changes run"
              + " here):\n\n"
              + cmd
              + "\n\nThen go Back and click '"
              + TrayLabels.BTN_CHECK_TARGET
              + "' again before initializing (auto-deploy remains paused).\n");
    } catch (Exception ex) {
      notify.notify("ERROR", "Initialize Robot Failed", ex.getMessage());
    }
  }

  private void handleCloseOrCancel() {
    if (setupRunning) {
      JOptionPane.showMessageDialog(
          frame,
          "Wait for the current target check or setup step to finish before closing.",
          "Initialize Robot",
          JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    progressTimer.stop();
    if (closingHandled) {
      frame.dispose();
      return;
    }
    closingHandled = true;
    controller.setupStore().load().ifPresent(s -> lastSession = s);
    boolean completed =
        lastSession != null
            && (lastSession.status() == SessionStatus.COMPLETE
                || lastSession.status() == SessionStatus.IDENTITY_ONLY_COMPLETE);
    if (!completed) {
      boolean stillPaused = controller.isAutoDeployPaused();
      if (!autoDeployWasPausedBefore && stillPaused) {
        Object[] choices = {"Keep Auto-Deploy Paused", "Resume Auto-Deploy"};
        int pick =
            JOptionPane.showOptionDialog(
                frame,
                RobotSetupStateStore.cancellationExplanation(false, true),
                "Setup Cancelled — Auto-Deploy Status",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.INFORMATION_MESSAGE,
                null,
                choices,
                choices[0]);
        stillPaused = (pick != JOptionPane.NO_OPTION);
        applyAutoDeployPause(stillPaused);
      } else {
        JOptionPane.showMessageDialog(
            frame,
            RobotSetupStateStore.cancellationExplanation(autoDeployWasPausedBefore, stillPaused),
            "Setup Cancelled — Auto-Deploy Status",
            JOptionPane.INFORMATION_MESSAGE);
      }
      controller.recordSetupCancelled(autoDeployWasPausedBefore, stillPaused);
    }
    frame.dispose();
  }

  private void reloadSavedSession(boolean populateInputs) {
    Optional<SetupSession> loaded = controller.setupStore().load();
    lastSession = loaded.orElse(null);
    if (loaded.isPresent()) {
      SetupSession s = loaded.get();
      if (populateInputs
          && s.status() != SessionStatus.COMPLETE
          && s.status() != SessionStatus.IDENTITY_ONLY_COMPLETE) {
        if (!s.intendedRobotId().isBlank()) {
          robotBox.setSelectedItem(s.intendedRobotId());
        }
        if (!s.host().isBlank()) {
          hostField.setText(s.host());
        }
        if (!s.stablePackagePath().isBlank()) {
          pkgField.setText(s.stablePackagePath());
        }
      }
      renderSession(s);
    } else {
      savedLineLabel.setText("No saved setup session yet.");
      resumeArea.setText("No saved setup session yet.\n");
      checklistArea.setText("");
    }
  }

  private void renderSession(SetupSession s) {
    savedLineLabel.setText(
        "Last saved: "
            + (s.intendedRobotId().isBlank() ? "(none)" : s.intendedRobotId())
            + " — "
            + s.status().displayLabel());
    resumeArea.setText(s.formatResumeSummary());
    resumeArea.setCaretPosition(0);
    checklistArea.setText(s.formatChecklist());
    checklistArea.setCaretPosition(0);
  }

  private void updateButtonStates() {
    boolean canProceed = lastProbe != null && lastProbe.allowsProceed();
    boolean needsConsole =
        lastProbe != null && lastProbe.requiresInteractiveSsh() && !skipSshCheck.isSelected();
    boolean completed =
        lastSession != null
            && (lastSession.status() == SessionStatus.COMPLETE
                || lastSession.status() == SessionStatus.IDENTITY_ONLY_COMPLETE);

    robotBox.setEnabled(!setupRunning);
    hostField.setEnabled(!setupRunning);
    usbHostBtn.setEnabled(!setupRunning);
    wifiHostBtn.setEnabled(!setupRunning);
    pkgField.setEnabled(!setupRunning && !identityOnlyCheck.isSelected());
    browseBtn.setEnabled(!setupRunning && !identityOnlyCheck.isSelected());
    skipSshCheck.setEnabled(!setupRunning);
    identityOnlyCheck.setEnabled(!setupRunning);
    allowReplacementCheck.setEnabled(!setupRunning);
    mentorCommissioningCheck.setEnabled(!setupRunning);
    startFreshBtn.setEnabled(!setupRunning && lastSession != null);
    refreshSavedBtn.setEnabled(!setupRunning);

    backBtn.setVisible(currentStep == 1 || currentStep == 2 || (currentStep == 3 && !completed));
    backBtn.setEnabled(!setupRunning);
    checkTargetBtn.setVisible(currentStep == 0 || currentStep == 1);
    checkTargetBtn.setEnabled(!setupRunning);
    nextBtn.setVisible(currentStep == 1);
    nextBtn.setEnabled(!setupRunning && canProceed);

    boolean needsMentorWriteApproval = lastProbe != null && !lastProbe.alreadyVerifiedStable();
    confirmTargetCheck.setEnabled(!setupRunning && canProceed);
    mentorApprovalCheck.setVisible(needsMentorWriteApproval);
    mentorApprovalCheck.setEnabled(!setupRunning && canProceed && needsMentorWriteApproval);
    consoleBtn.setVisible(currentStep == 2 && !setupRunning && needsConsole);
    consoleBtn.setEnabled(!setupRunning && needsConsole && confirmTargetCheck.isSelected());
    runSetupBtn.setVisible(currentStep == 2 && !setupRunning);
    runSetupBtn.setEnabled(
        !setupRunning
            && canProceed
            && !needsConsole
            && confirmTargetCheck.isSelected()
            && (!needsMentorWriteApproval || mentorApprovalCheck.isSelected()));
    runGetReadyBtn.setVisible(currentStep == 3 && completed && onRunGetReady != null);
    runGetReadyBtn.setEnabled(!setupRunning && completed && onRunGetReady != null);

    closeBtn.setText(
        (currentStep == 3 && completed) ? TrayLabels.BTN_DONE_CLOSE : TrayLabels.BTN_CANCEL_CLOSE);
    closeBtn.setEnabled(!setupRunning);
  }

  private void toggleSection(JToggleButton btn, Component content, String baseLabel) {
    boolean open = btn.isSelected();
    btn.setText(baseLabel + (open ? " ▾" : " ▸"));
    content.setVisible(open);
    frame.revalidate();
    frame.pack();
  }

  private static void styleBadge(JLabel badge, Color bg, Color fg) {
    badge.setOpaque(true);
    badge.setBackground(bg);
    badge.setForeground(fg);
    badge.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
    badge.setBorder(
        BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(fg, 1), BorderFactory.createEmptyBorder(8, 12, 8, 12)));
    badge.setAlignmentX(Component.LEFT_ALIGNMENT);
    badge.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
  }

  private static void configureReadOnly(JTextArea area, boolean mono) {
    area.setEditable(false);
    area.setFont(new Font(mono ? Font.MONOSPACED : Font.SANS_SERIF, Font.PLAIN, 12));
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
  }

  private static void addRow(
      JPanel panel, int row, String label, Component field, Component trailing) {
    GridBagConstraints lc = new GridBagConstraints();
    lc.gridx = 0;
    lc.gridy = row;
    lc.anchor = GridBagConstraints.WEST;
    lc.insets = new Insets(4, 4, 4, 8);
    panel.add(new JLabel(label), lc);

    GridBagConstraints fc = new GridBagConstraints();
    fc.gridx = 1;
    fc.gridy = row;
    fc.fill = GridBagConstraints.HORIZONTAL;
    fc.weightx = 1.0;
    fc.insets = new Insets(4, 0, 4, 4);
    panel.add(field, fc);

    if (trailing != null) {
      GridBagConstraints bc = new GridBagConstraints();
      bc.gridx = 2;
      bc.gridy = row;
      bc.insets = new Insets(4, 2, 4, 4);
      panel.add(trailing, bc);
    }
  }

  private static void addFactRow(JPanel panel, int row, String label, JLabel value) {
    GridBagConstraints lc = new GridBagConstraints();
    lc.gridx = 0;
    lc.gridy = row;
    lc.anchor = GridBagConstraints.WEST;
    lc.insets = new Insets(3, 6, 3, 12);
    JLabel k = new JLabel(label);
    k.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
    panel.add(k, lc);

    GridBagConstraints vc = new GridBagConstraints();
    vc.gridx = 1;
    vc.gridy = row;
    vc.anchor = GridBagConstraints.WEST;
    vc.weightx = 1.0;
    vc.insets = new Insets(3, 0, 3, 6);
    panel.add(value, vc);
  }
}
