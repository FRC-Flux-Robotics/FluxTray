# FluxTray (`FluxTray.jar`) — Driver Station System Tray Agent & Offline SystemCore Watch Auditor

**`FluxTray`** is the lightweight (~35 MB RAM) pure-Java 17+ (`--release 17`, running on both WPILib 2026 JDK 17 and WPILib 2027 JDK 25) Driver Station system tray utility and offline SystemCore / roboRIO telemetry collector for **FRC Team 10413 (FLUX Robotics)**.

---

## 1. Core Capabilities

1. **Live NT4 State Detection, Defense-in-Depth `/tmp/flux-robot-state` Lockout & `Enabled -> Disabled` Auto-Trigger ([`Nt4RobotStateClient.java`](src/main/java/frc/flux/tray/Nt4RobotStateClient.java), [`RobotSafetyLockout.java`](src/main/java/frc/flux/tray/RobotSafetyLockout.java), [`RobotHeartbeatGuard.java`](src/main/java/frc/flux/tray/RobotHeartbeatGuard.java)):**
   * Connects over pure-Java JDK 17 WebSockets to `ws://<host>:5810/nt/FluxTray` reading `/FMSInfo/FMSControlData` (`Enabled` bit `0x01`, `FMS` bit `0x10`), synchronizes the active SSH host with NT4 discovery, and checks robot-side `/tmp/flux-robot-state` over SSH (including an inlined BusyBox-safe shell guard shared by both live SSH and test transports) before every mutating transfer, swap, and restart. `Restore STABLE` and `--bootstrap-roborio` use a recovery-scoped guard (`PT-22`) that recovers crashing/starting JVMs with absent, corrupt, or stale `DISABLED` heartbeats while continuing to fail closed on any live or stale `ENABLED`/`FMS` state.
   * Initializes `lastDisabledTimestampMs = -1L` so automatic pulls trigger strictly once per observed `Enabled -> Disabled` transition after `>= 3.0s` continuously Disabled.
2. **Ports, Adapters & Contracts SSH Transport, Atomic `robotCommand` Deployer, 5-Slot Full-State Rollback & JVM Restart ([`RobotTransport.java`](src/main/java/frc/flux/tray/RobotTransport.java), [`SshRobotTransport.java`](src/main/java/frc/flux/tray/SshRobotTransport.java), [`RobotFileOps.java`](src/main/java/frc/flux/tray/RobotFileOps.java), [`PackageDeployer.java`](src/main/java/frc/flux/tray/PackageDeployer.java), [`ConfigSwitcher.java`](src/main/java/frc/flux/tray/ConfigSwitcher.java)):**
   * Multi-host roboRIO discovery (`10.104.13.2`, `172.22.11.2`, `roboRIO-10413-FRC.local`, `lvuser@`) and SystemCore discovery (`10.104.13.2`, `172.26.0.1`, `172.27.0.1`, `172.30.0.1`, `robot.local`, `systemcore@`), split timeouts (`15 s` SSH command / `300 s` transfer), OS-safe `UserKnownHostsFile=NUL|/dev/null`, lossless binary `ssh` stdin/stdout streaming (zero `scp`), pure-Java USTAR tar-over-SSH `deploy/` streaming, and canonicalized probing of `~/logs`, `/U/logs`, and `/media/sda1`.
   * Stages JAR + `deploy/` uploads to `.fluxtray.tmp` and atomically swaps onto the exact JAR target executed by `/home/lvuser/robotCommand` (e.g., `Flux-RoboRIO-2027.jar`), snapshots both JAR and `deploy/` inside `jars/prev_1..5` & `prev_stable` (skipping redundant ring rotations across restarts and redundant `prev_stable.jar` copies when remote SHA-256 already matches; refusing `STABLE` manifests with all-zero `gitSha`/`configSha`), and runs `/usr/local/frc/bin/frcKillRobot.sh -t -r </dev/null >/dev/null 2>&1` (or `systemctl restart frc-robot` on SystemCore) after every deploy, config push, mode switch, or rollback.
   * **Mode & Behavioral Preset Switch (`--set-mode PRODUCTION|TUNING`, `--switch-preset`, `--switch-live-tuning`, `--switch-stable-config` — `~5 s` JVM restart):** Writes `deploy/configs/active-profile.txt` preserving the connected robot's detected identity (`FUEL`, `CORAL`, `CHASSIS_3`, `COMP_2027`) and active behavioral preset name when enabling Live Tuning, clears stale `/tmp/fluxfig-tuned-snapshot.txt`, and restarts the robot JVM (`~5 s`) so boot-time `FluxFig` gains reload cleanly.
   * **End-of-Session Tuning Harvest & Version Promotion (`--promote-tuning`):** Pulls `/tmp/fluxfig-tuned-snapshot.txt`, promotes `vN+1` into the target config directory (`*.csv` + `releases.csv`), deletes `/tmp/fluxfig-tuned-snapshot.txt`, re-uploads locked `mode=PRODUCTION` CSVs, and restarts robot code.
