package frc.flux.tray;

import frc.lib.fluxfig.FluxJson;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;

/**
 * Pure-Java {@link TargetDataLine} continuous audio recorder ({@code mentor-audio.wav} + {@code
 * audio-sync.json}) preferring {@code 16 kHz} 16-bit signed little-endian mono PCM (~{@code 1.9
 * MB/min}, zero native codec dependencies) with automatic {@code 44.1 kHz} / {@code 48 kHz}
 * fallback format negotiation for USB headsets, capturing while {@code Enabled} plus a {@code
 * 15-second} post-{@code Disabled} narration window.
 */
public final class MultiMicAudioRecorder implements Closeable {

  public static final float SAMPLE_RATE_HZ = 16_000.0f;
  public static final int SAMPLE_SIZE_BITS = 16;
  public static final int CHANNELS = 1;
  public static final int BYTES_PER_SECOND =
      Math.round(SAMPLE_RATE_HZ) * CHANNELS * (SAMPLE_SIZE_BITS / 8);
  public static final AudioFormat CAPTURE_FORMAT =
      new AudioFormat(SAMPLE_RATE_HZ, SAMPLE_SIZE_BITS, CHANNELS, true, false);
  public static final List<AudioFormat> FALLBACK_CAPTURE_FORMATS =
      List.of(
          CAPTURE_FORMAT,
          new AudioFormat(44_100.0f, 16, 1, true, false),
          new AudioFormat(48_000.0f, 16, 1, true, false),
          new AudioFormat(44_100.0f, 16, 2, true, false),
          new AudioFormat(48_000.0f, 16, 2, true, false));

  public static final long POST_DISABLE_DEBRIEF_WINDOW_MS = 15_000L;
  public static final long MAX_RECORDING_BYTES = 30L * 1024L * 1024L;
  public static final long MAX_RECORDING_DURATION_MS = 15L * 60L * 1_000L;
  static final int MAX_CONSECUTIVE_ZERO_READS = 20;
  static final long ZERO_READ_BACKOFF_MS = 10L;
  public static final int STREAM_CHUNK_BYTES = 16 * 1024;
  static final int READ_CHUNK_BYTES = 4 * 1024;
  public static final String AUDIO_FILE_NAME = "mentor-audio.wav";
  public static final String AUDIO_SYNC_FILE_NAME = "audio-sync.json";

  /**
   * Port for PCM audio input (backed by {@link TargetDataLine} in production or mock PCM in tests).
   */
  public interface PcmCapturePort extends Closeable {
    int read(byte[] buffer, int offset, int length) throws IOException;

    /** Returns {@code false} when the underlying OS audio line is closed or inactive. */
    default boolean isHealthy() {
      return true;
    }
  }

  /**
   * Factory opening a live PCM capture stream (returns {@code null} if no microphone is present).
   */
  @FunctionalInterface
  public interface PcmCaptureFactory {
    PcmCapturePort open(AudioFormat format) throws LineUnavailableException;
  }

  private final PcmCaptureFactory captureFactory;
  private final LongSupplier clockMs;
  private final long postDisableAutoStopDelayMs;
  private final long maxRecordingBytes;
  private final long maxRecordingDurationMs;
  public static final long DEFAULT_LEVEL_CHECK_DURATION_MS = 400L;
  public static final double MIN_SIGNAL_PEAK_NORMALIZED = 0.02;

  /** Outcome classification for the pre-practice headset level check ({@code TRAY-UX-12}). */
  public enum MicLevelStatus {
    SIGNAL_OK,
    TOO_QUIET,
    NO_MICROPHONE,
    BUSY_RECORDING,
    CANCELLED,
    ERROR
  }

  /** Summary of a brief non-recording microphone input probe. */
  public record MicLevelResult(
      MicLevelStatus status,
      double peakNormalized,
      double rmsNormalized,
      int sampleRateHz,
      int channels,
      long sampledMs,
      String summary) {}

