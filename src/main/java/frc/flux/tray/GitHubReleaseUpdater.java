package frc.flux.tray;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Fail-closed GitHub Releases self-updater for {@code FluxTray.jar}.
 *
 * <p>Checks {@code /repos/<owner>/<repo>/releases/latest}, verifies both {@code FluxTray.jar} and
 * its {@code FluxTray.jar.sha256} checksum asset via {@link ReleaseVersionHelper}, confirms the
 * staged archive passes {@code --self-test}, backs up the running JAR to {@code FluxTray.jar.bak},
 * and spawns the detached swap-and-relaunch helper via {@link UpdateSwapLauncher}.
 */
public final class GitHubReleaseUpdater {

  public static final String DEFAULT_REPO = "FRC-Flux-Robotics/FluxTray";
  public static final String DEFAULT_API_BASE_URL = "https://api.github.com";
  public static final String JAR_ASSET_NAME = "FluxTray.jar";
  public static final String SHA256_ASSET_NAME = "FluxTray.jar.sha256";
  public static final String FALLBACK_VERSION = ReleaseVersionHelper.FALLBACK_VERSION;
  public static final long DEFAULT_CHECK_INTERVAL_MINUTES = 30L;
  public static final long DEFAULT_INITIAL_DELAY_SECONDS = 45L;

  private static final int MAX_HTTP_REDIRECTS = 5;
  private static final Pattern VALID_REPO_SLUG =
      Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");

  /** Distinguishes non-2xx HTTP responses from offline/network {@link IOException}s. */
  static final class ReleaseHttpException extends IOException {
    private final int statusCode;

    ReleaseHttpException(int statusCode, String message) {
      super(message);
      this.statusCode = statusCode;
    }

    int statusCode() {
      return statusCode;
    }
  }

