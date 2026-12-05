package frc.flux.tray;

import frc.lib.fluxfig.FluxContracts;
import frc.lib.fluxfig.FluxContracts.PackageManifest;
import frc.lib.fluxfig.FluxContracts.RobotStateHeartbeat;
import frc.lib.fluxfig.FluxFig;
import frc.lib.fluxfig.FluxSystemSnapshot;
import frc.lib.fluxfig.FluxSystemSnapshot.WatchDecision;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Self-contained {@code --self-test} verifier and console watch-audit formatter using real
 * production classes without test-only doubles.
 */
final class SelfTestRunner {

  private SelfTestRunner() {}

  static void printSnapshotAudit(String label, FluxSystemSnapshot snap) {
    FluxSystemSnapshot effectiveSnap = (snap != null) ? snap : FluxSystemSnapshot.parse("");
    List<WatchDecision> decisions = effectiveSnap.evaluate();
    int measuredMetrics = effectiveSnap.measuredMetricCount();
    int applicableMetrics = effectiveSnap.applicableMetricCount();
    String verdict = effectiveSnap.verdictSummary(decisions);
    System.out.println("======================================================================");
    System.out.printf(
        Locale.US,
        " FLUX 10413 Offline System Watch Audit — %s (%s)%n",
        label,
        effectiveSnap.controllerType());
    System.out.println("======================================================================");
    System.out.printf(
        Locale.US,
        " Loop Period: %s (p50=%s, p99=%s, max=%s, 1stEnable=%s)%n",
        FluxSystemSnapshot.formatMetric(effectiveSnap.loopPeriodMs(), "%.1f", " ms"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.loopMedianMs(), "%.2f", " ms"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.loopP99Ms(), "%.2f", " ms"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.loopMaxMs(), "%.2f", " ms"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.firstEnablePeakMs(), "%.2f", " ms"));
    System.out.printf(
        Locale.US,
        " CPU Load:    Total=%s (Java=%s, Vision C++=%s, softirq=%s)%n",
        FluxSystemSnapshot.formatMetric(effectiveSnap.totalCpuPct(), "%.1f", "%"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.javaProcessCpuPct(), "%.1f", "%"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.visionDaemonCpuPct(), "%.1f", "%"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.softIrqPct(), "%.1f", "%"));
    System.out.printf(
        Locale.US,
        " Thermal/Pwr: %s @ %s (throttled=%s) | Free Storage: %s%n",
        FluxSystemSnapshot.formatMetric(effectiveSnap.cpuTempC(), "%.1f", " °C"),
        FluxSystemSnapshot.formatMetric(effectiveSnap.cpuFreqMHz(), "%.0f", " MHz"),
        FluxSystemSnapshot.formatHexFlags(effectiveSnap.throttledFlags()),
        FluxSystemSnapshot.formatMetric(effectiveSnap.freeStorageMb(), "%.0f", " MB"));
    System.out.printf(
        Locale.US,
        " JVM & PMU:   Alloc=%s, GCs=%s (GC Overruns=%s) | IPC=%s, LLC Miss=%s%n",
        FluxSystemSnapshot.formatMetric(effectiveSnap.heapAllocRateMbPerSec(), "%.2f", " MB/s"),
        FluxSystemSnapshot.formatCounter(effectiveSnap.gcCount(), ""),
        FluxSystemSnapshot.formatCounter(effectiveSnap.gcCorrelatedLoopSpikes(), ""),
        FluxSystemSnapshot.formatMetric(effectiveSnap.ipc(), "%.2f", ""),
        FluxSystemSnapshot.formatMetric(effectiveSnap.llcMissPct(), "%.1f", "%"));
    System.out.println("----------------------------------------------------------------------");
    if ("NO DATA".equals(verdict)) {
      System.out.printf(
          Locale.US,
          " VERDICT: %s (%d/%d applicable watch metrics measured; capture empty or failed)%n",
          verdict,
          measuredMetrics,
          applicableMetrics);
    } else if (decisions.isEmpty()) {
      System.out.printf(
          Locale.US,
          " VERDICT: %s (%d/%d applicable watch metrics measured; 0 watch metric anomalies"
              + " detected)%n",
          verdict,
          measuredMetrics,
          applicableMetrics);
    } else {
      System.out.printf(
          Locale.US,
          " VERDICT: %s (%d/%d applicable watch metrics measured; %d ACTIONABLE WATCH DECISION(S)"
              + " TRIGGERED):%n",
          verdict,
          measuredMetrics,
          applicableMetrics,
          decisions.size());
      for (int i = 0; i < decisions.size(); i++) {
        WatchDecision d = decisions.get(i);
        System.out.printf(
            Locale.US,
            "  %d. [%s] %s (%s)%n     Value: %s (Threshold: %s)%n     Why:   %s%n     -> %s%n",
            i + 1,
            d.severity(),
            d.metricName(),
            d.category(),
            d.measuredValue(),
            d.threshold(),
            d.anomalySummary(),
            d.actionableDecision());
      }
    }
    System.out.println("======================================================================");
  }