  private final AtomicBoolean levelCheckActive = new AtomicBoolean(false);
  private final Object levelProbeLock = new Object();
  private volatile boolean levelProbeAborted = false;
  private PcmCapturePort activeLevelProbePort = null;
  private final AtomicBoolean captureActive = new AtomicBoolean(false);
  private volatile Path spoolRootDir = null;
  private volatile Consumer<String> errorListener = null;
  private volatile String lastCaptureError = null;
  private volatile boolean recording = false;
  private boolean micAvailable = false;
  private AudioFormat activeFormat = CAPTURE_FORMAT;
  private long enableStartEpochMs = 0L;
  private long disableStartEpochMs = 0L;
  private long recordingGeneration = 0L;
  private Path tempPcmFile = null;
  private PcmCapturePort activePort = null;
  private Thread captureThread = null;
  private ScheduledExecutorService autoStopScheduler = null;
  private ScheduledFuture<?> postDisableStopTask = null;

  public MultiMicAudioRecorder(LongSupplier clockMs) {
    this(MultiMicAudioRecorder::openSystemTargetDataLine, clockMs);
  }

  public MultiMicAudioRecorder(PcmCaptureFactory captureFactory, LongSupplier clockMs) {
    this(
        captureFactory,
        clockMs,
        POST_DISABLE_DEBRIEF_WINDOW_MS,
        MAX_RECORDING_BYTES,
        MAX_RECORDING_DURATION_MS);
  }

  MultiMicAudioRecorder(
      PcmCaptureFactory captureFactory,
      LongSupplier clockMs,
      long postDisableAutoStopDelayMs,
      long maxRecordingBytes,
      long maxRecordingDurationMs) {
    this.captureFactory =
        captureFactory != null ? captureFactory : MultiMicAudioRecorder::openSystemTargetDataLine;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    this.postDisableAutoStopDelayMs = Math.max(1L, postDisableAutoStopDelayMs);
    this.maxRecordingBytes = Math.max(1024L, maxRecordingBytes);
    this.maxRecordingDurationMs = Math.max(1L, maxRecordingDurationMs);
  }

  public void setSpoolRootDir(Path spoolRootDir) {
    this.spoolRootDir = spoolRootDir;
  }

  public Path spoolRootDir() {
    return spoolRootDir;
  }

  public void setErrorListener(Consumer<String> errorListener) {
    this.errorListener = errorListener;
  }

  public String lastCaptureError() {
    return lastCaptureError;
  }

  public synchronized AudioFormat activeCaptureFormat() {
    return activeFormat;
  }

