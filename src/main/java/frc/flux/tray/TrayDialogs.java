package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxFig;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.filechooser.FileNameExtensionFilter;

/**
 * Always-on-top Swing dialogs used by {@link TrayUi} so prompts and full robot status reports do
 * not hide behind the Driver Station or get truncated by Windows toast notifications.
 */
final class TrayDialogs {

  record PromoteInput(Path targetConfigsDir, String author, String notes) {}

  record BootstrapInput(String robotId, String host, Path stablePackageZip) {}

  private static final int MAX_LOG_TAIL_BYTES = 16_384;

  private TrayDialogs() {}

  static void showCopyableText(String title, String body) {
    JDialog dialog = new JDialog((java.awt.Frame) null, title, false);
    dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    dialog.setAlwaysOnTop(true);

    JTextArea area = new JTextArea(body != null ? body : "");
    area.setEditable(false);
    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    area.setCaretPosition(0);
    area.setRows(16);
    area.setColumns(76);

    JButton copyBtn = new JButton("Copy");
    copyBtn.addActionListener(e ->
        Toolkit.getDefaultToolkit()
            .getSystemClipboard()
            .setContents(new StringSelection(area.getText()), null));
    JButton closeBtn = new JButton("Close");
    closeBtn.addActionListener(e -> dialog.dispose());

    JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
    buttons.add(copyBtn);
    buttons.add(closeBtn);

    dialog.setLayout(new BorderLayout(8, 8));
    dialog.add(new JScrollPane(area), BorderLayout.CENTER);
    dialog.add(buttons, BorderLayout.SOUTH);
    dialog.pack();
    dialog.setLocationRelativeTo(null);
    dialog.setVisible(true);
    dialog.toFront();
    dialog.requestFocus();
  }

  static Optional<Path> chooseFluxPkg(String title, Path initialDir) {
    return withAnchor(anchor -> chooseFluxPkg(anchor, title, initialDir));
  }

  private static Optional<Path> chooseFluxPkg(Component parent, String title, Path initialDir) {
    JFileChooser chooser = new JFileChooser(existingDir(initialDir).toFile());
    chooser.setDialogTitle(title);
    chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
    chooser.setFileFilter(
        new FileNameExtensionFilter("FLUX Robot Package (*.fluxpkg.zip, *.zip)", "zip"));
    return chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION
        ? Optional.of(chooser.getSelectedFile().toPath())
        : Optional.empty();
  }

  static Optional<Path> chooseDirectory(String title, Path initialDir) {
    return withAnchor(anchor -> chooseDirectory(anchor, title, initialDir));
  }

  static Optional<Path> chooseVideoFile(String title, Path initialDir) {
    return withAnchor(anchor -> {
      JFileChooser chooser = new JFileChooser(existingDir(initialDir).toFile());
      chooser.setDialogTitle(title);
      chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
      chooser.setFileFilter(
          new FileNameExtensionFilter(
              "Phone Video (*.mp4, *.mov, *.mkv, *.avi, *.webm, *.m4v)",
              "mp4",
              "mov",
              "mkv",
              "avi",
              "webm",
              "m4v"));
      return chooser.showOpenDialog(anchor) == JFileChooser.APPROVE_OPTION
          ? Optional.of(chooser.getSelectedFile().toPath())
          : Optional.empty();
    });
  }

  private static Optional<Path> chooseDirectory(Component parent, String title, Path initialDir) {
    JFileChooser chooser = new JFileChooser(existingDir(initialDir).toFile());
    chooser.setDialogTitle(title);
    chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
    chooser.setAcceptAllFileFilterUsed(false);
    return chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION
        ? Optional.of(chooser.getSelectedFile().toPath())
        : Optional.empty();
  }

