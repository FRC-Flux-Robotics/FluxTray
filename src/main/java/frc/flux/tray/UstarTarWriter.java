package frc.flux.tray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Pure-Java POSIX/USTAR tar archive writer used by {@link RobotFileOps} to stream directory trees
 * over SSH stdin without touching OpenSSH {@code scp} argument splitting on paths with spaces.
 */
final class UstarTarWriter {

  private static final int TAR_BLOCK_SIZE = 512;

  private UstarTarWriter() {}

  /**
   * Builds a POSIX/USTAR tar archive containing all directories and files under {@code localDir}.
   */
  static byte[] buildArchive(Path localDir) throws IOException {
    if (localDir == null || !Files.isDirectory(localDir)) {
      return new byte[0];
    }
    List<Path> dirs;
    List<Path> files;
    try (Stream<Path> walk = Files.walk(localDir)) {
      List<Path> all = walk.filter(p -> !p.equals(localDir)).sorted().toList();
      dirs = all.stream().filter(Files::isDirectory).toList();
      files = all.stream().filter(Files::isRegularFile).toList();
    }
    if (dirs.isEmpty() && files.isEmpty()) {
      return new byte[0];
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
    for (Path dir : dirs) {
      String rel = localDir.relativize(dir).toString().replace('\\', '/');
      if (!rel.endsWith("/")) {
        rel = rel + "/";
      }
      long mtimeSec = Files.getLastModifiedTime(dir).toMillis() / 1_000L;
      writeUstarHeader(out, rel, 0L, mtimeSec, true);
    }
    for (Path file : files) {
      String rel = localDir.relativize(file).toString().replace('\\', '/');
      byte[] payload = Files.readAllBytes(file);
      long mtimeSec = Files.getLastModifiedTime(file).toMillis() / 1_000L;
      writeUstarHeader(out, rel, payload.length, mtimeSec, false);
      out.write(payload);
      int rem = payload.length % TAR_BLOCK_SIZE;
      if (rem != 0) {
        out.write(new byte[TAR_BLOCK_SIZE - rem]);
      }
    }
    out.write(new byte[TAR_BLOCK_SIZE * 2]);
    return out.toByteArray();
  }

  private static void writeUstarHeader(
      ByteArrayOutputStream out, String relPath, long sizeBytes, long mtimeSec, boolean isDirectory)
      throws IOException {
    byte[] header = new byte[TAR_BLOCK_SIZE];
    String name = relPath;
    String prefix = "";
    byte[] rawFull = relPath.getBytes(StandardCharsets.UTF_8);
    if (rawFull.length > 100) {
      int split = relPath.lastIndexOf('/');
      while (split > 0) {
        String candPrefix = relPath.substring(0, split);
        String candName = relPath.substring(split + 1);
        if (!candName.isEmpty()
            && candPrefix.getBytes(StandardCharsets.UTF_8).length <= 155
            && candName.getBytes(StandardCharsets.UTF_8).length <= 100) {
          prefix = candPrefix;
          name = candName;
          break;
        }
        split = relPath.lastIndexOf('/', split - 1);
      }
      if (name.getBytes(StandardCharsets.UTF_8).length > 100
          || prefix.getBytes(StandardCharsets.UTF_8).length > 155) {
        throw new IOException("Path too long for POSIX USTAR header: " + relPath);
      }
    }

    putBytes(header, 0, name.getBytes(StandardCharsets.UTF_8), 100);
    putAscii(header, 100, isDirectory ? "0000755\0" : "0000644\0", 8);
    putAscii(header, 108, "0000000\0", 8);
    putAscii(header, 116, "0000000\0", 8);
    putAscii(header, 124, String.format(Locale.US, "%011o\0", isDirectory ? 0L : sizeBytes), 12);
    putAscii(header, 136, String.format(Locale.US, "%011o\0", Math.max(0L, mtimeSec)), 12);
    Arrays.fill(header, 148, 156, (byte) ' ');
    header[156] = (byte) (isDirectory ? '5' : '0');
    putAscii(header, 257, "ustar\0", 6);
    putAscii(header, 263, "00", 2);
    putAscii(header, 329, "0000000\0", 8);
    putAscii(header, 337, "0000000\0", 8);
    if (!prefix.isEmpty()) {
      putBytes(header, 345, prefix.getBytes(StandardCharsets.UTF_8), 155);
    }

    long checksum = 0L;
    for (byte b : header) {
      checksum += (b & 0xFF);
    }
    putAscii(header, 148, String.format(Locale.US, "%06o\0 ", checksum), 8);
    out.write(header);
  }

  private static void putAscii(byte[] dest, int offset, String value, int maxLen) {
    putBytes(dest, offset, value.getBytes(StandardCharsets.US_ASCII), maxLen);
  }

  private static void putBytes(byte[] dest, int offset, byte[] src, int maxLen) {
    System.arraycopy(src, 0, dest, offset, Math.min(src.length, maxLen));
  }
}