  /**
   * Samples the configured {@link PcmCaptureFactory} briefly without holding the recorder monitor
   * so {@link #onRobotStateChanged} is never blocked. Cancels immediately if {@code shouldCancel}
   * flips true (for example, robot enters Enabled) or recording starts.
   */
  public MicLevelResult sampleHeadsetLevel(long durationMs, BooleanSupplier shouldCancel) {
    long clampedMs = Math.max(50L, Math.min(2_000L, durationMs));
    BooleanSupplier cancel = shouldCancel != null ? shouldCancel : () -> false;
    if (isRecording() || !levelCheckActive.compareAndSet(false, true)) {
      return new MicLevelResult(
          MicLevelStatus.BUSY_RECORDING,
          0.0,
          0.0,
          0,
          0,
          0L,
          "Microphone is busy recording or already checking.");
    }
    try {
      synchronized (levelProbeLock) {
        levelProbeAborted = false;
      }
      if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
        return new MicLevelResult(
            MicLevelStatus.CANCELLED, 0.0, 0.0, 0, 0, 0L, "Headset check skipped while driving.");
      }
      OpenedCapture opened = openWithFallbackNegotiation();
      if (opened == null) {
        if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
          return new MicLevelResult(
              MicLevelStatus.CANCELLED, 0.0, 0.0, 0, 0, 0L, "Headset check skipped while driving.");
        }
        updateMicAvailableIfIdle(false);
        return new MicLevelResult(
            MicLevelStatus.NO_MICROPHONE,
            0.0,
            0.0,
            0,
            0,
            0L,
            "No microphone detected. Check USB headset connection.");
      }
      if (!registerLevelProbePort(opened.port(), cancel) || isRecording()) {
        clearActiveLevelProbePort(opened.port());
        closePortQuietly(opened.port());
        return new MicLevelResult(
            MicLevelStatus.CANCELLED,
            0.0,
            0.0,
            0,
            0,
            0L,
            "Headset check cancelled (robot enabled).");
      }
      AudioFormat fmt = opened.format();
      int sampleRate = Math.max(1, Math.round(fmt.getSampleRate()));
      int channels = Math.max(1, fmt.getChannels());
      int frameSize = Math.max(2, fmt.getFrameSize());
      int chunkBytes = Math.max(frameSize, (2048 / frameSize) * frameSize);
      long targetBytes = Math.max(frameSize, (sampleRate * (long) frameSize * clampedMs) / 1_000L);
      long startNs = System.nanoTime();
      long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(clampedMs + 500L);
      byte[] buf = new byte[chunkBytes];
      long totalBytes = 0L;
      int maxAbs = 0;
      double sumSq = 0.0;
      long sampleCount = 0L;
      int zeroReads = 0;
      boolean cancelled = false;
      try (PcmCapturePort port = opened.port()) {
        while (totalBytes < targetBytes && System.nanoTime() < deadlineNs) {
          if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
            cancelled = true;
            break;
          }
          if (!port.isHealthy()) {
            if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
              cancelled = true;
            }
            break;
          }
          int want = (int) Math.min(buf.length, targetBytes - totalBytes);
          want = Math.max(frameSize, (want / frameSize) * frameSize);
          int n = port.read(buf, 0, want);
          if (n < 0) {
            if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
              cancelled = true;
            }
            break;
          }
          if (n == 0) {
            zeroReads++;
            if (zeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
              break;
            }
            try {
              Thread.sleep(ZERO_READ_BACKOFF_MS);
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              cancelled = true;
              break;
            }
            continue;
          }
          zeroReads = 0;
          int aligned = (n / 2) * 2;
          for (int i = 0; i < aligned; i += 2) {
            int sample = (short) ((buf[i] & 0xFF) | ((buf[i + 1] & 0xFF) << 8));
            int abs = Math.abs(sample);
            if (abs > maxAbs) {
              maxAbs = abs;
            }
            sumSq += (double) sample * sample;
            sampleCount++;
          }
          totalBytes += aligned;
        }
      } finally {
        clearActiveLevelProbePort(opened.port());
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
      if (cancelled) {
        return new MicLevelResult(
            MicLevelStatus.CANCELLED,
            0.0,
            0.0,
            sampleRate,
            channels,
            elapsedMs,
            "Headset check cancelled (robot enabled).");
      }
      updateMicAvailableIfIdle(true);
      double peak = Math.min(1.0, maxAbs / 32_768.0);
      double rms = sampleCount > 0 ? Math.min(1.0, Math.sqrt(sumSq / sampleCount) / 32_768.0) : 0.0;
      if (sampleCount == 0 || peak < MIN_SIGNAL_PEAK_NORMALIZED) {
        String msg =
            String.format(
                Locale.ROOT,
                "Mic detected, very quiet (peak %d%%). Check mute switch or speak.",
                Math.round(peak * 100.0));
        return new MicLevelResult(
            MicLevelStatus.TOO_QUIET, peak, rms, sampleRate, channels, elapsedMs, msg);
      }
      String msg =
          String.format(
              Locale.ROOT,
              "Headset OK (peak %d%%, RMS %d%%, %d Hz %d-ch).",
              Math.round(peak * 100.0),
              Math.round(rms * 100.0),
              sampleRate,
              channels);
      return new MicLevelResult(
          MicLevelStatus.SIGNAL_OK, peak, rms, sampleRate, channels, elapsedMs, msg);
    } catch (Exception ex) {
      if (cancel.getAsBoolean() || isRecording() || levelProbeAborted) {
        return new MicLevelResult(
            MicLevelStatus.CANCELLED,
            0.0,
            0.0,
            0,
            0,
            0L,
            "Headset check cancelled (robot enabled).");
      }
      updateMicAvailableIfIdle(false);
      String detail =
          ex.getMessage() != null && !ex.getMessage().isBlank()
              ? LocalFileSupport.sanitizeForSharing(
                  ex.getMessage(), System.getProperty("user.home", ""), "")
              : ex.getClass().getSimpleName();
      return new MicLevelResult(
          MicLevelStatus.ERROR, 0.0, 0.0, 0, 0, 0L, "Headset check failed: " + detail);
    } finally {
      levelCheckActive.set(false);
    }
  }

  private boolean registerLevelProbePort(PcmCapturePort port, BooleanSupplier cancel) {
    // Never acquire this monitor inside levelProbeLock; onRobotStateChanged takes this -> probe.
    synchronized (levelProbeLock) {
      if (levelProbeAborted || cancel.getAsBoolean()) {
        return false;
      }
      activeLevelProbePort = port;
      return true;
    }
  }

  private void clearActiveLevelProbePort(PcmCapturePort port) {
    synchronized (levelProbeLock) {
      if (activeLevelProbePort == port) {
        activeLevelProbePort = null;
      }
    }
  }

  private void abortActiveLevelProbeQuietly() {
    PcmCapturePort port;
    synchronized (levelProbeLock) {
      levelProbeAborted = true;
      port = activeLevelProbePort;
      activeLevelProbePort = null;
    }
    closePortQuietly(port);
  }

  private static void closePortQuietly(PcmCapturePort port) {
    if (port != null) {
      try {
        port.close();
      } catch (Exception ignored) {
      }
    }
  }

  private OpenedCapture openForRecordingWithProbeRetry() throws LineUnavailableException {
    LineUnavailableException lastEx = null;
    for (int attempt = 0; attempt < 7; attempt++) {
      boolean probeWasActive = levelCheckActive.get();
      try {
        OpenedCapture opened = openWithFallbackNegotiation();
        if (opened != null || !probeWasActive) {
          return opened;
        }
      } catch (LineUnavailableException ex) {
        if (!probeWasActive) {
          throw ex;
        }
        lastEx = ex;
      }
      abortActiveLevelProbeQuietly();
      try {
        Thread.sleep(25L);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    if (lastEx != null) {
      throw lastEx;
    }
    return null;
  }

  private synchronized void updateMicAvailableIfIdle(boolean available) {
    if (!recording) {
      this.micAvailable = available;
    }
  }

  private static PcmCapturePort openSystemTargetDataLine(AudioFormat format)
      throws LineUnavailableException {
    DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);
    if (!AudioSystem.isLineSupported(info)) {
      throw new LineUnavailableException(
          "No "
              + Math.round(format.getSampleRate())
              + " Hz "
              + format.getSampleSizeInBits()
              + "-bit "
              + format.getChannels()
              + "-ch microphone input line available on this system");
    }
    TargetDataLine line = (TargetDataLine) AudioSystem.getLine(info);
    line.open(format, STREAM_CHUNK_BYTES * 2);
    line.start();
    return wrapTargetDataLine(line);
  }

  static PcmCapturePort wrapTargetDataLine(TargetDataLine line) {
    return new PcmCapturePort() {
      // On Windows DirectSound, line.isActive() can stay false briefly after line.start() until
      // the first PCM frames arrive; wait for initial audio flow before enforcing isActive().
      private volatile boolean sawAudioFrames = false;

      @Override
      public int read(byte[] buffer, int offset, int length) {
        int n = line.read(buffer, offset, length);
        if (n > 0) {
          sawAudioFrames = true;
        }
        return n;
      }

      @Override
      public boolean isHealthy() {
        return line.isOpen() && (!sawAudioFrames || line.isActive());
      }

      @Override
      public void close() {
        try {
          line.stop();
        } finally {
          line.close();
        }
      }
    };
  }

  public synchronized void onRobotStateChanged(boolean enabled, long nowMs) {
    if (enabled) {
      abortActiveLevelProbeQuietly();
      cancelPostDisableStopTask();
      if (recording && disableStartEpochMs > 0L) {
        if (spoolRootDir != null) {
          try {
            flushToSpool(spoolRootDir);
          } catch (IOException ex) {
            notifyCaptureError("Failed to spool Run 1 audio on re-enable: " + ex.getMessage());
            stopCaptureWorkerQuietly();
            cleanupTempPcmQuietly();
            recording = false;
            enableStartEpochMs = 0L;
            disableStartEpochMs = 0L;
          }
        } else {
          stopCaptureWorkerQuietly();
          cleanupTempPcmQuietly();
          recording = false;
          enableStartEpochMs = 0L;
          disableStartEpochMs = 0L;
        }
      }
      if (!recording) {
        stopCaptureWorkerQuietly();
        cleanupTempPcmQuietly();
        recordingGeneration++;
        recording = true;
        enableStartEpochMs = nowMs;
        disableStartEpochMs = 0L;
        lastCaptureError = null;
        startCaptureWorker(recordingGeneration);
      }
    } else if (recording && disableStartEpochMs == 0L) {
      disableStartEpochMs = nowMs;
      schedulePostDisableAutoStop(recordingGeneration);
    }
  }

  /**
   * Flushes the active recording into a unique durable spool subdirectory {@code
   * <spoolRoot>/<enableEpochMs>/} so a failed downstream pull never deletes mentor narration.
   */
  public synchronized Path flushToSpool(Path spoolRoot) throws IOException {
    Files.createDirectories(spoolRoot);
    String baseName =
        enableStartEpochMs > 0L ? Long.toString(enableStartEpochMs) : "run_" + clockMs.getAsLong();
    Path runSpoolDir = spoolRoot.resolve(baseName);
    int suffix = 1;
    while (Files.exists(runSpoolDir)) {
      runSpoolDir = spoolRoot.resolve(baseName + "_" + suffix);
      suffix++;
    }
    flushAudioFile(runSpoolDir);
    return runSpoolDir;
  }

  /** Returns {@code true} when the 15-second post-Disable debrief window has completed. */
  public synchronized boolean isPostDisableWindowComplete(long nowMs) {
    if (!recording || disableStartEpochMs == 0L) {
      return false;
    }
    return (nowMs - disableStartEpochMs) >= POST_DISABLE_DEBRIEF_WINDOW_MS;
  }

  public synchronized long remainingPostDisableMs(long nowMs) {
    if (!recording || disableStartEpochMs == 0L) {
      return 0L;
    }
    return Math.max(0L, POST_DISABLE_DEBRIEF_WINDOW_MS - (nowMs - disableStartEpochMs));
  }

  /**
   * Stops live PCM capture, writes a playable RIFF/WAVE file ({@code mentor-audio.wav}) alongside
   * {@code audio-sync.json} into {@code runDir}, and deletes the temporary raw PCM buffer.
   */
  public synchronized Path flushAudioFile(Path runDir) throws IOException {
    Files.createDirectories(runDir);
    cancelPostDisableStopTask();
    stopCaptureWorkerQuietly();

    Path wavFile = runDir.resolve(AUDIO_FILE_NAME);
    Path syncFile = runDir.resolve(AUDIO_SYNC_FILE_NAME);
    AudioFormat format = activeFormat != null ? activeFormat : CAPTURE_FORMAT;
    int frameSize = Math.max(2, format.getFrameSize());
    int sampleRateHz = Math.round(format.getSampleRate());
    int bytesPerSecond = Math.max(1, sampleRateHz * frameSize);
    long pcmBytes = 0L;
    try {
      if (tempPcmFile != null && Files.isRegularFile(tempPcmFile)) {
        pcmBytes = Files.size(tempPcmFile);
      }
      pcmBytes = (pcmBytes / frameSize) * frameSize;
      writeWavFile(tempPcmFile, pcmBytes, wavFile, format);
      double durationSec = pcmBytes / (double) bytesPerSecond;
      String syncJson =
          "{\n"
              + "  \"audioFile\": "
              + FluxJson.quote(AUDIO_FILE_NAME)
              + ",\n"
              + "  \"sampleRateHz\": "
              + sampleRateHz
              + ",\n"
              + "  \"bitsPerSample\": "
              + format.getSampleSizeInBits()
              + ",\n"
              + "  \"channels\": "
              + format.getChannels()
              + ",\n"
              + "  \"enableEpochMs\": "
              + enableStartEpochMs
              + ",\n"
              + "  \"disableEpochMs\": "
              + disableStartEpochMs
              + ",\n"
              + "  \"postDisableWindowMs\": "
              + POST_DISABLE_DEBRIEF_WINDOW_MS
              + ",\n"
              + "  \"durationSec\": "
              + FluxJson.formatDouble(durationSec, 3)
              + ",\n"
              + "  \"pcmBytes\": "
              + pcmBytes
              + ",\n"
              + "  \"micAvailable\": "
              + micAvailable
              + "\n}\n";
      Files.writeString(syncFile, syncJson, StandardCharsets.UTF_8);
    } finally {
      recording = false;
      enableStartEpochMs = 0L;
      disableStartEpochMs = 0L;
      cleanupTempPcmQuietly();
    }
    return wavFile;
  }

  @Override
  public synchronized void close() {
    abortActiveLevelProbeQuietly();
    cancelPostDisableStopTask();
    if (autoStopScheduler != null) {
      autoStopScheduler.shutdownNow();
      autoStopScheduler = null;
    }
    recordingGeneration++;
    recording = false;
    enableStartEpochMs = 0L;
    disableStartEpochMs = 0L;
    stopCaptureWorkerQuietly();
    cleanupTempPcmQuietly();
  }

  synchronized Path currentTempPcmFile() {
    return tempPcmFile;
  }

  synchronized boolean isCaptureThreadAlive() {
    return captureThread != null && captureThread.isAlive();
  }

  public boolean isRecording() {
    return recording;
  }

  public synchronized boolean isMicAvailable() {
    return micAvailable;
  }

  public synchronized long enableStartEpochMs() {
    return enableStartEpochMs;
  }

  public synchronized long disableStartEpochMs() {
    return disableStartEpochMs;
  }

  private void schedulePostDisableAutoStop(long expectedGeneration) {
    cancelPostDisableStopTask();
    if (autoStopScheduler == null || autoStopScheduler.isShutdown()) {
      autoStopScheduler =
          Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fluxtray-audio-autostop");
            t.setDaemon(true);
            return t;
          });
    }
    postDisableStopTask =
        autoStopScheduler.schedule(
            () ->
                autoStopAndSpoolIfCurrent(
                    expectedGeneration, "post-disable debrief window elapsed"),
            postDisableAutoStopDelayMs,
            TimeUnit.MILLISECONDS);
  }

  private void cancelPostDisableStopTask() {
    ScheduledFuture<?> task = postDisableStopTask;
    postDisableStopTask = null;
    if (task != null) {
      task.cancel(false);
    }
  }

  private synchronized void autoStopAndSpoolIfCurrent(long expectedGeneration, String reason) {
    if (!recording || recordingGeneration != expectedGeneration) {
      return;
    }
    cancelPostDisableStopTask();
    Path spool = spoolRootDir;
    if (spool != null) {
      try {
        flushToSpool(spool);
        return;
      } catch (IOException ex) {
        notifyCaptureError("Failed to auto-spool audio (" + reason + "): " + ex.getMessage());
      }
    }
    stopCaptureWorkerQuietly();
    cleanupTempPcmQuietly();
    recording = false;
    enableStartEpochMs = 0L;
    disableStartEpochMs = 0L;
  }

  private record OpenedCapture(PcmCapturePort port, AudioFormat format) {}

  private OpenedCapture openWithFallbackNegotiation() throws LineUnavailableException {
    LineUnavailableException lastUnavailable = null;
    for (AudioFormat candidate : FALLBACK_CAPTURE_FORMATS) {
      try {
        PcmCapturePort opened = captureFactory.open(candidate);
        if (opened == null) {
          return null;
        }
        return new OpenedCapture(opened, candidate);
      } catch (LineUnavailableException ex) {
        lastUnavailable = ex;
      }
    }
    throw lastUnavailable != null
        ? lastUnavailable
        : new LineUnavailableException("No supported PCM capture format available");
  }

  private void startCaptureWorker(long expectedGeneration) {
    try {
      OpenedCapture opened = openForRecordingWithProbeRetry();
      if (opened == null) {
        micAvailable = false;
        activeFormat = CAPTURE_FORMAT;
        notifyCaptureError("No microphone input available — mentor audio will be silent.");
        return;
      }
      PcmCapturePort port = opened.port();
      Path pcmFile = Files.createTempFile("fluxtray-audio-", ".pcm");
      this.activePort = port;
      this.activeFormat = opened.format();
      this.tempPcmFile = pcmFile;
      this.micAvailable = true;
      this.captureActive.set(true);

      Thread t =
          new Thread(
              () -> {
                int frameSize = Math.max(2, opened.format().getFrameSize());
                int chunkSize = Math.max(frameSize, (READ_CHUNK_BYTES / frameSize) * frameSize);
                byte[] buf = new byte[chunkSize];
                long totalBytesWritten = 0L;
                long startNano = System.nanoTime();
                int consecutiveZeroReads = 0;
                boolean capReached = false;
                boolean abortedOnDeviceFault = false;
                try (OutputStream out =
                    new BufferedOutputStream(Files.newOutputStream(pcmFile), STREAM_CHUNK_BYTES)) {
                  while (captureActive.get()) {
                    if (!port.isHealthy()) {
                      abortedOnDeviceFault = true;
                      notifyCaptureError(
                          "Microphone disconnected or inactive — stopping audio capture.");
                      break;
                    }
                    long elapsedMs = (System.nanoTime() - startNano) / 1_000_000L;
                    if (totalBytesWritten >= maxRecordingBytes
                        || elapsedMs >= maxRecordingDurationMs) {
                      capReached = true;
                      break;
                    }
                    int n = port.read(buf, 0, buf.length);
                    if (n < 0) {
                      break;
                    }
                    if (n == 0) {
                      consecutiveZeroReads++;
                      if (!port.isHealthy()) {
                        abortedOnDeviceFault = true;
                        notifyCaptureError(
                            "Microphone disconnected or inactive — stopping audio capture.");
                        break;
                      }
                      if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                        abortedOnDeviceFault = true;
                        notifyCaptureError(
                            "Microphone stalled (consecutive 0-byte reads; USB headset unplugged)"
                                + " — stopping audio capture.");
                        break;
                      }
                      try {
                        Thread.sleep(ZERO_READ_BACKOFF_MS);
                      } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                      }
                      continue;
                    }
                    consecutiveZeroReads = 0;
                    int toWrite = (int) Math.min(n, maxRecordingBytes - totalBytesWritten);
                    if (toWrite > 0) {
                      out.write(buf, 0, toWrite);
                      totalBytesWritten += toWrite;
                    }
                    if (totalBytesWritten >= maxRecordingBytes) {
                      capReached = true;
                      break;
                    }
                  }
                  out.flush();
                } catch (IOException ex) {
                  if (captureActive.get()) {
                    abortedOnDeviceFault = true;
                    notifyCaptureError("Microphone stream interrupted: " + ex.getMessage());
                  }
                }
                if (abortedOnDeviceFault && captureActive.get()) {
                  if (totalBytesWritten == 0L) {
                    synchronized (MultiMicAudioRecorder.this) {
                      if (recordingGeneration == expectedGeneration) {
                        micAvailable = false;
                      }
                    }
                  }
                  try {
                    port.close();
                  } catch (IOException ignored) {
                  }
                }
                if (capReached && captureActive.get()) {
                  notifyCaptureError(
                      "Microphone recording reached safety cap ("
                          + (maxRecordingBytes / (1024L * 1024L))
                          + " MB / "
                          + (maxRecordingDurationMs / 60_000L)
                          + " min) — auto-stopping and spooling.");
                  autoStopAndSpoolIfCurrent(expectedGeneration, "max recording cap reached");
                }
              },
              "fluxtray-audio-capture");
      t.setDaemon(true);
      this.captureThread = t;
      t.start();
    } catch (Exception ex) {
      micAvailable = false;
      activeFormat = CAPTURE_FORMAT;
      stopCaptureWorkerQuietly();
      cleanupTempPcmQuietly();
      String detail =
          ex.getMessage() != null && !ex.getMessage().isBlank()
              ? ex.getMessage()
              : ex.getClass().getSimpleName();
      notifyCaptureError(
          "Microphone capture failed (" + detail + ") — mentor audio will be silent.");
    }
  }

  private void notifyCaptureError(String message) {
    lastCaptureError = message;
    Consumer<String> listener = errorListener;
    if (listener != null) {
      try {
        listener.accept(message);
      } catch (Exception ignored) {
      }
    }
  }

  private void stopCaptureWorkerQuietly() {
    captureActive.set(false);
    PcmCapturePort port = activePort;
    activePort = null;
    if (port != null) {
      try {
        port.close();
      } catch (IOException ignored) {
      }
    }
    Thread t = captureThread;
    captureThread = null;
    if (t != null && t != Thread.currentThread()) {
      try {
        t.join(2_000L);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void cleanupTempPcmQuietly() {
    Path pcm = tempPcmFile;
    tempPcmFile = null;
    if (pcm != null) {
      try {
        Files.deleteIfExists(pcm);
      } catch (IOException ignored) {
      }
    }
  }

  private static void writeWavFile(Path rawPcmPath, long pcmBytes, Path wavFile, AudioFormat format)
      throws IOException {
    int dataLen = (int) Math.min(Integer.MAX_VALUE - 44L, Math.max(0L, pcmBytes));
    int riffChunkSize = 36 + dataLen;
    int sampleRate = Math.round(format.getSampleRate());
    short channels = (short) format.getChannels();
    short bitsPerSample = (short) format.getSampleSizeInBits();
    short blockAlign = (short) (channels * (bitsPerSample / 8));
    int byteRate = sampleRate * blockAlign;

    ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
    hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
    hdr.putInt(riffChunkSize);
    hdr.put("WAVE".getBytes(StandardCharsets.US_ASCII));
    hdr.put("fmt ".getBytes(StandardCharsets.US_ASCII));
    hdr.putInt(16);
    hdr.putShort((short) 1);
    hdr.putShort(channels);
    hdr.putInt(sampleRate);
    hdr.putInt(byteRate);
    hdr.putShort(blockAlign);
    hdr.putShort(bitsPerSample);
    hdr.put("data".getBytes(StandardCharsets.US_ASCII));
    hdr.putInt(dataLen);

    try (OutputStream out =
        new BufferedOutputStream(Files.newOutputStream(wavFile), STREAM_CHUNK_BYTES)) {
      out.write(hdr.array());
      if (rawPcmPath != null && dataLen > 0 && Files.isRegularFile(rawPcmPath)) {
        byte[] buf = new byte[STREAM_CHUNK_BYTES];
        int remaining = dataLen;
        try (InputStream in = Files.newInputStream(rawPcmPath)) {
          while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n < 0) {
              break;
            }
            out.write(buf, 0, n);
            remaining -= n;
          }
        }
      }
      out.flush();
    }
  }
}