  static boolean confirmAction(String title, String message, boolean warning) {
    return withAnchor(anchor -> {
      if (warning) {
        Object[] options = {"Yes", "No"};
        return JOptionPane.showOptionDialog(
                anchor,
                message,
                title,
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null,
                options,
                options[1])
            == 0;
      }
      int choice =
          JOptionPane.showConfirmDialog(
              anchor, message, title, JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
      return choice == JOptionPane.YES_OPTION;
    });
  }

  static Optional<FluxFig.Mode> chooseConfigPushMode(Path configDir) {
    Object[] options = {"PRODUCTION (locked STABLE)", "TUNING (live tuning)", "Cancel"};
    return withAnchor(anchor -> {
      String msg =
          "Push ALL CSV files in:\n"
              + configDir.toAbsolutePath()
              + "\n\nThis replaces the entire remote deploy/configs/ folder and restarts robot"
              + " code (~5 s).\nChoose mode:";
      int choice =
          JOptionPane.showOptionDialog(
              anchor,
              msg,
              "Push Config Folder",
              JOptionPane.YES_NO_CANCEL_OPTION,
              JOptionPane.WARNING_MESSAGE,
              null,
              options,
              options[2]);
      if (choice == 0) {
        return Optional.of(FluxFig.Mode.PRODUCTION);
      }
      if (choice == 1) {
        return Optional.of(FluxFig.Mode.TUNING);
      }
      return Optional.empty();
    });
  }

  static Optional<PromoteInput> promptPromoteTuning(Path defaultConfigsDir) {
    JTextField dirField = new JTextField(defaultConfigsDir.toAbsolutePath().toString(), 36);
    JTextField authorField = new JTextField("pit", 20);
    JTextField notesField = new JTextField("", 36);

    JPanel panel = new JPanel(new GridBagLayout());
    JButton browseBtn = new JButton("Browse...");
    browseBtn.addActionListener(e ->
        chooseDirectory(
                SwingUtilities.getWindowAncestor(panel),
                "Target Config Folder",
                parsePathOrFallback(dirField.getText(), defaultConfigsDir))
            .ifPresent(p -> dirField.setText(p.toAbsolutePath().toString())));

    addRow(panel, 0, "Config folder:", dirField, browseBtn);
    addRow(panel, 1, "Author (for releases.csv):", authorField, null);
    addRow(panel, 2, "Notes:", notesField, null);

    return withAnchor(anchor -> {
      int res =
          JOptionPane.showConfirmDialog(
              anchor,
              panel,
              "Save Live Tuning",
              JOptionPane.OK_CANCEL_OPTION,
              JOptionPane.PLAIN_MESSAGE);
      if (res != JOptionPane.OK_OPTION) {
        return Optional.empty();
      }
      String dirText = dirField.getText().trim();
      if (dirText.isEmpty()) {
        return Optional.empty();
      }
      Path targetDir;
      try {
        targetDir = Path.of(dirText);
      } catch (InvalidPathException ex) {
        JOptionPane.showMessageDialog(
            anchor,
            "Invalid folder path: " + ex.getMessage(),
            "Save Live Tuning",
            JOptionPane.ERROR_MESSAGE);
        return Optional.empty();
      }
      String author = authorField.getText().trim();
      if (author.isEmpty()) {
        author = "pit";
      }
      return Optional.of(new PromoteInput(targetDir, author, notesField.getText().trim()));
    });
  }

  static Optional<BootstrapInput> promptInitializeRobot(
      String defaultHost, Path defaultStablePkg, Path browseDir) {
    List<String> ids = new ArrayList<>(FluxContracts.KNOWN_ROBOT_IDS);
    ids.sort(Comparator.naturalOrder());
    JComboBox<String> robotBox = new JComboBox<>(ids.toArray(new String[0]));
    if (ids.contains("CHASSIS_3")) {
      robotBox.setSelectedItem("CHASSIS_3");
    }
    String hostInit = (defaultHost != null && !defaultHost.isBlank()) ? defaultHost : "172.22.11.2";
    JTextField hostField = new JTextField(hostInit, 24);
    String pkgInit = defaultStablePkg != null ? defaultStablePkg.toAbsolutePath().toString() : "";
    JTextField pkgField = new JTextField(pkgInit, 36);

    JPanel panel = new JPanel(new GridBagLayout());
    JButton browseBtn = new JButton("Browse...");
    browseBtn.addActionListener(e ->
        chooseFluxPkg(
                SwingUtilities.getWindowAncestor(panel),
                "Select STABLE Package (Optional)",
                browseDir)
            .ifPresent(p -> pkgField.setText(p.toAbsolutePath().toString())));

    addRow(panel, 0, "Robot ID:", robotBox, null);
    addRow(panel, 1, "Robot host / IP:", hostField, null);
    addRow(panel, 2, "STABLE ZIP (optional):", pkgField, browseBtn);
    GridBagConstraints note = new GridBagConstraints();
    note.gridx = 0;
    note.gridy = 3;
    note.gridwidth = 3;
    note.anchor = GridBagConstraints.WEST;
    note.insets = new Insets(6, 4, 2, 4);
    panel.add(
        new JLabel(
            "Opens a console window so you can press Enter if SSH asks for a password."
                + " Auto-deploy will pause automatically while initializing."),
        note);

    return withAnchor(anchor -> {
      int res =
          JOptionPane.showConfirmDialog(
              anchor,
              panel,
              "Initialize Robot",
              JOptionPane.OK_CANCEL_OPTION,
              JOptionPane.PLAIN_MESSAGE);
      if (res != JOptionPane.OK_OPTION) {
        return Optional.empty();
      }
      String selectedId = (String) robotBox.getSelectedItem();
      String host = hostField.getText().trim();
      String pkgText = pkgField.getText().trim();
      Path pkg = null;
      if (!pkgText.isEmpty()) {
        try {
          pkg = Path.of(pkgText);
        } catch (InvalidPathException ex) {
          JOptionPane.showMessageDialog(
              anchor,
              "Invalid package path: " + ex.getMessage(),
              "Initialize Robot",
              JOptionPane.ERROR_MESSAGE);
          return Optional.empty();
        }
      }
      return Optional.of(new BootstrapInput(selectedId, host, pkg));
    });
  }

  static void openLogFile(Path logFile) {
    if (logFile == null || !Files.isRegularFile(logFile)) {
      showCopyableText("FluxTray Log", "Log file does not exist yet: " + logFile);
      return;
    }
    try {
      if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
        Desktop.getDesktop().open(logFile.toFile());
        return;
      }
    } catch (Exception ignored) {
    }
    showCopyableText("FluxTray Log", readTail(logFile, MAX_LOG_TAIL_BYTES));
  }

