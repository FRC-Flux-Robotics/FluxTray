package frc.flux.tray;

import frc.flux.tray.RobotSetupStateStore.SessionStatus;
import frc.flux.tray.RobotSetupStateStore.SetupSession;
import frc.flux.tray.RobotSetupStateStore.SetupStep;
import frc.flux.tray.RobotSetupStateStore.TargetProbeResult;
import frc.lib.fluxfig.FluxContracts;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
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
import java.util.Optional;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * Non-focus-stealing guided wizard for first robot setup and controller replacement ({@code
 * TRAY-UX-08}). Confirms physical label vs detected target and optional STABLE package before any
 * write, persists every verified step, surfaces explicit mentor-only steps, and explains the
 * auto-deploy pause state on cancellation or closure.
 */
final class RobotSetupDialog {

  private final TrayController controller;
  private final Path runningJarPath;
  private final Path stateDir;
  private final Path browseDir;
  private final Consumer<Boolean> setAutoDeployPausedUi;
  private final DriveWatcher.NotificationSink notify;

  private final JDialog dialog;
  private final JTextArea resumeArea = new JTextArea(4, 68);
  private final JComboBox<String> robotBox;
  private final JTextField hostField = new JTextField(22);
  private final JTextField pkgField = new JTextField(34);
  private final JCheckBox skipSshCheck = new JCheckBox("Skip SSH key step (already configured)");
  private final JCheckBox identityOnlyCheck =
      new JCheckBox(
          "Identity & SSH key only (mentor/advanced — no STABLE install or restore copy)");
  private final JCheckBox allowReplacementCheck =
      new JCheckBox("Supervised controller replacement (mentor — allow new/unregistered serial)");
  private final JButton checkTargetBtn = new JButton(TrayLabels.BTN_CHECK_TARGET);
  private final JTextArea probeArea = new JTextArea(9, 68);
  private final JCheckBox confirmTargetCheck =
      new JCheckBox(
          "I confirmed the physical robot label and serial match, and the robot is on blocks /"
              + " Disabled.");
  private final JButton runSetupBtn = new JButton(TrayLabels.BTN_RUN_GUIDED_SETUP);
  private final JButton consoleBtn = new JButton(TrayLabels.BTN_OPEN_SSH_CONSOLE);
  private final JButton refreshSavedBtn = new JButton(TrayLabels.BTN_REFRESH_SAVED);
  private final JButton startFreshBtn = new JButton(TrayLabels.BTN_START_FRESH);
  private final JButton closeBtn = new JButton(TrayLabels.BTN_CANCEL_CLOSE);
  private final JTextArea checklistArea = new JTextArea(6, 34);
  private final JTextArea progressArea = new JTextArea(8, 52);

  private boolean autoDeployWasPausedBefore = false;
  private boolean setupRunning = false;
  private boolean closingHandled = false;
  private TargetProbeResult lastProbe = null;
  private SetupSession lastSession = null;
  private String activeAttemptId = "";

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
    this.controller = controller;
    this.runningJarPath = runningJarPath;
    this.stateDir = stateDir;
    this.browseDir = browseDir;
    this.activeAttemptId =
        AttemptJournal.isSafeAttemptId(initialAttemptId) ? initialAttemptId.trim() : "";
    this.setAutoDeployPausedUi = setAutoDeployPausedUi;
    this.notify = notify != null ? notify : (lvl, t, m) -> {};

    List<String> ids = new ArrayList<>(FluxContracts.KNOWN_ROBOT_IDS);
    ids.sort(Comparator.naturalOrder());
    this.robotBox = new JComboBox<>(ids.toArray(new String[0]));
    if (initialRobotId != null && !initialRobotId.isBlank()) {
      String norm = initialRobotId.trim().toUpperCase(java.util.Locale.ROOT);
      if (ids.contains(norm)) {
        robotBox.setSelectedItem(norm);
      } else if (ids.contains("CHASSIS_3")) {
        robotBox.setSelectedItem("CHASSIS_3");
      }
    } else if (ids.contains("CHASSIS_3")) {
      robotBox.setSelectedItem("CHASSIS_3");
    }

