package frc.flux.tray;

import frc.flux.tray.PackageDeployer.PackageValidationException;
import frc.flux.tray.PackageDeployer.PlatformMismatchException;
import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxFig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Pure local {@code .fluxpkg.zip} creation, zip-slip-safe extraction, manifest-only platform
 * peeking, and fail-closed strict validation helper for {@link PackageDeployer}.
 */
final class PackageArchiveValidator {

  private static final int ELF_MACHINE_ARM = 40;
  private static final int ELF_MACHINE_AARCH64 = 183;
  private static final int JAVA_17_CLASS_MAJOR = 61;

  private PackageArchiveValidator() {}

  static Path createFluxPkgZip(
      Path outputZip, PackageManifest manifest, Path jarFile, Path configDir) throws IOException {
    Files.createDirectories(outputZip.getParent());
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputZip))) {
      putTextEntry(zos, FluxContracts.MANIFEST_FILENAME, manifest.toJson());

      zos.putNextEntry(new ZipEntry(RobotFileOps.DEFAULT_JAR_NAME));
      Files.copy(jarFile, zos);
      zos.closeEntry();

      if (configDir != null && Files.isDirectory(configDir)) {
        boolean hasConfigsSubdir = Files.isDirectory(configDir.resolve("configs"));
        try (Stream<Path> walk = Files.walk(configDir)) {
          for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
            String rel = configDir.relativize(file).toString().replace('\\', '/');
            String entryName;
            if (!hasConfigsSubdir && !rel.contains("/") && rel.endsWith(".csv")) {
              entryName = "deploy/configs/" + rel;
            } else if (rel.startsWith("deploy/")) {
              entryName = rel;
            } else {
              entryName = "deploy/" + rel;
            }
            zos.putNextEntry(new ZipEntry(entryName));
            Files.copy(file, zos);
            zos.closeEntry();
          }
        }
      }
    }
    return outputZip;
  }

  static Optional<String> peekManifestTargetPlatform(Path fluxPkgZip) {
    if (fluxPkgZip == null || !Files.isRegularFile(fluxPkgZip)) {
      return Optional.empty();
    }
    try (ZipFile zf = new ZipFile(fluxPkgZip.toFile())) {
      ZipEntry entry = zf.getEntry(FluxContracts.MANIFEST_FILENAME);
      if (entry == null) {
        return Optional.empty();
      }
      try (InputStream in = zf.getInputStream(entry)) {
        String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        PackageManifest mf = PackageManifest.fromJson(raw);
        return Optional.of(mf.targetPlatform());
      }
    } catch (IOException | IllegalArgumentException ignored) {
      return Optional.empty();
    }
  }

  static PackageManifest validatePackageArchiveLocally(
      Path fluxPkgZip, String expectedControllerPlatform) throws IOException {
    Path tempExtract = Files.createTempDirectory("fluxpkg-validate-");
    try {
      extractZip(fluxPkgZip, tempExtract);
      return validateExtractedPackage(
          tempExtract, fluxPkgZip.getFileName().toString(), expectedControllerPlatform);
    } finally {
      deleteRecursively(tempExtract);
    }
  }

  static PackageManifest validateExtractedPackage(
      Path extractedRoot, String sourceName, String expectedControllerPlatform) throws IOException {
    Path manifestPath = extractedRoot.resolve(FluxContracts.MANIFEST_FILENAME);
    if (!Files.isRegularFile(manifestPath)) {
      throw new PackageValidationException(
          "Missing " + FluxContracts.MANIFEST_FILENAME + " inside " + sourceName);
    }
    PackageManifest manifest =
        parseStrictManifest(Files.readString(manifestPath, StandardCharsets.UTF_8), sourceName);

    if (expectedControllerPlatform != null
        && !manifest.targetPlatform().equalsIgnoreCase(expectedControllerPlatform)) {
      throw new PlatformMismatchException(
          "Platform mismatch: package targets '"
              + manifest.targetPlatform()
              + "' but robot is '"
              + expectedControllerPlatform
              + "'",
          expectedControllerPlatform,
          manifest.targetPlatform());
    }

    boolean isStable = "STABLE".equalsIgnoreCase(manifest.channel());
    if (isStable && isZeroPlaceholderHash(manifest.gitSha())) {
      throw new PackageValidationException(
          "Refusing STABLE package "
              + sourceName
              + " with all-zero gitSha '"
              + manifest.gitSha()
              + "'");
    }
    if (isStable && isZeroPlaceholderHash(manifest.configSha())) {
      throw new PackageValidationException(
          "Refusing STABLE package "
              + sourceName
              + " with all-zero configSha '"
              + manifest.configSha()
              + "'");
    }

    Path jarPath = extractedRoot.resolve(RobotFileOps.DEFAULT_JAR_NAME);
    if (!Files.isRegularFile(jarPath)) {
      throw new PackageValidationException(
          "Missing " + RobotFileOps.DEFAULT_JAR_NAME + " inside " + sourceName);
    }
    verifyJarArchiveAndTargetPlatform(
        jarPath, sourceName, manifest.targetPlatform(), expectedControllerPlatform);

    Path configDir = extractedRoot.resolve("deploy/configs");
    if (!Files.isDirectory(configDir)
        || !Files.isRegularFile(configDir.resolve("parameters.csv"))) {
      throw new PackageValidationException(
          "Invalid package " + sourceName + ": missing required deploy/configs/parameters.csv");
    }
    FluxFig fig;
    try {
      fig = new FluxFig(configDir);
    } catch (RuntimeException parseEx) {
      throw new PackageValidationException(
          "FluxFig failed to load configs in " + sourceName + ": " + parseEx.getMessage(), parseEx);
    }
    List<String> errors = fig.validateStrict();
    if (!errors.isEmpty()) {
      throw new PackageValidationException("FluxFig strict validation failed: " + errors);
    }
    String actualConfigSha = fig.getConfigSha256();
    boolean allowZeroFallback = !isStable && isZeroPlaceholderHash(manifest.configSha());
    if (!allowZeroFallback && !actualConfigSha.equalsIgnoreCase(manifest.configSha())) {
      throw new PackageValidationException(
          "Config SHA-256 mismatch in "
              + sourceName
              + ": manifest="
              + manifest.configSha()
              + ", deploy/configs="
              + actualConfigSha);
    }
    return manifest;
  }

  static boolean isZeroPlaceholderHash(String sha) {
    if (sha == null || sha.isBlank()) {
      return true;
    }
    String trimmed = sha.trim();
    for (int i = 0; i < trimmed.length(); i++) {
      if (trimmed.charAt(i) != '0') {
        return false;
      }
    }
    return true;
  }

  static PackageManifest parseStrictManifest(String rawJson, String sourceName) {
    try {
      return PackageManifest.fromJson(rawJson);
    } catch (IllegalArgumentException ex) {
      throw new PackageValidationException(
          "Malformed "
              + FluxContracts.MANIFEST_FILENAME
              + " inside "
              + sourceName
              + ": "
              + ex.getMessage(),
          ex);
    }
  }

  static void extractZip(Path zipPath, Path destDir) throws IOException {
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      var entries = zf.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        Path out = destDir.resolve(e.getName()).normalize();
        if (!out.startsWith(destDir)) {
          throw new PackageValidationException("Blocked zip-slip entry: " + e.getName());
        }
        if (e.isDirectory()) {
          Files.createDirectories(out);
        } else {
          Files.createDirectories(out.getParent());
          try (InputStream in = zf.getInputStream(e)) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
          }
        }
      }
    } catch (ZipException corruptZip) {
      throw new PackageValidationException(
          "Corrupt or non-ZIP package archive "
              + zipPath.getFileName()
              + ": "
              + corruptZip.getMessage(),
          corruptZip);
    }
  }

  static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : s.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void verifyJarArchiveAndTargetPlatform(
      Path jarPath, String sourceName, String targetPlatform, String expectedControllerPlatform) {
    String normalizedTarget =
        targetPlatform != null ? targetPlatform.trim().toLowerCase(Locale.ROOT) : "";
    String expectedLabel =
        expectedControllerPlatform != null ? expectedControllerPlatform : targetPlatform;
    boolean hasAnyEntry = false;
    boolean hasWpi2026 = false;
    boolean hasWpi2027 = false;
    int maxRobotClassMajor = -1;
    Set<Integer> elfMachines = new LinkedHashSet<>();

    try (ZipFile jarZip = new ZipFile(jarPath.toFile())) {
      var entries = jarZip.entries();
      byte[] header = new byte[20];
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        hasAnyEntry = true;
        String name = entry.getName();
        if (name.startsWith("edu/wpi/first/")) {
          hasWpi2026 = true;
        } else if (name.startsWith("org/wpilib/")) {
          hasWpi2027 = true;
        }
        if (!entry.isDirectory() && name.startsWith("frc/") && name.endsWith(".class")) {
          int read = readUpTo(jarZip, entry, header, 8);
          if (read >= 8
              && (header[0] & 0xFF) == 0xCA
              && (header[1] & 0xFF) == 0xFE
              && (header[2] & 0xFF) == 0xBA
              && (header[3] & 0xFF) == 0xBE) {
            int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
            if (major > maxRobotClassMajor) {
              maxRobotClassMajor = major;
            }
          }
        } else if (!entry.isDirectory() && isSharedObjectEntry(name)) {
          int read = readUpTo(jarZip, entry, header, 20);
          if (read >= 20
              && header[0] == 0x7F
              && header[1] == 'E'
              && header[2] == 'L'
              && header[3] == 'F') {
            int eiData = header[5] & 0xFF;
            if (eiData == 1) {
              elfMachines.add((header[18] & 0xFF) | ((header[19] & 0xFF) << 8));
            } else if (eiData == 2) {
              elfMachines.add(((header[18] & 0xFF) << 8) | (header[19] & 0xFF));
            }
          }
        }
      }
      if (!hasAnyEntry) {
        throw new PackageValidationException(
            "Empty " + RobotFileOps.DEFAULT_JAR_NAME + " archive inside " + sourceName);
      }
    } catch (IOException ex) {
      throw new PackageValidationException(
          "Corrupt or non-ZIP "
              + RobotFileOps.DEFAULT_JAR_NAME
              + " inside "
              + sourceName
              + ": "
              + ex.getMessage(),
          ex);
    }

    if ("systemcore-2027".equals(normalizedTarget)) {
      if (hasWpi2026 && !hasWpi2027) {
        throw new PlatformMismatchException(
            "Platform mismatch: package '"
                + sourceName
                + "' claims 'systemcore-2027' but "
                + RobotFileOps.DEFAULT_JAR_NAME
                + " contains WPILib 2026 (edu/wpi/first/) classes without org/wpilib/.",
            expectedLabel,
            "roborio-2026");
      }
      if (elfMachines.contains(ELF_MACHINE_ARM) && !elfMachines.contains(ELF_MACHINE_AARCH64)) {
        throw new PlatformMismatchException(
            "Platform mismatch: package '"
                + sourceName
                + "' claims 'systemcore-2027' (aarch64) but "
                + RobotFileOps.DEFAULT_JAR_NAME
                + " embeds ARMv7 ELF natives without aarch64 "
                + elfMachines,
            expectedLabel,
            describeElfPlatform(elfMachines));
      }
    } else if ("roborio-2026".equals(normalizedTarget)) {
      if (hasWpi2027 && !hasWpi2026) {
        throw new PlatformMismatchException(
            "Platform mismatch: package '"
                + sourceName
                + "' claims 'roborio-2026' but "
                + RobotFileOps.DEFAULT_JAR_NAME
                + " contains WPILib 2027 (org/wpilib/) classes without edu/wpi/first/.",
            expectedLabel,
            "systemcore-2027");
      }
      if (maxRobotClassMajor > JAVA_17_CLASS_MAJOR) {
        throw new PlatformMismatchException(
            "Platform mismatch: package '"
                + sourceName
                + "' claims 'roborio-2026' (Java 17, classfile <= 61) but "
                + RobotFileOps.DEFAULT_JAR_NAME
                + " contains classfile major version "
                + maxRobotClassMajor,
            expectedLabel,
            "systemcore-2027");
      }
      if (elfMachines.contains(ELF_MACHINE_AARCH64) && !elfMachines.contains(ELF_MACHINE_ARM)) {
        throw new PlatformMismatchException(
            "Platform mismatch: package '"
                + sourceName
                + "' claims 'roborio-2026' (ARMv7) but "
                + RobotFileOps.DEFAULT_JAR_NAME
                + " embeds aarch64 ELF natives without ARMv7 "
                + elfMachines,
            expectedLabel,
            describeElfPlatform(elfMachines));
      }
    }
  }

  /**
   * Cross-checks the package's manifest {@code targetPlatform} against the remote controller's
   * {@code uname -m} architecture when reported (empty/unrecognized output is ignored for custom
   * mock transports).
   */
  static void validateRemoteArchitecture(String targetPlatform, String remoteUnameMachine) {
    if (targetPlatform == null || remoteUnameMachine == null) {
      return;
    }
    String arch = remoteUnameMachine.trim().toLowerCase(Locale.ROOT);
    if (arch.isEmpty()) {
      return;
    }
    String normalizedTarget = targetPlatform.trim().toLowerCase(Locale.ROOT);
    boolean isArm32 = arch.startsWith("arm") && !arch.startsWith("arm64");
    boolean isArm64 = arch.equals("aarch64") || arch.equals("arm64");
    boolean isOtherKnown =
        arch.equals("x86_64")
            || arch.equals("amd64")
            || arch.equals("i686")
            || arch.equals("i386")
            || arch.equals("riscv64");
    if ("roborio-2026".equals(normalizedTarget) && (isArm64 || isOtherKnown)) {
      throw new PlatformMismatchException(
          "Architecture mismatch: package targets 'roborio-2026' (ARMv7) but controller uname -m"
              + " reports '"
              + arch
              + "'.",
          isArm64 ? "systemcore-2027" : arch,
          targetPlatform);
    }
    if ("systemcore-2027".equals(normalizedTarget) && (isArm32 || isOtherKnown)) {
      throw new PlatformMismatchException(
          "Architecture mismatch: package targets 'systemcore-2027' (aarch64) but controller"
              + " uname -m reports '"
              + arch
              + "'.",
          isArm32 ? "roborio-2026" : arch,
          targetPlatform);
    }
  }

  private static boolean isSharedObjectEntry(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.endsWith(".so") || lower.contains(".so.");
  }

  private static int readUpTo(ZipFile zip, ZipEntry entry, byte[] buf, int maxLen)
      throws IOException {
    int total = 0;
    try (InputStream in = zip.getInputStream(entry)) {
      while (total < maxLen) {
        int n = in.read(buf, total, maxLen - total);
        if (n < 0) {
          break;
        }
        total += n;
      }
    }
    return total;
  }

  private static String describeElfPlatform(Set<Integer> elfMachines) {
    if (elfMachines.contains(ELF_MACHINE_ARM) && !elfMachines.contains(ELF_MACHINE_AARCH64)) {
      return "roborio-2026";
    }
    if (elfMachines.contains(ELF_MACHINE_AARCH64) && !elfMachines.contains(ELF_MACHINE_ARM)) {
      return "systemcore-2027";
    }
    return "elf-" + elfMachines;
  }

  private static void putTextEntry(ZipOutputStream zos, String name, String text)
      throws IOException {
    zos.putNextEntry(new ZipEntry(name));
    zos.write(text.getBytes(StandardCharsets.UTF_8));
    zos.closeEntry();
  }
}