  private static void addRow(
      JPanel panel, int row, String label, java.awt.Component field, JButton trailing) {
    GridBagConstraints lc = new GridBagConstraints();
    lc.gridx = 0;
    lc.gridy = row;
    lc.anchor = GridBagConstraints.WEST;
    lc.insets = new Insets(4, 4, 4, 6);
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
      bc.insets = new Insets(4, 0, 4, 4);
      panel.add(trailing, bc);
    }
  }

  private static <T> T withAnchor(Function<JDialog, T> action) {
    JDialog anchor = new JDialog();
    anchor.setUndecorated(true);
    anchor.setAlwaysOnTop(true);
    anchor.setLocationRelativeTo(null);
    anchor.setSize(0, 0);
    anchor.setVisible(true);
    anchor.toFront();
    anchor.requestFocus();
    try {
      return action.apply(anchor);
    } finally {
      anchor.dispose();
    }
  }

  private static Path existingDir(Path candidate) {
    if (candidate != null && Files.isDirectory(candidate)) {
      return candidate;
    }
    if (candidate != null
        && candidate.getParent() != null
        && Files.isDirectory(candidate.getParent())) {
      return candidate.getParent();
    }
    return Path.of(System.getProperty("user.home", "."));
  }

  private static Path parsePathOrFallback(String raw, Path fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      return Path.of(raw.trim());
    } catch (InvalidPathException ex) {
      return fallback;
    }
  }

  private static String readTail(Path file, int maxBytes) {
    try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
      long len = raf.length();
      int count = (int) Math.min(len, maxBytes);
      raf.seek(len - count);
      byte[] buf = new byte[count];
      raf.readFully(buf);
      return new String(buf, StandardCharsets.UTF_8);
    } catch (IOException ex) {
      return "Failed to read " + file + ": " + ex.getMessage();
    }
  }
}