3. **Real PCM Audio Capture with Fallback Format Negotiation (`mentor-audio.wav`) & Phone Video Drop Convention (`logs/video/`) ([`MultiMicAudioRecorder.java`](src/main/java/frc/flux/tray/MultiMicAudioRecorder.java)):**
   * Captures real pure-Java `javax.sound.sampled.TargetDataLine` PCM (preferring `16 kHz` 16-bit mono `~1.9 MB/min`, with automatic fallback to `44.1 kHz` / `48 kHz` mono/stereo for USB headsets, zero native codecs) automatically while `Enabled` plus a `15 s` post-`Disabled` narration window into `mentor-audio.wav` + `audio-sync.json` (`enableEpochMs`, `disableEpochMs`, `sampleRateHz`, `channels`) inside the run ZIP.
   * **Phone Video Drop Convention (`logs/video/`):** Video is recorded separately on a phone (not the Driver Station laptop webcam) and uploaded into the synced Google Drive `logs/video/` folder alongside the `match-logs_*.zip` bundles in `logs/`.
4. **Headless `TrayController`, Two-Folder Google Drive Watcher & Unified Staged Pull Pipeline ([`TrayController.java`](src/main/java/frc/flux/tray/TrayController.java), [`TrayUi.java`](src/main/java/frc/flux/tray/TrayUi.java), [`DriveWatcher.java`](src/main/java/frc/flux/tray/DriveWatcher.java), [`RunPullPipeline.java`](src/main/java/frc/flux/tray/RunPullPipeline.java)):**
   * Double-clicking `FluxTray.jar` or invoking it with no arguments launches `--tray` consistently (use explicit CLI verbs such as `--pull-logs` on headless/CLI hosts; flag-only, multi-verb, or unknown flag invocations print usage to stderr and exit `2`).
   * Watches `code/` for platform-matched `.fluxpkg.zip` bundles and `code/configs/*.csv` with SHA-256 2-poll stabilization (`~2 s`), runs local `FluxFig.validateStrict()`, latches only permanent validation verdicts while retrying transient local I/O errors with backoff, **pulls pending robot logs FIRST before any deploy**, atomically deploys + restarts, and restores `prev_stable` (or raises a single `ERROR` notification preserving state if `prev_stable.jar` is absent) if `code/` is emptied for `>= 25 s`.
   * **Offline-First Sync → Connect → Auto-Deploy (Per-Robot State):** Sync `code/` on home Wi-Fi while disconnected (`DriveWatcher` validates once and backs off `2 s -> 60 s` while unreachable), then connect to the robot offline — `onRobotConnected()` resets backoff and deploys automatically while Disabled. Applied and rejected package/config hashes and active-drop rollback flags are tracked **per robot identity** in `drive-watcher-state.json` (honoring `-Dflux.state.dir` / `--state-dir`).
   * **Single Staged Pull Pipeline (`RunPullPipeline`, `RunMetaJson`, `DsLogWindow`, `SyncedLedger`):** Maintains `synced-remote-files.json`, filters local Driver Station `.dslog`/`.dsevents` to `±4 min` around each run, stages runs and builds `.zip` archives in `%TEMP%`, preserves the robot's `run-meta.json` byte-for-byte unmodified while writing tray additions and `"robot"`/`"guessed"` provenance tags to `tray-run-meta.json`, writes raw `system-snapshot.txt`, deduplicates multi-run FMS pit log downloads, and publishes completed `.zip` files cross-volume-safely via a target `.part` copy + atomic rename.
   * Color-coded tray icon (**Green** Ready / **Red** Enabled / **Yellow** Syncing / **Gray** Disconnected), single serialized action worker (`TrayController`), Windows toast notifications, persistent `fluxtray.log`, 1-click **Pull Logs Now** / **Switch Config** / **Check Robot Code** / **Restore STABLE** menu items, and opt-in fail-closed **GitHub Releases updater** (`--auto-update`).