  static void runSelfTest(LongSupplier clockMs) throws IOException {
    long nowMs = clockMs.getAsLong();
    Path tmp = Files.createTempDirectory("fluxtray-selftest-");
    try {
      FluxSystemSnapshot baseline =
          FluxSystemSnapshot.parse(
              "[PLATFORM]\ncontrollerType=ROBORIO\nhostname=roboRIO-10413-FRC\n"
                  + "[CPU_AND_IRQ]\ntotalCpuPct=24.5\n[STORAGE]\nfreeStorageMb=480.0\n");
      if (!baseline.evaluate().isEmpty()) {
        throw new IllegalStateException("Self-test healthy baseline reported unexpected alerts");
      }

      FluxSystemSnapshot anomalous =
          FluxSystemSnapshot.parse(
              "[PLATFORM]\ncontrollerType=ROBORIO\nhostname=roboRIO-10413-FRC\n"
                  + "[CPU_AND_IRQ]\ntotalCpuPct=96.0\n[THERMAL]\ncpuTempC=92.0\n"
                  + "[STORAGE]\nfreeStorageMb=12.0\n");
      if (anomalous.evaluate().isEmpty()) {
        throw new IllegalStateException("Self-test anomalous snapshot failed to flag watch alerts");
      }

      Path validCfg = tmp.resolve("cfg-valid");
      Files.createDirectories(validCfg);
      Files.writeString(
          validCfg.resolve("parameters.csv"),
          "Key,DEFAULT,FUEL\ncontrollerProfile,ROBORIO_CANIVORE_2026,ROBORIO_CANIVORE_2026\n"
              + "swerveCanBus,Drivetrain,Drivetrain\nmechCanBus,Mech,Mech\nloopPeriodMs,20,20\n",
          StandardCharsets.UTF_8);
      Files.writeString(
          validCfg.resolve("mechanisms.csv"),
          "robot,mechanism,motorId,canBus,statorLimitAmps,supplyLimitAmps,slipCurrentAmps,"
              + "gravityType,kP,kI,kD,kS,kV,kA,kG,minPosRot,maxPosRot,followerMotorId,"
              + "invertFollower,motorInverted,gearRatio\n"
              + "FUEL,Elevator,10,Mech,60.0,40.0,60.0,Elevator_Static,2.4,0.0,0.1,0.18,0.12,"
              + "0.01,0.35,0.0,48.0,11,false,false,1.0\n",
          StandardCharsets.UTF_8);
      FluxFig validFig = new FluxFig(validCfg);
      List<String> validViolations = validFig.validateStrict();
      if (!validViolations.isEmpty()) {
        throw new IllegalStateException("Self-test valid FluxFig failed: " + validViolations);
      }

      Path fakeJar = tmp.resolve("Flux-RoboRIO-2027.jar");
      try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(fakeJar))) {
        zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
        zos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
      }
      Path pkgZip =
          PackageDeployer.createFluxPkgZip(
              tmp.resolve("STABLE_selftest_roborio-2026_fluxpkg.zip"),
              new PackageManifest(
                  "STABLE_selftest",
                  "roborio-2026",
                  "STABLE",
                  "abc12345",
                  false,
                  validFig.getConfigSha256(),
                  "self-test"),
              fakeJar,
              validCfg);
      PackageManifest parsedManifest =
          PackageDeployer.validatePackageArchiveLocally(pkgZip, "roborio-2026");
      if (!"STABLE_selftest".equals(parsedManifest.packageName())) {
        throw new IllegalStateException("Self-test package manifest mismatch");
      }
      if (!"Flux-RoboRIO-2027.jar"
          .equals(
              RobotFileOps.parseJarPathFromRobotCommand(
                  "java -jar /home/lvuser/Flux-RoboRIO-2027.jar"))) {
        throw new IllegalStateException("Self-test robotCommand parser mismatch");
      }