  private static final HttpClient SHARED_HTTP_CLIENT =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(10))
          .followRedirects(HttpClient.Redirect.NEVER)
          .executor(
              Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fluxtray-http");
                t.setDaemon(true);
                return t;
              }))
          .build();

  private static final class ReleaseIntegrityException extends IOException {
    ReleaseIntegrityException(String message) {
      super(message);
    }

    ReleaseIntegrityException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Parsed metadata for a published GitHub Release carrying {@code FluxTray.jar} + SHA-256. */
  public record ReleaseInfo(
      String tagName,
      String version,
      boolean draft,
      boolean prerelease,
      String jarDownloadUrl,
      String sha256DownloadUrl) {}

  /** Result of one update check or staged self-update attempt. */
  public record UpdateOutcome(
      boolean updateAvailable,
      boolean stagedForRestart,
      String currentVersion,
      String latestVersion,
      Path stagedJar,
      String message) {}

  /** Result of checking and downloading/verifying a release to disk without triggering restart. */
  public record StageOutcome(
      LaptopUpdateStateStore.CheckStatus checkStatus,
      boolean staged,
      String currentVersion,
      String latestVersion,
      String tagName,
      Path stagedJar,
      String sha256,
      String message) {}

  /** Port for HTTP GET requests (backed by JDK 17 {@link HttpClient} in production). */
  @FunctionalInterface
  public interface HttpGetPort {
    HttpResult get(String url, String acceptHeader, String authToken, Duration timeout)
        throws IOException;
  }

  /** Captured HTTP response status and body bytes. */
  public record HttpResult(int statusCode, byte[] body) {
    public String bodyText() {
      return body != null ? new String(body, StandardCharsets.UTF_8) : "";
    }
  }

  /** Port verifying a staged JAR boots and passes {@code --self-test} before swap. */
  @FunctionalInterface
  public interface SelfTestPort {
    boolean verifyStagedJar(Path javaExecutable, Path stagedJar) throws IOException;
  }

  /** Port launching the detached swap-and-relaunch helper after the running JVM exits. */
  @FunctionalInterface
  public interface HandoffLauncherPort {
    void launchSwapAndRelaunch(
        long currentPid,
        Path targetJar,
        Path stagedJar,
        Path backupJar,
        Path relaunchJavaExecutable,
        List<String> relaunchArgs)
        throws IOException;
  }

  private final String repoSlug;
  private final String apiBaseUrl;
  private final String currentVersion;
  private final String authToken;
  private final HttpGetPort httpGet;
  private final SelfTestPort selfTest;
  private final HandoffLauncherPort handoffLauncher;
  private final boolean customHandoffLauncher;

  private volatile String lastFailedTag = null;

  public GitHubReleaseUpdater() {
    this(
        resolveDefaultRepo(),
        DEFAULT_API_BASE_URL,
        detectCurrentVersion(),
        System.getenv("FLUXTRAY_GITHUB_TOKEN"),
        null,
        null,
        null);
  }

  public GitHubReleaseUpdater(String repoSlug, String currentVersion) {
    this(
        repoSlug,
        DEFAULT_API_BASE_URL,
        currentVersion,
        System.getenv("FLUXTRAY_GITHUB_TOKEN"),
        null,
        null,
        null);
  }

  GitHubReleaseUpdater(
      String repoSlug,
      String apiBaseUrl,
      String currentVersion,
      String authToken,
      HttpGetPort httpGet,
      SelfTestPort selfTest,
      HandoffLauncherPort handoffLauncher) {
    this.repoSlug = validateRepoSlug(repoSlug);
    String base =
        (apiBaseUrl != null && !apiBaseUrl.isBlank()) ? apiBaseUrl.trim() : DEFAULT_API_BASE_URL;
    this.apiBaseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    this.currentVersion =
        (currentVersion != null && !currentVersion.isBlank())
            ? ReleaseVersionHelper.normalizeVersion(currentVersion)
            : FALLBACK_VERSION;
    this.authToken = (authToken != null && !authToken.isBlank()) ? authToken.trim() : null;
    this.httpGet = httpGet != null ? httpGet : GitHubReleaseUpdater::jdkHttpGet;
    this.selfTest = selfTest != null ? selfTest : UpdateSwapLauncher::runJarSelfTest;
    this.customHandoffLauncher = handoffLauncher != null;
    this.handoffLauncher =
        handoffLauncher != null ? handoffLauncher : UpdateSwapLauncher::spawnPlatformSwapHelper;
  }

  public static String validateRepoSlug(String raw) {
    String slug = (raw != null && !raw.isBlank()) ? raw.trim() : DEFAULT_REPO;
    if (!VALID_REPO_SLUG.matcher(slug).matches() || slug.contains("..")) {
      throw new IllegalArgumentException(
          "Invalid GitHub repository slug (expected owner/repo): " + slug);
    }
    return slug;
  }

  public static String formatAuthoritativeSource(String repoSlug) {
    String slug = (repoSlug != null && !repoSlug.isBlank()) ? repoSlug.trim() : DEFAULT_REPO;
    String base = "GitHub Releases (" + slug + ", latest stable + SHA-256)";
    return DEFAULT_REPO.equalsIgnoreCase(slug)
        ? base
        : base + " [override — default is " + DEFAULT_REPO + "]";
  }

  public static Path stagedJarPathFor(Path targetJar) {
    Path abs = targetJar.toAbsolutePath().normalize();
    return abs.getParent().resolve(abs.getFileName().toString() + ".new");
  }

  public static Path backupJarPathFor(Path targetJar) {
    Path abs = targetJar.toAbsolutePath().normalize();
    return abs.getParent().resolve(abs.getFileName().toString() + ".bak");
  }

  static boolean isOfflineFailure(Throwable ex) {
    Throwable cur = ex;
    while (cur != null) {
      if (cur instanceof ReleaseHttpException || cur instanceof ReleaseIntegrityException) {
        return false;
      }
      if (cur instanceof IOException) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  public static String resolveDefaultRepo() {
    String prop = System.getProperty("flux.update.repo");
    if (prop != null && !prop.isBlank()) {
      return prop.trim();
    }
    return DEFAULT_REPO;
  }

  public static String detectCurrentVersion() {
    return ReleaseVersionHelper.detectCurrentVersion();
  }

  public static Optional<Path> resolveRunningJarPath() {
    return ReleaseVersionHelper.resolveRunningJarPath();
  }

  public static String normalizeVersion(String raw) {
    return ReleaseVersionHelper.normalizeVersion(raw);
  }

  public static boolean isNewerVersion(String currentVersion, String candidateVersion) {
    return ReleaseVersionHelper.isNewerVersion(currentVersion, candidateVersion);
  }

  static Optional<ReleaseInfo> parseLatestReleaseJson(String json) {
    return ReleaseVersionHelper.parseLatestReleaseJson(json);
  }

  static String parseSha256Digest(String text) {
    return ReleaseVersionHelper.parseSha256Digest(text);
  }

  static String sha256Hex(byte[] bytes) {
    return ReleaseVersionHelper.sha256Hex(bytes);
  }

  static boolean runJarSelfTest(Path javaExe, Path stagedJar, Duration timeout) throws IOException {
    return UpdateSwapLauncher.runJarSelfTest(javaExe, stagedJar, timeout);
  }

  static String escapeWindowsBatchSetValue(String value) {
    return UpdateSwapLauncher.escapeWindowsBatchSetValue(value);
  }

  static String quoteWindowsBatchArg(String arg) {
    return UpdateSwapLauncher.quoteWindowsBatchArg(arg);
  }

  static List<String> buildWindowsHelperLaunchCommand(Path script) {
    return UpdateSwapLauncher.buildWindowsHelperLaunchCommand(script);
  }

  static String buildWindowsSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties) {
    return UpdateSwapLauncher.buildWindowsSwapScript(
        oldPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs, fluxJvmProperties);
  }

  static String buildPosixSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs) {
    return UpdateSwapLauncher.buildPosixSwapScript(
        oldPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs);
  }

  static String buildPosixSwapScript(
      long oldPid,
      Path targetJar,
      Path stagedJar,
      Path backupJar,
      Path relaunchJavaExe,
      List<String> relaunchArgs,
      Map<String, String> fluxJvmProperties) {
    return UpdateSwapLauncher.buildPosixSwapScript(
        oldPid, targetJar, stagedJar, backupJar, relaunchJavaExe, relaunchArgs, fluxJvmProperties);
  }

  public String currentVersion() {
    return currentVersion;
  }

  public String repoSlug() {
    return repoSlug;
  }

  public String lastFailedTag() {
    return lastFailedTag;
  }

  /** Queries GitHub Releases for the latest stable release metadata. */
  public Optional<ReleaseInfo> fetchLatestRelease() throws IOException {
    String url = apiBaseUrl + "/repos/" + repoSlug + "/releases/latest";
    HttpResult res =
        httpGet.get(url, "application/vnd.github+json", authToken, Duration.ofSeconds(15));
    if (res.statusCode() == 404) {
      return Optional.empty();
    }
    if (res.statusCode() < 200 || res.statusCode() >= 300) {
      throw new ReleaseHttpException(
          res.statusCode(),
          "GitHub Releases query failed (HTTP " + res.statusCode() + ") for " + url);
    }
    return ReleaseVersionHelper.parseLatestReleaseJson(res.bodyText());
  }

  /** Checks whether a newer stable GitHub Release is available without downloading it. */
  public UpdateOutcome checkForUpdate() throws IOException {
    Optional<ReleaseInfo> latestOpt = fetchLatestRelease();
    if (latestOpt.isEmpty()) {
      return new UpdateOutcome(
          false, false, currentVersion, currentVersion, null, "No published GitHub Release found.");
    }
    ReleaseInfo latest = latestOpt.get();
    if (latest.draft() || latest.prerelease()) {
      return new UpdateOutcome(
          false,
          false,
          currentVersion,
          latest.version(),
          null,
          "Skipping non-stable release " + latest.tagName());
    }
    if (!ReleaseVersionHelper.isNewerVersion(currentVersion, latest.version())) {
      return new UpdateOutcome(
          false,
          false,
          currentVersion,
          latest.version(),
          null,
          "FluxTray " + currentVersion + " is up to date (latest: " + latest.version() + ").");
    }
    return new UpdateOutcome(
        true,
        false,
        currentVersion,
        latest.version(),
        null,
        "Update available: "
            + currentVersion
            + " -> "
            + latest.version()
            + " ("
            + latest.tagName()
            + ")");
  }

  /**
   * Downloads, checksum-verifies, structure-checks, and self-tests the latest stable release into
   * {@code <targetJar>.new} without modifying {@code targetJar}, touching {@code .bak}, or
   * restarting the process. Safe to run online while deferring install until idle.
   */
  public StageOutcome downloadAndStageVerified(Path targetJar) throws IOException {
    if (targetJar == null || !Files.isRegularFile(targetJar)) {
      return new StageOutcome(
          LaptopUpdateStateStore.CheckStatus.NEVER_CHECKED,
          false,
          currentVersion,
          "",
          "",
          null,
          "",
          "Not running from a packaged FluxTray.jar; cannot stage update.");
    }
    Optional<ReleaseInfo> latestOpt = fetchLatestRelease();
    if (latestOpt.isEmpty()) {
      return new StageOutcome(
          LaptopUpdateStateStore.CheckStatus.NO_RELEASE_PUBLISHED,
          false,
          currentVersion,
          "",
          "",
          null,
          "",
          "No published stable GitHub Release found.");
    }
    ReleaseInfo latest = latestOpt.get();
    if (latest.draft() || latest.prerelease()) {
      return new StageOutcome(
          LaptopUpdateStateStore.CheckStatus.NO_RELEASE_PUBLISHED,
          false,
          currentVersion,
          latest.version(),
          latest.tagName(),
          null,
          "",
          "Skipping non-stable release " + latest.tagName());
    }
    if (!ReleaseVersionHelper.isNewerVersion(currentVersion, latest.version())) {
      return new StageOutcome(
          LaptopUpdateStateStore.CheckStatus.UP_TO_DATE,
          false,
          currentVersion,
          latest.version(),
          latest.tagName(),
          null,
          "",
          "FluxTray " + currentVersion + " is up to date (latest: " + latest.version() + ").");
    }
    if (latest.tagName().equals(lastFailedTag)) {
      throw new ReleaseIntegrityException(
          "Skipping previously failed release " + latest.tagName() + " until restart.");
    }
    if (latest.jarDownloadUrl() == null
        || latest.jarDownloadUrl().isBlank()
        || latest.sha256DownloadUrl() == null
        || latest.sha256DownloadUrl().isBlank()) {
      lastFailedTag = latest.tagName();
      throw new ReleaseIntegrityException(
          "Refusing unsigned/unverified release "
              + latest.tagName()
              + ": missing FluxTray.jar or FluxTray.jar.sha256 asset.");
    }

    Path absTarget = targetJar.toAbsolutePath().normalize();
    Path stagedJar = stagedJarPathFor(absTarget);
    Path tmpStaged = stagedJar.resolveSibling(stagedJar.getFileName().toString() + ".tmp");
    try {
      HttpResult shaRes =
          httpGet.get(
              latest.sha256DownloadUrl(),
              "application/octet-stream",
              authToken,
              Duration.ofSeconds(20));
      if (shaRes.statusCode() < 200 || shaRes.statusCode() >= 300) {
        throw new ReleaseHttpException(
            shaRes.statusCode(),
            "Failed to download " + SHA256_ASSET_NAME + " (HTTP " + shaRes.statusCode() + ")");
      }
      String expectedSha256 = ReleaseVersionHelper.parseSha256Digest(shaRes.bodyText());
      if (expectedSha256 == null) {
        throw new ReleaseIntegrityException("Malformed " + SHA256_ASSET_NAME + " checksum asset");
      }

      HttpResult jarRes =
          httpGet.get(
              latest.jarDownloadUrl(),
              "application/octet-stream",
              authToken,
              Duration.ofSeconds(120));
      if (jarRes.statusCode() < 200
          || jarRes.statusCode() >= 300
          || jarRes.body() == null
          || jarRes.body().length == 0) {
        throw new ReleaseHttpException(
            jarRes.statusCode(),
            "Failed to download " + JAR_ASSET_NAME + " (HTTP " + jarRes.statusCode() + ")");
      }

      String actualSha256 = ReleaseVersionHelper.sha256Hex(jarRes.body());
      if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
        throw new ReleaseIntegrityException(
            "SHA-256 mismatch for "
                + latest.tagName()
                + ": expected="
                + expectedSha256
                + ", actual="
                + actualSha256);
      }

      Files.write(tmpStaged, jarRes.body());
      try {
        ReleaseVersionHelper.verifyJarArchiveStructure(tmpStaged);
      } catch (IOException jarEx) {
        throw new ReleaseIntegrityException(jarEx.getMessage(), jarEx);
      }

      Path cliJavaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
      if (!selfTest.verifyStagedJar(cliJavaExe, tmpStaged)) {
        throw new ReleaseIntegrityException(
            "Staged " + latest.tagName() + " failed --self-test verification");
      }

      try {
        Files.move(
            tmpStaged,
            stagedJar,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException atomicEx) {
        Files.move(tmpStaged, stagedJar, StandardCopyOption.REPLACE_EXISTING);
      }
      return new StageOutcome(
          LaptopUpdateStateStore.CheckStatus.STAGED_READY,
          true,
          currentVersion,
          latest.version(),
          latest.tagName(),
          stagedJar,
          actualSha256,
          "Staged and verified "
              + latest.tagName()
              + " (sha256="
              + actualSha256.substring(0, 12)
              + "); ready to install when idle.");
    } catch (ReleaseIntegrityException ex) {
      lastFailedTag = latest.tagName();
      deleteQuietly(tmpStaged);
      throw ex;
    } catch (IOException | RuntimeException ex) {
      deleteQuietly(tmpStaged);
      throw ex;
    }
  }

  /**
   * Re-validates a previously staged JAR (SHA-256, JAR structure, and {@code --self-test}), backs
   * up {@code targetJar} without overwriting a valid backup with a corrupt target, runs {@code
   * beforeSpawn} to persist pending-swap state, and launches the detached swap-and-relaunch helper.
   * Performs zero network calls so updates staged online can install offline when idle.
   */
  public String installStagedUpdate(
      Path targetJar,
      Path stagedJar,
      String expectedSha256,
      List<String> relaunchArgs,
      boolean preferJavaw,
      BooleanSupplier safeToInstallCheck,
      Path relaunchMarker,
      RunnableWithIo beforeSpawn)
      throws IOException {
    if (safeToInstallCheck != null && !safeToInstallCheck.getAsBoolean()) {
      throw new IllegalStateException("Cannot install laptop update: FluxTray is not idle/safe.");
    }
    if (targetJar == null || !Files.isRegularFile(targetJar)) {
      throw new IOException("Running FluxTray.jar not found.");
    }
    if (stagedJar == null || !Files.isRegularFile(stagedJar)) {
      throw new IOException("Staged update JAR is missing; download and stage again.");
    }
    if (expectedSha256 == null || expectedSha256.trim().length() != 64) {
      throw new ReleaseIntegrityException("Missing expected SHA-256 digest for staged JAR.");
    }
    Path absTarget = targetJar.toAbsolutePath().normalize();
    Path absStaged = stagedJar.toAbsolutePath().normalize();
    if (!absStaged.equals(stagedJarPathFor(absTarget))) {
      throw new ReleaseIntegrityException(
          "Staged JAR must be " + stagedJarPathFor(absTarget).getFileName() + " next to target.");
    }

    String actualSha = ReleaseVersionHelper.sha256Hex(Files.readAllBytes(absStaged));
    if (!expectedSha256.trim().equalsIgnoreCase(actualSha)) {
      deleteQuietly(absStaged);
      throw new ReleaseIntegrityException(
          "Staged JAR SHA-256 mismatch on install; removed staged file. Download again.");
    }
    try {
      ReleaseVersionHelper.verifyJarArchiveStructure(absStaged);
    } catch (IOException jarEx) {
      deleteQuietly(absStaged);
      throw new ReleaseIntegrityException("Staged JAR is invalid: " + jarEx.getMessage(), jarEx);
    }
    Path cliJavaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    if (!selfTest.verifyStagedJar(cliJavaExe, absStaged)) {
      deleteQuietly(absStaged);
      throw new ReleaseIntegrityException(
          "Staged JAR failed --self-test on install; removed staged file.");
    }
    if (safeToInstallCheck != null && !safeToInstallCheck.getAsBoolean()) {
      throw new IllegalStateException(
          "Deferred laptop update install: robot or app became active.");
    }

    Path backupJar = backupJarPathFor(absTarget);
    boolean targetValid = isValidJarArchive(absTarget);
    if (targetValid || !Files.isRegularFile(backupJar)) {
      Path backupTmp = backupJar.resolveSibling(backupJar.getFileName().toString() + ".tmp");
      try {
        Files.copy(absTarget, backupTmp, StandardCopyOption.REPLACE_EXISTING);
        try {
          Files.move(
              backupTmp,
              backupJar,
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicEx) {
          Files.move(backupTmp, backupJar, StandardCopyOption.REPLACE_EXISTING);
        }
      } finally {
        deleteQuietly(backupTmp);
      }
    }

    if (safeToInstallCheck != null && !safeToInstallCheck.getAsBoolean()) {
      throw new IllegalStateException(
          "Deferred laptop update install: robot or app became active.");
    }
    if (beforeSpawn != null) {
      beforeSpawn.run();
    }
    Path relaunchJavaExe = UpdateSwapLauncher.resolveJavaExecutable(preferJavaw);
    List<String> args = relaunchArgs != null ? List.copyOf(relaunchArgs) : List.of();
    if (customHandoffLauncher) {
      handoffLauncher.launchSwapAndRelaunch(
          ProcessHandle.current().pid(), absTarget, absStaged, backupJar, relaunchJavaExe, args);
    } else {
      UpdateSwapLauncher.spawnPlatformSwapHelper(
          ProcessHandle.current().pid(),
          absTarget,
          absStaged,
          backupJar,
          relaunchJavaExe,
          args,
          relaunchMarker);
    }
    return actualSha;
  }

  /**
   * Validates {@code FluxTray.jar.bak} (JAR structure and {@code --self-test}), copies it to a
   * staging file, runs {@code beforeSpawn}, and spawns the swap-and-relaunch helper to restore it.
   * Performs zero network calls.
   */
  public String recoverFromBackup(
      Path targetJar,
      List<String> relaunchArgs,
      boolean preferJavaw,
      BooleanSupplier safeToInstallCheck,
      BiConsumerWithIo<String, String> beforeSpawn)
      throws IOException {
    if (safeToInstallCheck != null && !safeToInstallCheck.getAsBoolean()) {
      throw new IllegalStateException("Cannot recover backup: FluxTray is not idle/safe.");
    }
    if (targetJar == null || targetJar.getParent() == null) {
      throw new IOException("Running FluxTray.jar path is unknown.");
    }
    Path absTarget = targetJar.toAbsolutePath().normalize();
    Path backupJar = backupJarPathFor(absTarget);
    if (!Files.isRegularFile(backupJar)) {
      throw new IOException("No backup JAR (FluxTray.jar.bak) found next to FluxTray.jar.");
    }
    try {
      ReleaseVersionHelper.verifyJarArchiveStructure(backupJar);
    } catch (IOException jarEx) {
      throw new ReleaseIntegrityException(
          "Backup JAR failed structure check: " + jarEx.getMessage(), jarEx);
    }
    Path cliJavaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
    if (!selfTest.verifyStagedJar(cliJavaExe, backupJar)) {
      throw new ReleaseIntegrityException("Backup JAR failed --self-test; refusing recovery swap.");
    }
    String backupSha = ReleaseVersionHelper.sha256Hex(Files.readAllBytes(backupJar));
    String backupVersion = readJarImplementationVersion(backupJar);
    Path recoverStage = absTarget.getParent().resolve(absTarget.getFileName() + ".recover");
    try {
      Files.copy(backupJar, recoverStage, StandardCopyOption.REPLACE_EXISTING);
      if (safeToInstallCheck != null && !safeToInstallCheck.getAsBoolean()) {
        deleteQuietly(recoverStage);
        throw new IllegalStateException("Deferred backup recovery: robot or app became active.");
      }
      if (beforeSpawn != null) {
        beforeSpawn.accept(backupSha, backupVersion);
      }
      Path relaunchJavaExe = UpdateSwapLauncher.resolveJavaExecutable(preferJavaw);
      List<String> args = relaunchArgs != null ? List.copyOf(relaunchArgs) : List.of();
      if (customHandoffLauncher) {
        handoffLauncher.launchSwapAndRelaunch(
            ProcessHandle.current().pid(),
            absTarget,
            recoverStage,
            backupJar,
            relaunchJavaExe,
            args);
      } else {
        UpdateSwapLauncher.spawnPlatformSwapHelper(
            ProcessHandle.current().pid(),
            absTarget,
            recoverStage,
            backupJar,
            relaunchJavaExe,
            args,
            null);
      }
      return backupSha;
    } catch (IOException | RuntimeException ex) {
      deleteQuietly(recoverStage);
      throw ex;
    }
  }

  /** Callback invoked after validation/backup and strictly before spawning the swap helper. */
  @FunctionalInterface
  public interface RunnableWithIo {
    void run() throws IOException;
  }

  /** Two-argument callback invoked strictly before spawning a recovery swap helper. */
  @FunctionalInterface
  public interface BiConsumerWithIo<A, B> {
    void accept(A first, B second) throws IOException;
  }

  static String readJarImplementationVersion(Path jarPath) {
    try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jarPath.toFile())) {
      java.util.jar.Manifest mf = jf.getManifest();
      if (mf != null) {
        String ver = mf.getMainAttributes().getValue("Implementation-Version");
        if (ver != null && !ver.isBlank()) {
          return ReleaseVersionHelper.normalizeVersion(ver);
        }
      }
    } catch (IOException ignored) {
    }
    return "";
  }

  private static boolean isValidJarArchive(Path jarPath) {
    try {
      ReleaseVersionHelper.verifyJarArchiveStructure(jarPath);
      return true;
    } catch (IOException ex) {
      return false;
    }
  }

  /**
   * Checks GitHub Releases, downloads and verifies {@code FluxTray.jar} against {@code
   * FluxTray.jar.sha256}, runs {@code --self-test} on the staged JAR, backs up {@code targetJar},
   * and launches the detached swap-and-relaunch helper.
   */
  public UpdateOutcome checkAndStageUpdate(
      Path targetJar,
      List<String> relaunchArgs,
      boolean preferJavaw,
      BooleanSupplier safeToRestartCheck)
      throws IOException {
    if (targetJar == null || !Files.isRegularFile(targetJar)) {
      return new UpdateOutcome(
          false,
          false,
          currentVersion,
          currentVersion,
          null,
          "Not running from a packaged FluxTray.jar; skipping auto-update.");
    }
    Optional<ReleaseInfo> latestOpt = fetchLatestRelease();
    if (latestOpt.isEmpty()) {
      return new UpdateOutcome(
          false, false, currentVersion, currentVersion, null, "No published GitHub Release found.");
    }
    ReleaseInfo latest = latestOpt.get();
    if (latest.draft() || latest.prerelease()) {
      return new UpdateOutcome(
          false,
          false,
          currentVersion,
          latest.version(),
          null,
          "Skipping draft/prerelease " + latest.tagName());
    }
    if (!ReleaseVersionHelper.isNewerVersion(currentVersion, latest.version())) {
      return new UpdateOutcome(
          false,
          false,
          currentVersion,
          latest.version(),
          null,
          "FluxTray " + currentVersion + " is already up to date.");
    }
    if (latest.tagName().equals(lastFailedTag)) {
      return new UpdateOutcome(
          true,
          false,
          currentVersion,
          latest.version(),
          null,
          "Skipping previously failed release " + latest.tagName() + " until restart.");
    }
    if (latest.jarDownloadUrl() == null
        || latest.jarDownloadUrl().isBlank()
        || latest.sha256DownloadUrl() == null
        || latest.sha256DownloadUrl().isBlank()) {
      lastFailedTag = latest.tagName();
      throw new ReleaseIntegrityException(
          "Refusing unsigned/unverified release "
              + latest.tagName()
              + ": missing FluxTray.jar or FluxTray.jar.sha256 asset.");
    }

    Path absTarget = targetJar.toAbsolutePath().normalize();
    Path parentDir = absTarget.getParent();
    Path stagedJar = parentDir.resolve(absTarget.getFileName().toString() + ".new");
    Path backupJar = parentDir.resolve(absTarget.getFileName().toString() + ".bak");

    try {
      HttpResult shaRes =
          httpGet.get(
              latest.sha256DownloadUrl(),
              "application/octet-stream",
              authToken,
              Duration.ofSeconds(20));
      if (shaRes.statusCode() < 200 || shaRes.statusCode() >= 300) {
        throw new IOException(
            "Failed to download " + SHA256_ASSET_NAME + " (HTTP " + shaRes.statusCode() + ")");
      }
      String expectedSha256 = ReleaseVersionHelper.parseSha256Digest(shaRes.bodyText());
      if (expectedSha256 == null) {
        throw new ReleaseIntegrityException("Malformed " + SHA256_ASSET_NAME + " checksum asset");
      }

      HttpResult jarRes =
          httpGet.get(
              latest.jarDownloadUrl(),
              "application/octet-stream",
              authToken,
              Duration.ofSeconds(120));
      if (jarRes.statusCode() < 200
          || jarRes.statusCode() >= 300
          || jarRes.body() == null
          || jarRes.body().length == 0) {
        throw new IOException(
            "Failed to download " + JAR_ASSET_NAME + " (HTTP " + jarRes.statusCode() + ")");
      }

      String actualSha256 = ReleaseVersionHelper.sha256Hex(jarRes.body());
      if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
        throw new ReleaseIntegrityException(
            "SHA-256 mismatch for "
                + latest.tagName()
                + ": expected="
                + expectedSha256
                + ", actual="
                + actualSha256);
      }

      Files.write(stagedJar, jarRes.body());
      try {
        ReleaseVersionHelper.verifyJarArchiveStructure(stagedJar);
      } catch (IOException jarEx) {
        throw new ReleaseIntegrityException(jarEx.getMessage(), jarEx);
      }

      Path cliJavaExe = UpdateSwapLauncher.resolveJavaExecutable(false);
      if (!selfTest.verifyStagedJar(cliJavaExe, stagedJar)) {
        throw new ReleaseIntegrityException(
            "Staged " + latest.tagName() + " failed --self-test verification");
      }

      if (safeToRestartCheck != null && !safeToRestartCheck.getAsBoolean()) {
        Files.deleteIfExists(stagedJar);
        return new UpdateOutcome(
            true,
            false,
            currentVersion,
            latest.version(),
            null,
            "Deferred restart for " + latest.tagName() + ": robot became active.");
      }

      if (isValidJarArchive(absTarget) || !Files.isRegularFile(backupJar)) {
        Path backupTmp = backupJar.resolveSibling(backupJar.getFileName().toString() + ".tmp");
        try {
          Files.copy(absTarget, backupTmp, StandardCopyOption.REPLACE_EXISTING);
          try {
            Files.move(
                backupTmp,
                backupJar,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
          } catch (IOException atomicEx) {
            Files.move(backupTmp, backupJar, StandardCopyOption.REPLACE_EXISTING);
          }
        } finally {
          deleteQuietly(backupTmp);
        }
      }
      Path relaunchJavaExe = UpdateSwapLauncher.resolveJavaExecutable(preferJavaw);
      handoffLauncher.launchSwapAndRelaunch(
          ProcessHandle.current().pid(),
          absTarget,
          stagedJar,
          backupJar,
          relaunchJavaExe,
          relaunchArgs != null ? List.copyOf(relaunchArgs) : List.of());

      return new UpdateOutcome(
          true,
          true,
          currentVersion,
          latest.version(),
          stagedJar,
          "Verified "
              + latest.tagName()
              + " (sha256="
              + actualSha256.substring(0, 12)
              + ") and scheduled restart.");
    } catch (ReleaseIntegrityException ex) {
      lastFailedTag = latest.tagName();
      deleteQuietly(stagedJar);
      throw ex;
    } catch (IOException | RuntimeException ex) {
      deleteQuietly(stagedJar);
      throw ex;
    }
  }

  static boolean isSameOrigin(URI a, URI b) {
    if (a == null || b == null) {
      return false;
    }
    String sA = a.getScheme() != null ? a.getScheme().toLowerCase(Locale.ROOT) : "";
    String sB = b.getScheme() != null ? b.getScheme().toLowerCase(Locale.ROOT) : "";
    String hA = a.getHost() != null ? a.getHost().toLowerCase(Locale.ROOT) : "";
    String hB = b.getHost() != null ? b.getHost().toLowerCase(Locale.ROOT) : "";
    return !sA.isEmpty()
        && sA.equals(sB)
        && !hA.isEmpty()
        && hA.equals(hB)
        && effectivePort(a) == effectivePort(b);
  }

  private static int effectivePort(URI uri) {
    if (uri.getPort() > 0) {
      return uri.getPort();
    }
    String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
    return "https".equals(scheme) ? 443 : ("http".equals(scheme) ? 80 : -1);
  }

  private static HttpResult jdkHttpGet(
      String url, String acceptHeader, String authToken, Duration timeout) throws IOException {
    URI initialUri = URI.create(url);
    URI currentUri = initialUri;
    for (int hop = 0; hop <= MAX_HTTP_REDIRECTS; hop++) {
      HttpRequest.Builder req =
          HttpRequest.newBuilder(currentUri)
              .timeout(timeout)
              .header("User-Agent", "FluxTray/" + detectCurrentVersion())
              .header("Accept", acceptHeader != null ? acceptHeader : "*/*")
              .GET();
      if (authToken != null && !authToken.isBlank() && isSameOrigin(initialUri, currentUri)) {
        req.header("Authorization", "Bearer " + authToken);
      }
      HttpResponse<byte[]> response;
      try {
        response = SHARED_HTTP_CLIENT.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted fetching " + currentUri, e);
      }
      int status = response.statusCode();
      if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
        Optional<String> loc = response.headers().firstValue("Location");
        if (loc.isEmpty() || loc.get().isBlank()) {
          return new HttpResult(status, response.body());
        }
        URI nextUri = currentUri.resolve(loc.get().trim());
        if ("https".equalsIgnoreCase(currentUri.getScheme())
            && !"https".equalsIgnoreCase(nextUri.getScheme())) {
          throw new IOException("Blocked insecure HTTPS -> HTTP redirect to " + nextUri);
        }
        currentUri = nextUri;
        continue;
      }
      return new HttpResult(status, response.body());
    }
    throw new IOException("Too many redirects fetching " + url);
  }

  private static void deleteQuietly(Path path) {
    if (path != null) {
      try {
        Files.deleteIfExists(path);
      } catch (IOException ignored) {
      }
    }
  }
}