5. **Zero-Robot-Code Offline SystemCore & Controller Watch Auditor ([`FluxSystemSnapshot.java`](https://github.com/FRC-Flux-Robotics/FluxFig/blob/main/src/main/java/frc/lib/fluxfig/FluxSystemSnapshot.java)):**
   * Captures `system-snapshot.txt` over SSH after a run via `FluxSystemSnapshot.REMOTE_CAPTURE_SH_COMMAND` (zero extra code inside the robot control loop) and evaluates **14 watch metrics across 6 categories** via `FluxSystemSnapshot.evaluate()` alongside [`FluxProcessor`](https://github.com/FRC-Flux-Robotics/FluxProcessor), aligned with `PLAN-2027.md` targets (with runtime evaluator thresholds in `FluxSystemSnapshotEvaluator`):

| # | Watch Metric | Source (`system-snapshot.txt` / `.wpilog`) | Warning / Fail Threshold (`PLAN-2027.md` / Evaluator) | Concrete Engineering, `FluxFig`, or Pit Decision |
| :---: | :--- | :--- | :--- | :--- |
| **1** | **Loop Period Jitter (`p99` $\Delta t$ & Max)** | `.wpilog` (`Performance/TotalLoopMs`) | `p99 < 4.0 ms` (200 Hz target), `4.0–8.0 ms` (100 Hz), `Max > 20.0 ms` (evaluator: `p99 <= 1.30 * loopPeriodMs` @ 200 Hz, `<= loopPeriodMs` @ 50 Hz) | **Decide `loopPeriodMs` (`50 Hz` vs. `100 Hz` vs. `200 Hz`):** Only promote SystemCore main loop from `20 ms` to `10 ms` or `5 ms` if `p99` stays within budget across 5 full matches. |
| **2** | **Per-Subsystem Execution (`DriveMs`, `VisionMs`, `SuperstructureMs`)** | `.wpilog` (`Performance/*Ms`) | Any single subsystem `> 3.0 ms` `p99` (evaluator scales `Drive <= 2.0`, `Vision <= 2.5`, `Super <= 1.5 ms` by `loopPeriodMs / 5`) | **Pinpoint Code Bottlenecks:** Cap `maxFramesPerCameraPerLoop` in `Vision.java` if `VisionMs` spikes; audit unbatched `StatusSignal.refresh()` calls outside `PhoenixSignals` if `DriveMs` spikes. |
| **3** | **First-Enable Cold JIT Spike (`t = 0.0..0.5s`)** | `.wpilog` (`Performance/TotalLoopMs` in first 25 loops of Auto) | First-enable `> 10.0 ms` while steady-state `< 2.5 ms` (evaluator: `> max(12.0, 2.4 * loopPeriodMs)` while median `< 0.7 * loopPeriodMs`) | **Verify Pre-Match JVM JIT Warmup:** Add missed solver/command paths (`ShotCalculator`, `SafeAutoBuilder`, `ZeroPriorBootstrapSolver`) to `robotInit()` / `disabledPeriodic()` warmup iterations. |
| **4** | **250 Hz Odometry Thread Jitter (`PhoenixOdometryThread`)** | `.wpilog` (`Drive/OdometryPeriodMs`) | $\Delta t > 6.0\text{ ms}$ ($\pm 1.50\text{ ms}$ around `4.0 ms`) or dropped samples | **Tune CAN Status Frame Rates on `can_s0`:** Pin `PhoenixOdometryThread` to Core 3 (`taskset -c 3`) and lower non-critical status signals on `can_s0` from `50 Hz` to `4 Hz` via `optimizeBusUtilizationForAll()`. |
| **5** | **SocketCAN RX/TX Drops & Overruns (`can_s0`, `can_s2`, `can_s4`)** | `system-snapshot.txt` (`ip -d -s link show can_s*`) | `rx_dropped > 0`, `rx_over_errors > 0`, or `tx_dropped > 0` | **Rebalance CAN FD Buses:** Non-zero `rx_over_errors` proves the internal SPI bus ceiling is saturating—move auxiliary devices to `can_s2`/`can_s4` or lower signal rates. |
| **6** | **Forbidden Odd CAN Port Traffic (`can_s1` & `can_s3`, Issue #342)** | `system-snapshot.txt` (`rx_packets + tx_packets` on `can_s1`, `can_s3`) | `packets > 0` on `can_s1` or `can_s3` | **Fix Physical CAN Port / `mechanisms.csv` Bus Name:** `CAN 0 + CAN 1` share SPI Bus 1 and `CAN 3 + CAN 4` share SPI Bus 3; move connections strictly to even ports (`can_s0`, `can_s2`, `can_s4`). |
| **7** | **CAN Error State & Error Counters (`berr-counter`, Issue #163)** | `system-snapshot.txt` (`STATE`, `berr_rx`, `berr_tx`) | `STATE != ERROR-ACTIVE` or `berr >= 32` (evaluator flags `berr > 0`) | **Inspect CAN Wiring Before Bus-Off:** Rising `berr-counter` warns of a loose Weidmüller splice, chafed CAN wire, or missing $120\;\Omega$ terminator before a fatal `BUS-OFF` lockup. |
| **8** | **Linux Kernel `softirq` CPU % (`/proc/stat`)** | `system-snapshot.txt` (`softIrqPct`) | `softIrqPct > 18%` target (`> 25.0%` WARN / `> 35.0%` CRITICAL in evaluator) | **Audit Interrupt Storm (`mcp2518fd` SPI + USB UVC):** Balance CAN status frame rates or lower OV9281 USB camera capture rate from `90 FPS` $\to$ `60 FPS`. |
| **9** | **Java CPU % vs. Native C++ Vision Daemon CPU % (`limelightsc0..3`)** | `system-snapshot.txt` (`totalCpuPct`, `javaProcessCpuPct`, `visionDaemonCpuPct`) | `VISION_CPU_PCT > 250%` across 4 cores (`totalCpuPct > 80.0%` while `javaProcessCpuPct < 30.0%` in evaluator) | **Tune Camera Pipeline Load:** Enable 2x AprilTag detector decimation during Teleop or reduce camera FPS in `cameras.csv` if vision starves Java. |
| **10** | **CM5 Die Temperature & Sticky Thermal Throttling (`0x40004`)** | `system-snapshot.txt` (`cpuTempC`, `throttledHex`) | `>= 75 °C` target WARN / `>= 80 °C` or `(throttled & 0x40004) != 0` (`>= 85 °C` CRITICAL in evaluator) | **Add Pit Cooling Fan & Stop Pit Video Recording:** CM5 throttles from `2.4 GHz` $\to$ `1.5 GHz` at `80 °C`; place a blower on SystemCore in the pit and throttle idle camera processing while Disabled. |
| **11** | **CM5 5V Rail Undervoltage Sticky Bit (`0x10001`)** | `system-snapshot.txt` (`throttledHex & 0x10001`) | `(throttledHex & 0x10001) != 0` | **Fix 5V / USB Camera Brownouts:** Proves the internal 5V rail dipped below `4.63 V` (resetting USB OV9281 cameras mid-match)—check USB 3.0 camera 5V current draw and 3.3V/5V SmartIO sensors. |
| **12** | **JVM Heap Sawtooth Slope (`MB/s`) & GC Pause Correlation** | `.wpilog` (`SystemStats/RAMUsageMB`) + `system-snapshot.txt` (`heapAllocRateMbPerSec`, `gcCorrelatedLoopSpikes`) | Slope `> 2.0 MB/s` or `gcCorrelatedLoopSpikes > 0` | **Eliminate Per-Loop Allocations:** Replace per-loop `ArrayList` / `Optional` / stream allocations with pre-allocated buffers and match `-Xms` to `-Xmx`. |
| **13** | **eMMC Free Space (`MB`) & Disk `iowait` %** | `system-snapshot.txt` (`freeStorageMb`, `ioWaitPct`, `logWriteLatencyMaxMs`) | `< 500 MB` WARN / `< 300 MB` CRITICAL, `iowait > 8%` (evaluator: `< 400 MB` WARN / `< 150 MB` CRITICAL, `iowait > 5.0%`, `writeMax > 25.0 ms`) | **Switch Camera Recording Preset & Clean eMMC:** Switch from continuous `15 FPS` video (`48 MB/match`) to event-driven snapshots (`4.5 MB/match`) and verify `SignalLogger.enableAutoLogging(false)` is active. |
| **14** | **ARMv8 PMUv3 Hardware Counters (`IPC`, `L1D`/`LLC Miss %`, `Involuntary CSW`)** | `system-snapshot.txt` (Bench `perf stat`) | `ipc < 0.80`, `l1dCacheMissPct > 8.0%`, `llcMissPct > 15.0%`, or `involuntaryContextSwitches > 500` | **Pre-Event Bench Qualification (`COMP_2027`):** Isolate Core 3 (`isolcpus=3` / `taskset`) for Java + 250 Hz odometry and pin `limelightsc0..3` daemons to Cores 0–2. |

---

## 2. Build, Test & Run

### Linux / macOS
```bash
./scripts/build.sh
java -Djava.awt.headless=true -jar dist/FluxTray.jar --self-test
```

### Driver Station System Tray & CLI Execution
Running `dist/FluxTray.jar` with no arguments starts the System Tray agent (`--tray`). All CLI verbs are position-independent (flags may appear before or after the verb); passing 0 verbs with flags, >1 verbs, or unknown flags prints usage to stderr and exits `2`:
```bash
java -jar dist/FluxTray.jar
java -jar dist/FluxTray.jar --tray --code-dir "G:\My Drive\FLUX-10413-Hub\code" --logs-dir "G:\My Drive\FLUX-10413-Hub\logs"
java -jar dist/FluxTray.jar --pull-logs
java -jar dist/FluxTray.jar --pull-logs --dir C:\Users\DriverStation\Desktop --file my-match-logs.zip
java -jar dist/FluxTray.jar --pull-logs --out C:\Users\DriverStation\Desktop\qual14-logs.zip
java -jar dist/FluxTray.jar --inspect-snapshot path/to/system-snapshot.txt
java -jar dist/FluxTray.jar --deploy path/to/STABLE_v2027.2.0_roborio-2026_fluxpkg.zip
java -jar dist/FluxTray.jar --push-configs path/to/code/configs --profile FUEL
java -jar dist/FluxTray.jar --switch-stable-config
java -jar dist/FluxTray.jar --switch-preset path/to/code/configs/presets/01_crawl_1p5mps.csv
java -jar dist/FluxTray.jar --switch-live-tuning
java -jar dist/FluxTray.jar --set-mode TUNING --profile FUEL
java -jar dist/FluxTray.jar --promote-tuning path/to/code/configs --author alex --notes "Dialed L4 elevator kP"
java -jar dist/FluxTray.jar --restore-stable
java -jar dist/FluxTray.jar --rollback 1
java -jar dist/FluxTray.jar --sync-pending C:\Users\DriverStation\FLUX-10413-Hub
java -jar dist/FluxTray.jar --robot-status
java -jar dist/FluxTray.jar --bootstrap-roborio CHASSIS_3 --host 172.22.11.2 --package STABLE_v2027.1.0_roborio-2026_fluxpkg.zip
```

### Windows Driver Station Preflight (`scripts/setup-ct-laptop.ps1`)
Run the idempotent PowerShell setup script on a fresh Windows Driver Station laptop to configure WPILib JDK 17 `PATH`, clone/warm `Flux-RoboRIO-2027`, stage `C:\Flux10413\FluxTray.jar` + the `STABLE` bundle, run `--self-test`, and register the Startup shortcut (without launching the tray prematurely):
```powershell
powershell -ExecutionPolicy Bypass -File "G:\My Drive\FLUX-10413-Hub\setup-ct-laptop.ps1"
```
