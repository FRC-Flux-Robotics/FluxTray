package frc.flux.tray;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Shared local-disk durability, ZIP integrity readback, and secret/path sanitization helpers used
 * by {@link AttemptJournal}, {@link ProblemReportStore}, {@link RunReceiptStore}, and {@link
 * RunPullPipeline}.
 */
final class LocalFileSupport {

  /** Testable write port so full-disk and unwritable-path handling can be verified cleanly. */
  interface WritePort {
    void writeStringAtomic(Path target, String content, boolean fsync) throws IOException;

    void appendLine(Path target, String line, boolean fsync) throws IOException;

    void createDirectories(Path dir) throws IOException;
  }

  static final WritePort DEFAULT_WRITER =
      new WritePort() {
        @Override
        public void writeStringAtomic(Path target, String content, boolean fsync)
            throws IOException {
          LocalFileSupport.writeStringAtomic(target, content, fsync);
        }

        @Override
        public void appendLine(Path target, String line, boolean fsync) throws IOException {
          LocalFileSupport.appendLine(target, line, fsync);
        }

        @Override
        public void createDirectories(Path dir) throws IOException {
          if (dir != null) {
            Files.createDirectories(dir);
          }
        }
      };

  static final String REPORT_NOT_SAVED = "Report not saved";

