package frc.flux.tray;

import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Strictly headless atomic persistence for {@code FluxTray.jar} laptop-app update status, staged
 * release metadata, and pending swap/relaunch verification ({@code TRAY-UX-06}).
 *
 * <p>Stored at {@code <stateDir>/laptop-update-state.json}, kept completely separate from robot
 * code deployment state. Offline, failed, or missing-check states never report the app as current.
 */
public final class LaptopUpdateStateStore {

  public static final String STATE_FILE_NAME = "laptop-update-state.json";
  public static final String RELAUNCH_MARKER_NAME = "relaunch-ready.marker";
  public static final String RELAUNCH_EXIT_MARKER_NAME = "relaunch-ready.marker.exit";
  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT)
          .withZone(ZoneOffset.UTC);

  /** Status of the most recent laptop-app release check against the authoritative source. */
  public enum CheckStatus {
    NEVER_CHECKED("Unknown — never checked (offline never means current)"),
    OFFLINE_OR_UNREACHABLE("Offline or unreachable — cannot confirm current"),
    CHECK_FAILED("Check failed — cannot confirm current"),
    NO_RELEASE_PUBLISHED("No stable release published yet — cannot confirm current"),
    UP_TO_DATE("Up to date"),
    UPDATE_AVAILABLE("Update available"),
    STAGED_READY("Staged and verified — ready to install when idle");

    private final String label;

    CheckStatus(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    static CheckStatus fromName(String raw) {
      if (raw == null || raw.isBlank()) {
        return NEVER_CHECKED;
      }
      try {
        return CheckStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException ex) {
        return NEVER_CHECKED;
      }
    }
  }

  /** Outcome of post-swap relaunch verification recorded on the next startup. */
  public enum RelaunchStatus {
    NONE("None"),
    PENDING("Restart scheduled — awaiting relaunch verification"),
    VERIFIED("Verified after relaunch"),
    RECOVERED_FROM_BACKUP("Recovered from backup"),
    FAILED_VERSION_MISMATCH("Failed — version or checksum mismatch after relaunch"),
    RECOVERY_FAILED("Backup recovery failed");

    private final String label;

    RelaunchStatus(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    static RelaunchStatus fromName(String raw) {
      if (raw == null || raw.isBlank()) {
        return NONE;
      }
      try {
        return RelaunchStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException ex) {
        return NONE;
      }
    }
  }

  /** Verified {@code FluxTray.jar.new} staged on disk for later offline installation when idle. */
  public record StagedRelease(
      String version,
      String tagName,
      String sha256,
      String stagedJarPath,
      long stagedAtEpochMs,
      String sourceRepo) {

    public StagedRelease {
      version = safe(version);
      tagName = safe(tagName);
      sha256 = safe(sha256).toLowerCase(Locale.ROOT);
      stagedJarPath = safe(stagedJarPath);
      stagedAtEpochMs = Math.max(0L, stagedAtEpochMs);
      sourceRepo = safe(sourceRepo);
    }

    public boolean isValidMetadata() {
      return !version.isEmpty() && sha256.length() == 64 && !stagedJarPath.isEmpty();
    }

    public String shortSha() {
      return sha256.length() >= 12 ? sha256.substring(0, 12) : sha256;
    }
  }

  /** Persisted intent recorded before spawning the detached swap-and-relaunch helper. */
  public record PendingSwap(
      String previousVersion,
      String previousSha256,
      String targetVersion,
      String targetTag,
      String targetSha256,
      String targetJarPath,
      String stagedJarPath,
      String backupJarPath,
      long initiatedAtEpochMs,
      boolean recovery) {

    public PendingSwap {
      previousVersion = safe(previousVersion);
      previousSha256 = safe(previousSha256).toLowerCase(Locale.ROOT);
      targetVersion = safe(targetVersion);
      targetTag = safe(targetTag);
      targetSha256 = safe(targetSha256).toLowerCase(Locale.ROOT);
      targetJarPath = safe(targetJarPath);
      stagedJarPath = safe(stagedJarPath);
      backupJarPath = safe(backupJarPath);
      initiatedAtEpochMs = Math.max(0L, initiatedAtEpochMs);
    }

    public boolean isPresent() {
      return !targetVersion.isEmpty() || !targetSha256.isEmpty();
    }
  }

  /** Persisted laptop-app update state. */
  public record LaptopUpdateState(
      String installedVersion,
      String installedSha256,
      String sourceRepo,
      CheckStatus checkStatus,
      String availableVersion,
      String availableTag,
      long lastCheckEpochMs,
      long lastSuccessfulCheckEpochMs,
      String lastError,
      StagedRelease staged,
      PendingSwap pendingSwap,
      RelaunchStatus relaunchStatus,
      String relaunchMessage,
      long relaunchVerifiedAtEpochMs) {

    public LaptopUpdateState {
      installedVersion = safe(installedVersion);
      installedSha256 = safe(installedSha256).toLowerCase(Locale.ROOT);
      sourceRepo =
          !safe(sourceRepo).isEmpty() ? safe(sourceRepo) : GitHubReleaseUpdater.DEFAULT_REPO;
      checkStatus = checkStatus != null ? checkStatus : CheckStatus.NEVER_CHECKED;
      availableVersion = safe(availableVersion);
      availableTag = safe(availableTag);
      lastCheckEpochMs = Math.max(0L, lastCheckEpochMs);
      lastSuccessfulCheckEpochMs = Math.max(0L, lastSuccessfulCheckEpochMs);
      lastError = sanitize(lastError);
      staged = (staged != null && staged.isValidMetadata()) ? staged : null;
      pendingSwap = (pendingSwap != null && pendingSwap.isPresent()) ? pendingSwap : null;
      relaunchStatus = relaunchStatus != null ? relaunchStatus : RelaunchStatus.NONE;
      relaunchMessage = sanitize(relaunchMessage);
      relaunchVerifiedAtEpochMs = Math.max(0L, relaunchVerifiedAtEpochMs);
    }

    public static LaptopUpdateState initial(String installedVersion, String sourceRepo) {
      return new LaptopUpdateState(
          installedVersion,
          "",
          sourceRepo,
          CheckStatus.NEVER_CHECKED,
          "",
          "",
          0L,
          0L,
          "",
          null,
          null,
          RelaunchStatus.NONE,
          "",
          0L);
    }
  }

  /** Result of startup relaunch verification against any persisted {@link PendingSwap}. */
  public record RelaunchVerification(
      boolean hadPendingSwap,
      RelaunchStatus status,
      String expectedVersion,
      String runningVersion,
      String message,
      LaptopUpdateState updatedState) {}

  /** UI snapshot combining persisted update state with live runtime readiness flags. */
  public record LaptopUpdateView(
      LaptopUpdateState state,
      boolean runningFromJar,
      boolean autoUpdateEnabled,
      boolean backupPresent,
      boolean operationInFlight,
      String installBlockReason) {

    public LaptopUpdateView {
      state =
          state != null
              ? state
              : LaptopUpdateState.initial(
                  ReleaseVersionHelper.detectCurrentVersion(), GitHubReleaseUpdater.DEFAULT_REPO);
      installBlockReason = safe(installBlockReason);
    }

    public boolean canCheckNow(boolean driving) {
      return !operationInFlight && !driving;
    }

    public boolean canStageNow(boolean driving) {
      if (operationInFlight || driving || !runningFromJar) {
        return false;
      }
      StagedRelease staged = state.staged();
      if (staged != null
          && !state.availableVersion().isEmpty()
          && staged.version().equalsIgnoreCase(state.availableVersion())) {
        return false;
      }
      return true;
    }

    public boolean canInstallNow() {
      return !operationInFlight
          && runningFromJar
          && state.staged() != null
          && installBlockReason.isEmpty();
    }

    public boolean canRecoverBackupNow() {
      return !operationInFlight && runningFromJar && backupPresent && installBlockReason.isEmpty();
    }

    public String formatPlainSummary(long nowMs) {
      StringBuilder sb = new StringBuilder(420);
      sb.append("Authoritative source : ")
          .append(GitHubReleaseUpdater.formatAuthoritativeSource(state.sourceRepo()))
          .append('\n');
      sb.append("Offline copies       : Drive / USB copies are manual only, not an update feed.\n");
      sb.append("Installed version    : ")
          .append(state.installedVersion().isEmpty() ? "unknown" : state.installedVersion());
      if (!runningFromJar) {
        sb.append(" (unpacked run — install requires FluxTray.jar)");
      }
      sb.append('\n');
      sb.append("Available version    : ")
          .append(
              state.availableVersion().isEmpty()
                  ? "Unknown (check online)"
                  : state.availableVersion());
      if (state.checkStatus() == CheckStatus.OFFLINE_OR_UNREACHABLE
          || state.checkStatus() == CheckStatus.CHECK_FAILED) {
        if (!state.availableVersion().isEmpty()) {
          sb.append(" (from prior online check — may be stale)");
        }
      }
      sb.append('\n');
      sb.append("Status               : ");
      if (operationInFlight) {
        sb.append("Checking or staging laptop update...\n");
      } else if (state.checkStatus() == CheckStatus.UP_TO_DATE
          && state.lastSuccessfulCheckEpochMs() > 0L) {
        sb.append("Up to date as of ")
            .append(TS_FMT.format(Instant.ofEpochMilli(state.lastSuccessfulCheckEpochMs())))
            .append('\n');
      } else if (state.checkStatus() == CheckStatus.UP_TO_DATE) {
        sb.append(CheckStatus.NEVER_CHECKED.label()).append('\n');
      } else {
        sb.append(state.checkStatus().label()).append('\n');
      }
      sb.append("Last check attempt   : ")
          .append(formatTimeWithAge(state.lastCheckEpochMs(), nowMs))
          .append('\n');
      sb.append("Last online check    : ")
          .append(formatTimeWithAge(state.lastSuccessfulCheckEpochMs(), nowMs))
          .append('\n');
      sb.append("Background staging   : ")
          .append(
              autoUpdateEnabled ? "Enabled (--auto-update; stage only)" : "Manual only (default)")
          .append('\n');
      StagedRelease staged = state.staged();
      sb.append("Staged update        : ");
      if (staged != null) {
        sb.append(staged.version())
            .append(" (sha256=")
            .append(staged.shortSha())
            .append(", ready to install offline when idle)\n");
      } else {
        sb.append("None\n");
      }
      sb.append("Backup JAR (.bak)    : ").append(backupPresent ? "Present\n" : "None\n");
      sb.append("Install readiness    : ")
          .append(
              !runningFromJar
                  ? "Unavailable (not running from FluxTray.jar)"
                  : (installBlockReason.isEmpty()
                      ? "Idle and safe to install"
                      : "Blocked — " + installBlockReason))
          .append('\n');
      if (state.relaunchStatus() != RelaunchStatus.NONE) {
        sb.append("Last relaunch        : ").append(state.relaunchStatus().label());
        if (!state.relaunchMessage().isEmpty()) {
          sb.append(" — ").append(state.relaunchMessage());
        }
        if (state.relaunchVerifiedAtEpochMs() > 0L) {
          sb.append(" [")
              .append(TS_FMT.format(Instant.ofEpochMilli(state.relaunchVerifiedAtEpochMs())))
              .append(']');
        }
        sb.append('\n');
      }
      if (!state.lastError().isEmpty()) {
        sb.append("Last error           : ").append(state.lastError()).append('\n');
      }
      return sb.toString();
    }
  }

  private final Path stateFile;
  private final LongSupplier clockMs;
  private final LocalFileSupport.WritePort writer;

  public LaptopUpdateStateStore(Path stateDir, LongSupplier clockMs) {
    this(stateDir, clockMs, LocalFileSupport.DEFAULT_WRITER);
  }

  LaptopUpdateStateStore(Path stateDir, LongSupplier clockMs, LocalFileSupport.WritePort writer) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    this.stateFile = stateDir.resolve(STATE_FILE_NAME);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.writer = writer != null ? writer : LocalFileSupport.DEFAULT_WRITER;
  }

  public Path stateFile() {
    return stateFile;
  }

  public static Path relaunchMarkerPath(Path stateDir) {
    Objects.requireNonNull(stateDir, "stateDir must not be null");
    return stateDir.resolve(RELAUNCH_MARKER_NAME);
  }

  /** Writes the readiness marker confirming the relaunched tray process completed startup. */
  public static void writeRelaunchReadyMarker(Path stateDir, String runningVersion) {
    if (stateDir == null) {
      return;
    }
    try {
      String payload =
          "version="
              + ReleaseVersionHelper.normalizeVersion(safe(runningVersion))
              + "\npid="
              + ProcessHandle.current().pid()
              + "\n";
      LocalFileSupport.writeStringAtomic(relaunchMarkerPath(stateDir), payload, false);
      Files.deleteIfExists(stateDir.resolve(RELAUNCH_EXIT_MARKER_NAME));
    } catch (IOException ignored) {
    }
  }

  public synchronized LaptopUpdateState loadOrInitial(String installedVersion, String sourceRepo) {
    return load().orElseGet(() -> LaptopUpdateState.initial(installedVersion, sourceRepo));
  }

  public synchronized Optional<LaptopUpdateState> load() {
    if (!Files.isRegularFile(stateFile)) {
      return Optional.empty();
    }
    try {
      String raw = Files.readString(stateFile, StandardCharsets.UTF_8);
      if (raw.isBlank()) {
        return Optional.empty();
      }
      Map<String, String> f = FluxJson.parseFlatObject(raw);
      StagedRelease staged =
          new StagedRelease(
              FluxJson.optionalString(f, "stagedVersion", ""),
              FluxJson.optionalString(f, "stagedTag", ""),
              FluxJson.optionalString(f, "stagedSha256", ""),
              FluxJson.optionalString(f, "stagedJarPath", ""),
              parseLong(f.get("stagedAtEpochMs")),
              FluxJson.optionalString(f, "stagedSourceRepo", ""));
      PendingSwap pending =
          new PendingSwap(
              FluxJson.optionalString(f, "pendingPrevVersion", ""),
              FluxJson.optionalString(f, "pendingPrevSha256", ""),
              FluxJson.optionalString(f, "pendingTargetVersion", ""),
              FluxJson.optionalString(f, "pendingTargetTag", ""),
              FluxJson.optionalString(f, "pendingTargetSha256", ""),
              FluxJson.optionalString(f, "pendingTargetJarPath", ""),
              FluxJson.optionalString(f, "pendingStagedJarPath", ""),
              FluxJson.optionalString(f, "pendingBackupJarPath", ""),
              parseLong(f.get("pendingInitiatedAtEpochMs")),
              "true".equalsIgnoreCase(f.get("pendingRecovery")));
      CheckStatus status = CheckStatus.fromName(f.get("checkStatus"));
      long lastOk = parseLong(f.get("lastSuccessfulCheckEpochMs"));
      if (status == CheckStatus.UP_TO_DATE && lastOk <= 0L) {
        status = CheckStatus.NEVER_CHECKED;
      }
      return Optional.of(
          new LaptopUpdateState(
              FluxJson.optionalString(f, "installedVersion", ""),
              FluxJson.optionalString(f, "installedSha256", ""),
              FluxJson.optionalString(f, "sourceRepo", GitHubReleaseUpdater.DEFAULT_REPO),
              status,
              FluxJson.optionalString(f, "availableVersion", ""),
              FluxJson.optionalString(f, "availableTag", ""),
              parseLong(f.get("lastCheckEpochMs")),
              lastOk,
              FluxJson.optionalString(f, "lastError", ""),
              staged.isValidMetadata() ? staged : null,
              pending.isPresent() ? pending : null,
              RelaunchStatus.fromName(f.get("relaunchStatus")),
              FluxJson.optionalString(f, "relaunchMessage", ""),
              parseLong(f.get("relaunchVerifiedAtEpochMs"))));
    } catch (IOException | IllegalArgumentException ex) {
      return Optional.empty();
    }
  }

  public synchronized LaptopUpdateState save(LaptopUpdateState state) {
    Objects.requireNonNull(state, "state must not be null");
    try {
      writer.writeStringAtomic(stateFile, formatJson(state), true);
    } catch (IOException ignored) {
    }
    return state;
  }

  public synchronized LaptopUpdateState saveStrict(LaptopUpdateState state) throws IOException {
    Objects.requireNonNull(state, "state must not be null");
    writer.writeStringAtomic(stateFile, formatJson(state), true);
    return state;
  }

  /** Records a completed online release check while retaining any matching staged artifact. */
  public synchronized LaptopUpdateState recordOnlineCheck(
      String installedVersion,
      String installedSha256,
      String sourceRepo,
      CheckStatus outcomeStatus,
      String availableVersion,
      String availableTag) {
    long now = clockMs.getAsLong();
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    StagedRelease keepStaged = keepMatchingStaged(prev.staged(), installedVersion, sourceRepo);
    CheckStatus effective = outcomeStatus;
    if (effective == CheckStatus.UP_TO_DATE) {
      if (keepStaged != null
          && !ReleaseVersionHelper.isNewerVersion(installedVersion, keepStaged.version())) {
        keepStaged = null;
      }
    } else if (effective == CheckStatus.UPDATE_AVAILABLE
        && keepStaged != null
        && keepStaged.version().equalsIgnoreCase(safe(availableVersion))) {
      effective = CheckStatus.STAGED_READY;
    }
    return save(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            effective,
            availableVersion,
            availableTag,
            now,
            now,
            "",
            keepStaged,
            prev.pendingSwap(),
            prev.relaunchStatus(),
            prev.relaunchMessage(),
            prev.relaunchVerifiedAtEpochMs()));
  }

  /**
   * Records an offline or failed check. Never reports {@link CheckStatus#UP_TO_DATE}; preserves the
   * prior successful check timestamp and any already-staged verified release.
   */
  public synchronized LaptopUpdateState recordCheckFailure(
      String installedVersion,
      String installedSha256,
      String sourceRepo,
      boolean offlineOrUnreachable,
      String errorMessage) {
    long now = clockMs.getAsLong();
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    StagedRelease keepStaged = keepMatchingStaged(prev.staged(), installedVersion, sourceRepo);
    CheckStatus status =
        offlineOrUnreachable ? CheckStatus.OFFLINE_OR_UNREACHABLE : CheckStatus.CHECK_FAILED;
    String detail =
        safe(errorMessage).isEmpty()
            ? (offlineOrUnreachable ? "Network unreachable" : "Release check failed")
            : errorMessage;
    return save(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            status,
            prev.availableVersion(),
            prev.availableTag(),
            now,
            prev.lastSuccessfulCheckEpochMs(),
            detail,
            keepStaged,
            prev.pendingSwap(),
            prev.relaunchStatus(),
            prev.relaunchMessage(),
            prev.relaunchVerifiedAtEpochMs()));
  }

  /** Records a verified staged release ready for later offline installation when idle. */
  public synchronized LaptopUpdateState recordStaged(
      String installedVersion, String installedSha256, String sourceRepo, StagedRelease staged) {
    Objects.requireNonNull(staged, "staged must not be null");
    long now = clockMs.getAsLong();
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    return save(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            CheckStatus.STAGED_READY,
            staged.version(),
            staged.tagName(),
            now,
            now,
            "",
            staged,
            prev.pendingSwap(),
            prev.relaunchStatus(),
            prev.relaunchMessage(),
            prev.relaunchVerifiedAtEpochMs()));
  }

  /** Records a pending swap intent immediately before spawning the detached swap helper. */
  public synchronized LaptopUpdateState recordPendingSwap(
      String installedVersion, String installedSha256, String sourceRepo, PendingSwap pending)
      throws IOException {
    Objects.requireNonNull(pending, "pending must not be null");
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    return saveStrict(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            prev.checkStatus(),
            prev.availableVersion(),
            prev.availableTag(),
            prev.lastCheckEpochMs(),
            prev.lastSuccessfulCheckEpochMs(),
            "",
            prev.staged(),
            pending,
            RelaunchStatus.PENDING,
            (pending.recovery() ? "Recovering backup " : "Installing FluxTray ")
                + pending.targetVersion()
                + "; awaiting relaunch verification.",
            0L));
  }

  /** Clears a pending swap if spawning the swap helper itself failed before exit. */
  public synchronized LaptopUpdateState clearPendingSwapOnLaunchFailure(
      String installedVersion,
      String installedSha256,
      String sourceRepo,
      boolean wasRecovery,
      String errorMessage) {
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    return save(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            prev.checkStatus(),
            prev.availableVersion(),
            prev.availableTag(),
            prev.lastCheckEpochMs(),
            prev.lastSuccessfulCheckEpochMs(),
            errorMessage,
            prev.staged(),
            null,
            wasRecovery ? RelaunchStatus.RECOVERY_FAILED : RelaunchStatus.NONE,
            wasRecovery ? sanitize(errorMessage) : prev.relaunchMessage(),
            wasRecovery ? clockMs.getAsLong() : prev.relaunchVerifiedAtEpochMs()));
  }

  /** Clears stale staged metadata (e.g. if the staged JAR disappeared or failed re-validation). */
  public synchronized LaptopUpdateState clearStaged(
      String installedVersion, String installedSha256, String sourceRepo, String errorMessage) {
    LaptopUpdateState prev = loadOrInitial(installedVersion, sourceRepo);
    CheckStatus nextStatus = prev.checkStatus();
    if (nextStatus == CheckStatus.STAGED_READY) {
      nextStatus =
          (!prev.availableVersion().isEmpty()
                  && ReleaseVersionHelper.isNewerVersion(installedVersion, prev.availableVersion()))
              ? CheckStatus.UPDATE_AVAILABLE
              : CheckStatus.NEVER_CHECKED;
    }
    return save(
        new LaptopUpdateState(
            installedVersion,
            preserveSha(prev, installedVersion, installedSha256),
            sourceRepo,
            nextStatus,
            prev.availableVersion(),
            prev.availableTag(),
            prev.lastCheckEpochMs(),
            prev.lastSuccessfulCheckEpochMs(),
            errorMessage != null ? errorMessage : prev.lastError(),
            null,
            prev.pendingSwap(),
            prev.relaunchStatus(),
            prev.relaunchMessage(),
            prev.relaunchVerifiedAtEpochMs()));
  }

  /**
   * Reconciles any persisted {@link PendingSwap} against the actually running version and JAR
   * SHA-256 on startup, returning the verified outcome.
   */
  public synchronized RelaunchVerification verifyRelaunchOnStartup(
      String runningVersion, String runningSha256, String sourceRepo) {
    String normRun = ReleaseVersionHelper.normalizeVersion(safe(runningVersion));
    String normSha = safe(runningSha256).toLowerCase(Locale.ROOT);
    long now = clockMs.getAsLong();
    LaptopUpdateState prev = loadOrInitial(normRun, sourceRepo);
    try {
      Files.deleteIfExists(stateFile.resolveSibling(RELAUNCH_EXIT_MARKER_NAME));
    } catch (IOException ignored) {
    }
    PendingSwap pending = prev.pendingSwap();
    if (pending == null || !pending.isPresent()) {
      StagedRelease pruned = keepMatchingStaged(prev.staged(), normRun, sourceRepo);
      CheckStatus status = prev.checkStatus();
      if (status == CheckStatus.STAGED_READY && pruned == null) {
        status =
            prev.lastSuccessfulCheckEpochMs() > 0L
                    && !prev.availableVersion().isEmpty()
                    && prev.availableVersion().equalsIgnoreCase(normRun)
                ? CheckStatus.UP_TO_DATE
                : CheckStatus.NEVER_CHECKED;
      } else if (status == CheckStatus.UP_TO_DATE
          && !prev.installedVersion().isEmpty()
          && !prev.installedVersion().equalsIgnoreCase(normRun)) {
        status = CheckStatus.NEVER_CHECKED;
      }
      LaptopUpdateState synced =
          new LaptopUpdateState(
              normRun,
              normSha,
              sourceRepo,
              status,
              prev.availableVersion(),
              prev.availableTag(),
              prev.lastCheckEpochMs(),
              prev.lastSuccessfulCheckEpochMs(),
              prev.lastError(),
              pruned,
              null,
              prev.relaunchStatus(),
              prev.relaunchMessage(),
              prev.relaunchVerifiedAtEpochMs());
      if (!synced.equals(prev) && Files.isRegularFile(stateFile)) {
        save(synced);
      }
      return new RelaunchVerification(
          false, synced.relaunchStatus(), "", normRun, synced.relaunchMessage(), synced);
    }

    boolean targetShaMatches =
        pending.targetSha256().isEmpty() || pending.targetSha256().equalsIgnoreCase(normSha);
    boolean targetVerMatches =
        pending.targetVersion().isEmpty()
            || ReleaseVersionHelper.normalizeVersion(pending.targetVersion())
                .equalsIgnoreCase(normRun);
    boolean targetMatched =
        targetVerMatches
            && targetShaMatches
            && (!pending.targetVersion().isEmpty() || !pending.targetSha256().isEmpty());

    boolean prevShaMatches =
        !pending.previousSha256().isEmpty()
            && !normSha.isEmpty()
            && pending.previousSha256().equalsIgnoreCase(normSha);
    boolean prevVerMatches =
        !pending.previousVersion().isEmpty()
            && ReleaseVersionHelper.normalizeVersion(pending.previousVersion())
                .equalsIgnoreCase(normRun);
    boolean prevMatched =
        !pending.previousSha256().isEmpty() && !normSha.isEmpty() ? prevShaMatches : prevVerMatches;

    RelaunchStatus rStatus;
    String msg;
    CheckStatus nextCheck = prev.checkStatus();
    if (pending.recovery()) {
      if (targetMatched) {
        rStatus = RelaunchStatus.RECOVERED_FROM_BACKUP;
        msg = "Recovered and verified backup FluxTray " + normRun + ".";
        nextCheck =
            !prev.availableVersion().isEmpty()
                    && ReleaseVersionHelper.isNewerVersion(normRun, prev.availableVersion())
                ? CheckStatus.UPDATE_AVAILABLE
                : CheckStatus.NEVER_CHECKED;
      } else {
        rStatus = RelaunchStatus.RECOVERY_FAILED;
        msg =
            "Backup recovery expected FluxTray "
                + pending.targetVersion()
                + ", but running "
                + normRun
                + ".";
      }
    } else if (targetMatched) {
      rStatus = RelaunchStatus.VERIFIED;
      msg = "Updated to FluxTray " + normRun + " and verified after relaunch.";
      if (prev.lastSuccessfulCheckEpochMs() > 0L
          && !prev.availableVersion().isEmpty()
          && !ReleaseVersionHelper.isNewerVersion(normRun, prev.availableVersion())) {
        nextCheck = CheckStatus.UP_TO_DATE;
      } else if (nextCheck == CheckStatus.STAGED_READY) {
        nextCheck = CheckStatus.NEVER_CHECKED;
      }
    } else if (prevMatched) {
      rStatus = RelaunchStatus.RECOVERED_FROM_BACKUP;
      msg =
          "Update to "
              + pending.targetVersion()
              + " did not complete; swap helper restored previous FluxTray "
              + normRun
              + ".";
      nextCheck = CheckStatus.UPDATE_AVAILABLE;
    } else {
      rStatus = RelaunchStatus.FAILED_VERSION_MISMATCH;
      msg =
          "Expected FluxTray "
              + pending.targetVersion()
              + " after swap, but running "
              + normRun
              + ". Use Recover Previous Version if backup is present.";
      nextCheck = CheckStatus.CHECK_FAILED;
    }

    if (!pending.stagedJarPath().isEmpty()
        && !pending.stagedJarPath().equals(pending.backupJarPath())) {
      try {
        Files.deleteIfExists(Path.of(pending.stagedJarPath()));
      } catch (IOException | RuntimeException ignored) {
      }
    }

    LaptopUpdateState updated =
        save(
            new LaptopUpdateState(
                normRun,
                normSha,
                sourceRepo,
                nextCheck,
                prev.availableVersion(),
                prev.availableTag(),
                prev.lastCheckEpochMs(),
                prev.lastSuccessfulCheckEpochMs(),
                (rStatus == RelaunchStatus.VERIFIED || pending.recovery() && targetMatched)
                    ? ""
                    : msg,
                null,
                null,
                rStatus,
                msg,
                now));
    return new RelaunchVerification(true, rStatus, pending.targetVersion(), normRun, msg, updated);
  }

  private static String preserveSha(
      LaptopUpdateState prev, String installedVersion, String candidateSha) {
    String clean = safe(candidateSha).toLowerCase(Locale.ROOT);
    if (!clean.isEmpty()) {
      return clean;
    }
    if (prev != null
        && !prev.installedSha256().isEmpty()
        && prev.installedVersion().equalsIgnoreCase(safe(installedVersion))) {
      return prev.installedSha256();
    }
    return "";
  }

  private static StagedRelease keepMatchingStaged(
      StagedRelease staged, String installedVersion, String sourceRepo) {
    if (staged == null || !staged.isValidMetadata()) {
      return null;
    }
    if (!staged.sourceRepo().isEmpty() && !staged.sourceRepo().equalsIgnoreCase(safe(sourceRepo))) {
      return null;
    }
    if (!ReleaseVersionHelper.isNewerVersion(installedVersion, staged.version())) {
      return null;
    }
    try {
      if (!Files.isRegularFile(Path.of(staged.stagedJarPath()))) {
        return null;
      }
    } catch (RuntimeException ex) {
      return null;
    }
    return staged;
  }

  private static String formatTimeWithAge(long epochMs, long nowMs) {
    if (epochMs <= 0L) {
      return "Never";
    }
    String iso = TS_FMT.format(Instant.ofEpochMilli(epochMs));
    if (nowMs <= epochMs) {
      return iso;
    }
    long sec = (nowMs - epochMs) / 1_000L;
    if (sec < 60L) {
      return iso + " (" + sec + " s ago)";
    }
    long min = sec / 60L;
    if (min < 120L) {
      return iso + " (" + min + " min ago)";
    }
    long hr = min / 60L;
    return iso + " (" + hr + " h ago)";
  }

  private static String formatJson(LaptopUpdateState s) {
    StringBuilder sb = new StringBuilder(640);
    sb.append("{\n");
    str(sb, "installedVersion", s.installedVersion(), true);
    str(sb, "installedSha256", s.installedSha256(), true);
    str(sb, "sourceRepo", s.sourceRepo(), true);
    str(sb, "checkStatus", s.checkStatus().name(), true);
    str(sb, "availableVersion", s.availableVersion(), true);
    str(sb, "availableTag", s.availableTag(), true);
    num(sb, "lastCheckEpochMs", s.lastCheckEpochMs(), true);
    num(sb, "lastSuccessfulCheckEpochMs", s.lastSuccessfulCheckEpochMs(), true);
    str(sb, "lastError", s.lastError(), true);
    StagedRelease st = s.staged();
    str(sb, "stagedVersion", st != null ? st.version() : "", true);
    str(sb, "stagedTag", st != null ? st.tagName() : "", true);
    str(sb, "stagedSha256", st != null ? st.sha256() : "", true);
    str(sb, "stagedJarPath", st != null ? st.stagedJarPath() : "", true);
    num(sb, "stagedAtEpochMs", st != null ? st.stagedAtEpochMs() : 0L, true);
    str(sb, "stagedSourceRepo", st != null ? st.sourceRepo() : "", true);
    PendingSwap ps = s.pendingSwap();
    str(sb, "pendingPrevVersion", ps != null ? ps.previousVersion() : "", true);
    str(sb, "pendingPrevSha256", ps != null ? ps.previousSha256() : "", true);
    str(sb, "pendingTargetVersion", ps != null ? ps.targetVersion() : "", true);
    str(sb, "pendingTargetTag", ps != null ? ps.targetTag() : "", true);
    str(sb, "pendingTargetSha256", ps != null ? ps.targetSha256() : "", true);
    str(sb, "pendingTargetJarPath", ps != null ? ps.targetJarPath() : "", true);
    str(sb, "pendingStagedJarPath", ps != null ? ps.stagedJarPath() : "", true);
    str(sb, "pendingBackupJarPath", ps != null ? ps.backupJarPath() : "", true);
    num(sb, "pendingInitiatedAtEpochMs", ps != null ? ps.initiatedAtEpochMs() : 0L, true);
    sb.append("  \"pendingRecovery\": ").append(ps != null && ps.recovery()).append(",\n");
    str(sb, "relaunchStatus", s.relaunchStatus().name(), true);
    str(sb, "relaunchMessage", s.relaunchMessage(), true);
    num(sb, "relaunchVerifiedAtEpochMs", s.relaunchVerifiedAtEpochMs(), false);
    sb.append("}\n");
    return sb.toString();
  }

  private static void str(StringBuilder sb, String key, String value, boolean comma) {
    sb.append("  \"")
        .append(key)
        .append("\": \"")
        .append(FluxJson.escape(value != null ? value : ""))
        .append(comma ? "\",\n" : "\"\n");
  }

  private static void num(StringBuilder sb, String key, long value, boolean comma) {
    sb.append("  \"").append(key).append("\": ").append(value).append(comma ? ",\n" : "\n");
  }

  private static long parseLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException ex) {
      return 0L;
    }
  }

  static String safe(String s) {
    return s == null ? "" : s.trim();
  }

  static String sanitize(String s) {
    if (s == null || s.isBlank()) {
      return "";
    }
    return LocalFileSupport.sanitizeForSharing(
            s.replace('\r', ' ').replace('\n', ' '), System.getProperty("user.home", ""), "")
        .trim();
  }
}