      RobotSafetyLockout lockout = new RobotSafetyLockout();
      lockout.updateState(true, false, nowMs);
      boolean blockedEnabled = false;
      try {
        lockout.assertSafeForTransfer("self-test");
      } catch (IllegalStateException expected) {
        blockedEnabled = true;
      }
      if (!blockedEnabled) {
        throw new IllegalStateException("Self-test RobotSafetyLockout failed to block Enabled");
      }

      RobotStateHeartbeat hb =
          RobotStateHeartbeat.parse(
              "STATE=DISABLED\nENABLED=false\nFMS=false\nEPOCH_MS="
                  + nowMs
                  + "\nROBOT_ID=FUEL\nPID=1234\n");
      if (hb.enabled()
          || hb.fmsAttached()
          || hb.isStale(nowMs, RobotFileOps.HEARTBEAT_MAX_AGE_MS)) {
        throw new IllegalStateException("Self-test heartbeat parser failed");
      }

      String quoted = RobotFileOps.shQuote("/home/lvuser/deploy/My Auto's Path.path");
      if (!"'/home/lvuser/deploy/My Auto'\\''s Path.path'".equals(quoted)) {
        throw new IllegalStateException("Self-test POSIX quoting mismatch: " + quoted);
      }
      RobotFileOps probeOps =
          new RobotFileOps(
              new SshRobotTransport(List.of("127.0.0.1"), false),
              new RobotSafetyLockout(),
              clockMs,
              false);
      String guard = probeOps.buildInlineHeartbeatGuard();
      if (!guard.contains("[ \"$_fm\" = 'false' ]")
          || !guard.contains(FluxContracts.ROBOT_STATE_HEARTBEAT_REMOTE_PATH)) {
        throw new IllegalStateException("Self-test inline heartbeat guard missing required checks");
      }

      if (!ReleaseVersionHelper.isNewerVersion("2027.2.0-ct-handoff", "v2027.2.0-ct-handoff-2")
          || ReleaseVersionHelper.isNewerVersion("2027.2.0", "v2027.2.0+build.1")) {
        throw new IllegalStateException("Self-test SemVer updater check failed");
      }
      var parsedRelease =
          ReleaseVersionHelper.parseLatestReleaseJson(
              "{\"tag_name\":\"v2027.2.0\",\"body\":\"See \\\"assets\\\" []\",\"draft\":false,"
                  + "\"prerelease\":false,\"assets\":[{\"name\":\"FluxTray.jar\","
                  + "\"browser_download_url\":\"https://example.invalid/FluxTray.jar\"}]}");
      if (parsedRelease.isEmpty() || parsedRelease.get().jarDownloadUrl() == null) {
        throw new IllegalStateException("Self-test release JSON parser failed");
      }

      printSnapshotAudit("SelfTest-RoboRIO-FUEL", baseline);
    } finally {
      try (Stream<Path> walk = Files.walk(tmp)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(p -> {
              try {
                Files.deleteIfExists(p);
              } catch (IOException ignored) {
              }
            });
      } catch (IOException ignored) {
      }
    }
  }
}
