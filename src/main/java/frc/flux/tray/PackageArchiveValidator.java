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
import java.util.List;
import java.util.Optional;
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
    verifyJarArchiveNonEmpty(jarPath, sourceName);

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

  private static void verifyJarArchiveNonEmpty(Path jarPath, String sourceName) {
    try (ZipFile jarZip = new ZipFile(jarPath.toFile())) {
      if (!jarZip.entries().hasMoreElements()) {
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
  }

  private static void putTextEntry(ZipOutputStream zos, String name, String text)
      throws IOException {
    zos.putNextEntry(new ZipEntry(name));
    zos.write(text.getBytes(StandardCharsets.UTF_8));
    zos.closeEntry();
  }
}