  private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[;\\d]*[ -/]*[@-~]");
  private static final Pattern PEM_KEY_LINE =
      Pattern.compile(
          "(?i)-----\\s*(BEGIN|END)\\s+[A-Z0-9 ]*(PRIVATE|PUBLIC|RSA|EC|OPENSSH)\\s*KEY-----");
  private static final Pattern SSH_KEY_BLOB =
      Pattern.compile("(ssh-(rsa|ed25519|dss)|ecdsa-sha2-\\S+|sk-ssh-\\S+)\\s+[A-Za-z0-9+/=]{16,}");
  private static final Pattern SECRET_ASSIGNMENT =
      Pattern.compile(
          "(?i)\\b(password|passwd|passphrase|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|credential|authorization)\\s*([=:])\\s*\\S+");
  private static final Pattern KNOWN_TOKEN =
      Pattern.compile(
          "\\b(gh[pousr]_[A-Za-z0-9_]{10,}|github_pat_[A-Za-z0-9_]{10,}|AIza[0-9A-Za-z_-]{20,}|sk-[A-Za-z0-9]{16,})\\b");
  private static final Pattern BEARER_TOKEN =
      Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}");
  private static final Pattern PROMPT_LINE =
      Pattern.compile(
          "(?i)(^|\\s)(enter\\s+(passphrase|password|pin)|password\\s*:|passphrase\\s*:|are you"
              + " sure you want to continue connecting)");
  private static final Pattern WIN_USER_PATH =
      Pattern.compile("(?i)[A-Z]:\\\\Users\\\\[^\\\\\\s\"']+");
  private static final Pattern POSIX_USER_PATH =
      Pattern.compile("(/home|/Users|/var/home)/[^/\\s\"']+");

  private static final Set<String> MEDIA_EXTENSIONS =
      Set.of(
          ".wav", ".mp3", ".ogg", ".flac", ".m4a", ".aac", ".mp4", ".mov", ".avi", ".mkv", ".webm",
          ".jpg", ".jpeg", ".png", ".gif", ".bmp", ".heic");

  private LocalFileSupport() {}

  static void writeStringAtomic(Path target, String content, boolean fsync) throws IOException {
    Path parent = target.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
    byte[] bytes = (content != null ? content : "").getBytes(StandardCharsets.UTF_8);
    try (FileChannel ch =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      ByteBuffer buf = ByteBuffer.wrap(bytes);
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      if (fsync) {
        ch.force(true);
      }
    }
    try {
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  static void appendLine(Path target, String line, boolean fsync) throws IOException {
    Path parent = target.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    byte[] bytes = ((line != null ? line : "") + "\n").getBytes(StandardCharsets.UTF_8);
    try (FileChannel ch =
        FileChannel.open(
            target,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      ByteBuffer buf = ByteBuffer.wrap(bytes);
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      if (fsync) {
        ch.force(true);
      }
    }
  }

  static String sha256Hex(Path file) throws IOException {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[16 * 1024];
      try (InputStream in = Files.newInputStream(file)) {
        int n;
        while ((n = in.read(buf)) >= 0) {
          if (n > 0) {
            md.update(buf, 0, n);
          }
        }
      }
      byte[] digest = md.digest();
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        sb.append(String.format(Locale.ROOT, "%02x", b));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Reopens a published ZIP file, reads every entry to verify CRC32 integrity, checks required
   * entry names (when supplied), and confirms the SHA-256 matches {@code expectedSha256}.
   */
  static void verifyZipReadableAndSha(
      Path zipFile, String expectedSha256, Collection<String> requiredEntries) throws IOException {
    if (zipFile == null || !Files.isRegularFile(zipFile)) {
      throw new IOException("Published ZIP is missing: " + zipFile);
    }
    if (Files.size(zipFile) <= 0L) {
      throw new IOException("Published ZIP is empty: " + zipFile);
    }
    if (expectedSha256 != null && !expectedSha256.isBlank()) {
      String actualSha = sha256Hex(zipFile);
      if (!expectedSha256.equalsIgnoreCase(actualSha)) {
        throw new IOException(
            "Published ZIP SHA-256 mismatch for "
                + zipFile.getFileName()
                + " (expected "
                + expectedSha256
                + ", got "
                + actualSha
                + ")");
      }
    }
    Set<String> seen = new LinkedHashSet<>();
    byte[] buf = new byte[8 * 1024];
    try (ZipFile zf = new ZipFile(zipFile.toFile(), StandardCharsets.UTF_8)) {
      Enumeration<? extends ZipEntry> entries = zf.entries();
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        seen.add(entry.getName());
        if (!entry.isDirectory()) {
          try (InputStream in = zf.getInputStream(entry)) {
            while (in.read(buf) >= 0) {
              // Drain stream so ZipFile validates CRC32 and decompression end-to-end.
            }
          }
        }
      }
    } catch (IOException ex) {
      throw new IOException("Published ZIP failed integrity verification: " + ex.getMessage(), ex);
    }
    if (seen.isEmpty()) {
      throw new IOException("Published ZIP contains zero entries: " + zipFile.getFileName());
    }
    if (requiredEntries != null) {
      for (String req : requiredEntries) {
        if (!seen.contains(req)) {
          throw new IOException(
              "Published ZIP missing required entry '" + req + "' in " + zipFile.getFileName());
        }
      }
    }
  }

  static boolean isExcludedMediaFile(String fileName) {
    if (fileName == null) {
      return false;
    }
    String lower = fileName.toLowerCase(Locale.ROOT);
    for (String ext : MEDIA_EXTENSIONS) {
      if (lower.endsWith(ext)) {
        return true;
      }
    }
    return false;
  }

  /** Strips ANSI codes, control chars, interactive password prompts, secrets, tokens, and keys. */
  static String sanitizeLine(String raw) {
    if (raw == null) {
      return "";
    }
    String cleaned = ANSI_ESCAPE.matcher(raw).replaceAll("");
    StringBuilder noCtrl = new StringBuilder(cleaned.length());
    for (int i = 0; i < cleaned.length(); i++) {
      char c = cleaned.charAt(i);
      if (c == '\t' || (c >= 0x20 && c != 0x7F)) {
        noCtrl.append(c);
      } else if (c == '\r' || c == '\n') {
        noCtrl.append(' ');
      }
    }
    String s = noCtrl.toString().trim();
    if (s.isEmpty()) {
      return "";
    }
    if (PEM_KEY_LINE.matcher(s).find() || s.contains("PRIVATE KEY")) {
      return "[REDACTED_KEY_MATERIAL]";
    }
    if (PROMPT_LINE.matcher(s).find()) {
      return "[REDACTED_PROMPT]";
    }
    s = SSH_KEY_BLOB.matcher(s).replaceAll("[REDACTED_SSH_KEY]");
    s = BEARER_TOKEN.matcher(s).replaceAll("Bearer [REDACTED]");
    s = SECRET_ASSIGNMENT.matcher(s).replaceAll("$1$2[REDACTED]");
    s = KNOWN_TOKEN.matcher(s).replaceAll("[REDACTED_TOKEN]");
    return s;
  }

  /** Sanitizes multi-line text while preserving line breaks and dropping private key blocks. */
  static String sanitizeText(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(raw.length());
    boolean insidePrivateKey = false;
    String[] lines = raw.split("\\R", -1);
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      String upper = line.toUpperCase(Locale.ROOT);
      if (upper.contains("BEGIN") && upper.contains("PRIVATE KEY")) {
        insidePrivateKey = true;
        out.append("[REDACTED_KEY_BLOCK]");
      } else if (insidePrivateKey) {
        if (upper.contains("END") && upper.contains("PRIVATE KEY")) {
          insidePrivateKey = false;
        }
        continue;
      } else {
        out.append(sanitizeLine(line));
      }
      if (i + 1 < lines.length) {
        out.append('\n');
      }
    }
    return out.toString();
  }

  /** Applies secret/key sanitization plus private user-home path and laptop hostname redaction. */
  static String sanitizeForSharing(String raw, String userHome, String laptopHost) {
    String s = sanitizeText(raw);
    if (userHome != null && !userHome.isBlank() && !"/".equals(userHome)) {
      String trimmed = userHome.trim();
      s = s.replace(trimmed, "<USER_HOME>");
      s = s.replace(trimmed.replace('\\', '/'), "<USER_HOME>");
      s = s.replace(trimmed.replace('/', '\\'), "<USER_HOME>");
    }
    s = WIN_USER_PATH.matcher(s).replaceAll("<USER_HOME>");
    s = POSIX_USER_PATH.matcher(s).replaceAll("<USER_HOME>");
    if (laptopHost != null
        && laptopHost.length() >= 3
        && !"localhost".equalsIgnoreCase(laptopHost)
        && !"ds-laptop".equalsIgnoreCase(laptopHost)) {
      s = s.replace(laptopHost, "<LAPTOP>");
    }
    return s;
  }

  static String pickAlternateReportDestination(Path failedDir) {
    String tmp = System.getProperty("java.io.tmpdir", "");
    if (!tmp.isBlank()) {
      Path candidate = Path.of(tmp).toAbsolutePath().normalize().resolve("FluxTray-Reports");
      if (failedDir == null || !candidate.startsWith(failedDir.toAbsolutePath().normalize())) {
        return candidate + " (or a USB drive)";
      }
    }
    return "a removable USB drive or a folder on another drive with free space";
  }

  static boolean isInsideDirectory(Path candidate, Path forbiddenRoot) {
    if (candidate == null || forbiddenRoot == null) {
      return false;
    }
    Path normCand = candidate.toAbsolutePath().normalize();
    Path normRoot = forbiddenRoot.toAbsolutePath().normalize();
    return normCand.equals(normRoot) || normCand.startsWith(normRoot);
  }
}