    dialog = new JDialog((java.awt.Frame) null, TrayLabels.DIALOG_SETUP_TITLE, false);
    dialog.setAutoRequestFocus(false);
    dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
    dialog.addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosing(WindowEvent e) {
            handleCloseOrCancel();
          }
        });

    JPanel root = new JPanel(new BorderLayout(8, 8));
    root.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));

    JPanel topStack = new JPanel();
    topStack.setLayout(new BoxLayout(topStack, BoxLayout.Y_AXIS));

    JLabel banner =
        new JLabel(
            "Auto-deploy is paused while initializing. Wrong target stops before any write.");
    banner.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
    banner.setForeground(new Color(0x92, 0x40, 0x0E));
    banner.setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
    topStack.add(banner);

    configureReadOnly(resumeArea);
    JPanel resumePanel = new JPanel(new BorderLayout(6, 4));
    resumePanel.setBorder(BorderFactory.createTitledBorder("Saved Setup Progress"));
    resumePanel.add(new JScrollPane(resumeArea), BorderLayout.CENTER);
    JPanel resumeBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
    refreshSavedBtn.addActionListener(e -> reloadSavedSession(true));
    startFreshBtn.addActionListener(e -> {
      if (setupRunning) {
        return;
      }
      Optional<Path> archived = controller.setupStore().archiveAndClear("start-fresh");
      if (Files.isRegularFile(controller.setupStore().sessionFile())) {
        JOptionPane.showMessageDialog(
            dialog,
            LocalFileSupport.REPORT_NOT_SAVED
                + ": could not archive prior setup history before starting fresh. Existing record"
                + " was kept.",
            LocalFileSupport.REPORT_NOT_SAVED,
            JOptionPane.ERROR_MESSAGE);
        return;
      }
      lastProbe = null;
      lastSession = null;
      activeAttemptId = "";
      confirmTargetCheck.setSelected(false);
      probeArea.setText(
          archived.isPresent()
              ? "Archived prior setup session ("
                  + archived.get().getFileName()
                  + "; history retained). Click 'Check Target' to inspect robot.\n"
              : "Started fresh setup session. Click 'Check Target' to inspect robot.\n");
      progressArea.setText("");
      reloadSavedSession(false);
      updateButtonStates();
    });
    resumeBtns.add(refreshSavedBtn);
    resumeBtns.add(startFreshBtn);
    resumePanel.add(resumeBtns, BorderLayout.SOUTH);
    resumePanel.setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
    topStack.add(resumePanel);

    JPanel form = new JPanel(new GridBagLayout());
    form.setBorder(BorderFactory.createTitledBorder("Target & STABLE Package"));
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
    JButton browseBtn = new JButton("Browse...");
    browseBtn.addActionListener(e ->
        TrayDialogs.chooseFluxPkg(dialog, "Select Clean STABLE Package", this.browseDir)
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

    addRow(form, 0, "Physical robot label:", robotBox, null);
    addRow(form, 1, "Controller host / IP:", hostField, checkTargetBtn);
    addRow(form, 2, "STABLE ZIP (required):", pkgField, browseBtn);
    GridBagConstraints sc = new GridBagConstraints();
    sc.gridx = 0;
    sc.gridy = 3;
    sc.gridwidth = 3;
    sc.anchor = GridBagConstraints.WEST;
    form.add(skipSshCheck, sc);
    GridBagConstraints ic = new GridBagConstraints();
    ic.gridx = 0;
    ic.gridy = 4;
    ic.gridwidth = 3;
    ic.fill = GridBagConstraints.HORIZONTAL;
    ic.anchor = GridBagConstraints.WEST;
    JPanel mentorOpts = new JPanel();
    mentorOpts.setLayout(new BoxLayout(mentorOpts, BoxLayout.Y_AXIS));
    mentorOpts.setBorder(
        BorderFactory.createTitledBorder("Mentor-Only Options (Leave Unchecked for Students)"));
    mentorOpts.add(identityOnlyCheck);
    mentorOpts.add(allowReplacementCheck);
    form.add(mentorOpts, ic);
    form.setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
    topStack.add(form);

    root.add(topStack, BorderLayout.NORTH);

    JPanel center = new JPanel(new BorderLayout(6, 6));
    configureReadOnly(probeArea);
    probeArea.setText(
        "Click 'Check Target' to compare your physical robot label against the controller.\n");
    JPanel probePanel = new JPanel(new BorderLayout(4, 4));
    probePanel.setBorder(BorderFactory.createTitledBorder("Target Verification (Read-Only)"));
    probePanel.add(new JScrollPane(probeArea), BorderLayout.CENTER);
    confirmTargetCheck.setEnabled(false);
    confirmTargetCheck.addActionListener(e -> updateButtonStates());
    probePanel.add(confirmTargetCheck, BorderLayout.SOUTH);
    center.add(probePanel, BorderLayout.NORTH);

    JPanel statusSplit = new JPanel(new BorderLayout(6, 0));
    configureReadOnly(checklistArea);
    JPanel checkPanel = new JPanel(new BorderLayout());
    checkPanel.setBorder(BorderFactory.createTitledBorder("Verified Steps"));
    checkPanel.add(new JScrollPane(checklistArea), BorderLayout.CENTER);
    statusSplit.add(checkPanel, BorderLayout.WEST);

    configureReadOnly(progressArea);
    JPanel logPanel = new JPanel(new BorderLayout());
    logPanel.setBorder(BorderFactory.createTitledBorder("Live Progress"));
    logPanel.add(new JScrollPane(progressArea), BorderLayout.CENTER);
    statusSplit.add(logPanel, BorderLayout.CENTER);
    center.add(statusSplit, BorderLayout.CENTER);

    JTextArea mentorArea = new JTextArea(4, 68);
    configureReadOnly(mentorArea);
    StringBuilder mb = new StringBuilder();
    for (String item : RobotSetupStateStore.explicitMentorSteps()) {
      mb.append("- ").append(item).append('\n');
    }
    mentorArea.setText(mb.toString());
    mentorArea.setCaretPosition(0);
    JPanel mentorPanel = new JPanel(new BorderLayout());
    mentorPanel.setBorder(BorderFactory.createTitledBorder("Explicit Mentor-Only Steps"));
    mentorPanel.add(new JScrollPane(mentorArea), BorderLayout.CENTER);
    center.add(mentorPanel, BorderLayout.SOUTH);

    root.add(center, BorderLayout.CENTER);

    JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT));
    checkTargetBtn.addActionListener(e -> onCheckTarget());
    runSetupBtn.setEnabled(false);
    runSetupBtn.addActionListener(e -> onRunSetup());
    consoleBtn.setEnabled(false);
    consoleBtn.addActionListener(e -> onOpenConsole());
    closeBtn.addActionListener(e -> handleCloseOrCancel());
    footer.add(consoleBtn);
    footer.add(runSetupBtn);
    footer.add(closeBtn);
    root.add(footer, BorderLayout.SOUTH);

    dialog.setContentPane(root);
    dialog.pack();
    dialog.setLocationRelativeTo(null);
  }

  void setActiveRequest(String robotId, String host, String attemptId) {
    if (setupRunning) {
      return;
    }
    if (AttemptJournal.isSafeAttemptId(attemptId)) {
      this.activeAttemptId = attemptId.trim();
    }
    if (robotId != null && !robotId.isBlank()) {
      String norm = robotId.trim().toUpperCase(java.util.Locale.ROOT);
      if (FluxContracts.KNOWN_ROBOT_IDS.contains(norm)) {
        robotBox.setSelectedItem(norm);
      }
    }
    if (host != null && !host.isBlank()) {
      hostField.setText(host.trim());
    }
  }

  boolean isOpen() {
    return dialog.isDisplayable() && dialog.isVisible();
  }

  void showAndPauseAutoDeploy() {
    if (isOpen()) {
      reloadSavedSession(false);
      updateButtonStates();
      if (!controller.isDriving()) {
        dialog.toFront();
      }
      return;
    }
    autoDeployWasPausedBefore = controller.isAutoDeployPaused();
    if (!autoDeployWasPausedBefore) {
      applyAutoDeployPause(true);
    }
    closingHandled = false;
    reloadSavedSession(true);
    updateButtonStates();
    dialog.setVisible(true);
    if (!controller.isDriving()) {
      dialog.toFront();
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
          dialog,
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
      return;
    }
    setupRunning = true;
    confirmTargetCheck.setSelected(false);
    lastProbe = null;
    probeArea.setText("Checking " + host + " against physical label " + robotId + "...\n");
    updateButtonStates();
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
                setupRunning = false;
                lastProbe = res;
                probeArea.setText(res.formatPlainSummary());
                probeArea.setCaretPosition(0);
                reloadSavedSession(false);
                updateButtonStates();
              }));
    } catch (RuntimeException ex) {
      setupRunning = false;
      updateButtonStates();
      JOptionPane.showMessageDialog(
          dialog,
          "Could not start target check: " + ex.getMessage(),
          "Initialize Robot",
          JOptionPane.ERROR_MESSAGE);
    }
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
    progressArea.setText("Starting guided setup for " + robotId + " @ " + host + "...\n");
    updateButtonStates();
    try {
      RobotSetupStateStore.SetupMode mode =
          identityOnlyCheck.isSelected()
              ? RobotSetupStateStore.SetupMode.IDENTITY_ONLY
              : RobotSetupStateStore.SetupMode.FULL_STABLE;
      String expectedSerial = lastProbe != null ? lastProbe.hardwareSerial() : null;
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
          line ->
              SwingUtilities.invokeLater(() -> {
                progressArea.append(line + "\n");
                progressArea.setCaretPosition(progressArea.getDocument().getLength());
                reloadSavedSession(false);
              }),
          session ->
              SwingUtilities.invokeLater(() -> {
                setupRunning = false;
                lastSession = session;
                renderSession(session);
                updateButtonStates();
              }));
    } catch (RuntimeException ex) {
      setupRunning = false;
      updateButtonStates();
      JOptionPane.showMessageDialog(
          dialog,
          "Could not start guided setup: " + ex.getMessage(),
          "Initialize Robot",
          JOptionPane.ERROR_MESSAGE);
    }
  }

  private void onOpenConsole() {
    String robotId = (String) robotBox.getSelectedItem();
    String host = hostField.getText().trim();
    Optional<Path> pkgOpt = parsePackagePathOrWarn();
    if (pkgOpt == null) {
      return;
    }
    Path pkg = pkgOpt.orElse(null);
    Path displayJar = runningJarPath != null ? runningJarPath : Path.of("FluxTray.jar");
    Path javaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    boolean identityOnly = identityOnlyCheck.isSelected();
    boolean allowReplacement = allowReplacementCheck.isSelected();
    String expectedSerial =
        (lastProbe != null && !lastProbe.hardwareSerial().isBlank())
            ? lastProbe.hardwareSerial()
            : null;
    try {
      if (TrayBootstrapConsole.isWindows() && runningJarPath != null) {
        TrayBootstrapConsole.launchInWindowsConsole(
            runningJarPath,
            robotId,
            host,
            controller.robotPlatform(),
            pkg,
            stateDir,
            controller.hubDir(),
            controller.logsDir(),
            controller.dsLogDir(),
            expectedSerial,
            activeAttemptId,
            identityOnly,
            allowReplacement);
        notify.notify(
            "INFO",
            "Initialize Robot",
            "Opened mentor SSH console for "
                + robotId
                + " ("
                + host
                + "). Click 'Refresh Saved Progress' when finished.");
        return;
      }
      String cmd =
          TrayBootstrapConsole.formatDisplayCommand(
              javaExe,
              displayJar,
              robotId,
              host,
              controller.robotPlatform(),
              pkg,
              stateDir,
              controller.hubDir(),
              controller.logsDir(),
              controller.dsLogDir(),
              expectedSerial,
              activeAttemptId,
              identityOnly,
              allowReplacement);
      TrayDialogs.showCopyableText(
          "Initialize Robot — Mentor SSH Console",
          "Run this command in a terminal so SSH can prompt for the initial password:\n\n"
              + cmd
              + "\n\nThen click 'Refresh Saved Progress' (auto-deploy remains paused).\n");
    } catch (Exception ex) {
      notify.notify("ERROR", "Initialize Robot Failed", ex.getMessage());
    }
  }

  private void handleCloseOrCancel() {
    if (setupRunning) {
      JOptionPane.showMessageDialog(
          dialog,
          "Wait for the current target check or setup step to finish before closing.",
          "Initialize Robot",
          JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    if (closingHandled) {
      dialog.dispose();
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
                dialog,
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
            dialog,
            RobotSetupStateStore.cancellationExplanation(autoDeployWasPausedBefore, stillPaused),
            "Setup Cancelled — Auto-Deploy Status",
            JOptionPane.INFORMATION_MESSAGE);
      }
      controller.recordSetupCancelled(autoDeployWasPausedBefore, stillPaused);
    }
    dialog.dispose();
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
      resumeArea.setText("No saved setup session yet.\n");
      checklistArea.setText(
          new SetupSession(
                  "",
                  "",
                  "",
                  pkgField.getText().trim(),
                  SetupStep.NOT_STARTED,
                  SessionStatus.IDLE,
                  "",
                  "",
                  "",
                  "",
                  0L,
                  false,
                  false)
              .formatChecklist());
    }
  }

  private void renderSession(SetupSession s) {
    resumeArea.setText(s.formatResumeSummary());
    resumeArea.setCaretPosition(0);
    checklistArea.setText(s.formatChecklist());
    checklistArea.setCaretPosition(0);
    closeBtn.setText(
        (s.status() == SessionStatus.COMPLETE || s.status() == SessionStatus.IDENTITY_ONLY_COMPLETE)
            ? TrayLabels.BTN_DONE_CLOSE
            : TrayLabels.BTN_CANCEL_CLOSE);
  }

  private void updateButtonStates() {
    boolean canProceed = lastProbe != null && lastProbe.allowsProceed();
    boolean needsConsole =
        lastProbe != null && lastProbe.requiresInteractiveSsh() && !skipSshCheck.isSelected();
    checkTargetBtn.setEnabled(!setupRunning);
    robotBox.setEnabled(!setupRunning);
    hostField.setEnabled(!setupRunning);
    pkgField.setEnabled(!setupRunning && !identityOnlyCheck.isSelected());
    skipSshCheck.setEnabled(!setupRunning);
    identityOnlyCheck.setEnabled(!setupRunning);
    allowReplacementCheck.setEnabled(!setupRunning);
    confirmTargetCheck.setEnabled(!setupRunning && canProceed);
    runSetupBtn.setEnabled(
        !setupRunning && canProceed && !needsConsole && confirmTargetCheck.isSelected());
    consoleBtn.setEnabled(!setupRunning && needsConsole && confirmTargetCheck.isSelected());
    startFreshBtn.setEnabled(!setupRunning && lastSession != null);
    refreshSavedBtn.setEnabled(!setupRunning);
    closeBtn.setEnabled(!setupRunning);
  }

  private static void configureReadOnly(JTextArea area) {
    area.setEditable(false);
    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
  }

  private static void addRow(
      JPanel panel, int row, String label, java.awt.Component field, JButton trailing) {
    GridBagConstraints lc = new GridBagConstraints();
    lc.gridx = 0;
    lc.gridy = row;
    lc.anchor = GridBagConstraints.WEST;
    lc.insets = new Insets(3, 4, 3, 6);
    panel.add(new JLabel(label), lc);

    GridBagConstraints fc = new GridBagConstraints();
    fc.gridx = 1;
    fc.gridy = row;
    fc.fill = GridBagConstraints.HORIZONTAL;
    fc.weightx = 1.0;
    fc.insets = new Insets(3, 0, 3, 4);
    panel.add(field, fc);

    if (trailing != null) {
      GridBagConstraints bc = new GridBagConstraints();
      bc.gridx = 2;
      bc.gridy = row;
      bc.insets = new Insets(3, 2, 3, 4);
      panel.add(trailing, bc);
    }
  }
}
